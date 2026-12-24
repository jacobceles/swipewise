package com.appsoflife.swipewise

import android.content.Context
import android.location.Location
import android.os.SystemClock
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * 2026-12-21: a store alerted, left and revisited 2 h later stayed silent behind the 6 h
 * cooldown. A store may alert again once the visit that alerted it ended (or another store
 * alerted since) and 30 min have passed; a drive-by (ended within 3 min) clears it at once.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MerchantCooldownTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val store get() = CooldownStore(context)
    private val t0 = 1_800_000_000_000L
    private val min = 60_000L
    private fun option(id: String) = MerchantOption(id, "Synthetic $id", "Retail", "Card", 1.0)

    @Before fun setUp() {
        SystemClock.sleep(1_000_000L)
        BootIdentity.testBootCount = 1
        GeofencePlugin.accountEpoch = 1
        resetArrivalPersistence(context)
    }

    @After fun tearDown() {
        resetArrivalPersistence(context)
        BootIdentity.testBootCount = null
    }

    @Test fun `a store with no alert may alert`() {
        assertTrue(store.mayAlert("a", t0))
    }

    @Test fun `without a departure or another alert the store waits the full six hours`() {
        store.markNotified(option("a"), t0)
        assertFalse(store.mayAlert("a", t0 + 5 * 60 * min))
        assertTrue(store.mayAlert("a", t0 + 6 * 60 * min))
    }

    @Test fun `after the visit ended the store may alert again 30 min after its alert`() {
        store.markNotified(option("a"), t0)
        store.departed(listOf("a", "b"), t0 + 20 * min)
        assertFalse(store.mayAlert("a", t0 + 29 * min))
        assertTrue(store.mayAlert("a", t0 + 30 * min))
    }

    // Two stores in one building must not trade alerts all through a sit-down.
    @Test fun `another store alerting does not end the wait, being measured leaving does`() {
        store.markNotified(option("a"), t0)
        store.markNotified(option("b"), t0 + 10 * min)
        assertFalse(store.mayAlert("a", t0 + 60 * min))
        store.left(listOf("a", "never alerted"), t0 + 60 * min)
        assertTrue(store.mayAlert("a", t0 + 60 * min))
        assertFalse("b's own wait is unchanged", store.mayAlert("b", t0 + 60 * min))
        store.markNotified(option("a"), t0 + 60 * min)
        store.left(listOf("a"), t0 + 70 * min)
        assertFalse("still 30 min after its own alert", store.mayAlert("a", t0 + 89 * min))
        assertTrue(store.mayAlert("a", t0 + 90 * min))
    }

    @Test fun `a departure within three minutes of the alert was a drive-by and clears it`() {
        store.markNotified(option("a"), t0)
        store.departed(listOf("a"), t0 + 2 * min)
        assertTrue(store.mayAlert("a", t0 + 2 * min))
        assertNull(store.lastMerchantNotified("a"))
    }

    @Test fun `a departure from before the alert does not count`() {
        store.markNotified(option("a"), t0)
        store.departed(listOf("a"), t0 + 20 * min)
        store.markNotified(option("a"), t0 + 40 * min)
        assertFalse(store.mayAlert("a", t0 + 75 * min))
    }

    // Gemini review: a departure marker from before a clock was set back is not this alert's.
    @Test fun `a new alert forgets the store's earlier departure`() {
        store.markNotified(option("a"), t0 + 60 * min)
        store.departed(listOf("a"), t0 + 80 * min)
        store.markNotified(option("a"), t0) // the clock was set back
        assertFalse(store.mayAlert("a", t0 + 40 * min))
    }

    @Test fun `a departure names only the visit's stores`() {
        store.markNotified(option("a"), t0)
        store.markNotified(option("c"), t0)
        store.departed(listOf("a"), t0 + 20 * min)
        assertFalse(store.mayAlert("c", t0 + 40 * min))
    }

    /** The visit lock ends the visit on a car-speed fix; the cooldown follows. */
    @Test fun `a car-speed departure right after an alert clears that store's cooldown`() {
        val now = System.currentTimeMillis()
        val fix = Location("fused").apply {
            latitude = 10.0; longitude = 20.0; accuracy = 5f
            elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos() - 1_000_000_000L
            time = now
        }
        VisitLock.write(context, VisitLock.anchored(fix.observation(), now - min, "fence", listOf(option("a")), uncertain = false))
        store.markNotified(option("a"), now - min)
        SystemClock.sleep(5_000L)
        VisitLock.observeDeparture(context, Location(fix).apply {
            speed = 15f
            elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
        })
        assertTrue(VisitLock.read(context)!!.departed)
        assertTrue(store.mayAlert("a", now))
    }

    /** The drive-by window runs from the alert to when the fix was taken, not to when it arrived. */
    @Test fun `a drive-by reported late is still a drive-by`() {
        SystemClock.sleep(200_000L)
        val alerted = System.currentTimeMillis() - 200_000L
        val nowNanos = SystemClock.elapsedRealtimeNanos()
        val at = Location("fused").apply { latitude = 10.0; longitude = 20.0; accuracy = 5f }
        VisitLock.write(context, VisitLock.anchored(
            Location(at).apply { elapsedRealtimeNanos = nowNanos - 200_000_000_000L }.observation(),
            alerted, "fence", listOf(option("a")), uncertain = false))
        store.markNotified(option("a"), alerted)
        VisitLock.observeDeparture(context, Location(at).apply {
            speed = 15f
            elapsedRealtimeNanos = nowNanos - 60_000_000_000L // 140 s after the alert
        })
        assertNull(store.lastMerchantNotified("a"))
    }
}
