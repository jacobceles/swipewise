package com.appsoflife.swipewise

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.SystemClock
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
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

/// Mutes and picks reach the stored fence metadata at once (no search, fix or registration),
/// and a registration that read the old choices cannot undo them.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class OptionUpdateTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val store get() = GeofenceMetadataStore(context)
    private val location = FakeLocationProvider()
    private val notifications = FakeNotificationPoster()
    private lateinit var diagnostics: AuthorizedDiagnosticsFixture
    private lateinit var client: HeldGeofencingClient
    private lateinit var plugin: GeofencePlugin

    private fun option(id: String, lat: Double = 40.0, extra: Map<String, Any?> = emptyMap()) = mapOf<String, Any?>(
        "merchant_id" to id, "name" to "Store $id", "category" to "Dining", "best_card_name" to "Card A",
        "best_rate" to 3.0, "lat" to lat, "lng" to -74.0,
    ) + extra
    private val zone = mapOf<String, Any?>(
        "geofence_id" to "cluster", "lat" to 40.0, "lng" to -74.0, "radius_m" to 100.0,
        "dwell_seconds" to MerchantMeta.DEFAULT_DWELL_SECONDS,
        "options" to listOf(option("a"), option("b", lat = 40.0001)),
    )
    private val boundary = mapOf<String, Any?>(
        "geofence_id" to "boundary", "lat" to 40.0, "lng" to -74.0, "radius_m" to 1000.0,
    )

    @Before fun setUp() {
        diagnostics = AuthorizedDiagnosticsFixture(context)
        SystemClock.sleep(1_000_000L)
        BootIdentity.testBootCount = 1
        org.robolectric.Shadows.shadowOf(context as android.app.Application)
            .grantPermissions("android.permission.ACCESS_COARSE_LOCATION", "android.permission.ACCESS_FINE_LOCATION")
        for (name in listOf("swipewise_geofence_meta", "swipewise_reregister", "swipewise_dwell_attempts")) {
            context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
        }
        simulateProcessDeath()
        GeofencePlugin.accountEpoch = 1
        GeofencePlugin.currentAccountEpoch(context)
        AccountState.sync(context, "synthetic-user")
        ActivityState.clear(context)
        ArrivalDiagnostics.clear(context)
        resetArrivalPersistence(context)
        location.install()
        DwellCheckReceiver.notificationPoster = notifications
        client = HeldGeofencingClient()
        plugin = newPlugin()
    }

    @After fun tearDown() {
        ShadowLooper.idleMainLooper()
        client.completeAdds()
        ShadowLooper.idleMainLooper()
        diagnostics.close()
        DwellAlarms.clearAll(context)
        BootIdentity.testBootCount = null
        location.uninstall()
        DwellCheckReceiver.notificationPoster = DefaultNotificationPoster
        simulateProcessDeath()
    }

    @Test fun `mute with no registration suppresses the next dwell and unmute restores it`() {
        store.write(singleStore())
        update("shop", "muted" to true)
        assertNoRegistrationOrFix()
        assertTrue(store.read("mvp")!!.primary.muted)

        dwellWithLocationOff("mvp")
        assertTrue("A muted store posts nothing", notifications.postedMetas.isEmpty())
        assertTrue(ArrivalDiagnostics.read(context).contains("OUTCOME_MUTED"))

        location.callCount = 0 // The dwell check's own fix request.
        update("shop", "muted" to false)
        assertNoRegistrationOrFix()
        assertFalse(store.read("mvp")!!.primary.muted)
        resetArrivalPersistence(context) // The muted check spent its visit candidate.
        dwellWithLocationOff("mvp")
        assertEquals("shop", notifications.postedMetas.single().primary.merchantId)
    }

    @Test fun `pick changes the primary store with no fix or registration`() {
        store.write(cluster())
        update("b", "picked_at" to System.currentTimeMillis())
        assertNoRegistrationOrFix()

        dwellWithLocationOff("cluster")
        val posted = notifications.postedMetas.single()
        assertEquals("b", posted.primary.merchantId)
        assertTrue(posted.usualFirst)
    }

    @Test fun `every zone with the merchant updates and other merchants keep their state`() {
        store.write(cluster())
        store.write(cluster().copy(geofenceId = "other-cluster", lat = 40.001))
        store.write(singleStore())
        val generation = store.generation("cluster")
        val attempt = DwellAlarms.arm(context, "cluster", MerchantMeta.DEFAULT_DWELL_SECONDS)!!

        update("b", "muted" to true)

        for (gid in listOf("cluster", "other-cluster")) {
            val options = store.read(gid)!!.options.associateBy { it.merchantId }
            assertTrue(gid, options.getValue("b").muted)
            assertFalse(gid, options.getValue("a").muted)
        }
        assertFalse(store.read("mvp")!!.primary.muted)
        assertEquals("An option update keeps the fence and its countdown", generation, store.generation("cluster"))
        assertEquals(attempt, DwellAlarms.getAttempt(context, "cluster"))
    }

    @Test fun `mute keeps the pick and a pick keeps the mute`() {
        store.write(cluster())
        update("b", "picked_at" to 5L)
        update("b", "muted" to true)
        assertEquals(5L, storedB().pickedAt)
        assertTrue(storedB().muted)
        update("b", "picked_at" to 9L)
        assertEquals(9L, storedB().pickedAt)
        assertTrue(storedB().muted)
    }

    @Test fun `a registration that read the choices before the update keeps them`() {
        registerAndComplete(revision = 0)
        val before = revision()
        update("b", "muted" to true, "picked_at" to 7L)

        val stale = register(revision = before) // Payload read before the update: neither field.
        ShadowLooper.idleMainLooper()
        assertEquals(1, stale.value)
        assertTrue(storedB().muted)
        assertEquals(7L, storedB().pickedAt)

        // The same through a set the OS has to add again.
        val readd = register(zones = listOf(zone + ("geofence_id" to "cluster-2")), revision = before)
        ShadowLooper.idleMainLooper()
        client.completeAdds()
        ShadowLooper.idleMainLooper()
        assertEquals(1, readd.value)
        val b = store.read("cluster-2")!!.options.single { it.merchantId == "b" }
        assertTrue(b.muted)
        assertEquals(7L, b.pickedAt)
    }

    @Test fun `out of order registrations keep the update and a newer read wins`() {
        registerAndComplete(revision = 0)
        update("b", "muted" to true, "picked_at" to 7L)
        val after = revision()
        val fresh = zone + ("options" to listOf(option("a"), option("b", 40.0001, mapOf("muted" to true, "picked_at" to 7L))))

        register(zones = listOf(fresh), revision = after)
        ShadowLooper.idleMainLooper()
        register(revision = after - 1) // A slower run that read before the update lands last.
        ShadowLooper.idleMainLooper()
        assertTrue(storedB().muted)
        assertEquals(7L, storedB().pickedAt)

        // A run that read the database after the update is the newer truth.
        register(revision = after)
        ShadowLooper.idleMainLooper()
        assertFalse(storedB().muted)
        assertNull(storedB().pickedAt)
    }

    @Test fun `sign-out clears the pending updates`() {
        registerAndComplete(revision = 0)
        update("b", "muted" to true)
        val signOut = ChannelResult()
        plugin.onMethodCall(MethodCall("clearAccountState", null), signOut)
        ShadowLooper.idleMainLooper()
        assertEquals(1, signOut.calls)

        AccountState.sync(context, "synthetic-user")
        val again = register(revision = 0, epoch = GeofencePlugin.currentAccountEpoch(context))
        ShadowLooper.idleMainLooper()
        client.completeAdds()
        ShadowLooper.idleMainLooper()
        assertEquals(1, again.value)
        assertFalse("The next account's registration is not overlaid", storedB().muted)
    }

    @Test fun `an update that lands after sign-out is ignored`() {
        registerAndComplete(revision = 0)
        val signOut = ChannelResult()
        plugin.onMethodCall(MethodCall("clearAccountState", null), signOut)
        ShadowLooper.idleMainLooper()

        update("b", "muted" to true) // A tap from the old session, delivered late.

        AccountState.sync(context, "synthetic-user")
        val again = register(revision = 0, epoch = GeofencePlugin.currentAccountEpoch(context))
        ShadowLooper.idleMainLooper()
        client.completeAdds()
        ShadowLooper.idleMainLooper()
        assertEquals(1, again.value)
        assertFalse("A signed-out update never reaches the next account", storedB().muted)
    }

    @Test fun `switching user drops the previous user's pending updates`() {
        registerAndComplete(revision = 0)
        update("b", "muted" to true, "picked_at" to 7L)

        val sync = ChannelResult()
        plugin.onMethodCall(MethodCall("syncUser", mapOf("user_id" to "another-user")), sync)
        ShadowLooper.idleMainLooper()
        assertEquals(1, sync.calls)
        register(revision = 0, user = "another-user")
        ShadowLooper.idleMainLooper()
        assertFalse("Another user's registration is not overlaid", storedB().muted)
        assertNull(storedB().pickedAt)

        // Nor does a tap the previous user made just before leaving.
        update("b", "muted" to true)
        assertFalse(storedB().muted)

        // The same user syncing again (every app start) keeps them.
        update("b", "muted" to true, user = "another-user")
        plugin.onMethodCall(MethodCall("syncUser", mapOf("user_id" to "another-user")), ChannelResult())
        ShadowLooper.idleMainLooper()
        register(revision = 0, user = "another-user")
        ShadowLooper.idleMainLooper()
        assertTrue(storedB().muted)
    }

    @Test fun `process death after the removal re-adds the same set`() {
        registerAndComplete(revision = 0)
        client.clearCalls()
        client.holdRemovals = true
        register(zones = listOf(zone + ("geofence_id" to "elsewhere")))
        ShadowLooper.idleMainLooper()
        assertEquals("Both groups left the OS", emptySet<String>(), client.activeIds())

        simulateProcessDeath()
        GeofencePlugin.accountEpoch = 1
        client.holdRemovals = false
        client.clearCalls()
        plugin = newPlugin()
        val again = register()
        ShadowLooper.idleMainLooper()
        assertEquals(setOf("cluster", "boundary"), client.addedIds())
        client.completeAdds()
        ShadowLooper.idleMainLooper()
        assertEquals(1, again.value)
        assertEquals(setOf("cluster", "boundary"), client.activeIds())
    }

    @Test fun `process death after the boundary removal re-adds the boundary`() {
        registerAndComplete(revision = 0)
        client.clearCalls()
        client.holdRemovals = true
        register(boundary = boundary + ("radius_m" to 1200.0))
        ShadowLooper.idleMainLooper()
        assertEquals(setOf("cluster"), client.activeIds())
        assertNull("Alerts-on checks see no boundary the OS no longer has", store.readBoundary())

        simulateProcessDeath()
        GeofencePlugin.accountEpoch = 1
        client.holdRemovals = false
        client.clearCalls()
        plugin = newPlugin()
        val again = register()
        ShadowLooper.idleMainLooper()
        assertEquals("Kept merchant fences stay; the boundary comes back", setOf("boundary"), client.addedIds())
        client.completeAdds()
        ShadowLooper.idleMainLooper()
        assertEquals(1, again.value)
        assertEquals(setOf("cluster", "boundary"), client.activeIds())
    }

    private fun singleStore() = MerchantMeta("mvp", listOf(
        MerchantOption("shop", "Shop", "Dining", "Card A", 3.0, lat = 40.0, lng = -74.0),
    ), lat = 40.0, lng = -74.0, radiusM = 100f, dwellSeconds = MerchantMeta.DEFAULT_DWELL_SECONDS)

    private fun cluster() = MerchantMeta("cluster", listOf(
        MerchantOption("a", "Store a", "Dining", "Card A", 3.0, lat = 40.0, lng = -74.0),
        MerchantOption("b", "Store b", "Dining", "Card A", 3.0, lat = 40.0001, lng = -74.0),
    ), lat = 40.0, lng = -74.0, radiusM = 100f, dwellSeconds = MerchantMeta.DEFAULT_DWELL_SECONDS)

    private fun storedB() = store.read("cluster")!!.options.single { it.merchantId == "b" }

    private fun update(merchantId: String, vararg fields: Pair<String, Any?>, user: String = "synthetic-user") {
        val result = ChannelResult()
        plugin.onMethodCall(MethodCall("updateOption", mapOf("user_id" to user, "merchant_id" to merchantId) + fields), result)
        ShadowLooper.idleMainLooper()
        assertEquals(1, result.calls)
        assertNull(result.errorCode)
    }

    private fun revision(): Long = ChannelResult().also {
        plugin.onMethodCall(MethodCall("optionRevision", null), it)
    }.value as Long

    private fun assertNoRegistrationOrFix() {
        assertTrue(client.adds.isEmpty())
        assertTrue(client.removals.isEmpty())
        assertEquals(0, location.callCount)
    }

    private fun dwellWithLocationOff(gid: String) {
        // The ENTER fix supports the fence; no current fix follows.
        val entry = android.location.Location("test").apply {
            latitude = 40.0
            longitude = -74.0
            accuracy = 12f
            elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
        }
        val attempt = DwellAlarms.arm(context, gid, MerchantMeta.DEFAULT_DWELL_SECONDS, triggeringLocation = entry)!!
        SystemClock.sleep(MerchantMeta.DEFAULT_DWELL_SECONDS * 1_000L)
        location.nextFix = null
        DwellCheckReceiver().receive(context, Intent(context, DwellCheckReceiver::class.java).apply {
            action = "com.appsoflife.swipewise.DWELL_CHECK:$gid"
            putExtra("token", attempt.token)
        }, location)
    }

    private fun registerAndComplete(revision: Long) {
        val result = register(revision = revision)
        ShadowLooper.idleMainLooper()
        client.completeAdds()
        ShadowLooper.idleMainLooper()
        assertEquals(1, result.value)
    }

    private fun register(
        zones: List<Map<String, Any?>> = listOf(zone),
        boundary: Map<String, Any?>? = this.boundary,
        revision: Long = 0,
        epoch: Long = 1,
        user: String = "synthetic-user",
    ): ChannelResult = ChannelResult().also { result ->
        plugin.onMethodCall(MethodCall("registerSet", mapOf(
            "zones" to zones, "boundary" to boundary, "user_id" to user, "account_epoch" to epoch,
            "recovery_generation" to PendingReregister.generation(context), "option_revision" to revision,
        )), result)
    }

    private fun newPlugin() = GeofencePlugin().apply {
        initialize(context, client)
        playServicesStatus = { ConnectionResult.SUCCESS }
    }

    /// A new process: the registration queue, the account epoch cache and the pending option
    /// updates live in memory only. Persisted prefs survive.
    private fun simulateProcessDeath() {
        val type = GeofencePlugin::class.java
        type.getDeclaredField("registerInFlight").apply { isAccessible = true }.setBoolean(null, false)
        (type.getDeclaredField("registerQueue").apply { isAccessible = true }.get(null) as ArrayDeque<*>).clear()
        GeofencePlugin.optionPatches.clear()
        GeofencePlugin.accountEpoch = 0L
    }

    private class ChannelResult : MethodChannel.Result {
        var calls = 0
        var value: Any? = null
        var errorCode: String? = null
        override fun success(result: Any?) { calls++; value = result }
        override fun error(code: String, message: String?, details: Any?) { calls++; errorCode = code }
        override fun notImplemented() { error("Unexpected channel method") }
    }

    private class HeldGeofencingClient : GeofencingClient {
        data class Add(val request: GeofencingRequest, val completion: TaskCompletionSource<Void>)
        val adds = mutableListOf<Add>()
        val removals = mutableListOf<PendingIntent>()
        val active = mutableMapOf<PendingIntent, Set<String>>()
        /// The OS removed the fences, but the process dies before the callback.
        var holdRemovals = false
        override fun getApiKey(): ApiKey<Api.ApiOptions.NoOptions> = error("No real GMS client in offline tests")
        override fun addGeofences(request: GeofencingRequest, pi: PendingIntent): Task<Void> {
            val completion = TaskCompletionSource<Void>()
            adds.add(Add(request, completion))
            completion.task.addOnSuccessListener { active[pi] = request.geofences.map { it.requestId }.toSet() }
            return completion.task
        }
        override fun removeGeofences(pi: PendingIntent): Task<Void> {
            removals.add(pi)
            active.remove(pi)
            return if (holdRemovals) TaskCompletionSource<Void>().task else Tasks.forResult(null)
        }
        override fun removeGeofences(ids: List<String>): Task<Void> = error("Unexpected ID removal")
        fun completeAdds() { adds.forEach { it.completion.trySetResult(null) } }
        fun addedIds(): Set<String> = adds.flatMap { it.request.geofences }.map { it.requestId }.toSet()
        fun activeIds(): Set<String> = active.values.flatten().toSet()
        fun clearCalls() { adds.clear(); removals.clear() }
    }
}
