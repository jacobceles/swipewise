package com.appsoflife.swipewise

import android.app.Application
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ResolveInfo
import android.net.Uri
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.api.Api
import com.google.android.gms.common.api.internal.ApiKey
import com.google.android.gms.location.GeofencingClient
import com.google.android.gms.location.GeofencingRequest
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.TaskCompletionSource
import com.google.android.gms.tasks.Tasks
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.io.File

/** Native owns its own state: no swipewise.db opens, account state in its own prefs file. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class StorageBoundaryTest {
    private lateinit var context: Context
    private lateinit var client: HoldingGeofencingClient
    private lateinit var plugin: GeofencePlugin

    private val zone = mapOf<String, Any?>(
        "geofence_id" to "synthetic-fence", "lat" to 40.5, "lng" to -74.85, "radius_m" to 100.0,
        "dwell_seconds" to 60,
        "options" to listOf(mapOf(
            "merchant_id" to "synthetic-merchant", "name" to "Synthetic Cafe",
            "category" to "Dining", "best_card_name" to "Synthetic Card", "best_rate" to 3.0,
        )),
    )
    private val boundary = mapOf<String, Any?>(
        "geofence_id" to "synthetic-boundary", "lat" to 40.5, "lng" to -74.85, "radius_m" to 1000.0,
    )

    @Before fun setup() {
        context = RuntimeEnvironment.getApplication()
        shadowOf(context as Application).denyPermissions("android.permission.ACTIVITY_RECOGNITION")
        SystemClock.sleep(1_000_000L)
        BootIdentity.testBootCount = 1
        for (name in listOf("swipewise_geofence_meta", "swipewise_reregister", "swipewise_dwell_attempts",
            ACCOUNT_PREFS, "swipewise_cooldowns")) {
            context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
        }
        context.getDatabasePath("swipewise.db").delete()
        GeofencePlugin.accountEpoch = 0L
        client = HoldingGeofencingClient()
        plugin = GeofencePlugin().apply {
            initialize(context, client)
            playServicesStatus = { ConnectionResult.SUCCESS }
        }
        call("syncUser", mapOf("user_id" to "synthetic-user"))
    }

    @After fun cleanup() {
        ShadowLooper.idleMainLooper()
        client.releaseAll()
        ShadowLooper.idleMainLooper()
        DwellAlarms.clearAll(context)
        BootIdentity.testBootCount = null
        GeofencePlugin.accountEpoch = 0L
    }

    @Test fun `main sources never open swipewise db`() {
        val sources = File("src/main/kotlin").walkTopDown().filter { it.extension == "kt" }.toList()
        assertTrue("Source scan must find the native sources", sources.size > 10)
        val offenders = sources.filter { "\"swipewise.db\"" in it.readText() }.map { it.name }
        assertEquals("sqflite owns swipewise.db; native keeps its own state", emptyList<String>(), offenders)
    }

    @Test fun `store clear keeps current user`() {
        GeofenceMetadataStore(context).clear()
        assertEquals("synthetic-user", currentUser())
        val result = register()
        ShadowLooper.idleMainLooper()
        assertNull("Owner check must still pass after a metadata wipe", result.errorCode)
    }

    @Test fun `seedUserIfUnset accepts once and rejects after clearAccountState`() {
        prefs().edit().clear().commit()
        val epoch = GeofencePlugin.currentAccountEpoch(context)
        assertEquals("An epoch read before an account change", false,
            call("seedUserIfUnset", mapOf("user_id" to "first", "account_epoch" to epoch - 1)).value)
        assertEquals(true, call("seedUserIfUnset", mapOf("user_id" to "first", "account_epoch" to epoch)).value)
        assertEquals(false, call("seedUserIfUnset", mapOf("user_id" to "second", "account_epoch" to epoch)).value)
        assertEquals("first", currentUser())

        call("clearAccountState", null)
        ShadowLooper.idleMainLooper()
        val after = GeofencePlugin.currentAccountEpoch(context)
        assertEquals("One increment per sign-out", epoch + 1, after)
        assertEquals(false, call("seedUserIfUnset", mapOf("user_id" to "first", "account_epoch" to after)).value)
        assertNull(currentUser())
        assertTrue(prefs().getBoolean("signedOut", false))
    }

    @Test fun `background seed racing sign-out cannot restore the old user`() {
        val oldEpoch = GeofencePlugin.currentAccountEpoch(context)
        val inFlight = register(epoch = oldEpoch)
        ShadowLooper.idleMainLooper()
        call("clearAccountState", null)
        // A background isolate that read the old epoch and user before the sign-out.
        val seed = call("seedUserIfUnset", mapOf("user_id" to "synthetic-user", "account_epoch" to oldEpoch))
        client.releaseAll()
        ShadowLooper.idleMainLooper()

        assertEquals("STALE_ACCOUNT", inFlight.errorCode)
        assertEquals(false, seed.value)
        assertNull(currentUser())
    }

    @Test fun `sign-out then sign-in during an in-flight registerSet keeps the new user`() {
        val inFlight = register()
        ShadowLooper.idleMainLooper()
        // One that still waits for the registration must not undo the sign-out.
        val late = call("syncUser", mapOf("user_id" to "synthetic-user"))
        val signOut = call("clearAccountState", null)
        assertEquals("Neither the registration nor Play services holds it up", 1, signOut.calls)
        assertNull(signOut.errorCode)
        assertNull(currentUser())
        assertEquals(0, GeofenceMetadataStore(context).count())
        val signIn = call("syncUser", mapOf("user_id" to "new-user"))
        assertEquals("Sign-in waits behind the fence removal", 0, signIn.calls)
        client.releaseAll()
        ShadowLooper.idleMainLooper()

        assertEquals("STALE_ACCOUNT", inFlight.errorCode)
        assertEquals(1, late.calls)
        assertEquals(1, signOut.calls)
        assertEquals(1, signIn.calls)
        assertEquals("new-user", currentUser())
        assertFalse(prefs().getBoolean("signedOut", true))
    }

    @Test fun `a sync that waits behind a registration does not survive the sign-out`() {
        register()
        ShadowLooper.idleMainLooper()
        call("syncUser", mapOf("user_id" to "synthetic-user"))
        call("clearAccountState", null)
        client.releaseAll()
        ShadowLooper.idleMainLooper()
        assertNull(currentUser())
        assertTrue(prefs().getBoolean("signedOut", false))
    }

    @Test fun `a sign-in that waits behind turning alerts off still counts`() {
        register()
        ShadowLooper.idleMainLooper()
        call("unregisterAll", null)
        call("syncUser", mapOf("user_id" to "new-user"))
        client.releaseAll()
        ShadowLooper.idleMainLooper()
        assertEquals("new-user", currentUser())
    }

    @Test fun `sign-out is over though Play services never answers`() {
        register()
        ShadowLooper.idleMainLooper()
        client.releaseAll()
        ShadowLooper.idleMainLooper()
        assertTrue(GeofenceMetadataStore(context).count() > 0)
        client.calls.clear()
        client.holdRemovals = true
        val signOut = call("clearAccountState", null)
        assertEquals(1, signOut.calls)
        assertNull(currentUser())
        assertEquals("No fence has a store to alert for", 0, GeofenceMetadataStore(context).count())
        ShadowLooper.idleMainLooper()
        assertTrue("The fences are asked to go", "remove" in client.calls)
        client.releaseAll()
        ShadowLooper.idleMainLooper()
    }

    @Test fun `sign-out clears native cooldowns`() {
        CooldownStore(context).markNotified(MerchantOption("m", "Store", "Dining", "Card", 1.0), System.currentTimeMillis())
        assertTrue(CooldownStore(context).lastMerchantNotified("m") != null)
        call("clearAccountState", null)
        ShadowLooper.idleMainLooper()
        assertNull(CooldownStore(context).lastMerchantNotified("m"))
    }

    @Test fun `cooldowns older than six hours are pruned on write`() {
        val now = System.currentTimeMillis()
        val store = CooldownStore(context)
        store.markNotified(MerchantOption("old", "Old", "Dining", "Card", 1.0), now - 7 * 3600_000L)
        store.markNotified(MerchantOption("new", "New", "Dining", "Card", 1.0), now)
        assertNull(store.lastMerchantNotified("old"))
        assertEquals(now, store.lastMerchantNotified("new"))
        assertFalse("Cooldowns need no swipewise.db", context.getDatabasePath("swipewise.db").exists())
    }

    @Test fun `queued registerSet waits for the rollback of a failed add`() {
        val first = register()
        ShadowLooper.idleMainLooper()
        client.releaseAll()
        ShadowLooper.idleMainLooper()
        client.calls.clear()
        client.holdRemovals = true

        val failing = register(zones = listOf(zone + ("geofence_id" to "synthetic-other")))
        ShadowLooper.idleMainLooper()
        client.releaseRemovals()
        ShadowLooper.idleMainLooper()
        val queued = register(zones = listOf(zone + ("geofence_id" to "synthetic-third")))
        client.calls.clear()
        client.adds.forEach { it.second.trySetException(IllegalStateException("synthetic GMS rejection")) }
        ShadowLooper.idleMainLooper()

        assertEquals(1, first.calls)
        assertEquals("The rollback is still running", 0, failing.calls)
        assertEquals("Only the rollback may touch the OS until it completes",
            listOf("remove", "remove"), client.calls)
        assertEquals(0, queued.calls)

        client.holdRemovals = false
        client.releaseRemovals()
        ShadowLooper.idleMainLooper()
        assertEquals("ADD_FAILED", failing.errorCode)
        assertTrue("The queued registration runs after the rollback", client.calls.any { it.startsWith("add") })
        client.releaseAll()
        ShadowLooper.idleMainLooper()
        assertEquals(1, queued.value)
        assertTrue(GeofenceMetadataStore(context).read("synthetic-third") != null)
    }

    @Test fun `signature ignores all-ineligible zones and option maps without name`() {
        val atm = zone + mapOf("geofence_id" to "atm-fence", "options" to listOf(mapOf(
            "merchant_id" to "atm", "name" to "ATM", "category" to "Dining", "place_type" to "atm")))
        val hotel = zone + mapOf("geofence_id" to "hotel-fence", "options" to listOf(mapOf(
            "merchant_id" to "hotel", "category" to "Hotels")))
        val base = GeofencePlugin.registrationSignature(listOf(zone), boundary)
        assertEquals(base, GeofencePlugin.registrationSignature(listOf(zone, atm, hotel), boundary))
        val nameless = zone + mapOf("geofence_id" to "nameless", "options" to listOf(mapOf(
            "merchant_id" to "cafe", "category" to "Dining")))
        assertNotEquals(base, GeofencePlugin.registrationSignature(listOf(zone, nameless), boundary))
    }

    @Test fun `battery state comes from PowerManager`() {
        val power = shadowOf(context.getSystemService(Context.POWER_SERVICE) as PowerManager)
        power.setIgnoringBatteryOptimizations(context.packageName, false)
        assertEquals(false, call("isIgnoringBatteryOptimizations", null).value)
        power.setIgnoringBatteryOptimizations(context.packageName, true)
        assertEquals(true, call("isIgnoringBatteryOptimizations", null).value)
    }

    @Test fun `battery settings open the app's own battery page in a new task`() {
        val app = shadowOf(context as Application)
        val result = call("openBatterySettings", null)
        assertEquals(1, result.calls)
        val started = app.nextStartedActivity
        assertEquals("android.settings.VIEW_ADVANCED_POWER_USAGE_DETAIL", started.action)
        assertEquals("package:${context.packageName}", started.dataString)
        assertTrue(started.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
        assertNull("One Settings page per tap", app.nextStartedActivity)
    }

    @Test fun `without a battery page the app page opens`() =
        assertBatteryFallback(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}")))

    @Test fun `without either page the optimization list opens`() =
        assertBatteryFallback(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))

    @Test fun `a battery page the phone keeps private falls back to the app page`() {
        val started = mutableListOf<Intent>()
        val refusing = object : ContextWrapper(context) {
            override fun startActivity(intent: Intent) {
                if (intent.action == "android.settings.VIEW_ADVANCED_POWER_USAGE_DETAIL") throw SecurityException("private")
                started += intent
            }
        }
        openBatterySettings(refusing)
        assertEquals(listOf(Settings.ACTION_APPLICATION_DETAILS_SETTINGS), started.map { it.action })
    }

    @Test fun `Battery Saver stops alerts only where it takes the location from closed apps`() {
        val power = shadowOf(context.getSystemService(PowerManager::class.java))
        fun stops(on: Boolean, mode: Int): Any? {
            power.setIsPowerSaveMode(on)
            power.setLocationPowerSaveMode(mode)
            return call("batterySaverStopsLocation", null).value
        }
        for (mode in listOf(PowerManager.LOCATION_MODE_FOREGROUND_ONLY, PowerManager.LOCATION_MODE_ALL_DISABLED_WHEN_SCREEN_OFF)) {
            assertEquals(true, stops(true, mode))
            assertEquals("off", false, stops(false, mode))
        }
        for (mode in listOf(PowerManager.LOCATION_MODE_NO_CHANGE, PowerManager.LOCATION_MODE_GPS_DISABLED_WHEN_SCREEN_OFF,
            PowerManager.LOCATION_MODE_THROTTLE_REQUESTS_WHEN_SCREEN_OFF)) assertEquals("mode $mode", false, stops(true, mode))
    }

    @Test @Config(sdk = [26]) fun `Android before 9 cannot say what Battery Saver stops`() {
        shadowOf(context.getSystemService(PowerManager::class.java)).setIsPowerSaveMode(true)
        assertEquals(false, call("batterySaverStopsLocation", null).value)
    }

    @Test fun `the Battery Saver page opens once`() {
        val app = shadowOf(context as Application)
        assertEquals(1, call("openBatterySaverSettings", null).calls)
        assertEquals(Settings.ACTION_BATTERY_SAVER_SETTINGS, app.nextStartedActivity.action)
        assertNull(app.nextStartedActivity)
    }

    /// Only [available] exists on this phone.
    private fun assertBatteryFallback(available: Intent) {
        val app = shadowOf(context as Application)
        app.checkActivities(true)
        shadowOf(context.packageManager).addResolveInfoForIntent(available, ResolveInfo().apply {
            activityInfo = ActivityInfo().apply {
                packageName = "com.android.settings"
                name = "BatteryPage"
            }
        })
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName("com.android.settings", "BatteryPage"))
        try {
            val result = call("openBatterySettings", null)
            assertEquals(1, result.calls)
            val started = app.nextStartedActivity
            assertEquals(available.action, started.action)
            assertTrue(started.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
            assertNull(app.nextStartedActivity)
        } finally {
            app.checkActivities(false)
        }
    }

    private fun prefs() = context.getSharedPreferences(ACCOUNT_PREFS, Context.MODE_PRIVATE)
    private fun currentUser(): String? = prefs().getString("current_user_id", null)

    private fun call(method: String, args: Any?): ChannelResult =
        ChannelResult().also { plugin.onMethodCall(MethodCall(method, args), it) }

    private fun register(
        zones: List<Map<String, Any?>> = listOf(zone),
        epoch: Long = GeofencePlugin.currentAccountEpoch(context),
    ): ChannelResult = call("registerSet", mapOf(
        "zones" to zones, "boundary" to boundary, "user_id" to "synthetic-user",
        "account_epoch" to epoch, "recovery_generation" to PendingReregister.generation(context),
        "needs_refresh" to false,
    ))

    private class ChannelResult : MethodChannel.Result {
        var calls = 0
        var value: Any? = null
        var errorCode: String? = null
        override fun success(result: Any?) { calls++; value = result }
        override fun error(code: String, message: String?, details: Any?) { calls++; errorCode = code }
        override fun notImplemented() { calls++; errorCode = "NOT_IMPLEMENTED" }
    }

    /** Adds always wait for the test; removals wait while [holdRemovals] is set. */
    private class HoldingGeofencingClient : GeofencingClient {
        val adds = mutableListOf<Pair<GeofencingRequest, TaskCompletionSource<Void>>>()
        val removals = mutableListOf<TaskCompletionSource<Void>>()
        val calls = mutableListOf<String>()
        var holdRemovals = false
        override fun getApiKey(): ApiKey<Api.ApiOptions.NoOptions> = error("No real GMS client in offline tests")
        override fun addGeofences(request: GeofencingRequest, pi: PendingIntent): Task<Void> {
            calls.add("add:" + request.geofences.joinToString(",") { it.requestId })
            return TaskCompletionSource<Void>().also { adds.add(request to it) }.task
        }
        override fun removeGeofences(pi: PendingIntent): Task<Void> {
            calls.add("remove")
            if (!holdRemovals) return Tasks.forResult(null)
            return TaskCompletionSource<Void>().also { removals.add(it) }.task
        }
        override fun removeGeofences(ids: List<String>): Task<Void> = error("Unexpected ID removal")
        fun releaseRemovals() { removals.toList().forEach { it.trySetResult(null) }; removals.clear() }
        fun releaseAll() {
            releaseRemovals()
            adds.toList().forEach { it.second.trySetResult(null) }
            adds.clear()
        }
    }

    companion object {
        private const val ACCOUNT_PREFS = "swipewise_account_state"
    }
}
