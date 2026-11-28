package com.appsoflife.swipewise

import com.google.android.gms.location.ActivityTransition
import com.google.android.gms.location.DetectedActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Timings that only work together. Changing one side must fail here first. */
class TimingCouplingTest {
    private val nanosPerSecond = 1_000_000_000L
    private val fence = FenceGeometry(40.0, -74.0, 100f)
    private fun meta(dense: Boolean, dwell: Int) =
        MerchantMeta("coupling", listOf(MerchantOption("m", "Store", "Dining", "Card", 1.0)),
            40.0, -74.0, 100f, dwellSeconds = dwell, dense = dense)
    private fun nextDoor() = DwellAttempt(1L, "coupling", 0L, 0L, 0, 0L, 0L, 0L, isNextDoor = true)
    private fun ordinary() = DwellAttempt(1L, "coupling", 0L, 0L, 0, 0L, 0L, 0L)

    /**
     * The dense minimum dwell is not shorter than the baseline ceiling, so an ENTER fix can
     * never be an independent baseline for the first dense check: without a fresh STILL stop,
     * dense always needs its recheck, whose short delay does pair with the first check.
     */
    @Test fun `dense dwell outlasts the ENTER baseline so dense needs its recheck`() {
        assertTrue(ArrivalPolicy.DENSE_MIN_DWELL_SECONDS * nanosPerSecond >= ArrivalPolicy.MAX_BASELINE_INTERVAL_NANOS)

        val enter = FixObservation(40.0, -74.0, 10f, 1_000 * nanosPerSecond)
        // The first check's fix is at least a moment after the dwell alarm (delivery + acquisition).
        val firstCheck = enter.copy(elapsedRealtimeNanos = enter.elapsedRealtimeNanos +
            ArrivalPolicy.DENSE_MIN_DWELL_SECONDS * nanosPerSecond + nanosPerSecond)
        assertFalse(ArrivalPolicy.independentlyStable(enter, firstCheck))
        val first = ArrivalPolicy.evaluate(firstCheck, enter, fence, null, isRecheck = false,
            nowElapsedNanos = firstCheck.elapsedRealtimeNanos, dense = true)
        assertEquals(ArrivalVerdict.RECHECK, first.verdict)

        val recheckNanos = DwellCheckReceiver.recheckSeconds(meta(true, ArrivalPolicy.DENSE_MIN_DWELL_SECONDS), ordinary()) *
            nanosPerSecond
        val recheck = firstCheck.copy(elapsedRealtimeNanos = firstCheck.elapsedRealtimeNanos + recheckNanos)
        assertTrue(recheckNanos + ArrivalPolicy.FIX_BUDGET_MS * 1_000_000L <= ArrivalPolicy.MAX_BASELINE_INTERVAL_NANOS)
        assertEquals(ArrivalVerdict.VERIFIED, ArrivalPolicy.evaluate(recheck, firstCheck, fence,
            ActivityObservation(DetectedActivity.STILL, ActivityTransition.ACTIVITY_TRANSITION_ENTER, firstCheck.elapsedRealtimeNanos),
            isRecheck = true, nowElapsedNanos = recheck.elapsedRealtimeNanos, dense = true).verdict)
    }

    /** docs/nearby.md: a typical dense alert takes ~3.5 min (150 s wait + 60 s recheck). */
    @Test fun `typical dense alert lands about three and a half minutes after ENTER`() {
        val dense = meta(true, ArrivalPolicy.DENSE_MIN_DWELL_SECONDS)
        assertEquals(210, dense.dwellSeconds + DwellCheckReceiver.recheckSeconds(dense, ordinary()))
    }

    /** The oldest usable ENTER support must still be usable when the default dwell's first check falls back. */
    @Test fun `fallback support age covers the default dwell first check`() {
        val oldestFirstCheck = ArrivalEvidence.ENTRY_SUPPORT_AGE_NANOS +
            MerchantMeta.DEFAULT_DWELL_SECONDS * nanosPerSecond + ArrivalPolicy.FIX_BUDGET_MS * 1_000_000L
        assertTrue(oldestFirstCheck <= ArrivalPolicy.MAX_FALLBACK_SUPPORT_AGE_NANOS)
    }

    /** A next-door confirmation and its recheck must land inside VisitLock's candidate sample window. */
    @Test fun `next door confirmation and its recheck fit the confirmation window`() {
        val budget = ArrivalPolicy.FIX_BUDGET_MS * 1_000_000L
        for (m in listOf(meta(true, ArrivalPolicy.DENSE_MIN_DWELL_SECONDS), meta(false, MerchantMeta.DEFAULT_DWELL_SECONDS))) {
            val total = (DwellCheckReceiver.confirmationSeconds(m) + DwellCheckReceiver.recheckSeconds(m, nextDoor())) *
                nanosPerSecond + 2 * budget
            assertTrue("dense=${m.dense}", total <= VisitLock.CONFIRMATION_WINDOW_NANOS)
        }
    }
}
