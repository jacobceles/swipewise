package com.appsoflife.swipewise

import android.app.AlarmManager
import android.content.Context
import android.content.Intent
import android.location.Location
import android.os.SystemClock
import com.google.android.gms.location.Geofence
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * One plaza, several stops, receiver level, with the shape of the 2026-12-23 field day: B 50 m,
 * C 100 m and D 180 m from A. Synthetic places and relative times only.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PlazaScenarioTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val store get() = GeofenceMetadataStore(context)
    private val location = FakeLocationProvider()
    private val notifications = FakeNotificationPoster()
    private val lat = 40.0
    private val lng = -74.0
    private val plaza = mapOf("a" to 0.0, "b" to 50.0, "c" to 100.0, "d" to 180.0)

    @Before fun setUp() {
        SystemClock.sleep(10_000_000L)
        BootIdentity.testBootCount = 1
        GeofencePlugin.accountEpoch = 1
        shadowOf(context as android.app.Application)
            .grantPermissions("android.permission.ACCESS_COARSE_LOCATION", "android.permission.ACCESS_FINE_LOCATION")
        DwellAlarms.clearAll(context)
        store.clear()
        ActivityState.clear(context)
        context.getSharedPreferences("swipewise_recent_motion", Context.MODE_PRIVATE).edit().clear().commit()
        resetArrivalPersistence(context)
        plaza.forEach { (id, m) -> write(id, m) }
        location.install()
        DwellCheckReceiver.notificationPoster = notifications
    }

    @After fun tearDown() {
        DwellAlarms.clearAll(context)
        BootIdentity.testBootCount = null
        location.uninstall()
        DwellCheckReceiver.notificationPoster = DefaultNotificationPoster
    }

    private fun north(m: Double) = lat + m / 111_195.0

    private fun write(id: String, m: Double, footprint: Double = 0.0, dense: Boolean = false) = store.write(
        MerchantMeta(id, listOf(MerchantOption(id, "Synthetic $id", "Retail", "Synthetic Card", 3.0,
            lat = north(m), lng = lng, footprintM = footprint)), north(m), lng, (100.0 + footprint).toFloat(), dense = dense))

    private fun fix(m: Double, accuracy: Float = 10f, speed: Float? = null, ageMs: Long = 0) = Location("synthetic").apply {
        latitude = north(m)
        longitude = lng
        this.accuracy = accuracy
        elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos() - ageMs * 1_000_000L
        if (speed != null) this.speed = speed
    }

    private fun enter(source: Location?, vararg ids: String) = MerchantGeofenceReceiver()
        .handleTransition(context, Geofence.GEOFENCE_TRANSITION_ENTER, ids.toList(), source)

    private fun attempt(id: String) = DwellAlarms.getAttempt(context, id)
    private val waiting get() = plaza.keys.mapNotNull(::attempt).filter { it.phase.isWaiting }
    private val alerts get() = notifications.postedMetas.map { meta -> meta.options.map { it.merchantId } }

    private fun intent(attempt: DwellAttempt) = Intent(context, DwellCheckReceiver::class.java).apply {
        action = "com.appsoflife.swipewise.DWELL_CHECK:${attempt.geofenceId}"
        putExtra("token", attempt.token)
        putExtra("recheck_index", attempt.phase.recheckIndex)
    }

    /** Sleeps to the earliest waiting check and delivers its alarm only, with [at] as the phone's fix. */
    private fun nextCheck(at: () -> Location?) {
        val due = waiting.minBy { it.scheduledDueElapsedNanos }
        val waitMs = (due.scheduledDueElapsedNanos - SystemClock.elapsedRealtimeNanos() + 999_999L) / 1_000_000L
        if (waitMs > 0) SystemClock.sleep(waitMs)
        location.nextFix = at()
        DwellCheckReceiver().onReceive(context, intent(due))
        location.settle()
    }

    private val alarmCount get() = shadowOf(context.getSystemService(Context.ALARM_SERVICE) as AlarmManager).scheduledAlarms.size

    /** 2026-12-23: seven checks due together ran one after another, 8 s each. */
    @Test fun `checks due together share one look and one alert`() {
        enter(fix(0.0), "a", "b", "c", "d")
        val others = listOf("b", "c", "d").map { intent(attempt(it)!!) }
        assertEquals(4, alarmCount)
        nextCheck { fix(0.0) }
        assertEquals(1, location.callCount)
        assertEquals(listOf(listOf("a")), alerts)
        assertTrue(plaza.keys.none { attempt(it) != null })
        assertEquals("their own alarms are gone", 0, alarmCount)
        // An alarm already on its way finds its check done.
        others.forEach { DwellCheckReceiver().onReceive(context, it) }
        location.settle()
        assertEquals(1, location.callCount)
        assertEquals(1, alerts.size)
    }

    @Test fun `a check that is not due yet keeps its own time`() {
        enter(fix(0.0), "a")
        SystemClock.sleep(5_000L)
        enter(fix(0.0), "b")
        nextCheck { fix(0.0) }
        assertNull(attempt("a"))
        assertEquals(AttemptPhase.ARMED, attempt("b")!!.phase)
    }

    @Test fun `one check cancelled mid-flight does not end the others`() {
        enter(fix(0.0), "a", "b")
        location.holdCallback = true
        nextCheck { null }
        DwellAlarms.cancel(context, "b")
        location.heldSuccessCallback!!.invoke(fix(0.0))
        assertEquals(listOf(listOf("a")), alerts)
        assertNull(attempt("a"))
    }

    @Test fun `a batch finishes its broadcast exactly once, after the last check`() {
        var finished = 0
        val batch = CheckBatch(3) { finished++ }
        batch.leave() // a check whose fix was already there completes inside the starting loop
        batch.leave()
        batch.leave()
        assertEquals(0, finished)
        batch.leave() // the loop's own hold
        assertEquals(1, finished)
    }

    @Test fun `a batch arms only its newest look again, before it finishes`() {
        val order = mutableListOf<String>()
        val batch = CheckBatch(2) { order += "finish" }
        batch.lookAgain(5L) { order += "newer" }
        batch.lookAgain(3L) { order += "older" }
        repeat(3) { batch.leave() }
        assertEquals(listOf("newer", "finish"), order)
    }

    // --- 2026-12-23, and what it must not break ---

    private fun minutes(n: Int) = repeat(n) { sleepBoth(60_000L) }

    /** Moves both clocks: the visit's hold and wait run on the wall clock. */
    private fun sleepBoth(ms: Long) {
        SystemClock.sleep(ms)
        VisitLock.read(context)?.let {
            VisitLock.write(context, it.copy(seenAtMillis = it.seenAtMillis - ms, postedAtMillis = it.postedAtMillis - ms))
        }
        val p = context.getSharedPreferences("swipewise_cooldowns", Context.MODE_PRIVATE)
        p.edit().apply { p.all.forEach { (k, v) -> putLong(k, v as Long - ms) } }.commit()
    }

    /** An ENTER of every store area within reach, then every check it leads to, with the phone at [m]. */
    private fun stopAt(m: Double, accuracy: Float = 10f, speed: Float? = 0.3f, support: Location? = fix(m, accuracy, speed)) {
        enter(support, *plaza.filterValues { Math.abs(it - m) <= 100 }.keys.toTypedArray())
        while (waiting.isNotEmpty()) nextCheck { fix(m, accuracy, speed) }
    }

    @Test fun `quick stops along one plaza each alert, and naming the first again does not`() {
        stopAt(0.0)
        minutes(27)
        stopAt(50.0) // next door: two readings
        minutes(43)
        stopAt(100.0, accuracy = 17f)
        minutes(60)
        stopAt(180.0, accuracy = 11f)
        assertEquals(listOf(listOf("a"), listOf("b"), listOf("c"), listOf("d")), alerts)
        minutes(2)
        stopAt(180.0)
        assertEquals(4, alerts.size)
    }

    /** 2026-12-23: one reading that nobody confirmed held the next two stores for two hours. */
    @Test fun `a store named once and never confirmed blocks nothing`() {
        stopAt(0.0)
        minutes(27)
        enter(null, "b")
        nextCheck { fix(50.0) }
        assertEquals(listOf(listOf("b")), VisitLock.read(context)!!.sightings.map { it.storeIds })
        while (waiting.isNotEmpty()) nextCheck { null } // no fix for its confirmation
        minutes(43)
        stopAt(110.0)
        assertEquals(listOf(listOf("a"), listOf("c")), alerts)
    }

    @Test fun `support measured away from the last alert carries uncertain advice, naming its own store`() {
        stopAt(0.0)
        minutes(60)
        enter(fix(180.0, 17f), "c", "d")
        while (waiting.isNotEmpty()) nextCheck { null }
        assertEquals(listOf(listOf("a"), listOf("d")), alerts)
        assertTrue(notifications.postedMetas.last().approximate)
        assertEquals("d", notifications.postedMetas.last().geofenceId)
        val visit = VisitLock.read(context)!!
        assertTrue(visit.uncertain)
        assertEquals("anchored where the phone was, not at a fence", 17f, visit.accuracyM)
    }

    /** 2026-12-23: a store area holding two shops named both, though the phone was at one. */
    @Test fun `uncertain advice lists the stores at the phone, not everything in the store area`() {
        val all = store.readAll().flatMap { it.options }
        store.clear()
        store.write(MerchantMeta("z", all.filter { it.merchantId == "c" || it.merchantId == "d" }, north(140.0), lng, 100f))
        enter(fix(180.0, 17f), "z")
        while (waiting.isNotEmpty() || attempt("z") != null) {
            val z = attempt("z")!!
            SystemClock.sleep(maxOf(1L, (z.scheduledDueElapsedNanos - SystemClock.elapsedRealtimeNanos()) / 1_000_000L + 1))
            location.nextFix = null
            DwellCheckReceiver().onReceive(context, intent(z))
            location.settle()
        }
        assertEquals(listOf(listOf("d")), alerts)
    }

    @Test fun `support too rough to tell stores apart keeps the store area's list, and never alerts near a visit`() {
        enter(fix(125.0, 70f), "c")
        while (waiting.isNotEmpty()) nextCheck { null }
        assertEquals(listOf(listOf("c")), alerts)
        minutes(60)
        enter(fix(0.0, 70f), "a")
        while (waiting.isNotEmpty()) nextCheck { null }
        assertEquals(1, alerts.size)
    }

    @Test fun `a verified stop corrects a wrong uncertain alert at once`() {
        enter(fix(180.0, 20f), "d")
        while (waiting.isNotEmpty()) nextCheck { null }
        minutes(1)
        stopAt(92.0, accuracy = 8f)
        assertEquals(listOf(listOf("d"), listOf("c")), alerts)
        assertTrue(!VisitLock.read(context)!!.uncertain)
    }

    @Test fun `another store alerts from five minutes after the last alert, not in the first burst`() {
        stopAt(0.0)
        minutes(4)
        enter(null, "c")
        nextCheck { fix(100.0) }
        assertEquals("the first reading only looks again", 1, alerts.size)
        DwellAlarms.cancelAll(context)
        minutes(5)
        enter(null, "c")
        nextCheck { fix(100.0) }
        assertEquals(listOf(listOf("a"), listOf("c")), alerts)
    }

    /** 90 minutes in one seat: the store areas flap and the fix drifts 50 m, alone or for a moment. */
    @Test fun `a long sit-down with drift alerts once`() {
        stopAt(0.0)
        repeat(18) { i ->
            minutes(5)
            enter(null, "a", "b", "c")
            var look = 0
            while (waiting.isNotEmpty()) nextCheck { if (look++ == 0 && i % 3 != 2) fix(50.0, 12f) else fix(2.0, 12f) }
        }
        assertEquals(listOf(listOf("a")), alerts)
    }

    @Test fun `one jump past away alerts at most once, and the first store does not answer back within 30 min`() {
        stopAt(0.0)
        minutes(10)
        enter(null, "c")
        nextCheck { fix(100.0) }
        assertEquals(2, alerts.size)
        repeat(3) { minutes(5); stopAt(0.0) }
        assertEquals(2, alerts.size)
    }

    @Test fun `the far end of a big store and a supermarket without a footprint stay silent`() {
        store.clear()
        write("a", 0.0, footprint = 80.0)
        write("d", 125.0)
        stopAt(0.0)
        minutes(25)
        enter(null, "d")
        nextCheck { fix(120.0) }
        assertEquals(1, alerts.size)
        store.clear()
        CooldownStore.clear(context)
        resetArrivalPersistence(context)
        write("a", 0.0)
        write("c", 80.0)
        stopAt(0.0)
        minutes(25)
        enter(null, "c")
        nextCheck { fix(68.0) }
        assertEquals(2, alerts.size)
    }

    @Test fun `walking past at 1,3 mps never alerts`() {
        stopAt(0.0)
        minutes(25)
        stopAt(100.0, speed = 1.3f)
        assertEquals(1, alerts.size)
    }

    @Test fun `a dense street keeps two stable readings, however far`() {
        store.clear()
        write("a", 0.0, dense = true)
        write("c", 100.0, dense = true)
        VisitLock.write(context, visitAt(lat, lng, "a", fence = "a", atMillis = System.currentTimeMillis() - 30 * 60_000L))
        enter(fix(100.0, speed = 0.1f), "c")
        nextCheck { fix(100.0, speed = 0.1f) }
        assertTrue(alerts.isEmpty())
        while (waiting.isNotEmpty()) nextCheck { fix(100.0, speed = 0.1f) }
        assertEquals(listOf(listOf("c")), alerts)
    }

    @Test fun `the first store alerts again after 30 min once left for one further on, not for one next door`() {
        stopAt(0.0)
        minutes(10)
        stopAt(100.0)
        minutes(25)
        stopAt(0.0)
        assertEquals(listOf(listOf("a"), listOf("c"), listOf("a")), alerts)
        store.clear()
        CooldownStore.clear(context)
        resetArrivalPersistence(context)
        notifications.postedMetas.clear()
        write("a", 0.0)
        write("b", 40.0)
        stopAt(0.0)
        minutes(10)
        stopAt(40.0, accuracy = 14f)
        minutes(25)
        stopAt(0.0)
        assertEquals("one building, two doors", listOf(listOf("a"), listOf("b")), alerts)
    }

    /** One fix seen by several checks is one reading, whichever store area it came from. */
    @Test fun `a batch naming the store next door arms one confirmation, on that store's area`() {
        stopAt(0.0)
        minutes(10)
        enter(null, "a", "b", "c")
        nextCheck { fix(50.0) }
        assertEquals(listOf("b"), waiting.map { it.geofenceId })
        assertTrue(waiting.single().confirmation)
        assertEquals(VisitLock.read(context)!!.sightings.single().fix.elapsedRealtimeNanos, waiting.single().sightingNanos)
        assertEquals(1, alerts.size)
        nextCheck { fix(50.0) }
        assertEquals(listOf(listOf("a"), listOf("b")), alerts)
    }

    @Test fun `a blurry first look is made good by its confirmation and that one's recheck`() {
        stopAt(0.0)
        minutes(10)
        enter(null, "b")
        nextCheck { fix(50.0, 30f) }
        nextCheck { fix(50.0) }
        assertEquals("the first sharp reading", 1, alerts.size)
        nextCheck { fix(50.0) }
        assertEquals(listOf(listOf("a"), listOf("b")), alerts)
    }

    /** Checks that got no usable fix, over and over, change nothing a later check could see. */
    @Test fun `checks that learn nothing leave the visit exactly as it was`() {
        stopAt(0.0)
        minutes(6)
        enter(null, "b")
        nextCheck { fix(50.0) }
        val before = VisitLock.read(context)
        val stored = context.getSharedPreferences("swipewise_visit_lock", Context.MODE_PRIVATE).all.toString()
        val rng = java.util.Random(7)
        repeat(40) {
            enter(null, *plaza.keys.filter { rng.nextBoolean() }.toTypedArray())
            if (waiting.isNotEmpty()) nextCheck { listOf(null, fix(50.0, 200f), fix(100.0, ageMs = 200_000)).let { l -> l[rng.nextInt(l.size)] } }
        }
        assertEquals(before, VisitLock.read(context))
        assertEquals(stored, context.getSharedPreferences("swipewise_visit_lock", Context.MODE_PRIVATE).all.toString())
        assertEquals(1, alerts.size)
    }

    /** One check of the batch asked for a second look, and another is still looking when alerts end. */
    @Test fun `no second look is armed once its store area is gone or another account signed in`() {
        val ends = mapOf<String, () -> Unit>(
            "signed out" to { GeofencePlugin.incrementAccountEpoch(context); store.clear() },
            "signed out, areas not cleared yet" to { GeofencePlugin.incrementAccountEpoch(context) },
            "area removed" to { store.remove("b") },
            "area replaced" to { write("b", 55.0) },
            "nothing changed" to {},
        )
        for ((name, end) in ends) {
            DwellAlarms.clearAll(context)
            store.clear()
            plaza.forEach { (id, m) -> write(id, m) }
            var armed = 0
            val batch = CheckBatch(1) {}
            val look = DwellCheckReceiver.secondLook(context, store.read("b")!!, SystemClock.elapsedRealtimeNanos())
            batch.lookAgain(1L) { look(); armed = if (attempt("b") != null) 1 else 0 }
            batch.leave()
            end()
            batch.leave()
            assertEquals(name, if (name == "nothing changed") 1 else 0, armed)
        }
    }

    /** The rules of the store's own area apply, whichever overlapping area's check found it. */
    @Test fun `an ordinary area's check judges a store of a dense area by the dense rules`() {
        write("c", 100.0, dense = true)
        VisitLock.write(context, visitAt(lat, lng, "a", fence = "a", atMillis = System.currentTimeMillis() - 30 * 60_000L))
        enter(null, "b")
        nextCheck { fix(100.0, speed = 0.1f) }
        assertTrue("one look is enough only at an ordinary store", alerts.isEmpty())
        val second = attempt("c")!!
        assertTrue(second.confirmation)
        assertEquals("the dense wait", 30_000_000_000L, second.scheduledDueElapsedNanos - second.createdAtElapsedNanos)
        while (waiting.isNotEmpty()) nextCheck { fix(100.0, speed = 0.1f) }
        assertEquals(listOf(listOf("c")), alerts)
    }

    @Test fun `signing out while a batch is looking writes nothing`() {
        enter(fix(0.0), "a", "b")
        location.holdCallback = true
        nextCheck { null }
        GeofencePlugin.incrementAccountEpoch(context)
        location.heldSuccessCallback!!.invoke(fix(0.0))
        assertTrue(alerts.isEmpty())
        assertNull(VisitLock.read(context))
    }
}
