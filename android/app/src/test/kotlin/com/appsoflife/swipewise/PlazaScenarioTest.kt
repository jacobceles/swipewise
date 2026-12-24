package com.appsoflife.swipewise

import android.app.AlarmManager
import android.content.Context
import android.content.Intent
import android.location.Location
import android.os.SystemClock
import com.google.android.gms.location.Geofence
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * One plaza, several stops, receiver level, with the shape of the 2026-12-23 field day: B 50 m,
 * C 100 m and D 180 m from A. Synthetic places and relative times only.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PlazaScenarioTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val store get() = GeofenceMetadataStore(context)
    private val location = FakeLocationProvider()
    private val notifications = FakeNotificationPoster()
    private val lat = 40.0
    private val lng = -74.0
    private val plaza = mapOf("a" to 0.0, "b" to 50.0, "c" to 100.0, "d" to 180.0)

    @Before fun setUp() {
        SystemClock.sleep(10_000_000L)
        BootIdentity.testBootCount = 1
        GeofencePlugin.accountEpoch = 1
        shadowOf(context as android.app.Application)
            .grantPermissions("android.permission.ACCESS_COARSE_LOCATION", "android.permission.ACCESS_FINE_LOCATION")
        DwellAlarms.clearAll(context)
        store.clear()
        ActivityState.clear(context)
        context.getSharedPreferences("swipewise_recent_motion", Context.MODE_PRIVATE).edit().clear().commit()
        resetArrivalPersistence(context)
        plaza.forEach { (id, m) -> write(id, m) }
        location.install()
        DwellCheckReceiver.notificationPoster = notifications
    }

    @After fun tearDown() {
        DwellAlarms.clearAll(context)
        BootIdentity.testBootCount = null
        location.uninstall()
        DwellCheckReceiver.notificationPoster = DefaultNotificationPoster
    }

    private fun north(m: Double) = lat + m / 111_195.0

    private fun write(id: String, m: Double, footprint: Double = 0.0, dense: Boolean = false) = store.write(
        MerchantMeta(id, listOf(MerchantOption(id, "Synthetic $id", "Retail", "Synthetic Card", 3.0,
            lat = north(m), lng = lng, footprintM = footprint)), north(m), lng, (100.0 + footprint).toFloat(), dense = dense))

    private fun fix(m: Double, accuracy: Float = 10f, speed: Float? = null, ageMs: Long = 0) = Location("synthetic").apply {
        latitude = north(m)
        longitude = lng
        this.accuracy = accuracy
        elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos() - ageMs * 1_000_000L
        if (speed != null) this.speed = speed
    }

    private fun enter(source: Location?, vararg ids: String) = MerchantGeofenceReceiver()
        .handleTransition(context, Geofence.GEOFENCE_TRANSITION_ENTER, ids.toList(), source)

    private fun attempt(id: String) = DwellAlarms.getAttempt(context, id)
    private val waiting get() = plaza.keys.mapNotNull(::attempt).filter { it.phase.isWaiting }
    private val alerts get() = notifications.postedMetas.map { meta -> meta.options.map { it.merchantId } }

    private fun intent(attempt: DwellAttempt) = Intent(context, DwellCheckReceiver::class.java).apply {
        action = "com.appsoflife.swipewise.DWELL_CHECK:${attempt.geofenceId}"
        putExtra("token", attempt.token)
        putExtra("recheck_index", attempt.phase.recheckIndex)
    }

    /** Sleeps to the earliest waiting check and delivers its alarm only, with [at] as the phone's fix. */
    private fun nextCheck(at: () -> Location?) {
        val due = waiting.minBy { it.scheduledDueElapsedNanos }
        val waitMs = (due.scheduledDueElapsedNanos - SystemClock.elapsedRealtimeNanos() + 999_999L) / 1_000_000L
        if (waitMs > 0) SystemClock.sleep(waitMs)
        location.nextFix = at()
        DwellCheckReceiver().onReceive(context, intent(due))
        location.settle()
    }

    private val alarmCount get() = shadowOf(context.getSystemService(Context.ALARM_SERVICE) as AlarmManager).scheduledAlarms.size

    /** 2026-12-23: seven checks due together ran one after another, 8 s each. */
    @Test fun `checks due together share one look and one alert`() {
        enter(fix(0.0), "a", "b", "c", "d")
        val others = listOf("b", "c", "d").map { intent(attempt(it)!!) }
        assertEquals(4, alarmCount)
        nextCheck { fix(0.0) }
        assertEquals(1, location.callCount)
        assertEquals(listOf(listOf("a")), alerts)
        assertTrue(plaza.keys.none { attempt(it) != null })
        assertEquals("their own alarms are gone", 0, alarmCount)
        // An alarm already on its way finds its check done.
        others.forEach { DwellCheckReceiver().onReceive(context, it) }
        location.settle()
        assertEquals(1, location.callCount)
        assertEquals(1, alerts.size)
    }

    @Test fun `a check that is not due yet keeps its own time`() {
        enter(fix(0.0), "a")
        SystemClock.sleep(5_000L)
        enter(fix(0.0), "b")
        nextCheck { fix(0.0) }
        assertNull(attempt("a"))
        assertEquals(AttemptPhase.ARMED, attempt("b")!!.phase)
    }

    @Test fun `one check cancelled mid-flight does not end the others`() {
        enter(fix(0.0), "a", "b")
        location.holdCallback = true
        nextCheck { null }
        DwellAlarms.cancel(context, "b")
        location.heldSuccessCallback!!.invoke(fix(0.0))
        assertEquals(listOf(listOf("a")), alerts)
        assertNull(attempt("a"))
    }

    @Test fun `a batch finishes its broadcast exactly once, after the last check`() {
        var finished = 0
        val batch = CheckBatch(3) { finished++ }
        batch.leave() // a check whose fix was already there completes inside the starting loop
        batch.leave()
        batch.leave()
        assertEquals(0, finished)
        batch.leave() // the loop's own hold
        assertEquals(1, finished)
    }

    @Test fun `a batch arms only its newest look again, before it finishes`() {
        val order = mutableListOf<String>()
        val batch = CheckBatch(2) { order += "finish" }
        batch.lookAgain(5L) { order += "newer" }
        batch.lookAgain(3L) { order += "older" }
        repeat(3) { batch.leave() }
        assertEquals(listOf("newer", "finish"), order)
    }
}
