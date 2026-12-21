package com.appsoflife.swipewise

import com.google.android.gms.location.ActivityTransition
import com.google.android.gms.location.DetectedActivity
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Policy 12 at sparse (not dense) store areas: a slow in-reach fix alerts, a moving one
 * earns a recheck, and an ordinary recheck accepts up to [ArrivalPolicy.SLOW_RECHECK_MPS].
 * Activity, displacement and the post-drive rule no longer veto a fresh slow fix there;
 * next door (from 2026-12-21) the same, at walking pace on a fix at most 15 s old.
 */
class SparseArrivalPolicyTest {
    private val s = 1_000_000_000L
    private val now = 1_000_000L * s
    private val fence = FenceGeometry(40.0, -74.0, 100f)
    // ~110 m north of the centre: in reach of the 100 m fence plus slack.
    private val awayLat = 40.001

    private fun fix(ageS: Long = 0, speed: Float? = null, acc: Float = 10f, lat: Double = 40.0) =
        FixObservation(lat, -74.0, acc, now - ageS * s, speed)

    private fun act(type: Int, ageS: Long) =
        ActivityObservation(type, ActivityTransition.ACTIVITY_TRANSITION_ENTER, now - ageS * s)

    private fun eval(
        current: FixObservation,
        prior: FixObservation? = null,
        activity: ActivityObservation? = null,
        recheck: Boolean = false,
        mayRecheckAgain: Boolean = !recheck,
        motion: Long = 0L,
        dense: Boolean = false,
        nextDoor: Boolean = false,
    ) = ArrivalPolicy.evaluate(current, prior, fence, activity, recheck, nextDoor, now, dense,
        entryReceiptNanos = now - 30 * s, latestMotionNanos = motion,
        entryFixNanos = now - 30 * s, mayRecheckAgain = mayRecheckAgain)

    @Test fun `a slow fix in reach alerts on the first check`() {
        val d = eval(fix(speed = 1f))
        assertEquals(ArrivalVerdict.VERIFIED, d.verdict)
        assertEquals(DiagnosticsReport.StopProof.LIVE_DWELL, d.stopProof)
    }

    @Test fun `a moving first check earns a motion recheck`() {
        val d = eval(fix(speed = 2.5f))
        assertEquals(ArrivalVerdict.RECHECK, d.verdict)
        assertEquals(true, d.motionRecheck)
        assertEquals(DiagnosticsReport.MotionRejectReason.SPEED, d.motionReject)
    }

    @Test fun `a recheck accepts up to the slow recheck speed`() {
        val d = eval(fix(speed = 2.9f), prior = fix(ageS = 10, speed = 8.4f, lat = awayLat), recheck = true,
            motion = now - 10 * s)
        assertEquals(ArrivalVerdict.VERIFIED, d.verdict)
        assertEquals(DiagnosticsReport.StopProof.SLOW_RECHECK, d.stopProof)
    }

    @Test fun `a park and walk at 1 mps posts on the recheck despite the drive before it`() {
        // Check 1 at 8.4 m/s far from the second sample: neither the speed nor the
        // displacement between them vetoes the slow recheck.
        val d = eval(fix(speed = 1.03f), prior = fix(ageS = 10, speed = 8.4f, lat = awayLat), recheck = true,
            motion = now - 10 * s)
        assertEquals(ArrivalVerdict.VERIFIED, d.verdict)
    }

    @Test fun `a recheck faster than the slow recheck speed is rejected, or rechecked again when allowed`() {
        val rejected = eval(fix(speed = 3.5f), recheck = true, motion = now - 10 * s)
        assertEquals(ArrivalVerdict.REJECT, rejected.verdict)
        assertEquals(DwellOutcome.MOVING_RECHECK, rejected.outcome)
        assertEquals(DiagnosticsReport.MotionRejectReason.SPEED, rejected.motionReject)
        val again = eval(fix(speed = 3.5f), recheck = true, mayRecheckAgain = true, motion = now - 10 * s)
        assertEquals(ArrivalVerdict.RECHECK, again.verdict)
        assertEquals(true, again.motionRecheck)
    }

    @Test fun `a fresh slow fix overrides a fresh or long IN_VEHICLE reading`() {
        assertEquals(ArrivalVerdict.VERIFIED, eval(fix(speed = 0.5f), activity = act(DetectedActivity.IN_VEHICLE, 60)).verdict)
        assertEquals(ArrivalVerdict.VERIFIED, eval(fix(speed = 0.5f), activity = act(DetectedActivity.IN_VEHICLE, 3600)).verdict)
        assertEquals(ArrivalVerdict.VERIFIED, eval(fix(), activity = act(DetectedActivity.WALKING, 10)).verdict)
    }

    @Test fun `displacement from an earlier sample does not veto a slow fix`() {
        val d = eval(fix(speed = 0.5f), prior = fix(ageS = 12, lat = awayLat))
        assertEquals(ArrivalVerdict.VERIFIED, d.verdict)
    }

    @Test fun `two stable samples are reported as two-sample proof`() {
        val d = eval(fix(speed = 0f), prior = fix(ageS = 12, speed = 0f))
        assertEquals(ArrivalVerdict.VERIFIED, d.verdict)
        assertEquals(DiagnosticsReport.StopProof.TWO_SAMPLE, d.stopProof)
    }

    @Test fun `a fix older than motion seen after it is not a stop`() {
        val first = eval(fix(ageS = 5, speed = 0f), motion = now - 2 * s)
        assertEquals(ArrivalVerdict.RECHECK, first.verdict)
        assertEquals(DiagnosticsReport.MotionRejectReason.RECENT_MOTION, first.motionReject)
        val last = eval(fix(ageS = 5, speed = 0f), recheck = true, motion = now - 2 * s)
        assertEquals(ArrivalVerdict.REJECT, last.verdict)
    }

    @Test fun `a stale in-reach fix while IN_VEHICLE falls back instead of rejecting`() {
        val d = eval(fix(ageS = 130), activity = act(DetectedActivity.IN_VEHICLE, 600))
        assertEquals(ArrivalVerdict.FALLBACK, d.verdict)
        assertEquals(DwellOutcome.STALE_FIX, d.outcome)
    }

    @Test fun `a stale moving fix on a recheck uses the slow recheck speed`() {
        val slowEnough = eval(fix(ageS = 20, speed = 2.5f), recheck = true)
        assertEquals(ArrivalVerdict.VERIFIED, slowEnough.verdict)
        val tooFast = eval(fix(ageS = 20, speed = 3.5f), recheck = true)
        assertEquals(ArrivalVerdict.REJECT, tooFast.verdict)
        val again = eval(fix(ageS = 20, speed = 3.5f), recheck = true, mayRecheckAgain = true)
        assertEquals(ArrivalVerdict.RECHECK, again.verdict)
    }

    @Test fun `a coarse fix rechecks first and falls back on the recheck`() {
        assertEquals(ArrivalVerdict.RECHECK, eval(fix(acc = 70f)).verdict)
        assertEquals(ArrivalVerdict.FALLBACK, eval(fix(acc = 70f), recheck = true).verdict)
    }

    @Test fun `dense keeps its rules`() {
        // A fresh IN_VEHICLE reading still holds a dense stop.
        assertEquals(ArrivalVerdict.RECHECK,
            eval(fix(speed = 0.5f), activity = act(DetectedActivity.IN_VEHICLE, 60), dense = true).verdict)
    }

    /**
     * 2026-12-21: parked by the store next door to the first alert, walked in, no alert. The
     * next-door recheck was 42 m from the first check with motion before it, which the old
     * post-drive rule rejected. A sparse next-door check now takes a slow fix like any store.
     */
    @Test fun `a sparse next-door check is a slow fix like any ordinary store`() {
        assertEquals(ArrivalVerdict.VERIFIED,
            eval(fix(speed = 0.5f), activity = act(DetectedActivity.IN_VEHICLE, 60), nextDoor = true).verdict)
        val walkedIn = eval(fix(speed = 0.03f), prior = fix(ageS = 60, lat = 40.00038), recheck = true,
            motion = now - 70 * s, nextDoor = true)
        assertEquals(ArrivalVerdict.VERIFIED, walkedIn.verdict)
        assertEquals(DiagnosticsReport.StopProof.SLOW_RECHECK, walkedIn.stopProof)
        assertEquals(DiagnosticsReport.StopProof.LIVE_DWELL, eval(fix(), nextDoor = true).stopProof)
    }

    /** Next door is a second alert during a visit: walking pace only, and a fix taken now. */
    @Test fun `a sparse next-door check needs at most 2 mps and a fix at most 15 s old`() {
        val moving = eval(fix(speed = 2.5f), nextDoor = true)
        assertEquals(ArrivalVerdict.RECHECK, moving.verdict)
        assertEquals(true, moving.motionRecheck)
        assertEquals(DiagnosticsReport.MotionRejectReason.SPEED, moving.motionReject)
        // An ordinary recheck accepts 2.5 m/s; a next-door one does not.
        val recheck = eval(fix(speed = 2.5f), recheck = true, nextDoor = true)
        assertEquals(ArrivalVerdict.REJECT, recheck.verdict)
        assertEquals(DwellOutcome.MOVING_RECHECK, recheck.outcome)
        assertEquals(DiagnosticsReport.MotionRejectReason.SPEED, recheck.motionReject)
        assertEquals(ArrivalVerdict.VERIFIED, eval(fix(ageS = 15), nextDoor = true).verdict)
        val old = eval(fix(ageS = 16), nextDoor = true)
        assertEquals(ArrivalVerdict.REJECT, old.verdict)
        assertEquals(DwellOutcome.STALE_FIX, old.outcome)
        val beforeMotion = eval(fix(ageS = 5, speed = 0f), motion = now - 2 * s, nextDoor = true)
        assertEquals(ArrivalVerdict.RECHECK, beforeMotion.verdict)
        assertEquals(DiagnosticsReport.MotionRejectReason.RECENT_MOTION, beforeMotion.motionReject)
    }
}
