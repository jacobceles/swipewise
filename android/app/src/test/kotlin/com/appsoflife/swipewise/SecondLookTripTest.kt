package com.appsoflife.swipewise

import android.location.Location
import android.os.SystemClock
import com.appsoflife.swipewise.Trip.Activity
import com.appsoflife.swipewise.Trip.Sky
import com.appsoflife.swipewise.Trip.Store
import com.google.android.gms.location.Geofence
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * An ordinary store whose one check came while the person was still on the way to it: 1.0.63 gave
 * none of these an alert. [SuburbTripTest] has the trips where that check is enough.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SecondLookTripTest {
    private val context get() = RuntimeEnvironment.getApplication()

    private class Case(val name: String, val trip: (Activity) -> Trip, vararg val story: String,
        /** With activity recognition working. */
        val withActivity: List<String> = story.toList())

    private fun near(vararg others: Store, legs: Trip.() -> Unit): (Activity) -> Trip =
        { Trip(context, listOf(Store("A", 0.0)) + others, it).apply(legs) }

    /** At the far end of the parking lot of the store at 0. */
    private fun Trip.parkFar() = from(-3_000.0).drive(200, -200.0).drive(40, -90.0)

    /** Waiting at the corner, in the area but not at the store. */
    private fun Trip.corner(seconds: Int = 40) = from(-300.0).walk(160, -85.0).rest(seconds)

    private val cases = listOf(
        Case("far end of the lot", near { parkFar().rest(40).walk(60, -3.0).rest(900) }, "422s BUZZ A", withActivity = listOf("420s BUZZ A")),
        Case("stop at the corner, walk in", near { corner().walk(60, -3.0).rest(900) }, "334s BUZZ A"),
        Case("slow walk in", near { from(-300.0).walk(160, -95.0).walk(90, -3.0).rest(900) }, "342s BUZZ A", withActivity = listOf("330s BUZZ A")),
        Case("a crowded place beside it", near(Store("D", 120.0, dense = true)) { corner().walk(60, -3.0).rest(900) }, "334s BUZZ A"),
        Case("no fix since the corner", near { corner().walk(60, -3.0, Sky.LAST).rest(900, Sky.LAST) }),
        Case("stay in the car at the far end", near { parkFar().rest(900) }),
        Case("sit at the corner", near { corner(1_800) }),
        Case("wait, then walk past", near { corner().walk(300, 300.0) }),
        Case("wait, then turn back", near { corner().walk(160, -300.0).rest(600) }),
        Case("red light at the edge", near { from(-3_000.0).drive(200, -85.0).rest(60).drive(60, 900.0) }),
        Case("two long lights", near(Store("B", 400.0)) {
            from(-3_000.0).drive(200, -85.0).rest(90).drive(30, 310.0).rest(90).drive(60, 1_500.0) }),
    )

    private fun lines(activity: Activity, story: (Case) -> List<String>) = assertEquals(
        cases.joinToString("\n") { "${it.name}: ${story(it)}" },
        cases.joinToString("\n") { case -> "${case.name}: ${case.trip(activity).run().filterNot { it.startsWith("searches=") }}" })

    @Test fun `without activity recognition`() = lines(Activity.NONE) { it.story.toList() }
    @Test fun `with activity recognition`() = lines(Activity.ON_TIME) { it.withActivity }
    @Test fun `with a recogniser whose clock runs ahead`() = lines(Activity.AHEAD) { it.withActivity }

    /** Battery Saver allows 72 alarms an hour. */
    @Test fun `it looks twice more at most, and never after a sure answer`() {
        fun alarms(name: String) = cases.first { it.name == name }.trip(Activity.NONE).let { it.run(); it.alarms }
        assertEquals("the arrival's one, and twice one and three more", 9, alarms("sit at the corner"))
        assertEquals("the second look finds them gone", 3, alarms("wait, then turn back"))
        assertEquals("driven off", 2, alarms("red light at the edge"))
    }

    /** At the corner from 160 s on; its one check is over at 206 s, and the second look starts at 255 s. */
    private fun cornerThen(seconds: Int, moment: () -> Unit) =
        near { corner(seconds).then(moment).walk(60, -3.0).rest(900) }(Activity.NONE).run()

    private fun crossing(transition: Int, m: Double) = MerchantGeofenceReceiver().handleTransition(context, transition, listOf("A"),
        Location("synthetic").apply {
            latitude = 40.0 + m / 111_195.0
            longitude = -74.0
            accuracy = 10f
            elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
        })

    @Test fun `a sure EXIT, signing out or a replaced area ends it`() {
        val store = GeofenceMetadataStore(context)
        assertEquals("nothing happened", listOf("334s BUZZ A"), cornerThen(40) {})
        assertEquals("left", emptyList<String>(), cornerThen(40) { crossing(Geofence.GEOFENCE_TRANSITION_EXIT, 150.0) })
        assertEquals("signed out", emptyList<String>(), cornerThen(40) { GeofencePlugin.incrementAccountEpoch(context) })
        assertEquals("replaced", emptyList<String>(), cornerThen(40) { store.write(store.read("A")!!.let { it.copy(lat = it.lat!! + 0.0001) }) })
    }

    @Test fun `a second look gives way to a check of its own, a crowded area's does not`() {
        val story = near {
            corner().then {
                val store = GeofenceMetadataStore(context)
                assertTrue("none running", DwellAlarms.makeWay(context, "A"))
                DwellAlarms.arm(context, "A", 10)
                assertFalse("an arrival's own check", DwellAlarms.makeWay(context, "A"))
                DwellAlarms.cancel(context, "A")
                DwellAlarms.arm(context, "A", 10, returnRound = 1)
                assertTrue("a second look", DwellAlarms.makeWay(context, "A"))
                assertFalse("and it is gone", DwellAlarms.isArmed(context, "A"))
                store.write(store.read("A")!!.copy(dense = true))
                DwellAlarms.arm(context, "A", 10, returnRound = 1)
                assertFalse("a crowded area's return", DwellAlarms.makeWay(context, "A"))
            }
        }(Activity.NONE).run()
        assertEquals(emptyList<String>(), story)
    }

    private fun returning(id: String) = DwellAlarms.arm(context, id, 60, returnRound = 1)

    /** From store A to store B at the other end of the same area, found by the next-door check at A. */
    @Test fun `a second look does not hold up the next-door check`() {
        fun story(before: () -> Unit) = near(Store("B", 70.0)) {
            from(-3_000.0).drive(200, -200.0).drive(40, -20.0).rest(20).walk(20, 0.0).rest(600).walk(60, 70.0).rest(600).at(980, before)
        }(Activity.ON_TIME).run().last { it.startsWith("1") }
        assertEquals("1015s BUZZ B", story {})
        assertEquals("1015s BUZZ B", story { returning("A"); returning("B") })
    }

    /** Still at a store, then standing where there is none: that check is no arrival. */
    @Test fun `a next-door check that finds no store is not come back to`() {
        val trip = near { from(-200.0).walk(140, -5.0).rest(600).walk(60, 85.0).rest(900) }(Activity.ON_TIME)
        assertEquals(listOf("167s BUZZ A"), trip.run())
        assertEquals(7, trip.alarms)
    }

    /** Entered again while the second look runs: the new arrival's own check is as quick as ever. */
    @Test fun `walking in during the second look is not later for it`() {
        var armed: Int? = null
        fun story(again: () -> Unit) = near { corner(50).walk(5, -3.0).then { armed = DwellAlarms.getAttempt(context, "A")?.returnRound; again() }.rest(900) }(Activity.NONE).run()
        assertEquals("as the second look alone", listOf("244s BUZZ A"), story {})
        assertEquals("it was running", 1, armed)
        assertEquals(listOf("225s BUZZ A"), story { crossing(Geofence.GEOFENCE_TRANSITION_ENTER, -3.0) })
    }
}
