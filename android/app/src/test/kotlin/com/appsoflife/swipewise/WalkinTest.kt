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

    /** A city trip, in distances: the restaurant each alert was for, and what the list held. */
    @Test fun `a list holds every store the phone is likely at`() {
        fun listed(accuracyM: Double, vararg edges: Double) =
            StoreResolver.resolveAtStore(edges.map { c("at$it", it) }, accuracyM)!!.map { it.merchantId.removePrefix("at").toDouble() }
        assertEquals(listOf(1.0, 4.0, 12.0, 15.0, 18.0), listed(13.0, 1.0, 4.0, 12.0, 15.0, 18.0, 23.0))
        assertEquals(listOf(8.0, 19.0, 49.0, 60.0), listed(49.0, 8.0, 19.0, 49.0, 60.0, 61.0))
        assertEquals("never less than about as close as the nearest", listOf(20.0, 32.0), listed(5.0, 20.0, 32.0, 33.0))
        assertEquals("one store alone stays one", listOf(3.0), listed(10.0, 3.0, 17.0))
        assertEquals("a fix that can't order stores lists no more", listOf(0.0, 25.0), listed(51.0, 0.0, 25.0, 41.0))
        assertEquals("the closest eight", 8, listed(40.0, *(1..12).map { it * 4.0 }.toDoubleArray()).size)
    }

    @Test
    fun `how far past the nearest store follows the fix accuracy`() {
        val stores = listOf(c("a", 4.0), c("b", 22.0), c("c", 30.0))
        fun ids(accuracyM: Double) = StoreResolver.resolveAtStore(stores, accuracyM)!!.map { it.merchantId }
        assertEquals(listOf("a"), ids(10.0))
        assertEquals(listOf("a", "b"), ids(18.0))
        // Inside the circle the phone is likely in: 1.6 times 25 m.
        assertEquals(listOf("a", "b", "c"), ids(25.0))
        assertEquals(listOf("a", "b", "c"), ids(50.0))
        // Clamped: a 51 m fix allows at most 25 m past the nearest, a 5 m fix still 12 m.
        assertEquals(listOf("a", "b"), ids(51.0))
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
    fun `a store 93 m away is not one the user is in`() {
        // The 2026-10-17 red light: nearest store 93 m, fix accuracy 12 m.
        assertFalse(StoreResolver.atStore(93.0, 12.0))
        // Inside Costco: 2 m from its pin at 18 m accuracy.
        assertTrue(StoreResolver.atStore(2.0, 18.0))
    }

    /** Owner, 2026-12-24: the fix's accuracy adds no reach, unless it is too rough to measure 60 m. */
    @Test
    fun `no store past 60 m is named, however uncertain a usable fix is`() {
        fun named(accuracy: Double, vararg metres: Double) = StoreResolver.resolveAtStore(
            metres.map { StoreResolver.Candidate(store("s${it.toInt()}"), it) }, accuracy)?.map { it.merchantId }
        assertEquals(listOf("s60"), named(50.0, 60.0))
        assertNull(named(50.0, 60.1))
        assertEquals("nor listed beside a nearer one", listOf("s50"), named(25.0, 50.0, 70.0))
        assertEquals(listOf("s110"), named(55.0, 110.0))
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
        val losing = counter.copy(bestCurrency = "USD", bestCost = 0.5)
        assertEquals(listOf("counter", "main"), StoreResolver.foldSameAdvice(listOf(losing, main)).map { it.merchantId })
        assertEquals(listOf("main"), StoreResolver.foldSameAdvice(listOf(losing, main.copy(bestCost = 0.5))).map { it.merchantId })
        val offer = counter.copy(bestCurrency = "USD", offer = "10% back")
        assertEquals(listOf("counter", "main"), StoreResolver.foldSameAdvice(listOf(offer, main)).map { it.merchantId })
        assertEquals(listOf("main"), StoreResolver.foldSameAdvice(listOf(offer, main.copy(offer = "10% back"))).map { it.merchantId })
        val refused = main.copy(bestCardName = null, bestRate = null, noCardReason = "Costco takes Visa only")
        val noCard = refused.copy(merchantId = "counter", mainStore = false)
        assertEquals(listOf("main"), StoreResolver.foldSameAdvice(listOf(noCard, refused)).map { it.merchantId })
        assertEquals(listOf("counter", "main"), StoreResolver.foldSameAdvice(listOf(noCard.copy(noCardReason = null), refused)).map { it.merchantId })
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
