package com.appsoflife.swipewise

import android.app.AlarmManager
import android.content.Context
import android.content.Intent
import android.location.Location
import android.os.SystemClock
import com.google.android.gms.location.ActivityTransition
import com.google.android.gms.location.DetectedActivity
import com.google.android.gms.location.Geofence
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * 2026-12-21: activity recognition had been silent for days. A boundary EXIT at 18 m/s
 * counted as on foot, the owed search waited out the five-minute foot deferral, and the
 * stores at the end of the drive were fenced late. A car-speed EXIT now owes the search as
 * a drive, and settle probes (one fresh fix a minute) run it once stopped.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SettleProbeTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val location = FakeLocationProvider()
    private val triggers = mutableListOf<DiagnosticsReport.RegistrationTrigger?>()
    private val s = 1_000_000_000L

    @Before fun setUp() {
        SystemClock.sleep(1_000_000L)
        BootIdentity.testBootCount = 1
        GeofencePlugin.accountEpoch = 1
        shadowOf(context as android.app.Application)
            .grantPermissions("android.permission.ACCESS_COARSE_LOCATION", "android.permission.ACCESS_FINE_LOCATION")
        for (name in listOf("swipewise_reregister", "swipewise_recent_motion")) {
            context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
        }
        resetArrivalPersistence(context)
        ActivityState.clear(context)
        ReregisterScheduler.enqueueOverride = {
            triggers.add(ReregisterTrigger.forRun(it, setOf(ReregisterTrigger.ONCE_TAG)))
        }
        location.install()
    }

    @After fun tearDown() {
        location.uninstall()
        ReregisterScheduler.enqueueOverride = null
        BootIdentity.testBootCount = null
    }

    private fun fix(speed: Float? = null, accuracy: Float = 8f, ageMs: Long = 0L, dLat: Double = 0.0) =
        Location("fused").apply {
            latitude = 10.0 + dLat; longitude = 20.0; this.accuracy = accuracy
            if (speed != null) this.speed = speed
            elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos() - ageMs * 1_000_000L
            time = System.currentTimeMillis()
        }

    private fun obs(speed: Float? = null, accuracy: Float = 8f, dLat: Double = 0.0, nanos: Long = 100 * s) =
        FixObservation(10.0 + dLat, 20.0, accuracy, nanos, speed)

    private fun boundaryExit(triggering: Location?) {
        val exit = Intent().putExtra("com.google.android.location.intent.extra.transition", Geofence.GEOFENCE_TRANSITION_EXIT)
            .putExtra("com.google.android.location.intent.extra.geofence_list", ArrayList<ByteArray>())
        if (triggering != null) exit.putExtra("com.google.android.location.intent.extra.triggering_location", triggering)
        BoundaryGeofenceReceiver().onReceive(context, exit)
    }

    private fun probeAlarms() = shadowOf(context.getSystemService(Context.ALARM_SERVICE) as AlarmManager)
        .scheduledAlarms.filter {
            it.operation?.let { op -> shadowOf(op).savedIntent }?.component?.className == SettleProbeReceiver::class.java.name
        }

    /** Waits for the probe alarm and fires it, the provider answering [next] (sampled now unless [asIs]). */
    private fun probe(next: Location?, asIs: Boolean = false) {
        fireProbe()
        location.nextFix = if (asIs) next else next?.apply { elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos() }
        SettleProbeReceiver().onReceive(context, Intent(context, SettleProbeReceiver::class.java))
        location.settle()
    }

    /** Fires the probe alarm with the provider's answer held; returns the hand that releases it. */
    private fun probeHeld(): (Location) -> Unit {
        fireProbe()
        location.holdCallback = true
        SettleProbeReceiver().onReceive(context, Intent(context, SettleProbeReceiver::class.java))
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
        val release = location.heldSuccessCallback!!
        location.holdCallback = false
        return { fix -> release(fix.apply { elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos() }) }
    }

    private fun fireProbe() {
        val alarm = probeAlarms().single()
        SystemClock.sleep(maxOf(0L, alarm.triggerAtTime - SystemClock.elapsedRealtime()))
        (context.getSystemService(Context.ALARM_SERVICE) as AlarmManager).cancel(alarm.operation!!)
    }

    @Test fun `a fresh sharp fix at 8 mps or more is a drive`() {
        val now = 100 * s
        assertTrue(SettleProbe.atCarSpeed(obs(speed = 8f), now))
        assertFalse(SettleProbe.atCarSpeed(obs(speed = 7.9f), now))
        assertFalse(SettleProbe.atCarSpeed(obs(speed = null), now))
        assertFalse(SettleProbe.atCarSpeed(obs(speed = 18f, accuracy = 26f), now))
        assertFalse(SettleProbe.atCarSpeed(obs(speed = 18f, nanos = now - 16 * s), now))
        assertFalse(SettleProbe.atCarSpeed(null, now))
    }

    @Test fun `a probe settles on a slow fix, or a speedless one near the last`() {
        val last = obs(speed = 18f)
        assertEquals(SettleProbe.Verdict.SETTLED, SettleProbe.verdict(last, obs(speed = 2f)))
        assertEquals(SettleProbe.Verdict.MOVING, SettleProbe.verdict(last, obs(speed = 2.1f)))
        assertEquals(SettleProbe.Verdict.SETTLED, SettleProbe.verdict(last, obs(dLat = 0.0004))) // 44 m
        assertEquals(SettleProbe.Verdict.MOVING, SettleProbe.verdict(last, obs(dLat = 0.0005))) // 56 m
        assertEquals(SettleProbe.Verdict.UNKNOWN, SettleProbe.verdict(null, obs()))
        assertEquals(SettleProbe.Verdict.UNKNOWN, SettleProbe.verdict(last, null))
        assertEquals(SettleProbe.Verdict.UNKNOWN, SettleProbe.verdict(last, obs(speed = 0f, accuracy = 51f)))
    }

    @Test fun `a car-speed EXIT without activity recognition owes the search as a drive and probes`() {
        boundaryExit(fix(speed = 18f))
        assertTrue(triggers.isEmpty())
        assertEquals("driving", PendingReregister.reason(context))
        val alarm = probeAlarms().single()
        assertEquals(SystemClock.elapsedRealtime() + SettleProbe.INTERVAL_MS, alarm.triggerAtTime)
    }

    @Test fun `a walking EXIT still searches at once and does not probe`() {
        boundaryExit(fix(speed = 1.5f))
        assertEquals(listOf(DiagnosticsReport.RegistrationTrigger.BOUNDARY), triggers)
        assertTrue(probeAlarms().isEmpty())
    }

    @Test fun `a stale or blurry car-speed EXIT does not count as driving`() {
        boundaryExit(fix(speed = 18f, ageMs = 16_000L))
        boundaryExit(fix(speed = 18f, accuracy = 30f))
        assertTrue(probeAlarms().isEmpty())
    }

    @Test fun `when activity recognition reports the drive its settle runs the search, not probes`() {
        ActivityState.set(context, DetectedActivity.IN_VEHICLE, ActivityTransition.ACTIVITY_TRANSITION_ENTER,
            SystemClock.elapsedRealtimeNanos() - 60 * s, System.currentTimeMillis())
        boundaryExit(fix(speed = 18f))
        assertTrue(triggers.isEmpty())
        assertTrue(probeAlarms().isEmpty())
    }

    @Test fun `probes run the owed search once stopped, even right after a search`() {
        FootReregister.mark(context, SystemClock.elapsedRealtime() - 120_000L)
        boundaryExit(fix(speed = 18f))
        probe(fix(speed = 15f))
        assertTrue(triggers.isEmpty())
        probe(fix(speed = 0.5f))
        assertEquals(listOf(DiagnosticsReport.RegistrationTrigger.FALLBACK), triggers)
        assertTrue(probeAlarms().isEmpty())
        assertEquals(FootReregister.COOLDOWN_MS, FootReregister.remaining(context))
    }

    @Test fun `no fix or a blurry one only waits for the next probe`() {
        boundaryExit(fix(speed = 18f))
        probe(null)
        probe(fix(speed = 0f, accuracy = 80f))
        assertTrue(triggers.isEmpty())
        assertEquals(1, probeAlarms().size)
    }

    @Test fun `a speedless fix settles only near the last probe's`() {
        boundaryExit(fix(speed = 18f))
        probe(fix(dLat = 0.01))
        assertTrue(triggers.isEmpty())
        probe(fix(dLat = 0.0101))
        assertEquals(1, triggers.size)
    }

    /** Gemini review: a timed-out acquisition still reports its latest fix, maybe a stale copy. */
    @Test fun `only a fix the acquisition accepted can settle the chain`() {
        boundaryExit(fix(speed = 18f))
        val far = fix(dLat = 0.01)
        probe(far)
        probe(Location(far), asIs = true) // the same sample again: 0 m from the last
        probe(fix(speed = 0f, ageMs = 20_000L), asIs = true) // slow but 20 s old
        assertTrue(triggers.isEmpty())
        assertEquals(1, probeAlarms().size)
    }

    @Test fun `a probe without location permission ends the chain`() {
        boundaryExit(fix(speed = 18f))
        location.shouldFail = true
        location.failureException = SecurityException("revoked")
        probe(null)
        assertTrue(probeAlarms().isEmpty())
        assertTrue(triggers.isEmpty())
    }

    @Test fun `a probe whose chain was replaced while it waited for its fix changes nothing`() {
        boundaryExit(fix(speed = 18f))
        val release = probeHeld()
        boundaryExit(fix(speed = 20f))
        release(fix(speed = 0f))
        assertTrue(triggers.isEmpty())
        assertEquals(SystemClock.elapsedRealtime() + SettleProbe.INTERVAL_MS, probeAlarms().single().triggerAtTime)
    }

    @Test fun `a search or a drive reported while a probe waits for its fix ends the chain`() {
        boundaryExit(fix(speed = 18f))
        var release = probeHeld()
        FootReregister.mark(context, SystemClock.elapsedRealtime())
        release(fix(speed = 0f))
        assertTrue(triggers.isEmpty())
        assertTrue(probeAlarms().isEmpty())

        SystemClock.sleep(1_000L)
        boundaryExit(fix(speed = 18f))
        release = probeHeld()
        ActivityState.set(context, DetectedActivity.IN_VEHICLE, ActivityTransition.ACTIVITY_TRANSITION_ENTER,
            SystemClock.elapsedRealtimeNanos(), System.currentTimeMillis())
        release(fix(speed = 0f))
        assertTrue(triggers.isEmpty())
        assertTrue(probeAlarms().isEmpty())
    }

    @Test fun `a probe that outlives sign-out writes nothing`() {
        boundaryExit(fix(speed = 18f))
        val release = probeHeld()
        for (name in listOf("swipewise_reregister", "swipewise_recent_motion")) {
            context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
        }
        release(fix(speed = 15f))
        assertEquals(0L, RecentMotionStore.latest(context))
        assertTrue(probeAlarms().isEmpty())
    }

    @Test fun `a completed search ends the chain`() {
        boundaryExit(fix(speed = 18f))
        assertTrue(PendingReregister.complete(context, PendingReregister.generation(context)))
        assertTrue(probeAlarms().isEmpty())
        location.nextFix = fix(speed = 0f)
        SettleProbeReceiver().onReceive(context, Intent(context, SettleProbeReceiver::class.java)) // a late alarm
        location.settle()
        assertTrue(triggers.isEmpty())
    }

    @Test fun `a partial search ends the chain too, unless a newer request is owed`() {
        boundaryExit(fix(speed = 18f))
        val served = PendingReregister.generation(context)
        PendingReregister.request(context, FootReregister.COOLDOWN_MS, "driving")
        PendingReregister.registeredPartly(context, served)
        assertTrue(probeAlarms().isNotEmpty())
        PendingReregister.registeredPartly(context, PendingReregister.generation(context))
        assertTrue(probeAlarms().isEmpty())
        assertTrue(PendingReregister.isPending(context))
    }

    // Gemini holistic review: in city stop-and-go a probe search at each red light re-centres a
    // 150 m boundary that the car leaves at speed seconds later.
    @Test fun `a probe search buys no new probes for five minutes`() {
        boundaryExit(fix(speed = 18f))
        probe(fix(speed = 0f))
        assertEquals(1, triggers.size)
        SystemClock.sleep(20_000L)
        boundaryExit(fix(speed = 18f))
        assertEquals("driving", PendingReregister.reason(context))
        assertTrue("the fallback alarm owes it, as in 1.0.47", probeAlarms().isEmpty())
        SystemClock.sleep(FootReregister.COOLDOWN_MS)
        boundaryExit(fix(speed = 18f))
        assertEquals(1, probeAlarms().size)
    }

    // Gemini review: a mark from the last boot must not come back with another key's newer one.
    @Test fun `a probe search from before a reboot does not hold back new probes`() {
        boundaryExit(fix(speed = 18f))
        probe(fix(speed = 0f))
        BootIdentity.testBootCount = 2
        boundaryExit(fix(speed = 18f))
        probe(fix(speed = 25f)) // marks the drive on the new boot
        SystemClock.sleep(10_000L)
        boundaryExit(fix(speed = 18f))
        assertEquals("a new chain", SystemClock.elapsedRealtime() + SettleProbe.INTERVAL_MS,
            probeAlarms().single().triggerAtTime)
    }

    /** Fires the fallback alarm at its due time. */
    private fun fallback() {
        SystemClock.sleep(maxOf(0L, PendingReregister.due(context) - SystemClock.elapsedRealtime()))
        ReregisterFallbackReceiver().onReceive(context, Intent())
    }

    @Test fun `the fallback waits while probes still see the drive`() {
        boundaryExit(fix(speed = 18f))
        repeat(5) { probe(fix(speed = 25f)) }
        fallback()
        assertTrue(triggers.isEmpty())
        assertTrue(PendingReregister.due(context) > SystemClock.elapsedRealtime())
    }

    @Test fun `the fallback still runs when probes saw no drive, like parking with no fix`() {
        boundaryExit(fix(speed = 18f))
        repeat(5) { probe(null) }
        fallback()
        assertEquals(listOf(DiagnosticsReport.RegistrationTrigger.FALLBACK), triggers)
    }

    @Test fun `probes stop after ten that did not see the car moving`() {
        boundaryExit(fix(speed = 18f))
        repeat(SettleProbe.MAX_PROBES) { probe(null) }
        assertTrue(probeAlarms().isEmpty())
        assertTrue(triggers.isEmpty())
        assertTrue("the fallback alarm still owes it", PendingReregister.isPending(context))
    }

    // 2026-12-24: ten probes ended mid-drive, and the next search came 7 min late.
    @Test fun `a long drive keeps its probes, and stopping after 30 minutes searches at once`() {
        boundaryExit(fix(speed = 18f))
        repeat(30) { probe(fix(speed = 25f)) }
        assertTrue(triggers.isEmpty())
        probe(fix(speed = 0.5f))
        assertEquals(listOf(DiagnosticsReport.RegistrationTrigger.FALLBACK), triggers)
        assertTrue(probeAlarms().isEmpty())
    }

    @Test fun `a moving probe starts the count of ten again`() {
        boundaryExit(fix(speed = 18f))
        repeat(SettleProbe.MAX_PROBES - 1) { probe(null) }
        probe(fix(speed = 25f))
        repeat(SettleProbe.MAX_PROBES - 1) { probe(null) }
        assertEquals(1, probeAlarms().size)
        probe(null)
        assertTrue(probeAlarms().isEmpty())
    }

    @Test fun `two hours end the chain mid-drive, and the fallback still searches once its hold is over`() {
        boundaryExit(fix(speed = 18f))
        repeat(119) { probe(fix(speed = 25f)) }
        assertEquals("one minute to go", 1, probeAlarms().size)
        val calls = location.callCount
        probe(fix(speed = 25f))
        assertEquals("no more fixes", calls, location.callCount)
        assertTrue(probeAlarms().isEmpty())
        assertTrue(triggers.isEmpty())
        fallback() // a probe saw the drive a minute ago
        assertTrue(triggers.isEmpty())
        fallback()
        assertEquals(listOf(DiagnosticsReport.RegistrationTrigger.FALLBACK), triggers)
    }

    @Test fun `an answer after the two hours does nothing either`() {
        boundaryExit(fix(speed = 18f))
        repeat(118) { probe(fix(speed = 25f)) }
        SystemClock.sleep(SettleProbe.INTERVAL_MS + 55_000L) // a late alarm, 5 s before the limit
        val release = probeHeld()
        SystemClock.sleep(6_000L)
        release(fix(speed = 0f))
        assertTrue(triggers.isEmpty())
        assertTrue(probeAlarms().isEmpty())
        assertTrue(PendingReregister.isPending(context))
    }

    @Test fun `probes stop once activity recognition reports driving`() {
        boundaryExit(fix(speed = 18f))
        ActivityState.set(context, DetectedActivity.IN_VEHICLE, ActivityTransition.ACTIVITY_TRANSITION_ENTER,
            SystemClock.elapsedRealtimeNanos(), System.currentTimeMillis())
        probe(fix(speed = 0f))
        assertTrue(triggers.isEmpty())
        assertTrue(probeAlarms().isEmpty())
    }

    @Test fun `probes stop once a search ran`() {
        boundaryExit(fix(speed = 18f))
        SystemClock.sleep(1_000L)
        FootReregister.mark(context, SystemClock.elapsedRealtime())
        probe(fix(speed = 0f))
        assertTrue(triggers.isEmpty())
        assertTrue(probeAlarms().isEmpty())
    }

    @Test fun `probes stop on a new account`() {
        boundaryExit(fix(speed = 18f))
        GeofencePlugin.incrementAccountEpoch(context)
        probe(fix(speed = 0f))
        assertTrue(triggers.isEmpty())
        assertTrue(probeAlarms().isEmpty())
    }

    @Test fun `a probe's fix can end the visit`() {
        val anchor = fix(speed = 0f, ageMs = 5_000L)
        VisitLock.write(context, VisitLock.anchored(anchor.observation(), System.currentTimeMillis(), "fence",
            listOf(MerchantOption("a", "Synthetic A", "Retail", "Card", 1.0)), uncertain = false))
        PendingReregister.request(context, FootReregister.COOLDOWN_MS, "driving")
        SettleProbe.start(context, fix(speed = 18f, accuracy = 40f).observation())
        assertFalse(VisitLock.read(context)!!.departed)
        probe(fix(speed = 12f))
        assertTrue(VisitLock.read(context)!!.departed)
    }
}
