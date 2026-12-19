package com.appsoflife.swipewise

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WalkinTest {
    // Each test store gets its own card, so folding by card advice leaves it alone.
    private fun store(id: String) = MerchantOption(id, id, null, "card-$id", null)

    private fun c(id: String, m: Double) = StoreResolver.Candidate(store(id), m)

    @Test
    fun `transit and ATM candidates cannot resolve or enter fallback lists`() {
        val shop = store("shop").copy(lat = 40.0, lng = -74.0, placeType = "store")
        for (type in listOf("bus_stop", "lodging", "apartment_building", "apartment_complex", "atm")) {
            val transit = store(type).copy(lat = 40.0, lng = -74.0, placeType = type)
            assertFalse(transit.walkinEligible)
            assertEquals(listOf(shop), StoreResolver.candidates(listOf(transit, shop), 40.0, -74.0, 100.0).map { it.option })
            assertEquals(listOf(shop), StoreResolver.capped(listOf(transit, shop), null, null))
            val candidates = listOf(StoreResolver.Candidate(transit, 0.0), StoreResolver.Candidate(shop, 20.0))
            assertEquals(listOf(shop), StoreResolver.resolveAtStore(candidates, 5.0))
            assertTrue(StoreResolver.resolve(listOf(StoreResolver.Candidate(transit, 0.0)), 10.0).isEmpty())
            assertTrue(StoreResolver.capped(listOf(transit), 40.0, -74.0).isEmpty())
        }
        assertTrue(store("train").copy(placeType = "train_station").walkinEligible)
        for (type in listOf("bus_station", "transit_station", "subway_station", "hotel")) {
            assertTrue(store(type).copy(placeType = type).walkinEligible)
        }
        assertFalse(store("legacy").copy(category = "Transit").walkinEligible)
        assertFalse(store("legacy-hotel").copy(category = "Hotels").walkinEligible)
    }

    @Test
    fun `clearly closest store is named alone`() {
        // Kyoto 12 m away, the ATM and Lenny's next door well beyond the ambiguity band.
        val picked = StoreResolver.resolve(listOf(c("atm", 60.0), c("kyoto", 12.0), c("lennys", 75.0)), 25.0)
        assertEquals(listOf("kyoto"), picked.map { it.merchantId })
    }

    @Test
    fun `the ambiguity window follows the fix accuracy, clamped to 12-25 m`() {
        val stores = listOf(c("a", 4.0), c("b", 22.0), c("c", 30.0))
        fun ids(accuracyM: Double) = StoreResolver.resolveAtStore(stores, accuracyM)!!.map { it.merchantId }
        assertEquals(listOf("a"), ids(10.0))
        assertEquals(listOf("a", "b"), ids(25.0))
        assertEquals(listOf("a", "b"), ids(18.0))
        // Clamped: a 50 m fix allows at most 25 m, a 5 m fix still 12 m.
        assertEquals(listOf("a", "b"), ids(50.0))
        val close = listOf(c("a", 0.0), c("d", 11.0))
        assertEquals(listOf("a", "d"), StoreResolver.resolveAtStore(close, 5.0)!!.map { it.merchantId })
    }

    @Test
    fun `stores too close to tell apart become a short list, closest first`() {
        val picked = StoreResolver.resolve(
            listOf(c("b", 30.0), c("a", 20.0), c("c", 44.0), c("far", 90.0)),
            25.0,
        )
        assertEquals(listOf("a", "b", "c"), picked.map { it.merchantId })
    }

    @Test
    fun `the list is capped and de-duplicated across overlapping fences`() {
        val picked = StoreResolver.resolve(
            listOf(c("a", 1.0), c("a", 2.0)) + ('b'..'j').mapIndexed { i, id -> c("$id", 3.0 + i) },
            10.0,
        )
        assertEquals(listOf("a", "b", "c", "d", "e", "f", "g", "h"), picked.map { it.merchantId })
        assertTrue(StoreResolver.resolveTruncated(listOf(c("a", 1.0)) + ('b'..'j').map { c("$it", 3.0) }, 10.0))
    }

    // 2026-12-19: six storefronts within 19 m and a 17 m fix; the store the owner was in came 5th
    // and a four-store list left it out. Every store the fix can't tell apart is offered.
    @Test
    fun `every storefront the fix can't tell apart is offered, up to eight`() {
        val picked = StoreResolver.resolve(
            listOf(c("salon", 3.0), c("curry", 5.0), c("street", 9.0), c("phone", 12.0),
                c("chicken", 14.0), c("halal", 14.0), c("pharmacy", 30.0)),
            17.0,
        )
        assertEquals(listOf("salon", "curry", "street", "phone", "chicken", "halal"), picked.map { it.merchantId })
    }

    @Test
    fun `nothing within reach resolves to nothing`() {
        assertTrue(StoreResolver.resolve(emptyList(), 10.0).isEmpty())
    }

    @Test
    fun `a second alert nearby within the window is the same visit`() {
        val last = VisitLock.Visit(40.5014, -74.8549, 1_000_000L)
        // ~60 m away, 2 minutes later: the neighbour's overlapping fence.
        assertTrue(VisitLock.isSameVisit(last, 40.5019, -74.8549, 1_000_000L + 120_000L))
    }

    @Test
    fun `far away or after the window is a new visit`() {
        val last = VisitLock.Visit(40.5014, -74.8549, 1_000_000L)
        // ~2.7 km away (Buffalo Wild Wings vs Chick-fil-A), minutes later.
        assertFalse(VisitLock.isSameVisit(last, 40.5262, -74.8543, 1_000_000L + 300_000L))
        // Same spot, but after the window.
        assertFalse(VisitLock.isSameVisit(last, 40.5014, -74.8549, 1_000_000L + VisitLock.WINDOW_MS))
        assertFalse(VisitLock.isSameVisit(null, 40.5014, -74.8549, 0L))
    }

    @Test
    fun `walking next door, two consecutive sharp fixes naming a new store are a new visit`() {
        val last = VisitLock.Visit(
            40.5014, -74.8549, 1_000_000L, "m_a",
            listOf("a"),
        )
        val later = 1_000_000L + 300_000L
        // First check naming store b is held back in case it's a single indoor-drift fix.
        assertTrue(VisitLock.isSameVisit(last, 40.50176, -74.8549, later, listOf(store("b"))))
        val sample = 1_000_000_000_000L
        val afterFirst = VisitLock.refresh(last, later, listOf(store("b")), "m_b", sample)
        assertEquals("b", afterFirst.nextDoorCandidateId)
        // Second consecutive check naming store b confirms the move next door.
        assertTrue(VisitLock.isSameVisit(afterFirst, 40.50176, -74.8549, later, listOf(store("b")), sample))
        assertEquals(last.atMillis, afterFirst.atMillis)
        assertEquals(last.fenceId, afterFirst.fenceId)
        assertFalse(VisitLock.isSameVisit(afterFirst, 40.50176, -74.8549, later + 60_000L, listOf(store("b")), sample + 60_000_000_000L))
        // If the second check drifts back to store a, the candidate resets.
        val driftedBack = VisitLock.refresh(afterFirst, later + 60_000L, listOf(store("a")), "m_a")
        assertNull(driftedBack.nextDoorCandidateId)
        assertTrue(VisitLock.isSameVisit(driftedBack, 40.50176, -74.8549, later + 120_000L, listOf(store("b"))))
        // Still in store a, or a fix too close to tell a from b: same visit.
        assertTrue(VisitLock.isSameVisit(last, 40.5014, -74.8549, later, listOf(store("a"))))
        assertTrue(VisitLock.isSameVisit(last, 40.5014, -74.8549, later, listOf(store("b"), store("a"))))
        // No sharp fix: nothing says the store changed.
        assertTrue(VisitLock.isSameVisit(last, 40.50176, -74.8549, later, null))
    }

    @Test
    fun `a same-brand counter stays held back but an independent next-door store is released on the second check`() {
        // Same-brand counter/store (e.g. Costco Wholesale -> Costco Bakery) stays held back even after two consecutive checks.
        val costcoWholesale = MerchantOption("costco_main", "Costco Wholesale", null, "Costco Visa", 2.0, brandId = "costco")
        val costcoBakery = MerchantOption("costco_bakery", "Costco Bakery", null, "Costco Visa", 2.0, brandId = "costco")
        val costcoVisit = VisitLock.Visit(
            40.5014, -74.8549, 1_000_000L, "m_costco",
            listOf("costco_main"),
            brandIds = listOf("costco"), confirmed = true,
        )
        val sample1 = 1_000_000_000_000L
        val check1Time = 1_000_000L + 60_000L
        assertTrue(VisitLock.isSameVisit(costcoVisit, 40.5016, -74.8549, check1Time, listOf(costcoBakery), sample1))
        val costcoRefreshed = VisitLock.refresh(costcoVisit, check1Time, listOf(costcoBakery), "m_costco", sample1)
        assertNull(costcoRefreshed.nextDoorCandidateId)
        val sample2 = sample1 + 60_000_000_000L
        val check2Time = check1Time + 60_000L
        assertTrue(VisitLock.isSameVisit(costcoRefreshed, 40.5016, -74.8549, check2Time, listOf(costcoBakery), sample2))

        // Independent next-door store with the same card advice (e.g. Starbucks -> Dunkin)
        // is held back on the first check and breaks the visit lock on the second consecutive check.
        val coffee = MerchantOption("starbucks", "Starbucks", null, "Gold", 4.0)
        val other = MerchantOption("dunkin", "Dunkin", null, "Gold", 4.0)
        val last = VisitLock.Visit(
            40.5014, -74.8549, 1_000_000L, "m_s",
            listOf("starbucks"),
            confirmed = true,
        )
        val sample = 1_000_000_000_000L
        val later = 1_000_000L + 60_000L
        assertTrue(VisitLock.isSameVisit(last, 40.5016, -74.8549, later, listOf(other), sample))
        val afterFirst = VisitLock.refresh(last, later, listOf(other), "m_d", sample)
        assertEquals("dunkin", afterFirst.nextDoorCandidateId)
        assertFalse(VisitLock.isSameVisit(afterFirst, 40.5016, -74.8549, later + 60_000L, listOf(other), sample + 60_000_000_000L))
    }

    @Test
    fun `the same store is held within the visit lock and alerts again once window and linger expire`() {
        val s = store("store_a")
        val last = VisitLock.Visit(
            40.5014, -74.8549, 1_000_000L, "m_a",
            listOf("store_a"),
            confirmed = true,
        )
        assertTrue(VisitLock.isSameVisit(last, 40.5014, -74.8549, 1_000_000L + 5 * 60_000L, listOf(s)))
        val expiredTime = 1_000_000L + VisitLock.WINDOW_MS + VisitLock.LINGER_MS + 1_000L
        assertFalse(VisitLock.isActive(last, expiredTime))
        assertFalse(VisitLock.isSameVisit(last, 40.5014, -74.8549, expiredTime, listOf(s)))
    }

    @Test
    fun `a visit first named by a coarse fix is corrected, not alerted twice`() {
        // Costco 2026-10-17: the first alert came from a 244 m fix, so the visit
        // remembers no store, and the sharp look at Costco Wholesale is held back.
        val last = VisitLock.Visit(40.5014, -74.8549, 1_000_000L, "m_tire")
        assertTrue(VisitLock.isSameVisit(last, 40.5016, -74.8549, 1_200_000L, listOf(store("costco"))))
    }

    private fun at(id: String, lat: Double, footprint: Double = 0.0) =
        MerchantOption(id, id, null, "card-$id", null, lat, -74.8549, footprint)

    @Test
    fun `inside a big-box store, the store beats the pad site out front`() {
        // User at 40.5014. Target's pin ~150 m north, Starbucks ~90 m south.
        val opts = listOf(at("target", 40.50275, footprint = 80.0), at("starbucks", 40.50059))
        val picked = StoreResolver.resolve(StoreResolver.candidates(opts, 40.5014, -74.8549, 200.0), 10.0)
        assertEquals("target", picked.first().merchantId)
    }

    @Test
    fun `a plaza's own pin never leads when a store is in reach`() {
        // 2026-10-19: JPA Plaza (pin mid-lot, big-box footprint) at 0 m beat
        // Desi Halal Meat & Fish at 9 m, the store the user was in.
        val plaza = at("jpa-plaza", 40.5014, footprint = 80.0).copy(plaza = true)
        val opts = listOf(plaza, at("desi-halal", 40.50148))
        val picked = StoreResolver.resolve(StoreResolver.candidates(opts, 40.5014, -74.8549, 200.0), 10.0)
        assertEquals(listOf("desi-halal"), picked.map { it.merchantId })
        assertEquals(listOf("desi-halal"), StoreResolver.capped(opts, 40.5014, -74.8549).map { it.merchantId })
        // Alone, it is still offered.
        assertEquals(listOf("jpa-plaza"), StoreResolver.capped(listOf(plaza), null, null).map { it.merchantId })
    }

    @Test
    fun `alert rates say x for points and miles, percent for cash back`() {
        assertEquals("3%", NotificationHelper.formatRate(3.0, "USD"))
        assertEquals("1.5%", NotificationHelper.formatRate(1.5, null))
        assertEquals("4x points", NotificationHelper.formatRate(4.0, "POINTS"))
        assertEquals("2x miles", NotificationHelper.formatRate(2.0, "MILES"))
    }

    @Test
    fun `candidates outside reach are dropped`() {
        val opts = listOf(at("near", 40.5015), at("far", 40.5050))
        val c = StoreResolver.candidates(opts, 40.5014, -74.8549, 150.0)
        assertEquals(listOf("near"), c.map { it.option.merchantId })
    }

    @Test
    fun `the fallback list is capped to the closest eight`() {
        val opts = (1..10).map { at("s$it", 40.5014 + it * 0.0001) }.reversed()
        val capped = StoreResolver.capped(opts, 40.5014, -74.8549)
        assertEquals((1..8).map { "s$it" }, capped.map { it.merchantId })
        assertTrue(StoreResolver.cappedTruncated(opts, 40.5014, -74.8549))
    }

    @Test
    fun `an uncertain morning visit cannot suppress a sharp lunch arrival`() {
        val morning = VisitLock.Visit(40.50, -74.85, 1_000_000L, "m_guess")
        val fallback = VisitLock.refresh(morning, 1_000_000L + 120_000L)
        assertEquals(morning, fallback)
        assertFalse(VisitLock.isSameVisit(fallback, 40.50, -74.85, 1_000_000L + 2L * 3600_000L, listOf(store("lunch"))))
        val corrected = VisitLock.refresh(morning, 1_200_000L, listOf(store("actual")), "m_actual")
        assertEquals(listOf("actual"), corrected.merchantIds)
        assertTrue(corrected.confirmed)
    }

    @Test
    fun `a store 93 m away is not one the user is in`() {
        // The 2026-10-17 red light: nearest store 93 m, fix accuracy 12 m.
        assertFalse(StoreResolver.atStore(93.0, 12.0))
        // Inside Costco: 2 m from its pin at 18 m accuracy.
        assertTrue(StoreResolver.atStore(2.0, 18.0))
    }

    @Test
    fun `a stay that keeps being held back keeps the lock`() {
        // Alert at 17:08, held back at 17:25 (lock restarted), next check 17:33.
        val start = VisitLock.Visit(40.362, -74.303, 0L, "m_a", listOf("a"))
        val refreshed = start.copy(atMillis = 17L * 60_000L)
        val at1733 = 25L * 60_000L
        assertTrue(VisitLock.isSameVisit(start, 40.362, -74.303, at1733))
        assertTrue(VisitLock.isSameVisit(refreshed, 40.362, -74.303, at1733))
    }

    private fun advised(id: String, card: String?, rate: Double?) = MerchantOption(id, id, null, card, rate)

    @Test
    fun `same-brand counters fold into their main store when advice matches`() {
        // Costco's bakery and kiosk get the Costco card; Starbucks inside a
        // Target earns differently, so it stays.
        val picked = StoreResolver.resolve(
            listOf(
                StoreResolver.Candidate(advised("costco", "Costco Visa", 2.0).copy(brandId = "costco", mainStore = true), 0.0),
                StoreResolver.Candidate(advised("bakery", "Costco Visa", 2.0).copy(brandId = "costco"), 24.0),
                StoreResolver.Candidate(advised("starbucks", "Gold", 4.0), 20.0),
            ),
            25.0,
        )
        assertEquals(listOf("costco", "starbucks"), picked.map { it.merchantId })
    }

    @Test
    fun `a counter sharing the main store's pin folds into the main store`() {
        // ShopRite's pharmacy and supermarket share one pin and one card; list
        // order used to name the pharmacy (2026-10-22).
        fun shoprite(id: String, main: Boolean) =
            MerchantOption(id, id, null, "Gold", 3.0, brandId = "shoprite", mainStore = main)
        val picked = StoreResolver.resolve(
            listOf(
                StoreResolver.Candidate(shoprite("pharmacy", false), 14.0),
                StoreResolver.Candidate(shoprite("supermarket", true), 14.0),
            ),
            10.0,
        )
        assertEquals(listOf("supermarket"), picked.map { it.merchantId })
        // Another brand's main store with the same card never takes the place
        // of the nearer store.
        val acme = MerchantOption("acme", "acme", null, "Gold", 3.0, brandId = "acme", mainStore = true)
        val other = StoreResolver.resolve(
            listOf(
                StoreResolver.Candidate(shoprite("pharmacy", false), 10.0),
                StoreResolver.Candidate(acme, 20.0),
            ),
            10.0,
        )
        assertEquals(listOf("pharmacy", "acme"), other.map { it.merchantId })
    }

    @Test
    fun `independent restaurants with identical advice remain separate choices`() {
        val picked = StoreResolver.resolve(listOf(
            StoreResolver.Candidate(advised("thai", "Dining Card", 3.0), 0.0),
            StoreResolver.Candidate(advised("chicken", "Dining Card", 3.0), 5.6),
            StoreResolver.Candidate(advised("pizza", "Dining Card", 3.0).copy(brandId = "pizza", mainStore = true), 11.0),
        ), 10.0)
        assertEquals(listOf("thai", "chicken", "pizza"), picked.map { it.merchantId })
    }

    @Test
    fun `fallback in mixed plaza keeps independent dining choices instead of card groups`() {
        fun shop(id: String, offset: Double, card: String) =
            advised(id, card, 3.0).copy(lat = 40.0 + offset, lng = -74.0)
        val choices = StoreResolver.capped(listOf(
            shop("thai", 0.0, "Dining Card"),
            shop("mobile", 0.0003, "Other Card"),
            shop("pizza", 0.0001, "Dining Card"),
            shop("carwash", 0.00045, "Other Card"),
            shop("doner", 0.00015, "Dining Card"),
            shop("chicken", 0.00005, "Dining Card"),
        ), 40.0, -74.0)
        assertEquals(listOf("thai", "chicken", "pizza", "doner", "mobile", "carwash"), choices.map { it.merchantId })
        val (remembered, reordered) = StoreResolver.preferPicked(choices, mapOf("chicken" to 10L))
        assertTrue(reordered)
        assertEquals("chicken", remembered.first().merchantId)
        assertEquals(choices.map { it.merchantId }.toSet(), remembered.map { it.merchantId }.toSet())
    }

    @Test
    fun `same-brand standalone stores without a main store remain distinct`() {
        val a = advised("a", "Card", 3.0).copy(brandId = "brand")
        val b = a.copy(merchantId = "b")
        assertEquals(listOf("a", "b"), StoreResolver.foldSameAdvice(listOf(a, b)).map { it.merchantId })
        assertEquals(listOf("a", "b"), StoreResolver.foldSameAdvice(listOf(a.copy(mainStore = true), b.copy(mainStore = true))).map { it.merchantId })
    }

    @Test
    fun `main store never absorbs a counter with different rewards or currency`() {
        val main = advised("main", "Card", 3.0).copy(brandId = "brand", mainStore = true, bestCurrency = "USD")
        val counter = main.copy(merchantId = "counter", mainStore = false, bestCurrency = "POINTS")
        assertEquals(listOf("counter", "main"), StoreResolver.foldSameAdvice(listOf(counter, main)).map { it.merchantId })
        assertEquals(listOf("counter", "main"), StoreResolver.foldSameAdvice(listOf(counter.copy(bestCurrency = "USD", bestRate = 4.0), main)).map { it.merchantId })
    }

    @Test
    fun `a visit lingers past its window until the user leaves its fence`() {
        // Last held back at 15:32; the walk next door came at 15:56.
        val visit = VisitLock.Visit(40.50, -74.85, 0L, "m_gym", listOf("gym"))
        val at1556 = 24L * 60_000L
        assertTrue(VisitLock.isActive(visit, at1556))
        assertFalse(VisitLock.isActive(visit.copy(left = true), at1556))
        assertFalse(VisitLock.isActive(visit.copy(fenceId = null), at1556))
        assertFalse(VisitLock.isActive(visit, 8L * 3600_000L))
        assertFalse(VisitLock.isActive(visit.copy(departed = true), at1556))
    }

    @Test
    fun `the last pick goes first, nothing is dropped, most recent wins`() {
        val opts = listOf(store("pharmacy"), store("patidar"))
        val (none, noneReordered) = StoreResolver.preferPicked(opts, emptyMap())
        assertEquals(listOf("pharmacy", "patidar"), none.map { it.merchantId })
        assertFalse(noneReordered)
        val (once, reordered) = StoreResolver.preferPicked(opts, mapOf("patidar" to 100L))
        assertEquals(listOf("patidar", "pharmacy"), once.map { it.merchantId })
        assertTrue(reordered)
        val (later, _) = StoreResolver.preferPicked(opts, mapOf("patidar" to 100L, "pharmacy" to 200L))
        assertEquals(listOf("pharmacy", "patidar"), later.map { it.merchantId })
    }

    @Test
    fun `distance is roughly right`() {
        val d = distanceM(40.5014, -74.8549, 40.5262, -74.8543)
        assertTrue("got $d", d in 2700.0..2800.0)
    }

    @Test
    fun `fromChannelMap preserves brand_id and main_store for foldSameAdvice`() {
        val pharmacy = MerchantOption.fromChannelMap(
            mapOf(
                "merchant_id" to "sr-pharm",
                "name" to "ShopRite Pharmacy",
                "best_card_name" to "Amex Gold",
                "best_rate" to 4.0,
                "brand_id" to "shoprite",
                "main_store" to false,
            ),
        )
        val main = MerchantOption.fromChannelMap(
            mapOf(
                "merchant_id" to "sr-main",
                "name" to "ShopRite",
                "best_card_name" to "Amex Gold",
                "best_rate" to 4.0,
                "brand_id" to "shoprite",
                "main_store" to true,
            ),
        )
        val folded = StoreResolver.foldSameAdvice(listOf(pharmacy, main))
        assertEquals(listOf("sr-main"), folded.map { it.merchantId })
    }

    @Test
    fun `plaza pin at 0 m cannot pass atStore when real store is 120 m away`() {
        val plaza = store("plaza").copy(plaza = true, footprintM = 80.0)
        val storeA = store("a")
        val resolved = StoreResolver.resolveAtStore(
            listOf(
                StoreResolver.Candidate(plaza, 0.0),
                StoreResolver.Candidate(storeA, 120.0),
            ),
            accuracyM = 10.0,
        )
        assertNull(resolved)
    }

    @Test
    fun `visit lock active within 250 m and refresh clears left`() {
        val visit = VisitLock.Visit(40.5014, -74.8549, 1_000_000L, "m_a", listOf("a"), left = true)
        assertEquals(visit, VisitLock.refresh(visit, 1_060_000L, fenceId = "m_b"))
        val refreshed = VisitLock.refresh(visit, 1_060_000L, listOf(store("a")), "m_b")
        assertFalse(refreshed.left)
        assertEquals("m_b", refreshed.fenceId)
        assertTrue(VisitLock.isActive(refreshed, 1_100_000L, 40.5015, -74.8549))
        assertFalse(VisitLock.isActive(refreshed, 1_100_000L, 40.5200, -74.8549))
    }

    @Test
    fun `separate legitimate trips do not establish residency`() {
        val day = 24L * 60L * 60L * 1000L
        for (i in 1..3) {
            val previous = VisitLock.Visit(40.50, -74.85, (i - 1) * day, "m_station", listOf("station"), departed = true)
            assertFalse(VisitLock.isSameVisit(previous, 40.50, -74.85, i * day, listOf(store("station"))))
        }
    }

    @Test
    fun `registrationSignature is stable for identical geometry and changes on edits`() {
        val zone = mapOf(
            "geofence_id" to "m_1",
            "lat" to 40.5,
            "lng" to -74.8,
            "radius_m" to 100,
            "dwell_seconds" to 60,
            "options" to listOf(mapOf("merchant_id" to "1", "name" to "Store")),
        )
        val boundary = mapOf("geofence_id" to "boundary", "lat" to 40.5, "lng" to -74.8, "radius_m" to 300)
        val h1 = GeofencePlugin.registrationSignature(listOf(zone), boundary, 60_000)
        val h2 = GeofencePlugin.registrationSignature(listOf(zone), boundary, 60_000)
        val h3 = GeofencePlugin.registrationSignature(listOf(zone + ("dwell_seconds" to 120)), boundary, 60_000)
        assertEquals(h1, h2)
        assertNotEquals(h1, h3)
    }
}
