package com.appsoflife.swipewise

import android.app.Application
import android.content.Context
import android.content.Intent
import android.location.Location
import android.os.SystemClock
import com.google.android.gms.location.ActivityTransition
import com.google.android.gms.location.DetectedActivity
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ContextArrivalTest {
    private lateinit var context: Context
    private val provider = FakeLocationProvider()
    private val poster = FakeNotificationPoster()
    private val gid = "context_fence"
    private val lat = 40.5014
    private val lng = -74.8549
    private val fence = FenceGeometry(lat, lng, 100f)
    private val second = 1_000_000_000L

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        shadowOf(context as Application).grantPermissions(
            "android.permission.ACCESS_COARSE_LOCATION", "android.permission.ACCESS_FINE_LOCATION",
        )
        SystemClock.sleep(1_000_000L)
        BootIdentity.testBootCount = 1
        GeofencePlugin.accountEpoch = 1
        DwellAlarms.clearAll(context)
        GeofenceMetadataStore(context).clear()
        ActivityState.clear(context)
        resetArrivalPersistence(context)
        provider.install()
        DwellCheckReceiver.notificationPoster = poster
    }

    @After
    fun tearDown() {
        DwellAlarms.clearAll(context)
        BootIdentity.testBootCount = null
        provider.uninstall()
        DwellCheckReceiver.notificationPoster = DefaultNotificationPoster
    }

    private val denseWait = ArrivalPolicy.DENSE_MIN_DWELL_SECONDS
    private val denseRecheck = 30

    private fun metadata(dense: Boolean = true, dwell: Int = denseWait, category: String = "Dining") = MerchantMeta(
        geofenceId = gid,
        options = listOf(MerchantOption(
            merchantId = "context_store", name = "Context Store", category = category,
            bestCardName = "Card", bestRate = 4.0, lat = lat, lng = lng,
        )),
        lat = lat, lng = lng, radiusM = 100f, dwellSeconds = dwell, dense = dense,
    )

    private fun location(at: Long = SystemClock.elapsedRealtimeNanos(), accuracy: Float = 8f, speed: Float? = null) =
        Location("fused").apply {
            latitude = lat
            longitude = lng
            this.accuracy = accuracy
            elapsedRealtimeNanos = at
            time = System.currentTimeMillis()
            if (speed != null) this.speed = speed
        }

    private fun observation(at: Long, accuracy: Float = 8f, speed: Float? = null) =
        FixObservation(lat, lng, accuracy, at, speed)

    private fun intent(token: Long, recheck: Boolean = false, index: Int = if (recheck) 1 else 0) = Intent(context, DwellCheckReceiver::class.java).apply {
        action = "com.appsoflife.swipewise.DWELL_CHECK:$gid"
        putExtra("token", token)
        putExtra("recheck_index", index)
    }

    private fun evaluate(current: FixObservation, prior: FixObservation?, activity: ActivityObservation? = null,
                         recheck: Boolean = false, dense: Boolean = true, entryFix: Long = 0L): ArrivalVerdict =
        ArrivalPolicy.evaluate(current, prior, fence, activity, recheck,
            nowElapsedNanos = SystemClock.elapsedRealtimeNanos(), dense = dense, entryFixNanos = entryFix).verdict

    @Test
    fun `density round trips and changes invalidate attempts and registration hashes`() {
        val store = GeofenceMetadataStore(context)
        val sparse = metadata(dense = false, dwell = 30)
        store.write(sparse)
        assertEquals(false, store.read(gid)!!.dense)
        val attempt = DwellAlarms.arm(context, gid, 30)!!
        store.write(metadata())
        assertEquals(true, store.read(gid)!!.dense)
        assertNull(DwellAlarms.validateAttempt(context, gid, attempt.token))
        val zone = mapOf<String, Any?>("geofence_id" to gid, "lat" to lat, "lng" to lng,
            "radius_m" to 100, "dwell_seconds" to denseWait,
            "options" to listOf(mapOf("merchant_id" to "context_store")))
        assertTrue(GeofencePlugin.registrationSignature(listOf(zone), null) !=
            GeofencePlugin.registrationSignature(listOf(zone + ("dense" to true)), null))
    }

    @Test
    fun `vehicle exit never bypasses dense stop verification`() {
        val now = SystemClock.elapsedRealtimeNanos()
        val exit = ActivityObservation(DetectedActivity.IN_VEHICLE,
            ActivityTransition.ACTIVITY_TRANSITION_EXIT, now)
        assertEquals(ArrivalVerdict.RECHECK, evaluate(observation(now, speed = 1.3f), null, exit))
        assertEquals(ArrivalVerdict.REJECT, evaluate(observation(now, speed = 1.3f), null, exit, recheck = true))
    }

    @Test
    fun `dense stop accepts an independent pair or STILL with a low or unknown speed`() {
        val now = SystemClock.elapsedRealtimeNanos()
        assertEquals(ArrivalVerdict.VERIFIED, evaluate(observation(now), observation(now - 40 * second)))
        val still = ActivityObservation(DetectedActivity.STILL, ActivityTransition.ACTIVITY_TRANSITION_ENTER, now)
        assertEquals(ArrivalVerdict.VERIFIED, evaluate(observation(now, speed = 0.2f), null, still))
        assertEquals(ArrivalVerdict.VERIFIED, evaluate(observation(now), null, still))
        assertEquals(ArrivalVerdict.RECHECK, evaluate(observation(now, speed = 0.6f), null, still))
        // STILL has no expiry, but alone it must not predate the entry fix by more than 30 s.
        val oldStill = still.copy(elapsedRealtimeNanos = now - 130 * second)
        assertEquals(ArrivalVerdict.VERIFIED, evaluate(observation(now), null, oldStill, entryFix = now - 100 * second))
        assertEquals(ArrivalVerdict.RECHECK, evaluate(observation(now), null, oldStill, entryFix = now - 99 * second))
    }

    @Test
    fun `dense walking and duplicate cached sample cannot qualify`() {
        val now = SystemClock.elapsedRealtimeNanos()
        val walking = ActivityObservation(DetectedActivity.WALKING, ActivityTransition.ACTIVITY_TRANSITION_ENTER, now)
        assertEquals(ArrivalVerdict.RECHECK, evaluate(observation(now, speed = 1.3f), null, walking))
        assertEquals(ArrivalVerdict.RECHECK, evaluate(observation(now), observation(now - 40 * second), walking))
        val olderWalking = walking.copy(elapsedRealtimeNanos = now - 90 * second)
        assertEquals(ArrivalVerdict.VERIFIED, evaluate(observation(now), observation(now - 40 * second), olderWalking))
        val same = observation(now - 10 * second)
        assertEquals(ArrivalVerdict.RECHECK, evaluate(same, same))
        assertEquals(ArrivalVerdict.REJECT, evaluate(same, same, recheck = true))
    }

    @Test
    fun `dense stale fix verifies only as the second of a pair 25 s apart`() {
        val now = SystemClock.elapsedRealtimeNanos()
        val current = observation(now - 60 * second)
        assertEquals(ArrivalVerdict.VERIFIED, evaluate(current, observation(now - 85 * second)))
        val prior = observation(now - 84 * second)
        assertEquals(ArrivalVerdict.RECHECK, evaluate(current, prior))
        assertEquals(ArrivalVerdict.REJECT, evaluate(current, prior, recheck = true))
    }

    @Test
    fun `dense real enter waits 10 seconds and rechecks after 10 and 15 more`() {
        GeofenceMetadataStore(context).write(metadata())
        MerchantGeofenceReceiver().handleTransition(context, Geofence.GEOFENCE_TRANSITION_ENTER, listOf(gid), null)
        val attempt = DwellAlarms.getAttempt(context, gid)!!
        assertEquals(10 * second, attempt.scheduledDueElapsedNanos - attempt.createdAtElapsedNanos)
        assertEquals(160 * second, attempt.deadlineElapsedNanos - attempt.createdAtElapsedNanos)
        val receiver = DwellCheckReceiver()
        SystemClock.sleep(8_000L)
        receiver.receive(context, intent(attempt.token), provider)
        assertEquals(0, provider.callCount)
        assertTrue(poster.postedMetas.isEmpty())
        SystemClock.sleep(2_000L)
        provider.nextFix = location(accuracy = 15f)
        receiver.receive(context, intent(attempt.token), provider)
        val recheck = DwellAlarms.getAttempt(context, gid)!!
        assertEquals(AttemptPhase.RECHECK_ARMED, recheck.phase)
        assertEquals(attempt.token, recheck.token)
        assertEquals(attempt.deadlineElapsedNanos, recheck.deadlineElapsedNanos)
        assertEquals(10 * second, recheck.scheduledDueElapsedNanos - SystemClock.elapsedRealtimeNanos())
        assertTrue(poster.postedMetas.isEmpty())
        SystemClock.sleep(10_000L)
        provider.nextFix = location(accuracy = 15f)
        receiver.receive(context, intent(attempt.token, recheck = true), provider)
        val third = DwellAlarms.getAttempt(context, gid)!!
        assertEquals(AttemptPhase.RECHECK2_ARMED, third.phase)
        assertEquals(attempt.deadlineElapsedNanos, third.deadlineElapsedNanos)
        assertEquals(15 * second, third.scheduledDueElapsedNanos - SystemClock.elapsedRealtimeNanos())
        assertTrue(poster.postedMetas.isEmpty())
        SystemClock.sleep(15_000L)
        provider.nextFix = location(accuracy = 15f)
        receiver.receive(context, intent(attempt.token, index = 2), provider)
        assertEquals(1, poster.postedMetas.size)
        assertNull(DwellAlarms.getAttempt(context, gid))
    }

    @Test
    fun `dense next door confirmation and recheck fit independent sample window`() {
        GeofenceMetadataStore(context).write(metadata())
        VisitLock.write(context, visitAt(lat, lng, "old_store", fence = "old_fence"))
        val attempt = DwellAlarms.arm(context, gid, denseWait)!!
        SystemClock.sleep(35_000L) // a late alarm: STILL alone needs a fix 25 s after the ENTER
        ActivityState.set(context, DetectedActivity.STILL, ActivityTransition.ACTIVITY_TRANSITION_ENTER,
            SystemClock.elapsedRealtimeNanos(), System.currentTimeMillis())
        provider.nextFix = location(speed = 0f)
        val receiver = DwellCheckReceiver()
        receiver.receive(context, intent(attempt.token), provider)
        val confirmation = DwellAlarms.getAttempt(context, gid)!!
        assertTrue(confirmation.confirmation)
        assertEquals(30 * second, confirmation.scheduledDueElapsedNanos - SystemClock.elapsedRealtimeNanos())
        assertTrue(poster.postedMetas.isEmpty())
        ActivityState.clear(context)
        SystemClock.sleep(30_000L)
        provider.nextFix = location(accuracy = 15f)
        receiver.receive(context, intent(confirmation.token), provider)
        assertEquals(AttemptPhase.RECHECK_ARMED, DwellAlarms.getAttempt(context, gid)!!.phase)
        SystemClock.sleep(denseRecheck * 1_000L)
        provider.nextFix = location(accuracy = 15f)
        receiver.receive(context, intent(confirmation.token, recheck = true), provider)
        assertEquals(1, poster.postedMetas.size)
        assertEquals(listOf("context_store"), VisitLock.read(context)!!.merchantIds)
    }

    @Test
    fun `dense no fix rechecks twice and cannot fall back to a post`() {
        GeofenceMetadataStore(context).write(metadata())
        val attempt = DwellAlarms.arm(context, gid, denseWait)!!
        SystemClock.sleep(denseWait * 1_000L)
        provider.nextFix = null
        val receiver = DwellCheckReceiver()
        receiver.receive(context, intent(attempt.token), provider)
        assertEquals(AttemptPhase.RECHECK_ARMED, DwellAlarms.getAttempt(context, gid)!!.phase)
        SystemClock.sleep(10_000L)
        receiver.receive(context, intent(attempt.token, recheck = true), provider)
        SystemClock.sleep(15_000L)
        receiver.receive(context, intent(attempt.token, index = 2), provider)
        assertEquals(3, provider.callCount)
        assertTrue(poster.postedMetas.isEmpty())
        assertNull(DwellAlarms.getAttempt(context, gid))
    }

    @Test
    fun `dense coarse fixes cannot fall back after the rechecks`() {
        GeofenceMetadataStore(context).write(metadata())
        val attempt = DwellAlarms.arm(context, gid, denseWait)!!
        SystemClock.sleep(denseWait * 1_000L)
        val receiver = DwellCheckReceiver()
        provider.nextFix = location(accuracy = 80f)
        receiver.receive(context, intent(attempt.token), provider)
        assertEquals(AttemptPhase.RECHECK_ARMED, DwellAlarms.getAttempt(context, gid)!!.phase)
        for ((index, delay) in listOf(1 to 10_000L, 2 to 15_000L)) {
            SystemClock.sleep(delay)
            provider.nextFix = location(accuracy = 80f)
            receiver.receive(context, intent(attempt.token, index = index), provider)
        }
        assertEquals(3, provider.callCount)
        assertTrue(poster.postedMetas.isEmpty())
        assertNull(DwellAlarms.getAttempt(context, gid))
    }

    @Test
    fun `dense stale fix under 25 s after the first never posts at any look`() {
        GeofenceMetadataStore(context).write(metadata())
        val start = SystemClock.elapsedRealtimeNanos()
        val attempt = DwellAlarms.arm(context, gid, denseWait, triggeringLocation = location(at = start))!!
        SystemClock.sleep(60_000L)
        provider.nextFix = location(at = start + 24 * second) // 36 s old: older than a dense check accepts
        val receiver = DwellCheckReceiver()
        receiver.receive(context, intent(attempt.token), provider)
        assertTrue(poster.postedMetas.isEmpty())
        assertEquals(AttemptPhase.RECHECK_ARMED, DwellAlarms.getAttempt(context, gid)!!.phase)
        for ((index, delay) in listOf(1 to 10_000L, 2 to 15_000L)) {
            SystemClock.sleep(delay)
            receiver.receive(context, intent(attempt.token, index = index), provider)
        }
        assertEquals(3, provider.callCount)
        assertTrue(poster.postedMetas.isEmpty())
        assertNull(DwellAlarms.getAttempt(context, gid))
    }

    @Test
    fun `sparse 60 second cached indoor fix still posts`() {
        GeofenceMetadataStore(context).write(metadata(dense = false, dwell = 30))
        val attempt = DwellAlarms.arm(context, gid, 30)!!
        SystemClock.sleep(70_000L) // late alarm: the cached fix is still newer than ENTER
        provider.nextFix = location(at = SystemClock.elapsedRealtimeNanos() - 60 * second)
        DwellCheckReceiver().receive(context, intent(attempt.token), provider)
        assertEquals(1, poster.postedMetas.size)
        assertEquals(false, poster.postedMetas.single().approximate)
    }

    @Test
    fun `sparse gas timer remains ten seconds`() {
        GeofenceMetadataStore(context).write(metadata(dense = false, dwell = 10, category = "Gas"))
        MerchantGeofenceReceiver().handleTransition(context, Geofence.GEOFENCE_TRANSITION_ENTER, listOf(gid), null)
        val attempt = DwellAlarms.getAttempt(context, gid)!!
        assertEquals(10 * second, attempt.scheduledDueElapsedNanos - attempt.createdAtElapsedNanos)
        SystemClock.sleep(10_000L)
        provider.nextFix = location()
        DwellCheckReceiver().receive(context, intent(attempt.token), provider)
        assertEquals(1, poster.postedMetas.size)
    }
}
