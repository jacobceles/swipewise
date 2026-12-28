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
    private fun mayRecheckAgain(m: MerchantMeta, attempt: DwellAttempt, atS: Int = 0, arrived: Boolean = false) =
        DwellCheckReceiver.mayRecheckAgain(m, attempt.copy(deadlineElapsedNanos =
            DwellAlarms.deadlineSeconds(m.dwellSeconds, m, attempt.isNextDoor) * nanosPerSecond), atS * nanosPerSecond, arrived)

    /**
     * Policy 15: a dense arrival looks 10, 20 and 35 s after ENTER. The third look comes exactly
     * the pair's 25 s after the first, inside the independent-sample window with every
     * acquisition's budget, and the whole path ends before the deadline.
     */
    @Test fun `a dense arrival's third look pairs with its first before the deadline`() {
        val dense = meta(true, ArrivalPolicy.DENSE_MIN_DWELL_SECONDS)
        val first = DwellCheckReceiver.recheckSeconds(dense, at(AttemptPhase.FETCHING_INITIAL))
        val second = DwellCheckReceiver.recheckSeconds(dense, at(AttemptPhase.FETCHING_RECHECK))
        assertEquals(listOf(10, 10, 15), listOf(dense.dwellSeconds, first, second))
        assertEquals(first + second, DwellCheckReceiver.recheckBudgetSeconds(dense, false))
        assertTrue(mayRecheckAgain(dense, at(AttemptPhase.FETCHING_RECHECK)))
        assertEquals(false, mayRecheckAgain(dense, at(AttemptPhase.FETCHING_RECHECK2)))

        val budget = ArrivalPolicy.FIX_BUDGET_MS * 1_000_000L
        assertEquals(ArrivalPolicy.DENSE_MIN_PAIR_NANOS, (first + second) * nanosPerSecond)
        assertTrue((first + second) * nanosPerSecond + 3 * budget <= ArrivalPolicy.MAX_BASELINE_INTERVAL_NANOS)
        val path = (dense.dwellSeconds + first + second) * nanosPerSecond + 3 * budget
        assertTrue(path <= DwellAlarms.deadlineSeconds(dense.dwellSeconds, dense, false) * nanosPerSecond)
    }

    /** Dense next door keeps 30 s, one 30 s recheck and no third look. */
    @Test fun `a dense next-door check keeps its delays and single recheck`() {
        val dense = meta(true, ArrivalPolicy.DENSE_MIN_DWELL_SECONDS)
        assertEquals(30, DwellCheckReceiver.confirmationSeconds(dense))
        assertEquals(30, DwellCheckReceiver.recheckSeconds(dense, nextDoor()))
        assertEquals(30, DwellCheckReceiver.recheckBudgetSeconds(dense, true))
        assertEquals(false, mayRecheckAgain(dense, nextDoor().copy(phase = AttemptPhase.FETCHING_RECHECK)))
    }

    /** The last dense look waits for the pair's 25 s only when its 8 s can still reach them. */
    @Test fun `the last dense look's floor is the pair's 25 s, when in reach`() {
        val first = FixObservation(40.0, -74.0, 25f, 1_000 * nanosPerSecond)
        fun floor(startS: Long, accuracy: Float = 25f) =
            DwellCheckReceiver.densePairFloorNanos(first.copy(accuracyM = accuracy), (1_000 + startS) * nanosPerSecond)
        val pairs = 1_025 * nanosPerSecond - 1
        assertEquals("on time", pairs, floor(25))
        assertEquals("a second early", pairs, floor(24))
        assertEquals("late", pairs, floor(90))
        assertEquals("just in reach", pairs, floor(19))
        assertEquals("reached too late for a fix", 0L, floor(18))
        assertEquals("replaced at the second look: out of reach", 0L, floor(15))
        assertEquals("too rough to pair", 0L, floor(25, accuracy = 25.1f))
        assertEquals("no first sample", 0L, DwellCheckReceiver.densePairFloorNanos(null, 1_025 * nanosPerSecond))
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
     * Ordinary stores, big ones too: a check 10 s after ENTER, a recheck 10 s later, then a look every
     * 10 s while the phone is on its way. None is armed that would not fit, with the whole budget
     * for its fix, before the deadline the attempt always had.
     */
    @Test fun `ordinary store checks and looks fit the attempt deadline, which they don't extend`() {
        val budgetS = (ArrivalPolicy.FIX_BUDGET_MS / 1_000L).toInt()
        for (m in listOf(meta(false, MerchantMeta.DEFAULT_DWELL_SECONDS), bigStore())) for (fixS in listOf(0, budgetS)) {
            assertEquals(160, DwellAlarms.deadlineSeconds(m.dwellSeconds, m, false))
            assertEquals(10, DwellCheckReceiver.recheckSeconds(m, at(AttemptPhase.FETCHING_INITIAL)))
            assertEquals(10, DwellCheckReceiver.recheckBudgetSeconds(m, false))
            var atS = 10 + fixS + 10 + fixS // the recheck has decided
            var attempt = at(AttemptPhase.FETCHING_RECHECK)
            while (mayRecheckAgain(m, attempt, atS)) {
                assertEquals(10, DwellCheckReceiver.recheckSeconds(m, attempt))
                attempt = at(AttemptPhase.FETCHING_RECHECK2).copy(looks = attempt.looks + 1)
                atS += 10 + fixS
            }
            assertTrue("fix=$fixS ended at $atS s", atS <= 160)
            assertEquals("fix=$fixS", if (fixS == 0) DwellCheckReceiver.MAX_LOOKS else 6, attempt.looks)
        }
    }

    /** The 75 s it took the slowest logged car to stop after its second moving check (2026-12-27). */
    @Test fun `the looks reach 75 s past the recheck`() {
        assertTrue(DwellCheckReceiver.MAX_LOOKS * DwellCheckReceiver.SPARSE_RECHECK_SECONDS >= 75)
    }

    /** Owner decision 2026-12-21: a park-and-walk alert lands about 20 s after ENTER. */
    @Test fun `ordinary store alerts land within 20 seconds`() {
        val m = meta(false, MerchantMeta.DEFAULT_DWELL_SECONDS)
        assertEquals(10, MerchantMeta.DEFAULT_DWELL_SECONDS)
        assertEquals(20, m.dwellSeconds + DwellCheckReceiver.recheckSeconds(m, at(AttemptPhase.FETCHING_INITIAL)))
    }

    @Test fun `only a phone on its way starts looks, and only at an ordinary arrival`() {
        val m = meta(false, MerchantMeta.DEFAULT_DWELL_SECONDS)
        val recheck = at(AttemptPhase.FETCHING_RECHECK)
        assertTrue(mayRecheckAgain(m, recheck))
        assertEquals("on foot", false, mayRecheckAgain(m, recheck, arrived = true))
        assertTrue("walking in ends none", mayRecheckAgain(m, at(AttemptPhase.FETCHING_RECHECK2).copy(looks = 1), arrived = true))
        assertEquals("next door", false, mayRecheckAgain(m, nextDoor().copy(phase = AttemptPhase.FETCHING_RECHECK)))
    }

    /** Late-alarm slack never shrinks: deadlines are at least what they were before 1.0.47. */
    @Test fun `deadlines never fall below the earlier budget`() {
        for ((m, nextDoor) in listOf(meta(true, ArrivalPolicy.DENSE_MIN_DWELL_SECONDS) to false,
            meta(false, MerchantMeta.DEFAULT_DWELL_SECONDS) to false, bigStore() to false,
            meta(false, MerchantMeta.DEFAULT_DWELL_SECONDS) to true)) {
            val before = m.dwellSeconds + maxOf(m.dwellSeconds, 30) + 120
            assertTrue(DwellAlarms.deadlineSeconds(m.dwellSeconds, m, nextDoor) >= before)
        }
        assertEquals(240, DwellAlarms.deadlineSeconds(60, meta(true, 60), false)) // a 60 s wait stored by an older version
    }

    /** ENTER support must still carry the approximate alert at the recheck. */
    @Test fun `fallback support age covers the recheck`() {
        val m = meta(false, MerchantMeta.DEFAULT_DWELL_SECONDS)
        val oldest = ArrivalEvidence.ENTRY_SUPPORT_AGE_NANOS +
            (m.dwellSeconds + DwellCheckReceiver.recheckBudgetSeconds(m, false)) * nanosPerSecond +
            2 * ArrivalPolicy.FIX_BUDGET_MS * 1_000_000L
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
