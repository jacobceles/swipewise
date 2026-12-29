package com.appsoflife.swipewise

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RecoverySchedulingTest {
    private lateinit var context: Context
    private var enqueued = 0
    private val originalSubscription = ActivitySubscriber.requestUpdates
    @Before fun setup() {
        context = RuntimeEnvironment.getApplication()
        SystemClock.sleep(1_000_000L)
        BootIdentity.testBootCount = 1
        context.getSharedPreferences("swipewise_reregister", Context.MODE_PRIVATE).edit().clear().commit()
        resetArrivalPersistence(context)
        ActivityState.clear(context)
        ReregisterScheduler.enqueueOverride = { enqueued++ }
    }
    @After fun cleanup() {
        ReregisterScheduler.enqueueOverride = null
        ActivitySubscriber.requestUpdates = originalSubscription
        BootIdentity.testBootCount = null
    }
    @Test fun `remaining cooldown and repeated crossings preserve earliest deadline`() {
        SearchLimit.ran(context, SystemClock.elapsedRealtime(), reserve = true)
        SystemClock.sleep(299_000L)
        val now = SystemClock.elapsedRealtime()
        assertEquals(1000L, SearchLimit.remaining(context, now))
        PendingReregister.request(context, SearchLimit.remaining(context))
        val deadline = PendingReregister.due(context)
        PendingReregister.request(context, SearchLimit.COOLDOWN_MS)
        assertEquals(now + 1000L, deadline)
        assertEquals(deadline, PendingReregister.due(context))
    }
    @Test fun `older registration cannot clear newer recovery generation`() {
        val old = PendingReregister.request(context, 1000L)
        val newer = PendingReregister.request(context, 2000L)
        assertFalse(PendingReregister.complete(context, old))
        assertTrue(PendingReregister.isPending(context))
        assertTrue(PendingReregister.complete(context, newer))
        assertFalse(PendingReregister.isPending(context))
    }
    @Test fun `due fallback enqueues without AR and remains owed until success`() {
        val generation = PendingReregister.request(context, 1000L)
        ReregisterFallbackReceiver().onReceive(context, Intent())
        assertEquals(0, enqueued)
        SystemClock.sleep(1000L)
        ReregisterFallbackReceiver().onReceive(context, Intent())
        assertEquals(1, enqueued)
        assertTrue(PendingReregister.isPending(context))
        assertEquals(generation, PendingReregister.generation(context))
        assertTrue(PendingReregister.due(context) > SystemClock.elapsedRealtime())
    }
    @Test fun `OS recovery stays forced until its own successful registration`() {
        val old = PendingReregister.request(context, 0L)
        val forced = PendingReregister.request(context, 0L, force = true)
        assertFalse(PendingReregister.complete(context, old))
        assertTrue(PendingReregister.forceRecovery(context))
        assertTrue(PendingReregister.complete(context, forced))
        assertFalse(PendingReregister.forceRecovery(context))
    }
    @Test fun `activity subscription failure retries once rather than polling forever`() {
        org.robolectric.Shadows.shadowOf(context as android.app.Application)
            .grantPermissions("android.permission.ACTIVITY_RECOGNITION")
        var calls = 0
        ActivitySubscriber.requestUpdates = { _, _, _ ->
            calls++
            com.google.android.gms.tasks.Tasks.forException<Void>(IllegalStateException("Unavailable"))
        }
        ActivitySubscriber.start(context)
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
        assertEquals(1, calls)
        org.robolectric.shadows.ShadowLooper.idleMainLooper(5_001L, java.util.concurrent.TimeUnit.MILLISECONDS)
        assertEquals(2, calls)
        org.robolectric.shadows.ShadowLooper.idleMainLooper(20_000L, java.util.concurrent.TimeUnit.MILLISECONDS)
        assertEquals(2, calls)
    }

    @Test fun `alerts off - resume does not subscribe activity recognition`() {
        org.robolectric.Shadows.shadowOf(context as android.app.Application)
            .grantPermissions("android.permission.ACTIVITY_RECOGNITION")
        var calls = 0
        ActivitySubscriber.requestUpdates = { _, _, _ ->
            calls++
            com.google.android.gms.tasks.Tasks.forResult<Void>(null)
        }
        GeofenceMetadataStore(context).clear() // unregisterAll / sign-out leave no boundary.
        ActivitySubscriber.startIfAlertsOn(context)
        assertEquals(0, calls)

        GeofenceMetadataStore(context).writeBoundary(40.50, -74.85, 1000f)
        ActivitySubscriber.startIfAlertsOn(context)
        assertEquals(1, calls)
    }

    @Test fun `denied activity permission never calls the SDK`() {
        org.robolectric.Shadows.shadowOf(context as android.app.Application)
            .denyPermissions("android.permission.ACTIVITY_RECOGNITION")
        var calls = 0
        ActivitySubscriber.requestUpdates = { _, _, _ ->
            calls++
            com.google.android.gms.tasks.Tasks.forResult<Void>(null)
        }
        ActivitySubscriber.start(context)
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
        assertEquals(0, calls)
    }

    @Test fun `permission revoked at the activity SDK call is caught without retrying`() {
        org.robolectric.Shadows.shadowOf(context as android.app.Application)
            .grantPermissions("android.permission.ACTIVITY_RECOGNITION")
        var calls = 0
        ActivitySubscriber.requestUpdates = { _, _, _ ->
            calls++
            throw SecurityException("Permission revoked")
        }
        ActivitySubscriber.start(context)
        org.robolectric.shadows.ShadowLooper.idleMainLooper(10_000L, java.util.concurrent.TimeUnit.MILLISECONDS)
        assertEquals(1, calls)
    }

    @Test fun `leaving a vehicle and walking off registers, from the saved list within 5 min of a search`() {
        val store = GeofenceMetadataStore(context)
        store.writeBoundary(40.50, -74.85, 1000f)

        SearchLimit.ran(context, SystemClock.elapsedRealtime(), reserve = true)
        SystemClock.sleep(SearchLimit.RUN_GAP_MS)
        assertTrue(SearchLimit.remaining(context) > 0L)

        val baseNanos = 100_000_000_000L
        ActivityState.set(
            context,
            com.google.android.gms.location.DetectedActivity.IN_VEHICLE,
            com.google.android.gms.location.ActivityTransition.ACTIVITY_TRANSITION_ENTER,
            baseNanos,
            System.currentTimeMillis(),
        )

        val events = listOf(
            com.google.android.gms.location.ActivityTransitionEvent(
                com.google.android.gms.location.DetectedActivity.IN_VEHICLE,
                com.google.android.gms.location.ActivityTransition.ACTIVITY_TRANSITION_EXIT,
                baseNanos + 1_000_000_000L,
            ),
            com.google.android.gms.location.ActivityTransitionEvent(
                com.google.android.gms.location.DetectedActivity.WALKING,
                com.google.android.gms.location.ActivityTransition.ACTIVITY_TRANSITION_ENTER,
                baseNanos + 2_000_000_000L,
            ),
        )

        ActivityTransitionReceiver().handleTransitions(context, events, baseNanos + 3_000_000_000L)

        assertTrue(PendingReregister.isPending(context))
        assertEquals(1, enqueued)
    }

    private fun vehicle(transition: Int, nanos: Long) = com.google.android.gms.location.ActivityTransitionEvent(
        com.google.android.gms.location.DetectedActivity.IN_VEHICLE, transition, nanos)

    private fun drivingWithFences() {
        GeofenceMetadataStore(context).writeBoundary(40.50, -74.85, 1000f)
        ActivityState.set(context, com.google.android.gms.location.DetectedActivity.IN_VEHICLE,
            com.google.android.gms.location.ActivityTransition.ACTIVITY_TRANSITION_ENTER,
            SystemClock.elapsedRealtimeNanos() - 600_000_000_000L, System.currentTimeMillis())
    }

    @Test fun `IN_VEHICLE EXIT alone triggers re-registration`() {
        drivingWithFences()
        val now = SystemClock.elapsedRealtimeNanos()
        ActivityTransitionReceiver().handleTransitions(context,
            listOf(vehicle(com.google.android.gms.location.ActivityTransition.ACTIVITY_TRANSITION_EXIT, now - 1_000_000_000L)), now)

        assertEquals(1, enqueued)
    }

    @Test fun `highway IN_VEHICLE EXIT flaps enqueue at most once a minute`() {
        drivingWithFences()
        val exit = com.google.android.gms.location.ActivityTransition.ACTIVITY_TRANSITION_EXIT
        val enter = com.google.android.gms.location.ActivityTransition.ACTIVITY_TRANSITION_ENTER
        fun flap(transition: Int) {
            SystemClock.sleep(10_000L)
            val now = SystemClock.elapsedRealtimeNanos()
            ActivityTransitionReceiver().handleTransitions(context, listOf(vehicle(transition, now - 1L)), now)
        }
        flap(exit)
        flap(enter)
        flap(exit)
        flap(enter)
        flap(exit)
        assertEquals("Flaps within 60 s of the last run must not search again", 1, enqueued)
        SystemClock.sleep(SearchLimit.RUN_GAP_MS)
        flap(enter)
        flap(exit)
        assertEquals(2, enqueued)
    }

    @Test fun `settle does not run a coverage refresh before its backoff is due`() {
        val generation = PendingReregister.request(context, 0L)
        PendingReregister.retryLater(context, generation)
        SystemClock.sleep(SearchLimit.COOLDOWN_MS - 1_000L)
        val now = SystemClock.elapsedRealtimeNanos()
        ActivityTransitionReceiver().handleTransitions(context, listOf(com.google.android.gms.location.ActivityTransitionEvent(
            com.google.android.gms.location.DetectedActivity.WALKING,
            com.google.android.gms.location.ActivityTransition.ACTIVITY_TRANSITION_ENTER, now - 1L)), now)
        assertEquals(0, enqueued)
    }

    /// Advances the backoff twice so the next retry would wait 60 min unless reset.
    private fun backedOff(): Long {
        repeat(2) { PendingReregister.retryLater(context, PendingReregister.generation(context)) }
        return PendingReregister.generation(context)
    }

    private fun assertBackoffReset() {
        PendingReregister.retryLater(context, PendingReregister.generation(context))
        assertEquals(SystemClock.elapsedRealtime() + SearchLimit.COOLDOWN_MS, PendingReregister.due(context))
    }

    @Test fun `settling after a drive resets the coverage backoff`() {
        backedOff()
        drivingWithFences()
        val now = SystemClock.elapsedRealtimeNanos()
        ActivityTransitionReceiver().handleTransitions(context,
            listOf(vehicle(com.google.android.gms.location.ActivityTransition.ACTIVITY_TRANSITION_EXIT, now - 1L)), now)
        assertBackoffReset()
    }

    private fun settle(type: Int) {
        val now = SystemClock.elapsedRealtimeNanos()
        ActivityTransitionReceiver().handleTransitions(context, listOf(com.google.android.gms.location.ActivityTransitionEvent(
            type, com.google.android.gms.location.ActivityTransition.ACTIVITY_TRANSITION_ENTER, now - 1L)), now)
    }

    /// The worker's failure path for the run that just went out.
    private fun workerFails() =
        PendingReregister.retryLater(context, PendingReregister.generation(context))

    @Test fun `repeated failures keep backing off 5 then 15 then 60 minutes while the user flaps on foot`() {
        drivingWithFences()
        val now = SystemClock.elapsedRealtimeNanos()
        ActivityTransitionReceiver().handleTransitions(context,
            listOf(vehicle(com.google.android.gms.location.ActivityTransition.ACTIVITY_TRANSITION_EXIT, now - 1L)), now)
        assertEquals(1, enqueued)
        val types = listOf(com.google.android.gms.location.DetectedActivity.STILL,
            com.google.android.gms.location.DetectedActivity.WALKING)
        for ((runs, minutes) in listOf(2 to 5, 3 to 15, 4 to 60)) {
            workerFails()
            val due = SystemClock.elapsedRealtime() + minutes * 60_000L
            assertEquals(due, PendingReregister.due(context))
            var flap = 0
            while (SystemClock.elapsedRealtime() + 60_000L < due) {
                SystemClock.sleep(60_000L)
                settle(types[flap++ % 2])
            }
            assertEquals("not before $minutes min", runs - 1, enqueued)
            SystemClock.sleep(60_000L)
            settle(types[flap % 2])
            assertEquals(runs, enqueued)
        }
    }

    @Test fun `boot subscribes activity recognition only while alerts are on`() {
        org.robolectric.Shadows.shadowOf(context as android.app.Application)
            .grantPermissions("android.permission.ACTIVITY_RECOGNITION")
        var calls = 0
        ActivitySubscriber.requestUpdates = { _, _, _ ->
            calls++
            com.google.android.gms.tasks.Tasks.forResult<Void>(null)
        }
        val scheduler = BootReceiver.workScheduler
        BootReceiver.workScheduler = object : BootWorkScheduler {
            override fun scheduleBootReregister(context: Context) {}
        }
        try {
            GeofenceMetadataStore(context).clear()
            BootReceiver().onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))
            assertEquals("Alerts off: no boundary is registered", 0, calls)
            GeofenceMetadataStore(context).writeBoundary(40.50, -74.85, 1000f)
            BootReceiver().onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))
            assertEquals(1, calls)
        } finally {
            BootReceiver.workScheduler = scheduler
        }
    }

    @Test fun `an app update subscribes activity recognition only while alerts are on`() {
        org.robolectric.Shadows.shadowOf(context as android.app.Application)
            .grantPermissions("android.permission.ACTIVITY_RECOGNITION")
        var calls = 0
        ActivitySubscriber.requestUpdates = { _, _, _ ->
            calls++
            com.google.android.gms.tasks.Tasks.forResult<Void>(null)
        }
        val scheduler = BootReceiver.workScheduler
        BootReceiver.workScheduler = object : BootWorkScheduler {
            override fun scheduleBootReregister(context: Context) {}
        }
        try {
            GeofenceMetadataStore(context).clear()
            BootReceiver().onReceive(context, Intent(Intent.ACTION_MY_PACKAGE_REPLACED))
            assertEquals("Alerts off: no boundary is registered", 0, calls)
            GeofenceMetadataStore(context).writeBoundary(40.50, -74.85, 1000f)
            BootReceiver().onReceive(context, Intent(Intent.ACTION_MY_PACKAGE_REPLACED))
            assertEquals(1, calls)
        } finally {
            BootReceiver.workScheduler = scheduler
        }
    }

    @Test fun `OS geofence recovery resets the backoff`() {
        val unavailable = Intent().putExtra("gms_error_code",
            com.google.android.gms.location.GeofenceStatusCodes.GEOFENCE_NOT_AVAILABLE)
        val receivers = listOf<(Intent) -> Unit>(
            { BoundaryGeofenceReceiver().onReceive(context, it) },
            { MerchantGeofenceReceiver().onReceive(context, it) },
        )
        for (receive in receivers) {
            context.getSharedPreferences("swipewise_reregister", Context.MODE_PRIVATE).edit().clear().commit()
            backedOff()
            assertTrue(com.google.android.gms.location.GeofencingEvent.fromIntent(unavailable)!!.hasError())
            receive(unavailable)
            workerFails()
            assertEquals(SystemClock.elapsedRealtime() + SearchLimit.COOLDOWN_MS, PendingReregister.due(context))
        }
    }

    @Test fun `boundary EXIT resets the coverage backoff`() {
        backedOff()
        val exit = Intent().putExtra("com.google.android.location.intent.extra.transition",
            com.google.android.gms.location.Geofence.GEOFENCE_TRANSITION_EXIT)
            .putExtra("com.google.android.location.intent.extra.geofence_list", ArrayList<ByteArray>())
        assertNotNull(com.google.android.gms.location.GeofencingEvent.fromIntent(exit))
        BoundaryGeofenceReceiver().onReceive(context, exit)
        assertBackoffReset()
    }

    // Policy 12: the indoor fallback must see movement the boundary EXIT reported.
    @Test fun `a moving boundary EXIT is remembered as movement`() {
        GeofencePlugin.accountEpoch = 1
        context.getSharedPreferences("swipewise_recent_motion", Context.MODE_PRIVATE).edit().clear().commit()
        val moving = android.location.Location("test").apply {
            latitude = 40.0; longitude = -74.0; accuracy = 10f; speed = 9f
            elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
        }
        val exit = Intent().putExtra("com.google.android.location.intent.extra.transition",
            com.google.android.gms.location.Geofence.GEOFENCE_TRANSITION_EXIT)
            .putExtra("com.google.android.location.intent.extra.geofence_list", ArrayList<ByteArray>())
            .putExtra("com.google.android.location.intent.extra.triggering_location", moving)
        BoundaryGeofenceReceiver().onReceive(context, exit)
        assertEquals(moving.elapsedRealtimeNanos, RecentMotionStore.latest(context))
    }

    private fun boundaryExit(accuracyM: Float?, speedMps: Float = 0.5f) {
        val at = android.location.Location("test").apply {
            latitude = 40.0; longitude = -74.0; speed = speedMps
            accuracyM?.let { accuracy = it }
            elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
        }
        BoundaryGeofenceReceiver().onReceive(context, Intent()
            .putExtra("com.google.android.location.intent.extra.transition",
                com.google.android.gms.location.Geofence.GEOFENCE_TRANSITION_EXIT)
            .putExtra("com.google.android.location.intent.extra.geofence_list", ArrayList<ByteArray>())
            .putExtra("com.google.android.location.intent.extra.triggering_location", at))
    }

    /** A rough fix can't show the phone left: look again in a minute, without using up the 5 min wait. */
    @Test fun `a rough boundary EXIT asks for a search in 60 s`() {
        for (accuracy in listOf(100.1f, 2_000f, null)) {
            context.getSharedPreferences("swipewise_reregister", Context.MODE_PRIVATE).edit().clear().commit()
            boundaryExit(accuracy)
            assertEquals("accuracy=$accuracy", 0, enqueued)
            assertTrue(PendingReregister.isPending(context))
            assertEquals(SystemClock.elapsedRealtime() + 60_000L, PendingReregister.due(context))
            assertEquals("the wait has not started", 0L, SearchLimit.remaining(context))
        }
        boundaryExit(100f)
        assertEquals("a usable one searches at once", 1, enqueued)
    }

    @Test fun `a newer request does not shorten a running backoff, and a reboot ends it`() {
        backedOff()
        val now = SystemClock.elapsedRealtime()
        PendingReregister.request(context, 1_000L)
        assertEquals(now + 1_000L, PendingReregister.due(context))
        assertTrue(PendingReregister.backingOff(context, now + 15 * 60_000L - 1))
        assertFalse(PendingReregister.backingOff(context, now + 15 * 60_000L))
        val boot = BootIdentity.testBootCount
        BootIdentity.testBootCount = 99
        try {
            assertFalse(PendingReregister.backingOff(context, now + 1))
            PendingReregister.request(context, 1_000L)
            assertFalse("its end is on the old clock", PendingReregister.backingOff(context, now + 1))
        } finally {
            BootIdentity.testBootCount = boot
        }
    }

    @Test fun `the fallback of a newer request runs once, then waits for the backoff`() {
        backedOff()
        val end = SystemClock.elapsedRealtime() + 15 * 60_000L
        PendingReregister.request(context, 1_000L)
        SystemClock.sleep(SearchLimit.COOLDOWN_MS)
        ReregisterFallbackReceiver().onReceive(context, Intent())
        assertEquals("the saved list", 1, enqueued)
        assertEquals("not every minute", end, PendingReregister.due(context))
    }

    @Test fun `a request that came during the failed run keeps its own time to search`() {
        val served = PendingReregister.request(context, 0L)
        PendingReregister.defer(context, SearchLimit.COOLDOWN_MS) // That run went out.
        PendingReregister.request(context, 60_000L)
        val now = SystemClock.elapsedRealtime()
        PendingReregister.retryLater(context, served)
        assertTrue(PendingReregister.backingOff(context, now))
        assertFalse(PendingReregister.backingOff(context, now + 60_000L))
    }

    @Test fun `a rough boundary EXIT leaves a running backoff alone`() {
        backedOff()
        val prefs = context.getSharedPreferences("swipewise_reregister", Context.MODE_PRIVATE)
        val before = prefs.all.toString()
        assertTrue(PendingReregister.isPending(context))
        boundaryExit(400f)
        assertEquals(before, prefs.all.toString())
    }
}
