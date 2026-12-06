package com.appsoflife.swipewise

import android.content.Context
import android.content.Intent
import android.location.Location
import android.os.SystemClock
import com.google.android.gms.location.Geofence
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Synthetic R2 contract, not a replay of private field logs. Five intended RED
 * baseline regressions plus two indoor controls. Do not weaken/ignore the REDs.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WalkinReliabilityR2RegressionTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val store get() = GeofenceMetadataStore(context)
    private val location = FakeLocationProvider()
    private val notifications = FakeNotificationPoster()
    private val fence = "r2_synthetic"
    private val otherFence = "r2_other"
    private val lat = 40.0
    private val lng = -74.0

    @Before fun setUp() {
        // All source times are relative to this boot, never calendar fixtures.
        SystemClock.sleep(1_000_000L)
        BootIdentity.testBootCount = 1
        GeofencePlugin.accountEpoch = 1
        org.robolectric.Shadows.shadowOf(context as android.app.Application)
            .grantPermissions("android.permission.ACCESS_COARSE_LOCATION", "android.permission.ACCESS_FINE_LOCATION")
        DwellAlarms.clearAll(context)
        store.clear()
        ActivityState.clear(context)
        ArrivalDiagnostics.clear(context)
        resetArrivalPersistence(context)
        store.write(MerchantMeta(fence, listOf(
            MerchantOption("r2_shop", "Synthetic Shop", "Dining", "Synthetic Card", 3.0, lat = lat, lng = lng),
        ), lat, lng, 100f, dwellSeconds = 30))
        location.install()
        DwellCheckReceiver.notificationPoster = notifications
    }

    @After fun tearDown() {
        DwellAlarms.clearAll(context)
        BootIdentity.testBootCount = null
        location.uninstall()
        DwellCheckReceiver.notificationPoster = DefaultNotificationPoster
    }

    private fun fix(
        accuracy: Float = 12f,
        ageMillis: Long = 0,
        atLat: Double = lat,
        speed: Float? = null,
    ) = Location("synthetic").apply {
        latitude = atLat
        longitude = lng
        this.accuracy = accuracy
        elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos() - ageMillis * 1_000_000L
        if (speed != null) this.speed = speed
    }

    private fun transition(type: Int, source: Location?, gid: String = fence) =
        MerchantGeofenceReceiver().handleTransition(context, type, listOf(gid), source)

    private fun enter(source: Location?): DwellAttempt {
        transition(Geofence.GEOFENCE_TRANSITION_ENTER, source)
        return DwellAlarms.getAttempt(context, fence)!!.also {
            assertEquals(AttemptPhase.ARMED, it.phase)
        }
    }

    /// ENTER, then wait out the 30 s dwell so the check's fix is sampled after ENTER.
    private fun enterAndWaitDwell(source: Location?) = enter(source).also { SystemClock.sleep(30_000L) }

    private fun fire(attempt: DwellAttempt, source: Location?) {
        val waitNanos = attempt.scheduledDueElapsedNanos - SystemClock.elapsedRealtimeNanos()
        if (waitNanos > 0) SystemClock.sleep((waitNanos + 999_999L) / 1_000_000L)
        location.nextFix = source
        DwellCheckReceiver().onReceive(context, Intent(context, DwellCheckReceiver::class.java).apply {
            action = "com.appsoflife.swipewise.DWELL_CHECK:${attempt.geofenceId}"
            putExtra("token", attempt.token)
            putExtra("recheck", attempt.isRecheck)
            putExtra("next_door", attempt.isNextDoor)
        })
        location.settle()
    }

    @Test fun `coarse only ENTER followed by null cannot invent an arrival`() {
        val attempt = enter(fix(accuracy = 100f))
        fire(attempt, null)
        assertEquals(1, location.callCount)
        assertTrue("No credible support: coarse ENTER is not store evidence", notifications.postedMetas.isEmpty())
    }

    // Nov 22 Love's (entry 56 m, both checks 56 m) and Nov 19 ShopRite (entry 55 m,
    // then no fix) were real stops; Princeton 91 m and Planet Fitness 100 m were not.
    @Test fun `entry up to 75 m supports approximate advice after a coarse recheck`() {
        val attempt = enterAndWaitDwell(fix(accuracy = 56f))
        fire(attempt, fix(accuracy = 56f))
        val recheck = DwellAlarms.getAttempt(context, fence)!!
        assertTrue(recheck.isRecheck)
        fire(recheck, fix(accuracy = 56f))
        assertTrue("coarse evidence is never a location-confirmed alert", notifications.postedMetas.single().approximate)
    }

    @Test fun `entry up to 75 m supports approximate advice after no fix`() {
        fire(enter(fix(accuracy = 75f)), null)
        assertTrue(notifications.postedMetas.single().approximate)
    }

    @Test fun `entry over 75 m cannot support approximate advice`() {
        fire(enter(fix(accuracy = 76f)), null)
        assertTrue(notifications.postedMetas.isEmpty())
    }

    @Test fun `a 75 m re-ENTER cannot clear an uncertain EXIT quarantine`() {
        val attempt = enter(fix())
        SystemClock.sleep(4_000L)
        transition(Geofence.GEOFENCE_TRANSITION_EXIT, fix(accuracy = 100f))
        SystemClock.sleep(1L)
        transition(Geofence.GEOFENCE_TRANSITION_ENTER, fix(accuracy = 60f))
        assertTrue(DwellAlarms.getAttempt(context, fence)!!.quarantineNanos > 0L)
        assertEquals(attempt.token, DwellAlarms.getAttempt(context, fence)!!.token)
    }

    @Test fun `malformed entry coordinates cannot seed support or crash serialization`() {
        val malformed = fix().apply { latitude = Double.NaN }
        val attempt = enter(malformed)
        assertNull(attempt.entryObservation)
        assertNull(attempt.supportingObservation)
        fire(attempt, null)
        assertTrue(notifications.postedMetas.isEmpty())
    }

    @Test fun `motion initial followed by no fix cannot promote fallback`() {
        val attempt = enter(fix())
        SystemClock.sleep(30_000L)
        fire(attempt, fix(speed = 5f))
        val recheck = DwellAlarms.getAttempt(context, fence)!!
        assertEquals(AttemptPhase.RECHECK_ARMED, recheck.phase)
        assertEquals(attempt.token, recheck.token)
        assertTrue(notifications.postedMetas.isEmpty())
        fire(recheck, null)
        assertEquals(2, location.callCount)
        assertTrue("Losing the fix does not clear the observed motion", notifications.postedMetas.isEmpty())
        assertNull(DwellAlarms.getAttempt(context, fence))
    }

    @Test fun `coarse EXIT preserves first attempt identity and deadline`() {
        val attempt = enter(fix())
        SystemClock.sleep(4_000L)
        transition(Geofence.GEOFENCE_TRANSITION_EXIT, fix(accuracy = 100f))
        val surviving = DwellAlarms.getAttempt(context, fence)
        assertNotNull("Uncertain EXIT must quarantine rather than destroy first arrival", surviving)
        assertEquals(attempt.token, surviving!!.token)
        assertEquals(attempt.scheduledDueElapsedNanos, surviving.scheduledDueElapsedNanos)
        assertEquals(attempt.deadlineElapsedNanos, surviving.deadlineElapsedNanos)
        SystemClock.sleep(26_000L)
        fire(surviving, fix())
        assertEquals(1, notifications.postedMetas.size)
    }

    @Test fun `motion learned by another fence after arm vetoes isolated stop`() {
        // Null entry ensures there cannot accidentally be two independent stop samples.
        val attempt = enter(null)
        val other = store.read(fence)!!.copy(geofenceId = otherFence, options = listOf(
            MerchantOption("r2_other_shop", "Synthetic Other", "Dining", "Other Card", 2.0,
                lat = lat + 0.001, lng = lng),
        ), lat = lat + 0.001)
        store.write(other)
        SystemClock.sleep(20_000L)
        transition(Geofence.GEOFENCE_TRANSITION_ENTER, fix(atLat = lat + 0.001, speed = 5f), otherFence)
        assertNotNull(DwellAlarms.getAttempt(context, otherFence))
        SystemClock.sleep(10_000L)
        fire(attempt, fix(speed = 0f))
        assertEquals(1, location.callCount)
        assertTrue("Other-fence motion occurred during this live attempt", notifications.postedMetas.isEmpty())
        assertEquals(AttemptPhase.RECHECK_ARMED, DwellAlarms.getAttempt(context, fence)!!.phase)
    }

    @Test fun `next door repeated identity without independent stability cannot post`() {
        val neighbourLat = lat + 0.0006
        store.write(store.read(fence)!!.copy(options = listOf(
            store.read(fence)!!.primary,
            MerchantOption("r2_neighbour", "Synthetic Neighbour", "Retail", "Other Card", 2.0,
                lat = neighbourLat, lng = lng),
        )))
        VisitLock.write(context, VisitLock.Visit(lat, lng, System.currentTimeMillis(), fence,
            listOf("r2_shop")))
        val attempt = enter(null)
        SystemClock.sleep(30_000L)
        // 30 m accuracy resolves identity but exceeds the 25 m stability bound.
        fire(attempt, fix(atLat = neighbourLat, accuracy = 30f))
        assertTrue(notifications.postedMetas.isEmpty())
        val confirmation = DwellAlarms.getAttempt(context, fence)!!
        assertTrue(confirmation.confirmation)
        assertTrue(confirmation.isNextDoor)
        SystemClock.sleep(30_000L)
        fire(confirmation, fix(atLat = neighbourLat, accuracy = 30f))
        assertEquals(2, location.callCount)
        assertTrue("Two identity matches are not independent stop evidence", notifications.postedMetas.isEmpty())
        assertEquals(listOf("r2_shop"), VisitLock.read(context)!!.merchantIds)
    }

    @Test fun `credible entry indoor null retains approximate advice`() {
        val attempt = enter(fix(ageMillis = 25_000L))
        fire(attempt, null)
        assertEquals(1, location.callCount)
        assertEquals("r2_shop", notifications.postedMetas.single().primary.merchantId)
        assertTrue(notifications.postedMetas.single().approximate)
    }

    @Test fun `minute old compatible indoor fix remains a normal positive`() {
        val attempt = enter(null)
        SystemClock.sleep(70_000L) // late alarm: the minute-old fix is still newer than ENTER
        fire(attempt, fix(ageMillis = 60_000L))
        assertEquals(1, location.callCount)
        assertEquals("r2_shop", notifications.postedMetas.single().primary.merchantId)
        assertFalse(notifications.postedMetas.single().approximate)
    }

    // Precise alerts need a fix newer than ENTER; an older cached one is uncertain advice.
    @Test fun `minute old fix from before ENTER gives uncertain advice, not a precise alert`() {
        val attempt = enter(fix(ageMillis = 25_000L))
        fire(attempt, fix(ageMillis = 60_000L))
        assertEquals("r2_shop", notifications.postedMetas.single().primary.merchantId)
        assertTrue(notifications.postedMetas.single().approximate)
    }

    @Test fun `minute old fix from before ENTER without support posts nothing`() {
        val attempt = enter(null)
        fire(attempt, fix(ageMillis = 60_000L))
        assertTrue(notifications.postedMetas.isEmpty())
    }

    @Test fun `twenty second old fix taken after ENTER is still a precise alert`() {
        val attempt = enterAndWaitDwell(null)
        fire(attempt, fix(ageMillis = 20_000L))
        assertFalse(notifications.postedMetas.single().approximate)
    }

    // Nov 29 field visit: the balanced request returned the 15-60 s old ENTER fix,
    // which predates ENTER, so the check waits for a new sample and decides on that.
    @Test fun `pre-ENTER cached fix asks for a fresh fix and a fresh in-fence fix is a precise alert`() {
        var postedAtMs = -1L
        DwellCheckReceiver.notificationPoster = object : NotificationPoster {
            override fun postDwell(context: Context, meta: MerchantMeta, sampleElapsedMillis: Long): Boolean {
                postedAtMs = SystemClock.elapsedRealtime()
                return notifications.postDwell(context, meta, sampleElapsedMillis)
            }
        }
        val entryFix = fix(ageMillis = 5_000L)
        val enteredAtMs = SystemClock.elapsedRealtime()
        val attempt = enter(entryFix)
        location.highAccuracyFix = { fix() }
        fire(attempt, Location(entryFix))
        assertEquals(1, location.callCount)
        assertEquals(com.google.android.gms.location.Priority.PRIORITY_HIGH_ACCURACY, location.lastPriority)
        assertEquals(0L, location.lastUpdatesRequest!!.maxUpdateAgeMillis)
        assertEquals("r2_shop", notifications.postedMetas.single().primary.merchantId)
        assertFalse(notifications.postedMetas.single().approximate)
        assertTrue("posted within dwell + one fix budget", postedAtMs - enteredAtMs <= 30_000L + ArrivalPolicy.FIX_BUDGET_MS)
    }

    @Test fun `pre-ENTER cached fix then a fresh fix outside the fence posts nothing`() {
        val entryFix = fix(ageMillis = 5_000L)
        val attempt = enter(entryFix)
        location.highAccuracyFix = { fix(atLat = lat + 0.003) }
        fire(attempt, Location(entryFix))
        assertEquals(1, location.callCount)
        assertTrue(notifications.postedMetas.isEmpty())
        assertNull(DwellAlarms.getAttempt(context, fence))
    }

    @Test fun `pre-ENTER cached fix and no fresh fix within the budget falls back to uncertain advice`() {
        val entryFix = fix(ageMillis = 5_000L)
        val attempt = enter(entryFix)
        location.highAccuracyFix = { null }
        fire(attempt, Location(entryFix))
        assertEquals(1, location.callCount)
        assertEquals("r2_shop", notifications.postedMetas.single().primary.merchantId)
        assertTrue(notifications.postedMetas.single().approximate)
    }

    @Test fun `a fresh request returning a fix from before ENTER cannot verify`() {
        store.write(store.read(fence)!!.copy(dwellSeconds = 10))
        val cached = fix(ageMillis = 20_000L) // 30 s old at the 10 s check
        val beforeEntry = fix(ageMillis = 2_000L) // 12 s old at the check: fresh by age, but pre-ENTER
        val attempt = enter(fix(ageMillis = 5_000L))
        location.highAccuracyFix = { Location(beforeEntry) }
        fire(attempt, cached)
        assertEquals(1, location.callCount)
        assertTrue(notifications.postedMetas.single().approximate)
    }

    // Play build 45: the balanced first-check request found no new sample within its
    // 8 s budget in 25 of 67 acquisitions, downgrading alerts to uncertain advice.
    @Test fun `sparse first check asks for a new high accuracy sample within one budget`() {
        val attempt = enterAndWaitDwell(null)
        fire(attempt, fix())
        assertEquals(1, location.callCount)
        assertEquals(com.google.android.gms.location.Priority.PRIORITY_HIGH_ACCURACY, location.lastPriority)
        assertEquals(2_500L, location.lastDuration)
        assertEquals(ArrivalPolicy.MAX_IN_FENCE_FIX_AGE_MS, location.lastMaxUpdateAge)
        assertFalse(notifications.postedMetas.single().approximate)
    }

    // A high-accuracy request may still hand back a cached fix at once. At the 15 s wait the
    // fix taken at ENTER is exactly 15 s old (fresh by age) but proves nothing after ENTER.
    @Test fun `at the 15 s wait a cached fix taken at ENTER cannot verify`() {
        store.write(store.read(fence)!!.copy(dwellSeconds = 15))
        val entryFix = fix()
        val attempt = enter(Location(entryFix))
        location.highAccuracyFix = { null }
        fire(attempt, Location(entryFix))
        assertEquals("asked for a sample newer than ENTER", 0L, location.lastUpdatesRequest!!.maxUpdateAgeMillis)
        assertTrue(notifications.postedMetas.single().approximate)
    }

    // Drive-by: the cached in-fence fix from before ENTER alone never yields a precise alert.
    @Test fun `drive-by pre-ENTER in-fence fix with a moving fresh fix never alerts`() {
        val entryFix = fix(ageMillis = 5_000L)
        val attempt = enter(entryFix)
        location.highAccuracyFix = { fix(atLat = lat + 0.0005, speed = 15f) }
        fire(attempt, Location(entryFix))
        assertTrue(notifications.postedMetas.isEmpty())
        val recheck = DwellAlarms.getAttempt(context, fence)!!
        assertEquals(AttemptPhase.RECHECK_ARMED, recheck.phase)
        location.highAccuracyFix = { fix(atLat = lat + 0.004, speed = 15f) }
        fire(recheck, null)
        assertTrue(notifications.postedMetas.isEmpty())
        assertNull(DwellAlarms.getAttempt(context, fence))
    }

    @Test fun `default acquisition cannot verify stale sparse recheck when the budget ends`() {
        val attempt = enter(null)
        val fetching = DwellAlarms.updatePhase(context, fence, attempt.token, AttemptPhase.FETCHING_INITIAL)!!
        val recheck = DwellAlarms.armRecheck(context, fence, 30, fetching, null)!!
        val oldCurrent = FreshLocationAcquisition.requestCurrent
        val oldUpdates = FreshLocationAcquisition.requestUpdates
        val oldRemove = FreshLocationAcquisition.removeUpdates
        var callback: com.google.android.gms.location.LocationCallback? = null
        try {
            FreshLocationAcquisition.requestCurrent = { _, _, _ ->
                com.google.android.gms.tasks.Tasks.forResult(fix(ageMillis = 60_000))
            }
            FreshLocationAcquisition.requestUpdates = { _, _, cb ->
                callback = cb
                com.google.android.gms.tasks.Tasks.forResult(null)
            }
            FreshLocationAcquisition.removeUpdates = { _, _ -> }
            fire(recheck, null)
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            repeat(2) {
                callback!!.onLocationResult(com.google.android.gms.location.LocationResult.create(
                    listOf(fix(ageMillis = 60_000 - it.toLong())),
                ))
            }
            org.robolectric.shadows.ShadowLooper.idleMainLooper(ArrivalPolicy.FIX_BUDGET_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
            assertTrue("Rejected retained quality cannot become a verified fix", notifications.postedMetas.isEmpty())
            assertNull(DwellAlarms.getAttempt(context, fence))
        } finally {
            FreshLocationAcquisition.requestCurrent = oldCurrent
            FreshLocationAcquisition.requestUpdates = oldUpdates
            FreshLocationAcquisition.removeUpdates = oldRemove
        }
    }

    private fun retainedStaleRecheck(atLat: Double, speed: Float?, coarseUpdates: Boolean = false,
        coarseFirst: Boolean = false): List<MerchantMeta> {
        // The retained sample is newer than the 30 s old ENTER support but sampled before ENTER, so
        // the sparse recheck (which may reach 120 s back since 1.0.38) still refuses it.
        val attempt = enter(fix(ageMillis = 30_000L))
        val retained = { fix(atLat = atLat, speed = speed).apply { elapsedRealtimeNanos = attempt.entryReceiptNanos - 10_000_000_000L } }
        SystemClock.sleep(30_000L)
        fire(attempt, fix(accuracy = 100f))
        val recheck = DwellAlarms.getAttempt(context, fence)!!
        val oldCurrent = FreshLocationAcquisition.requestCurrent
        val oldUpdates = FreshLocationAcquisition.requestUpdates
        val oldRemove = FreshLocationAcquisition.removeUpdates
        var callback: com.google.android.gms.location.LocationCallback? = null
        try {
            FreshLocationAcquisition.requestCurrent = { _, _, _ ->
                com.google.android.gms.tasks.Tasks.forResult(if (coarseFirst) fix(accuracy = 100f) else retained())
            }
            FreshLocationAcquisition.requestUpdates = { _, _, cb ->
                callback = cb
                com.google.android.gms.tasks.Tasks.forResult(null)
            }
            FreshLocationAcquisition.removeUpdates = { _, _ -> }
            fire(recheck, null)
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            repeat(2) {
                SystemClock.sleep(1L)
                callback!!.onLocationResult(com.google.android.gms.location.LocationResult.create(
                    listOf(if (coarseUpdates) fix(accuracy = 100f) else retained()),
                ))
            }
            org.robolectric.shadows.ShadowLooper.idleMainLooper(ArrivalPolicy.FIX_BUDGET_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
            return notifications.postedMetas.toList()
        } finally {
            FreshLocationAcquisition.requestCurrent = oldCurrent
            FreshLocationAcquisition.requestUpdates = oldUpdates
            FreshLocationAcquisition.removeUpdates = oldRemove
        }
    }

    @Test fun `newer stale outside sample cannot be masked by supported entry fallback`() {
        assertTrue(retainedStaleRecheck(lat + 0.003, null).isEmpty())
    }

    @Test fun `newer stale moving sample cannot be masked by supported entry fallback`() {
        assertTrue(retainedStaleRecheck(lat, 5f).isEmpty())
    }

    @Test fun `noncontradictory stale sample retains supported indoor fallback`() {
        assertTrue(retainedStaleRecheck(lat, 0f).single().approximate)
    }

    @Test fun `coarse updates cannot erase a retained precise outside contradiction`() {
        assertTrue(retainedStaleRecheck(lat + 0.003, null, coarseUpdates = true).isEmpty())
    }

    @Test fun `coarse updates cannot erase a retained precise moving contradiction`() {
        assertTrue(retainedStaleRecheck(lat, 5f, coarseUpdates = true).isEmpty())
    }

    @Test fun `coarse updates after a noncontradictory stale sample retain indoor fallback`() {
        assertTrue(retainedStaleRecheck(lat, 0f, coarseUpdates = true).single().approximate)
    }

    @Test fun `older precise outside update survives a newer coarse current result`() {
        assertTrue(retainedStaleRecheck(lat + 0.003, null, coarseFirst = true).isEmpty())
    }

    @Test fun `older precise moving update survives a newer coarse current result`() {
        assertTrue(retainedStaleRecheck(lat, 5f, coarseFirst = true).isEmpty())
    }

    @Test fun `retained contradiction is bounded ordered and never shared as global motion`() {
        val attempt = enter(fix())
        SystemClock.sleep(30_000L)
        val now = SystemClock.elapsedRealtimeNanos()
        val meta = store.read(fence)!!
        val old = fix(ageMillis = 40_000L, speed = 5f).observation()
        val moving = fix(ageMillis = 20_000L, speed = 5f).observation()
        assertNull(ArrivalEvidence.retainedContradiction(meta, attempt, old, now))
        assertEquals(DwellOutcome.MOVING_RECHECK, ArrivalEvidence.retainedContradiction(meta, attempt, moving, now))
        assertNull(ArrivalEvidence.retainedContradiction(meta, attempt, moving.copy(accuracyM = 51f), now))
        assertNull(ArrivalEvidence.retainedContradiction(meta, attempt, moving.copy(elapsedRealtimeNanos = now + 1), now))
        assertNull(ArrivalEvidence.retainedContradiction(meta, attempt, moving.copy(elapsedRealtimeNanos = now - 121_000_000_000L), now))
        assertEquals(0L, RecentMotionStore.latest(context))
    }

    @Test fun `retained prearm motion newer than older entry support contradicts fallback`() {
        val attempt = enter(fix(ageMillis = 45_000L))
        val now = SystemClock.elapsedRealtimeNanos()
        val newer = fix(ageMillis = 20_000L, speed = 5f).observation()
        assertEquals(DwellOutcome.MOVING_RECHECK,
            ArrivalEvidence.retainedContradiction(store.read(fence)!!, attempt, newer, now))
        assertEquals(0L, RecentMotionStore.latest(context))
    }

    @Test fun `departure must be newer than the accepted anchor`() {
        val anchor = fix()
        VisitLock.write(context, VisitLock.Visit(
            lat, lng, System.currentTimeMillis(), fence,
            listOf("r2_shop"),
            anchorObservation = anchor.observation(),
        ))
        val oldOutside = fix(atLat = lat + 0.01, ageMillis = 60_000)
        VisitLock.observeDeparture(context, oldOutside)
        assertFalse("A cached pre-anchor sample is not a departure", VisitLock.read(context)!!.departed)
        SystemClock.sleep(1L)
        VisitLock.observeDeparture(context, fix(atLat = lat + 0.01))
        assertTrue("A genuinely newer departure still resets the visit", VisitLock.read(context)!!.departed)
    }

    @Test fun `independent stopped next door samples survive confirmation token and post once`() {
        val neighbourLat = lat + 0.0006
        store.write(store.read(fence)!!.copy(options = listOf(
            store.read(fence)!!.primary,
            MerchantOption("r2_neighbour", "Synthetic Neighbour", "Retail", "Other Card", 2.0,
                lat = neighbourLat, lng = lng),
        )))
        VisitLock.write(context, VisitLock.Visit(lat, lng, System.currentTimeMillis(), fence,
            listOf("r2_shop")))
        val initial = enterAndWaitDwell(null)
        fire(initial, fix(atLat = neighbourLat, accuracy = 10f))
        val candidate = VisitLock.read(context)!!
        assertEquals("r2_neighbour", candidate.nextDoorCandidateId)
        assertNotNull(candidate.candidateObservation)
        val confirmation = DwellAlarms.getAttempt(context, fence)!!
        assertNotEquals(initial.token, confirmation.token)
        SystemClock.sleep(60_000L)
        fire(confirmation, fix(atLat = neighbourLat, accuracy = 10f))
        assertEquals("r2_neighbour", notifications.postedMetas.single().primary.merchantId)
        assertNull(DwellAlarms.getAttempt(context, fence))
    }

    // An unstable candidate is not evidence of absence: it is cleared, not spent (1.0.33).
    @Test fun `unstable next door confirmation is cleared not spent across a repeated enter`() {
        val neighbourLat = lat + 0.0006
        store.write(store.read(fence)!!.copy(options = listOf(
            store.read(fence)!!.primary,
            MerchantOption("r2_neighbour", "Synthetic Neighbour", "Retail", "Other Card", 2.0,
                lat = neighbourLat, lng = lng),
        )))
        VisitLock.write(context, VisitLock.Visit(lat, lng, System.currentTimeMillis(), fence,
            listOf("r2_shop")))
        fire(enterAndWaitDwell(null), fix(atLat = neighbourLat, accuracy = 30f))
        val confirmation = DwellAlarms.getAttempt(context, fence)!!
        fire(confirmation, fix(atLat = neighbourLat, accuracy = 30f))
        val recheck = DwellAlarms.getAttempt(context, fence)!!
        assertTrue(recheck.isRecheck)
        fire(recheck, fix(atLat = neighbourLat, accuracy = 30f))
        val visit = VisitLock.read(context)!!
        assertFalse("r2_neighbour" in visit.consumedCandidates)
        assertNull(visit.nextDoorCandidateId)
        fire(enterAndWaitDwell(null), fix(atLat = neighbourLat, accuracy = 10f))
        assertTrue("a sharp return names it again and needs a new confirmation", DwellAlarms.getAttempt(context, fence)!!.confirmation)
        assertTrue(notifications.postedMetas.isEmpty())
    }

    @Test fun `uncertain exit during held fetch requires post boundary evidence and one recheck`() {
        val attempt = enter(fix())
        SystemClock.sleep(30_000L)
        val beforeExit = fix()
        location.holdCallback = true
        fire(attempt, null)
        SystemClock.sleep(1L)
        transition(Geofence.GEOFENCE_TRANSITION_EXIT, fix(accuracy = 100f))
        val quarantined = DwellAlarms.getAttempt(context, fence)!!
        assertEquals(attempt.token, quarantined.token)
        assertEquals(attempt.deadlineElapsedNanos, quarantined.deadlineElapsedNanos)
        location.heldSuccessCallback!!.invoke(beforeExit)
        assertTrue(notifications.postedMetas.isEmpty())
        val recheck = DwellAlarms.getAttempt(context, fence)!!
        assertTrue(recheck.isRecheck)
        assertEquals(attempt.token, recheck.token)
        location.holdCallback = false
        fire(recheck, null)
        assertNull(DwellAlarms.getAttempt(context, fence))
        assertTrue(notifications.postedMetas.isEmpty())
    }

    @Test fun `sharp reentry during held fetch cannot make older callback post`() {
        val attempt = enter(fix())
        SystemClock.sleep(30_000L)
        val beforeExit = fix()
        location.holdCallback = true
        fire(attempt, null)
        SystemClock.sleep(1L)
        transition(Geofence.GEOFENCE_TRANSITION_EXIT, fix(accuracy = 100f))
        SystemClock.sleep(1L)
        transition(Geofence.GEOFENCE_TRANSITION_ENTER, fix())
        assertEquals(0L, DwellAlarms.getAttempt(context, fence)!!.quarantineNanos)
        location.heldSuccessCallback!!.invoke(beforeExit)
        assertTrue(notifications.postedMetas.isEmpty())
        assertEquals(AttemptPhase.RECHECK_ARMED, DwellAlarms.getAttempt(context, fence)!!.phase)
    }

    @Test fun `reliable exit cancels held consumer immediately and late callback cannot post`() {
        val attempt = enter(fix())
        SystemClock.sleep(30_000L)
        location.holdCallback = true
        fire(attempt, null)
        transition(Geofence.GEOFENCE_TRANSITION_EXIT, fix(atLat = lat + 0.002))
        assertNull(DwellAlarms.getAttempt(context, fence))
        // Consumer cancellation reaches the shared upstream SDK token on the main looper.
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
        assertTrue(location.lastCancellationToken!!.isCancellationRequested)
        location.heldSuccessCallback!!.invoke(fix())
        assertTrue(notifications.postedMetas.isEmpty())
    }

    @Test fun `delayed older reliable exit does not cancel a newer reentry`() {
        val attempt = enter(fix())
        SystemClock.sleep(2_000L)
        transition(Geofence.GEOFENCE_TRANSITION_EXIT, fix(accuracy = 100f))
        SystemClock.sleep(2_000L)
        transition(Geofence.GEOFENCE_TRANSITION_ENTER, fix())
        val newer = DwellAlarms.getAttempt(context, fence)!!
        assertEquals(0L, newer.quarantineNanos)
        transition(Geofence.GEOFENCE_TRANSITION_EXIT, fix(ageMillis = 3_000L, atLat = lat + 0.002))
        val surviving = DwellAlarms.getAttempt(context, fence)!!
        assertEquals(attempt.token, surviving.token)
        assertEquals(0L, surviving.quarantineNanos)
    }

    @Test fun `a coarse EXIT sampled before the entry fix does not quarantine it`() {
        // A 100 m entry gives no support, so only the entry observation orders it.
        val attempt = enter(fix(accuracy = 100f))
        assertNull(attempt.supportingObservation)
        assertNotNull(attempt.entryObservation)
        SystemClock.sleep(2_000L)
        transition(Geofence.GEOFENCE_TRANSITION_EXIT, fix(accuracy = 100f, ageMillis = 3_000L))
        assertEquals("delivered late, sampled before ENTER", 0L, DwellAlarms.getAttempt(context, fence)!!.quarantineNanos)

        transition(Geofence.GEOFENCE_TRANSITION_EXIT, fix(accuracy = 100f))
        assertTrue("a newer coarse EXIT still quarantines", DwellAlarms.getAttempt(context, fence)!!.quarantineNanos > 0L)
    }

    @Test fun `a coarse EXIT without a location still quarantines`() {
        enter(fix(accuracy = 100f))
        SystemClock.sleep(2_000L)
        transition(Geofence.GEOFENCE_TRANSITION_EXIT, null)
        assertTrue(DwellAlarms.getAttempt(context, fence)!!.quarantineNanos > 0L)
    }

    @Test fun `entry support age and post age boundaries are enforced`() {
        for (age in listOf(15_000L, 25_000L, 45_000L, 60_000L, 60_001L)) {
            DwellAlarms.clearAll(context)
            context.getSharedPreferences("swipewise_visit_lock", Context.MODE_PRIVATE).edit().clear().commit()
            CooldownStore.clear(context)
            notifications.postedMetas.clear()
            val attempt = enter(fix(ageMillis = age))
            fire(attempt, null)
            assertEquals("entry age $age", if (age <= 60_000L) 1 else 0, notifications.postedMetas.size)
        }
        for (extraDelay in listOf(0L, 1L)) {
            DwellAlarms.clearAll(context)
            context.getSharedPreferences("swipewise_visit_lock", Context.MODE_PRIVATE).edit().clear().commit()
            CooldownStore.clear(context)
            notifications.postedMetas.clear()
            store.write(store.read(fence)!!.copy(dwellSeconds = 60))
            // A missing fix is decided when the 8 s acquisition budget ends: 120 s of support age then.
            val attempt = enter(fix(ageMillis = 60_000L - ArrivalPolicy.FIX_BUDGET_MS))
            SystemClock.sleep(60_000L + extraDelay)
            fire(attempt, null)
            assertEquals("post age", if (extraDelay == 0L) 1 else 0, notifications.postedMetas.size)
        }
    }

    @Test fun `postmotion walking then still and later compatible low speed fix can recover`() {
        val attempt = enter(null)
        SystemClock.sleep(10_000L)
        RecentMotionStore.observe(context, fix(speed = 5f).observation())
        SystemClock.sleep(1_000L)
        ActivityState.set(context, com.google.android.gms.location.DetectedActivity.WALKING,
            com.google.android.gms.location.ActivityTransition.ACTIVITY_TRANSITION_ENTER,
            SystemClock.elapsedRealtimeNanos(), System.currentTimeMillis())
        SystemClock.sleep(1_000L)
        ActivityState.set(context, com.google.android.gms.location.DetectedActivity.STILL,
            com.google.android.gms.location.ActivityTransition.ACTIVITY_TRANSITION_ENTER,
            SystemClock.elapsedRealtimeNanos(), System.currentTimeMillis())
        SystemClock.sleep(18_000L)
        fire(attempt, fix(speed = 0f))
        assertEquals("r2_shop", notifications.postedMetas.single().primary.merchantId)
    }

    @Test fun `two independently stable postmotion samples recover on existing recheck`() {
        val attempt = enter(null)
        SystemClock.sleep(10_000L)
        RecentMotionStore.observe(context, fix(speed = 4f).observation())
        SystemClock.sleep(20_000L)
        fire(attempt, fix(speed = 0f))
        assertTrue(notifications.postedMetas.isEmpty())
        val recheck = DwellAlarms.getAttempt(context, fence)!!
        assertEquals(attempt.token, recheck.token)
        SystemClock.sleep(60_000L)
        fire(recheck, fix(speed = 0f))
        assertEquals("r2_shop", notifications.postedMetas.single().primary.merchantId)
    }

    @Test fun `reliable candidate exit and genuinely newer reentry reset only spent candidate`() {
        val now = SystemClock.elapsedRealtimeNanos()
        VisitLock.write(context, VisitLock.Visit(lat, lng,
            System.currentTimeMillis() - VisitLock.WINDOW_MS - VisitLock.LINGER_MS - 1, fence,
            listOf("anchor"), consumedCandidates = setOf("r2_shop", "other"),
            consumedAtNanos = mapOf("r2_shop" to now - 1_000_000L, "other" to now - 1_000_000L)))
        transition(Geofence.GEOFENCE_TRANSITION_EXIT, fix(atLat = lat + 0.0013))
        assertTrue("r2_shop" in VisitLock.read(context)!!.consumedCandidates)
        SystemClock.sleep(1L)
        transition(Geofence.GEOFENCE_TRANSITION_ENTER, fix())
        assertEquals(setOf("other"), VisitLock.read(context)!!.consumedCandidates)
    }

    @Test fun `unresolvable confirmation consumes its original candidate`() {
        val neighbor = lat + 0.0006
        store.write(store.read(fence)!!.copy(options = listOf(store.read(fence)!!.primary,
            MerchantOption("neighbor", "Neighbor", "Retail", "Card", 2.0, lat = neighbor, lng = lng))))
        VisitLock.write(context, VisitLock.Visit(lat, lng, System.currentTimeMillis(), fence, listOf("r2_shop")))
        fire(enterAndWaitDwell(null), fix(atLat = neighbor))
        val confirmation = DwellAlarms.getAttempt(context, fence)!!
        SystemClock.sleep(30_000L)
        fire(confirmation, fix(atLat = lat - 0.0015))
        assertNull(DwellAlarms.getAttempt(context, fence))
        assertTrue("neighbor" in VisitLock.read(context)!!.consumedCandidates)
    }

    @Test fun `stale confirmation consumes owned candidate without consuming replacement`() {
        val neighbor = lat + 0.0006
        store.write(store.read(fence)!!.copy(options = listOf(store.read(fence)!!.primary,
            MerchantOption("neighbor", "Neighbor", "Retail", "Card", 2.0, lat = neighbor, lng = lng))))
        VisitLock.write(context, VisitLock.Visit(lat, lng, System.currentTimeMillis(), fence, listOf("r2_shop")))
        fire(enterAndWaitDwell(null), fix(atLat = neighbor))
        val confirmation = DwellAlarms.getAttempt(context, fence)!!
        val visit = VisitLock.read(context)!!
        VisitLock.write(context, visit.copy(nextDoorCandidateId = "replacement",
            candidateSampleNanos = visit.candidateSampleNanos + 1))
        SystemClock.sleep(30_000L)
        fire(confirmation, fix(atLat = lat - 0.0015))
        val after = VisitLock.read(context)!!
        assertTrue("neighbor" in after.consumedCandidates)
        assertFalse("replacement" in after.consumedCandidates)
        assertEquals("replacement", after.nextDoorCandidateId)
    }

    @Test fun `old confirmation cannot consume a different anchor created in same millisecond`() {
        val neighbor = lat + 0.0006
        store.write(store.read(fence)!!.copy(options = listOf(store.read(fence)!!.primary,
            MerchantOption("neighbor", "Neighbor", "Retail", "Card", 2.0, lat = neighbor, lng = lng))))
        VisitLock.write(context, VisitLock.Visit(lat, lng, System.currentTimeMillis(), fence, listOf("r2_shop")))
        fire(enterAndWaitDwell(null), fix(atLat = neighbor))
        val confirmation = DwellAlarms.getAttempt(context, fence)!!
        val old = VisitLock.read(context)!!
        // A new anchor posted in the same millisecond, carrying the old candidate's fields.
        VisitLock.write(context, VisitLock.Visit(lat, lng, old.atMillis, fence, listOf("new_anchor"),
            createdAtMillis = old.createdAtMillis, nextDoorCandidateId = old.nextDoorCandidateId,
            candidateSampleNanos = old.candidateSampleNanos))
        DwellAlarms.reject(context, fence, confirmation.token)
        assertFalse("neighbor" in VisitLock.read(context)!!.consumedCandidates)
    }

    @Test fun `spent candidate holds the visit through its linger`() {
        val now = System.currentTimeMillis()
        VisitLock.write(context, VisitLock.Visit(lat, lng, now - VisitLock.WINDOW_MS - 1,
            fence, listOf("anchor"), left = true, consumedCandidates = setOf("r2_shop"),
            consumedAtNanos = mapOf("r2_shop" to SystemClock.elapsedRealtimeNanos() - 1_000_000L)))
        val attempt = enter(null)
        SystemClock.sleep(30_000L)
        fire(attempt, fix())
        assertTrue(notifications.postedMetas.isEmpty())
        assertTrue("r2_shop" in VisitLock.read(context)!!.consumedCandidates)
    }

    // Someone living within 250 m of a store must not lose its alerts until reboot.
    @Test fun `spent candidate expires with the visit window and linger`() {
        val now = System.currentTimeMillis()
        VisitLock.write(context, VisitLock.Visit(lat, lng, now - VisitLock.WINDOW_MS - VisitLock.LINGER_MS - 1,
            fence, listOf("anchor"), consumedCandidates = setOf("r2_shop"),
            consumedAtNanos = mapOf("r2_shop" to SystemClock.elapsedRealtimeNanos() - 1_000_000L)))
        val attempt = enter(null)
        SystemClock.sleep(30_000L)
        fire(attempt, fix())
        assertEquals("r2_shop", notifications.postedMetas.single().primary.merchantId)
    }

    @Test fun `expired spent candidates do not arm next door checks on every stop`() {
        val now = SystemClock.elapsedRealtimeNanos()
        VisitLock.write(context, VisitLock.Visit(lat, lng,
            System.currentTimeMillis() - VisitLock.WINDOW_MS - VisitLock.LINGER_MS - 1, fence, listOf("anchor"),
            consumedCandidates = setOf("r2_shop"), consumedAtNanos = mapOf("r2_shop" to now - 1_000_000L)))
        ActivityTransitionReceiver().handleTransitions(context, listOf(
            com.google.android.gms.location.ActivityTransitionEvent(com.google.android.gms.location.DetectedActivity.WALKING, 0, now - 2_000_000_000L),
            com.google.android.gms.location.ActivityTransitionEvent(com.google.android.gms.location.DetectedActivity.STILL, 0, now - 1_000_000_000L),
        ), now)
        assertNull(DwellAlarms.getAttempt(context, fence))
    }

    @Test fun `reliable departure ends expired episode and permits a fresh arrival`() {
        val now = SystemClock.elapsedRealtimeNanos()
        VisitLock.write(context, VisitLock.Visit(lat, lng,
            System.currentTimeMillis() - VisitLock.WINDOW_MS - VisitLock.LINGER_MS - 1,
            fence, listOf("anchor"), consumedCandidates = setOf("r2_shop"),
            consumedAtNanos = mapOf("r2_shop" to now - 1_000_000L)))
        VisitLock.observeDeparture(context, fix(atLat = lat + 0.01))
        assertTrue(VisitLock.read(context)!!.departed)
        val attempt = enter(null)
        SystemClock.sleep(30_000L)
        fire(attempt, fix())
        assertEquals("r2_shop", notifications.postedMetas.single().primary.merchantId)
    }

    @Test fun `activity can probe different candidate after failure without retrying spent candidate`() {
        val neighbor = lat + 0.0006
        store.write(store.read(fence)!!.copy(options = listOf(store.read(fence)!!.primary,
            MerchantOption("other", "Other", "Retail", "Card", 2.0, lat = neighbor, lng = lng))))
        val now = SystemClock.elapsedRealtimeNanos()
        VisitLock.write(context, VisitLock.Visit(lat, lng, System.currentTimeMillis(), fence, listOf("anchor"),
            consumedCandidates = setOf("r2_shop"), consumedAtNanos = mapOf("r2_shop" to now - 10_000_000_000L)))
        val events = listOf(
            com.google.android.gms.location.ActivityTransitionEvent(com.google.android.gms.location.DetectedActivity.WALKING, 0, now - 2_000_000_000L),
            com.google.android.gms.location.ActivityTransitionEvent(com.google.android.gms.location.DetectedActivity.STILL, 0, now - 1_000_000_000L),
        )
        ActivityTransitionReceiver().handleTransitions(context, events, now)
        val probe = DwellAlarms.getAttempt(context, fence)
        assertNotNull("a different candidate must be discoverable", probe)
        SystemClock.sleep(30_000L)
        fire(probe!!, fix(atLat = neighbor))
        assertEquals("other", VisitLock.read(context)!!.nextDoorCandidateId)
        assertTrue(DwellAlarms.getAttempt(context, fence)!!.confirmation)
    }

    @Test fun `repeated external activity probes resolving spent candidate never confirm or post`() {
        val now = SystemClock.elapsedRealtimeNanos()
        VisitLock.write(context, VisitLock.Visit(lat, lng, System.currentTimeMillis(), fence, listOf("anchor"),
            consumedCandidates = setOf("r2_shop"), consumedAtNanos = mapOf("r2_shop" to now - 10_000_000_000L)))
        fun walkingThenStill() {
            val time = SystemClock.elapsedRealtimeNanos()
            ActivityTransitionReceiver().handleTransitions(context, listOf(
                com.google.android.gms.location.ActivityTransitionEvent(com.google.android.gms.location.DetectedActivity.WALKING, 0, time - 2_000_000_000L),
                com.google.android.gms.location.ActivityTransitionEvent(com.google.android.gms.location.DetectedActivity.STILL, 0, time - 1_000_000_000L),
            ), time)
        }
        walkingThenStill()
        val probe = DwellAlarms.getAttempt(context, fence)!!
        SystemClock.sleep(30_000L)
        fire(probe, fix())
        assertTrue(notifications.postedMetas.isEmpty())
        assertNull(DwellAlarms.getAttempt(context, fence))
        SystemClock.sleep(3_000L)
        walkingThenStill()
        val second = DwellAlarms.getAttempt(context, fence)!!
        assertFalse(second.confirmation)
        SystemClock.sleep(30_000L)
        fire(second, fix())
        assertNull(DwellAlarms.getAttempt(context, fence))
        assertTrue(notifications.postedMetas.isEmpty())
    }

    @Test fun `spent candidate probe followed by external activity can discover another candidate`() {
        val neighbor = lat + 0.0006
        store.write(store.read(fence)!!.copy(options = listOf(store.read(fence)!!.primary,
            MerchantOption("other", "Other", "Retail", "Card", 2.0, lat = neighbor, lng = lng))))
        val now = SystemClock.elapsedRealtimeNanos()
        VisitLock.write(context, VisitLock.Visit(lat, lng, System.currentTimeMillis(), fence, listOf("anchor"),
            consumedCandidates = setOf("r2_shop"), consumedAtNanos = mapOf("r2_shop" to now - 1_000_000L)))
        fun probe(source: Location?) {
            val time = SystemClock.elapsedRealtimeNanos()
            ActivityTransitionReceiver().handleTransitions(context, listOf(
                com.google.android.gms.location.ActivityTransitionEvent(com.google.android.gms.location.DetectedActivity.WALKING, 0, time - 2_000_000_000L),
                com.google.android.gms.location.ActivityTransitionEvent(com.google.android.gms.location.DetectedActivity.STILL, 0, time - 1_000_000_000L),
            ), time)
            val attempt = DwellAlarms.getAttempt(context, fence)!!
            SystemClock.sleep(30_000L)
            fire(attempt, source?.let { fix(atLat = it.latitude) })
            SystemClock.sleep(3_000L)
        }
        probe(fix())
        assertNull(DwellAlarms.getAttempt(context, fence))
        probe(fix(atLat = neighbor))
        assertEquals("other", VisitLock.read(context)!!.nextDoorCandidateId)
        assertTrue(DwellAlarms.getAttempt(context, fence)!!.confirmation)
    }

    @Test fun `null activity probe does not prevent a later different candidate`() {
        val neighbor = lat + 0.0006
        store.write(store.read(fence)!!.copy(options = listOf(store.read(fence)!!.primary,
            MerchantOption("other", "Other", "Retail", "Card", 2.0, lat = neighbor, lng = lng))))
        val now = SystemClock.elapsedRealtimeNanos()
        VisitLock.write(context, VisitLock.Visit(lat, lng, System.currentTimeMillis(), fence, listOf("anchor"),
            consumedCandidates = setOf("r2_shop"), consumedAtNanos = mapOf("r2_shop" to now - 1_000_000L)))
        repeat(2) { index ->
            val time = SystemClock.elapsedRealtimeNanos()
            ActivityTransitionReceiver().handleTransitions(context, listOf(
                com.google.android.gms.location.ActivityTransitionEvent(com.google.android.gms.location.DetectedActivity.WALKING, 0, time - 2_000_000_000L),
                com.google.android.gms.location.ActivityTransitionEvent(com.google.android.gms.location.DetectedActivity.STILL, 0, time - 1_000_000_000L),
            ), time)
            val attempt = DwellAlarms.getAttempt(context, fence)!!
            SystemClock.sleep(30_000L)
            fire(attempt, if (index == 0) null else fix(atLat = neighbor))
            SystemClock.sleep(3_000L)
        }
        assertEquals("other", VisitLock.read(context)!!.nextDoorCandidateId)
    }

    @Test fun `two external activity anchor samples can reset spent candidate`() {
        val now = SystemClock.elapsedRealtimeNanos()
        VisitLock.write(context, VisitLock.Visit(lat, lng, System.currentTimeMillis(), fence, listOf("r2_shop"),
            consumedCandidates = setOf("other"), consumedAtNanos = mapOf("other" to now - 1_000_000L)))
        repeat(2) {
            val time = SystemClock.elapsedRealtimeNanos()
            ActivityTransitionReceiver().handleTransitions(context, listOf(
                com.google.android.gms.location.ActivityTransitionEvent(com.google.android.gms.location.DetectedActivity.WALKING, 0, time - 2_000_000_000L),
                com.google.android.gms.location.ActivityTransitionEvent(com.google.android.gms.location.DetectedActivity.STILL, 0, time - 1_000_000_000L),
            ), time)
            val attempt = DwellAlarms.getAttempt(context, fence)!!
            SystemClock.sleep(60_000L)
            fire(attempt, fix(accuracy = 10f))
            SystemClock.sleep(3_000L)
        }
        assertFalse("other" in VisitLock.read(context)!!.consumedCandidates)
        assertTrue(notifications.postedMetas.isEmpty())
    }

    private fun pendingConfirmation(): DwellAttempt {
        val neighbor = lat + 0.0006
        store.write(store.read(fence)!!.copy(options = listOf(store.read(fence)!!.primary,
            MerchantOption("neighbor", "Neighbor", "Retail", "Card", 2.0, lat = neighbor, lng = lng))))
        VisitLock.write(context, VisitLock.Visit(lat, lng, System.currentTimeMillis(), fence, listOf("r2_shop")))
        fire(enterAndWaitDwell(null), fix(atLat = neighbor))
        return DwellAlarms.getAttempt(context, fence)!!.also { assertTrue(it.confirmation) }
    }

    @Test fun `confirmation persisted before visit ids still spends its candidate after upgrade`() {
        val confirmation = pendingConfirmation()
        val visit = VisitLock.read(context)!!
        // Pre-id format: no "id" on the visit; the attempt copied the anchor's fields.
        context.getSharedPreferences("swipewise_visit_lock", Context.MODE_PRIVATE).edit().remove("id").commit()
        val legacy = org.json.JSONObject(confirmation.toJson()).apply {
            remove("confirmationOf")
            put("confirmationCandidateId", "neighbor")
            put("confirmationCandidateSampleNanos", visit.candidateSampleNanos)
            put("confirmationAnchorCreatedAtMillis", visit.createdAtMillis)
            put("confirmationAnchorMerchantIds", org.json.JSONArray(visit.merchantIds))
        }
        context.getSharedPreferences("swipewise_dwell_attempts", Context.MODE_PRIVATE).edit()
            .putString(fence, legacy.toString()).commit()
        DwellAlarms.reject(context, fence, confirmation.token)
        assertTrue("neighbor" in VisitLock.read(context)!!.consumedCandidates)
    }

    // Expiry, metadata rewrites and missing fixes are not evidence the user is not next door.
    @Test fun `expired confirmation leaves its candidate unspent`() {
        val confirmation = pendingConfirmation()
        val wait = confirmation.deadlineElapsedNanos - SystemClock.elapsedRealtimeNanos() + 31_000_000_000L
        SystemClock.sleep((wait + 999_999L) / 1_000_000L)
        DwellAlarms.invalidateIfStale(context, fence)
        assertNull(DwellAlarms.getAttempt(context, fence))
        assertFalse("neighbor" in VisitLock.read(context)!!.consumedCandidates)
        assertEquals("neighbor", VisitLock.read(context)!!.nextDoorCandidateId)
    }

    @Test fun `metadata rewrite cancelling a confirmation leaves its candidate unspent`() {
        pendingConfirmation()
        store.write(store.read(fence)!!.copy(dwellSeconds = 40))
        assertNull(DwellAlarms.getAttempt(context, fence))
        assertFalse("neighbor" in VisitLock.read(context)!!.consumedCandidates)
        store.remove(fence)
        assertFalse("neighbor" in VisitLock.read(context)!!.consumedCandidates)
    }

    @Test fun `gps timeouts ending a confirmation leave its candidate unspent`() {
        val confirmation = pendingConfirmation()
        SystemClock.sleep(30_000L)
        fire(confirmation, null)
        val recheck = DwellAlarms.getAttempt(context, fence)!!
        assertTrue(recheck.isRecheck)
        fire(recheck, null)
        assertNull(DwellAlarms.getAttempt(context, fence))
        assertTrue(notifications.postedMetas.isEmpty())
        assertFalse("neighbor" in VisitLock.read(context)!!.consumedCandidates)
    }

    @Test fun `reliable exit ending confirmation permits newer candidate reentry`() {
        val neighbor = lat + 0.0006
        store.write(store.read(fence)!!.copy(options = listOf(store.read(fence)!!.primary,
            MerchantOption("neighbor", "Neighbor", "Retail", "Card", 2.0, lat = neighbor, lng = lng))))
        VisitLock.write(context, VisitLock.Visit(lat, lng, System.currentTimeMillis(), fence, listOf("r2_shop")))
        fire(enterAndWaitDwell(null), fix(atLat = neighbor))
        assertTrue(DwellAlarms.getAttempt(context, fence)!!.confirmation)
        SystemClock.sleep(1L)
        transition(Geofence.GEOFENCE_TRANSITION_EXIT, fix(atLat = lat + 0.0013))
        assertTrue("neighbor" in VisitLock.read(context)!!.consumedCandidates)
        SystemClock.sleep(1L)
        transition(Geofence.GEOFENCE_TRANSITION_ENTER, fix(atLat = neighbor))
        assertFalse("neighbor" in VisitLock.read(context)!!.consumedCandidates)
    }

    @Test fun `independently stable return to expired anchor resets spent candidate`() {
        val now = SystemClock.elapsedRealtimeNanos()
        // Anchor lock lapsed (window elapsed after a raw EXIT); spent candidate still lingering.
        VisitLock.write(context, VisitLock.Visit(lat, lng,
            System.currentTimeMillis() - VisitLock.WINDOW_MS - 1,
            fence, listOf("r2_shop"), left = true, consumedCandidates = setOf("other"),
            consumedAtNanos = mapOf("other" to now - 1_000_000L)))
        val first = enter(null)
        SystemClock.sleep(30_000L)
        fire(first, fix(accuracy = 10f))
        assertTrue("other" in VisitLock.read(context)!!.consumedCandidates)
        val second = enter(null)
        SystemClock.sleep(60_000L)
        fire(second, fix(accuracy = 10f))
        assertFalse("other" in VisitLock.read(context)!!.consumedCandidates)
        assertTrue(notifications.postedMetas.isEmpty())
    }
}
