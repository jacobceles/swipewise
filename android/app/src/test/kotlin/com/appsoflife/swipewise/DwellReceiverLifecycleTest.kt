package com.appsoflife.swipewise

import android.content.Context
import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import android.location.Location
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.google.android.gms.location.ActivityTransition
import com.google.android.gms.location.ActivityTransitionEvent
import com.google.android.gms.location.DetectedActivity
import com.google.android.gms.location.Geofence
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationToken
import com.google.android.gms.tasks.TaskCompletionSource
import com.google.android.gms.tasks.Tasks
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.TimeUnit

/**
 * Fake fused SDK installed beneath FreshLocationAcquisition, so receivers run the
 * production request, sharing and acquisition code.
 * Results are delivered on the main looper like the real SDK; call [settle] to run them.
 */
class FakeLocationProvider {
    var nextFix: Location? = null
    var shouldFail: Boolean = false
    var failureException: Exception = RuntimeException("Location unavailable")
    /** Current-location SDK requests (not active-update requests). */
    var callCount: Int = 0

    var lastPriority: Int? = null
    var lastDuration: Long? = null
    var lastMaxUpdateAge: Long? = null
    /** maxUpdateAgeMillis of every current-location request, in order. */
    val requestedMaxAges = mutableListOf<Long>()
    var lastUpdatesRequest: LocationRequest? = null
    /** Upstream SDK token of the latest current-location request. */
    var lastCancellationToken: CancellationToken? = null
    var holdCallback: Boolean = false
    /** Completes a held current-location request and settles. */
    var heldSuccessCallback: ((Location?) -> Unit)? = null
    /** When set, fresh requests (zero cached age: active updates) see this fix instead of [nextFix]. */
    var highAccuracyFix: (() -> Location?)? = null
    private var updates: LocationCallback? = null

    private fun fixFor(maxUpdateAgeMillis: Long): Location? {
        val override = highAccuracyFix
        return if (override != null && maxUpdateAgeMillis == 0L) override() else nextFix
    }

    private val oldCurrent = FreshLocationAcquisition.requestCurrent
    private val oldUpdates = FreshLocationAcquisition.requestUpdates
    private val oldRemove = FreshLocationAcquisition.removeUpdates

    fun install() {
        FreshLocationAcquisition.requestCurrent = { _, request, token ->
            callCount++
            lastPriority = request.priority
            lastDuration = request.durationMillis
            lastMaxUpdateAge = request.maxUpdateAgeMillis
            requestedMaxAges.add(request.maxUpdateAgeMillis)
            lastCancellationToken = token
            when {
                holdCallback -> TaskCompletionSource<Location>().also { source ->
                    heldSuccessCallback = { source.trySetResult(it); settle() }
                }.task
                shouldFail -> Tasks.forException(failureException)
                else -> Tasks.forResult(fixFor(request.maxUpdateAgeMillis))
            }
        }
        // Active updates repeat the device's current fix twice; with no fix they stay silent.
        FreshLocationAcquisition.requestUpdates = { _, request, callback ->
            updates = callback
            lastUpdatesRequest = request
            fixFor(request.maxUpdateAgeMillis)?.let { fix ->
                repeat(2) {
                    Handler(Looper.getMainLooper()).post {
                        if (updates === callback) callback.onLocationResult(LocationResult.create(listOf(Location(fix))))
                    }
                }
            }
            Tasks.forResult(null)
        }
        FreshLocationAcquisition.removeUpdates = { _, callback -> if (updates === callback) updates = null }
    }

    /** Drains any acquisition left open so it cannot leak into the next test, then restores the SDK. */
    fun uninstall() {
        ShadowLooper.idleMainLooper(8_000L, TimeUnit.MILLISECONDS)
        FreshLocationAcquisition.requestCurrent = oldCurrent
        FreshLocationAcquisition.requestUpdates = oldUpdates
        FreshLocationAcquisition.removeUpdates = oldRemove
    }

    /** Runs posted SDK callbacks; silent active updates run to the 8 s acquisition budget. */
    fun settle() {
        ShadowLooper.idleMainLooper()
        if (updates != null) ShadowLooper.idleMainLooper(8_000L, TimeUnit.MILLISECONDS)
    }
}

/** Delivers [intent] and runs the resulting SDK callbacks. */
fun DwellCheckReceiver.receive(context: Context, intent: Intent, location: FakeLocationProvider) {
    onReceive(context, intent)
    location.settle()
}

class FakeNotificationPoster : NotificationPoster {
    val postedMetas = mutableListOf<MerchantMeta>()
    var shouldSucceed = true

    override fun postDwell(context: Context, meta: MerchantMeta, sampleElapsedMillis: Long): Boolean {
        if (shouldSucceed) {
            postedMetas.add(meta)
            return true
        }
        return false
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DwellReceiverLifecycleTest {

    @Test fun `coarse venue exit and uncertain neighbour do not restart a confirmed visit`() {
        VisitLock.write(context, visitAt(testLat, testLng, "venue", fence = testGid,
            atMillis = System.currentTimeMillis() - 30 * 60_000L))
        MerchantGeofenceReceiver().handleTransition(context, Geofence.GEOFENCE_TRANSITION_EXIT,
            listOf(testGid), mockLocation(accuracy = 135f))
        assertFalse(VisitLock.read(context)!!.departed)

        // A no-fix observation of a different business must not replace the venue.
        val attempt = DwellAlarms.arm(context, testGid, 30, triggeringLocation = mockLocation())!!
        SystemClock.sleep(30_000L)
        fakeLocationProvider.nextFix = null
        DwellCheckReceiver().receive(context, dwellIntent(attempt.token), fakeLocationProvider)
        assertTrue(fakeNotificationPoster.postedMetas.isEmpty())
        assertEquals(listOf("venue"), VisitLock.read(context)!!.merchantIds)

        // After more than an hour, seeing the original venue remains the same visit.
        SystemClock.sleep(50 * 60_000L)
        val store = GeofenceMetadataStore(context)
        store.write(store.read(testGid)!!.copy(options = listOf(
            MerchantOption("venue", "Venue", "Dining", "Gold Card", 4.0,
                lat = testLat, lng = testLng),
        )))
        val reentry = DwellAlarms.arm(context, testGid, 30)!!
        SystemClock.sleep(30_000L)
        fakeLocationProvider.nextFix = mockLocation()
        DwellCheckReceiver().receive(context, dwellIntent(reentry.token), fakeLocationProvider)
        assertTrue(fakeNotificationPoster.postedMetas.isEmpty())

        SystemClock.sleep(1L) // Departure must be sampled after the accepted anchor.
        VisitLock.observeDeparture(context, mockLocation(lat = testLat + 0.01))
        assertTrue(VisitLock.read(context)!!.departed)
    }

    @Test fun `approximate neighbour cannot replace recently confirmed visit after precise exit`() {
        VisitLock.write(context, visitAt(testLat, testLng, "venue", fence = testGid,
            atMillis = System.currentTimeMillis() - 30 * 60_000L))
        // ENTER supplies the support that uncertain advice needs, so only the
        // near-anchor rule can hold this one back.
        val attempt = DwellAlarms.arm(context, testGid, 30, triggeringLocation = mockLocation())!!
        SystemClock.sleep(30_000L)
        fakeLocationProvider.nextFix = null
        DwellCheckReceiver().receive(context, dwellIntent(attempt.token), fakeLocationProvider)
        assertTrue(fakeNotificationPoster.postedMetas.isEmpty())
        assertEquals(listOf("venue"), VisitLock.read(context)!!.merchantIds)
    }

    private lateinit var context: Context
    private lateinit var diagnostics: AuthorizedDiagnosticsFixture
    private val fakeLocationProvider = FakeLocationProvider()
    private val fakeNotificationPoster = FakeNotificationPoster()
    private var bootReregisterEnqueued = false

    private val testGid = "test_fence_1"
    private val otherGid = "test_fence_2"
    private val testLat = 40.5014
    private val testLng = -74.8549
    private val testRadius = 100f

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        diagnostics = AuthorizedDiagnosticsFixture(context)
        org.robolectric.Shadows.shadowOf(context as android.app.Application)
            .grantPermissions("android.permission.ACCESS_COARSE_LOCATION", "android.permission.ACCESS_FINE_LOCATION")
        SystemClock.sleep(1_000_000L) // Advance monotonic clock past boot
        BootIdentity.testBootCount = 1

        fakeLocationProvider.install()
        DwellCheckReceiver.notificationPoster = fakeNotificationPoster
        bootReregisterEnqueued = false
        BootReceiver.workScheduler = object : BootWorkScheduler {
            override fun scheduleBootReregister(context: Context) {
                bootReregisterEnqueued = true
            }
        }

        GeofencePlugin.accountEpoch = 1
        DwellAlarms.clearAll(context)
        GeofenceMetadataStore(context).clear()
        ActivityState.clear(context)
        resetArrivalPersistence(context)

        val options = listOf(
            MerchantOption(
                merchantId = "store_1",
                name = "Best Coffee",
                category = "Dining",
                bestCardName = "Gold Card",
                bestRate = 4.0,
                lat = testLat,
                lng = testLng,
            ),
        )
        val meta = MerchantMeta(
            geofenceId = testGid,
            options = options,
            lat = testLat,
            lng = testLng,
            radiusM = testRadius,
            dwellSeconds = 60,
        )
        GeofenceMetadataStore(context).write(meta)
    }

    @After
    fun tearDown() {
        diagnostics.close()
        BootIdentity.testBootCount = null
        DwellAlarms.clearAll(context)
        fakeLocationProvider.uninstall()
        DwellCheckReceiver.notificationPoster = DefaultNotificationPoster
        BootReceiver.workScheduler = DefaultBootWorkScheduler
    }

    private fun mockLocation(
        lat: Double = testLat,
        lng: Double = testLng,
        accuracy: Float = 10f,
        speedMps: Float? = null,
        elapsedNanos: Long = SystemClock.elapsedRealtimeNanos(),
    ): Location {
        val loc = Location("fused")
        loc.latitude = lat
        loc.longitude = lng
        loc.accuracy = accuracy
        loc.elapsedRealtimeNanos = elapsedNanos
        loc.time = System.currentTimeMillis()
        if (speedMps != null) {
            loc.speed = speedMps
        }
        return loc
    }

    private fun dwellIntent(token: Long, recheck: Boolean = false, nextDoor: Boolean = false): Intent =
        Intent(context, DwellCheckReceiver::class.java).apply {
            action = "com.appsoflife.swipewise.DWELL_CHECK:$testGid"
            putExtra("token", token)
            putExtra("recheck", recheck)
            putExtra("next_door", nextDoor)
        }

    @Test
    fun `boot count zero is valid rather than an unavailable setting`() {
        BootIdentity.testBootCount = null
        android.provider.Settings.Global.putInt(
            context.contentResolver,
            android.provider.Settings.Global.BOOT_COUNT,
            0,
        )
        assertEquals(0, BootIdentity.getBootCount(context))
    }

    @Test
    fun `migration clears legacy bans and stale guessed visit without touching user choices`() {
        val legacy = context.getSharedPreferences("swipewise_visit_lock", Context.MODE_PRIVATE)
        legacy.edit().putLong("at", System.currentTimeMillis() - 2 * 3600_000L)
            .putLong("lat", testLat.toRawBits()).putLong("lng", testLng.toRawBits())
            .putString("fence", testGid).commit()
        context.getSharedPreferences("swipewise_resident", Context.MODE_PRIVATE).edit()
            .putLong("$testGid.until", System.currentTimeMillis() + 7 * 86400_000L).commit()
        context.getSharedPreferences("swipewise_walkin_state", Context.MODE_PRIVATE).edit().clear().commit()
        SQLiteDatabase.openOrCreateDatabase(context.getDatabasePath("swipewise.db"), null).use { db ->
            db.execSQL("CREATE TABLE IF NOT EXISTS muted_merchants (merchant_id TEXT PRIMARY KEY)")
            db.execSQL("INSERT OR REPLACE INTO muted_merchants VALUES ('user-mute')")
            WalkinState.migrate(context)
            assertNull(VisitLock.read(context))
            assertTrue(context.getSharedPreferences("swipewise_resident", Context.MODE_PRIVATE).all.isEmpty())
            db.rawQuery("SELECT COUNT(*) FROM muted_merchants", null).use { c ->
                c.moveToFirst()
                assertEquals(1, c.getInt(0))
            }
        }
    }

    @Test
    fun `unavailable boot identity cannot validate saved activity`() {
        ActivityState.set(
            context,
            DetectedActivity.STILL,
            ActivityTransition.ACTIVITY_TRANSITION_ENTER,
            SystemClock.elapsedRealtimeNanos(),
            System.currentTimeMillis(),
        )
        BootIdentity.testBootCount = BootIdentity.UNKNOWN_BOOT_COUNT
        assertNull(ActivityState.getObservation(context))
        assertEquals(0L, ActivityState.lastEventElapsedRealtimeNanos(context))
    }

    @Test
    fun `sightings and sample times do not outlive the boot, the anchor does`() {
        val sample = SystemClock.elapsedRealtimeNanos()
        val visit = visitAt(testLat, testLng, "A", fence = testGid, sampleNanos = sample).copy(postedElapsedNanos = sample,
            sightings = listOf(VisitLock.Sighting(listOf("B"), mockLocation().observation())))
        VisitLock.write(context, visit)
        assertEquals(visit, VisitLock.read(context))
        BootIdentity.testBootCount = 2
        assertEquals(visit.copy(anchorNanos = 0L, postedElapsedNanos = 0L, sightings = emptyList()), VisitLock.read(context))
    }

    /** Signing out or turning alerts off starts a new account episode. */
    @Test
    fun `a visit does not outlive its account episode`() {
        VisitLock.write(context, visitAt(testLat, testLng, "A", fence = testGid))
        GeofencePlugin.incrementAccountEpoch(context)
        assertNull(VisitLock.read(context))
    }

    /** An update mid-visit must not alert for the same store again. */
    @Test
    fun `a visit saved by an older version still holds, with its fix and its stores' positions`() {
        val sample = mockLocation(lat = testLat + 0.0001, accuracy = 14f).observation()
        val at = System.currentTimeMillis() - 60_000L
        fun old(withFix: Boolean) = context.getSharedPreferences("swipewise_visit_lock", Context.MODE_PRIVATE).edit().clear()
            .putLong("lat", testLat.toRawBits()).putLong("lng", testLng.toRawBits()).putLong("at", at).putLong("created", at - 5L)
            .putString("fence", testGid).putString("ids", "store_1,gone").putString("brands", "").putInt("schema", 1)
            .putBoolean("confirmed", true).putBoolean("left", true).putString("candidate", "x")
            .putInt("sample_boot", 1).putLong("sample_epoch", GeofencePlugin.currentAccountEpoch(context))
            .putLong("posted_nanos", 9L).putLong("attempt_token", 5L)
            .apply { if (withFix) putString("anchor_observation", sample.json().toString()) }.commit()
        old(withFix = true)
        val visit = VisitLock.read(context)!!
        assertEquals(VisitLock.Visit(sample.lat, sample.lng, 14f, at, at - 5L, testGid,
            listOf(VisitLock.NamedStore("store_1", null, testLat, testLng, 0.0), VisitLock.NamedStore("gone", null, null, null, 0.0)),
            anchorNanos = sample.elapsedRealtimeNanos, postedElapsedNanos = 9L, attemptToken = 5L), visit)
        VisitLock.write(context, visit)
        assertEquals("written back in the new form", visit, VisitLock.read(context))
        old(withFix = false)
        val approximate = VisitLock.read(context)!!
        assertNull(approximate.accuracyM)
        assertEquals("its post is still the floor", 9L, VisitLock.departureFloor(approximate))
        BootIdentity.testBootCount = 2
        assertEquals(0L, VisitLock.departureFloor(VisitLock.read(context)!!))
        GeofencePlugin.incrementAccountEpoch(context)
        assertNull(VisitLock.read(context))
    }

    @Test
    fun `a confirmation too late to pair looks once more and never arms another`() {
        VisitLock.write(context, visitAt(testLat, testLng, "old-store", fence = testGid))
        val attempt = DwellAlarms.arm(context, testGid, 60, nextDoor = true, confirmation = true,
            sightingNanos = SystemClock.elapsedRealtimeNanos() - 200_000_000_000L)!!
        SystemClock.sleep(60_000L)
        fakeLocationProvider.nextFix = mockLocation(accuracy = 30f)
        DwellCheckReceiver().receive(context, dwellIntent(attempt.token, nextDoor = true), fakeLocationProvider)
        val recheck = DwellAlarms.getAttempt(context, testGid)!!
        assertEquals(attempt.token, recheck.token)
        SystemClock.sleep(10_000L)
        fakeLocationProvider.nextFix = mockLocation(accuracy = 30f)
        DwellCheckReceiver().receive(context, dwellIntent(recheck.token, recheck = true, nextDoor = true), fakeLocationProvider)
        assertTrue(fakeNotificationPoster.postedMetas.isEmpty())
        assertNull(DwellAlarms.getAttempt(context, testGid))
        assertEquals(listOf("old-store"), VisitLock.read(context)!!.merchantIds)
    }

    @Test
    fun `removing metadata increments only the fence revision`() {
        val store = GeofenceMetadataStore(context)
        val before = store.generation(testGid)
        store.remove(testGid)
        assertNull(store.read(testGid))
        assertEquals(before + 1L, store.generation(testGid))
    }

    @Test
    fun `null fix on live dwell restores uncertain advice and asserts request bounds`() {
        val attempt = DwellAlarms.arm(context, testGid, 60, triggeringLocation = mockLocation())!!
        SystemClock.sleep(60_000L)
        fakeLocationProvider.nextFix = null

        val receiver = DwellCheckReceiver()
        receiver.receive(context, dwellIntent(attempt.token), fakeLocationProvider)

        assertTrue(fakeNotificationPoster.postedMetas.single().approximate)
        assertFalse(DwellAlarms.isArmed(context, testGid))
        assertEquals(ArrivalPolicy.MAX_IN_FENCE_FIX_AGE_MS, fakeLocationProvider.lastMaxUpdateAge)
        assertEquals(2_500L, fakeLocationProvider.lastDuration)
    }

    @Test
    fun `real looper timeout posts uncertain advice once and ignores late callback`() {
        val attempt = DwellAlarms.arm(context, testGid, 60, triggeringLocation = mockLocation())!!
        SystemClock.sleep(60_000L)
        fakeLocationProvider.holdCallback = true

        val receiver = DwellCheckReceiver()
        receiver.receive(context, dwellIntent(attempt.token), fakeLocationProvider)

        // Request is in-flight; advance main looper past 8s timeout
        ShadowLooper.idleMainLooper(8001, TimeUnit.MILLISECONDS)

        assertTrue(fakeNotificationPoster.postedMetas.single().approximate)
        assertFalse(DwellAlarms.isArmed(context, testGid))

        // A late callback cannot post again or promote approximate advice to a confirmed visit.
        fakeLocationProvider.heldSuccessCallback?.invoke(mockLocation())
        assertEquals(1, fakeNotificationPoster.postedMetas.size)
        assertTrue(VisitLock.read(context)!!.uncertain)
        assertEquals(listOf("store_1"), VisitLock.read(context)!!.merchantIds)
    }

    @Test
    fun `repeated ENTER while location callback is held preserves attempt token and deadline`() {
        val attempt1 = DwellAlarms.arm(context, testGid, 60)!!
        SystemClock.sleep(60_000L)
        fakeLocationProvider.holdCallback = true

        val receiver = DwellCheckReceiver()
        receiver.receive(context, dwellIntent(attempt1.token), fakeLocationProvider)

        assertEquals(1, fakeLocationProvider.callCount)
        assertTrue(DwellAlarms.isArmed(context, testGid))

        // Repeated geofence ENTER arrives while callback is in-flight
        val geofenceReceiver = MerchantGeofenceReceiver()
        geofenceReceiver.handleTransition(
            context = context,
            transition = Geofence.GEOFENCE_TRANSITION_ENTER,
            triggeredGeofenceIds = listOf(testGid),
            triggeringLocation = mockLocation(),
        )

        // Must preserve the existing attempt token and deadline without replacing it
        val attemptAfterEnter = DwellAlarms.getAttempt(context, testGid)
        assertNotNull(attemptAfterEnter)
        assertEquals(attempt1.token, attemptAfterEnter!!.token)
        assertEquals(attempt1.deadlineElapsedNanos, attemptAfterEnter.deadlineElapsedNanos)

        // In-flight callback resolves and can still verify successfully!
        ActivityState.set(
            context,
            DetectedActivity.STILL,
            ActivityTransition.ACTIVITY_TRANSITION_ENTER,
            SystemClock.elapsedRealtimeNanos() - 10_000_000_000L,
            System.currentTimeMillis(),
        )
        fakeLocationProvider.heldSuccessCallback!!.invoke(mockLocation())

        assertEquals(1, fakeNotificationPoster.postedMetas.size)
        assertEquals("store_1", fakeNotificationPoster.postedMetas.first().primary.merchantId)
    }

    @Test
    fun `replay of old initial intent while waiting for recheck delay is ignored`() {
        val attempt = DwellAlarms.arm(context, testGid, 60)!!
        SystemClock.sleep(60_000L)
        fakeLocationProvider.nextFix = mockLocation(accuracy = 12f, speedMps = 2.5f)

        val receiver = DwellCheckReceiver()
        receiver.receive(context, dwellIntent(attempt.token, recheck = false), fakeLocationProvider)

        // Initial check evaluated and scheduled recheck delay
        val recheckAttempt = DwellAlarms.getAttempt(context, testGid)
        assertNotNull(recheckAttempt)
        assertEquals(AttemptPhase.RECHECK_ARMED, recheckAttempt!!.phase)
        assertEquals(1, fakeLocationProvider.callCount)

        // Replay of old initial intent (recheck=false) arrives prematurely
        receiver.receive(context, dwellIntent(attempt.token, recheck = false), fakeLocationProvider)

        // Must be rejected as phase mismatch; no second location request launched
        assertEquals(1, fakeLocationProvider.callCount)
        assertEquals(AttemptPhase.RECHECK_ARMED, DwellAlarms.getAttempt(context, testGid)!!.phase)

        // A stationary fix near the first check, with no newer motion, is the post-drive arrival.
        SystemClock.sleep(60_000L)
        fakeLocationProvider.nextFix = mockLocation(
            lat = testLat + 0.00001,
            lng = testLng + 0.00001,
            accuracy = 12f,
            speedMps = null,
        )
        receiver.receive(context, dwellIntent(recheckAttempt.token, recheck = true), fakeLocationProvider)

        assertEquals(2, fakeLocationProvider.callCount)
        assertEquals(1, fakeNotificationPoster.postedMetas.size)
    }

    @Test
    fun `overdue alarm receiver delivery is rejected without side effects`() {
        val attempt = DwellAlarms.arm(context, testGid, 60)!!
        // Advance clock past total attempt deadline
        SystemClock.sleep(300_000L)

        val receiver = DwellCheckReceiver()
        receiver.receive(context, dwellIntent(attempt.token), fakeLocationProvider)

        assertEquals(0, fakeLocationProvider.callCount)
        assertTrue(fakeNotificationPoster.postedMetas.isEmpty())
        assertNull(VisitLock.read(context))
    }

    @Test
    fun `held callback across metadata clear aborts with zero side effects`() {
        val attempt = DwellAlarms.arm(context, testGid, 60)!!
        SystemClock.sleep(60_000L)
        fakeLocationProvider.holdCallback = true

        val receiver = DwellCheckReceiver()
        receiver.receive(context, dwellIntent(attempt.token), fakeLocationProvider)

        // Metadata store cleared mid-flight
        GeofenceMetadataStore(context).clear()

        // Callback arrives with valid fix
        fakeLocationProvider.heldSuccessCallback!!.invoke(mockLocation())

        assertTrue(fakeNotificationPoster.postedMetas.isEmpty())
        assertNull(VisitLock.read(context))
        assertTrue(context.getSharedPreferences("swipewise_resident", Context.MODE_PRIVATE).all.isEmpty())
    }

    @Test
    fun `held callback across epoch change aborts with zero side effects`() {
        val attempt = DwellAlarms.arm(context, testGid, 60)!!
        SystemClock.sleep(60_000L)
        fakeLocationProvider.holdCallback = true

        val receiver = DwellCheckReceiver()
        receiver.receive(context, dwellIntent(attempt.token), fakeLocationProvider)

        // Account epoch increments (e.g. logout)
        GeofencePlugin.accountEpoch++

        fakeLocationProvider.heldSuccessCallback!!.invoke(mockLocation())

        assertTrue(fakeNotificationPoster.postedMetas.isEmpty())
        assertNull(VisitLock.read(context))
    }

    @Test
    fun `held callback across disable or unregisterAll aborts with zero side effects`() {
        val attempt = DwellAlarms.arm(context, testGid, 60)!!
        SystemClock.sleep(60_000L)
        fakeLocationProvider.holdCallback = true

        val receiver = DwellCheckReceiver()
        receiver.receive(context, dwellIntent(attempt.token), fakeLocationProvider)

        // UnregisterAll clears metadata and cancels all alarms
        GeofenceMetadataStore(context).clear()
        DwellAlarms.cancelAll(context)

        fakeLocationProvider.heldSuccessCallback!!.invoke(mockLocation())

        assertTrue(fakeNotificationPoster.postedMetas.isEmpty())
        assertNull(VisitLock.read(context))
        assertNull(DwellAlarms.getAttempt(context, testGid))
    }

    @Test
    fun `future fix fails closed on receiver path with zero side effects`() {
        ArrivalDiagnostics.clear(context)
        val attempt = DwellAlarms.arm(context, testGid, 60)!!
        SystemClock.sleep(60_000L)
        fakeLocationProvider.nextFix = mockLocation(
            elapsedNanos = SystemClock.elapsedRealtimeNanos() + 2_000_000_000L,
        )

        val receiver = DwellCheckReceiver()
        receiver.receive(context, dwellIntent(attempt.token), fakeLocationProvider)

        assertTrue(fakeNotificationPoster.postedMetas.isEmpty())
        // No fix and no support: the one recheck (1.0.38), never an alert.
        assertEquals(AttemptPhase.RECHECK_ARMED, DwellAlarms.getAttempt(context, testGid)?.phase)
        assertNull(VisitLock.read(context))
        assertTrue(context.getSharedPreferences("swipewise_resident", Context.MODE_PRIVATE).all.isEmpty())
        // The acquisition drops a future sample, so the check ends without a fix.
        val diagnostic = ArrivalDiagnostics.read(context)
        assertTrue(diagnostic.contains("OUTCOME_NO_FIX_TIMEOUT"))
        assertFalse(diagnostic.contains(testGid))
    }

    @Test
    fun `exception on dwell check fails closed with distinct reason`() {
        val attempt = DwellAlarms.arm(context, testGid, 60)!!
        SystemClock.sleep(60_000L)
        fakeLocationProvider.shouldFail = true
        fakeLocationProvider.failureException = SecurityException("Permission revoked")

        val receiver = DwellCheckReceiver()
        receiver.receive(context, dwellIntent(attempt.token), fakeLocationProvider)

        assertTrue(fakeNotificationPoster.postedMetas.isEmpty())
        assertFalse(DwellAlarms.isArmed(context, testGid))
    }

    @Test
    fun `permission revoked synchronously in the default location request fails closed`() {
        val originalRequest = FreshLocationAcquisition.requestCurrent
        val attempt = DwellAlarms.arm(context, testGid, 60)!!
        SystemClock.sleep(60_000L)
        var calls = 0
        FreshLocationAcquisition.requestCurrent = { _, _, _ ->
            calls++
            throw SecurityException("Permission revoked")
        }
        try {
            DwellCheckReceiver().receive(context, dwellIntent(attempt.token), fakeLocationProvider)
            assertEquals(1, calls)
            assertTrue(fakeNotificationPoster.postedMetas.isEmpty())
            assertNull(VisitLock.read(context))
            assertNull(DwellAlarms.getAttempt(context, testGid))
        } finally {
            FreshLocationAcquisition.requestCurrent = originalRequest
        }
    }

    @Test
    fun `missing metadata geometry fails closed without notification`() {
        val metaNoGeo = MerchantMeta(
            geofenceId = testGid,
            options = listOf(MerchantOption("store_1", "Store", null, null, null)),
            lat = null,
            lng = null,
            radiusM = null,
        )
        GeofenceMetadataStore(context).write(metaNoGeo)

        val attempt = DwellAlarms.arm(context, testGid, 60)!!
        SystemClock.sleep(60_000L)
        fakeLocationProvider.nextFix = mockLocation()

        val receiver = DwellCheckReceiver()
        receiver.receive(context, dwellIntent(attempt.token), fakeLocationProvider)

        assertTrue(fakeNotificationPoster.postedMetas.isEmpty())
        assertEquals(0, fakeLocationProvider.callCount)
    }

    @Test
    fun `no candidates within reach fails closed without notification`() {
        val farOption = MerchantOption(
            merchantId = "far_store",
            name = "Far Away",
            category = "Dining",
            bestCardName = "Gold Card",
            bestRate = 4.0,
            lat = testLat + 0.05,
            lng = testLng + 0.05,
        )
        GeofenceMetadataStore(context).write(
            MerchantMeta(testGid, listOf(farOption), testLat, testLng, testRadius),
        )
        val attempt = DwellAlarms.arm(context, testGid, 60)!!
        SystemClock.sleep(60_000L)
        ActivityState.set(
            context,
            DetectedActivity.STILL,
            ActivityTransition.ACTIVITY_TRANSITION_ENTER,
            SystemClock.elapsedRealtimeNanos() - 10_000_000_000L,
            System.currentTimeMillis(),
        )
        fakeLocationProvider.nextFix = mockLocation()

        val receiver = DwellCheckReceiver()
        receiver.receive(context, dwellIntent(attempt.token), fakeLocationProvider)

        assertTrue(fakeNotificationPoster.postedMetas.isEmpty())
    }

    @Test
    fun `repeated coarse fix on recheck restores uncertain advice`() {
        val attempt = DwellAlarms.arm(context, testGid, 60, triggeringLocation = mockLocation())!!
        DwellAlarms.updatePhase(context, testGid, attempt.token, AttemptPhase.RECHECK_ARMED)
        SystemClock.sleep(60_000L)
        fakeLocationProvider.nextFix = mockLocation(accuracy = 65f)

        val receiver = DwellCheckReceiver()
        receiver.receive(context, dwellIntent(attempt.token, recheck = true), fakeLocationProvider)

        assertTrue(fakeNotificationPoster.postedMetas.single().approximate)
        assertFalse(DwellAlarms.isArmed(context, testGid))
    }

    @Test
    fun `minute old fix on recheck restores only uncertain advice`() {
        val attempt = DwellAlarms.arm(context, testGid, 60, triggeringLocation = mockLocation())!!
        DwellAlarms.updatePhase(context, testGid, attempt.token, AttemptPhase.RECHECK_ARMED)
        SystemClock.sleep(60_000L)
        // The recheck demands a fresh sample; a cached one is not current coordinates.
        fakeLocationProvider.nextFix = mockLocation(elapsedNanos = SystemClock.elapsedRealtimeNanos() - 60_000_000_000L)

        DwellCheckReceiver().receive(context, dwellIntent(attempt.token, recheck = true), fakeLocationProvider)

        assertTrue(fakeNotificationPoster.postedMetas.single().approximate)
        assertFalse(DwellAlarms.isArmed(context, testGid))
    }

    @Test
    fun `dense coarse first check is recorded as coarse and rechecks once`() {
        ArrivalDiagnostics.clear(context)
        val store = GeofenceMetadataStore(context)
        store.write(store.read(testGid)!!.copy(dense = true))
        val attempt = DwellAlarms.arm(context, testGid, 60)!!
        SystemClock.sleep(60_000L)
        fakeLocationProvider.nextFix = mockLocation(accuracy = 80f)

        DwellCheckReceiver().receive(context, dwellIntent(attempt.token), fakeLocationProvider)

        assertEquals(AttemptPhase.RECHECK_ARMED, DwellAlarms.getAttempt(context, testGid)!!.phase)
        val diagnostic = ArrivalDiagnostics.read(context)
        assertTrue(diagnostic, diagnostic.contains("OUTCOME_COARSE_RECHECK"))
        assertFalse("a coarse sample is not motion evidence", diagnostic.contains("OUTCOME_MOVING_RECHECK"))
    }

    @Test
    fun `repeated moving fix on recheck fails closed without notification`() {
        val attempt = DwellAlarms.arm(context, testGid, 60)!!
        DwellAlarms.updatePhase(context, testGid, attempt.token, AttemptPhase.RECHECK_ARMED)
        SystemClock.sleep(60_000L)
        // Faster than a recheck's 3 m/s (policy 12).
        fakeLocationProvider.nextFix = mockLocation(speedMps = 3.5f)

        val receiver = DwellCheckReceiver()
        receiver.receive(context, dwellIntent(attempt.token, recheck = true), fakeLocationProvider)

        assertTrue(fakeNotificationPoster.postedMetas.isEmpty())
        assertFalse(DwellAlarms.isArmed(context, testGid))
    }

    @Test
    fun `duplicate alarm delivery while fetching is ignored`() {
        val attempt = DwellAlarms.arm(context, testGid, 60)!!
        SystemClock.sleep(60_000L)
        fakeLocationProvider.holdCallback = true

        val receiver = DwellCheckReceiver()
        receiver.receive(context, dwellIntent(attempt.token), fakeLocationProvider)

        assertEquals(1, fakeLocationProvider.callCount)

        // Duplicate delivery arrives while initial request is in-flight
        receiver.receive(context, dwellIntent(attempt.token), fakeLocationProvider)

        // Must not launch a second location request
        assertEquals(1, fakeLocationProvider.callCount)
    }

    @Test
    fun `replacement attempt is preserved when stale callback from previous token arrives`() {
        val attempt1 = DwellAlarms.arm(context, testGid, 60)!!
        SystemClock.sleep(60_000L)
        fakeLocationProvider.holdCallback = true

        val receiver = DwellCheckReceiver()
        receiver.receive(context, dwellIntent(attempt1.token), fakeLocationProvider)

        val heldCallback1 = fakeLocationProvider.heldSuccessCallback
        assertNotNull(heldCallback1)

        // Previous attempt is cancelled and replaced by fresh attempt2
        DwellAlarms.cancel(context, testGid, attempt1.token)
        val attempt2 = DwellAlarms.arm(context, testGid, 60)!!
        assertEquals(attempt2.token, DwellAlarms.getAttempt(context, testGid)?.token)

        // Old callback for attempt1 finishes with null fix or error
        heldCallback1!!.invoke(null)

        // Replacement attempt2 must NOT be cancelled or clobbered!
        val surviving = DwellAlarms.getAttempt(context, testGid)
        assertNotNull(surviving)
        assertEquals(attempt2.token, surviving!!.token)
    }

    @Test
    fun `identical metadata rewrite keeps in-flight attempt live`() {
        val attempt = DwellAlarms.arm(context, testGid, 60)!!
        SystemClock.sleep(60_000L)
        val initialGen = GeofenceMetadataStore(context).generation(testGid)

        // Unchanged metadata write (e.g. registerSet on launch)
        val existingMeta = GeofenceMetadataStore(context).read(testGid)!!
        GeofenceMetadataStore(context).write(existingMeta)

        assertEquals(initialGen, GeofenceMetadataStore(context).generation(testGid))

        ActivityState.set(
            context,
            DetectedActivity.STILL,
            ActivityTransition.ACTIVITY_TRANSITION_ENTER,
            SystemClock.elapsedRealtimeNanos() - 10_000_000_000L,
            System.currentTimeMillis(),
        )
        fakeLocationProvider.nextFix = mockLocation()
        val receiver = DwellCheckReceiver()
        receiver.receive(context, dwellIntent(attempt.token), fakeLocationProvider)

        assertEquals(1, fakeNotificationPoster.postedMetas.size)
    }

    @Test
    fun `relevant geometry change invalidates attempt and new ENTER creates fresh token`() {
        val attempt1 = DwellAlarms.arm(context, testGid, 60)!!

        val existingMeta = GeofenceMetadataStore(context).read(testGid)!!
        GeofenceMetadataStore(context).write(existingMeta.copy(lat = testLat + 0.01))

        assertFalse(DwellAlarms.isArmed(context, testGid))

        val geofenceReceiver = MerchantGeofenceReceiver()
        geofenceReceiver.handleTransition(
            context = context,
            transition = Geofence.GEOFENCE_TRANSITION_ENTER,
            triggeredGeofenceIds = listOf(testGid),
            triggeringLocation = mockLocation(),
        )

        val attempt2 = DwellAlarms.getAttempt(context, testGid)
        assertNotNull(attempt2)
        assertTrue(attempt2!!.token != attempt1.token)
    }

    @Test
    fun `reboot with new boot count rejects old attempt even if new uptime is greater than old created`() {
        val attempt = DwellAlarms.arm(context, testGid, 60)!!
        assertTrue(DwellAlarms.isArmed(context, testGid))

        BootIdentity.testBootCount = 2
        SystemClock.sleep(2_000_000L)

        assertNull(DwellAlarms.validateAttempt(context, testGid, attempt.token))
        assertFalse(DwellAlarms.isArmed(context, testGid))

        val bootReceiver = BootReceiver()
        bootReceiver.onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))

        assertNull(DwellAlarms.getAttempt(context, testGid))
        assertTrue(bootReregisterEnqueued)
    }

    /** Stored fences keep the old build's waits until a registration rewrites them. */
    @Test
    fun `app update re-registers fences without ending live attempts`() {
        val attempt = DwellAlarms.arm(context, testGid, 60)!!
        BootReceiver().onReceive(context, Intent(Intent.ACTION_MY_PACKAGE_REPLACED))
        assertTrue(bootReregisterEnqueued)
        assertTrue(PendingReregister.isPending(context))
        assertEquals(attempt.token, DwellAlarms.validateAttempt(context, testGid, attempt.token)?.token)
    }

    @Test
    fun `metadata clear erases stored attempt records and cancels alarms`() {
        val enterLoc = mockLocation(accuracy = 15f)
        val attempt = DwellAlarms.arm(context, testGid, 60, triggeringLocation = enterLoc)!!
        assertNotNull(DwellAlarms.getAttempt(context, testGid))
        assertTrue(DwellAlarms.isArmed(context, testGid))

        // Metadata clear (e.g. unregisterAll)
        GeofenceMetadataStore(context).clear()

        // Attempt and raw location record must be erased from storage!
        assertNull(DwellAlarms.getAttempt(context, testGid))
        assertFalse(DwellAlarms.isArmed(context, testGid))
    }

    @Test
    fun `metadata remove erases stored attempt record for that fence and cancels alarm`() {
        val attempt1 = DwellAlarms.arm(context, testGid, 60, triggeringLocation = mockLocation())!!
        val attempt2 = DwellAlarms.arm(context, otherGid, 60, triggeringLocation = mockLocation())!!
        assertNotNull(DwellAlarms.getAttempt(context, testGid))
        assertNotNull(DwellAlarms.getAttempt(context, otherGid))

        // Remove testGid metadata only
        GeofenceMetadataStore(context).remove(testGid)

        // testGid attempt erased, otherGid attempt preserved!
        assertNull(DwellAlarms.getAttempt(context, testGid))
        assertFalse(DwellAlarms.isArmed(context, testGid))
        assertNotNull(DwellAlarms.getAttempt(context, otherGid))
        assertTrue(DwellAlarms.isArmed(context, otherGid))
    }

    @Test
    fun `metadata geometry replacement erases stored attempt record and cancels alarm`() {
        val enterLoc = mockLocation(accuracy = 15f)
        val attempt1 = DwellAlarms.arm(context, testGid, 60, triggeringLocation = enterLoc)!!
        assertNotNull(DwellAlarms.getAttempt(context, testGid))

        // Metadata geometry replacement
        val existingMeta = GeofenceMetadataStore(context).read(testGid)!!
        GeofenceMetadataStore(context).write(existingMeta.copy(lat = testLat + 0.01))

        // Stored record must be erased so obsolete initial location sample is deleted!
        assertNull(DwellAlarms.getAttempt(context, testGid))
        assertFalse(DwellAlarms.isArmed(context, testGid))
    }

    @Test
    fun `unrelated or no-op metadata write does not erase valid baseline attempt`() {
        val enterLoc = mockLocation(accuracy = 15f)
        val attempt = DwellAlarms.arm(context, testGid, 60, triggeringLocation = enterLoc)!!
        assertNotNull(DwellAlarms.getAttempt(context, testGid)?.initialLat)

        // 1. Identical metadata write
        val existingMeta = GeofenceMetadataStore(context).read(testGid)!!
        GeofenceMetadataStore(context).write(existingMeta)
        val attemptAfterNoop = DwellAlarms.getAttempt(context, testGid)
        assertNotNull(attemptAfterNoop)
        assertEquals(attempt.token, attemptAfterNoop!!.token)
        assertNotNull(attemptAfterNoop.initialLat)

        // 2. Unrelated fence write
        val otherMeta = MerchantMeta(otherGid, listOf(MerchantOption("other", "Other", null, null, null)), testLat, testLng, 100f)
        GeofenceMetadataStore(context).write(otherMeta)
        val attemptAfterOther = DwellAlarms.getAttempt(context, testGid)
        assertNotNull(attemptAfterOther)
        assertEquals(attempt.token, attemptAfterOther!!.token)
        assertNotNull(attemptAfterOther.initialLat)
    }

    @Test
    fun `attempt reads are pure and expiry is cleaned only by explicit invalidation`() {
        val enterLoc = mockLocation(accuracy = 15f)
        val attempt = DwellAlarms.arm(context, testGid, 60, triggeringLocation = enterLoc)!!
        assertNotNull(DwellAlarms.getAttempt(context, testGid))

        // Time advances past total deadline
        SystemClock.sleep(300_000L)

        val raw = context.getSharedPreferences("swipewise_dwell_attempts", Context.MODE_PRIVATE)
        repeat(3) {
            assertNull(DwellAlarms.getAttempt(context, testGid))
            assertNull(DwellAlarms.validateAttempt(context, testGid, attempt.token))
            assertFalse(DwellAlarms.isArmed(context, testGid))
        }
        assertNotNull("Reads must not cancel or erase", raw.getString(testGid, null))

        DwellAlarms.invalidateIfStale(context, testGid)
        // Raw preference entry must be removed!
        assertNull(raw.getString(testGid, null))
    }

    @Test
    fun `abandoned fetching state in dead process does not block fresh attempt in new process`() {
        val attempt = DwellAlarms.arm(context, testGid, 60)!!
        // Simulate in-flight fetch in another process (PID 99999)
        val abandonedAttempt = attempt.copy(
            phase = AttemptPhase.FETCHING_INITIAL,
            fetchingPid = 99999,
        )
        context.getSharedPreferences("swipewise_dwell_attempts", Context.MODE_PRIVATE)
            .edit().putString(testGid, abandonedAttempt.toJson()).commit()

        // Abandoned fetching state must not be considered armed
        assertFalse(DwellAlarms.isArmed(context, testGid))

        // Fresh arm in current process succeeds and creates valid attempt
        val freshAttempt = DwellAlarms.arm(context, testGid, 60)
        assertNotNull(freshAttempt)
        assertTrue(freshAttempt!!.token != attempt.token)
        assertEquals(AttemptPhase.ARMED, freshAttempt.phase)
    }

    @Test
    fun `token mismatch fails validateAttempt`() {
        val attempt = DwellAlarms.arm(context, testGid, 60)!!
        val wrongToken = attempt.token + 999L
        assertNull(DwellAlarms.validateAttempt(context, testGid, wrongToken))
    }

    @Test
    fun `unknown boot count fails closed`() {
        BootIdentity.testBootCount = BootIdentity.UNKNOWN_BOOT_COUNT
        assertNull(DwellAlarms.arm(context, testGid, 60))
        assertFalse(DwellAlarms.isArmed(context, testGid))
    }

    @Test
    fun `reboot resets AR monotonic barrier and accepts lower new postboot timestamp`() {
        val receiver = ActivityTransitionReceiver()

        BootIdentity.testBootCount = 1
        val preBootEvents = listOf(
            ActivityTransitionEvent(DetectedActivity.WALKING, ActivityTransition.ACTIVITY_TRANSITION_ENTER, 500_000_000_000L),
        )
        receiver.handleTransitions(context, preBootEvents, 500_000_000_000L)
        assertEquals(500_000_000_000L, ActivityState.lastEventElapsedRealtimeNanos(context))

        BootIdentity.testBootCount = 2
        ActivityState.clear(context)

        val postBootEvents = listOf(
            ActivityTransitionEvent(DetectedActivity.STILL, ActivityTransition.ACTIVITY_TRANSITION_ENTER, 10_000_000_000L),
        )
        receiver.handleTransitions(context, postBootEvents, 10_000_000_000L)

        val obs = ActivityState.getObservation(context, 10_000_000_000L)
        assertNotNull(obs)
        assertEquals(DetectedActivity.STILL, obs!!.type)
        assertEquals(10_000_000_000L, ActivityState.lastEventElapsedRealtimeNanos(context))
    }

    @Test
    fun `full visit lock next door sequence across confirmation checks`() {
        val storeA = MerchantOption("store_a", "Store A", "Dining", "Card 1", 3.0, lat = testLat, lng = testLng)
        val storeB = MerchantOption("store_b", "Store B", "Retail", "Card 2", 2.0, lat = testLat + 0.0006, lng = testLng)
        GeofenceMetadataStore(context).write(
            MerchantMeta(testGid, listOf(storeA, storeB), testLat, testLng, testRadius),
        )

        // 1. Initial post for Store A
        VisitLock.write(
            context,
            visitAt(testLat, testLng, "store_a", fence = testGid),
        )

        // 2. User moves to Store B: first check resolves Store B -> held back as SAME_VISIT
        ActivityState.set(
            context,
            DetectedActivity.STILL,
            ActivityTransition.ACTIVITY_TRANSITION_ENTER,
            SystemClock.elapsedRealtimeNanos() - 10_000_000_000L,
            System.currentTimeMillis(),
        )
        val attempt1 = DwellAlarms.arm(context, testGid, 60)!!
        SystemClock.sleep(60_000L)
        fakeLocationProvider.nextFix = mockLocation(lat = testLat + 0.0006, lng = testLng)

        val receiver = DwellCheckReceiver()
        receiver.receive(context, dwellIntent(attempt1.token), fakeLocationProvider)

        assertEquals(0, fakeNotificationPoster.postedMetas.size)
        val confirmationAttempt = DwellAlarms.getAttempt(context, testGid)
        assertNotNull(confirmationAttempt)
        assertTrue(confirmationAttempt!!.isNextDoor)

        // 3. Second check for Store B confirms arrival next door and posts!
        SystemClock.sleep(60_000L)
        fakeLocationProvider.nextFix = mockLocation(lat = testLat + 0.0006, lng = testLng)
        receiver.receive(context, dwellIntent(confirmationAttempt.token, nextDoor = true), fakeLocationProvider)

        assertEquals(1, fakeNotificationPoster.postedMetas.size)
        assertEquals("store_b", fakeNotificationPoster.postedMetas.first().primary.merchantId)
    }

    @Test
    fun `next door confirmation with different owner fence resolves to new owner fence`() {
        val storeA = MerchantOption("store_a", "Store A", "Dining", "Card 1", 3.0, lat = testLat, lng = testLng)
        val storeB = MerchantOption("store_b", "Store B", "Retail", "Card 2", 2.0, lat = testLat + 0.0006, lng = testLng)
        GeofenceMetadataStore(context).write(MerchantMeta(testGid, listOf(storeA), testLat, testLng, testRadius))
        GeofenceMetadataStore(context).write(MerchantMeta(otherGid, listOf(storeB), testLat + 0.0006, testLng, testRadius))

        VisitLock.write(
            context,
            visitAt(testLat, testLng, "store_a", fence = testGid),
        )

        ActivityState.set(
            context,
            DetectedActivity.STILL,
            ActivityTransition.ACTIVITY_TRANSITION_ENTER,
            SystemClock.elapsedRealtimeNanos() - 10_000_000_000L,
            System.currentTimeMillis(),
        )
        val attempt1 = DwellAlarms.arm(context, testGid, 60)!!
        SystemClock.sleep(60_000L)
        fakeLocationProvider.nextFix = mockLocation(lat = testLat + 0.0006, lng = testLng)

        val receiver = DwellCheckReceiver()
        receiver.receive(context, dwellIntent(attempt1.token), fakeLocationProvider)

        val confirmationAttempt = DwellAlarms.getAttempt(context, otherGid)
        assertNotNull(confirmationAttempt)
        assertTrue(confirmationAttempt!!.isNextDoor)

        SystemClock.sleep(60_000L)
        fakeLocationProvider.nextFix = mockLocation(lat = testLat + 0.0006, lng = testLng)
        val otherIntent = Intent(context, DwellCheckReceiver::class.java).apply {
            action = "com.appsoflife.swipewise.DWELL_CHECK:$otherGid"
            putExtra("token", confirmationAttempt.token)
            putExtra("recheck", false)
            putExtra("next_door", true)
        }
        receiver.receive(context, otherIntent, fakeLocationProvider)

        assertEquals(1, fakeNotificationPoster.postedMetas.size)
        assertEquals(otherGid, fakeNotificationPoster.postedMetas.first().geofenceId)
        assertEquals("store_b", fakeNotificationPoster.postedMetas.first().primary.merchantId)
    }

    @Test
    fun `next-door check without AR needs only the two real confirmation samples`() {
        val storeA = MerchantOption("store_a", "Store A", "Dining", "Card 1", 3.0, lat = testLat, lng = testLng)
        val storeB = MerchantOption("store_b", "Store B", "Retail", "Card 2", 2.0, lat = testLat + 0.0006, lng = testLng)
        GeofenceMetadataStore(context).write(
            MerchantMeta(testGid, listOf(storeA, storeB), testLat, testLng, testRadius),
        )

        VisitLock.write(
            context,
            visitAt(testLat, testLng, "store_a", fence = testGid),
        )

        // First sharp sample names the next-door shop; visit identity asks for confirmation.
        val attempt1 = DwellAlarms.arm(context, testGid, 60)!!
        SystemClock.sleep(60_000L)
        fakeLocationProvider.nextFix = mockLocation(lat = testLat + 0.0006, lng = testLng, accuracy = 12f)

        val receiver = DwellCheckReceiver()
        receiver.receive(context, dwellIntent(attempt1.token), fakeLocationProvider)

        val confirmationAttempt = DwellAlarms.getAttempt(context, testGid)
        assertNotNull(confirmationAttempt)
        assertTrue(confirmationAttempt!!.isNextDoor)
        assertTrue(fakeNotificationPoster.postedMetas.isEmpty())

        // A second independently timed sharp sample confirms the move, without two extra rechecks.
        SystemClock.sleep(60_000L)
        fakeLocationProvider.nextFix = mockLocation(lat = testLat + 0.0006, lng = testLng, accuracy = 12f)
        receiver.receive(context, dwellIntent(confirmationAttempt.token, nextDoor = true), fakeLocationProvider)

        assertEquals(1, fakeNotificationPoster.postedMetas.size)
        assertEquals(2, fakeLocationProvider.callCount)
        assertEquals("store_b", fakeNotificationPoster.postedMetas.first().primary.merchantId)
    }

    /**
     * 2026-12-21: after an alert at one big store, the owner drove to the store next door,
     * parked and walked in. The first sample named it from the lot; the confirmation, 15 s
     * later at the door, was 40 m on and came after the drive. Both were held back and the
     * store was spent. A sparse next door posts on the confirmation.
     */
    @Test
    fun `park and walk into the store next door posts on its confirmation`() {
        val storeA = MerchantOption("store_a", "Store A", "Retail", "Card 1", 3.0, lat = testLat, lng = testLng)
        val storeB = MerchantOption("store_b", "Store B", "Retail", "Card 2", 2.0, lat = testLat + 0.0006, lng = testLng)
        GeofenceMetadataStore(context).write(MerchantMeta(testGid, listOf(storeA, storeB), testLat, testLng, testRadius))
        VisitLock.write(context, visitAt(testLat, testLng, "store_a", fence = testGid))

        // Driving across the lot just before the first look.
        val attempt1 = DwellAlarms.arm(context, testGid, 10)!!
        SystemClock.sleep(8_000L)
        RecentMotionStore.observe(context, mockLocation(lat = testLat + 0.0003, speedMps = 9f).observation())
        SystemClock.sleep(2_000L)
        // Parked 40 m west of the store's door, walking.
        val lot = mockLocation(lat = testLat + 0.0006, lng = testLng - 0.00047, accuracy = 8f, speedMps = 1.2f)
        fakeLocationProvider.nextFix = lot
        DwellCheckReceiver().receive(context, dwellIntent(attempt1.token), fakeLocationProvider)
        assertTrue(fakeNotificationPoster.postedMetas.isEmpty())
        val confirmation = DwellAlarms.getAttempt(context, testGid)!!
        assertTrue(confirmation.confirmation)

        // At the door, 15 s later: no speed reported (indoor-ish fix).
        SystemClock.sleep(15_000L)
        fakeLocationProvider.nextFix = mockLocation(lat = testLat + 0.0006, accuracy = 12f)
        DwellCheckReceiver().receive(context, dwellIntent(confirmation.token, nextDoor = true), fakeLocationProvider)

        assertEquals("store_b", fakeNotificationPoster.postedMetas.single().primary.merchantId)
        assertEquals(ArrivalPolicy.MAX_FIX_AGE_MS, fakeLocationProvider.requestedMaxAges.last())
    }

    /** A next-door confirmation armed for store_b, its candidate sampled 15 s ago. */
    private fun armMovingConfirmation(dense: Boolean): DwellAttempt {
        val storeA = MerchantOption("store_a", "Store A", "Retail", "Card 1", 3.0, lat = testLat, lng = testLng)
        val storeB = MerchantOption("store_b", "Store B", "Retail", "Card 2", 2.0, lat = testLat + 0.0006, lng = testLng)
        GeofenceMetadataStore(context).write(MerchantMeta(testGid, listOf(storeA, storeB), testLat, testLng, testRadius,
            dense = dense))
        val first = mockLocation(lat = testLat + 0.0006, accuracy = 8f, speedMps = 0.5f).observation()
        VisitLock.write(context, visitAt(testLat, testLng, "store_a", fence = testGid)
            .copy(sightings = listOf(VisitLock.Sighting(listOf("store_b"), first))))
        return DwellAlarms.arm(context, testGid, 15, nextDoor = true, confirmation = true,
            sightingNanos = first.elapsedRealtimeNanos)!!
    }

    /** Fires [attempt] and its recheck with fixes at store_b still moving at 2.5 m/s. */
    private fun keepMoving(attempt: DwellAttempt) {
        SystemClock.sleep(15_000L)
        fakeLocationProvider.nextFix = mockLocation(lat = testLat + 0.0006, accuracy = 8f, speedMps = 2.5f)
        DwellCheckReceiver().receive(context, dwellIntent(attempt.token, nextDoor = true), fakeLocationProvider)
        val recheck = DwellAlarms.getAttempt(context, testGid)!!
        assertEquals(AttemptPhase.RECHECK_ARMED, recheck.phase)
        SystemClock.sleep(TimeUnit.NANOSECONDS.toMillis(recheck.scheduledDueElapsedNanos - SystemClock.elapsedRealtimeNanos()))
        fakeLocationProvider.nextFix = mockLocation(lat = testLat + 0.0006, accuracy = 8f, speedMps = 2.5f)
        DwellCheckReceiver().receive(context, dwellIntent(recheck.token, recheck = true, nextDoor = true), fakeLocationProvider)
        assertTrue(fakeNotificationPoster.postedMetas.isEmpty())
        assertNull(DwellAlarms.getAttempt(context, testGid))
    }

    /**
     * 2026-12-21: a store next door rejected only for motion stayed blocked for the visit, so the
     * user's later stop there never alerted. Motion says nothing about the store: nothing changes.
     */
    @Test
    fun `a next door confirmation still moving leaves the visit unchanged`() {
        for (dense in listOf(false, true)) {
            val attempt = armMovingConfirmation(dense)
            val visit = VisitLock.read(context)
            keepMoving(attempt)
            assertEquals("dense=$dense", visit, VisitLock.read(context))
        }
    }

    /** Arms a confirmation for store_b named 15 s ago from the lot, then fires it and its recheck. */
    private fun confirmWalking(atConfirmation: Float, atRecheck: Float?) {
        val attempt = armMovingConfirmation(dense = false)
        SystemClock.sleep(15_000L)
        fakeLocationProvider.nextFix = mockLocation(lat = testLat + 0.0006, accuracy = 8f, speedMps = atConfirmation)
        DwellCheckReceiver().receive(context, dwellIntent(attempt.token, nextDoor = true), fakeLocationProvider)
        assertTrue(fakeNotificationPoster.postedMetas.isEmpty())
        val recheck = DwellAlarms.getAttempt(context, testGid)!!
        assertEquals(AttemptPhase.RECHECK_ARMED, recheck.phase)
        SystemClock.sleep(TimeUnit.NANOSECONDS.toMillis(recheck.scheduledDueElapsedNanos - SystemClock.elapsedRealtimeNanos()))
        fakeLocationProvider.nextFix = mockLocation(lat = testLat + 0.0006, accuracy = 8f, speedMps = atRecheck)
        DwellCheckReceiver().receive(context, dwellIntent(recheck.token, recheck = true, nextDoor = true), fakeLocationProvider)
    }

    @Test
    fun `a walk-in still walking at its next door confirmation posts once it slows`() {
        confirmWalking(atConfirmation = 1.5f, atRecheck = 0.3f)
        assertEquals("store_b", fakeNotificationPoster.postedMetas.single().primary.merchantId)
    }

    @Test
    fun `a walk past the store next door does not post`() {
        confirmWalking(atConfirmation = 1.4f, atRecheck = 1.4f)
        assertTrue(fakeNotificationPoster.postedMetas.isEmpty())
        assertNull(DwellAlarms.getAttempt(context, testGid))
    }

    @Test
    fun `activity transitions batch WALKING to STILL arms next door but STILL to IN_VEHICLE does not`() {
        val nowNanos = SystemClock.elapsedRealtimeNanos()

        VisitLock.write(
            context,
            visitAt(testLat, testLng, "store_a", fence = testGid),
        )

        val receiver = ActivityTransitionReceiver()

        // Batch 1: WALKING -> STILL
        val events1 = listOf(
            ActivityTransitionEvent(DetectedActivity.WALKING, ActivityTransition.ACTIVITY_TRANSITION_ENTER, nowNanos - 20_000_000_000L),
            ActivityTransitionEvent(DetectedActivity.STILL, ActivityTransition.ACTIVITY_TRANSITION_ENTER, nowNanos - 10_000_000_000L),
        )
        receiver.handleTransitions(context, events1, nowNanos)
        assertTrue(DwellAlarms.isArmed(context, testGid))

        DwellAlarms.clearAll(context)

        // Batch 2: STILL -> IN_VEHICLE
        val events2 = listOf(
            ActivityTransitionEvent(DetectedActivity.STILL, ActivityTransition.ACTIVITY_TRANSITION_ENTER, nowNanos + 1_000_000_000L),
            ActivityTransitionEvent(DetectedActivity.IN_VEHICLE, ActivityTransition.ACTIVITY_TRANSITION_ENTER, nowNanos + 5_000_000_000L),
        )
        receiver.handleTransitions(context, events2, nowNanos + 10_000_000_000L)
        assertFalse(DwellAlarms.isArmed(context, testGid))
    }

    @Test
    fun `rejected checks write zero to visitlock resident prefs and real sqlite cooldown table`() {
        val attempt = DwellAlarms.arm(context, testGid, 60)!!
        SystemClock.sleep(60_000L)
        // Outside fix -> rejected
        fakeLocationProvider.nextFix = mockLocation(lat = testLat + 0.05)

        val receiver = DwellCheckReceiver()
        receiver.receive(context, dwellIntent(attempt.token), fakeLocationProvider)

        assertTrue(fakeNotificationPoster.postedMetas.isEmpty())
        assertNull(VisitLock.read(context))
        assertTrue(context.getSharedPreferences("swipewise_resident", Context.MODE_PRIVATE).all.isEmpty())

        val cooldown = CooldownStore(context)
        assertNull(cooldown.lastMerchantNotified("store_1"))
    }

    @Test
    fun `verified post writes cooldown and visitlock`() {
        ActivityState.set(
            context,
            DetectedActivity.STILL,
            ActivityTransition.ACTIVITY_TRANSITION_ENTER,
            SystemClock.elapsedRealtimeNanos() - 10_000_000_000L,
            System.currentTimeMillis(),
        )
        val attempt = DwellAlarms.arm(context, testGid, 60)!!
        SystemClock.sleep(60_000L)
        fakeLocationProvider.nextFix = mockLocation()

        val receiver = DwellCheckReceiver()
        receiver.receive(context, dwellIntent(attempt.token), fakeLocationProvider)

        assertEquals(1, fakeNotificationPoster.postedMetas.size)
        assertNotNull(VisitLock.read(context))

        val cooldown = CooldownStore(context)
        assertNotNull(cooldown.lastMerchantNotified("store_1"))
    }

    private fun verifiedCheck() {
        ActivityState.set(context, DetectedActivity.STILL, ActivityTransition.ACTIVITY_TRANSITION_ENTER,
            SystemClock.elapsedRealtimeNanos() - 10_000_000_000L, System.currentTimeMillis())
        val attempt = DwellAlarms.arm(context, testGid, 60)!!
        SystemClock.sleep(60_000L)
        fakeLocationProvider.nextFix = mockLocation()
        DwellCheckReceiver().receive(context, dwellIntent(attempt.token), fakeLocationProvider)
    }

    @Test
    fun `a merchant alerted within six hours is not alerted again until the cooldown ends`() {
        CooldownStore(context).markNotified(GeofenceMetadataStore(context).read(testGid)!!.options.first(),
            System.currentTimeMillis() - 5 * 3600_000L)
        verifiedCheck()
        assertTrue(fakeNotificationPoster.postedMetas.isEmpty())

        CooldownStore(context).markNotified(GeofenceMetadataStore(context).read(testGid)!!.options.first(),
            System.currentTimeMillis() - 7 * 3600_000L)
        verifiedCheck()
        assertEquals(1, fakeNotificationPoster.postedMetas.size)
    }

    @Test
    fun `a muted nearest store suppresses the alert instead of naming its unmuted neighbour`() {
        val store = GeofenceMetadataStore(context)
        val near = store.read(testGid)!!.options.first()
        store.write(store.read(testGid)!!.copy(options = listOf(near.copy(muted = true),
            near.copy(merchantId = "store_2", name = "Neighbour", lat = testLat + 0.00018))))
        verifiedCheck()
        assertTrue(fakeNotificationPoster.postedMetas.isEmpty())
    }

    @Test
    fun `picks mutes and cooldowns need no swipewise db`() {
        context.getDatabasePath("swipewise.db").delete()
        fun option(id: String, extra: Map<String, Any?> = emptyMap()) = MerchantOption.fromChannelMap(mapOf(
            "merchant_id" to id, "name" to id, "category" to "Dining", "best_card_name" to "Gold Card",
            "best_rate" to 4.0, "lat" to testLat, "lng" to testLng) + extra)
        val store = GeofenceMetadataStore(context)
        // Two pins at one address: the last pick, carried in the registration, goes first.
        store.write(store.read(testGid)!!.copy(options = listOf(option("store_1"),
            option("store_2", mapOf("picked_at" to 5L)), option("store_3", mapOf("muted" to true)))))
        verifiedCheck()

        val posted = fakeNotificationPoster.postedMetas.single()
        assertEquals(listOf("store_2", "store_1"), posted.options.map { it.merchantId })
        assertTrue(posted.usualFirst)
        assertNotNull(CooldownStore(context).lastMerchantNotified("store_2"))
        assertFalse(context.getDatabasePath("swipewise.db").exists())
    }

    @Test
    fun `known driving blocks uncertain advice when ENTER support predates the last movement`() {
        ActivityState.set(context, DetectedActivity.IN_VEHICLE, ActivityTransition.ACTIVITY_TRANSITION_ENTER,
            SystemClock.elapsedRealtimeNanos() - 10_000_000_000L, System.currentTimeMillis())
        val attempt = DwellAlarms.arm(context, testGid, 60, triggeringLocation = mockLocation())!!
        SystemClock.sleep(30_000L)
        RecentMotionStore.observe(context, mockLocation(speedMps = 6f).observation()) // moved on after ENTER
        SystemClock.sleep(30_000L)
        fakeLocationProvider.nextFix = null
        DwellCheckReceiver().receive(context, dwellIntent(attempt.token), fakeLocationProvider)
        assertTrue(fakeNotificationPoster.postedMetas.isEmpty())
    }

    // Policy 12: ENTER support newer than every movement outranks an IN_VEHICLE reading at an
    // ordinary store (parked, walked in, lost the sky).
    @Test
    fun `ENTER support newer than the last movement allows uncertain advice while IN_VEHICLE`() {
        ActivityState.set(context, DetectedActivity.IN_VEHICLE, ActivityTransition.ACTIVITY_TRANSITION_ENTER,
            SystemClock.elapsedRealtimeNanos() - 10_000_000_000L, System.currentTimeMillis())
        val attempt = DwellAlarms.arm(context, testGid, 60, triggeringLocation = mockLocation())!!
        SystemClock.sleep(60_000L)
        fakeLocationProvider.nextFix = null
        DwellCheckReceiver().receive(context, dwellIntent(attempt.token), fakeLocationProvider)
        assertTrue(fakeNotificationPoster.postedMetas.single().approximate)
    }

    @Test
    fun `ten second fence arms thirty second recheck and asks each check's max age at high accuracy`() {
        val options = listOf(
            MerchantOption(
                merchantId = "store_1",
                name = "Best Coffee",
                category = "Dining",
                bestCardName = "Gold Card",
                bestRate = 4.0,
                lat = testLat,
                lng = testLng,
            ),
        )
        val meta10s = MerchantMeta(
            geofenceId = testGid,
            options = options,
            lat = testLat,
            lng = testLng,
            radiusM = testRadius,
            dwellSeconds = 10,
        )
        GeofenceMetadataStore(context).write(meta10s)

        val initialAttempt = DwellAlarms.arm(context, testGid, dwellSeconds = 10)!!
        assertEquals(10_000_000_000L, initialAttempt.scheduledDueElapsedNanos - initialAttempt.createdAtElapsedNanos)

        SystemClock.sleep(10_000L)
        val receiver = DwellCheckReceiver()
        fakeLocationProvider.nextFix = mockLocation(speedMps = 2.5f)
        receiver.receive(context, dwellIntent(initialAttempt.token, recheck = false), fakeLocationProvider)

        assertEquals(Priority.PRIORITY_HIGH_ACCURACY, fakeLocationProvider.lastPriority)
        assertEquals(2_500L, fakeLocationProvider.lastDuration)
        assertEquals(ArrivalPolicy.MAX_IN_FENCE_FIX_AGE_MS, fakeLocationProvider.lastMaxUpdateAge)

        val recheckAttempt = DwellAlarms.getAttempt(context, testGid)
        assertNotNull(recheckAttempt)
        assertEquals(AttemptPhase.RECHECK_ARMED, recheckAttempt!!.phase)
        val nowNanos = SystemClock.elapsedRealtimeNanos()
        val recheckDelaySeconds = TimeUnit.NANOSECONDS.toSeconds(recheckAttempt.scheduledDueElapsedNanos - nowNanos)
        assertEquals(DwellCheckReceiver.SPARSE_RECHECK_SECONDS.toLong(), recheckDelaySeconds)

        SystemClock.sleep(DwellCheckReceiver.SPARSE_RECHECK_SECONDS * 1000L)
        fakeLocationProvider.nextFix = mockLocation()
        receiver.receive(context, dwellIntent(recheckAttempt.token, recheck = true), fakeLocationProvider)

        assertEquals(Priority.PRIORITY_HIGH_ACCURACY, fakeLocationProvider.lastPriority)
        assertEquals(ArrivalPolicy.MAX_FIX_AGE_MS, fakeLocationProvider.lastMaxUpdateAge)

        val otherMeta = MerchantMeta(
            geofenceId = otherGid,
            options = options,
            lat = testLat,
            lng = testLng,
            radiusM = testRadius,
            dwellSeconds = 10,
        )
        GeofenceMetadataStore(context).write(otherMeta)
        val nextDoorAttempt = DwellAlarms.arm(context, otherGid, dwellSeconds = 10, nextDoor = true)!!
        val requests = fakeLocationProvider.callCount
        SystemClock.sleep(10_000L)
        val nextDoorIntent = Intent(context, DwellCheckReceiver::class.java).apply {
            action = "com.appsoflife.swipewise.DWELL_CHECK:$otherGid"
            putExtra("token", nextDoorAttempt.token)
            putExtra("recheck", false)
            putExtra("next_door", true)
        }
        receiver.receive(context, nextDoorIntent, fakeLocationProvider)
        assertEquals(requests + 1, fakeLocationProvider.callCount)
        assertEquals(Priority.PRIORITY_HIGH_ACCURACY, fakeLocationProvider.lastPriority)
        // A next-door sample must be newer than the one that named the store: never a cached 120 s fix.
        assertEquals(ArrivalPolicy.MAX_FIX_AGE_MS, fakeLocationProvider.lastMaxUpdateAge)
    }

    @Test
    fun `next door recheck after a moving check uses the sparse recheck delay not the fence dwell`() {
        GeofenceMetadataStore(context).write(GeofenceMetadataStore(context).read(testGid)!!.copy(dwellSeconds = 300))
        val attempt = DwellAlarms.arm(context, testGid, 300, nextDoor = true)!!
        SystemClock.sleep(300_000L)
        fakeLocationProvider.nextFix = mockLocation(speedMps = 2.5f)
        val sent = SystemClock.elapsedRealtimeNanos()
        DwellCheckReceiver().receive(context, dwellIntent(attempt.token, nextDoor = true), fakeLocationProvider)

        val recheck = DwellAlarms.getAttempt(context, testGid)!!
        assertEquals(AttemptPhase.RECHECK_ARMED, recheck.phase)
        // A next-door confirmation must fit VisitLock's 150 s sample window.
        assertEquals(DwellCheckReceiver.SPARSE_RECHECK_SECONDS.toLong(),
            TimeUnit.NANOSECONDS.toSeconds(recheck.scheduledDueElapsedNanos - sent))
    }
}
