package com.appsoflife.swipewise

import android.content.Context
import android.content.Intent
import android.location.Location
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.google.android.gms.location.ActivityTransition
import com.google.android.gms.location.DetectedActivity
import com.google.android.gms.location.Geofence
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationResult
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
 * Policy 15 at dense store areas, receiver level: looks 10, 20 and 35 s after ENTER, a stop proven
 * by two samples 25 s apart or by STILL late enough, and never uncertain advice. Synthetic places
 * and relative times only; [at] and every "T+" are seconds after the ENTER.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DenseArrivalScenarioTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val store get() = GeofenceMetadataStore(context)
    private val location = FakeLocationProvider()
    private val notifications = FakeNotificationPoster()
    private val cafe = "den_cafe"
    private val lat = 40.0
    private val lng = -74.0
    private val second = 1_000_000_000L
    private var start = 0L

    @Before fun setUp() {
        SystemClock.sleep(1_000_000L)
        BootIdentity.testBootCount = 1
        GeofencePlugin.accountEpoch = 1
        org.robolectric.Shadows.shadowOf(context as android.app.Application)
            .grantPermissions("android.permission.ACCESS_COARSE_LOCATION", "android.permission.ACCESS_FINE_LOCATION")
        location.install()
        DwellCheckReceiver.notificationPoster = notifications
        reset()
    }

    @After fun tearDown() {
        ArrivalObserver.recorder = { DiagnosticsController.get(it) }
        DwellAlarms.clearAll(context)
        BootIdentity.testBootCount = null
        location.uninstall()
        DwellCheckReceiver.notificationPoster = DefaultNotificationPoster
    }

    /** A clean phone with one dense store area, for tests that run several cases. */
    private fun reset() {
        DwellAlarms.clearAll(context)
        store.clear()
        ActivityState.clear(context)
        context.getSharedPreferences("swipewise_recent_motion", Context.MODE_PRIVATE).edit().clear().commit()
        resetArrivalPersistence(context)
        notifications.postedMetas.clear()
        location.shouldFail = false
        writeArea(cafe, 0.0)
        SystemClock.sleep(600_000L)
    }

    private fun writeArea(id: String, northM: Double) = store.write(MerchantMeta(id, listOf(
        MerchantOption("m_$id", "Synthetic $id", "Dining", "Synthetic Card", 3.0, lat = north(northM), lng = lng),
    ), north(northM), lng, 100f, dwellSeconds = ArrivalPolicy.DENSE_MIN_DWELL_SECONDS, dense = true))

    private fun north(m: Double) = lat + m / 111_195.0

    private fun fix(northM: Double = 0.0, speed: Float? = null, accuracy: Float = 12f,
        nanos: Long = SystemClock.elapsedRealtimeNanos()) = Location("synthetic").apply {
        latitude = north(northM)
        longitude = lng
        this.accuracy = accuracy
        elapsedRealtimeNanos = nanos
        if (speed != null) this.speed = speed
    }

    /** A fix sampled [seconds] after the ENTER. */
    private fun at(seconds: Double, northM: Double = 0.0, speed: Float? = null, accuracy: Float = 12f) =
        fix(northM, speed, accuracy, start + (seconds * second).toLong())

    private fun activity(type: Int, agoS: Long = 0) = ActivityState.set(context, type,
        ActivityTransition.ACTIVITY_TRANSITION_ENTER, SystemClock.elapsedRealtimeNanos() - agoS * second, System.currentTimeMillis())

    private fun enter(source: Location? = null, id: String = cafe): DwellAttempt {
        start = SystemClock.elapsedRealtimeNanos()
        MerchantGeofenceReceiver().handleTransition(context, Geofence.GEOFENCE_TRANSITION_ENTER, listOf(id), source)
        return attempt(id)!!
    }

    private fun exit(source: Location? = null, id: String = cafe) = MerchantGeofenceReceiver()
        .handleTransition(context, Geofence.GEOFENCE_TRANSITION_EXIT, listOf(id), source)

    private fun attempt(id: String = cafe) = DwellAlarms.getAttempt(context, id)
    private val posted get() = notifications.postedMetas.size

    private fun deliver(attempt: DwellAttempt) = DwellCheckReceiver().onReceive(context,
        Intent(context, DwellCheckReceiver::class.java).apply {
            action = "com.appsoflife.swipewise.DWELL_CHECK:${attempt.geofenceId}"
            putExtra("token", attempt.token)
            putExtra("recheck_index", attempt.alarmIndex)
            putExtra("next_door", attempt.isNextDoor)
        })

    private fun sleepUntil(nanos: Long) {
        val ms = (nanos - SystemClock.elapsedRealtimeNanos()) / 1_000_000L
        if (ms > 0) SystemClock.sleep(ms)
    }

    /**
     * Runs look [n] (1 to 3) at its due time, or at T+[atS] when its alarm is late. [cached] is the
     * phone's stored fix, [live] what the active updates bring (nothing by default).
     */
    private fun look(n: Int, atS: Long? = null, live: (() -> Location?)? = null, cached: () -> Location?) {
        val waiting = attempt()!!
        assertEquals("look", n - 1, waiting.phase.recheckIndex)
        assertTrue(waiting.phase.isWaiting)
        sleepUntil(if (atS != null) start + atS * second else waiting.scheduledDueElapsedNanos)
        location.nextFix = cached()
        location.highAccuracyFix = { live?.invoke() }
        deliver(waiting)
        location.settle()
    }

    /** A live fix from [fixNow] every second, as real active updates deliver them. */
    private var updates: LocationCallback? = null
    private fun liveUpdates(fixNow: () -> Location?) {
        val handler = Handler(Looper.getMainLooper())
        FreshLocationAcquisition.requestUpdates = { _, _, callback ->
            updates = callback
            fun tick() {
                handler.postDelayed({
                    if (updates === callback) {
                        fixNow()?.let { callback.onLocationResult(LocationResult.create(listOf(it))) }
                        tick()
                    }
                }, 1_000L)
            }
            tick()
            Tasks.forResult(null)
        }
        FreshLocationAcquisition.removeUpdates = { _, callback -> if (updates === callback) updates = null }
    }

    private fun settleLive() {
        ShadowLooper.idleMainLooper()
        while (updates != null) ShadowLooper.idleMainLooper(1_000L, TimeUnit.MILLISECONDS)
    }

    // --- Schedule ---

    @Test fun `looks come 10, 20 and 35 s after ENTER and end there`() {
        val armed = enter()
        assertEquals(160 * second, armed.deadlineElapsedNanos - armed.createdAtElapsedNanos)
        for ((n, due) in listOf(1 to 10L, 2 to 20L, 3 to 35L)) {
            assertEquals("look $n", due, (attempt()!!.scheduledDueElapsedNanos - start) / second)
            look(n) { fix(speed = 1.3f, northM = n * 20.0) }
            assertEquals("same deadline", armed.deadlineElapsedNanos, attempt()?.deadlineElapsedNanos ?: armed.deadlineElapsedNanos)
        }
        assertNull(attempt())
        assertEquals("every look asks for a live fix", listOf(15_000L, 15_000L, 15_000L), location.requestedMaxAges)
        assertEquals(0, posted)
    }

    /** An ordinary arrival still in a car looks on; a dense one, checked beside many shops, does not. */
    @Test fun `a car without a fix gets three looks, not more, also after an uncertain EXIT`() {
        enter(fix(northM = -80.0, speed = 9.5f))
        look(1) { fix(speed = 5f) }
        look(2) { null }
        exit(fix(northM = 90.0, speed = 5f, accuracy = 60f))
        look(3) { null }
        assertNull(attempt())
        assertEquals(0, posted)
    }

    // --- People who are not stopping ---

    /** Runs all looks of a person at northM(t), with their speed when [speeds]. Returns when each alert came. */
    private fun follow(speeds: Boolean, entryFix: Boolean = true, northM: (Double) -> Double): List<Long> {
        fun t() = (SystemClock.elapsedRealtimeNanos() - start) / second.toDouble()
        fun now(): Location {
            val v = Math.abs(northM(t()) - northM(t() - 1.0)).toFloat()
            return fix(northM(t()), speed = if (speeds) v else null)
        }
        start = SystemClock.elapsedRealtimeNanos()
        enter(if (entryFix) now() else null)
        val alerts = mutableListOf<Long>()
        while (attempt() != null) {
            look(attempt()!!.phase.recheckIndex + 1, live = ::now, cached = ::now)
            if (posted > alerts.size) alerts.add(t().toLong())
        }
        return alerts
    }

    private fun assertSilent(name: String, speeds: List<Boolean> = listOf(true, false), northM: (Double) -> Double) {
        for (withSpeed in speeds) for (entryFix in listOf(true, false)) {
            reset()
            assertEquals("$name speeds=$withSpeed entryFix=$entryFix", emptyList<Long>(), follow(withSpeed, entryFix, northM))
        }
    }

    @Test fun `walking past at 1,3 mps is silent at every look, with or without speeds`() =
        assertSilent("walk") { -50.0 + 1.3 * it }

    @Test fun `a slow stroll past is silent`() = assertSilent("stroll") { -20.0 + 0.7 * it }

    /** Walks to the crossing for 8 s, waits [waitS] and walks on. */
    private fun crossing(waitS: Double) = { t: Double ->
        1.3 * (Math.min(t, 8.0) + Math.max(0.0, t - 8.0 - waitS)) - 10.0
    }

    @Test fun `a 20 s wait at a crossing is silent`() = assertSilent("crossing", listOf(true), crossing(20.0))

    @Test fun `a 40 s stop alerts at the third look, never before 25 s of proof`() {
        for (speeds in listOf(true, false)) for (entryFix in listOf(true, false)) {
            reset()
            assertEquals("speeds=$speeds entryFix=$entryFix", listOf(35L), follow(speeds, entryFix, crossing(40.0)))
            assertFalse(notifications.postedMetas.single().approximate)
        }
    }

    /** Walks a street of ten store areas 40 m apart, its ENTERs, EXITs and alarms as they come due. */
    private fun cityWalk(speeds: Boolean, exits: Boolean, stopAtM: Double? = null): Int {
        reset()
        store.clear()
        val areas = (0 until 10).associate { "street_$it" to it * 40.0 }
        areas.forEach { (id, m) -> writeArea(id, m) }
        val began = SystemClock.elapsedRealtimeNanos()
        val stopS = if (stopAtM == null) Double.MAX_VALUE else (stopAtM + 130.0) / 1.3
        fun northNow(): Double {
            val t = (SystemClock.elapsedRealtimeNanos() - began) / second.toDouble()
            return -130.0 + 1.3 * (if (t < stopS) t else maxOf(stopS, t - 45.0))
        }
        fun moving() = (SystemClock.elapsedRealtimeNanos() - began) / second.toDouble() !in stopS..(stopS + 45.0)
        fun now() = fix(northNow(), speed = if (speeds) (if (moving()) 1.3f else 0f) else null)
        liveUpdates(::now)
        val inside = mutableSetOf<String>()
        val before = location.callCount
        while (northNow() < 500.0) {
            SystemClock.sleep(1_000L)
            for ((id, m) in areas) {
                val near = Math.abs(northNow() - m) < 100.0
                if (near && inside.add(id)) MerchantGeofenceReceiver().handleTransition(context,
                    Geofence.GEOFENCE_TRANSITION_ENTER, listOf(id), now())
                if (!near && inside.remove(id) && exits) exit(now(), id)
            }
            areas.keys.mapNotNull { attempt(it) }.filter {
                it.phase.isWaiting && it.scheduledDueElapsedNanos <= SystemClock.elapsedRealtimeNanos()
            }.forEach {
                location.nextFix = now()
                location.highAccuracyFix = null
                deliver(it)
                settleLive()
            }
        }
        assertTrue("the looks ran", location.callCount - before >= 20)
        return posted
    }

    @Test fun `a walk down a street of ten crowded areas never alerts`() {
        for (speeds in listOf(true, false)) for (exits in listOf(true, false))
            assertEquals("speeds=$speeds exits=$exits", 0, cityWalk(speeds, exits))
    }

    @Test fun `stopping 45 s on that street alerts once, for the store there`() {
        for (speeds in listOf(true, false)) {
            assertEquals("speeds=$speeds", 1, cityWalk(speeds, exits = true, stopAtM = 200.0))
            assertEquals("m_street_5", notifications.postedMetas.single().primary.merchantId)
        }
    }

    // --- STILL ---

    @Test fun `a late ENTER with STILL does not alert at the first looks`() {
        for (lateS in listOf(15L, 40L, 60L)) {
            reset()
            activity(DetectedActivity.STILL, agoS = lateS)
            enter(fix(nanos = SystemClock.elapsedRealtimeNanos() - lateS * second))
            look(1) { fix(speed = 0f, accuracy = 30f) }
            look(2) { fix(speed = 0f, accuracy = 30f) }
            assertEquals("late=$lateS", 0, posted)
            // Too rough to pair: by now STILL alone proves the stop.
            look(3) { fix(speed = 0f, accuracy = 30f) }
            assertEquals("late=$lateS", 1, posted)
        }
    }

    @Test fun `STILL decides at the third look when the first sample was replaced too late to pair`() {
        activity(DetectedActivity.STILL)
        enter()
        look(1) { fix() }
        look(2) { fix(northM = 30.0) }
        assertEquals(20 * second, attempt()!!.initialElapsedNanos!! - start)
        look(3) { at(30.0, northM = 30.0) }
        assertEquals(1, posted)
    }

    // --- Which fix a look takes ---

    @Test fun `a cached fix from before the ENTER is not the first look's answer`() {
        enter()
        val beforeEnter = at(-1.0)
        look(1, live = { fix(northM = 4.0) }) { beforeEnter }
        assertEquals("it waited for a live one", 10 * second, attempt()!!.initialElapsedNanos!! - start)
    }

    @Test fun `the third look refuses the second look's cached fix and waits for a newer one`() {
        enter()
        look(1) { fix() }
        look(2) { fix() }
        look(3, live = { fix() }) { at(21.0) }
        assertEquals(1, posted)
    }

    @Test fun `a third alarm a second early waits for a fix 25 s after the first sample`() {
        enter()
        look(1) { fix() }
        look(2) { fix() }
        val waiting = attempt()!!
        sleepUntil(waiting.scheduledDueElapsedNanos - second)
        liveUpdates { fix() }
        location.nextFix = fix()
        deliver(waiting)
        settleLive()
        assertEquals(1, posted)
        assertEquals("anchored on the fix 25 s after the first", 35 * second, VisitLock.read(context)!!.anchorNanos - start)
    }

    // --- The first sample of the pair ---

    private fun firstSampleAfterSecondLook(second: () -> Location?): Long {
        reset()
        enter()
        look(1) { fix() }
        look(2, cached = second)
        return (attempt()!!.initialElapsedNanos!! - start) / this.second
    }

    @Test fun `the first sample is kept while the phone has not moved from it`() {
        assertEquals("still there", 10L, firstSampleAfterSecondLook { fix(northM = 5.0, speed = 0.4f) })
        assertEquals("no speed", 10L, firstSampleAfterSecondLook { fix(northM = 19.0) })
        assertEquals("too rough to compare", 10L, firstSampleAfterSecondLook { fix(northM = 60.0, accuracy = 40f) })
        assertEquals("no fix", 10L, firstSampleAfterSecondLook { null })
        assertEquals("moved", 20L, firstSampleAfterSecondLook { fix(northM = 21.0) })
        assertEquals("moving", 20L, firstSampleAfterSecondLook { fix(northM = 5.0, speed = 0.6f) })
        assertEquals("moved in between", 20L, firstSampleAfterSecondLook {
            RecentMotionStore.observe(context, at(15.0, speed = 3f).observation())
            fix()
        })
    }

    @Test fun `a rough first sample gives way to a sharp one`() {
        enter()
        look(1) { fix(accuracy = 40f) }
        look(2) { fix() }
        assertEquals(20 * second, attempt()!!.initialElapsedNanos!! - start)
    }

    // --- Looks that time out ---

    /** First sharp sample at T+10, nothing at the second look, then [cached] at a third look at T+[lateS]. */
    private fun thirdLookTimesOut(lateS: Long = 80, before: () -> Unit = {}, cached: () -> Location?): Int {
        reset()
        enter()
        look(1) { fix() }
        look(2) { null }
        before()
        look(3, atS = lateS, cached = cached)
        assertNull("the last look", attempt())
        assertTrue(notifications.postedMetas.none { it.approximate })
        return posted
    }

    @Test fun `walked in, one fix at the counter, then no signal still alerts`() {
        assertEquals(1, thirdLookTimesOut { at(40.0, northM = 8.0) })
        assertEquals("the alert is anchored where it was measured", 40 * second, VisitLock.read(context)!!.anchorNanos - start)
    }

    @Test fun `the second look may use it too`() {
        enter()
        look(1) { fix() }
        look(2, atS = 70) { at(40.0) }
        assertEquals(1, posted)
        assertNull(attempt())
    }

    @Test fun `a coarser live sample does not hide the counter fix`() {
        reset()
        enter()
        look(1) { fix() }
        look(2) { null }
        look(3, atS = 80, live = { fix(accuracy = 90f) }) { at(40.0) }
        assertEquals(1, posted)
    }

    @Test fun `the newest retained fix decides, even after three older ones`() {
        fun lastLook(newest: () -> Location): Int {
            reset()
            enter()
            look(1) { fix() }
            look(2) { null }
            val waiting = attempt()!!
            sleepUntil(start + 80 * second)
            location.nextFix = at(38.0)
            FreshLocationAcquisition.requestUpdates = { _, _, callback ->
                callback.onLocationResult(LocationResult.create(listOf(at(39.0), at(40.0), newest())))
                Tasks.forResult(null)
            }
            deliver(waiting)
            ShadowLooper.idleMainLooper(8_000L, TimeUnit.MILLISECONDS) // the look times out
            location.install()
            assertNull(attempt())
            return posted
        }
        assertEquals("moved on", 0, lastLook { at(60.0, northM = 40.0) })
        assertEquals("still there", 1, lastLook { at(60.0) })
    }

    @Test fun `a retained fix that does not complete the pair is silent`() {
        assertEquals("moving", 0, thirdLookTimesOut { at(40.0, speed = 0.8f) })
        assertEquals("over 25 m", 0, thirdLookTimesOut { at(40.0, accuracy = 26f) })
        assertEquals("over 20 m on", 0, thirdLookTimesOut { at(40.0, northM = 21.0) })
        assertEquals("under 25 s after the first", 0, thirdLookTimesOut { at(34.0) })
        assertEquals("before the ENTER", 0, thirdLookTimesOut { at(-1.0) })
        assertEquals("over 120 s old", 0, thirdLookTimesOut(lateS = 155) { at(40.0) })
        assertEquals("under 120 s old", 1, thirdLookTimesOut(lateS = 145) { at(40.0) })
    }

    @Test fun `a retained fix counts only after an uncertain EXIT`() {
        fun exitAt(s: Long) = { sleepUntil(start + s * second); exit() }
        assertEquals("before it", 0, thirdLookTimesOut(before = exitAt(41)) { at(40.0) })
        assertEquals("after it", 1, thirdLookTimesOut(before = exitAt(38)) { at(40.0) })
    }

    @Test fun `a retained fix does not outvote newer driving or walking`() {
        for (type in listOf(DetectedActivity.IN_VEHICLE, DetectedActivity.WALKING)) {
            assertEquals("type=$type", 0, thirdLookTimesOut(before = { sleepUntil(start + 60 * second); activity(type) }) { at(40.0) })
        }
    }

    @Test fun `a retained fix never becomes the first sample`() {
        enter()
        look(1) { null }
        assertNull(attempt()!!.initialElapsedNanos)
        look(2, atS = 60) { at(30.0) }
        assertNull("one sample alone proves nothing", attempt()!!.initialElapsedNanos)
        assertEquals(0, posted)
    }

    @Test fun `a look that failed instead of timing out does not use it`() {
        enter()
        look(1) { fix() }
        location.highAccuracyFix = null
        val waiting = attempt()!!
        sleepUntil(start + 60 * second)
        location.nextFix = at(40.0)
        FreshLocationAcquisition.requestUpdates = { _, _, _ -> Tasks.forException(RuntimeException("unavailable")) }
        deliver(waiting)
        location.settle()
        assertEquals(0, posted)
        assertEquals(AttemptPhase.RECHECK2_ARMED, attempt()!!.phase)
    }

    /** The receiver's observers see the fix a look decided on once, accepted or retained. */
    @Test fun `a retained fix is observed as often as an accepted one`() {
        fun observations(cached: () -> Location?): Int {
            reset()
            enter()
            look(1) { fix() }
            look(2) { null }
            var calls = 0
            ArrivalObserver.recorder = { calls++; DiagnosticsController.get(it) }
            look(3, atS = 80, cached = cached)
            ArrivalObserver.recorder = { DiagnosticsController.get(it) }
            assertEquals(1, posted)
            return calls
        }
        assertEquals(observations { fix() }, observations { at(40.0) })
    }

    // --- Second looks that learn nothing ---

    @Test fun `a second look without an answer still arms the third, which can verify`() {
        val cases = mapOf<String, () -> Unit>(
            "no fix" to { look(2) { null } },
            "coarse" to { look(2) { fix(accuracy = 80f) } },
            "after an uncertain EXIT, nothing newer" to {
                val old = fix()
                SystemClock.sleep(1_000L)
                exit()
                look(2) { old }
            },
            "after an uncertain EXIT, at the edge" to {
                SystemClock.sleep(1_000L)
                exit()
                look(2) { fix(northM = 105.0, accuracy = 30f) }
            },
        )
        for ((name, secondLook) in cases) {
            reset()
            enter()
            look(1) { fix() }
            secondLook()
            assertEquals(name, 0, posted)
            assertEquals(name, AttemptPhase.RECHECK2_ARMED, attempt()?.phase)
            look(3, live = { fix() }) { fix() }
            assertEquals(name, 1, posted)
            assertFalse(name, notifications.postedMetas.single().approximate)
        }
    }

    @Test fun `no fix after the ENTER is silent`() {
        enter(fix())
        assertNotNull("support an ordinary store would alert on", attempt()!!.supportingObservation)
        for (n in 1..3) look(n) { null }
        assertEquals(0, posted)
        assertNull(attempt())
    }

    // --- Vetoes and uncertain advice ---

    @Test fun `driving, or walking that began after the first sample, vetoes a perfect pair`() {
        for (type in listOf(DetectedActivity.IN_VEHICLE, DetectedActivity.WALKING)) {
            reset()
            enter()
            look(1) { fix() }
            SystemClock.sleep(1_000L)
            activity(type)
            look(2) { fix() }
            look(3) { fix() }
            assertEquals("type=$type", 0, posted)
            assertNull(attempt())
        }
    }

    @Test fun `a crowded area never gives uncertain advice, however its looks fail`() {
        val fails = mapOf<String, () -> Location?>(
            "nothing" to { null },
            "60 m" to { fix(accuracy = 60f) },
            "40 m" to { fix(accuracy = 40f) },
            "20 s old" to { fix(nanos = SystemClock.elapsedRealtimeNanos() - 20 * second, accuracy = 30f) },
        )
        for ((name, cached) in fails) for (exited in listOf(false, true)) for (error in listOf(false, true)) {
            reset()
            enter(fix(speed = 0.2f))
            if (exited) { SystemClock.sleep(1_000L); exit() }
            location.shouldFail = error
            for (n in 1..3) look(n, cached = cached)
            assertEquals("$name exited=$exited error=$error", 0, posted)
            assertNull(attempt())
        }
    }

    // --- Next door keeps its own rules ---

    @Test fun `a dense next-door check keeps 30 s, one recheck and 15 s fixes`() {
        VisitLock.write(context, visitAt(lat, lng, "elsewhere", fence = "elsewhere"))
        start = SystemClock.elapsedRealtimeNanos()
        val confirmation = DwellAlarms.arm(context, cafe, 30, nextDoor = true, confirmation = true, sightingNanos = start - second,
            triggeringLocation = fix())!!
        assertEquals(180 * second, confirmation.deadlineElapsedNanos - confirmation.createdAtElapsedNanos)
        look(1, atS = 60) { at(30.0) }
        assertEquals("no retained pair", 0, posted)
        assertEquals(30L, (attempt()!!.scheduledDueElapsedNanos - SystemClock.elapsedRealtimeNanos()) / second)
        look(2) { null }
        assertNull("no third look", attempt())
        assertEquals(0, posted)
    }
}
