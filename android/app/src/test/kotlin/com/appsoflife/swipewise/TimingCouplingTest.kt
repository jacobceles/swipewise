package com.appsoflife.swipewise

import org.junit.Assert.assertEquals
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
     * Dense waits 60 s, then rechecks once after 30 s. Both intervals sit inside the
     * independent-sample window, so a stationary ENTER fix already pairs with the first
     * check, and the first check always pairs with its recheck.
     */
    @Test fun `dense wait and its recheck both pair inside the baseline window`() {
        val dense = meta(true, ArrivalPolicy.DENSE_MIN_DWELL_SECONDS)
        val budget = ArrivalPolicy.FIX_BUDGET_MS * 1_000_000L
        val waitNanos = dense.dwellSeconds * nanosPerSecond
        val recheckNanos = DwellCheckReceiver.recheckSeconds(dense, ordinary()) * nanosPerSecond
        assertTrue(waitNanos + budget <= ArrivalPolicy.MAX_BASELINE_INTERVAL_NANOS)
        assertTrue(recheckNanos >= ArrivalPolicy.MIN_INDEPENDENT_INTERVAL_NANOS)
        assertTrue(recheckNanos + budget <= ArrivalPolicy.MAX_BASELINE_INTERVAL_NANOS)

        val enter = FixObservation(40.0, -74.0, 10f, 1_000 * nanosPerSecond)
        // The first check's fix is at least a moment after the dwell alarm (delivery + acquisition).
        val firstCheck = enter.copy(lat = 40.0001, elapsedRealtimeNanos = enter.elapsedRealtimeNanos + waitNanos + nanosPerSecond)
        assertEquals(ArrivalVerdict.VERIFIED, ArrivalPolicy.evaluate(firstCheck, enter, fence, null, isRecheck = false,
            nowElapsedNanos = firstCheck.elapsedRealtimeNanos, dense = true).verdict)
        // Walking 20 m during the wait is not a stop at the first check: it rechecks.
        val walked = firstCheck.copy(lat = 40.0002)
        assertEquals(ArrivalVerdict.RECHECK, ArrivalPolicy.evaluate(walked, enter, fence, null, isRecheck = false,
            nowElapsedNanos = walked.elapsedRealtimeNanos, dense = true).verdict)
        // The recheck pairs with the first check: 15 m over 30 s is still a stop (<= 0.67 m/s).
        val recheck = walked.copy(lat = walked.lat + 0.000135, accuracyM = 22f,
            elapsedRealtimeNanos = walked.elapsedRealtimeNanos + recheckNanos)
        assertEquals(ArrivalVerdict.VERIFIED, ArrivalPolicy.evaluate(recheck, walked.copy(accuracyM = 22f), fence, null,
            isRecheck = true, nowElapsedNanos = recheck.elapsedRealtimeNanos, dense = true).verdict)
    }

    /** Owner decision 2026-12-05: a dense alert lands about 90 s after ENTER (60 s wait + 30 s recheck). */
    @Test fun `typical dense alert lands about ninety seconds after ENTER`() {
        val dense = meta(true, ArrivalPolicy.DENSE_MIN_DWELL_SECONDS)
        assertEquals(90, dense.dwellSeconds + DwellCheckReceiver.recheckSeconds(dense, ordinary()))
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
