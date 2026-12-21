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
 * a drive, and settle probes (one fresh fix a minute, at most ten) run it once stopped.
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

    /** Waits for the probe alarm and fires it with [next] as the fused provider's answer. */
    private fun probe(next: Location?) {
        val alarm = probeAlarms().single()
        SystemClock.sleep(maxOf(0L, alarm.triggerAtTime - SystemClock.elapsedRealtime()))
        location.nextFix = next?.apply { elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos() }
        (context.getSystemService(Context.ALARM_SERVICE) as AlarmManager).cancel(alarm.operation!!)
        SettleProbeReceiver().onReceive(context, Intent(context, SettleProbeReceiver::class.java))
        location.settle()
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

    @Test fun `probes stop after ten`() {
        boundaryExit(fix(speed = 18f))
        repeat(SettleProbe.MAX_PROBES) { probe(fix(speed = 15f)) }
        assertTrue(probeAlarms().isEmpty())
        assertTrue(triggers.isEmpty())
        assertTrue("the fallback alarm still owes it", PendingReregister.isPending(context))
    }

    @Test fun `probes stop once activity recognition reports driving`() {
        boundaryExit(fix(speed = 18f))
        ActivityState.set(context, DetectedActivity.IN_VEHICLE, ActivityTransition.ACTIVITY_TRANSITION_ENTER,
            SystemClock.elapsedRealtimeNanos(), System.currentTimeMillis())
        probe(fix(speed = 0f))
        assertTrue(triggers.isEmpty())
        assertTrue(probeAlarms().isEmpty())
    }

    @Test fun `probes stop once a search ran or nothing is owed`() {
        boundaryExit(fix(speed = 18f))
        SystemClock.sleep(1_000L)
        FootReregister.mark(context, SystemClock.elapsedRealtime())
        probe(fix(speed = 0f))
        assertTrue(triggers.isEmpty())
        assertTrue(probeAlarms().isEmpty())

        boundaryExit(fix(speed = 18f))
        PendingReregister.complete(context, PendingReregister.generation(context))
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
        VisitLock.write(context, VisitLock.anchored(10.0, 20.0, System.currentTimeMillis(), "fence",
            listOf(MerchantOption("a", "Synthetic A", "Retail", "Card", 1.0)), anchor.observation()))
        PendingReregister.request(context, FootReregister.COOLDOWN_MS, "driving")
        SettleProbe.start(context, fix(speed = 18f, accuracy = 40f).observation())
        assertFalse(VisitLock.read(context)!!.departed)
        probe(fix(speed = 12f))
        assertTrue(VisitLock.read(context)!!.departed)
    }
}
