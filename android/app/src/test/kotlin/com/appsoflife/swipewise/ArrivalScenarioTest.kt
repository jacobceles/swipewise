package com.appsoflife.swipewise

import android.content.Context
import android.content.Intent
import android.location.Location
import android.os.SystemClock
import com.google.android.gms.location.ActivityTransition
import com.google.android.gms.location.ActivityTransitionEvent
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
 * Receiver-level arrival scenarios (store alerts fix 1.0.33). Synthetic places only;
 * every time is relative to the test clock, never a calendar date.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ArrivalScenarioTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val store get() = GeofenceMetadataStore(context)
    private val location = FakeLocationProvider()
    private val notifications = FakeNotificationPoster()
    private val sparse = "scn_sparse"
    private val dense = "scn_dense"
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
        store.write(MerchantMeta(sparse, listOf(
            MerchantOption("scn_shop", "Synthetic Shop", "Dining", "Synthetic Card", 3.0, lat = lat, lng = lng),
        ), lat, lng, 100f, dwellSeconds = MerchantMeta.DEFAULT_DWELL_SECONDS))
        location.install()
        DwellCheckReceiver.notificationPoster = notifications
    }

    @After fun tearDown() {
        DwellAlarms.clearAll(context)
        BootIdentity.testBootCount = null
        location.uninstall()
        DwellCheckReceiver.notificationPoster = DefaultNotificationPoster
    }

    private fun denseMeta(lat: Double = this.lat) = MerchantMeta(dense, listOf(
        MerchantOption("scn_cafe", "Synthetic Cafe", "Dining", "Synthetic Card", 3.0, lat = lat, lng = lng),
    ), lat, lng, 100f, dwellSeconds = ArrivalPolicy.DENSE_MIN_DWELL_SECONDS, dense = true)

    /** [northM] metres north of the shop; [ageMs] old. */
    private fun fix(accuracy: Float = 12f, ageMs: Long = 0, northM: Double = 0.0, speed: Float? = null) =
        Location("synthetic").apply {
            latitude = lat + northM / 111_195.0
            longitude = lng
            this.accuracy = accuracy
            elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos() - ageMs * 1_000_000L
            if (speed != null) this.speed = speed
        }

    private fun activity(type: Int, transition: Int = ActivityTransition.ACTIVITY_TRANSITION_ENTER, agoMs: Long = 0) =
        ActivityState.set(context, type, transition, SystemClock.elapsedRealtimeNanos() - agoMs * 1_000_000L,
            System.currentTimeMillis())

    private fun enter(source: Location?, gid: String = sparse): DwellAttempt {
        MerchantGeofenceReceiver().handleTransition(context, Geofence.GEOFENCE_TRANSITION_ENTER, listOf(gid), source)
        return DwellAlarms.getAttempt(context, gid)!!
    }

    /** Sleeps until [attempt] is due; returns the nanos slept. */
    private fun waitFor(attempt: DwellAttempt): Long {
        val before = SystemClock.elapsedRealtimeNanos()
        val waitNanos = attempt.scheduledDueElapsedNanos - before
        if (waitNanos > 0) SystemClock.sleep((waitNanos + 999_999L) / 1_000_000L)
        return SystemClock.elapsedRealtimeNanos() - before
    }

    private fun deliver(attempt: DwellAttempt) {
        DwellCheckReceiver().onReceive(context, Intent(context, DwellCheckReceiver::class.java).apply {
            action = "com.appsoflife.swipewise.DWELL_CHECK:${attempt.geofenceId}"
            putExtra("token", attempt.token)
            putExtra("recheck_index", attempt.alarmIndex)
            putExtra("next_door", attempt.isNextDoor)
        })
    }

    /**
     * Waits for the alarm, then runs the check; [current] is the SDK's answer, [fresh] the new
     * samples. Fix ages are relative to the alarm unless [keepTimes] (absolute pre-ENTER times).
     */
    private fun fire(attempt: DwellAttempt, current: Location?, fresh: Location? = current, keepTimes: Boolean = false) {
        val slept = waitFor(attempt)
        if (!keepTimes) listOfNotNull(current, fresh.takeIf { it !== current }).forEach { it.elapsedRealtimeNanos += slept }
        location.nextFix = current
        location.highAccuracyFix = { fresh?.let(::Location) }
        deliver(attempt)
        location.settle()
    }

    private fun recheckOf(gid: String = sparse) = DwellAlarms.getAttempt(context, gid)!!.also {
        assertEquals(AttemptPhase.RECHECK_ARMED, it.phase)
    }

    private fun thirdLookOf(gid: String) = DwellAlarms.getAttempt(context, gid)!!.also {
        assertEquals(AttemptPhase.RECHECK2_ARMED, it.phase)
    }

    // --- Motion at ordinary stores (policy 12): a slow fix in reach is the stop ---

    @Test fun `drive-in without a vehicle EXIT posts at the first check once stopped`() {
        activity(DetectedActivity.IN_VEHICLE, agoMs = 60_000)
        val attempt = enter(fix(speed = 6f))
        fire(attempt, fix(speed = 0f))
        assertFalse(notifications.postedMetas.single().approximate)
        assertNull(DwellAlarms.getAttempt(context, sparse))
    }

    @Test fun `drive-in after a vehicle EXIT posts at the first check once stopped`() {
        activity(DetectedActivity.IN_VEHICLE, agoMs = 60_000)
        activity(DetectedActivity.IN_VEHICLE, ActivityTransition.ACTIVITY_TRANSITION_EXIT, agoMs = 5_000)
        val attempt = enter(fix(speed = 6f))
        fire(attempt, fix(speed = 0f))
        assertFalse(notifications.postedMetas.single().approximate)
    }

    // Accepted cost (owner, 2026-12-21): stopped 10 s within reach of a store at a red light or in
    // creeping traffic alerts; driving off at car speed withdraws it.
    @Test fun `red light inside a sparse fence alerts, and driving off withdraws it`() {
        activity(DetectedActivity.IN_VEHICLE, agoMs = 60_000)
        val attempt = enter(fix(speed = 8f, northM = -40.0))
        fire(attempt, fix(speed = 0f, northM = -20.0))
        assertEquals(1, notifications.postedMetas.size)
        SystemClock.sleep(5_000L)
        MerchantGeofenceReceiver().handleTransition(context, Geofence.GEOFENCE_TRANSITION_EXIT, listOf(sparse),
            fix(speed = 12f, northM = 110.0))
        assertTrue(VisitLock.read(context)!!.departed)
    }

    @Test fun `creeping traffic alerts at the first check like a red light`() {
        activity(DetectedActivity.IN_VEHICLE, agoMs = 60_000)
        val attempt = enter(fix(speed = 1.2f, northM = -40.0))
        fire(attempt, fix(speed = 1.2f, northM = -20.0))
        assertEquals(1, notifications.postedMetas.size)
    }

    @Test fun `traffic still moving at the recheck never alerts`() {
        activity(DetectedActivity.IN_VEHICLE, agoMs = 60_000)
        val attempt = enter(fix(speed = 8f, northM = -40.0))
        fire(attempt, fix(speed = 5f, northM = -20.0))
        fire(recheckOf(), fix(speed = 9f, northM = 60.0))
        while (true) fire(DwellAlarms.getAttempt(context, sparse) ?: break, fix(speed = 5f, northM = 60.0))
        assertTrue(notifications.postedMetas.isEmpty())
    }

    @Test fun `a first check rolling below 2 m per s posts`() {
        activity(DetectedActivity.IN_VEHICLE, agoMs = 60_000)
        val attempt = enter(fix(northM = -10.0))
        fire(attempt, fix(speed = 1.5f))
        assertEquals(1, notifications.postedMetas.size)
    }

    @Test fun `a slow motion recheck accepts a 40 m fix as precise`() {
        val attempt = enter(fix(speed = 6f))
        fire(attempt, fix(speed = 4f))
        fire(recheckOf(), fix(accuracy = 40f, speed = 0.5f))
        assertFalse(notifications.postedMetas.single().approximate)
    }

    @Test fun `a slow motion recheck posts anywhere in reach, however far from the first check`() {
        val attempt = enter(fix(speed = 6f, northM = -60.0))
        fire(attempt, fix(speed = 4f, northM = -40.0))
        fire(recheckOf(), fix(speed = 0.5f, northM = 60.0))
        assertFalse(notifications.postedMetas.single().approximate)
    }

    @Test fun `a recheck fix older than newer motion is rejected`() {
        val attempt = enter(fix(speed = 6f))
        fire(attempt, fix(speed = 4f))
        val recheck = recheckOf()
        waitFor(recheck)
        RecentMotionStore.observe(context, fix(speed = 5f).observation())
        fire(recheck, fix(northM = 5.0, ageMs = 2_000))
        assertTrue(notifications.postedMetas.isEmpty())
    }

    // Field case (2026-12): a recheck owed to displacement alone posted 104 m from the centre.
    // Policy 12 drops displacement at ordinary stores: a fix without a speed is judged on its own.
    @Test fun `displacement alone no longer holds back an ordinary store`() {
        val attempt = enter(fix(northM = -60.0))
        fire(attempt, fix(northM = 20.0)) // 80 m in 10 s, no reported speed
        assertFalse(notifications.postedMetas.single().approximate)
    }

    @Test fun `walking then STILL after motion still proves the stop more than 120 s later`() {
        store.write(store.read(sparse)!!.copy(dwellSeconds = 120))
        RecentMotionStore.observe(context, fix(speed = 5f).observation())
        SystemClock.sleep(1_000L)
        activity(DetectedActivity.WALKING)
        SystemClock.sleep(1_000L)
        activity(DetectedActivity.STILL)
        SystemClock.sleep(48_000L) // the motion sample is 50 s before ENTER: still this attempt's motion
        val attempt = enter(null)
        fire(attempt, fix(speed = 0f)) // STILL is 168 s old, with no newer transition
        assertFalse(notifications.postedMetas.single().approximate)
    }

    @Test fun `walking then STILL after motion proves the stop with a fix that has no speed`() {
        RecentMotionStore.observe(context, fix(speed = 5f).observation())
        SystemClock.sleep(1_000L)
        activity(DetectedActivity.WALKING)
        SystemClock.sleep(1_000L)
        activity(DetectedActivity.STILL)
        val attempt = enter(null)
        fire(attempt, fix())
        assertFalse(notifications.postedMetas.single().approximate)
    }

    @Test fun `stale fast fix after ENTER arms a recheck that posts once stationary`() {
        store.write(store.read(sparse)!!.copy(dwellSeconds = 60))
        val attempt = enter(null)
        fire(attempt, fix(ageMs = 20_000, speed = 4f))
        assertTrue(notifications.postedMetas.isEmpty())
        fire(recheckOf(), fix(speed = 0f))
        assertFalse(notifications.postedMetas.single().approximate)
    }

    // --- Dense: STILL, null speed, timing ---

    @Test fun `walking past a dense storefront never alerts`() {
        store.write(denseMeta())
        activity(DetectedActivity.WALKING)
        val attempt = enter(fix(speed = 1.4f, northM = -60.0), dense)
        fire(attempt, fix(speed = 1.4f, northM = 24.0))
        assertTrue(notifications.postedMetas.isEmpty())
        fire(recheckOf(dense), fix(speed = 1.4f, northM = 66.0))
        fire(thirdLookOf(dense), fix(speed = 1.4f, northM = 87.0))
        assertTrue(notifications.postedMetas.isEmpty())
        assertNull(DwellAlarms.getAttempt(context, dense))
    }

    @Test fun `crosswalk wait in a dense area never alerts`() {
        store.write(denseMeta())
        activity(DetectedActivity.WALKING)
        val attempt = enter(fix(speed = 1.4f, northM = -50.0), dense)
        SystemClock.sleep(30_000L)
        activity(DetectedActivity.STILL)
        SystemClock.sleep(20_000L)
        activity(DetectedActivity.WALKING)
        fire(attempt, fix(northM = 20.0))
        assertTrue(notifications.postedMetas.isEmpty())
        // No speed reading: the walk away alone must stop it.
        fire(recheckOf(dense), fix(northM = 60.0))
        assertTrue(notifications.postedMetas.isEmpty())
    }

    /** All three looks with fixes too rough to pair: only STILL can prove the stop. */
    private fun fireRough(attempt: DwellAttempt, speed: Float? = null) {
        fire(attempt, fix(accuracy = 30f, speed = speed))
        fire(recheckOf(dense), fix(accuracy = 30f, speed = speed))
        assertTrue(notifications.postedMetas.isEmpty())
        fire(thirdLookOf(dense), fix(accuracy = 30f, speed = speed))
    }

    @Test fun `indoor dense stop with null speed alerts at the third look`() {
        store.write(denseMeta())
        val attempt = enter(null, dense)
        SystemClock.sleep(10_000L)
        activity(DetectedActivity.STILL)
        fireRough(attempt)
        assertFalse(notifications.postedMetas.single().approximate)
    }

    @Test fun `dense STILL 105 s old still proves a stop`() {
        store.write(denseMeta())
        activity(DetectedActivity.STILL, agoMs = 70_000) // the entry fix is 40 s old: STILL is 30 s before it
        val attempt = enter(fix(ageMs = 40_000), dense)
        fireRough(attempt, speed = 0f)
        assertFalse(notifications.postedMetas.single().approximate)
    }

    @Test fun `dense STILL more than 30 s before the entry fix cannot pass alone`() {
        store.write(denseMeta())
        activity(DetectedActivity.STILL, agoMs = 71_000)
        val attempt = enter(fix(ageMs = 40_000), dense)
        fireRough(attempt, speed = 0f)
        assertTrue(notifications.postedMetas.isEmpty())
    }

    @Test fun `train STILL before ENTER then fast movement is not a dense stop`() {
        store.write(denseMeta())
        activity(DetectedActivity.STILL, agoMs = 20_000)
        val attempt = enter(fix(speed = 15f), dense)
        fireRough(attempt, speed = 0f)
        assertTrue(notifications.postedMetas.isEmpty())
    }

    @Test fun `dense check with no fix gets its two rechecks`() {
        store.write(denseMeta())
        val attempt = enter(fix(), dense)
        fire(attempt, null)
        assertTrue(notifications.postedMetas.isEmpty())
        fire(recheckOf(dense), null)
        fire(thirdLookOf(dense), null)
        assertTrue(notifications.postedMetas.isEmpty())
        assertNull(DwellAlarms.getAttempt(context, dense))
    }

    @Test fun `dense pair 25 s apart at 22 m accuracy and 15 m drift is a stop`() {
        store.write(denseMeta())
        val attempt = enter(null, dense)
        fire(attempt, fix(accuracy = 22f))
        val recheck = recheckOf(dense)
        assertEquals(10 * second, recheck.scheduledDueElapsedNanos - SystemClock.elapsedRealtimeNanos())
        fire(recheck, fix(accuracy = 22f, northM = 8.0))
        val third = thirdLookOf(dense)
        assertEquals(15 * second, third.scheduledDueElapsedNanos - SystemClock.elapsedRealtimeNanos())
        fire(third, fix(accuracy = 22f, northM = 15.0))
        assertFalse(notifications.postedMetas.single().approximate)
    }

    @Test fun `dense ENTER waits 10 s`() {
        store.write(denseMeta())
        assertEquals(10, ArrivalPolicy.DENSE_MIN_DWELL_SECONDS)
        val attempt = enter(fix(), dense)
        assertEquals(10 * second, attempt.scheduledDueElapsedNanos - attempt.createdAtElapsedNanos)
    }

    // --- Location: one acquisition for every check ---

    @Test fun `sparse first check accepts a cached fix up to 120 s and then asks for new samples`() {
        val attempt = enter(null)
        fire(attempt, null, fix())
        assertEquals(listOf(120_000L), location.requestedMaxAges)
        assertEquals(2_500L, location.lastDuration)
        val updates = location.lastUpdatesRequest!!
        assertEquals(0L, updates.maxUpdateAgeMillis)
        assertEquals(Int.MAX_VALUE, updates.maxUpdates)
        assertFalse(notifications.postedMetas.single().approximate)
    }

    @Test fun `rechecks and dense checks accept cached fixes up to 15 s`() {
        store.write(denseMeta())
        fire(enter(fix(), dense), fix(accuracy = 80f))
        fire(recheckOf(dense), fix(accuracy = 80f))
        assertEquals(listOf(15_000L, 15_000L), location.requestedMaxAges)
    }

    @Test fun `sparse coarse first fix is rechecked`() {
        val attempt = enter(null)
        fire(attempt, fix(accuracy = 80f))
        recheckOf()
        assertTrue(notifications.postedMetas.isEmpty())
    }

    @Test fun `pre-ENTER moving cached fix on a sparse first check arms the recheck`() {
        val attempt = enter(fix(ageMs = 20_000))
        val moving = fix(ageMs = 5_000, speed = 6f).apply { elapsedRealtimeNanos = attempt.entryReceiptNanos - 5 * second }
        fire(attempt, moving, null, keepTimes = true)
        recheckOf()
        assertTrue(notifications.postedMetas.isEmpty())
    }

    @Test fun `pre-ENTER cached fix outside the fence on a sparse first check rejects at once`() {
        val attempt = enter(fix(ageMs = 20_000))
        val outside = fix(northM = 300.0).apply { elapsedRealtimeNanos = attempt.entryReceiptNanos - 5 * second }
        fire(attempt, outside, null, keepTimes = true)
        assertNull(DwellAlarms.getAttempt(context, sparse))
        assertTrue(notifications.postedMetas.isEmpty())
    }

    @Test fun `15 s and 120 s checks never share a location request in either order`() {
        store.write(denseMeta(lat + 0.002))
        for (denseFirst in listOf(false, true)) {
            DwellAlarms.clearAll(context)
            location.requestedMaxAges.clear()
            val s = DwellAlarms.arm(context, sparse, 15)!!
            val d = DwellAlarms.arm(context, dense, 15)!!
            waitFor(s)
            location.nextFix = fix()
            location.highAccuracyFix = null
            if (denseFirst) { deliver(d); deliver(s) } else { deliver(s); deliver(d) }
            location.settle()
            val expected = if (denseFirst) listOf(15_000L, 120_000L) else listOf(120_000L, 15_000L)
            assertEquals("denseFirst=$denseFirst", expected, location.requestedMaxAges)
        }
    }

    // --- Approximate support from a check's own fixes (1.0.38) ---

    private fun uncertainExit(gid: String = sparse) {
        MerchantGeofenceReceiver().handleTransition(context, Geofence.GEOFENCE_TRANSITION_EXIT, listOf(gid), null)
        assertTrue(DwellAlarms.getAttempt(context, gid)!!.quarantineNanos > 0L)
    }

    @Test fun `late ENTER coarse check fix supports advice after the recheck times out`() {
        val attempt = enter(null)
        fire(attempt, fix(accuracy = 65f), null)
        assertTrue(notifications.postedMetas.isEmpty())
        fire(recheckOf(), null)
        assertTrue(notifications.postedMetas.single().approximate)
    }

    @Test fun `cached fix sampled before a late ENTER supports advice at the first check`() {
        val attempt = enter(null)
        waitFor(attempt)
        val cached = fix(accuracy = 25f, ageMs = 30_000)
        assertTrue(cached.elapsedRealtimeNanos <= attempt.entryReceiptNanos)
        fire(attempt, cached, null, keepTimes = true)
        assertTrue(notifications.postedMetas.single().approximate)
        assertNull(DwellAlarms.getAttempt(context, sparse))
    }

    @Test fun `a check fix older than 60 s never supports advice`() {
        val attempt = enter(null)
        waitFor(attempt)
        fire(attempt, fix(accuracy = 25f, ageMs = 70_000), null, keepTimes = true)
        assertTrue(notifications.postedMetas.isEmpty())
        fire(recheckOf(), null)
        assertTrue(notifications.postedMetas.isEmpty())
    }

    @Test fun `an 80 m check fix never supports advice`() {
        fire(enter(null), fix(accuracy = 80f), null)
        assertTrue(notifications.postedMetas.isEmpty())
        fire(recheckOf(), null)
        assertTrue(notifications.postedMetas.isEmpty())
    }

    @Test fun `a newer check fix keeps 50 s old ENTER support alive past the recheck`() {
        store.write(store.read(sparse)!!.copy(dwellSeconds = 60))
        val entry = fix(accuracy = 25f, ageMs = 50_000)
        val attempt = enter(entry)
        assertNotNull(attempt.supportingObservation)
        fire(attempt, fix(accuracy = 65f), null)
        fire(recheckOf(), null)
        assertTrue(SystemClock.elapsedRealtimeNanos() - entry.elapsedRealtimeNanos > 120 * second)
        assertTrue(notifications.postedMetas.single().approximate)
    }

    @Test fun `an older check fix never replaces newer support`() {
        val attempt = enter(fix(accuracy = 25f))
        waitFor(attempt)
        val older = fix(accuracy = 65f).apply { elapsedRealtimeNanos = attempt.entryReceiptNanos - 6 * second }
        fire(attempt, older, fix(accuracy = 80f), keepTimes = true)
        assertEquals(attempt.supportingObservation, recheckOf().supportingObservation)
    }

    @Test fun `late ENTER pre-ENTER outside fix outvotes an older pre-ENTER inside fix`() {
        val attempt = enter(null)
        waitFor(attempt)
        val receipt = attempt.entryReceiptNanos
        val inside = fix(accuracy = 60f).apply { elapsedRealtimeNanos = receipt - 5 * second }
        val outside = fix(accuracy = 20f, northM = 150.0).apply { elapsedRealtimeNanos = receipt }
        assertTrue(SystemClock.elapsedRealtimeNanos() - inside.elapsedRealtimeNanos < 60 * second)
        fire(attempt, inside, outside, keepTimes = true)
        assertTrue(notifications.postedMetas.isEmpty())
        fire(recheckOf(), null)
        assertTrue(notifications.postedMetas.isEmpty())
    }

    @Test fun `a pre-ENTER outside fix after ENTER support rejects before a newer inside fix can support`() {
        val attempt = enter(fix(accuracy = 60f, ageMs = 10_000))
        assertNotNull(attempt.supportingObservation)
        waitFor(attempt)
        val receipt = attempt.entryReceiptNanos
        val outside = fix(accuracy = 20f, northM = 150.0).apply { elapsedRealtimeNanos = receipt - 5 * second }
        val inside = fix(accuracy = 60f).apply { elapsedRealtimeNanos = receipt + 5 * second }
        fire(attempt, outside, inside, keepTimes = true)
        assertNull(DwellAlarms.getAttempt(context, sparse))
        assertTrue(notifications.postedMetas.isEmpty())
    }

    @Test fun `next-door checks never promote support`() {
        val attempt = DwellAlarms.arm(context, sparse, 15, nextDoor = true, confirmation = true)!!
        fire(attempt, fix(accuracy = 65f), null)
        assertNull(recheckOf().supportingObservation)
    }

    @Test fun `quarantined, dense and moving checks never promote support`() {
        val attempt = enter(null)
        SystemClock.sleep(1_000L)
        uncertainExit()
        SystemClock.sleep(1_000L)
        fire(attempt, fix(accuracy = 65f), null)
        assertNull(recheckOf().supportingObservation)

        DwellAlarms.clearAll(context)
        store.write(denseMeta())
        fire(enter(null, dense), fix(accuracy = 65f), null)
        assertNull(recheckOf(dense).supportingObservation)

        DwellAlarms.clearAll(context)
        val moving = enter(null)
        waitFor(moving)
        fire(moving, fix(accuracy = 25f, ageMs = 30_000, speed = 3f), null, keepTimes = true)
        assertNull(recheckOf().supportingObservation)
        assertTrue(notifications.postedMetas.isEmpty())
    }

    @Test fun `late ENTER first check without any fix rechecks and a precise recheck posts`() {
        fire(enter(null), null)
        assertTrue(notifications.postedMetas.isEmpty())
        fire(recheckOf(), fix(accuracy = 15f))
        assertFalse(notifications.postedMetas.single().approximate)
    }

    // Policy 12: losing the sky after driving in is missing support, not motion: one recheck,
    // and without support it still ends as refused for driving.
    @Test fun `driving first check without a fix rechecks once, then refuses without support`() {
        activity(DetectedActivity.IN_VEHICLE, agoMs = 60_000)
        fire(enter(null), null)
        val recheck = recheckOf()
        assertEquals(10L, (recheck.scheduledDueElapsedNanos - SystemClock.elapsedRealtimeNanos() + second / 2) / second)
        fire(recheck, null)
        assertNull(DwellAlarms.getAttempt(context, sparse))
        assertTrue(notifications.postedMetas.isEmpty())
    }

    @Test fun `ENTER support and a first check timeout post advice at once`() {
        fire(enter(fix(accuracy = 25f)), null)
        assertTrue(notifications.postedMetas.single().approximate)
        assertNull(DwellAlarms.getAttempt(context, sparse))
    }

    // --- A fix too poor to decide on that still shows the phone leaving ---

    /** At the door with a good fix, then only [seen] at the check and [later] at the recheck. */
    private fun leaving(seen: Location?, later: Location? = seen?.let { fix(it.accuracy, northM = (it.latitude - lat) * 111_195.0) }): List<MerchantMeta> {
        fire(enter(fix(accuracy = 12f)), seen, null)
        if (DwellAlarms.getAttempt(context, sparse) != null) fire(recheckOf(), later, null)
        return notifications.postedMetas
    }

    @Test fun `no advice for someone two poor fixes show walking away`() = assertTrue(leaving(fix(accuracy = 60f, northM = 90.0)).isEmpty())
    @Test fun `a poor fix no farther than it can be off is not leaving`() = assertTrue(leaving(fix(accuracy = 60f, northM = 55.0)).single().approximate)
    @Test fun `a poor fix at the store is not leaving`() = assertTrue(leaving(fix(accuracy = 80f)).single().approximate)
    @Test fun `no fix at all is not leaving`() = assertTrue(leaving(null).single().approximate)

    /** One jump of an indoor fix, then no sky: someone walking away outdoors would have had one. */
    @Test fun `one poor fix far off costs a recheck, not the alert`() =
        assertTrue(leaving(fix(accuracy = 60f, northM = 90.0), later = null).single().approximate)

    @Test fun `back at the store on the recheck, it alerts`() =
        assertFalse(leaving(fix(accuracy = 60f, northM = 90.0), later = fix(accuracy = 10f)).single().approximate)

    /** A second shop of the same store area. */
    private fun shopAt(northM: Double) = store.read(sparse)!!.let { meta ->
        store.write(meta.copy(options = meta.options + meta.options.single().copy(merchantId = "scn_next", lat = lat + northM / 111_195.0)))
    }

    /** Parked at one shop of a plaza, walked to another: an arrival there, not a departure. */
    @Test fun `walking on to another shop is not leaving`() {
        shopAt(90.0)
        assertTrue(leaving(fix(accuracy = 60f, northM = 90.0)).single().options.any { it.merchantId == "scn_next" })
    }

    /** Too rough to say it is at the other one, and surely no longer at the first. */
    @Test fun `a fix too rough for advice never renews the first shop's`() {
        shopAt(90.0)
        assertTrue(leaving(fix(accuracy = 80f, northM = 99.0)).isEmpty())
    }

    /** From just before the late ENTER. */
    @Test fun `a fix from before the ENTER that shows leaving earns the recheck`() {
        val attempt = enter(fix(accuracy = 12f, ageMs = 20_000))
        waitFor(attempt)
        fire(attempt, fix(accuracy = 60f, ageMs = 15_000, northM = 90.0), null, keepTimes = true)
        assertTrue(notifications.postedMetas.isEmpty())
        fire(recheckOf(), fix(accuracy = 10f))
        assertFalse(notifications.postedMetas.single().approximate)
    }

    @Test fun `moving away is measured at one store, from valid fixes in order`() {
        fun seen(northM: Double, accuracy: Float = 60f, ageMs: Long = 0) = fix(accuracy, ageMs, northM).observation()
        val support = seen(0.0, 12f, 5_000)
        assertTrue(ArrivalEvidence.movedAway(context, support, seen(75.0)))
        assertFalse(ArrivalEvidence.movedAway(context, support, seen(55.0)))
        assertFalse("older than the support", ArrivalEvidence.movedAway(context, support, seen(75.0, ageMs = 6_000)))
        assertFalse("nothing seen", ArrivalEvidence.movedAway(context, support, null))
        assertFalse("no usable position", ArrivalEvidence.movedAway(context, support, seen(75.0).copy(lat = Double.NaN)))
        assertFalse("walking toward it", ArrivalEvidence.movedAway(context, seen(90.0, 12f, 5_000), seen(0.0)))
        assertTrue("the support's own blur counts", !ArrivalEvidence.movedAway(context, seen(0.0, 80f, 5_000), seen(75.0, 20f)))
        // Another store right there does not hide that it left the first one.
        assertFalse(ArrivalEvidence.atAStore(context, seen(75.0)))
        shopAt(75.0)
        assertTrue(ArrivalEvidence.movedAway(context, support, seen(75.0)))
        assertTrue(ArrivalEvidence.atAStore(context, seen(75.0)))
        store.clear()
        assertFalse("no store known", ArrivalEvidence.movedAway(context, support, seen(75.0)))
    }

    /** A plaza's own pin, mid-lot and 80 m wide, holds both the shop and the far end of the lot. */
    @Test fun `walking away from a shop shows, whatever the pin of its plaza says`() {
        store.write(store.read(sparse)!!.let { meta -> meta.copy(options = meta.options + meta.options.single().copy(
            merchantId = "scn_plaza", plaza = true, footprintM = 80.0, lat = lat + 40.0 / 111_195.0)) })
        fun seen(northM: Double, accuracy: Float, ageMs: Long = 0) = fix(accuracy, ageMs, northM).observation()
        assertTrue(ArrivalEvidence.movedAway(context, seen(0.0, 12f, 5_000), seen(90.0, 60f)))
        // Past the shop and out of the pin's circle, but no farther from the shop.
        assertFalse(ArrivalEvidence.movedAway(context, seen(50.0, 12f, 5_000), seen(-60.0, 13f)))
    }

    @Test fun `sparse coarse recheck accepts a 25 s old post-ENTER fix`() {
        val attempt = enter(null)
        fire(attempt, fix(accuracy = 80f), null)
        val recheck = recheckOf()
        waitFor(recheck)
        val cached = fix(accuracy = 15f, ageMs = 25_000)
        assertTrue(cached.elapsedRealtimeNanos > attempt.entryReceiptNanos)
        fire(recheck, cached, null, keepTimes = true)
        assertEquals(listOf(120_000L, 120_000L), location.requestedMaxAges)
        assertFalse(notifications.postedMetas.single().approximate)
    }

    @Test fun `sparse recheck never accepts a cached fix from before ENTER as precise`() {
        val attempt = enter(null)
        fire(attempt, fix(accuracy = 80f), null)
        val recheck = recheckOf()
        waitFor(recheck)
        val cached = fix(accuracy = 15f).apply { elapsedRealtimeNanos = attempt.entryReceiptNanos - second }
        location.lastUpdatesRequest = null
        fire(recheck, cached, null, keepTimes = true)
        assertEquals(listOf(120_000L, 120_000L), location.requestedMaxAges)
        assertNotNull("the cached pre-ENTER fix is refused: new samples are requested", location.lastUpdatesRequest)
        // At most approximate: still young (policy 12's 10 s steps), it may only support uncertain advice.
        assertTrue(notifications.postedMetas.none { !it.approximate })
    }

    @Test fun `motion and quarantined rechecks ask for 15 s fixes`() {
        fire(enter(fix(northM = -60.0)), fix(speed = 4f)) // a moving first check
        val motion = recheckOf()
        assertTrue(motion.motionRecheck)
        fire(motion, fix())
        assertEquals(listOf(120_000L, 15_000L), location.requestedMaxAges)

        DwellAlarms.clearAll(context)
        location.requestedMaxAges.clear()
        val attempt = enter(null)
        SystemClock.sleep(1_000L)
        uncertainExit()
        fire(attempt, null)
        fire(recheckOf(), null)
        assertEquals(listOf(15_000L, 15_000L), location.requestedMaxAges)
    }

    // Policy 12: an IN_VEHICLE reading alone no longer asks a calm recheck for a 15 s fix.
    @Test fun `driving alone keeps a calm recheck's 120 s fix age`() {
        activity(DetectedActivity.IN_VEHICLE, agoMs = 60_000)
        fire(enter(null), fix(accuracy = 80f), null)
        fire(recheckOf(), fix(accuracy = 15f, speed = 0f))
        assertEquals(listOf(120_000L, 120_000L), location.requestedMaxAges)
    }

    // --- Mall visit lock ---

    @Test fun `outlet mall A then unstable B, and C still confirms`() {
        val bLat = lat + 0.0006
        val cLat = lat - 0.0006
        store.write(store.read(sparse)!!.copy(options = listOf(
            MerchantOption("mall_a", "Synthetic A", "Retail", "Card A", 2.0, lat = lat, lng = lng),
            MerchantOption("mall_b", "Synthetic B", "Retail", "Card B", 2.0, lat = bLat, lng = lng),
            MerchantOption("mall_c", "Synthetic C", "Retail", "Card C", 2.0, lat = cLat, lng = lng),
        )))
        VisitLock.write(context, visitAt(lat, lng, "mall_a", fence = sparse))
        val atB = { acc: Float -> fix(accuracy = acc, northM = 0.0006 * 111_195.0) }
        val atC = { acc: Float -> fix(accuracy = acc, northM = -0.0006 * 111_195.0) }

        fire(enter(null), atB(30f))
        fire(DwellAlarms.getAttempt(context, sparse)!!, atB(30f))
        fire(recheckOf(), atB(30f))
        assertTrue(notifications.postedMetas.isEmpty())

        fire(enter(null), atC(10f))
        val confirmation = DwellAlarms.getAttempt(context, sparse)!!
        assertTrue(confirmation.confirmation)
        fire(confirmation, atC(10f))
        assertEquals("mall_c", notifications.postedMetas.single().primary.merchantId)
    }

    @Test fun `walking then still arms the next door check after the confirmation delay`() {
        store.write(denseMeta())
        VisitLock.write(context, visitAt(lat, lng, "scn_cafe", fence = dense))
        val now = SystemClock.elapsedRealtimeNanos()
        ActivityTransitionReceiver().handleTransitions(context, listOf(
            ActivityTransitionEvent(DetectedActivity.WALKING, ActivityTransition.ACTIVITY_TRANSITION_ENTER, now - 2 * second),
            ActivityTransitionEvent(DetectedActivity.STILL, ActivityTransition.ACTIVITY_TRANSITION_ENTER, now - second),
        ), now)
        val attempt = DwellAlarms.getAttempt(context, dense)
        assertNotNull(attempt)
        assertTrue(attempt!!.isNextDoor)
        assertEquals(DwellCheckReceiver.confirmationSeconds(denseMeta()) * second,
            attempt.scheduledDueElapsedNanos - attempt.createdAtElapsedNanos)
    }
}
