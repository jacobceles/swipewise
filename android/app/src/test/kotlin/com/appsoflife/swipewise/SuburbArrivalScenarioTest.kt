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
import org.junit.Assert.assertNotNull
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
 * motion recheck, a look every 10 s while the phone is still on its way, the indoor fallback after a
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

    private fun intent(attempt: DwellAttempt, index: Int = attempt.alarmIndex) =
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

    // --- on its way: looks after the recheck ---

    /** ENTER at car speed and two moving checks; the first look is armed. */
    private fun twoMovingChecks(gid: String = shop, atM: Double = 0.0) {
        fire(enter(fix(speed = 9.5f, northM = atM - 80.0), gid)!!, fix(speed = 5.9f, northM = atM - 21.0))
        fire(attempt(gid)!!, fix(speed = 7.9f, northM = atM + 42.0))
        assertTrue(notifications.postedMetas.isEmpty())
        assertNotNull("given up", attempt(gid))
        assertEquals(1, attempt(gid)!!.looks)
        assertEquals(10L, dueInSeconds(attempt(gid)!!))
    }

    /** 2026-12-27, a drive-through: 5.9 m/s at the first check, 7.9 at the second, then it stopped at the window. */
    @Test fun `a car that stops in the store area after two moving checks still gets its alert`() {
        twoMovingChecks()
        val stopped = SystemClock.elapsedRealtimeNanos()
        fire(attempt()!!, fix(speed = 0f, northM = 25.0))
        assertFalse(notifications.postedMetas.single().approximate)
        assertTrue(SystemClock.elapsedRealtimeNanos() - stopped <= 20 * second)
        assertNull(attempt())
    }

    @Test fun `a car that never stops gets no alert, eight looks and the deadline it always had`() {
        twoMovingChecks()
        val deadline = attempt()!!.deadlineElapsedNanos
        assertEquals(160 * second, deadline - attempt()!!.createdAtElapsedNanos)
        val indexes = mutableListOf<Int>()
        while (attempt() != null) {
            indexes += attempt()!!.alarmIndex
            assertEquals(deadline, attempt()!!.deadlineElapsedNanos)
            fire(attempt()!!, fix(speed = 4f, northM = if (indexes.size % 2 == 0) 30.0 else -30.0))
        }
        assertEquals("each alarm is for its own look", (3..10).toList(), indexes)
        assertTrue(notifications.postedMetas.isEmpty())
    }

    @Test fun `late alarms get fewer looks, not a longer attempt`() {
        twoMovingChecks()
        val deadline = attempt()!!.deadlineElapsedNanos
        var looks = 0
        while (attempt() != null) {
            SystemClock.sleep(45_000L)
            fire(attempt()!!, fix(speed = 4f))
            looks++
        }
        assertEquals(3, looks)
        assertTrue(SystemClock.elapsedRealtimeNanos() <= deadline + DwellAlarms.OVERDUE_GRACE_NANOS)
    }

    @Test fun `driving on ends the looks, by the EXIT or by the first fix out of reach`() {
        twoMovingChecks()
        val calls = location.callCount
        SystemClock.sleep(5_000L)
        exit(fix(speed = 9f, northM = 130.0))
        assertNull(attempt())
        assertEquals("not one more fix", calls, location.callCount)

        twoMovingChecks()
        fire(attempt()!!, fix(speed = 9f, northM = 200.0))
        assertNull(attempt())
        assertTrue(notifications.postedMetas.isEmpty())
    }

    @Test fun `an uncertain EXIT ends no looks`() {
        twoMovingChecks()
        SystemClock.sleep(2_000L)
        exit(fix(speed = 6f, accuracy = 60f, northM = 90.0))
        fire(attempt()!!, null)
        fire(attempt()!!, fix(speed = 5f, northM = 90.0))
        fire(attempt()!!, fix(speed = 0f, northM = 20.0))
        assertFalse(notifications.postedMetas.single().approximate)
    }

    @Test fun `an uncertain EXIT and no fix at the recheck start no looks`() {
        fire(enter(fix(speed = 9.5f, northM = -80.0))!!, fix(speed = 5.9f, northM = -21.0))
        SystemClock.sleep(2_000L)
        exit(fix(speed = 6f, accuracy = 60f, northM = 90.0))
        fire(attempt()!!, null)
        assertNull(attempt())
        assertTrue(notifications.postedMetas.isEmpty())
    }

    @Test fun `without the location permission the looks end`() {
        twoMovingChecks()
        org.robolectric.Shadows.shadowOf(context as android.app.Application)
            .denyPermissions("android.permission.ACCESS_COARSE_LOCATION", "android.permission.ACCESS_FINE_LOCATION")
        fire(attempt()!!, null)
        assertNull(attempt())
        assertTrue(notifications.postedMetas.isEmpty())
    }

    @Test fun `a look without a fix says nothing`() {
        twoMovingChecks()
        fire(attempt()!!, null)
        fire(attempt()!!, fix(accuracy = 80f, speed = 5f))
        fire(attempt()!!, fix(speed = 0f, northM = 20.0))
        assertFalse(notifications.postedMetas.single().approximate)
    }

    @Test fun `no fix at the recheck of a car that was moving is not the end either`() {
        fire(enter(fix(speed = 9.5f, northM = -80.0))!!, fix(speed = 5.9f, northM = -21.0))
        fire(attempt()!!, null)
        fire(attempt()!!, fix(speed = 0f, northM = 25.0))
        assertFalse(notifications.postedMetas.single().approximate)
    }

    /** Standing at the entrance of the parking lot, 85 m from the store, then driving in. */
    @Test fun `during the looks a stop at no store is not the end`() {
        twoMovingChecks()
        fire(attempt()!!, fix(speed = 0f, northM = 85.0))
        assertTrue(notifications.postedMetas.isEmpty())
        val waiting = attempt()!!
        assertTrue("the movement still counts", waiting.motionRecheck && waiting.motionBoundaryNanos > 0L)
        fire(waiting, fix(speed = 0.4f, northM = 30.0))
        assertEquals(1, notifications.postedMetas.size)
    }

    @Test fun `a first check that finds the car standing at no store still ends the attempt`() {
        fire(enter(fix(speed = 9.5f, northM = -90.0))!!, fix(speed = 0f, northM = -85.0))
        assertNull(attempt())
    }

    /** The provider may offer the fix of the last look again: 10 s old, within its 15 s. */
    @Test fun `a look needs a fix newer than the last one`() {
        twoMovingChecks()
        val standing = fix(speed = 0f, northM = 85.0)
        fire(attempt()!!, standing)
        val before = attempt()!!
        SystemClock.sleep(10_000L)
        location.nextFix = standing
        location.highAccuracyFix = { fix(speed = 0f, northM = 20.0) }
        DwellCheckReceiver().onReceive(context, intent(before))
        location.settle()
        assertEquals("the live one decides", 1, notifications.postedMetas.size)
    }

    @Test fun `on foot nothing looks on`() {
        fire(enter(fix(speed = 3.5f, northM = -60.0))!!, fix(speed = 3.6f, northM = -20.0))
        fire(attempt()!!, fix(speed = 3.6f, northM = 20.0))
        assertNull(attempt())
        assertTrue(notifications.postedMetas.isEmpty())
    }

    @Test fun `walking in from a parking space out of reach still gets the alert`() {
        twoMovingChecks()
        fire(attempt()!!, fix(speed = 0f, northM = 90.0))
        Arrival.sawActivity(context, DetectedActivity.WALKING, ActivityTransition.ACTIVITY_TRANSITION_ENTER,
            SystemClock.elapsedRealtimeNanos())
        fire(attempt()!!, fix(speed = 1.4f, northM = 75.0))
        fire(attempt()!!, fix(speed = 1.4f, northM = 50.0))
        assertEquals(1, notifications.postedMetas.size)
    }

    /** Three stores of one lot, given up in the same minute: whichever looks first, one alert. */
    @Test fun `several stores on their way together give one alert`() {
        for ((id, m) in listOf("sub_b" to 20.0, "sub_c" to -20.0)) store.write(MerchantMeta(id, listOf(
            MerchantOption("${id}_m", "Synthetic $id", "Dining", "Synthetic Card", 3.0, lat = north(m), lng = lng)), north(m), lng, 100f))
        val ids = listOf(shop, "sub_b", "sub_c")
        ids.forEach { enter(fix(speed = 9f, northM = -70.0), it); SystemClock.sleep(3_000L) }
        fun next() = ids.mapNotNull(::attempt).minByOrNull { it.scheduledDueElapsedNanos }
        while (ids.any { (attempt(it)?.looks ?: 0) == 0 }) fire(next()!!, fix(speed = 5f, northM = 10.0))
        var guard = 0
        while (next() != null) { fire(next()!!, fix(speed = 0f, northM = 15.0)); check(guard++ < 20) }
        assertEquals(1, notifications.postedMetas.size)
    }

    @Test fun `signing out, a reboot or a replaced area ends the looks`() {
        for (end in listOf({ GeofencePlugin.incrementAccountEpoch(context); Unit }, { BootIdentity.testBootCount = 2 },
            { store.write(store.read(shop)!!.copy(lat = north(5.0))) })) {
            twoMovingChecks()
            val waiting = attempt()!!
            end()
            assertNull(attempt())
            val calls = location.callCount
            fire(waiting, fix(speed = 0f, northM = 25.0))
            assertEquals(calls, location.callCount)
            assertTrue(notifications.postedMetas.isEmpty())
            DwellAlarms.clearAll(context)
        }
    }

    @Test fun `the looks are saved, and an attempt saved before they existed still runs`() {
        twoMovingChecks()
        fire(attempt()!!, fix(speed = 5f))
        val saved = attempt()!!
        assertEquals(2, saved.looks)
        assertEquals(saved, DwellAttempt.fromJson(saved.toJson()))
        val old = org.json.JSONObject(saved.toJson()).apply { remove("looks") }.toString()
        assertEquals("the alarm of 1.0.60's second recheck", 2, DwellAttempt.fromJson(old)!!.alarmIndex)
    }

    @Test fun `a replayed alarm of an earlier look runs nothing`() {
        twoMovingChecks()
        fire(attempt()!!, fix(speed = 5f))
        val waiting = attempt()!!
        SystemClock.sleep(11_000L)
        val calls = location.callCount
        for (index in listOf(1, 2, 3)) DwellCheckReceiver().onReceive(context, intent(waiting, index = index))
        location.settle()
        assertEquals(calls, location.callCount)
        assertEquals(waiting, attempt())
    }

    @Test fun `a big store looks like any other`() {
        writeBigBox()
        twoMovingChecks(big, atM = 1_000.0)
        fire(attempt(big)!!, fix(speed = 1f, northM = 980.0))
        assertEquals(1, notifications.postedMetas.size)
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
        assertTrue(VisitLock.read(context)!!.uncertain)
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
