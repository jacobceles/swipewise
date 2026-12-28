package com.appsoflife.swipewise

import android.app.NotificationManager
import android.content.Context
import com.google.android.gms.location.LocationServices
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NotificationConfidenceTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    private fun meta(count: Int, approximate: Boolean) = MerchantMeta(
        geofenceId = "confidence-fence",
        options = (1..count).map {
            MerchantOption("choice-$it", "Choice $it", "Dining", "Card", 3.0)
        },
        approximate = approximate,
    )

    private fun pendingPayload(): String {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val intent = shadowOf(manager.activeNotifications.single().notification.contentIntent).savedIntent
        return intent.getStringExtra(NotificationHelper.EXTRA_OPTIONS_JSON)!!
    }

    private fun body(option: MerchantOption, vararg others: MerchantOption, usualFirst: Boolean = false): String {
        assertTrue(NotificationHelper(context).postDwell(
            MerchantMeta("fence", listOf(option) + others, usualFirst = usualFirst)))
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        return manager.activeNotifications.single().notification.extras.getCharSequence("android.text").toString()
    }

    @Test fun `a card that costs more than it earns is named as costing least, never for its rate`() {
        val option = MerchantOption("m", "Store", "Dining", "Card", 1.0)
        assertEquals("Use Card for 1%", body(option))
        assertEquals("Card costs least here, about 1.5% after fees", body(option.copy(bestCost = 1.5)))
        assertEquals("Card costs least here, about 2% after fees", body(option.copy(bestCost = 2.0, bestCurrency = "POINTS")))
        assertEquals("Card costs least here, about 1.5% after fees · or Other — tap to switch",
            body(option.copy(bestCost = 1.5), option.copy(merchantId = "o", name = "Other"), usualFirst = true))
    }

    @Test fun `a card named for its missing fee has no rate, and one of unknown value neither`() {
        val option = MerchantOption("m", "Store", "Dining", "Card", bestRate = null, bestCost = 0.0)
        assertEquals("Card has no foreign fee here", body(option))
        assertEquals(option, JSONObject(option.toJson().toString()).toMerchantOption())
        assertEquals("Use Card", body(option.copy(bestCost = null)))
    }

    @Test fun `a store that takes none of the cards says why, and promises no best card`() {
        val sent = mapOf("merchant_id" to "m", "name" to "Costco")
        val option = MerchantOption.fromChannelMap(sent + ("no_card_reason" to "Costco takes Mastercard only"))
        assertEquals("Costco takes Mastercard only", body(option))
        assertEquals(option, JSONObject(option.toJson().toString()).toMerchantOption())

        val old = MerchantOption.fromChannelMap(sent)
        assertFalse(old.toJson().has("no_card_reason"))
        assertEquals("Open SwipeWise to see the best card here.", body(old))
    }

    @Test fun `the cost survives registration, storage and the tap, and older data has none`() {
        val sent = mapOf("merchant_id" to "m", "name" to "Store", "best_card_name" to "Card", "best_rate" to 1.0)
        val option = MerchantOption.fromChannelMap(sent + ("best_cost" to 1.5))
        assertEquals(1.5, option.bestCost!!, 0.0)
        assertEquals(option, JSONObject(option.toJson().toString()).toMerchantOption())

        val old = MerchantOption.fromChannelMap(sent)
        assertNull(old.bestCost)
        assertFalse(old.toJson().has("best_cost"))
        assertEquals(old, JSONObject(old.toJson().toString()).toMerchantOption())
        assertEquals("Use Card for 1%", body(old))
    }

    @Test fun `an offer follows the card at a certain store, until it ends`() {
        val sent = mapOf("merchant_id" to "m", "name" to "Store", "best_card_name" to "Card", "best_rate" to 1.0,
            "offer" to "$10 back on the same card", "offer_ends_at" to 5_000L, "offer_key" to "k")
        AccountState.sync(context, "me")
        AlertOffers.set(context, "me", listOf("k", "other"))
        val option = MerchantOption.fromChannelMap(sent)
        assertEquals(option, JSONObject(option.toJson().toString()).toMerchantOption())
        val clock = NotificationHelper.wallClock
        try {
            NotificationHelper.wallClock = { 4_999L }
            assertEquals("Use Card for 1%\nOffer: $10 back on the same card", body(option))
            assertEquals("Use Card for 1% · or Other — tap to switch",
                body(option, option.copy(merchantId = "o", name = "Other"), usualFirst = true))
            assertTrue(NotificationHelper(context).postDwell(MerchantMeta("fence", listOf(option), approximate = true)))
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            assertEquals("Use Card for 1%",
                manager.activeNotifications.single().notification.extras.getCharSequence("android.text").toString())
            NotificationHelper.wallClock = { 5_000L }
            assertEquals("Use Card for 1%", body(option))
            assertEquals("Use Card for 1%\nOffer: $10 back on the same card", body(option.copy(offerEndsAt = null)))
            // Used or disconnected since the stores were registered, or another account's.
            val open = option.copy(offerEndsAt = null)
            AlertOffers.set(context, "me", listOf("other"))
            assertEquals("Use Card for 1%", body(open))
            AlertOffers.set(context, "someone", listOf("k"))
            assertEquals("Use Card for 1%", body(open))
        } finally {
            NotificationHelper.wallClock = clock
        }
    }

    @Test fun `approximate single and cluster taps retain uncertainty in a versioned envelope`() {
        val helper = NotificationHelper(context)
        for (count in listOf(1, 2)) {
            assertTrue(helper.postDwell(meta(count, approximate = true)))
            val payload = JSONObject(pendingPayload())
            assertEquals(1, payload.getInt("version"))
            assertEquals("approximate", payload.getString("confidence"))
            assertEquals(count, payload.getJSONArray("options").length())
            assertEquals("choice-1", payload.getJSONArray("options").getJSONObject(0).getString("merchant_id"))
        }
    }

    @Test fun `location resolved advice carries explicit confidence rather than an implicit default`() {
        assertTrue(NotificationHelper(context).postDwell(meta(1, approximate = false)))
        val payload = JSONObject(pendingPayload())
        assertEquals(1, payload.getInt("version"))
        assertEquals("resolved", payload.getString("confidence"))
    }

    @Test fun `pending store carries the complete envelope once without rewriting legacy payloads`() {
        PendingMerchantStore.consume()
        assertTrue(NotificationHelper(context).postDwell(meta(2, approximate = true)))
        val payload = pendingPayload()
        PendingMerchantStore.set(payload)
        assertEquals(payload, PendingMerchantStore.consume())
        assertNull(PendingMerchantStore.consume())

        val legacy = """[{"merchant_id":"old-choice","name":"Old choice"}]"""
        PendingMerchantStore.set(legacy)
        assertEquals(legacy, PendingMerchantStore.consume())
        assertNull(PendingMerchantStore.consume())
    }

    @Test fun `debug notification bridge preserves explicitly requested approximate confidence`() {
        val plugin = GeofencePlugin()
        plugin.initialize(context, LocationServices.getGeofencingClient(context))
        var completed = false
        plugin.onMethodCall(
            MethodCall("fireTestNotification", mapOf("approximate" to true)),
            object : MethodChannel.Result {
                override fun success(result: Any?) { completed = true }
                override fun error(code: String, message: String?, details: Any?) { fail(code) }
                override fun notImplemented() { fail("Bridge not implemented") }
            },
        )
        assertTrue(completed)
        assertEquals("approximate", JSONObject(pendingPayload()).getString("confidence"))
    }

    @Test fun `release build does not expose the test notification bridge`() {
        val plugin = GeofencePlugin()
        plugin.initialize(context, LocationServices.getGeofencingClient(context))
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.cancelAll()
        var notImplemented = false
        GeofencePlugin.testNotificationsEnabled = false
        try {
            plugin.onMethodCall(
                MethodCall("fireTestNotification", mapOf("approximate" to true)),
                object : MethodChannel.Result {
                    override fun success(result: Any?) { fail("Release build posted a test notification") }
                    override fun error(code: String, message: String?, details: Any?) { fail(code) }
                    override fun notImplemented() { notImplemented = true }
                },
            )
        } finally {
            GeofencePlugin.testNotificationsEnabled = BuildConfig.DEBUG
        }
        assertTrue(notImplemented)
        assertTrue(manager.activeNotifications.isEmpty())
    }
}
