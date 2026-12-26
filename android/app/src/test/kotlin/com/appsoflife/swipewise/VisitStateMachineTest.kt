package com.appsoflife.swipewise

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The visit model ([VisitLock]): where a fix is relative to the last alert's stores, and what that decides. */
class VisitStateMachineTest {
    private val lat = 40.5
    private val lng = -74.85
    private val t0 = 1_000_000L
    private val s0 = 1_000_000_000_000L
    private val second = 1_000_000_000L
    private val minute = 60_000L

    private fun store(id: String, m: Double = 0.0, brand: String? = null, footprint: Double = 0.0) =
        MerchantOption(id, id, null, "card-$id", null, lat = lat + m / 111_195.0, lng = lng, footprintM = footprint, brandId = brand)
    private fun fix(m: Double = 0.0, afterS: Long = 0, acc: Float = 10f, speed: Float? = null) =
        FixObservation(lat + m / 111_195.0, lng, acc, s0 + afterS * second, speed)
    private fun visit(vararg stores: MerchantOption = arrayOf(store("a")), acc: Float = 10f, uncertain: Boolean = false) =
        VisitLock.anchored(fix(acc = acc), t0, "m_a", stores.toList(), uncertain, postedElapsedNanos = s0 + second)
    private fun check(fix: FixObservation, vararg stores: MerchantOption, verified: Boolean = true, dense: Boolean = false,
        confirmation: Boolean = false, recheck: Boolean = false, motion: Long = 0L) =
        VisitLock.Check(fix, stores.toList(), verified, dense, confirmation, recheck, motion, "m_x")
    private fun decide(visit: VisitLock.Visit?, check: VisitLock.Check, afterMs: Long = 10 * minute) =
        VisitLock.decide(visit, check, t0 + afterMs)
    private fun held(d: VisitDecision) = d as VisitDecision.Held
    private val b = store("b", 120.0)
    private val near = store("n", 40.0)

    // --- the whole table ---

    /** The plan's decision table, restated without the code's helpers, for every combination. */
    @Test fun `every position, accuracy, speed, age and kind follows the decision table`() {
        var seen = mutableMapOf<String, Int>()
        for (uncertainVisit in listOf(false, true)) for (anchorAcc in listOf(8f, 20f, 40f))
        for (metres in listOf(0.0, 30.0, 45.0, 65.0, 75.0, 90.0, 110.0, 150.0, 200.0, 249.0, 251.0, 400.0))
        for (acc in listOf(5f, 12f, 25f, 40f, 60f)) for (speed in listOf(null, 0.4f, 1.0f, 1.4f, 2.5f))
        for (afterMs in listOf(1 * minute, 4 * minute, 5 * minute, 90 * minute, 141 * minute))
        for (sampleS in listOf(-30L, 0L, 40L)) for (kind in listOf("sparse", "dense", "uncertain")) for (atStore in listOf(true, false)) {
            if (kind != "uncertain" && acc > 50f || atStore && metres > 60) continue
            val v = visit(acc = anchorAcc, uncertain = uncertainVisit)
            val c = check(fix(metres, sampleS, acc, speed), if (atStore) store("a") else store("x", metres),
                verified = kind != "uncertain", dense = kind == "dense")
            val away = !atStore && metres > 60 + acc &&
                (metres > 25 + 1.5 * (acc + anchorAcc) || uncertainVisit && kind != "uncertain" && acc <= anchorAcc)
            val expected = when {
                afterMs >= 140 * minute -> "alert"
                sampleS <= 0 -> "hold"
                metres >= 250 -> "alert"
                atStore -> "hold"
                kind == "dense" -> "pair"
                away && (speed ?: 0f) <= 1f && acc <= 50f &&
                    (afterMs >= 5 * minute || uncertainVisit && kind == "sparse") -> "alert"
                kind == "uncertain" -> "hold"
                else -> "pair"
            }
            val actual = when (val d = decide(v, c, afterMs)) {
                is VisitDecision.NewVisit -> "alert"
                is VisitDecision.Held -> if (d.confirmNextDoor) "pair" else "hold"
                is VisitDecision.Recheck -> "recheck"
            }
            assertEquals("$kind at=$atStore m=$metres acc=$acc speed=$speed after=${afterMs / minute}min sample=$sampleS " +
                "anchorAcc=$anchorAcc uncertainVisit=$uncertainVisit", expected, actual)
            seen.merge("$kind $actual", 1, Int::plus)
        }
        // The sweep reached every outcome the table has.
        assertEquals(setOf("sparse alert", "sparse hold", "sparse pair", "dense alert", "dense hold", "dense pair",
            "uncertain alert", "uncertain hold"), seen.keys)
    }

    // --- when a visit holds ---

    @Test fun `a visit holds 2 h 20 min from when the store was last seen, not from the alert`() {
        val v = visit()
        assertFalse(VisitLock.holds(null, t0))
        assertTrue(VisitLock.holds(v, t0 + VisitLock.HOLD_MS - 1))
        assertFalse(VisitLock.holds(v, t0 + VisitLock.HOLD_MS))
        assertFalse(VisitLock.holds(v.copy(departed = true), t0 + 1))
        val again = held(decide(v, check(fix(afterS = 60), store("a")), 100 * minute)).update!!
        assertTrue(VisitLock.holds(again, t0 + 100 * minute + VisitLock.HOLD_MS - 1))
        assertEquals("the alert's own time stays", t0, again.postedAtMillis)
    }

    @Test fun `a same-brand store is the same visit`() {
        val costco = visit(store("main", brand = "costco"))
        val d = held(decide(costco, check(fix(40.0, 60), store("bakery", 40.0, brand = "costco"))))
        assertEquals(HoldRule.SAME_VISIT, d.rule)
        assertFalse(d.confirmNextDoor)
    }

    // --- correcting the visible alert ---

    private fun corrected(original: String, shown: String, check: String, hidden: String = "", usualFirst: Boolean = false): String? {
        fun ids(s: String) = s.map { it.toString() }
        return VisitLock.corrected(ids(original), ids(shown), ids(check), (ids("KMTW") - ids(hidden).toSet()).toSet(), usualFirst)
            ?.joinToString("")
    }

    @Test fun `the alert's first store takes the check's list, another first never removes a store`() {
        assertEquals("K", corrected("KM", "KM", "K"))
        assertEquals("KTM", corrected("KMT", "KMT", "KTM"))
        assertEquals("MK", corrected("KM", "KM", "M"))
        assertNull("drifting twice still keeps K", corrected("KM", "MK", "M"))
        assertEquals("K", corrected("KM", "MK", "K"))
        assertEquals("TMK", corrected("KMT", "KMT", "TM"))
        assertEquals("a store dropped earlier comes back", "MKT", corrected("KMT", "K", "M"))
    }

    @Test fun `an unknown store, a single-store alert or the same list changes nothing`() {
        assertNull(corrected("KM", "KM", "MW"))
        assertNull(corrected("KM", "KM", "KW"))
        assertNull(corrected("K", "K", "K"))
        assertNull(corrected("K", "K", "M"))
        assertNull(corrected("KM", "KM", "KM"))
    }

    @Test fun `a muted store is never added back or named`() {
        assertEquals("MK", corrected("KMT", "KMT", "M", hidden = "T"))
        assertNull(corrected("KMT", "KMT", "MT", hidden = "T"))
    }

    @Test fun `a usual store first is never moved, only listed with fewer others`() {
        assertNull(corrected("KMT", "KMT", "MK", usualFirst = true))
        assertNull(corrected("KMT", "KMT", "KTM", usualFirst = true))
        assertEquals("KT", corrected("KMT", "KMT", "KT", usualFirst = true))
        assertNull(corrected("KMT", "K", "M", usualFirst = true))
    }

    // --- seen again at the store ---

    @Test fun `seen again at the store clears sightings and moves the anchor only to a sharper fix`() {
        val v = held(decide(visit(), check(fix(40.0, 30), near))).update!!
        assertEquals(1, v.sightings.size)
        val blurry = held(decide(v, check(fix(20.0, 60, acc = 45f), store("a")))).update!!
        assertTrue(blurry.sightings.isEmpty())
        assertEquals(10f, blurry.accuracyM)
        assertEquals(lat, blurry.lat, 0.0)
        assertEquals("an older fix can't end a visit just seen", s0 + 60 * second, blurry.anchorNanos)
        val sharp = held(decide(v, check(fix(20.0, 60, acc = 6f), store("a")))).update!!
        assertEquals(6f, sharp.accuracyM)
        assertEquals(lat + 20.0 / 111_195.0, sharp.lat, 1e-9)
    }

    @Test fun `seen at an uncertain alert's store makes the visit certain`() {
        val v = held(decide(visit(acc = 12f, uncertain = true), check(fix(20.0, 60, acc = 30f), store("a")))).update!!
        assertFalse(v.uncertain)
        assertEquals(30f, v.accuracyM)
    }

    @Test fun `uncertain advice at the store changes nothing`() {
        val d = held(decide(visit(), check(fix(afterS = 60), store("a"), verified = false)))
        assertEquals(HoldRule.UNCERTAIN_NEAR_ANCHOR, d.rule)
        assertNull(d.update)
    }

    // --- away on one reading ---

    /** A store's own floor: 120 m inside a big store, or 75 m across a supermarket without a footprint. */
    @Test fun `the far end of the same store is not away`() {
        val big = visit(store("a", footprint = 80.0))
        assertTrue(held(decide(big, check(fix(120.0, 60), store("counter", 125.0)))).confirmNextDoor)
        assertTrue(held(decide(visit(), check(fix(65.0, 60), store("counter", 80.0)))).confirmNextDoor)
    }

    @Test fun `a named store or an anchor accuracy we don't know is never away`() {
        val noPosition = visit().let { it.copy(stores = it.stores.map { s -> s.copy(lat = null, lng = null) }) }
        assertTrue(held(decide(noPosition, check(fix(120.0, 60), b))).confirmNextDoor)
        assertTrue(held(decide(visit().copy(accuracyM = null), check(fix(120.0, 60), b))).confirmNextDoor)
    }

    @Test fun `what ended the visit is named`() {
        assertEquals(VisitDecision.NewVisit(null), decide(null, check(fix(), b)))
        assertEquals(VisitDecision.NewVisit(null), decide(visit(), check(fix(120.0, 60), b), VisitLock.HOLD_MS))
        assertEquals(VisitDecision.NewVisit(DiagnosticsReport.VisitBreak.AWAY), decide(visit(), check(fix(120.0, 60), b)))
        assertEquals(VisitDecision.NewVisit(DiagnosticsReport.VisitBreak.AWAY), decide(visit(), check(fix(300.0, 60), store("c", 300.0))))
        assertEquals(VisitDecision.NewVisit(DiagnosticsReport.VisitBreak.OVER_UNCERTAIN),
            decide(visit(uncertain = true), check(fix(120.0, 60), b), 1 * minute))
    }

    // --- two readings next door ---

    private fun sighted(vararg names: MerchantOption, at: FixObservation = fix(40.0, 30), v: VisitLock.Visit = visit()) =
        held(decide(v, check(at, *names))).also { assertTrue(it.confirmNextDoor) }.update!!
    private val pair = VisitDecision.NewVisit(DiagnosticsReport.VisitBreak.PAIR)
    private fun confirm(v: VisitLock.Visit, fix: FixObservation, vararg names: MerchantOption, dense: Boolean = false,
        recheck: Boolean = true, motion: Long = 0L) =
        decide(v, check(fix, *names, dense = dense, confirmation = true, recheck = recheck, motion = motion))

    @Test fun `a second slow sharp reading 10 to 150 s later is the shop next door`() {
        val v = sighted(near)
        assertEquals(pair, confirm(v, fix(40.0, 40), near))
        assertEquals(pair, confirm(v, fix(40.0, 180), near))
        assertEquals(pair, confirm(v, fix(40.0, 60, acc = 25f, speed = 1f), near))
        for (bad in listOf(fix(40.0, 39), fix(40.0, 181), fix(40.0, 60, acc = 26f), fix(40.0, 60, speed = 1.1f)))
            assertEquals(bad.toString(), HoldRule.UNSTABLE_CANDIDATE, held(confirm(v, bad, near)).rule)
    }

    /** 2026-12-21: the first reading is often from the parking lot, 40 m short and before the walk in. */
    @Test fun `sparse readings may be apart and after motion, dense ones must be stable`() {
        val v = sighted(near, at = fix(30.0, 30, speed = 1.2f))
        assertEquals(pair, confirm(v, fix(65.0, 45), near, motion = s0 + 31 * second))
        assertTrue(confirm(v, fix(65.0, 45), near, dense = true, recheck = false) is VisitDecision.Recheck)
        val dense = sighted(near)
        assertEquals(pair, confirm(dense, fix(45.0, 60), near, dense = true))
        assertEquals(HoldRule.UNSTABLE_CANDIDATE,
            held(confirm(dense, fix(45.0, 60), near, dense = true, motion = s0 + 31 * second)).rule)
    }

    /** 2026-12-23: one candidate slot made the second store in a row wait for the first. */
    @Test fun `the nearest store must be in the earlier reading, in any order or company`() {
        val c = store("c", 55.0)
        assertEquals(pair, confirm(sighted(near, c), fix(50.0, 60), c, near))
        assertEquals(HoldRule.UNSTABLE_CANDIDATE, held(confirm(sighted(near), fix(50.0, 60), c, near)).rule)
        // B, C, B: C in between costs B nothing.
        val both = held(confirm(sighted(near), fix(50.0, 60), c)).update!!
        assertEquals(pair, confirm(both, fix(40.0, 90), near))
    }

    @Test fun `the same reading again is not a second one, and the earlier one is kept`() {
        val v = sighted(near)
        val same = held(decide(v, check(fix(40.0, 30), near)))
        assertEquals(v, same.update)
        val soon = held(decide(v, check(fix(40.0, 35), near))).update!!
        assertEquals(listOf(s0 + 30 * second), soon.sightings.map { it.fix.elapsedRealtimeNanos })
        val late = held(decide(v, check(fix(40.0, 200), near))).update!!
        assertEquals("one too old to pair is replaced", listOf(s0 + 200 * second), late.sightings.map { it.fix.elapsedRealtimeNanos })
    }

    @Test fun `at most three readings are kept, the newest`() {
        var v = visit()
        for (i in 1..5L) v = held(decide(v, check(fix(40.0, 30 + i), store("s$i", 40.0)))).update!!
        assertEquals(listOf("s3", "s4", "s5"), v.sightings.map { it.storeIds.single() })
    }

    @Test fun `a blurry reading looks again without being kept`() {
        val d = held(decide(visit(), check(fix(40.0, 30, acc = 30f), near)))
        assertTrue(d.confirmNextDoor)
        assertTrue(d.update!!.sightings.isEmpty())
    }

    @Test fun `a confirmation looks once more, then stops`() {
        val v = sighted(near)
        val more = confirm(v, fix(40.0, 45, speed = 1.4f), near, recheck = false) as VisitDecision.Recheck
        val last = held(confirm(more.update, fix(40.0, 55, speed = 1.4f), near))
        assertEquals(HoldRule.UNSTABLE_CANDIDATE, last.rule)
        assertFalse(last.confirmNextDoor)
    }

    // --- departure ---

    @Test fun `departure needs a sharp fix newer than the anchor and outside 250 m`() {
        val v = visit()
        val now = s0 + 10 * second
        val outside = fix(1_100.0, 10)
        assertEquals(VisitLock.Departure.FAR, VisitLock.departure(v, outside, now))
        assertNull(VisitLock.departure(v, fix(0.0, 10), now)) // inside
        assertNull(VisitLock.departure(v, outside.copy(accuracyM = 150f), now)) // coarse
        assertNull(VisitLock.departure(v, outside, now + VisitLock.DEPARTURE_MAX_FIX_AGE_NANOS + 1)) // old
        assertNull(VisitLock.departure(v, outside.copy(elapsedRealtimeNanos = s0), s0 + 1)) // not newer than anchor
        assertNull(VisitLock.departure(v.copy(departed = true), outside, now)) // already over
    }

    @Test fun `a sharp car-speed fix after the anchor departs, even near the store`() {
        val v = visit()
        val now = s0 + 20 * second
        val fast = fix(110.0, 20, speed = 12f)
        assertEquals(VisitLock.Departure.CAR_SPEED, VisitLock.departure(v, fast, now))
        assertEquals(VisitLock.Departure.CAR_SPEED, VisitLock.departure(v, fast.copy(speedMps = ArrivalPolicy.CAR_SPEED_MPS), now))
        assertNull(VisitLock.departure(v, fast.copy(speedMps = 7.9f), now)) // below car speed
        assertNull(VisitLock.departure(v, fast.copy(accuracyM = 26f), now)) // blurry
        // 2026-12-23: sharp 8-10 m/s fixes arrived 18-51 s late. A late one still shows the phone left.
        assertEquals(VisitLock.Departure.CAR_SPEED, VisitLock.departure(v, fast, now + 51 * second))
        assertNull(VisitLock.departure(v, fast, now + VisitLock.DEPARTURE_MAX_FIX_AGE_NANOS + 1)) // too old
        assertNull(VisitLock.departure(v, fast.copy(elapsedRealtimeNanos = s0), s0 + 1)) // not after the anchor
        assertEquals(VisitLock.Departure.FAR, VisitLock.departure(v, fix(1_100.0, 20, speed = 12f), now)) // far wins
    }

    @Test fun `an uncertain visit's floor is its post, and none is left after a reboot`() {
        val now = s0 + 20 * second
        val v = visit(uncertain = true).copy(postedElapsedNanos = now - 5 * second)
        val fast = fix(110.0, 20, speed = 12f)
        assertEquals(VisitLock.Departure.CAR_SPEED, VisitLock.departure(v, fast, now))
        // Crossing the lot between the support fix and the alert is not leaving.
        assertNull(VisitLock.departure(v, fast.copy(elapsedRealtimeNanos = now - 6 * second), now))
        val far = fix(1_100.0, 14)
        assertNull(VisitLock.departure(v, far, now))
        val rebooted = v.copy(postedElapsedNanos = 0L, anchorNanos = 0L)
        assertEquals(VisitLock.Departure.FAR, VisitLock.departure(rebooted, far, now))
        assertNull(VisitLock.departure(rebooted, fast, now))
    }

    // --- did the phone leave the alert's spot (re-alerts) ---

    @Test fun `leaving the spot is measured past both accuracies`() {
        assertFalse(VisitLock.leftSpot(visit(), fix(55.0, 60)))
        assertTrue(VisitLock.leftSpot(visit(), fix(56.0, 60)))
        assertFalse(VisitLock.leftSpot(visit().copy(accuracyM = null), fix(200.0, 60)))
        assertTrue(VisitLock.leftSpot(visit().copy(accuracyM = null), fix(251.0, 60)))
    }
}
