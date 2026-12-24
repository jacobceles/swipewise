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

    private fun bigStore() = MerchantMeta("coupling", listOf(MerchantOption("m", "Store", "Big-box", "Card", 1.0,
        footprintM = 80.0)), 40.0, -74.0, 180f, dwellSeconds = MerchantMeta.DEFAULT_DWELL_SECONDS)
    private fun at(phase: AttemptPhase) = ordinary().copy(phase = phase)

    /**
     * Policy 12, ordinary stores: 10 s wait, a 10 s motion recheck, and for a big store one more
     * 15 s later. The deadline's budget is exactly the rechecks the receiver can arm, and the
     * whole path, with every acquisition's budget, ends before the deadline.
     */
    @Test fun `ordinary store checks and rechecks fit the attempt deadline`() {
        val budgetMs = ArrivalPolicy.FIX_BUDGET_MS
        for (m in listOf(meta(false, MerchantMeta.DEFAULT_DWELL_SECONDS), bigStore())) {
            val first = DwellCheckReceiver.recheckSeconds(m, at(AttemptPhase.FETCHING_INITIAL))
            val second = if (DwellCheckReceiver.mayRecheckAgain(m, at(AttemptPhase.FETCHING_RECHECK)))
                DwellCheckReceiver.recheckSeconds(m, at(AttemptPhase.FETCHING_RECHECK)) else 0
            assertEquals("big=${m.isBigStore}", first + second, DwellCheckReceiver.recheckBudgetSeconds(m, false))
            val checks = if (second > 0) 3 else 2
            val pathMs = (m.dwellSeconds + first + second) * 1_000L + checks * budgetMs
            assertTrue("big=${m.isBigStore}", pathMs <= DwellAlarms.deadlineSeconds(m.dwellSeconds, m, false) * 1_000L)
        }
    }

    /** Owner decision 2026-12-21: a park-and-walk alert lands about 20 s after ENTER, a big store's by 35 s. */
    @Test fun `ordinary store alerts land within 20 seconds, a big store's within 35`() {
        val m = meta(false, MerchantMeta.DEFAULT_DWELL_SECONDS)
        assertEquals(10, MerchantMeta.DEFAULT_DWELL_SECONDS)
        assertEquals(20, m.dwellSeconds + DwellCheckReceiver.recheckSeconds(m, at(AttemptPhase.FETCHING_INITIAL)))
        assertEquals(35, bigStore().dwellSeconds + DwellCheckReceiver.recheckBudgetSeconds(bigStore(), false))
        assertEquals(false, DwellCheckReceiver.mayRecheckAgain(m, at(AttemptPhase.FETCHING_RECHECK)))
        assertEquals(false, DwellCheckReceiver.mayRecheckAgain(bigStore(), at(AttemptPhase.FETCHING_RECHECK2)))
    }

    /** Late-alarm slack never shrinks: deadlines are at least what they were before 1.0.47. */
    @Test fun `deadlines never fall below the earlier budget`() {
        for ((m, nextDoor) in listOf(meta(true, ArrivalPolicy.DENSE_MIN_DWELL_SECONDS) to false,
            meta(false, MerchantMeta.DEFAULT_DWELL_SECONDS) to false, bigStore() to false,
            meta(false, MerchantMeta.DEFAULT_DWELL_SECONDS) to true)) {
            val before = m.dwellSeconds + maxOf(m.dwellSeconds, 30) + 120
            assertTrue(DwellAlarms.deadlineSeconds(m.dwellSeconds, m, nextDoor) >= before)
        }
        assertEquals(240, DwellAlarms.deadlineSeconds(60, meta(true, 60), false)) // dense unchanged
    }

    /** ENTER support must still carry the approximate alert at a big store's last recheck. */
    @Test fun `fallback support age covers a big store's last recheck`() {
        val m = bigStore()
        val oldest = ArrivalEvidence.ENTRY_SUPPORT_AGE_NANOS +
            (m.dwellSeconds + DwellCheckReceiver.recheckBudgetSeconds(m, false)) * nanosPerSecond +
            3 * ArrivalPolicy.FIX_BUDGET_MS * 1_000_000L
        assertTrue(oldest <= ArrivalPolicy.MAX_FALLBACK_SUPPORT_AGE_NANOS)
    }

    /** Owner decision 2026-12-21: a sparse next-door confirmation looks 15 s after the first sample, rechecks 10 s later. */
    @Test fun `sparse next door confirms 15 s after its first sample and rechecks 10 s later`() {
        val m = meta(false, MerchantMeta.DEFAULT_DWELL_SECONDS)
        assertEquals(15, DwellCheckReceiver.confirmationSeconds(m))
        assertEquals(10, DwellCheckReceiver.recheckSeconds(m, nextDoor()))
        assertEquals(10, DwellCheckReceiver.recheckBudgetSeconds(m, true))
        // Unknown metadata gets the longest budget any fence may arm.
        assertEquals(30, DwellCheckReceiver.recheckBudgetSeconds(null, true))
    }

    /**
     * A confirmation's fix pairs with the sample that named its candidate only when at least
     * [ArrivalPolicy.MIN_INDEPENDENT_INTERVAL_NANOS] newer, and its recheck's as long after the
     * confirmation's own; the acquisition waits for such a fix instead of returning a cached one.
     */
    @Test fun `a next-door confirmation waits for a fix independent of its candidate sample`() {
        val sample = 500 * nanosPerSecond
        val confirmation = nextDoor().copy(confirmation = true, sightingNanos = sample,
            entryReceiptNanos = sample + 15 * nanosPerSecond, lastUncertainExitNanos = sample - 1)
        for (sparse in listOf(true, false)) {
            assertEquals(sample + ArrivalPolicy.MIN_INDEPENDENT_INTERVAL_NANOS - 1,
                DwellCheckReceiver.minimumSampleNanos(confirmation, sparse))
            val recheck = confirmation.copy(phase = AttemptPhase.FETCHING_RECHECK,
                initialElapsedNanos = sample + 16 * nanosPerSecond)
            // The confirmation's own fix may be the first sharp one, so its recheck must pair with it too.
            assertEquals(sample + 26 * nanosPerSecond - 1, DwellCheckReceiver.minimumSampleNanos(recheck, sparse))
        }
        // An uncertain EXIT after the candidate sample still raises the floor.
        val exited = confirmation.copy(lastUncertainExitNanos = sample + 20 * nanosPerSecond)
        assertEquals(sample + 20 * nanosPerSecond, DwellCheckReceiver.minimumSampleNanos(exited, true))
        // Ordinary checks keep their ENTER floor.
        assertEquals(sample + 15 * nanosPerSecond, DwellCheckReceiver.minimumSampleNanos(
            ordinary().copy(entryReceiptNanos = sample + 15 * nanosPerSecond), true))
    }

    /** A next-door confirmation and its recheck must land inside VisitLock's candidate sample window. */
    @Test fun `next door confirmation and its recheck fit the confirmation window`() {
        val budget = ArrivalPolicy.FIX_BUDGET_MS * 1_000_000L
        for (m in listOf(meta(true, ArrivalPolicy.DENSE_MIN_DWELL_SECONDS), meta(false, MerchantMeta.DEFAULT_DWELL_SECONDS))) {
            val total = (DwellCheckReceiver.confirmationSeconds(m) + DwellCheckReceiver.recheckSeconds(m, nextDoor())) *
                nanosPerSecond + 2 * budget
            assertTrue("dense=${m.dense}", total <= ArrivalPolicy.MAX_BASELINE_INTERVAL_NANOS)
        }
    }
}
