package com.appsoflife.swipewise

import android.content.Context
import android.content.Intent
import android.location.Location
import android.os.SystemClock
import com.google.android.gms.location.ActivityTransition
import com.google.android.gms.location.DetectedActivity
import com.google.android.gms.location.Geofence
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Policy 12 at ordinary store areas ("suburb fast"), receiver level: a 10 s wait, a 10 s
 * motion recheck, a big store's second recheck at +15 s, the indoor fallback after a
 * drive, and a fast departure withdrawing the alert. Synthetic places and relative times only.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SuburbArrivalScenarioTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val store get() = GeofenceMetadataStore(context)
    private val location = FakeLocationProvider()
    private val notifications = FakeNotificationPoster()
    private val shop = "sub_shop"
    private val big = "sub_big"
    private val next = "sub_next"
    private val lat = 40.0
    private val lng = -74.0
    private val second = 1_000_000_000L

    @Before fun setUp() {
        SystemClock.sleep(1_000_000L)
        BootIdentity.testBootCount = 1
        GeofencePlugin.accountEpoch = 1
        org.robolectric.Shadows.shadowOf(context as android.app.Application)
            .grantPermissions("android.permission.ACCESS_COARSE_LOCATION", "android.permission.ACCESS_FINE_LOCATION")
        DwellAlarms.clearAll(context)
        store.clear()
        ActivityState.clear(context)
        context.getSharedPreferences("swipewise_recent_motion", Context.MODE_PRIVATE).edit().clear().commit()
        resetArrivalPersistence(context)
        store.write(MerchantMeta(shop, listOf(
            MerchantOption("sub_shop_m", "Synthetic Shop", "Grocery", "Synthetic Card", 3.0, lat = lat, lng = lng),
        ), lat, lng, 100f))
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

    private fun writeBigBox() = store.write(MerchantMeta(big, listOf(
        MerchantOption("sub_big_m", "Synthetic Warehouse", "Big-box", "Synthetic Card", 3.0,
            lat = north(1_000.0), lng = lng, footprintM = 80.0),
    ), north(1_000.0), lng, 180f))

    private fun writeNextStore() = store.write(MerchantMeta(next, listOf(
        MerchantOption("sub_next_m", "Synthetic Bakery", "Dining", "Synthetic Card", 3.0, lat = north(300.0), lng = lng),
    ), north(300.0), lng, 100f))

    private fun fix(accuracy: Float = 10f, ageMs: Long = 0, northM: Double = 0.0, speed: Float? = null) =
        Location("synthetic").apply {
            latitude = north(northM)
            longitude = lng
            this.accuracy = accuracy
            elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos() - ageMs * 1_000_000L
            if (speed != null) this.speed = speed
        }

    private fun activity(type: Int, agoMs: Long = 0) =
        ActivityState.set(context, type, ActivityTransition.ACTIVITY_TRANSITION_ENTER,
            SystemClock.elapsedRealtimeNanos() - agoMs * 1_000_000L, System.currentTimeMillis())

    private fun enter(source: Location?, gid: String = shop): DwellAttempt? {
        MerchantGeofenceReceiver().handleTransition(context, Geofence.GEOFENCE_TRANSITION_ENTER, listOf(gid), source)
        return DwellAlarms.getAttempt(context, gid)
    }

    private fun exit(source: Location?, gid: String = shop) =
        MerchantGeofenceReceiver().handleTransition(context, Geofence.GEOFENCE_TRANSITION_EXIT, listOf(gid), source)

    private fun intent(attempt: DwellAttempt, index: Int = attempt.phase.recheckIndex) =
        Intent(context, DwellCheckReceiver::class.java).apply {
            action = "com.appsoflife.swipewise.DWELL_CHECK:${attempt.geofenceId}"
            putExtra("token", attempt.token)
            putExtra("recheck_index", index)
            putExtra("next_door", attempt.isNextDoor)
        }

    /** Sleeps until [attempt] is due, then runs its check with [current] as the SDK's answer. */
    private fun fire(attempt: DwellAttempt, current: Location?, fresh: Location? = current) {
        val waitNanos = attempt.scheduledDueElapsedNanos - SystemClock.elapsedRealtimeNanos()
        if (waitNanos > 0) {
            SystemClock.sleep((waitNanos + 999_999L) / 1_000_000L)
            listOfNotNull(current, fresh.takeIf { it !== current }).forEach { it.elapsedRealtimeNanos += waitNanos }
        }
        location.nextFix = current
        location.highAccuracyFix = { fresh?.let(::Location) }
        DwellCheckReceiver().onReceive(context, intent(attempt))
        location.settle()
    }

    private fun attempt(gid: String = shop) = DwellAlarms.getAttempt(context, gid)

    private fun dueInSeconds(attempt: DwellAttempt) =
        (attempt.scheduledDueElapsedNanos - SystemClock.elapsedRealtimeNanos() + second / 2) / second

    @Test fun `every ordinary store kind waits 10 seconds`() {
        assertEquals(10, MerchantMeta.DEFAULT_DWELL_SECONDS)
        val armed = enter(fix(speed = 0.5f))!!
        assertEquals(10L, (armed.scheduledDueElapsedNanos - armed.createdAtElapsedNanos) / second)
        fire(armed, fix(speed = 0.3f))
        assertFalse(notifications.postedMetas.single().approximate)
    }

    @Test fun `a fresh slow fix posts even while IN_VEHICLE is the latest activity`() {
        activity(DetectedActivity.IN_VEHICLE, agoMs = 30_000)
        fire(enter(fix(speed = 4f, northM = -30.0))!!, fix(speed = 0.3f, northM = 20.0))
        assertEquals(1, notifications.postedMetas.size)
    }

    @Test fun `park and walk posts on the 10 second recheck`() {
        activity(DetectedActivity.IN_VEHICLE, agoMs = 60_000)
        val start = SystemClock.elapsedRealtimeNanos()
        fire(enter(fix(speed = 10f, northM = -60.0))!!, fix(speed = 8.4f, northM = -40.0))
        assertTrue(notifications.postedMetas.isEmpty())
        val recheck = attempt()!!
        assertEquals(AttemptPhase.RECHECK_ARMED, recheck.phase)
        assertEquals(10L, dueInSeconds(recheck))
        fire(recheck, fix(speed = 1.03f, northM = 30.0))
        assertFalse(notifications.postedMetas.single().approximate)
        assertTrue(SystemClock.elapsedRealtimeNanos() - start <= 30 * second)
    }

    @Test fun `a drive-through queue posts at its slow recheck`() {
        fire(enter(fix(speed = 5f, northM = -40.0))!!, fix(speed = 2.5f, northM = -20.0))
        fire(attempt()!!, fix(speed = 2.8f, northM = -10.0))
        assertEquals(1, notifications.postedMetas.size)
    }

    @Test fun `still moving at the recheck of an ordinary store is no alert`() {
        fire(enter(fix(speed = 10f, northM = -60.0))!!, fix(speed = 9f, northM = -30.0))
        fire(attempt()!!, fix(speed = 4f, northM = 40.0))
        assertTrue(notifications.postedMetas.isEmpty())
        assertNull(attempt())
    }

    @Test fun `a big store gets a second recheck 15 seconds later and fits its deadline`() {
        writeBigBox()
        val armed = enter(fix(speed = 6f, northM = 900.0), big)!!
        assertTrue(armed.deadlineElapsedNanos - armed.createdAtElapsedNanos >= (10 + 10 + 15) * second)
        fire(armed, fix(speed = 5f, northM = 920.0))
        fire(attempt(big)!!, fix(speed = 4f, northM = 950.0))
        val second2 = attempt(big)!!
        assertEquals(AttemptPhase.RECHECK2_ARMED, second2.phase)
        assertEquals(15L, dueInSeconds(second2))
        fire(second2, fix(speed = 1f, northM = 980.0))
        assertEquals(1, notifications.postedMetas.size)
    }

    @Test fun `a big store never arms a third check`() {
        writeBigBox()
        fire(enter(fix(speed = 6f, northM = 900.0), big)!!, fix(speed = 5f, northM = 920.0))
        fire(attempt(big)!!, fix(speed = 4f, northM = 950.0))
        fire(attempt(big)!!, fix(speed = 4f, northM = 980.0))
        assertTrue(notifications.postedMetas.isEmpty())
        assertNull(attempt(big))
    }

    @Test fun `a replayed first-recheck alarm cannot run the second recheck`() {
        writeBigBox()
        fire(enter(fix(speed = 6f, northM = 900.0), big)!!, fix(speed = 5f, northM = 920.0))
        fire(attempt(big)!!, fix(speed = 4f, northM = 950.0))
        val armed2 = attempt(big)!!
        SystemClock.sleep(16_000L)
        val calls = location.callCount
        DwellCheckReceiver().onReceive(context, intent(armed2, index = 1))
        location.settle()
        assertEquals(calls, location.callCount)
        assertEquals(AttemptPhase.RECHECK2_ARMED, attempt(big)!!.phase)
    }

    @Test fun `indoors after a drive, slow support newer than the motion allows the approximate alert`() {
        activity(DetectedActivity.IN_VEHICLE, agoMs = 20_000)
        // Rolled in at 3.8 m/s; indoors the first check gets no fix at all.
        val armed = enter(fix(speed = 3.8f, northM = -50.0))!!
        fire(armed, null)
        val recheck = attempt()!!
        assertEquals(AttemptPhase.RECHECK_ARMED, recheck.phase)
        assertEquals(10L, dueInSeconds(recheck))
        // The recheck only sees a coarse, slow sample inside the store area.
        fire(recheck, fix(accuracy = 65f, speed = 0.4f, northM = 10.0), null)
        assertTrue(notifications.postedMetas.single().approximate)
    }

    @Test fun `indoors after a drive, support older than the motion refuses the fallback`() {
        activity(DetectedActivity.IN_VEHICLE, agoMs = 20_000)
        var current = enter(null)
        while (current != null) {
            val waitMs = (current.scheduledDueElapsedNanos - SystemClock.elapsedRealtimeNanos()) / 1_000_000L + 1
            if (waitMs > 0) SystemClock.sleep(waitMs)
            // A slow coarse sample, then the car moving again after it.
            location.nextFix = fix(accuracy = 65f, speed = 0.4f, northM = 10.0, ageMs = 3_000)
            location.highAccuracyFix = { null }
            RecentMotionStore.observe(context, fix(speed = 6f, northM = -80.0, ageMs = 1_000).observation())
            DwellCheckReceiver().onReceive(context, intent(current))
            location.settle()
            current = attempt()
        }
        assertTrue(notifications.postedMetas.isEmpty())
    }

    @Test fun `a fast exit withdraws the alert and the next store still alerts`() {
        writeNextStore()
        activity(DetectedActivity.IN_VEHICLE, agoMs = 60_000)
        fire(enter(fix(speed = 8f, northM = -40.0))!!, fix(speed = 0f, northM = -20.0))
        assertEquals(1, notifications.postedMetas.size)
        // Drives off a few seconds later: the fence EXIT carries a sharp car-speed fix.
        SystemClock.sleep(3_000L)
        exit(fix(speed = 12f, northM = 120.0))
        assertTrue(VisitLock.read(context)!!.departed)
        // The next store, 300 m on, is a new visit.
        fire(enter(fix(speed = 6f, northM = 250.0), next)!!, fix(speed = 0.2f, northM = 290.0))
        assertEquals(2, notifications.postedMetas.size)
    }

    @Test fun `a fast ENTER elsewhere withdraws the alert`() {
        writeNextStore()
        fire(enter(fix(speed = 0.5f))!!, fix(speed = 0f))
        assertEquals(1, notifications.postedMetas.size)
        SystemClock.sleep(3_000L)
        enter(fix(speed = 13f, northM = 220.0), next)
        assertTrue(VisitLock.read(context)!!.departed)
    }

    @Test fun `a fast check fix at another store withdraws the alert`() {
        writeNextStore()
        fire(enter(fix(speed = 0.5f))!!, fix(speed = 0f))
        fire(enter(null, next)!!, fix(speed = 11f, northM = 240.0))
        assertTrue(VisitLock.read(context)!!.departed)
    }

    @Test fun `a car-speed fix a check could not use still withdraws the alert`() {
        writeNextStore()
        fire(enter(fix(speed = 0.5f))!!, fix(speed = 0f))
        assertEquals(1, notifications.postedMetas.size)
        SystemClock.sleep(3_000L)
        val armed = enter(null, next)!!
        SystemClock.sleep(4_000L)
        val driveOff = fix(speed = 11f, northM = 240.0)
        SystemClock.sleep(1_000L)
        // An uncertain EXIT after it: the check may only use newer fixes, yet this one still shows the drive-off.
        exit(null, next)
        SystemClock.sleep(5_000L)
        location.nextFix = driveOff
        location.highAccuracyFix = { null }
        DwellCheckReceiver().onReceive(context, intent(armed))
        location.settle()
        assertTrue(VisitLock.read(context)!!.departed)
    }

    @Test fun `a sharp far fix a next-door check rejected ends the visit under a newer blurry one`() {
        writeNextStore()
        fire(enter(fix(speed = 0.5f))!!, fix(speed = 0f))
        assertEquals(1, notifications.postedMetas.size)
        SystemClock.sleep(3_000L)
        val armed = DwellAlarms.arm(context, next, 10, nextDoor = true)!!
        // Still and near no store, so the next-door check rejects it; the later blurry sample
        // (too blurry to show a departure itself) becomes the acquisition's newest fix.
        val farAway = fix(speed = 0f, northM = -400.0)
        SystemClock.sleep(1_000L)
        fire(armed, farAway, fix(accuracy = 150f, northM = -400.0))
        assertTrue(VisitLock.read(context)!!.departed)
    }

    /** 2026-12-23: a neighbour's fence entered later in the same batch hid the drive-off's order. */
    @Test fun `a late drive-off fix counts even when another store area was entered after the anchor`() {
        writeNextStore()
        fire(enter(fix(speed = 0.5f))!!, fix(speed = 0f))
        assertEquals(1, notifications.postedMetas.size)
        SystemClock.sleep(3_000L)
        val driveOff = fix(speed = 12f, northM = 120.0)
        SystemClock.sleep(30_000L)
        enter(fix(speed = 0.4f, northM = 240.0), next)
        exit(driveOff, next)
        assertTrue(VisitLock.read(context)!!.departed)
    }

    private fun approximateAlert() {
        activity(DetectedActivity.IN_VEHICLE, agoMs = 20_000)
        fire(enter(fix(speed = 3.8f, northM = -50.0))!!, null)
        fire(attempt()!!, fix(accuracy = 65f, speed = 0.4f, northM = 10.0), null)
        assertTrue(notifications.postedMetas.single().approximate)
        assertNull("an approximate alert has no anchor sample", VisitLock.read(context)!!.anchorObservation)
        SystemClock.sleep(3_000L)
    }

    @Test fun `an approximate alert heals on drive-off after its post`() {
        approximateAlert()
        exit(fix(speed = 12f, northM = 150.0))
        assertTrue(VisitLock.read(context)!!.departed)
    }

    @Test fun `after a reboot an approximate alert's post time is gone, so car speed cannot end it`() {
        approximateAlert()
        BootIdentity.testBootCount = 2
        assertEquals(0L, VisitLock.read(context)!!.postedElapsedNanos)
        exit(fix(speed = 12f, northM = 150.0))
        assertFalse(VisitLock.read(context)!!.departed)
    }

    @Test fun `a slow or blurry exit does not withdraw the alert`() {
        fire(enter(fix(speed = 0.5f))!!, fix(speed = 0f))
        SystemClock.sleep(3_000L)
        exit(fix(speed = 1.5f, northM = 120.0))
        exit(fix(accuracy = 40f, speed = 12f, northM = 120.0))
        assertFalse(VisitLock.read(context)!!.departed)
    }
}
