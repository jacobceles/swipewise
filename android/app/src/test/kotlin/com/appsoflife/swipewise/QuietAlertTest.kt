package com.appsoflife.swipewise

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.location.Location
import android.os.SystemClock
import com.google.android.gms.location.ActivityTransition
import com.google.android.gms.location.ActivityTransitionEvent
import com.google.android.gms.location.DetectedActivity
import com.google.android.gms.location.Geofence
import com.google.android.gms.location.GeofencingClient
import com.google.android.gms.tasks.Tasks
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import java.io.File
import java.lang.reflect.Proxy
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowAlarmManager
import org.robolectric.shadows.ShadowLooper

/**
 * An alert after wheels waits quietly and buzzes once the phone has arrived, unless it drove off.
 * Receiver level, with the real notification. Synthetic stores on one line, in metres north, and
 * relative times only.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class QuietAlertTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val nm get() = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    private val store get() = GeofenceMetadataStore(context)
    private val location = FakeLocationProvider()
    private val steps by lazy { FakeSteps(context) }
    private lateinit var diagnostics: AuthorizedDiagnosticsFixture
    private val lat = 40.0
    private val lng = -74.0
    private val areas = mapOf("K" to 0.0, "M" to 16.0, "Z" to 400.0)

    private val header = DiagnosticsReport.Availability.UNKNOWN.let { unknown ->
        DiagnosticsController.ReportHeader(71, 17, DiagnosticsReport.Manufacturer.GOOGLE, 34, DiagnosticsReport.Capabilities(
            unknown, unknown, DiagnosticsReport.LocationPermission.UNKNOWN, unknown, unknown, unknown, unknown, unknown))
    }

    /** The real notification, and the names and visit of every post that makes a sound. */
    private val loud = mutableListOf<String>()
    private var quietPosts = 0
    private val owedWhilePosting = mutableListOf<Boolean>()
    private val poster = object : NotificationPoster {
        override fun postDwell(context: Context, meta: MerchantMeta, sampleElapsedMillis: Long) = error("not a dwell attempt")
        override fun postDwell(context: Context, meta: MerchantMeta, sampleElapsedMillis: Long, attemptToken: Long, quiet: Boolean): Boolean {
            if (quiet) quietPosts++ else owedWhilePosting += VisitLock.read(context)?.quiet == true
            return DefaultNotificationPoster.postDwell(context, meta, sampleElapsedMillis, attemptToken, quiet).also {
                if (it && !quiet) loud += meta.options.joinToString("") { o -> o.merchantId }
            }
        }
        override fun updateDwell(context: Context, meta: MerchantMeta, sampleElapsedMillis: Long, attemptToken: Long, quiet: Boolean) =
            DefaultNotificationPoster.updateDwell(context, meta, sampleElapsedMillis, attemptToken, quiet)
    }

    @Before fun setUp() {
        File(context.noBackupFilesDir, "diagnostics-v1.db").delete()
        diagnostics = AuthorizedDiagnosticsFixture(context) { header }
        SystemClock.sleep(10_000_000L)
        BootIdentity.testBootCount = 1
        GeofencePlugin.accountEpoch = 1
        GeofencePlugin.currentAccountEpoch(context)
        AccountState.sync(context, "synthetic-user")
        shadowOf(context as android.app.Application)
            .grantPermissions("android.permission.ACCESS_COARSE_LOCATION", "android.permission.ACCESS_FINE_LOCATION")
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        location.install()
        steps.install()
        DwellCheckReceiver.notificationPoster = poster
        NotificationHelper.wallClock = { 1_000_000_000L + SystemClock.elapsedRealtime() }
        fresh()
    }

    @After fun tearDown() {
        DwellAlarms.clearAll(context)
        AlertFeedback.clear(context)
        location.uninstall()
        steps.uninstall()
        diagnostics.close()
        DwellCheckReceiver.notificationPoster = DefaultNotificationPoster
        NotificationHelper.wallClock = System::currentTimeMillis
        ShadowAlarmManager.setCanScheduleExactAlarms(false)
        BootIdentity.testBootCount = null
    }

    /** No visit, alert, evidence or alarm; the K, M and Z store areas. */
    private fun fresh(dense: Boolean = false) {
        DwellAlarms.clearAll(context)
        store.clear()
        ActivityState.clear(context)
        AlertFeedback.clear(context)
        context.getSharedPreferences("swipewise_recent_motion", Context.MODE_PRIVATE).edit().clear().commit()
        resetArrivalPersistence(context)
        nm.cancelAll()
        loud.clear()
        quietPosts = 0
        steps.readable = true
        location.shouldFail = false
        location.highAccuracyFix = null
        areas.keys.forEach { write(it, dense = dense) }
    }

    private fun north(m: Double) = lat + m / 111_195.0

    private fun write(id: String, muted: Boolean = false, dense: Boolean = false) = store.write(MerchantMeta(id,
        listOf(MerchantOption(id, "Synthetic $id", "Retail", "Synthetic Card", 3.0, lat = north(areas.getValue(id)), lng = lng,
            muted = muted)), north(areas.getValue(id)), lng, 100f, dense = dense))

    private fun fix(m: Double = 3.0, speed: Float = 0.3f, accuracy: Float = 10f, ageMs: Long = 0) = Location("synthetic").apply {
        latitude = north(m)
        longitude = lng
        this.accuracy = accuracy
        this.speed = speed
        elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos() - ageMs * 1_000_000L
    }

    private fun transition(kind: Int, source: Location?, at: Double = 3.0) = MerchantGeofenceReceiver().handleTransition(context, kind,
        areas.filterValues { Math.abs(it - at) <= 100 }.keys.toList(), source)
    private fun enter(m: Double, source: Location? = fix(m)) = transition(Geofence.GEOFENCE_TRANSITION_ENTER, source, m)

    private val waiting get() = areas.keys.mapNotNull { DwellAlarms.getAttempt(context, it) }.filter { it.phase.isWaiting }

    private fun runChecks(at: () -> Location?) {
        while (true) {
            val due = waiting.minByOrNull { it.scheduledDueElapsedNanos } ?: break
            sleepUntil(due.scheduledDueElapsedNanos / 1_000_000L + 1)
            location.nextFix = at()
            DwellCheckReceiver().onReceive(context, Intent(context, DwellCheckReceiver::class.java).apply {
                action = "com.appsoflife.swipewise.DWELL_CHECK:${due.geofenceId}"
                putExtra("token", due.token)
                putExtra("recheck_index", due.alarmIndex)
            })
            location.settle()
        }
    }

    private fun sleepUntil(ms: Long) = SystemClock.elapsedRealtime().let { if (ms > it) SystemClock.sleep(ms - it) }

    private fun stopAt(m: Double) {
        enter(m)
        runChecks { fix(m) }
    }

    /** An alert for K and M, [carAgoMs] after a fix at [speed]. */
    private fun alertAfterDriving(carAgoMs: Long = 80_000, speed: Float = 12f, accuracy: Float = 10f, parked: () -> Unit = {}) {
        RecentMotionStore.observe(context, fix(-900.0, speed, accuracy).observation())
        SystemClock.sleep(carAgoMs - CHECK_MS)
        parked()
        stopAt(3.0)
        assertEquals("KM", shown())
    }

    private val alarms get() = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
    private fun alarm() = shadowOf(alarms).scheduledAlarms.singleOrNull {
        shadowOf(it.operation!!).savedIntent.component?.className == LookReceiver::class.java.name
    }
    /** When the next tick comes, since the check that posted the alert. */
    private fun nextTickS() = (alarm()!!.triggerAtMs - visit.shownSampleMillis!! + 500) / 1000
    private fun loseAlarm() = alarms.cancel(alarm()!!.operation!!)
    private fun sincePostS() = (SystemClock.elapsedRealtimeNanos() - visit.postedElapsedNanos + 500_000_000L) / 1_000_000_000L

    /** Runs the next tick once it is due (or [lateMs] after), with [at] as the phone's fix. */
    private fun tick(lateMs: Long = 0, at: () -> Location?) {
        sleepUntil(alarm()!!.triggerAtMs + lateMs)
        loseAlarm()
        deliver(at())
        location.settle()
    }
    private fun deliver(fix: Location? = null) {
        location.nextFix = fix
        LookReceiver().onReceive(context, Intent(context, LookReceiver::class.java))
        ShadowLooper.idleMainLooper()
    }

    /** Ticks until the alert buzzed, went or stopped waiting. */
    private fun waitOut(at: () -> Location?) {
        val before = loud.size
        repeat(40) { if (alarm() == null || loud.size > before) return else tick(at = at) }
        error("still ticking")
    }

    /** Runs the deciding tick up to its look, whose fix the returned hand delivers. */
    private fun lookHeld(): (Location?) -> Unit {
        while (sincePostS() < 50) tick { fix() }
        sleepUntil(alarm()!!.triggerAtMs)
        loseAlarm()
        location.holdCallback = true
        deliver()
        val look = location.heldSuccessCallback!!
        location.holdCallback = false
        return { look(it); ShadowLooper.idleMainLooper() }
    }

    private val visit get() = VisitLock.read(context)!!
    private val alert: Notification? get() = nm.activeNotifications.singleOrNull()?.notification
    private fun flag(flag: Int) = alert!!.flags and flag != 0
    private val quiet get() = (alert!!.channelId == NotificationHelper.QUIET_CHANNEL_ID).also {
        assertEquals("not on a watch", it, flag(Notification.FLAG_LOCAL_ONLY))
        assertEquals("not on the lock screen", it, alert!!.visibility == Notification.VISIBILITY_SECRET)
    }
    private fun shown() = visit.shown!!.options.joinToString("") { it.merchantId }.also { names ->
        val options = JSONObject(shadowOf(alert!!.contentIntent).savedIntent.getStringExtra(NotificationHelper.EXTRA_OPTIONS_JSON)!!)
            .getJSONArray("options")
        assertEquals(names, (0 until options.length()).joinToString("") { options.getJSONObject(it).getString("merchant_id") })
    }
    private fun feedbackToken() =
        shadowOf(alert!!.actions[0].actionIntent).savedIntent.getLongExtra(AlertFeedback.EXTRA_TOKEN, 0L)

    private fun assertQuiet(why: String = "") {
        assertTrue(why, quiet)
        assertEquals(why, emptyList<String>(), loud)
        assertTrue(why, visit.quiet)
    }

    private fun assertLoudAtOnce(why: String) {
        assertEquals(why, 1, loud.size)
        assertEquals("$why: posted once", 0, quietPosts)
        assertFalse(why, quiet)
        assertNull(why, alarm())
        assertFalse(why, visit.quiet)
    }

    private fun assertBuzzed(names: String = "KM") {
        assertEquals(listOf(names), loud)
        assertEquals(names, shown())
        assertFalse(quiet)
        assertFalse(flag(Notification.FLAG_ONLY_ALERT_ONCE))
        assertFalse(visit.quiet)
        assertNull(alarm())
        assertEquals("settled before posting", false, owedWhilePosting.last())
    }

    private fun assertWithdrawn(why: String = "") {
        assertNull(why, alert)
        assertTrue(why, visit.departed)
        assertEquals(why, emptyList<String>(), loud)
    }

    private fun activity(type: Int, transition: Int = ActivityTransition.ACTIVITY_TRANSITION_ENTER) {
        SystemClock.sleep(1)
        val now = SystemClock.elapsedRealtimeNanos()
        ActivityTransitionReceiver().handleTransitions(context, listOf(ActivityTransitionEvent(type, transition, now)), now)
    }

    // --- which alerts wait quietly ---

    @Test fun `an alert after a drive waits in the shade only, and looks again in 10 s`() {
        alertAfterDriving()
        assertQuiet()
        val channel = nm.getNotificationChannel(NotificationHelper.QUIET_CHANNEL_ID)
        assertEquals("no icon, no sound", NotificationManager.IMPORTANCE_MIN, channel.importance)
        assertEquals(AlarmManager.ELAPSED_REALTIME_WAKEUP, alarm()!!.type)
        assertEquals(10_000L, alarm()!!.triggerAtMs - visit.postedElapsedNanos / 1_000_000L)
        assertTrue(alarm()!!.isAllowWhileIdle)
        val manifest = File("src/main/AndroidManifest.xml").readText()
        assertTrue("registered", manifest.contains("android:name=\".LookReceiver\""))
        assertEquals("counted once, as today", 1, ArrivalDiagnostics.read(context).lines().count { it == "OUTCOME_POSTED" })
        assertNotNull(CooldownStore(context).lastMerchantNotified("K"))
    }

    @Test fun `wheels in the last 15 min make it wait, and nothing else does`() {
        for ((name, drive) in mapOf(
            "15 min ago" to { alertAfterDriving(14 * 60_000 + 55_000) },
            "4 mps" to { alertAfterDriving(speed = 4f) },
            "25 m" to { alertAfterDriving(accuracy = 25f) },
            "steps can't be read, 119 s ago" to { steps.readable = false; alertAfterDriving(119_000) },
            "AR says in vehicle" to { activity(DetectedActivity.IN_VEHICLE); SystemClock.sleep(20_000); stopAt(3.0) },
            "9 steps" to {
                alertAfterDriving { Arrival.readSteps(context, "probe") {}; ShadowLooper.idleMainLooper(); steps.walked += 9 } },
            "steps, but maybe from before the drive" to { alertAfterDriving { steps.walked += 500 } },
        )) { fresh(); drive(); assertQuiet(name) }
        for ((name, drive) in mapOf(
            "over 15 min ago" to { alertAfterDriving(15 * 60_000 + 5_000) },
            "3.9 mps" to { alertAfterDriving(speed = 3.9f) },
            "26 m" to { alertAfterDriving(accuracy = 26f) },
            "steps can't be read, 121 s ago" to { steps.readable = false; alertAfterDriving(121_000) },
            "10 steps since" to {
                alertAfterDriving { Arrival.readSteps(context, "probe") {}; ShadowLooper.idleMainLooper(); steps.walked += 10 } },
            "walking since" to { alertAfterDriving { activity(DetectedActivity.WALKING) } },
            "left the vehicle since" to {
                alertAfterDriving { activity(DetectedActivity.IN_VEHICLE, ActivityTransition.ACTIVITY_TRANSITION_EXIT) } },
            "no wheels" to { stopAt(3.0) },
        )) { fresh(); drive(); assertLoudAtOnce(name) }
    }

    /** 2026-12-27, a drive-through: two moving checks, then the window. Its looks have their own alarm. */
    @Test fun `a car that stops after two moving checks gets the quiet alert, and the looks for stores go on`() {
        ReregisterScheduler.enqueueOverride = {}
        Looks.start(context, null)
        val search = alarm()!!.triggerAtMs
        enter(3.0, fix(-90.0, 9.5f))
        var checks = 0
        var stoppedMs = 0L
        runChecks {
            if (++checks <= 6) fix(speed = 5f) // K and M are checked together: one fix each round
            else fix(speed = 0f).also { if (stoppedMs == 0L) stoppedMs = SystemClock.elapsedRealtime() }
        }
        assertQuiet()
        assertEquals("the stores are still owed at their time, or a tick comes first", true, alarm()!!.triggerAtMs <= search)
        val postedMs = visit.postedElapsedNanos / 1_000_000L
        assertTrue("at the first look that sees it stand", postedMs - stoppedMs < 1_000)
        try { waitOut { fix() } } finally { ReregisterScheduler.enqueueOverride = null }
        assertEquals(listOf("KM"), loud)
        assertEquals("and after the buzz", true, alarm() != null)
    }

    /** Background ENTERs come late: the fix still says when the phone was in a car. */
    @Test fun `a car-speed fix delivered 40 s late with the ENTER counts by its own time`() {
        enter(3.0, fix(-60.0, 12f, ageMs = 40_000))
        assertEquals("not motion for the arrival rules", 0L, RecentMotionStore.latest(context))
        runChecks { fix() }
        assertQuiet()
    }

    @Test fun `dense and uncertain alerts buzz at once`() {
        fresh(dense = true)
        RecentMotionStore.observe(context, fix(-900.0, 12f, ageMs = 20_000).observation())
        stopAt(3.0)
        assertLoudAtOnce("dense")

        fresh()
        RecentMotionStore.observe(context, fix(-900.0, 12f, ageMs = 20_000).observation())
        enter(3.0)
        runChecks { null }
        assertTrue(visit.uncertain)
        assertLoudAtOnce("uncertain")
    }

    @Test fun `without exact alarms, or with the quiet notifications turned off, it buzzes at once`() {
        ShadowAlarmManager.setCanScheduleExactAlarms(false)
        alertAfterDriving()
        assertLoudAtOnce("no exact alarms")
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        fresh()
        NotificationHelper(context)
        shadowOf(nm).let { nm.getNotificationChannel(NotificationHelper.QUIET_CHANNEL_ID).importance = NotificationManager.IMPORTANCE_NONE }
        alertAfterDriving()
        assertLoudAtOnce("quiet channel blocked")
        nm.getNotificationChannel(NotificationHelper.QUIET_CHANNEL_ID).importance = NotificationManager.IMPORTANCE_MIN
    }

    @Test fun `with store alerts turned off nothing is posted, quietly neither`() {
        NotificationHelper(context)
        val main = nm.getNotificationChannel(NotificationHelper.CHANNEL_ID)
        main.importance = NotificationManager.IMPORTANCE_NONE
        try {
            RecentMotionStore.observe(context, fix(-900.0, 12f).observation())
            SystemClock.sleep(60_000L)
            stopAt(3.0)
            assertNull(alert)
            assertNull(VisitLock.read(context))
            assertNull(alarm())
        } finally {
            main.importance = NotificationManager.IMPORTANCE_HIGH
        }
    }

    @Implements(AlarmManager::class)
    class ThrowingAlarms : ShadowAlarmManager() {
        @Implementation override fun setExactAndAllowWhileIdle(type: Int, triggerAtTime: Long, operation: PendingIntent) =
            throw SecurityException("revoked")
    }

    @Test @Config(shadows = [ThrowingAlarms::class])
    fun `an alarm that cannot be set makes the alert buzz at once`() {
        alertAfterDriving()
        assertEquals(listOf("KM"), loud)
        assertFalse(visit.quiet)
    }

    // --- when it buzzes ---

    @Test fun `standing there buzzes after 60 s, on a fix every 20 s`() {
        alertAfterDriving()
        location.callCount = 0
        val looks = mutableListOf<Long>()
        while (alarm() != null) {
            val before = location.callCount
            tick { fix() }
            if (location.callCount > before) looks += sincePostS()
            if (sincePostS() < 60) assertQuiet("${sincePostS()} s")
        }
        assertEquals(listOf(20L, 40L, 60L), looks)
        assertEquals(60L, sincePostS())
        assertBuzzed()
    }

    @Test fun `a stay that is enough soon after a look gets its own look, not the next in 20 s`() {
        alertAfterDriving()
        SystemClock.sleep(5_000)
        RecentMotionStore.observe(context, fix(speed = 5f).observation())
        waitOut { fix() }
        assertEquals(65L, sincePostS())
        assertBuzzed()
    }

    @Test fun `one that rolled in, or whose steps can't be read, buzzes after 40 s`() {
        RecentMotionStore.observe(context, fix(-900.0, 12f).observation())
        SystemClock.sleep(40_000)
        RecentMotionStore.observe(context, fix(-60.0, 3.5f).observation())
        SystemClock.sleep(15_000)
        RecentMotionStore.observe(context, fix(-10.0, 1.2f).observation())
        SystemClock.sleep(61_000)
        stopAt(3.0)
        assertQuiet()
        waitOut { fix() }
        assertEquals(40L, sincePostS())
        assertBuzzed()

        fresh()
        steps.readable = false
        alertAfterDriving(60_000)
        assertQuiet()
        waitOut { fix() }
        assertEquals(40L, sincePostS())
        assertBuzzed()
    }

    @Test fun `walking in buzzes at the next tick, without a fix`() {
        alertAfterDriving()
        location.callCount = 0
        steps.walked += 9
        tick { fix() }
        assertQuiet("nine")
        steps.walked += 1
        tick { null }
        assertEquals(20L, sincePostS())
        assertEquals(0, location.callCount)
        assertBuzzed()
    }

    @Test fun `AR that says walking or left the vehicle buzzes at once, still does not`() {
        for ((type, transition) in listOf(DetectedActivity.WALKING to ActivityTransition.ACTIVITY_TRANSITION_ENTER,
            DetectedActivity.IN_VEHICLE to ActivityTransition.ACTIVITY_TRANSITION_EXIT)) {
            fresh()
            alertAfterDriving()
            activity(DetectedActivity.STILL)
            assertQuiet("standing at a light is still too")
            activity(type, transition)
            assertBuzzed()
        }
    }

    @Test fun `still there, no fix or no permission buzzes once, as the same alert`() {
        for ((name, look) in mapOf<String, () -> Location?>(
            "slow" to { fix() },
            "no fix" to { null },
            "no permission" to { location.failureException = SecurityException(); location.shouldFail = true; null },
        )) {
            fresh()
            alertAfterDriving()
            val before = visit
            val displayed = alert!!.`when`
            waitOut(look)
            assertBuzzed()
            assertEquals(name, before.copy(quiet = false), visit)
            assertEquals(name, before.attemptToken, feedbackToken())
            assertEquals(name, displayed, alert!!.`when`)
            assertEquals(name, before.shownSampleMillis!! + 30 * 60_000L, SystemClock.elapsedRealtime() + alert!!.timeoutAfter)
        }
        assertEquals("a buzz is no second alert", 3, ArrivalDiagnostics.read(context).lines().count { it == "OUTCOME_POSTED" })
    }

    @Test fun `moving on wheels between the stores starts the stay again`() {
        alertAfterDriving()
        repeat(3) { tick { fix() } }
        tick { fix(20.0, 5f) }
        assertQuiet("40 s")
        repeat(5) { tick { fix(20.0) } }
        assertQuiet("90 s")
        tick { fix(20.0) }
        assertEquals(100L, sincePostS())
        assertBuzzed()
    }

    @Test fun `laps of the parking lot end the fixes after 5 min, and a later check still buzzes`() {
        alertAfterDriving()
        repeat(30) { tick { fix(20.0, 5f) } }
        assertQuiet()
        assertEquals("one more, when the alert expires", 30 * 60L, nextTickS())
        SystemClock.sleep(50_000L)
        stopAt(3.0)
        assertBuzzed()
    }

    // --- when it goes ---

    @Test fun `driving off or far away withdraws the alert without a sound`() {
        for (away in listOf({ fix(60.0, 12f) }, { fix(400.0, 1f) }, { fix(500.0, 12f, accuracy = 80f) })) {
            fresh()
            alertAfterDriving()
            waitOut(away)
            assertTrue("the first look with a fix", sincePostS() in 20..30)
            assertWithdrawn()
            assertNull(alarm())
        }
    }

    @Test fun `slow traffic pulling away withdraws a quiet alert, not a loud one`() {
        alertAfterDriving()
        SystemClock.sleep(9_000L)
        transition(Geofence.GEOFENCE_TRANSITION_EXIT, fix(95.0, 5f))
        assertQuiet("not reliably outside")
        transition(Geofence.GEOFENCE_TRANSITION_EXIT, fix(130.0, 5f, accuracy = 26f))
        assertQuiet("not sharp")
        transition(Geofence.GEOFENCE_TRANSITION_EXIT, fix(130.0, 3.9f))
        assertQuiet("not on wheels")
        transition(Geofence.GEOFENCE_TRANSITION_EXIT, fix(130.0, 4f))
        assertWithdrawn()

        fresh()
        alertAfterDriving()
        SystemClock.sleep(50_000L)
        transition(Geofence.GEOFENCE_TRANSITION_EXIT, fix(130.0, 5f, ageMs = 40_000))
        assertWithdrawn("Android delivers an EXIT late: when it was taken counts")

        fresh()
        stopAt(3.0)
        SystemClock.sleep(9_000L)
        transition(Geofence.GEOFENCE_TRANSITION_EXIT, fix(130.0, 5f))
        assertFalse(visit.departed)
        assertNotNull(alert)
    }

    @Test fun `standing outside the store's area is no stay there, walking still counts`() {
        alertAfterDriving()
        repeat(6) { tick { fix(130.0) } }
        assertQuiet()
        activity(DetectedActivity.STILL)
        assertQuiet("overdue, but not there")
        activity(DetectedActivity.WALKING)
        assertBuzzed()

        for ((name, back) in mapOf<String, () -> Unit>(
            "ENTER" to { enter(3.0) },
            "one drifted fix must not lose the alert" to { tick { fix(3.0) } },
            "a look without a fix says nothing about where" to { tick { null } },
        )) {
            fresh()
            alertAfterDriving()
            repeat(9) { tick { fix(130.0) } }
            assertQuiet(name)
            back()
            assertBuzzed()
        }
    }

    @Test fun `the last tick decides on a fix as new as every other`() {
        alertAfterDriving()
        repeat(29) { tick { fix(130.0) } }
        location.highAccuracyFix = { fix(60.0, 12f) }
        tick { fix(ageMs = 5_000) }
        assertWithdrawn()
    }

    @Test fun `an old fix from outside the store's area does not end the wait`() {
        alertAfterDriving()
        val outside = fix(130.0)
        repeat(5) { tick { null } }
        location.highAccuracyFix = { outside }
        tick { null }
        assertBuzzed()
    }

    @Test fun `a slow fix from before pulling away does not decide the buzz`() {
        alertAfterDriving()
        repeat(5) { tick { fix() } }
        location.highAccuracyFix = { fix(60.0, 12f) }
        tick { fix(ageMs = 5_000) }
        assertWithdrawn()
    }

    @Test fun `a departure between two ticks leaves nothing to do`() {
        alertAfterDriving()
        SystemClock.sleep(9_000L)
        transition(Geofence.GEOFENCE_TRANSITION_EXIT, fix(90.0, 12f))
        assertNull(alert)
        location.callCount = 0
        tick { fix() }
        assertEquals("no look either", 0, location.callCount)
        assertNull(alarm())
        assertEquals(emptyList<String>(), loud)
    }

    // --- marks, corrections, mutes, older phones ---

    @Test fun `an alert restored by Undo while waiting stays quiet and still buzzes`() {
        alertAfterDriving()
        val token = feedbackToken()
        mark()
        assertTrue("the notice is quiet too", quiet)
        SystemClock.sleep(9_500L)
        tick { fix() }
        AlertFeedback.undo(context, token)
        assertQuiet()
        waitOut { fix() }
        assertBuzzed()
        mark()
        assertFalse(quiet)
        AlertFeedback.undo(context, token)
        assertFalse("after the buzz as before", quiet)
        assertEquals(1, loud.size)
    }

    /** Below Android 12 exact alarms need no permission; below 8 there are no channels. */
    @Test @Config(sdk = [24, 30])
    fun `older Android waits quietly and buzzes too`() {
        ShadowAlarmManager.setCanScheduleExactAlarms(false)
        alertAfterDriving()
        assertEquals(emptyList<String>(), loud)
        assertTrue(flag(Notification.FLAG_LOCAL_ONLY))
        @Suppress("DEPRECATION") assertEquals(Notification.PRIORITY_MIN, alert!!.priority)
        assertNull(alert!!.sound)
        assertNull(alert!!.vibrate)
        waitOut { fix() }
        assertEquals(listOf("KM"), loud)
        assertFalse(flag(Notification.FLAG_LOCAL_ONLY))
        @Suppress("DEPRECATION") assertEquals(Notification.PRIORITY_HIGH, alert!!.priority)
        NotificationHelper.cancelDwell(context)
        assertNull(alert)
    }

    @Test fun `a list corrected while waiting stays quiet, and the buzz carries it`() {
        alertAfterDriving()
        stopAt(25.0)
        assertEquals("MK", shown())
        assertQuiet()
        assertTrue(flag(Notification.FLAG_ONLY_ALERT_ONCE))
        waitOut { fix() }
        assertBuzzed("MK")
        stopAt(-10.0)
        assertEquals("K", shown())
        assertFalse("a correction after the buzz is an ordinary one", quiet)
        assertEquals(1, loud.size)
    }

    @Test fun `a dismissed, opened or marked alert does not buzz, even during the look`() {
        val ends = mapOf<String, () -> Unit>(
            "gone" to { NotificationHelper.cancelDwell(context) },
            "marked" to { mark() },
        )
        for ((name, end) in ends) for (duringLook in listOf(false, true)) {
            fresh()
            alertAfterDriving()
            if (duringLook) {
                val look = lookHeld()
                end()
                look(fix())
            } else {
                repeat(5) { tick { fix() } }
                end()
                tick { fix() }
            }
            assertEquals("$name during=$duringLook", emptyList<String>(), loud)
        }
    }

    @Test fun `a first store muted meanwhile gets no buzz, another one is left out`() {
        alertAfterDriving()
        write("K", muted = true)
        waitOut { fix() }
        assertEquals(emptyList<String>(), loud)
        assertFalse(visit.quiet)

        fresh()
        alertAfterDriving()
        write("M", muted = true)
        waitOut { fix() }
        assertBuzzed("K")
    }

    // --- late, lost and repeated alarms ---

    @Test fun `late ticks do not add up, and a very late one still buzzes`() {
        alertAfterDriving()
        repeat(3) { tick(lateMs = 8_000L) { fix() } }
        assertQuiet("54 s")
        tick { fix() }
        assertEquals("not a tick later than it must", 60L, sincePostS())
        assertBuzzed()

        fresh()
        alertAfterDriving()
        tick(lateMs = 7 * 60_000L) { fix() }
        assertBuzzed()

        fresh()
        alertAfterDriving()
        tick(lateMs = 30 * 60_000L) { fix() }
        assertEquals("past the alert's lifetime", emptyList<String>(), loud)
        assertNull(alarm())
    }

    @Test fun `with every alarm lost, a check, an ENTER or an activity buzzes once the stay is over`() {
        for ((name, event) in mapOf(
            "check" to { stopAt(25.0) },
            "ENTER" to { enter(400.0, fix(3.0)) },
            "activity" to { activity(DetectedActivity.STILL) },
        )) {
            fresh()
            alertAfterDriving()
            loseAlarm()
            SystemClock.sleep(20_000L)
            if (name != "check") event()
            assertQuiet(name)
            // The check comes 10 s after its own ENTER, which is still too early.
            SystemClock.sleep(if (name == "check") 32_000L else 41_000L)
            event()
            assertBuzzed(if (name == "check") "MK" else "KM")
            deliver(fix())
            stopAt(3.0)
            assertEquals(name, 1, loud.size)
        }
    }

    @Test fun `a check during the look does not make it buzz twice`() {
        alertAfterDriving()
        repeat(5) { tick { fix() } }
        SystemClock.sleep(200L)
        enter(3.0)
        val look = lookHeld()
        location.nextFix = fix()
        SystemClock.sleep(2_000L)
        val due = waiting.first()
        DwellCheckReceiver().onReceive(context, Intent(context, DwellCheckReceiver::class.java).apply {
            action = "com.appsoflife.swipewise.DWELL_CHECK:${due.geofenceId}"
            putExtra("token", due.token)
            putExtra("recheck_index", 0)
        })
        ShadowLooper.idleMainLooper()
        assertBuzzed()
        look(fix())
        assertEquals(1, loud.size)
    }

    @Test fun `the next tick is armed before the look ends, in case the process dies`() {
        alertAfterDriving()
        lookHeld()
        assertEquals(70L, (alarm()!!.triggerAtMs - visit.postedElapsedNanos / 1_000_000L + 500) / 1000)
        assertQuiet()
        tick { fix() }
        assertBuzzed()
    }

    @Test fun `the receiver finishes its broadcast once, with or without a look`() {
        /** Delivered by the system: an ordered broadcast answers when its receiver has finished. */
        fun fire(): Int {
            var finished = 0
            sleepUntil(alarm()?.triggerAtMs ?: 0L)
            val looks = location.callCount
            context.sendOrderedBroadcast(Intent("synthetic.LOOK").setPackage(context.packageName), null,
                object : BroadcastReceiver() { override fun onReceive(context: Context, intent: Intent) { finished++ } },
                null, 0, null, null)
            ShadowLooper.idleMainLooper()
            if (location.callCount > looks) assertEquals("still looking", 0, finished)
            location.settle()
            ShadowLooper.idleMainLooper()
            return finished
        }
        context.registerReceiver(LookReceiver(), IntentFilter("synthetic.LOOK"), Context.RECEIVER_NOT_EXPORTED)
        assertEquals("nothing waits", 1, fire())
        alertAfterDriving()
        location.nextFix = null
        repeat(6) { assertEquals(1, fire()) }
        assertBuzzed()
    }

    // --- one chain, two owners ---

    @Test fun `a finished registration does not stop the buzz, nor a dismissed alert the search`() {
        ReregisterScheduler.enqueueOverride = {}
        try {
            alertAfterDriving()
            PendingReregister.request(context, SearchLimit.COOLDOWN_MS)
            Looks.start(context, null)
            tick { fix() }
            PendingReregister.complete(context, PendingReregister.generation(context))
            waitOut { fix() }
            assertBuzzed()

            fresh()
            alertAfterDriving()
            PendingReregister.request(context, SearchLimit.COOLDOWN_MS)
            Looks.start(context, null)
            val searchAt = SystemClock.elapsedRealtime() + 60_000
            NotificationHelper.cancelDwell(context)
            tick { fix() }
            assertEquals("only the search is left", searchAt, alarm()!!.triggerAtMs)
        } finally {
            ReregisterScheduler.enqueueOverride = null
        }
    }

    // --- what a report says about it ---

    /** Each alert's `buzz` in the newest report, frozen now; empty when that made none. */
    private fun reported(): List<String> = reportedAlerts().map { it.optString("buzz", "absent") }

    private fun reportedAlerts(): List<JSONObject> {
        if (DiagnosticsController.get(context).freezePendingReports(header) == 0) return emptyList()
        return DiagnosticsDatabase(context).use { db ->
            db.readableDatabase.rawQuery("SELECT payload FROM outbox ORDER BY rowid DESC LIMIT 1", null).use {
                it.moveToFirst()
                val attempts = JSONObject(String(it.getBlob(0), Charsets.UTF_8)).getJSONObject("content").getJSONArray("attempts")
                (0 until attempts.length()).map(attempts::getJSONObject).filter { a -> a.getString("notification") == "submitted" }
            }
        }
    }

    /** One alert after driving, [then] what happens to it, and the ending its report carries. */
    private fun endingOf(then: () -> Unit): String {
        fresh()
        alertAfterDriving()
        assertEquals("held until its buzz ended", emptyList<String>(), reported())
        then()
        return reported().single()
    }

    /** [waitOut], whose deciding tick comes [lateMs] late. */
    private fun decideLate(lateMs: Long) {
        repeat(5) { tick { fix() } }
        tick(lateMs) { fix() }
    }

    private fun exit(speed: Float = 12f) = transition(Geofence.GEOFENCE_TRANSITION_EXIT, fix(90.0, speed))
    private fun mark() = AlertFeedbackReceiver().onReceive(context, shadowOf(alert!!.actions[0].actionIntent).savedIntent)

    @Test fun `a report says buzzed for a tick on time, late when it started over 10 s after the stay`() {
        assertEquals("buzzed", endingOf { waitOut { fix() } })
        assertEquals("walked in", "buzzed", endingOf { steps.walked += 10; tick { null } })
        assertEquals("the look's 8 s are not late", "buzzed", endingOf {
            val look = lookHeld()
            SystemClock.sleep(8_000L)
            look(fix())
            assertEquals(1, loud.size)
        })
        assertEquals("buzzed", endingOf { decideLate(9_900L) })
        assertEquals("buzzed_late", endingOf { decideLate(10_100L) })
        assertEquals("by a later check", "buzzed_late", endingOf {
            loseAlarm()
            SystemClock.sleep(75_000L)
            stopAt(3.0)
            assertBuzzed()
        })
    }

    /** The last alert's proof, steps readable, activity silent and rolled in, as its report says them. */
    private fun arrivalReported() = reportedAlerts().single().let { a ->
        listOf("arrivalProof", "stepsReadable", "activitySilent", "rolledIn").map { a.opt(it) }
    }

    @Test fun `a report says what showed the arrival of a quiet alert`() {
        fun after(prepare: () -> Unit = {}, then: () -> Unit): List<Any?> {
            fresh()
            prepare()
            alertAfterDriving()
            then()
            return arrivalReported()
        }
        assertEquals("stayed", listOf("stayed", true, null, false), after { waitOut { fix() } })
        assertEquals("steps", listOf("on_foot", true, null, false), after { steps.walked += 10; tick { null } })
        assertEquals("activity, the same word", listOf("on_foot", true, null, false), after { activity(DetectedActivity.WALKING) })
        assertEquals("no steps", listOf("stayed", false, null, false), after({ steps.readable = false }) { waitOut { fix() } })
        assertEquals("never buzzed", listOf(null, true, null, null), after { waitOut { fix(60.0, 12f) } })
        assertEquals("a drive activity recognition missed", listOf("stayed", true, true, false), after({
            RecentMotionStore.observe(context, fix(-2000.0, 12f).observation())
            SystemClock.sleep(60_000)
        }) { waitOut { fix() } })
        assertEquals("one it saw", listOf("stayed", true, false, false), after({
            RecentMotionStore.observe(context, fix(-2000.0, 12f).observation())
            activity(DetectedActivity.IN_VEHICLE)
            SystemClock.sleep(60_000)
        }) { waitOut { fix() } })
        fresh()
        alertAfterDriving(parked = {
            repeat(3) { RecentMotionStore.observe(context, fix(3.0, 3f).observation()); SystemClock.sleep(10_000) }
        })
        waitOut { fix() }
        assertEquals("rolled in", listOf("stayed", true, null, true), arrivalReported())
    }

    @Test fun `a report says what showed the arrival of a loud alert, and nothing it does not know`() {
        fresh()
        stopAt(3.0)
        assertLoudAtOnce("walked in")
        assertEquals(listOf("no_wheels", true, null, null), arrivalReported())

        fresh()
        ShadowAlarmManager.setCanScheduleExactAlarms(false)
        alertAfterDriving()
        assertLoudAtOnce("no exact alarms")
        assertEquals("loud, but not because it had arrived", listOf(null, true, null, null), arrivalReported())
        ShadowAlarmManager.setCanScheduleExactAlarms(true)

        fresh(dense = true)
        stopAt(3.0)
        assertEquals("dense", listOf(null, null, null, null), arrivalReported())
    }

    @Test fun `a report says withdrawn when the phone left before the buzz, not after it`() {
        assertEquals("before the tick", "withdrawn", endingOf { SystemClock.sleep(9_000L); exit(); waitOut { fix() } })
        assertEquals("seen by its look", "withdrawn", endingOf { waitOut { fix(60.0, 12f) } })
        fresh()
        alertAfterDriving()
        stopAt(400.0)
        waitOut { fix(400.0) }
        assertEquals("left for another alert, which has its own", listOf("withdrawn", "buzzed"), reported())
        assertEquals("buzzed first", "buzzed", endingOf { waitOut { fix() }; SystemClock.sleep(5_000L); exit(); assertTrue(visit.departed) })
    }

    @Test fun `a report says only not buzzed when the alert was gone or marked, also when the phone left since`() {
        assertEquals("gone", "not_buzzed", endingOf { NotificationHelper.cancelDwell(context); waitOut { fix() } })
        assertEquals("then left", "not_buzzed", endingOf {
            NotificationHelper.cancelDwell(context)
            SystemClock.sleep(9_000L)
            exit()
            waitOut { fix() }
        })
        assertEquals("marked", "not_buzzed", endingOf {
            mark()
            tick { fix() }
            NotificationHelper.cancelDwell(context) // the notice's 10 s
            waitOut { fix() }
        })
        assertEquals("during the look", "not_buzzed", endingOf {
            val look = lookHeld()
            NotificationHelper.cancelDwell(context)
            look(fix())
            waitOut { fix() }
        })
    }

    @Test fun `a report says not buzzed when it came due but could not post`() {
        assertEquals("muted", "not_buzzed", endingOf { write("K", muted = true); waitOut { fix() } })
        assertEquals("expired", "not_buzzed", endingOf {
            NotificationHelper.cancelDwell(context) // Android's timeout
            tick(lateMs = 30 * 60_000L) { fix() }
        })
        for ((why, at) in mapOf("still driving" to { fix(20.0, 5f) }, "standing elsewhere" to { fix(130.0) }))
            assertEquals(why, "not_buzzed", endingOf {
                repeat(30) { tick(at = at) }
                assertEquals("it may still come", emptyList<String>(), reported())
                location.callCount = 0
                tick(at = at)
                assertEquals("expired: nothing to look for", 0, location.callCount)
                assertNull(alarm())
                assertEquals(emptyList<String>(), loud)
            })
        assertEquals("notifications off", "not_buzzed", endingOf {
            shadowOf(nm).setNotificationsEnabled(false)
            nm.cancelAll()
            waitOut { fix() }
            shadowOf(nm).setNotificationsEnabled(true)
        })
        assertEquals("store alerts off", "not_buzzed", endingOf { plugin("unregisterAll") })
    }

    @Test fun `a report says pending for a buzz that never came`() {
        assertEquals("lost", "pending", endingOf { loseAlarm(); expireHold() })
    }

    /** The hold runs on the wall clock, which the test's sleeps do not move. */
    private fun expireHold() = DiagnosticsDatabase(context).use {
        it.writableDatabase.execSQL("UPDATE attempts SET posted_at=posted_at-${30 * 60_000L}")
    }

    @Test fun `a loud alert has no buzz in its report, whatever follows`() {
        fresh()
        stopAt(3.0)
        assertLoudAtOnce("walked in")
        ArrivalObserver.buzzUnwanted(context, visit.attemptToken!!)
        SystemClock.sleep(9_000L)
        exit()
        assertEquals(listOf("absent"), reported())
    }

    @Test fun `with collection off, or failing, the alert still buzzes and nothing is recorded`() {
        fun rows() = DiagnosticsDatabase(context).use { db ->
            db.readableDatabase.rawQuery("SELECT COUNT(*) FROM attempts", null).use { it.moveToFirst(); it.getInt(0) }
        }
        DiagnosticsController.get(context).setSharing(false)
        alertAfterDriving()
        assertQuiet()
        waitOut { fix() }
        assertBuzzed()
        assertEquals(0, rows())

        DiagnosticsController.get(context).setSharing(true)
        fresh()
        alertAfterDriving()
        DiagnosticsController.get(context).setSharing(false) // turned off while the buzz is owed
        waitOut { fix() }
        assertBuzzed()
        assertEquals(0, rows())

        val recorder = ArrivalObserver.recorder
        ArrivalObserver.recorder = { error("diagnostics broken") }
        try {
            fresh()
            alertAfterDriving()
            assertQuiet()
            waitOut { fix() }
            assertBuzzed()
            fresh()
            alertAfterDriving()
            waitOut { fix(60.0, 12f) }
            assertNull(alert)
            assertTrue(visit.departed)
        } finally {
            ArrivalObserver.recorder = recorder
        }
    }

    // --- process, boot, account, a new alert ---

    @Test fun `the wait survives the process and is dropped by a reboot`() {
        alertAfterDriving()
        val stored = visit
        GeofencePlugin.accountEpoch = 0L // in memory only
        assertEquals(stored, visit)
        waitOut { fix() }
        assertBuzzed()

        fresh()
        alertAfterDriving()
        BootIdentity.testBootCount = 2
        assertFalse(visit.quiet)
        deliver(fix())
        assertEquals(emptyList<String>(), loud)
    }

    private fun plugin(method: String) {
        val client = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(GeofencingClient::class.java)) { _, _, _ ->
            Tasks.forResult<Void>(null)
        } as GeofencingClient
        var error: String? = "no answer"
        GeofencePlugin().apply { initialize(context, client) }.onMethodCall(MethodCall(method, null), object : MethodChannel.Result {
            override fun success(result: Any?) { error = null }
            override fun error(code: String, message: String?, details: Any?) { error = code }
            override fun notImplemented() { error = "not implemented" }
        })
        ShadowLooper.idleMainLooper()
        assertNull(error)
    }

    @Test fun `signing out or turning alerts off ends the wait, also during the look`() {
        for (method in listOf("unregisterAll", "clearAccountState")) for (duringLook in listOf(false, true)) {
            fresh()
            alertAfterDriving()
            if (duringLook) {
                val look = lookHeld()
                plugin(method)
                look(fix(speed = 12f))
            } else {
                plugin(method)
                location.callCount = 0
                deliver(fix())
                assertEquals("$method: no look", 0, location.callCount)
            }
            assertEquals("$method during=$duringLook", emptyList<String>(), loud)
            assertNull(alarm())
            assertNull(alert)
            assertNull(VisitLock.read(context))
            assertEquals("the old account's drive is not the next one's", Arrival.Evidence(), Arrival.evidence(context))
            AccountState.sync(context, "synthetic-user")
        }
    }

    @Test fun `a new alert while one waits has its own buzz`() {
        alertAfterDriving()
        val old = visit.attemptToken
        stopAt(400.0)
        assertEquals("Z", shown())
        assertQuiet()
        assertNotEquals(old, visit.attemptToken)
        assertEquals("ticks from its own post", 10_000L, alarm()!!.triggerAtMs - visit.postedElapsedNanos / 1_000_000L)
        waitOut { fix(400.0) }
        assertEquals(60L, sincePostS())
        assertBuzzed("Z")
    }

    // --- the update from 1.0.59 ---

    /** An alert, its buzz alarm, a settle probe and their state as 1.0.59 left them. */
    private fun before60(carAgoMs: Long = 60_000, waits: Boolean = true) {
        alertAfterDriving(carAgoMs)
        val car = SystemClock.elapsedRealtimeNanos() - carAgoMs * 1_000_000L
        val visits = context.getSharedPreferences("swipewise_visit_lock", Context.MODE_PRIVATE)
        val saved = JSONObject(visits.getString("visit", null)!!)
        saved.remove("quiet")
        saved.put("buzzDue", if (waits) visit.postedElapsedNanos + 25_000_000_000L else 0L)
        visits.edit().putString("visit", saved.toString()).commit()
        context.getSharedPreferences("swipewise_looks", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("swipewise_arrival", Context.MODE_PRIVATE).edit().clear().commit()
        loseAlarm()
        context.getSharedPreferences("swipewise_walkin_state", Context.MODE_PRIVATE).edit().putInt("version", 1).commit()
        val epoch = GeofencePlugin.currentAccountEpoch(context)
        context.getSharedPreferences("swipewise_recent_motion", Context.MODE_PRIVATE).edit().putInt("car_boot", 1)
            .putLong("car_epoch", epoch).putLong("car_sample", car).commit()
        context.getSharedPreferences("swipewise_reregister", Context.MODE_PRIVATE).edit().putLong("probe_token", 7).putInt("probe_count", 2)
            .putLong("probe_moving_at", 5).putInt("probe_moving_at_boot", 1).putLong("foot_at", 6).putInt("foot_boot", 1)
            .putString("reason", "driving").commit()
        context.getSharedPreferences("swipewise_steps", Context.MODE_PRIVATE).edit().putLong("wheels", 1).commit()
        for ((request, name, action) in listOf(Triple(3002, "SettleProbeReceiver", null),
            Triple(3003, "BuzzReceiver", "com.appsoflife.swipewise.ALERT_BUZZ")))
            alarms.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + 25_000,
                PendingIntent.getBroadcast(context, request, Intent(action).setClassName(context, "com.appsoflife.swipewise.$name")
                    .putExtra("token", 1L), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
    }

    private fun lookAlarms() = shadowOf(alarms).scheduledAlarms
        .mapNotNull { shadowOf(it.operation!!).savedIntent.component?.className?.substringAfterLast('.') }
        .filter { it in listOf("SettleProbeReceiver", "BuzzReceiver", "LookReceiver") }

    private fun update() {
        val original = BootReceiver.workScheduler
        BootReceiver.workScheduler = object : BootWorkScheduler { override fun scheduleBootReregister(context: Context) = Unit }
        try {
            BootReceiver().onReceive(context, Intent(Intent.ACTION_MY_PACKAGE_REPLACED))
        } finally {
            BootReceiver.workScheduler = original
        }
    }

    @Test fun `an update with a silent alert, its alarm and a settle probe leaves one chain and one buzz`() {
        before60()
        update()
        assertEquals("one alarm, the new one", listOf("LookReceiver"), lookAlarms())
        assertTrue(visit.quiet)
        val left = listOf("swipewise_recent_motion", "swipewise_reregister", "swipewise_steps").flatMap {
            context.getSharedPreferences(it, Context.MODE_PRIVATE).all.keys }
        assertEquals("nothing old left", emptyList<String>(),
            left.filter { it.startsWith("car_") || it.startsWith("probe_") || it.startsWith("foot_") || it in listOf("reason", "wheels") })
        assertTrue("its stores are still owed", PendingReregister.isPending(context))
        waitOut { fix() }
        assertBuzzed()
        WalkinState.migrate(context)
        assertNull("once", alarm())
        SystemClock.sleep(20_000L)
        stopAt(3.0)
        assertEquals(1, loud.size)
    }

    @Test fun `an update still withdraws the waiting alert when the car drives off`() {
        before60()
        update()
        waitOut { fix(60.0, 12f) }
        assertWithdrawn()
    }

    @Test fun `an update leaves an alert that has buzzed alone`() {
        before60(waits = false)
        update()
        assertEquals(emptyList<String>(), lookAlarms())
        assertFalse(visit.quiet)
        assertNotNull(alert)
    }

    @Test fun `whatever comes first after an update does the same as the update itself`() {
        for ((name, first) in mapOf(
            "fence" to { enter(3.0) },
            "fallback" to { ReregisterFallbackReceiver().onReceive(context, Intent()) },
            "look" to { deliver() },
            "feedback" to { mark() },
        )) {
            fresh()
            before60()
            first()
            assertEquals(name, listOf("LookReceiver"), lookAlarms())
            assertTrue(name, visit.quiet)
        }
    }

    @Test fun `an update during a settle probe goes on looking, when its stores are still owed`() {
        val prefs = context.getSharedPreferences("swipewise_reregister", Context.MODE_PRIVATE)
        for ((owed, probing) in listOf(true to true, true to false, false to true)) {
            fresh()
            prefs.edit().clear().commit()
            before60(waits = false)
            if (probing) prefs.edit().putLong("probe_start", SystemClock.elapsedRealtime() - 90_000).putInt("probe_boot", 1).commit()
            if (owed) PendingReregister.request(context, SearchLimit.COOLDOWN_MS)
            WalkinState.migrate(context)
            assertEquals("owed=$owed probing=$probing", if (owed && probing) listOf("LookReceiver") else emptyList(), lookAlarms())
        }
    }

    private companion object {
        /** From the ENTER to the alert. */
        const val CHECK_MS = 10_001L
    }
}
