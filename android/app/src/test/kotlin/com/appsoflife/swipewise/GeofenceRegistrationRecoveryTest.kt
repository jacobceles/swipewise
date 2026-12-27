package com.appsoflife.swipewise

import android.app.Application
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OutOfQuotaPolicy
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GeofenceRegistrationRecoveryTest {
    private lateinit var context: Context
    private lateinit var client: FakeGeofencingClient
    private lateinit var plugin: GeofencePlugin
    private val dispatches = mutableListOf<Triple<String, ExistingWorkPolicy, OneTimeWorkRequest>>()
    private val originalDispatch = ReregisterScheduler.enqueueUniqueWork
    private val originalBootScheduler = BootReceiver.workScheduler
    private val originalEnqueue = ReregisterScheduler.enqueueOverride

    private val zone = mapOf<String, Any?>(
        "geofence_id" to "synthetic-merchant-fence",
        "lat" to 40.5, "lng" to -74.85, "radius_m" to 100.0, "dwell_seconds" to 60,
        "options" to listOf(mapOf(
            "merchant_id" to "synthetic-merchant", "name" to "Synthetic Cafe",
            "category" to "Dining", "best_card_name" to "Synthetic Card", "best_rate" to 3.0,
        )),
    )
    private val boundary = mapOf<String, Any?>(
        "geofence_id" to "synthetic-boundary", "lat" to 40.5, "lng" to -74.85, "radius_m" to 1000.0,
    )
    private val gid get() = zone["geofence_id"] as String

    @Before fun setup() {
        context = RuntimeEnvironment.getApplication()
        shadowOf(context as Application).denyPermissions("android.permission.ACTIVITY_RECOGNITION")
        SystemClock.sleep(1_000_000L)
        BootIdentity.testBootCount = 1
        for (name in listOf("swipewise_geofence_meta", "swipewise_reregister", "swipewise_dwell_attempts")) {
            context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
        }
        GeofencePlugin.accountEpoch = 41L
        GeofencePlugin.currentAccountEpoch(context)
        ActivityState.clear(context)
        AccountState.sync(context, "synthetic-user")
        ReregisterScheduler.enqueueOverride = null
        ReregisterScheduler.enqueueUniqueWork = { _, name, policy, request ->
            dispatches.add(Triple(name, policy, request))
        }
        BootReceiver.workScheduler = DefaultBootWorkScheduler
        client = FakeGeofencingClient()
        recreateProcessState()
    }

    @After fun cleanup() {
        // Release held SDK tasks even when the regression assertion failed.
        ShadowLooper.idleMainLooper()
        client.completeAdds()
        ShadowLooper.idleMainLooper()
        DwellAlarms.clearAll(context)
        ReregisterScheduler.enqueueUniqueWork = originalDispatch
        ReregisterScheduler.enqueueOverride = originalEnqueue
        BootReceiver.workScheduler = originalBootScheduler
        BootIdentity.testBootCount = null
        GeofencePlugin.accountEpoch = 0L
    }

    @Test fun `same payload after reboot must readd merchants and boundary and await GMS`() {
        registerInitialSet()
        simulateBoot()
        val generation = PendingReregister.generation(context)

        val result = register()
        ShadowLooper.idleMainLooper()

        assertEquals("Reboot erased OS fences; persisted metadata is not an add acknowledgement; channelCalls=${result.calls} value=${result.value}",
            setOf(gid, "synthetic-boundary"), client.addedIds())
        assertEquals("Boot recovery must not return a stored count before GMS accepts the fences", 0, result.calls)
        assertForcedPending(generation)
        client.adds.first().completion.setResult(null)
        ShadowLooper.idleMainLooper()
        assertEquals("Both GMS adds must finish before success", 0, result.calls)
        assertForcedPending(generation)
        client.completeAdds()
        ShadowLooper.idleMainLooper()
        assertEquals(1, result.value)
        assertEquals(setOf(gid, "synthetic-boundary"), client.activeIds())
        assertFalse(PendingReregister.isPending(context))
        assertFalse(PendingReregister.forceRecovery(context))
        assertEquals(generation, PendingReregister.generation(context))
    }

    @Test fun `unknown discovery preserves dense context wait and live attempt`() {
        // Dart sends the user's wait; native alone applies the dense minimum.
        val denseZone = zone + mapOf("dense" to true, "dwell_seconds" to 5)
        register(zones = listOf(denseZone))
        ShadowLooper.idleMainLooper()
        client.completeAdds()
        ShadowLooper.idleMainLooper()
        val store = GeofenceMetadataStore(context)
        assertTrue(store.read(gid)!!.dense)
        assertEquals(ArrivalPolicy.DENSE_MIN_DWELL_SECONDS, store.read(gid)!!.dwellSeconds)
        val attempt = DwellAlarms.arm(context, gid, ArrivalPolicy.DENSE_MIN_DWELL_SECONDS)!!
        client.clearCalls()

        // A degraded result omits density and carries a short base wait.
        val result = register(zones = listOf(zone + ("dwell_seconds" to 5)))
        ShadowLooper.idleMainLooper()
        assertEquals(1, result.value)
        assertTrue(client.adds.isEmpty())
        assertTrue(store.read(gid)!!.dense)
        assertEquals(ArrivalPolicy.DENSE_MIN_DWELL_SECONDS, store.read(gid)!!.dwellSeconds)
        assertEquals(attempt, DwellAlarms.getAttempt(context, gid))

        // Only positively known sparse coverage can downgrade it.
        register(zones = listOf(zone + mapOf("dense" to false, "dwell_seconds" to 30)))
        ShadowLooper.idleMainLooper()
        client.completeAdds()
        ShadowLooper.idleMainLooper()
        assertFalse(store.read(gid)!!.dense)
        assertEquals(30, store.read(gid)!!.dwellSeconds)
        assertNull(DwellAlarms.getAttempt(context, gid))
    }

    @Test fun `context source says where the fence context came from without touching the live fence`() {
        val store = GeofenceMetadataStore(context)
        fun registered(z: Map<String, Any?>) {
            register(zones = listOf(z))
            ShadowLooper.idleMainLooper()
            client.completeAdds()
            ShadowLooper.idleMainLooper()
        }
        // No search context and no stored fence: the sparse default, also on the same payload again.
        registered(zone)
        assertEquals(ContextSource.DEFAULT, store.read(gid)!!.contextSource)
        registered(zone)
        assertEquals(ContextSource.DEFAULT, store.read(gid)!!.contextSource)

        val generation = store.generation(gid)
        val signature = store.readLastHash()
        val attempt = DwellAlarms.arm(context, gid, 60)!!
        client.clearCalls()
        // This search's own context; then a degraded search keeps the stored one. Only the source
        // changes, so the fence, its signature and the live dwell are untouched.
        registered(zone + ("dense" to false))
        assertEquals(ContextSource.SEARCH, store.read(gid)!!.contextSource)
        registered(zone)
        assertEquals(ContextSource.STORED, store.read(gid)!!.contextSource)
        assertEquals(generation, store.generation(gid))
        assertEquals(signature, store.readLastHash())
        assertTrue(client.adds.isEmpty())
        assertEquals(attempt, DwellAlarms.getAttempt(context, gid))

        // A fence stored by 1.0.38 has no source: its context is a stored one.
        val prefs = context.getSharedPreferences("swipewise_geofence_meta", Context.MODE_PRIVATE)
        val legacy = org.json.JSONObject(prefs.getString(gid, null)!!).apply { remove("context_source") }
        prefs.edit().putString(gid, legacy.toString()).commit()
        assertNull(store.read(gid)!!.contextSource)
        registered(zone)
        assertEquals(ContextSource.STORED, store.read(gid)!!.contextSource)
        assertEquals(attempt, DwellAlarms.getAttempt(context, gid))
    }

    @Test fun `boundary change after reboot cannot keep nonexistent merchant fences`() {
        registerInitialSet()
        simulateBoot()

        val result = register(boundary = boundary + ("radius_m" to 1200.0))
        ShadowLooper.idleMainLooper()

        assertTrue("keepMerchants is invalid after reboot even when only boundary geometry changed; added=${client.addedIds()}",
            gid in client.addedIds())
        assertEquals(0, result.calls)
        assertForcedPending(PendingReregister.generation(context))
        client.completeAdds()
        ShadowLooper.idleMainLooper()
        assertEquals(1, result.value)
        assertEquals(setOf(gid, "synthetic-boundary"), client.activeIds())
        assertFalse(PendingReregister.isPending(context))
        assertFalse(PendingReregister.forceRecovery(context))
    }

    @Test fun `same boot process recreation keeps OS fences metadata epoch and live dwell`() {
        registerInitialSet()
        val store = GeofenceMetadataStore(context)
        val generation = store.generation(gid)
        val attempt = DwellAlarms.arm(context, gid, 60)!!
        client.clearCalls()
        recreateProcessState()
        val refreshedZone = zone + ("options" to listOf(mapOf(
            "merchant_id" to "synthetic-merchant", "name" to "Refreshed Synthetic Cafe",
            "category" to "Dining", "best_card_name" to "New Synthetic Card", "best_rate" to 4.0,
        )))

        val result = register(zones = listOf(refreshedZone))
        ShadowLooper.idleMainLooper()

        assertEquals(1, result.value)
        assertTrue(client.adds.isEmpty())
        assertTrue(client.removals.isEmpty())
        assertEquals(setOf(gid, "synthetic-boundary"), client.activeIds())
        assertEquals(41L, GeofencePlugin.currentAccountEpoch(context))
        assertEquals(generation, store.generation(gid))
        assertEquals(attempt, DwellAlarms.getAttempt(context, gid))
        assertEquals("New Synthetic Card", store.read(gid)!!.primary.bestCardName)
    }

    @Test fun `same boot boundary update retains merchant fence and live dwell but awaits boundary add`() {
        registerInitialSet()
        val attempt = DwellAlarms.arm(context, gid, 60)!!
        client.clearCalls()
        recreateProcessState()

        val result = register(boundary = boundary + ("radius_m" to 1200.0))
        ShadowLooper.idleMainLooper()

        assertEquals(setOf("synthetic-boundary"), client.addedIds())
        assertEquals(listOf(BoundaryGeofenceReceiver.ACTION), client.removals.map { shadowOf(it).savedIntent.action })
        assertEquals(0, result.calls)
        assertTrue(gid in client.activeIds())
        client.completeAdds()
        ShadowLooper.idleMainLooper()
        assertEquals(1, result.value)
        assertEquals(attempt, DwellAlarms.getAttempt(context, gid))
    }

    @Test fun `forced recovery waits for add failure and keeps newer generation owed`() {
        registerInitialSet()
        simulateBoot()
        val generation = PendingReregister.generation(context)
        val result = register()
        ShadowLooper.idleMainLooper()
        assertEquals(0, result.calls)
        assertEquals(setOf(gid, "synthetic-boundary"), client.addedIds())
        assertForcedPending(generation)
        val newer = PendingReregister.request(context, 0L, "coverage")

        client.adds.first().completion.setException(IllegalStateException("synthetic GMS rejection"))
        client.completeAdds()
        ShadowLooper.idleMainLooper()

        assertTrue(newer > generation)
        assertEquals("ADD_FAILED", result.errorCode)
        assertEquals(1, result.calls)
        assertTrue(PendingReregister.isPending(context))
        assertTrue(PendingReregister.forceRecovery(context))
        assertEquals(newer, PendingReregister.generation(context))
        assertNull(GeofenceMetadataStore(context).readLastHash())
        assertNull(GeofenceMetadataStore(context).readLastMerchantHash())

        client.clearCalls()
        recreateProcessState()
        val retry = register()
        ShadowLooper.idleMainLooper()
        assertEquals(setOf(gid, "synthetic-boundary"), client.addedIds())
        assertEquals(0, retry.calls)
        assertForcedPending(newer)
        client.completeAdds()
        ShadowLooper.idleMainLooper()
        assertEquals(1, retry.value)
        assertFalse(PendingReregister.isPending(context))
        assertFalse(PendingReregister.forceRecovery(context))
        assertEquals(newer, PendingReregister.generation(context))
    }

    @Test fun `successful older boot registration cannot clear newer forced recovery`() {
        registerInitialSet()
        simulateBoot()
        val generation = PendingReregister.generation(context)
        val older = register()
        ShadowLooper.idleMainLooper()
        val newer = PendingReregister.request(context, 0L, "coverage")

        client.completeAdds()
        ShadowLooper.idleMainLooper()

        assertTrue(newer > generation)
        assertEquals(1, older.value)
        assertForcedPending(newer)
        client.clearCalls()
        val current = register()
        ShadowLooper.idleMainLooper()
        assertEquals(setOf(gid, "synthetic-boundary"), client.addedIds())
        assertEquals(0, current.calls)
        assertForcedPending(newer)
        client.completeAdds()
        ShadowLooper.idleMainLooper()
        assertEquals(1, current.value)
        assertFalse(PendingReregister.isPending(context))
        assertFalse(PendingReregister.forceRecovery(context))
    }

    @Test fun `boot persists immediate forced recovery before normal enqueue`() {
        registerInitialSet()
        val meta = GeofenceMetadataStore(context).read(gid)
        val generation = PendingReregister.generation(context)
        var scheduled = false
        BootReceiver.workScheduler = object : BootWorkScheduler {
            override fun scheduleBootReregister(context: Context) {
                assertTrue(PendingReregister.generation(context) > generation)
                assertForcedPending(PendingReregister.generation(context))
                assertTrue(PendingReregister.due(context) <= SystemClock.elapsedRealtime())
                assertEquals("boot", PendingReregister.reason(context))
                assertEquals(meta, GeofenceMetadataStore(context).read(gid))
                assertEquals(41L, GeofencePlugin.currentAccountEpoch(context))
                DefaultBootWorkScheduler.scheduleBootReregister(context)
                scheduled = true
            }
        }

        BootReceiver().onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))

        assertTrue(scheduled)
        assertEquals(1, dispatches.size)
    }

    @Test fun `recreated plugin rejects old account before metadata or GMS work`() {
        registerInitialSet()
        val meta = GeofenceMetadataStore(context).read(gid)
        val epoch = GeofencePlugin.incrementAccountEpoch(context)
        client.clearCalls()
        recreateProcessState()

        val result = register()

        assertEquals("STALE_ACCOUNT", result.errorCode)
        assertEquals(1, result.calls)
        assertTrue(client.adds.isEmpty())
        assertTrue(client.removals.isEmpty())
        assertEquals(meta, GeofenceMetadataStore(context).read(gid))
        assertEquals(epoch, GeofencePlugin.currentAccountEpoch(context))
    }

    @Test fun `boot and ordinary recovery keep unique connected expedited work contract`() {
        BootReceiver().onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))
        ReregisterScheduler.enqueue(context, DiagnosticsReport.RegistrationTrigger.BOUNDARY)
        ReregisterScheduler.enqueue(context, DiagnosticsReport.RegistrationTrigger.BOUNDARY)

        assertEquals(3, dispatches.size)
        for ((name, policy, request) in dispatches) {
            assertEquals(ReregisterScheduler.UNIQUE_WORK, name)
            assertEquals(ExistingWorkPolicy.KEEP, policy)
            assertEquals(ReregisterWorker::class.java.name, request.workSpec.workerClassName)
            assertEquals(NetworkType.CONNECTED, request.workSpec.constraints.requiredNetworkType)
            assertTrue(request.workSpec.expedited)
            assertEquals(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST, request.workSpec.outOfQuotaPolicy)
            // Untagged runs are the periodic validation (diagnostics trigger).
            assertTrue(ReregisterTrigger.ONCE_TAG in request.tags)
        }
        assertEquals(3, dispatches.map { it.third.id }.toSet().size)
    }

    @Test fun `registration exception replies an error and does not wedge logout unregister`() {
        // A zone without dwell_seconds throws inside the serialized action.
        val broken = register(zones = listOf(zone - "dwell_seconds"))
        assertEquals("NATIVE_ERROR", broken.errorCode)
        assertEquals(1, broken.calls)

        val unregister = ChannelResult()
        plugin.onMethodCall(MethodCall("unregisterAll", null), unregister)
        ShadowLooper.idleMainLooper()
        assertEquals("Queue must advance after a failed action", 1, unregister.calls)

        val next = register()
        ShadowLooper.idleMainLooper()
        client.completeAdds()
        ShadowLooper.idleMainLooper()
        assertEquals(1, next.calls)
    }

    @Test fun `colliding 32-bit signatures still replace the OS fences`() {
        // "Aa" and "BB" share String.hashCode, so the old 32-bit hash kept the wrong OS fence.
        assertEquals("Aa".hashCode(), "BB".hashCode())
        val first = register(zones = listOf(zone + ("geofence_id" to "Aa")))
        ShadowLooper.idleMainLooper()
        client.completeAdds()
        ShadowLooper.idleMainLooper()
        assertEquals(1, first.value)
        client.clearCalls()

        val second = register(zones = listOf(zone + ("geofence_id" to "BB")))
        ShadowLooper.idleMainLooper()
        assertTrue("A different fence id must reach the OS; added=${client.addedIds()}", "BB" in client.addedIds())
        client.completeAdds()
        ShadowLooper.idleMainLooper()
        assertEquals(1, second.value)
        assertEquals(setOf("BB", "synthetic-boundary"), client.activeIds())
    }

    @Test fun `failed add after removing merchant fences leaves no merchant metadata`() {
        registerInitialSet()
        client.clearCalls()
        val result = register(zones = listOf(zone + ("geofence_id" to "synthetic-other-fence")))
        ShadowLooper.idleMainLooper()
        assertTrue(client.removals.any { shadowOf(it).savedIntent.action == MerchantGeofenceReceiver.ACTION })
        client.adds.forEach { it.completion.setException(IllegalStateException("synthetic GMS rejection")) }
        ShadowLooper.idleMainLooper()

        assertEquals("ADD_FAILED", result.errorCode)
        assertEquals("The OS holds no merchant fences, so no metadata may claim one", 0,
            GeofenceMetadataStore(context).count())
        assertNull(GeofenceMetadataStore(context).readLastHash())
    }

    @Test fun `boundary add failure with kept merchant fences keeps their metadata`() {
        shadowOf(context as Application).grantPermissions("android.permission.ACTIVITY_RECOGNITION")
        var subscribes = 0
        val originalRequest = ActivitySubscriber.requestUpdates
        ActivitySubscriber.requestUpdates = { _, _, _ -> subscribes++; Tasks.forResult(null) }
        try {
            registerInitialSet()
            assertEquals(1, subscribes)
            client.clearCalls()
            val newAdvice = zone + ("options" to listOf(mapOf(
                "merchant_id" to "synthetic-merchant", "name" to "Synthetic Cafe",
                "category" to "Dining", "best_card_name" to "Unacknowledged Card", "best_rate" to 5.0,
            )))
            val result = register(zones = listOf(newAdvice), boundary = boundary + ("radius_m" to 1200.0))
            ShadowLooper.idleMainLooper()
            assertEquals(setOf("synthetic-boundary"), client.addedIds())
            client.adds.single().completion.setException(IllegalStateException("synthetic GMS rejection"))
            ShadowLooper.idleMainLooper()
            // A worker start re-asserts the subscription only while a boundary is stored.
            ActivitySubscriber.startIfAlertsOn(context)
            assertEquals("A failed registration starts no activity recognition", 1, subscribes)
            assertKeptMerchantFailure(result)
        } finally {
            ActivitySubscriber.requestUpdates = originalRequest
        }
    }

    private fun assertKeptMerchantFailure(result: ChannelResult) {
        val store = GeofenceMetadataStore(context)
        assertEquals("ADD_FAILED", result.errorCode)
        assertEquals("Synthetic Card", store.read(gid)!!.primary.bestCardName)
        assertNull("The old boundary was removed from the OS before the failed add", store.readBoundary())
        assertNull(store.readLastHash())
        assertNull(store.readLastMerchantHash())
    }

    @Test fun `changed set without boundary applies metadata and returns the real fence count`() {
        registerInitialSet()
        client.clearCalls()
        val newAdvice = zone + ("options" to listOf(mapOf(
            "merchant_id" to "synthetic-merchant", "name" to "Synthetic Cafe",
            "category" to "Dining", "best_card_name" to "Newer Card", "best_rate" to 4.0,
        )))
        val result = register(zones = listOf(newAdvice), boundary = null)
        ShadowLooper.idleMainLooper()

        assertTrue(client.adds.isEmpty())
        assertEquals(1, result.value)
        assertEquals("Newer Card", GeofenceMetadataStore(context).read(gid)!!.primary.bestCardName)
        assertNull("The OS boundary was removed and none replaced it", GeofenceMetadataStore(context).readBoundary())
    }

    /// A new merchant set where only [failing] of the two adds is rejected.
    private fun partialAddFailure(failing: String) {
        registerInitialSet()
        client.clearCalls()
        val newGid = "synthetic-other-fence"
        val result = register(zones = listOf(zone + ("geofence_id" to newGid)), boundary = boundary + ("radius_m" to 1200.0))
        ShadowLooper.idleMainLooper()
        assertEquals(setOf(newGid, "synthetic-boundary"), client.addedIds())
        val adds = client.adds.toList()
        client.clearCalls()
        for (add in adds) {
            if (add.request.geofences.any { it.requestId == failing }) {
                add.completion.setException(IllegalStateException("synthetic GMS rejection"))
            } else {
                add.completion.setResult(null)
            }
        }
        ShadowLooper.idleMainLooper()

        val store = GeofenceMetadataStore(context)
        assertEquals("ADD_FAILED", result.errorCode)
        assertEquals("The half that succeeded is removed again", emptySet<String>(), client.activeIds())
        assertEquals(setOf(MerchantGeofenceReceiver.ACTION, BoundaryGeofenceReceiver.ACTION),
            client.removals.map { shadowOf(it).savedIntent.action }.toSet())
        assertEquals(0, store.count())
        assertNull(store.readBoundary())
        assertNull(store.readLastHash())
    }

    @Test fun `merchant add failure with a successful boundary add leaves nothing registered`() =
        partialAddFailure("synthetic-other-fence")

    @Test fun `boundary add failure with a successful merchant add leaves nothing registered`() =
        partialAddFailure("synthetic-boundary")

    @Test fun `unchanged registration still applies advice and mute updates`() {
        registerInitialSet()
        client.clearCalls()
        val muted = zone + ("options" to listOf(mapOf(
            "merchant_id" to "synthetic-merchant", "name" to "Synthetic Cafe", "muted" to true,
            "category" to "Dining", "best_card_name" to "Muted Advice Card", "best_rate" to 2.0,
        )))
        val result = register(zones = listOf(muted))
        ShadowLooper.idleMainLooper()

        assertTrue(client.adds.isEmpty())
        assertEquals(1, result.value)
        val option = GeofenceMetadataStore(context).read(gid)!!.primary
        assertTrue(option.muted)
        assertEquals("Muted Advice Card", option.bestCardName)
    }

    @Test fun `boundary fires at once when already outside and fences use no responsiveness delay`() {
        register()
        ShadowLooper.idleMainLooper()
        val boundaryAdd = client.adds.single { add -> add.request.geofences.any { it.requestId == "synthetic-boundary" } }
        assertEquals(GeofencingRequest.INITIAL_TRIGGER_EXIT, boundaryAdd.request.initialTrigger)
        val merchantAdd = client.adds.single { add -> add.request.geofences.any { it.requestId == gid } }
        assertEquals(GeofencingRequest.INITIAL_TRIGGER_ENTER, merchantAdd.request.initialTrigger)
        assertEquals(GeofencePlugin.registrationSignature(listOf(zone), boundary, 0),
            GeofencePlugin.registrationSignature(listOf(zone), boundary))
    }

    @Test fun `partial searches back off 5 then 15 then 60 minutes until a healthy registration`() {
        registerInitialSet()
        val minute = 60_000L
        partialRun(registers = true)
        assertEquals(SystemClock.elapsedRealtime() + 5 * minute, PendingReregister.due(context))
        fallbackFiresAtDue()
        partialRun(registers = false) // An empty partial search skips registerSet.
        assertEquals(SystemClock.elapsedRealtime() + 15 * minute, PendingReregister.due(context))
        fallbackFiresAtDue()
        partialRun(registers = true)
        assertEquals(SystemClock.elapsedRealtime() + 60 * minute, PendingReregister.due(context))
        fallbackFiresAtDue()
        partialRun(registers = true)
        assertEquals(SystemClock.elapsedRealtime() + 60 * minute, PendingReregister.due(context))

        fallbackFiresAtDue()
        val healthy = register(needsRefresh = false)
        ShadowLooper.idleMainLooper()
        assertEquals(1, healthy.value)
        assertFalse(PendingReregister.isPending(context))
        partialRun(registers = false)
        assertEquals(SystemClock.elapsedRealtime() + 5 * minute, PendingReregister.due(context))
    }

    /** Parking somewhere GPS is rough: the settle must still run the search, not wait out 5 min. */
    @Test fun `a first partial registration stays owed with its reason, and lost fences are not lost twice`() {
        registerInitialSet()
        for (reason in PendingReregister.BYPASS_REASONS) {
            context.getSharedPreferences("swipewise_reregister", Context.MODE_PRIVATE).edit().clear().commit()
            PendingReregister.request(context, 0L, reason, force = true)
            partialRun(registers = true)
            assertTrue(PendingReregister.isPending(context))
            assertEquals(reason, PendingReregister.reason(context))
            assertFalse("the fences were added again", PendingReregister.forceRecovery(context))
            partialRun(registers = true)
            assertEquals("coverage", PendingReregister.reason(context))
        }
    }

    @Test fun `a partial registration does not answer a newer recovery`() {
        registerInitialSet()
        val served = PendingReregister.request(context, 0L, "boundary")
        PendingReregister.request(context, 1_000L, "os_recovery", force = true)
        val result = register(needsRefresh = true, generation = served)
        ShadowLooper.idleMainLooper()
        client.completeAdds()
        ShadowLooper.idleMainLooper()
        assertEquals(1, result.value)
        assertTrue(PendingReregister.forceRecovery(context))
        assertEquals("os_recovery", PendingReregister.reason(context))
    }

    @Test fun `coverage refresh keeps an earlier due from a newer boundary request`() {
        registerInitialSet()
        partialRun(registers = true)
        fallbackFiresAtDue()
        val served = PendingReregister.generation(context)
        PendingReregister.request(context, 1_000L, "boundary")
        requestRefresh(served)
        assertEquals(SystemClock.elapsedRealtime() + 1_000L, PendingReregister.due(context))
    }

    @Test fun `registration succeeding after unregisterAll resubscribes activity recognition`() {
        shadowOf(context as Application).grantPermissions("android.permission.ACTIVITY_RECOGNITION")
        var subscribes = 0
        var unsubscribes = 0
        val originalRequest = ActivitySubscriber.requestUpdates
        val originalRemove = ActivitySubscriber.removeUpdates
        ActivitySubscriber.requestUpdates = { _, _, _ -> subscribes++; Tasks.forResult(null) }
        ActivitySubscriber.removeUpdates = { _, _ -> unsubscribes++; Tasks.forResult(null) }
        try {
            registerInitialSet()
            assertEquals(1, subscribes)
            val off = ChannelResult()
            plugin.onMethodCall(MethodCall("unregisterAll", null), off)
            ShadowLooper.idleMainLooper()
            assertEquals(1, off.calls)
            assertEquals(1, unsubscribes)

            // Dart reads the epoch that unregisterAll advanced.
            val again = register(epoch = GeofencePlugin.currentAccountEpoch(context))
            ShadowLooper.idleMainLooper()
            client.completeAdds()
            ShadowLooper.idleMainLooper()
            assertEquals(1, again.value)
            assertEquals(2, subscribes)
        } finally {
            ActivitySubscriber.requestUpdates = originalRequest
            ActivitySubscriber.removeUpdates = originalRemove
        }
    }

    @Test fun `sign-out before the add aborts registration and cleans up after it`() {
        registerInitialSet()
        client.clearCalls()
        PendingReregister.request(context, 60_000L, "coverage")
        ActivityState.set(context, com.google.android.gms.location.DetectedActivity.STILL,
            com.google.android.gms.location.ActivityTransition.ACTIVITY_TRANSITION_ENTER,
            SystemClock.elapsedRealtimeNanos(), System.currentTimeMillis())
        context.getSharedPreferences("swipewise_recent_motion", Context.MODE_PRIVATE).edit()
            .putLong("sample", 1L).commit()
        context.getSharedPreferences("swipewise_arrival", Context.MODE_PRIVATE).edit().putLong("wheels", 1L).commit()
        val result = register(boundary = boundary + ("radius_m" to 1200.0))
        val signOut = ChannelResult()
        plugin.onMethodCall(MethodCall("clearAccountState", null), signOut)
        ShadowLooper.idleMainLooper()

        assertEquals("STALE_ACCOUNT", result.errorCode)
        assertTrue("No fence may be added for the signed-out account", client.adds.isEmpty())
        assertEquals(1, signOut.calls)
        assertNull(shadowOf(context.getSystemService(Context.ALARM_SERVICE) as android.app.AlarmManager).nextScheduledAlarm)
        assertTrue(context.getSharedPreferences("swipewise_activity_state", Context.MODE_PRIVATE).all.isEmpty())
        assertTrue(context.getSharedPreferences("swipewise_recent_motion", Context.MODE_PRIVATE).all.isEmpty())
        assertTrue(context.getSharedPreferences("swipewise_arrival", Context.MODE_PRIVATE).all.isEmpty())
    }

    @Test fun `account change while the add is in flight does not accept the registration`() {
        val result = register()
        ShadowLooper.idleMainLooper()
        GeofencePlugin.incrementAccountEpoch(context)
        client.completeAdds()
        ShadowLooper.idleMainLooper()

        assertEquals("STALE_ACCOUNT", result.errorCode)
        // The sign-out or disable that moved the epoch clears the store behind this run.
        assertNull(GeofenceMetadataStore(context).readLastHash())
        assertNull(GeofenceMetadataStore(context).readBoundary())
    }

    @Test fun `ENTER delivered before the add callback arms a dwell for a new zone`() {
        registerInitialSet()
        client.clearCalls()
        val newGid = "synthetic-new-fence"
        val result = register(zones = listOf(zone + ("geofence_id" to newGid)))
        ShadowLooper.idleMainLooper()
        assertTrue(newGid in client.addedIds())
        assertEquals(0, result.calls)

        // The initial ENTER for a user already inside the store can beat the add callback.
        MerchantGeofenceReceiver().handleTransition(context,
            com.google.android.gms.location.Geofence.GEOFENCE_TRANSITION_ENTER, listOf(newGid), null)
        assertNotNull("The ENTER must not be dropped as no_meta", DwellAlarms.getAttempt(context, newGid))
        assertNotNull("Dropped ids go only after the OS accepted the new set", GeofenceMetadataStore(context).read(gid))

        client.completeAdds()
        ShadowLooper.idleMainLooper()
        assertEquals(1, result.value)
        assertNull(GeofenceMetadataStore(context).read(gid))
        assertNotNull(DwellAlarms.getAttempt(context, newGid))
    }

    // Field case (2026-12): after an update Play services held none of the app's fences, and an
    // unchanged payload "kept" them, leaving the phone with no store fences all day.
    @Test fun `same payload after an app update readds fences and keeps live attempts`() {
        registerInitialSet()
        val attempt = DwellAlarms.arm(context, gid, 60)!!
        client.active.clear()
        client.clearCalls()
        recreateProcessState()
        BootReceiver().onReceive(context, Intent(Intent.ACTION_MY_PACKAGE_REPLACED))
        assertForcedPending(PendingReregister.generation(context))

        val result = register()
        ShadowLooper.idleMainLooper()
        assertEquals(setOf(gid, "synthetic-boundary"), client.addedIds())
        client.completeAdds()
        ShadowLooper.idleMainLooper()
        assertEquals(1, result.value)
        assertEquals(setOf(gid, "synthetic-boundary"), client.activeIds())
        assertFalse(PendingReregister.forceRecovery(context))
        assertEquals(attempt.token, DwellAlarms.validateAttempt(context, gid, attempt.token)?.token)
    }

    private fun registerInitialSet() {
        val result = register()
        ShadowLooper.idleMainLooper()
        assertEquals(setOf(gid, "synthetic-boundary"), client.addedIds())
        assertEquals(0, result.calls)
        client.completeAdds()
        ShadowLooper.idleMainLooper()
        assertEquals(1, result.value)
        assertEquals(1, result.calls)
        assertNotNull(GeofenceMetadataStore(context).readLastHash())
        assertNotNull(GeofenceMetadataStore(context).readLastMerchantHash())
        assertFalse(PendingReregister.forceRecovery(context))
    }

    private fun simulateBoot() {
        val epoch = GeofencePlugin.currentAccountEpoch(context)
        val meta = GeofenceMetadataStore(context).read(gid)
        val generation = PendingReregister.generation(context)
        DwellAlarms.arm(context, gid, 60)
        client.active.clear() // Android discards the OS registrations on reboot, not app preferences.
        client.clearCalls()
        BootIdentity.testBootCount = 2
        recreateProcessState()
        BootReceiver().onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))
        assertEquals(1, dispatches.size)
        assertEquals(ExistingWorkPolicy.KEEP, dispatches.single().second)
        assertNull(DwellAlarms.getAttempt(context, gid))
        assertEquals(epoch, GeofencePlugin.currentAccountEpoch(context))
        assertEquals(meta, GeofenceMetadataStore(context).read(gid))
        assertTrue(PendingReregister.generation(context) > generation)
        assertForcedPending(PendingReregister.generation(context))
    }

    private fun assertForcedPending(generation: Long) {
        assertTrue(PendingReregister.isPending(context))
        assertTrue(PendingReregister.forceRecovery(context))
        assertEquals(generation, PendingReregister.generation(context))
    }

    private fun recreateProcessState() {
        GeofencePlugin.accountEpoch = 0L
        plugin = GeofencePlugin().apply {
            initialize(context, client)
            playServicesStatus = { ConnectionResult.SUCCESS }
        }
    }


    private fun register(
        zones: List<Map<String, Any?>> = listOf(zone),
        boundary: Map<String, Any?>? = this.boundary,
        needsRefresh: Boolean = false,
        generation: Long = PendingReregister.generation(context),
        epoch: Long = 41L,
    ): ChannelResult = ChannelResult().also { result ->
        plugin.onMethodCall(MethodCall("registerSet", mapOf(
            "zones" to zones, "boundary" to boundary, "user_id" to "synthetic-user",
            "account_epoch" to epoch, "recovery_generation" to generation, "needs_refresh" to needsRefresh,
        )), result)
    }

    @Test fun `the registered area is readable, and gone once alerts are off`() {
        fun area() = ChannelResult().also { plugin.onMethodCall(MethodCall("registeredBoundary", null), it) }.value
        assertNull(area())
        register()
        ShadowLooper.idleMainLooper()
        client.completeAdds()
        ShadowLooper.idleMainLooper()
        assertEquals(listOf("lat", "lng", "radius_m").associateWith { (boundary[it] as Number).toDouble() }, area())
        plugin.onMethodCall(MethodCall("unregisterAll", null), ChannelResult())
        ShadowLooper.idleMainLooper()
        assertNull(area())
    }

    private fun requestRefresh(generation: Long) = ChannelResult().also { result ->
        plugin.onMethodCall(MethodCall("requestRefresh", mapOf(
            "user_id" to "synthetic-user", "account_epoch" to 41L, "recovery_generation" to generation,
        )), result)
        assertEquals(1, result.calls)
        assertNull(result.errorCode)
    }

    /// One Dart run: reads the generation, then registers or, with nothing found, asks for a refresh.
    private fun partialRun(registers: Boolean) {
        val generation = PendingReregister.generation(context)
        if (registers) {
            val result = register(needsRefresh = true, generation = generation)
            ShadowLooper.idleMainLooper()
            client.completeAdds()
            ShadowLooper.idleMainLooper()
            assertEquals(1, result.value)
        } else requestRefresh(generation)
    }

    /// The fallback alarm fires at the due time and enqueues the worker.
    private fun fallbackFiresAtDue() {
        SystemClock.sleep(PendingReregister.due(context) - SystemClock.elapsedRealtime())
        val before = dispatches.size
        ReregisterFallbackReceiver().onReceive(context, Intent())
        assertEquals(before + 1, dispatches.size)
    }

    private class ChannelResult : MethodChannel.Result {
        var calls = 0
        var value: Any? = null
        var errorCode: String? = null
        override fun success(result: Any?) { calls++; value = result }
        override fun error(code: String, message: String?, details: Any?) { calls++; errorCode = code }
        override fun notImplemented() { error("Unexpected channel method") }
    }

    private class FakeGeofencingClient : GeofencingClient {
        data class Add(val request: GeofencingRequest, val completion: TaskCompletionSource<Void>)
        val adds = mutableListOf<Add>()
        val removals = mutableListOf<PendingIntent>()
        val active = mutableMapOf<PendingIntent, Set<String>>()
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
            return Tasks.forResult(null)
        }
        override fun removeGeofences(ids: List<String>): Task<Void> = error("Unexpected ID removal")
        fun completeAdds() { adds.forEach { it.completion.trySetResult(null) } }
        fun addedIds(): Set<String> = adds.flatMap { it.request.geofences }.map { it.requestId }.toSet()
        fun activeIds(): Set<String> = active.values.flatten().toSet()
        fun clearCalls() { adds.clear(); removals.clear() }
    }
}
