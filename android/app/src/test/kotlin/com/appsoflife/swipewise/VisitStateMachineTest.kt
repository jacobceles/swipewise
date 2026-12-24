package com.appsoflife.swipewise

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure transitions and decisions of the visit state machine ([VisitLock]). */
class VisitStateMachineTest {
    private val lat = 40.5
    private val lng = -74.85
    private val t0 = 1_000_000L
    private val s0 = 1_000_000_000_000L
    private fun store(id: String, brand: String? = null) = MerchantOption(id, id, null, "card-$id", null, brandId = brand)
    private fun obs(nanos: Long, dLat: Double = 0.0, acc: Float = 10f) = FixObservation(lat + dLat, lng, acc, nanos)
    private fun anchor(at: Long = t0) = VisitLock.anchored(lat, lng, at, "m_a", listOf(store("a")), obs(s0))
    private fun attempt(ref: CandidateRef? = null, recheck: Boolean = false) = DwellAttempt(1L, "m_a", 0L, 0L, 0, 0L, 0L, 0L,
        phase = if (recheck) AttemptPhase.FETCHING_RECHECK else AttemptPhase.FETCHING_INITIAL,
        isNextDoor = ref != null, confirmation = ref != null, confirmationOf = ref)
    private fun check(
        resolved: List<MerchantOption>?,
        sample: Long,
        attempt: DwellAttempt = attempt(),
        approximate: Boolean = false,
        observation: FixObservation? = obs(sample),
        motion: Long = 0L,
        dense: Boolean = false,
    ) = VisitLock.Check(attempt, "m_a", lat, lng, resolved, approximate, observation, sample, motion, dense)

    // --- states and time transitions ---

    @Test fun `states follow the record and the clock`() {
        assertEquals(VisitState.None, VisitLock.state(null, t0))
        val visit = anchor()
        assertEquals(VisitState.Visiting(visit, spentOnly = false), VisitLock.state(visit, t0 + 1))
        val legacy = VisitLock.Visit(lat, lng, t0)
        assertEquals(VisitState.Provisional(legacy), VisitLock.state(legacy, t0 + 1))
        assertEquals(VisitState.None, VisitLock.state(legacy, t0 + VisitLock.PROVISIONAL_MS))
        val pending = visit.copy(nextDoorCandidateId = "b", candidateSampleNanos = s0)
        assertEquals(VisitState.NextDoorPending(pending, CandidateRef(visit.id, "b", s0), spentOnly = false),
            VisitLock.state(pending, t0 + 1))
    }

    @Test fun `window, linger and spent-candidate expiry`() {
        val visit = anchor()
        val pastWindow = t0 + VisitLock.WINDOW_MS + 1
        assertTrue(VisitLock.state(visit, pastWindow) is VisitState.Visiting) // linger: fence not left
        assertEquals(VisitState.None, VisitLock.state(visit.copy(left = true), pastWindow))
        val spent = visit.copy(left = true, consumedCandidates = setOf("b"))
        assertEquals(VisitState.Visiting(spent, spentOnly = true), VisitLock.state(spent, pastWindow))
        assertEquals(VisitState.None, VisitLock.state(spent, t0 + VisitLock.WINDOW_MS + VisitLock.LINGER_MS))
    }

    // --- event transitions ---

    @Test fun `alert posted anchors a new visit with a new id`() {
        val a = anchor()
        val b = anchor()
        assertTrue(a.confirmed)
        assertEquals(listOf("a"), a.merchantIds)
        assertNotEquals(a.id, b.id)
    }

    @Test fun `candidate first seen becomes pending, anchor seen again clears it`() {
        val visit = anchor()
        val pending = VisitLock.refresh(visit, t0 + 60_000L, listOf(store("b")), "m_b", s0 + 1, observation = obs(s0 + 1))
        assertEquals(CandidateRef(visit.id, "b", s0 + 1), pending.pendingCandidate())
        assertEquals(visit.atMillis, pending.atMillis) // a candidate never extends the anchor
        val back = VisitLock.refresh(pending, t0 + 120_000L, listOf(store("a")), "m_a", s0 + 2, observation = obs(s0 + 2))
        assertNull(back.pendingCandidate())
        assertEquals(t0 + 120_000L, back.atMillis)
        assertEquals(visit.id, back.id)
    }

    @Test fun `provisional visit adopts its identity as a new anchor`() {
        val legacy = VisitLock.Visit(lat, lng, t0)
        val adopted = VisitLock.refresh(legacy, t0 + 60_000L, listOf(store("x")), "m_x")
        assertTrue(adopted.confirmed)
        assertEquals(listOf("x"), adopted.merchantIds)
        assertNotEquals(legacy.id, adopted.id)
    }

    @Test fun `candidate rejected is spent once, only for its own visit`() {
        val visit = anchor().copy(nextDoorCandidateId = "b", candidateSampleNanos = s0 + 1)
        val ref = visit.pendingCandidate()!!
        val spent = VisitLock.spend(visit, ref, s0 + 5)!!
        assertEquals(setOf("b"), spent.consumedCandidates)
        assertNull(spent.nextDoorCandidateId)
        assertNull(VisitLock.spend(spent, ref, s0 + 6)) // already spent
        assertNull(VisitLock.spend(visit, ref.copy(visitId = visit.id + 1), s0 + 5)) // other anchor
        assertNull(VisitLock.spend(visit.copy(departed = true), ref, s0 + 5))
        // A re-sampled pending candidate is not this ref's: spend ref, keep the replacement.
        val resampled = visit.copy(nextDoorCandidateId = "c", candidateSampleNanos = s0 + 9)
        val kept = VisitLock.spend(resampled, ref, s0 + 10)!!
        assertEquals(setOf("b"), kept.consumedCandidates)
        assertEquals("c", kept.nextDoorCandidateId)
    }

    @Test fun `release drops only its own pending candidate and spends nothing`() {
        val visit = anchor().copy(nextDoorCandidateId = "b", candidateSampleNanos = s0 + 1,
            candidateObservation = obs(s0 + 1))
        val ref = visit.pendingCandidate()!!
        val released = VisitLock.release(visit, ref)!!
        assertNull(released.nextDoorCandidateId)
        assertEquals(0L, released.candidateSampleNanos)
        assertNull(released.candidateObservation)
        assertTrue(released.consumedCandidates.isEmpty())
        assertNull(VisitLock.release(released, ref)) // nothing pending
        // A re-sampled or other visit's candidate is not this ref's.
        assertNull(VisitLock.release(visit.copy(candidateSampleNanos = s0 + 9), ref))
        assertNull(VisitLock.release(visit, ref.copy(visitId = visit.id + 1)))
    }

    @Test fun `spent candidate exit and newer re-entry unspend it`() {
        val spent = anchor().copy(consumedCandidates = setOf("b"), consumedAtNanos = mapOf("b" to s0 + 5))
        assertNull(VisitLock.candidatesExited(spent, listOf("b"), s0 + 4, s0 + 7)) // exit sampled before spending
        val exited = VisitLock.candidatesExited(spent, listOf("b", "z"), s0 + 6, s0 + 7)!!
        assertEquals(mapOf("b" to s0 + 7), exited.candidateExitNanos)
        assertNull(VisitLock.candidatesReentered(exited, listOf("b"), setOf("b"), s0 + 7)) // not newer
        assertNull(VisitLock.candidatesReentered(exited, listOf("b"), emptySet(), s0 + 8)) // not resolved there
        val back = VisitLock.candidatesReentered(exited, listOf("b"), setOf("b"), s0 + 8)!!
        assertTrue(back.consumedCandidates.isEmpty())
        assertTrue(back.candidateExitNanos.isEmpty())
    }

    @Test fun `confirmation exit is recorded only for its own visit and after the candidate sample`() {
        val visit = anchor().copy(consumedCandidates = setOf("b"))
        val ref = CandidateRef(visit.id, "b", s0 + 1)
        assertNull(VisitLock.confirmationExited(visit, ref, listOf("b"), s0 + 1, s0 + 2))
        assertNull(VisitLock.confirmationExited(visit, ref.copy(visitId = 7L), listOf("b"), s0 + 2, s0 + 3))
        assertNull(VisitLock.confirmationExited(visit, ref, listOf("z"), s0 + 2, s0 + 3))
        assertEquals(mapOf("b" to s0 + 3), VisitLock.confirmationExited(visit, ref, listOf("b"), s0 + 2, s0 + 3)!!.candidateExitNanos)
    }

    @Test fun `raw fence exit and re-entry toggle linger only for the anchor fence`() {
        val visit = anchor()
        assertNull(VisitLock.fenceExited(visit, listOf("m_other")))
        val left = VisitLock.fenceExited(visit, listOf("m_a"))!!
        assertTrue(left.left)
        assertNull(VisitLock.fenceExited(left, listOf("m_a")))
        assertFalse(VisitLock.fenceEntered(left, listOf("m_a"))!!.left)
        assertNull(VisitLock.fenceEntered(visit, listOf("m_a")))
    }

    @Test fun `departure needs a fresh sharp fix newer than the anchor and outside 250 m`() {
        val visit = anchor().copy(nextDoorCandidateId = "b", candidateSampleNanos = s0 + 1)
        val now = s0 + 10_000_000_000L
        val outside = obs(now, dLat = 0.01)
        val gone = VisitLock.departed(visit, outside, now)!!
        assertTrue(gone.departed)
        assertNull(gone.nextDoorCandidateId)
        assertEquals(VisitState.None, VisitLock.state(gone, t0 + 1))
        assertNull(VisitLock.departed(visit, obs(now), now)) // inside
        assertNull(VisitLock.departed(visit, outside.copy(accuracyM = 150f), now)) // coarse
        assertNull(VisitLock.departed(visit, outside, now + VisitLock.DEPARTURE_MAX_FIX_AGE_NANOS + 1)) // old
        assertNull(VisitLock.departed(visit, outside.copy(elapsedRealtimeNanos = s0), s0 + 1)) // not newer than anchor
    }

    @Test fun `a fresh sharp car-speed fix after the anchor departs, even near the store`() {
        val visit = anchor()
        val now = s0 + 20_000_000_000L
        val fast = obs(now, dLat = 0.001).copy(speedMps = 12f) // ~110 m away
        assertEquals(VisitLock.Departure.CAR_SPEED, VisitLock.departure(visit, fast, now))
        assertTrue(VisitLock.departed(visit, fast, now)!!.departed)
        assertEquals(VisitLock.Departure.CAR_SPEED, VisitLock.departure(visit, fast.copy(speedMps = ArrivalPolicy.CAR_SPEED_MPS), now))
        assertNull(VisitLock.departure(visit, fast.copy(speedMps = 7.9f), now)) // below car speed
        assertNull(VisitLock.departure(visit, fast.copy(accuracyM = 26f), now)) // blurry
        // 2026-12-23: sharp 8-10 m/s fixes arrived 18-51 s late. A late one still shows the phone left.
        assertEquals(VisitLock.Departure.CAR_SPEED, VisitLock.departure(visit, fast, now + 51_000_000_000L))
        assertNull(VisitLock.departure(visit, fast, now + VisitLock.DEPARTURE_MAX_FIX_AGE_NANOS + 1)) // too old
        assertNull(VisitLock.departure(visit, fast.copy(elapsedRealtimeNanos = s0), s0 + 1)) // not after the anchor
        assertNull(VisitLock.departure(visit.copy(departed = true), fast, now)) // already over
    }

    @Test fun `far wins over car speed, and an approximate visit's floor is its post`() {
        val now = s0 + 20_000_000_000L
        val farAndFast = obs(now, dLat = 0.01).copy(speedMps = 12f)
        assertEquals(VisitLock.Departure.FAR, VisitLock.departure(anchor(), farAndFast, now))
        val approximate = VisitLock.anchored(lat, lng, t0, "m_a", listOf(store("a")), null,
            postedElapsedNanos = now - 5_000_000_000L, attemptToken = 7L)
        val fast = obs(now, dLat = 0.001).copy(speedMps = 12f)
        assertEquals(VisitLock.Departure.CAR_SPEED, VisitLock.departure(approximate, fast, now))
        assertNull(VisitLock.departure(approximate, fast.copy(elapsedRealtimeNanos = now - 6_000_000_000L), now))
        // Far away before the post is no departure from it either; with no floor (after a reboot) it is.
        val far = obs(now - 6_000_000_000L, dLat = 0.01)
        assertNull(VisitLock.departure(approximate, far, now))
        assertEquals(VisitLock.Departure.FAR, VisitLock.departure(approximate.copy(postedElapsedNanos = 0L), far, now))
        // No floor at all (an alert posted before this rule existed): never a car-speed departure.
        assertNull(VisitLock.departure(approximate.copy(postedElapsedNanos = 0L), fast, now))
    }

    // --- decide: one test per rule ---

    @Test fun `no visit, or far away, is a new visit`() {
        assertEquals(VisitDecision.NewVisit, VisitLock.decide(null, check(listOf(store("a")), s0 + 1), t0))
        val far = check(listOf(store("a")), s0 + 1).copy(lat = lat + 0.01)
        assertEquals(VisitDecision.NewVisit, VisitLock.decide(anchor(), far, t0 + 1))
    }

    @Test fun `anchor seen again is the same visit and slides the window`() {
        val d = VisitLock.decide(anchor(), check(listOf(store("a")), s0 + 60_000_000_000L), t0 + 60_000L)
        d as VisitDecision.Held
        assertEquals(HoldRule.SAME_VISIT, d.rule)
        assertEquals(t0 + 60_000L, d.update!!.atMillis)
        assertFalse(d.confirmNextDoor)
    }

    @Test fun `first candidate sample holds and arms a confirmation`() {
        val d = VisitLock.decide(anchor(), check(listOf(store("b")), s0 + 1), t0 + 1) as VisitDecision.Held
        assertEquals(HoldRule.SAME_VISIT, d.rule)
        assertEquals("b", d.update!!.nextDoorCandidateId)
        assertTrue(d.confirmNextDoor)
    }

    @Test fun `independent second sample of the pending candidate is a new visit`() {
        val first = s0 + 1
        val second = first + 60_000_000_000L
        val visit = anchor().copy(nextDoorCandidateId = "b", candidateSampleNanos = first, candidateObservation = obs(first))
        val ref = visit.pendingCandidate()!!
        assertEquals(VisitDecision.NewVisit, VisitLock.decide(visit, check(listOf(store("b")), second, attempt(ref)), t0 + 1))
    }

    @Test fun `stale confirmation is held and spends`() {
        val visit = anchor().copy(nextDoorCandidateId = "b", candidateSampleNanos = s0 + 1, candidateObservation = obs(s0 + 1))
        val ref = visit.pendingCandidate()!!
        val later = s0 + 60_000_000_000L
        for (v in listOf(visit.copy(candidateSampleNanos = s0 + 2), visit.copy(id = visit.id + 1), null)) {
            val d = VisitLock.decide(v, check(listOf(store("b")), later, attempt(ref)), t0 + 1) as VisitDecision.Held
            assertEquals(HoldRule.STALE_CONFIRMATION, d.rule)
            assertTrue(d.rule.spendsCandidate)
        }
        // Not seen again: the confirmation's own fix named another store.
        val d = VisitLock.decide(visit, check(listOf(store("c")), later, attempt(ref)), t0 + 1) as VisitDecision.Held
        assertEquals(HoldRule.STALE_CONFIRMATION, d.rule)
    }

    @Test fun `spent candidate is held while spent candidates hold the visit`() {
        val visit = anchor().copy(left = true, consumedCandidates = setOf("b"))
        val d = VisitLock.decide(visit, check(listOf(store("b")), s0 + 1), t0 + VisitLock.WINDOW_MS + 1)
        assertEquals(HoldRule.SPENT_CANDIDATE, (d as VisitDecision.Held).rule)
        val expired = VisitLock.decide(visit, check(listOf(store("b")), s0 + 1), t0 + VisitLock.WINDOW_MS + VisitLock.LINGER_MS)
        assertEquals(VisitDecision.NewVisit, expired)
    }

    @Test fun `a sample not newer than the anchor cannot judge a candidate and does not spend`() {
        val d = VisitLock.decide(anchor(), check(listOf(store("b")), s0, observation = obs(s0)), t0 + 1) as VisitDecision.Held
        assertEquals(HoldRule.NOT_NEWER_THAN_ANCHOR, d.rule)
        assertFalse(d.rule.spendsCandidate)
    }

    @Test fun `one candidate at a time`() {
        val visit = anchor().copy(nextDoorCandidateId = "b", candidateSampleNanos = s0 + 1)
        val d = VisitLock.decide(visit, check(listOf(store("c")), s0 + 2), t0 + 1) as VisitDecision.Held
        assertEquals(HoldRule.OTHER_CANDIDATE_PENDING, d.rule)
    }

    @Test fun `unstable dense second sample rechecks a first-look confirmation once, then is held`() {
        val first = s0 + 1
        val visit = anchor().copy(nextDoorCandidateId = "b", candidateSampleNanos = first, candidateObservation = obs(first))
        val ref = visit.pendingCandidate()!!
        val coarse = obs(first + 30_000_000_000L, acc = 30f)
        val c = check(listOf(store("b")), coarse.elapsedRealtimeNanos, attempt(ref), observation = coarse, dense = true)
        assertEquals(VisitDecision.RecheckCandidate, VisitLock.decide(visit, c, t0 + 1))
        val onRecheck = c.copy(attempt = attempt(ref, recheck = true))
        assertEquals(HoldRule.UNSTABLE_CANDIDATE, (VisitLock.decide(visit, onRecheck, t0 + 1) as VisitDecision.Held).rule)
        // Motion after the first sample makes even a sharp dense second sample unstable.
        val sharp = check(listOf(store("b")), first + 60_000_000_000L, attempt(ref, recheck = true), motion = first + 1,
            dense = true)
        assertEquals(HoldRule.UNSTABLE_CANDIDATE, (VisitLock.decide(visit, sharp, t0 + 1) as VisitDecision.Held).rule)
    }

    /**
     * 2026-12-21: the first sample named the store next door from the parking lot; the second,
     * at its door, was 40 m on and came after the drive. Away from dense areas two slow samples
     * that both name the candidate are the move; dense keeps the stable pair.
     */
    @Test fun `a sparse pair may walk in from the car after a drive`() {
        val first = s0 + 1
        val visit = anchor().copy(nextDoorCandidateId = "b", candidateSampleNanos = first,
            candidateObservation = obs(first).copy(speedMps = 1.2f))
        val ref = visit.pendingCandidate()!!
        val door = obs(first + 15_000_000_000L, dLat = 0.00036, acc = 12f) // 40 m on, no speed
        val walkedIn = check(listOf(store("b")), door.elapsedRealtimeNanos, attempt(ref), observation = door,
            motion = first - 2_000_000_000L)
        assertEquals(VisitDecision.NewVisit, VisitLock.decide(visit, walkedIn, t0 + 1))
        // Motion between the samples does not veto a slow second sample either.
        assertEquals(VisitDecision.NewVisit, VisitLock.decide(visit, walkedIn.copy(latestMotionNanos = first + 1), t0 + 1))
        assertEquals(VisitDecision.RecheckCandidate, VisitLock.decide(visit, walkedIn.copy(dense = true), t0 + 1))
    }

    // Gemini review: a walk past a strip neighbour (1.2-1.6 m/s) must not pair; a walk-in still
    // walking at its confirmation gets one more look 10 s later.
    @Test fun `a sparse pair needs 10 to 150 s, two sharp samples and a second at most 1 mps`() {
        val first = s0 + 1
        val visit = anchor().copy(nextDoorCandidateId = "b", candidateSampleNanos = first, candidateObservation = obs(first))
        val ref = visit.pendingCandidate()!!
        fun second(afterS: Long, acc: Float = 12f, speed: Float? = null) =
            obs(first + afterS * 1_000_000_000L, acc = acc).copy(speedMps = speed)
        fun decide(o: FixObservation, v: VisitLock.Visit = visit) = VisitLock.decide(v,
            check(listOf(store("b")), o.elapsedRealtimeNanos, attempt(ref, recheck = true), observation = o), t0 + 1)
        assertEquals(VisitDecision.NewVisit, decide(second(10)))
        assertEquals(VisitDecision.NewVisit, decide(second(150)))
        assertEquals(VisitDecision.NewVisit, decide(second(20, acc = 25f, speed = 1f)))
        // Indoor drift at 26 m or more names neighbours: it cannot make a pair.
        for (o in listOf(second(9), second(151), second(20, acc = 26f), second(20, speed = 1.1f))) {
            assertEquals(HoldRule.UNSTABLE_CANDIDATE, (decide(o) as VisitDecision.Held).rule)
        }
        val blurryFirst = visit.copy(candidateObservation = obs(first, acc = 26f))
        assertEquals(HoldRule.UNSTABLE_CANDIDATE, (decide(second(20), blurryFirst) as VisitDecision.Held).rule)
    }

    @Test fun `uncertain advice near a named anchor is held through window plus linger, without spending`() {
        val left = anchor().copy(left = true)
        val now = t0 + VisitLock.WINDOW_MS + 1 // the anchor's own lock lapsed after a raw EXIT
        assertEquals(VisitState.None, VisitLock.state(left, now))
        val d = VisitLock.decide(left, check(null, s0 + 1, approximate = true, observation = null), now) as VisitDecision.Held
        assertEquals(HoldRule.UNCERTAIN_NEAR_ANCHOR, d.rule)
        assertFalse(d.rule.spendsCandidate)
        assertEquals(VisitDecision.NewVisit, VisitLock.decide(left,
            check(null, s0 + 1, approximate = true, observation = null), t0 + VisitLock.WINDOW_MS + VisitLock.LINGER_MS))
    }

    @Test fun `same-brand store is the same visit, never a candidate`() {
        val costco = VisitLock.anchored(lat, lng, t0, "m_a", listOf(store("main", "costco")), obs(s0))
        val d = VisitLock.decide(costco, check(listOf(store("bakery", "costco")), s0 + 1), t0 + 1) as VisitDecision.Held
        assertEquals(HoldRule.SAME_VISIT, d.rule)
        assertNull(d.update!!.nextDoorCandidateId)
    }

    @Test fun `legacy visit ids are stable so old attempts still match`() {
        assertEquals(VisitLock.legacyId(5L, listOf("a")), VisitLock.legacyId(5L, listOf("a")))
        assertNotEquals(VisitLock.legacyId(5L, listOf("a")), VisitLock.legacyId(5L, listOf("b")))
    }
}
