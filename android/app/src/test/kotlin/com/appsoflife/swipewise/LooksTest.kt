package com.appsoflife.swipewise

import android.app.AlarmManager
import android.content.Context
import android.content.Intent
import android.location.Location
import android.os.SystemClock
import androidx.work.NetworkType
import com.google.android.gms.location.ActivityTransition
import com.google.android.gms.location.ActivityTransitionEvent
import com.google.android.gms.location.DetectedActivity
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
import org.robolectric.shadows.ShadowAlarmManager
import org.robolectric.shadows.ShadowLooper

/** Leaving the fenced area on wheels: when the stores ahead are registered, for free or by a search. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LooksTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val location = FakeLocationProvider()
    private val steps by lazy { FakeSteps(context) }
    /** The runs asked for: "saved" is free, "search" may pay. */
    private val runs = mutableListOf<String>()
    private val originalEnqueue = ReregisterScheduler.enqueueUniqueWork

    @Before fun setUp() {
        SystemClock.sleep(1_000_000L)
        BootIdentity.testBootCount = 1
        GeofencePlugin.accountEpoch = 1
        shadowOf(context as android.app.Application)
            .grantPermissions("android.permission.ACCESS_COARSE_LOCATION", "android.permission.ACCESS_FINE_LOCATION")
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        for (name in listOf("swipewise_reregister", "swipewise_recent_motion"))
            context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
        resetArrivalPersistence(context)
        ActivityState.clear(context)
        ReregisterScheduler.enqueueUniqueWork = { _, name, _, request ->
            val saved = request.workSpec.input.getBoolean(ReregisterScheduler.SAVED_ONLY, false)
            assertEquals("a free run waits for no network", if (saved) NetworkType.NOT_REQUIRED else NetworkType.CONNECTED,
                request.workSpec.constraints.requiredNetworkType)
            assertEquals(if (saved) ReregisterScheduler.SAVED_WORK else ReregisterScheduler.UNIQUE_WORK, name)
            runs += if (saved) "saved" else "search"
        }
        steps.install()
        location.install()
    }

    @After fun tearDown() {
        location.uninstall()
        ReregisterScheduler.enqueueUniqueWork = originalEnqueue
        steps.uninstall()
        ShadowAlarmManager.setCanScheduleExactAlarms(false)
        BootIdentity.testBootCount = null
    }

    private fun fix(speed: Float? = null, accuracy: Float = 8f, ageMs: Long = 0L, dLat: Double = 0.0) = Location("fused").apply {
        latitude = 10.0 + dLat; longitude = 20.0; this.accuracy = accuracy
        if (speed != null) this.speed = speed
        elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos() - ageMs * 1_000_000L
    }

    private fun boundaryExit(triggering: Location?) {
        val exit = Intent().putExtra("com.google.android.location.intent.extra.transition", Geofence.GEOFENCE_TRANSITION_EXIT)
            .putExtra("com.google.android.location.intent.extra.geofence_list", ArrayList<ByteArray>())
        if (triggering != null) exit.putExtra("com.google.android.location.intent.extra.triggering_location", triggering)
        BoundaryGeofenceReceiver().onReceive(context, exit)
    }

    private fun alarm() = shadowOf(context.getSystemService(Context.ALARM_SERVICE) as AlarmManager).scheduledAlarms.singleOrNull {
        it.operation?.let { op -> shadowOf(op).savedIntent }?.component?.className == LookReceiver::class.java.name
    }
    private fun nextInS() = alarm()?.let { (it.triggerAtMs - SystemClock.elapsedRealtime() + 500) / 1000 }

    /** Runs the next look when it is due; [at] is what the provider answers, sampled then. */
    private fun look(asIs: Boolean = false, at: Location?) {
        SystemClock.sleep(maxOf(0L, alarm()!!.triggerAtMs - SystemClock.elapsedRealtime()))
        location.nextFix = if (asIs) at else at?.apply { elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos() }
        deliver()
        location.settle()
    }
    private fun deliver() {
        LookReceiver().onReceive(context, Intent(context, LookReceiver::class.java))
        ShadowLooper.idleMainLooper()
    }

    private fun activity(type: Int, transition: Int = ActivityTransition.ACTIVITY_TRANSITION_ENTER, agoMs: Long = 1) {
        val now = SystemClock.elapsedRealtimeNanos()
        ActivityTransitionReceiver().handleTransitions(context, listOf(ActivityTransitionEvent(type, transition, now - agoMs * 1_000_000L)), now)
    }
    private fun registered() = assertTrue(PendingReregister.complete(context, PendingReregister.generation(context)))
    private fun searchedAgo(ms: Long) = SearchLimit.ended(context, searched = true, nowMillis = SystemClock.elapsedRealtime() - ms)
    private fun fallback() {
        SystemClock.sleep(maxOf(0L, PendingReregister.due(context) - SystemClock.elapsedRealtime()))
        ReregisterFallbackReceiver().onReceive(context, Intent())
    }

    // --- leaving ---

    @Test fun `a car-speed EXIT owes the stores and looks in 60 s, whatever was searched and whatever AR says`() {
        for (name in listOf("nothing before", "searched a minute ago", "AR driving")) {
            Looks.clear(context)
            if (name == "searched a minute ago") searchedAgo(60_000)
            if (name == "AR driving") activity(DetectedActivity.IN_VEHICLE)
            boundaryExit(fix(speed = 18f))
            assertEquals(name, emptyList<String>(), runs)
            assertTrue(name, PendingReregister.isPending(context))
            assertEquals(name, 60L, nextInS())
        }
    }

    @Test fun `AR driving starts looks also when the EXIT has no usable fix`() {
        activity(DetectedActivity.IN_VEHICLE)
        boundaryExit(null)
        assertEquals(emptyList<String>(), runs)
        assertEquals(60L, nextInS())
    }

    @Test fun `an EXIT on foot searches at once, and only from the saved list within 5 min of a search`() {
        boundaryExit(fix(speed = 1.5f))
        assertEquals(listOf("search"), runs)
        assertNull(alarm())
        SystemClock.sleep(59_000)
        boundaryExit(fix(speed = 1.5f))
        assertEquals("not within a minute of the last run", 1, runs.size)
        SystemClock.sleep(1_000)
        boundaryExit(fix(speed = 1.5f))
        assertEquals(listOf("search", "saved"), runs)
        assertEquals("the search stays owed until it is allowed", 240L,
            (PendingReregister.due(context) - SystemClock.elapsedRealtime()) / 1000)
        fallback()
        assertEquals(listOf("search", "saved", "search"), runs)
    }

    /** 2026-12-23: Android delivered an EXIT 51 s late, when the car had parked. */
    @Test fun `a late car-speed EXIT is looked at 60 s after it was taken, not after it came`() {
        boundaryExit(fix(speed = 18f, ageMs = 51_000))
        assertEquals(9L, nextInS())
        boundaryExit(fix(speed = 18f, ageMs = 100_000))
        assertEquals(0L, nextInS())
    }

    @Test fun `an EXIT that is already slow is the first look`() {
        RecentMotionStore.observe(context, fix(speed = 15f, ageMs = 20_000).observation())
        boundaryExit(fix(speed = 6f))
        assertEquals(listOf("saved"), runs)
        assertEquals(20L, nextInS())
    }

    // --- slowing down ---

    /** 2026-12-26: 6 m/s, turning in at a store that had been saved that afternoon, and never fenced. */
    @Test fun `the first look below 8 mps registers the saved stores around it, right after a search too`() {
        searchedAgo(30_000)
        boundaryExit(fix(speed = 18f))
        look(at = fix(speed = 15f, dLat = 0.005))
        look(at = fix(speed = 8f, dLat = 0.005))
        assertEquals(emptyList<String>(), runs)
        look(at = fix(speed = 6f, dLat = 0.01))
        assertEquals(listOf("saved"), runs)
        assertEquals(10.01, Looks.place(context)!!.lat, 0.0)
        registered()
        assertNull("done", alarm())
        assertNull(Looks.place(context))
    }

    @Test fun `not in the saved list, it searches 20 s later while still slow, standing or indoors`() {
        for (second in listOf(fix(speed = 7.9f), fix(speed = 0f), null, fix(), fix(speed = 0f, accuracy = 80f))) {
            runs.clear()
            Looks.clear(context)
            context.getSharedPreferences("swipewise_reregister", Context.MODE_PRIVATE).edit().clear().commit()
            boundaryExit(fix(speed = 18f))
            look(at = fix(speed = 3f, dLat = 0.01))
            assertEquals(listOf("saved"), runs)
            assertEquals(20L, nextInS())
            look(at = second)
            assertEquals("speed=${second?.speed}", listOf("saved", "search"), runs)
            assertEquals("around the slow fix", if (second != null && second.hasSpeed() && second.accuracy < 50) 10.0 else 10.01,
                Looks.place(context)!!.lat, 0.0)
        }
    }

    @Test fun `a red light that turned green buys nothing`() {
        boundaryExit(fix(speed = 18f))
        look(at = fix(speed = 0f))
        look(at = fix(speed = 14f))
        assertEquals(listOf("saved"), runs)
        assertNull("the slow place is behind", Looks.place(context))
        assertEquals(60L, nextInS())
        look(at = null)
        assertEquals("no fix after a car speed says nothing", listOf("saved"), runs)
    }

    @Test fun `within 5 min of a search a slow car gets the saved list once a minute, and the search after`() {
        searchedAgo(60_000)
        boundaryExit(fix(speed = 18f))
        look(at = fix(speed = 0f))       // 60 s
        look(at = fix(speed = 0f))       // 80 s: too soon again
        assertEquals(listOf("saved"), runs)
        look(at = fix(speed = 0f))       // 140 s
        assertEquals(listOf("saved", "saved"), runs)
        look(at = fix(speed = 0f))       // 200 s
        look(at = fix(speed = 0f))       // 260 s: 5 min 20 s after the search
        assertEquals(listOf("saved", "saved", "saved", "search"), runs)
    }

    @Test fun `steps prove the arrival, so the first look may search`() {
        boundaryExit(fix(speed = 18f))
        look(at = fix(speed = 15f))
        look(at = null)
        assertEquals("indoors at once, without a slow look", emptyList<String>(), runs)
        steps.walked += 9
        look(at = null)
        assertEquals(emptyList<String>(), runs)
        steps.walked += 1
        look(at = null)
        assertEquals(listOf("search"), runs)
        assertNull("the run finds the place itself", Looks.place(context))
    }

    /** The look that still sees the car roll in, then the walk to the door. */
    @Test fun `steps count from the reading of the look that last saw wheels`() {
        steps.walked = 40 // before the drive
        boundaryExit(fix(speed = 18f))
        steps.walked += 3
        val release = lookHeld()
        SystemClock.sleep(4_000) // its fix comes after its reading
        release(fix(speed = 9f))
        steps.walked += 10
        look(at = null)
        assertEquals(listOf("search"), runs)
    }

    @Test fun `without steps the wheels expire after 2 min, with them after 15`() {
        steps.readable = false
        boundaryExit(fix(speed = 18f))
        look(at = null)
        assertEquals("about a minute", emptyList<String>(), runs)
        look(at = null)
        assertEquals("more than two", listOf("search"), runs)
    }

    @Test fun `ten looks that see no drive are enough, one that does starts the count again`() {
        boundaryExit(fix(speed = 18f))
        repeat(9) { look(at = null) }
        look(at = fix(speed = 25f))
        repeat(9) { look(at = null) }
        assertEquals(60L, nextInS())
        look(at = null)
        assertNull(alarm())
        assertTrue("the fallback alarm still owes them", PendingReregister.isPending(context))
        SystemClock.sleep(5 * 60_000)
        fallback()
        assertEquals("15 min of nothing newer is no wheels", listOf("search"), runs)
    }

    // 2026-12-24: ten looks in all ended mid-drive, and the next search came 7 min late.
    @Test fun `a long drive keeps its looks, for 2 hours`() {
        boundaryExit(fix(speed = 18f))
        repeat(119) { look(at = fix(speed = 25f)) }
        assertEquals(60L, nextInS())
        val calls = location.callCount
        look(at = fix(speed = 25f))
        assertEquals("no more fixes", calls, location.callCount)
        assertNull(alarm())
        fallback()
        assertEquals("still on wheels: it looks again instead of fencing the road", emptyList<String>(), runs)
        assertEquals(60L, nextInS())
    }

    /** Battery Saver allows 72 alarms an hour, which the checks and the quiet alert need too. */
    @Test fun `under Battery Saver it looks every 2 min, unless the battery use is unrestricted`() {
        val power = shadowOf(context.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager)
        power.setIsPowerSaveMode(true)
        boundaryExit(fix(speed = 18f))
        assertEquals(120L, nextInS())
        look(at = fix(speed = 18f))
        assertEquals(120L, nextInS())
        look(at = null)
        assertEquals(120L, nextInS())
        look(at = fix(speed = 0f))
        assertEquals("a slow one is still followed at once", 20L, nextInS())
        power.setIgnoringBatteryOptimizations(context.packageName, true)
        boundaryExit(fix(speed = 18f))
        assertEquals(60L, nextInS())
    }

    // --- activity recognition ---

    @Test fun `AR runs the same step earlier and never stops the looks`() {
        boundaryExit(fix(speed = 18f))
        SystemClock.sleep(10_000)
        activity(DetectedActivity.IN_VEHICLE)
        assertEquals("the looks go on", 50L, nextInS())
        SystemClock.sleep(2_000)
        activity(DetectedActivity.STILL)
        assertEquals("standing: the saved list", listOf("saved"), runs)
        SystemClock.sleep(3_000)
        activity(DetectedActivity.WALKING)
        assertEquals("walking: a search", listOf("saved", "search"), runs)
        assertEquals("until they are registered", 45L, nextInS())
    }

    @Test fun `an old AR event delivered again registers nothing`() {
        boundaryExit(fix(speed = 18f))
        activity(DetectedActivity.WALKING, agoMs = 60_000)
        assertEquals(emptyList<String>(), runs)
    }

    /** AR died mid-drive: its "in vehicle" used to hold everything back for 2 h. */
    @Test fun `a slow look outweighs an older AR drive`() {
        boundaryExit(fix(speed = 18f))
        activity(DetectedActivity.IN_VEHICLE)
        look(at = fix(speed = 0f))
        assertEquals(listOf("saved"), runs)
    }

    // --- failures, races, restarts ---

    @Test fun `a failed search waits out its backoff, a new area does not`() {
        boundaryExit(fix(speed = 18f))
        look(at = fix(speed = 0f))
        look(at = fix(speed = 0f))
        assertEquals(listOf("saved", "search"), runs)
        PendingReregister.retryLater(context, PendingReregister.generation(context))
        repeat(3) { look(at = fix(speed = 0f)) }
        assertEquals("the saved list is free, at most once a minute", listOf("saved", "search") + List(3) { "saved" }, runs)
        repeat(3) { PendingReregister.retryLater(context, PendingReregister.generation(context)) }
        SystemClock.sleep(SearchLimit.COOLDOWN_MS)
        look(at = fix(speed = 0f))
        assertEquals("the search waits its 60 min, not only the 5", List(4) { "saved" }, runs.drop(2))
        boundaryExit(fix(speed = 18f))
        look(at = fix(speed = 0f))
        look(at = fix(speed = 0f))
        assertEquals(listOf("saved", "search"), runs.drop(6))
    }

    @Test fun `a car speed ends the backoff of the search that failed before this drive`() {
        boundaryExit(fix(speed = 18f))
        look(at = fix(speed = 0f))
        look(at = fix(speed = 0f))
        repeat(3) { PendingReregister.retryLater(context, PendingReregister.generation(context)) }
        SystemClock.sleep(SearchLimit.COOLDOWN_MS)
        look(at = fix(speed = 7f))
        look(at = fix(speed = 0f))
        assertEquals("slow traffic is no drive", listOf("saved", "search", "saved", "saved"), runs)
        look(at = fix(speed = 15f))
        look(at = fix(speed = 0f))
        look(at = fix(speed = 0f))
        assertEquals(listOf("saved", "search"), runs.drop(4))
    }

    /** The alarm may come while the car waits at a light: no proof, no paid search. */
    @Test fun `the fallback at a red light uses the saved list and leaves the search to the looks`() {
        PendingReregister.request(context, 1_000)
        RecentMotionStore.observe(context, fix(speed = 15f, ageMs = 30_000).observation())
        RecentMotionStore.observe(context, fix(speed = 0f).observation())
        fallback()
        assertEquals(listOf("saved"), runs)
        assertEquals(60L, nextInS())
        assertEquals("and comes again", SearchLimit.COOLDOWN_MS, PendingReregister.due(context) - SystemClock.elapsedRealtime())
        look(at = fix(speed = 0f))
        look(at = fix(speed = 0f))
        assertEquals(listOf("saved", "saved", "search"), runs)
    }

    @Test fun `only a new accepted fix is a look`() {
        boundaryExit(fix(speed = 18f))
        val slow = fix(speed = 15f)
        look(at = slow)
        look(asIs = true, at = Location(slow).apply { speed = 0f }) // the same sample again
        look(at = fix(speed = 0f, accuracy = 80f))
        assertEquals(emptyList<String>(), runs)
    }

    @Test fun `a look without location permission ends them`() {
        boundaryExit(fix(speed = 18f))
        location.shouldFail = true
        location.failureException = SecurityException("revoked")
        look(at = null)
        assertNull(alarm())
        assertEquals(emptyList<String>(), runs)
    }

    private fun lookHeld(): (Location) -> Unit {
        SystemClock.sleep(maxOf(0L, alarm()!!.triggerAtMs - SystemClock.elapsedRealtime()))
        location.holdCallback = true
        deliver()
        val release = location.heldSuccessCallback!!
        location.holdCallback = false
        return { fix -> release(fix.apply { elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos() }) }
    }

    @Test fun `the next look is armed before this one ends, in case the process dies`() {
        boundaryExit(fix(speed = 18f))
        lookHeld()
        assertEquals(60L, nextInS())
    }

    @Test fun `a new EXIT, a registration or a sign-out while a look waits for its fix makes it say nothing`() {
        boundaryExit(fix(speed = 18f))
        var release = lookHeld()
        boundaryExit(fix(speed = 20f))
        release(fix(speed = 0f))
        assertEquals(emptyList<String>(), runs)
        assertEquals(60L, nextInS())

        release = lookHeld()
        registered()
        release(fix(speed = 0f))
        assertEquals(emptyList<String>(), runs)
        assertNull(alarm())

        boundaryExit(fix(speed = 18f))
        release = lookHeld()
        GeofencePlugin.incrementAccountEpoch(context)
        release(fix(speed = 15f))
        assertEquals(emptyList<String>(), runs)
        assertEquals("nothing kept for the next account", 0L, RecentMotionStore.latest(context))
    }

    @Test fun `a reboot or another account ends them`() {
        for (change in listOf({ BootIdentity.testBootCount = 2 }, { GeofencePlugin.incrementAccountEpoch(context); Unit })) {
            boundaryExit(fix(speed = 18f))
            change()
            look(at = fix(speed = 0f))
            assertNull(alarm())
            assertEquals(emptyList<String>(), runs)
        }
    }

    @Test fun `a partial registration ends them too, unless a newer request is owed`() {
        boundaryExit(fix(speed = 18f))
        val served = PendingReregister.generation(context)
        PendingReregister.request(context, SearchLimit.COOLDOWN_MS)
        PendingReregister.registeredPartly(context, served)
        assertEquals(60L, nextInS())
        PendingReregister.registeredPartly(context, PendingReregister.generation(context))
        assertNull(alarm())
        assertTrue(PendingReregister.isPending(context))
    }

    @Test fun `without exact alarms it still looks, when Android lets it`() {
        ShadowAlarmManager.setCanScheduleExactAlarms(false)
        boundaryExit(fix(speed = 18f))
        assertEquals(60L, nextInS())
    }

    @Test fun `the place of a slow look is forgotten after 2 min`() {
        boundaryExit(fix(speed = 18f))
        look(at = fix(speed = 3f))
        SystemClock.sleep(120_000)
        assertEquals(10.0, Looks.place(context)!!.lat, 0.0)
        SystemClock.sleep(1_000)
        assertNull("a run held back by the network looks for itself", Looks.place(context))
    }

    @Test fun `a look's fix can end the visit`() {
        val anchor = fix(speed = 0f, ageMs = 5_000L)
        VisitLock.write(context, VisitLock.anchored(anchor.observation(), System.currentTimeMillis(), "fence",
            listOf(MerchantOption("a", "Synthetic A", "Retail", "Card", 1.0)), uncertain = false))
        PendingReregister.request(context, SearchLimit.COOLDOWN_MS)
        Looks.start(context, null)
        look(at = fix(speed = 12f))
        assertTrue(VisitLock.read(context)!!.departed)
    }
}
