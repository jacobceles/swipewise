package com.appsoflife.swipewise

import android.content.Context
import android.location.Location
import android.os.SystemClock
import com.appsoflife.swipewise.Trip.Activity
import com.appsoflife.swipewise.Trip.Sky
import com.appsoflife.swipewise.Trip.Store
import com.google.android.gms.location.Geofence
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Trips through crowded streets, like [SuburbTripTest]. On a city trip 62 stays of over
 * 3 min without an alert, because the checks were over before the person had sat down or the
 * phone had a fix. They come back now ([Looks]); walking past, a crossing and a car get nothing new.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CityTripTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    private class Case(val name: String, val trip: (Activity) -> Trip, vararg val story: String,
        val withActivity: List<String> = story.toList())

    private fun near(vararg stores: Pair<String, Double>, enterLateS: Int = 0, legs: Trip.() -> Unit): (Activity) -> Trip =
        { Trip(context, stores.map { (id, m) -> Store(id, m, dense = true) }, it, enterLateS).apply(legs) }

    /** A store every 80 m. */
    private fun street(enterLateS: Int = 0, legs: Trip.() -> Unit) =
        near(*(0..12).map { "S$it" to it * 80.0 }.toTypedArray(), enterLateS = enterLateS, legs = legs)

    private val cases = listOf(
        Case("sit down at once", near("A" to 0.0, enterLateS = 45) { from(-200.0).walk(120, -2.0).rest(1_800) }, "141s BUZZ A"),
        Case("sit down after the checks", near("A" to 0.0) { from(-200.0).walk(180, -2.0).rest(1_800) }, "246s BUZZ A"),
        Case("no fix in the first two minutes", near("A" to 0.0) {
            from(-200.0).walk(75, -95.0).walk(60, -2.0, Sky.LAST).rest(60, Sky.LAST).rest(1_800) }, "227s BUZZ A",
            // Still says so, sooner than the clock.
            withActivity = listOf("208s BUZZ A")),
        Case("rough fixes at first", near("A" to 0.0) {
            from(-200.0).walk(75, -95.0).walk(60, -2.0, Sky(60f)).rest(150, Sky(60f)).rest(1_800) }, "407s BUZZ A",
            withActivity = listOf("365s BUZZ A")),
        Case("never a fix", near("A" to 0.0) { from(-200.0).walk(75, -95.0).walk(60, -2.0, Sky.LAST).rest(1_800, Sky.LAST) }),
        Case("drive, park and walk in", near("A" to 0.0) {
            from(-3_000.0).drive(300, -90.0).drive(40, -60.0).rest(10).walk(60, -2.0, Sky.LAST).rest(1_800) }, "454s BUZZ A"),
        Case("two places", near("A" to 0.0, "B" to 400.0) { from(-200.0).walk(180, -2.0).rest(1_800).walk(400, 398.0).rest(1_800) },
            "246s BUZZ A", "2282s gone", "2437s BUZZ B"),
        // Nothing new below.
        Case("walk down the street", street(enterLateS = 20) { from(-200.0).walk(900, 1_100.0) }),
        Case("wait at a crossing", street(enterLateS = 20) { from(-200.0).walk(300, 200.0).rest(40).walk(600, 1_000.0) }),
        Case("stroll around one area", near("A" to 0.0) { from(-90.0).walk(200, 60.0).walk(200, -80.0).walk(200, 60.0).walk(200, -80.0) }),
        Case("in and out within two minutes", near("A" to 0.0) { from(-90.0).walk(50, -30.0).walk(60, -130.0).rest(600) }),
        Case("sit in the parked car", near("A" to 0.0) { from(-3_000.0).drive(300, -60.0).drive(40, -5.0).rest(600) }),
        Case("taxi, two long lights", street { from(-3_000.0).drive(300, 100.0).rest(50).drive(30, 300.0).rest(90).drive(60, 1_000.0).drive(100, 3_000.0) },
            "415s BUZZ S4", "474s gone"),
    )

    private fun lines(activity: Activity, story: (Case) -> List<String>) = assertEquals(
        cases.joinToString("\n") { "${it.name}: ${story(it)}" },
        cases.joinToString("\n") { case -> "${case.name}: ${case.trip(activity).run().filterNot { it.startsWith("searches=") }}" })

    @Test fun `without activity recognition`() = lines(Activity.NONE) { it.story.toList() }
    @Test fun `with activity recognition`() = lines(Activity.ON_TIME) { it.withActivity }
    @Test fun `with a recogniser whose clock runs ahead`() = lines(Activity.AHEAD) { it.withActivity }

    /** Battery Saver allows 72 an hour. */
    @Test fun `it wakes the phone a few times more, and only twice per place`() {
        fun alarms(name: String) = cases.first { it.name == name }.trip(Activity.NONE).let { it.run(); it.alarms }
        assertEquals("the arrival's three, and twice one and three more", 11, alarms("never a fix"))
        assertEquals(3, alarms("sit down at once"))
        assertEquals("left, but not surely: one return finds no store", 7, alarms("in and out within two minutes"))
        assertTrue("walking on puts it off", alarms("walk down the street") <= 42)
    }

    /** Sitting there from the start, seen by the recogniser at 45 s, with a first fix after 165 s. */
    @Test fun `a still from the real arrival counts for the return, with one fix`() =
        assertEquals(listOf("171s BUZZ A"), near("A" to 0.0) { from(-2.0).rest(165, Sky.NONE).rest(600) }(Activity.ON_TIME).run())

    private fun lateSitter(after: () -> Unit) =
        near("A" to 0.0) { from(-200.0).walk(180, -2.0).then(after).rest(1_800) }(Activity.NONE).let { it.run() to it.alarms }

    @Test fun `signing out, alerts off or another area end it, a new boundary does not`() {
        val store = GeofenceMetadataStore(context)
        assertEquals("signed out", emptyList<String>(), lateSitter { GeofencePlugin.incrementAccountEpoch(context) }.first)
        assertEquals("alerts off", emptyList<String>() to 3, lateSitter { DwellAlarms.cancelAll(context); store.clear(); Looks.clear(context) })
        assertEquals("the area was replaced", emptyList<String>() to 4, lateSitter { store.write(store.read("A")!!.let { it.copy(lat = it.lat!! + 0.0001) }) })
        assertEquals("a reboot", emptyList<String>(), lateSitter { BootIdentity.testBootCount = 2 }.first)
        assertEquals("only the boundary moved", listOf("246s BUZZ A") to 7, lateSitter { store.writeBoundary(40.01, -74.0, 300f) })
    }

    private fun exit(m: Double, accuracyM: Float, id: String = "A") = MerchantGeofenceReceiver().handleTransition(context, Geofence.GEOFENCE_TRANSITION_EXIT,
        listOf(id), Location("synthetic").apply {
            latitude = 40.0 + m / 111_195.0
            longitude = -74.0
            accuracy = accuracyM
            elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
        })

    @Test fun `a sure EXIT ends it, an unsure one does not`() {
        assertEquals(emptyList<String>() to 3, lateSitter { exit(150.0, 10f) })
        assertEquals(listOf("246s BUZZ A") to 7, lateSitter { exit(150.0, 60f) })
    }

    /** Two areas entered together: the newest is come back to, and the other when that one was left. */
    @Test fun `of two areas left unproven, one return at a time`() {
        fun both(after: () -> Unit) = near("A" to 0.0, "B" to 30.0) { from(-200.0).walk(180, -2.0).then(after).rest(1_800) }(Activity.NONE)
            .let { it.run() to it.alarms }
        for (left in listOf(null, "A")) assertEquals("left $left", listOf("274s BUZZ A") to 10, both { left?.let { exit(150.0, 10f, it) } })
        assertEquals("only A, by its own ENTER", listOf("246s BUZZ A") to 10, both { exit(150.0, 10f, "B") })
    }

    @Test fun `left during its own return, the other area still gets one`() = assertEquals(listOf("426s BUZZ A"),
        near("A" to 0.0, "B" to 30.0) { from(-200.0).walk(180, -2.0).rest(65).then { exit(150.0, 10f, "B") }.rest(1_800) }(Activity.NONE).run())

    /** Its alarm lost or far too late, as on some phones: nothing of it runs or ends. */
    @Test fun `a return whose check never runs leaves the next one`() = assertEquals(listOf("426s BUZZ A"),
        near("A" to 0.0) { from(-200.0).walk(180, -2.0).rest(32).then { DwellAlarms.cancel(context, "A") }.rest(1_800) }(Activity.NONE).run())

    /** STILL while the return it would start is running already. */
    @Test fun `a still during a return does not use up the next one`() {
        val trip = near("A" to 0.0) {
            from(-200.0).walk(180, -2.0).rest(5, Sky.LAST).rest(35, Sky.LAST).rest(20, Sky.LAST)
                .then { Looks.still(context, SystemClock.elapsedRealtimeNanos()) }.rest(60, Sky.LAST).rest(1_800)
        }(Activity.NONE)
        assertEquals(listOf("426s BUZZ A"), trip.run())
    }

    @Test fun `an alert at the next area leaves nothing to come back for`() {
        val trip = near("A" to 0.0, "B" to 150.0) { from(-100.0).walk(80, 52.0).rest(1_800) }(Activity.NONE)
        assertEquals(listOf("114s BUZZ A"), trip.run())
        assertEquals(6, trip.alarms)
    }

    @Test fun `a muted store ends it too`() {
        val (story, alarms) = lateSitter {
            val store = GeofenceMetadataStore(context)
            store.write(store.read("A")!!.let { it.copy(options = it.options.map { o -> o.copy(muted = true) }) })
        }
        assertEquals(emptyList<String>(), story)
        assertEquals("one return, not two", 7, alarms)
    }
}
