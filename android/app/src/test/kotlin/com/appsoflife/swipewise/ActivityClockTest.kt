package com.appsoflife.swipewise

import android.content.Context
import com.google.android.gms.location.ActivityTransition.ACTIVITY_TRANSITION_ENTER
import com.google.android.gms.location.ActivityTransition.ACTIVITY_TRANSITION_EXIT
import com.google.android.gms.location.ActivityTransitionEvent
import com.google.android.gms.location.DetectedActivity.IN_VEHICLE
import com.google.android.gms.location.DetectedActivity.STILL
import com.google.android.gms.location.DetectedActivity.WALKING
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** January 2027, a Pixel 11 Pro: its recogniser's clock ran 2.4 s ahead, so no event counted that came at once. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ActivityClockTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Before fun setUp() {
        BootIdentity.testBootCount = 1
        GeofencePlugin.accountEpoch = 1
        ActivityState.clear(context)
        resetArrivalPersistence(context)
    }

    @After fun tearDown() { BootIdentity.testBootCount = null }

    /** [events]: type, transition and the recogniser's time; received at [nowMs]. */
    private fun deliver(nowMs: Long, vararg events: Triple<Int, Int, Long>) = ActivityTransitionReceiver().handleTransitions(context,
        events.map { (type, transition, ms) -> ActivityTransitionEvent(type, transition, ms * 1_000_000L) }, nowMs * 1_000_000L)
    private fun enter(type: Int, ms: Long) = Triple(type, ACTIVITY_TRANSITION_ENTER, ms)
    private fun exit(type: Int, ms: Long) = Triple(type, ACTIVITY_TRANSITION_EXIT, ms)

    private val atMs get() = ActivityState.lastEvent(context).atNanos / 1_000_000L
    private fun type(nowMs: Long) = ActivityState.getObservation(context, nowMs * 1_000_000L)?.type

    @Test fun `an event from up to 5 s ahead happened now`() {
        for (ahead in listOf(1L, 2_400L, 5_000L)) {
            ActivityState.clear(context)
            deliver(100_000, enter(WALKING, 100_000 + ahead))
            assertEquals(100_000L, atMs)
            assertEquals(WALKING, type(100_000))
        }
    }

    @Test fun `one from further ahead, or without a time, never counts, nor does it hide the others`() {
        deliver(100_000, enter(WALKING, 105_001), enter(WALKING, 0), enter(WALKING, -1))
        assertNull(type(100_000))
        deliver(100_000, enter(STILL, 99_000), enter(WALKING, 200_000))
        assertEquals(STILL, type(100_000))
        assertEquals("not moved by one that is not used", 99_000L, atMs)
        deliver(101_000, enter(WALKING, 101_000))
        assertEquals("nor shut out by it", WALKING, type(101_000))
    }

    @Test fun `an event that came late keeps its own time`() {
        deliver(100_000, enter(WALKING, 60_000))
        assertEquals(60_000L, atMs)
    }

    /** Clamped one by one both would be "now", and the exit no newer than the drive it ends. */
    @Test fun `a delivery moves as a whole, so getting out stays after the drive`() {
        deliver(100_000, enter(IN_VEHICLE, 101_400), exit(IN_VEHICLE, 102_400))
        val seen = Arrival.evidence(context)
        assertEquals(99_000L, seen.vehicle / 1_000_000L)
        assertEquals(100_000L, seen.onFoot / 1_000_000L)
    }

    @Test fun `two deliveries moved by different amounts keep their order`() {
        deliver(100_000, enter(IN_VEHICLE, 102_000))
        assertEquals(100_000L, atMs)
        // 2.8 s ahead this time: on its own the exit would land before the drive began.
        deliver(100_500, exit(IN_VEHICLE, 102_100), enter(STILL, 103_300))
        val seen = Arrival.evidence(context)
        assertTrue("${seen.onFoot} after ${seen.wheels}", seen.onFoot > seen.wheels)
        assertEquals(Arrival.Proof.ACTIVITY, seen.judge(100_500 * 1_000_000L).proof)
        assertEquals(100_500L, atMs)
    }

    @Test fun `the same event delivered again is known by the recogniser's time`() {
        deliver(100_000, enter(WALKING, 102_400))
        deliver(100_100, enter(STILL, 102_500))
        for (again in listOf(enter(WALKING, 102_400), enter(STILL, 102_500))) deliver(103_000, again)
        assertEquals(STILL, type(103_000))
        assertEquals(100_100L, atMs)
        deliver(101_000, enter(WALKING, 103_400))
        assertEquals("the next one counts, though its receipt is before the last stamp", WALKING, type(103_000))
    }

    @Test fun `what 1_0_63 saved still counts`() {
        ActivityState.set(context, STILL, ACTIVITY_TRANSITION_ENTER, 100_000 * 1_000_000L, 0L)
        context.getSharedPreferences("swipewise_activity_state", Context.MODE_PRIVATE).edit().remove("recognizer_nanos").commit()
        deliver(101_000, enter(WALKING, 100_000))
        assertEquals("the same one again", STILL, type(101_000))
        deliver(101_000, enter(WALKING, 103_000))
        assertEquals(WALKING, type(101_000))
    }
}
