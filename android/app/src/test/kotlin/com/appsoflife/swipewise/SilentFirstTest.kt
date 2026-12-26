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
 * Policy 16: soon after car speed an alert is posted silently and buzzes 25 s later, unless the
 * phone drove off. Receiver level, with the real notification. Synthetic stores on one line, in
 * metres north, and relative times only.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SilentFirstTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val nm get() = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    private val store get() = GeofenceMetadataStore(context)
    private val location = FakeLocationProvider()
    private lateinit var diagnostics: AuthorizedDiagnosticsFixture
    private val lat = 40.0
    private val lng = -74.0
    private val areas = mapOf("K" to 0.0, "M" to 16.0, "Z" to 400.0)

    private val header = DiagnosticsReport.Availability.UNKNOWN.let { unknown ->
        DiagnosticsController.ReportHeader(71, 16, DiagnosticsReport.Manufacturer.GOOGLE, 34, DiagnosticsReport.Capabilities(
            unknown, unknown, DiagnosticsReport.LocationPermission.UNKNOWN, unknown, unknown, unknown, unknown, unknown))
    }

    /** The real notification, and the names and visit of every post that makes a sound. */
    private val loud = mutableListOf<String>()
    private val owedWhilePosting = mutableListOf<Long>()
    private val poster = object : NotificationPoster {
        override fun postDwell(context: Context, meta: MerchantMeta, sampleElapsedMillis: Long) = error("not a dwell attempt")
        override fun postDwell(context: Context, meta: MerchantMeta, sampleElapsedMillis: Long, attemptToken: Long, quiet: Boolean): Boolean {
            if (!quiet) owedWhilePosting += VisitLock.read(context)?.buzzDueNanos ?: 0L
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
        DwellCheckReceiver.notificationPoster = poster
        NotificationHelper.wallClock = { 1_000_000_000L + SystemClock.elapsedRealtime() }
        fresh()
    }

    @After fun tearDown() {
        DwellAlarms.clearAll(context)
        AlertFeedback.clear(context)
        location.uninstall()
        diagnostics.close()
        DwellCheckReceiver.notificationPoster = DefaultNotificationPoster
        NotificationHelper.wallClock = System::currentTimeMillis
        ShadowAlarmManager.setCanScheduleExactAlarms(false)
        BootIdentity.testBootCount = null
    }

    /** No visit, alert, car speed or alarm; the K, M and Z store areas. */
    private fun fresh(dense: Boolean = false) {
        DwellAlarms.clearAll(context)
        store.clear()
        ActivityState.clear(context)
        AlertFeedback.clear(context)
        context.getSharedPreferences("swipewise_recent_motion", Context.MODE_PRIVATE).edit().clear().commit()
        resetArrivalPersistence(context)
        nm.cancelAll()
        buzzAlarm()?.let { alarms.cancel(it.operation!!) }
        loud.clear()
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
                putExtra("recheck_index", due.phase.recheckIndex)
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
    private fun alertAfterDriving(carAgoMs: Long = 80_000, speed: Float = 12f, accuracy: Float = 10f) {
        RecentMotionStore.observe(context, fix(-900.0, speed, accuracy).observation())
        SystemClock.sleep(carAgoMs - 10_000L - 1L)
        stopAt(3.0)
        assertEquals("KM", shown())
    }

    private val alarms get() = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
    private fun buzzAlarm() = shadowOf(alarms).scheduledAlarms.singleOrNull {
        shadowOf(it.operation!!).savedIntent.component?.className == BuzzReceiver::class.java.name
    }
    private fun alarmIntent(): Intent = shadowOf(buzzAlarm()!!.operation!!).savedIntent

    /** Delivers [intent] once the alarm is due (or [lateMs] after), with [at] as the phone's fix. */
    private fun fireBuzz(intent: Intent = alarmIntent(), lateMs: Long = 0, at: () -> Location?) {
        buzzAlarm()?.let { sleepUntil(it.triggerAtMs + lateMs); alarms.cancel(it.operation!!) }
        location.nextFix = at()
        BuzzReceiver().onReceive(context, intent)
        location.settle()
    }

    private val visit get() = VisitLock.read(context)!!
    private val alert: Notification? get() = nm.activeNotifications.singleOrNull()?.notification
    private fun flag(flag: Int) = alert!!.flags and flag != 0
    private val quiet get() = alert!!.group == "silent" && flag(Notification.FLAG_LOCAL_ONLY)
    private fun shown() = visit.shown!!.options.joinToString("") { it.merchantId }.also { names ->
        val options = JSONObject(shadowOf(alert!!.contentIntent).savedIntent.getStringExtra(NotificationHelper.EXTRA_OPTIONS_JSON)!!)
            .getJSONArray("options")
        assertEquals(names, (0 until options.length()).joinToString("") { options.getJSONObject(it).getString("merchant_id") })
    }
    private fun feedbackToken() =
        shadowOf(alert!!.actions[0].actionIntent).savedIntent.getLongExtra(AlertFeedback.EXTRA_TOKEN, 0L)

    private fun assertSilent(why: String = "") {
        assertTrue(why, quiet)
        assertEquals(why, emptyList<String>(), loud)
        assertTrue(why, visit.buzzDueNanos > 0L)
    }

    private fun assertLoudAtOnce(why: String) {
        assertEquals(why, 1, loud.size)
        assertFalse(why, quiet)
        assertFalse(why, flag(Notification.FLAG_LOCAL_ONLY))
        assertNull(why, buzzAlarm())
        assertEquals(why, 0L, visit.buzzDueNanos)
    }

    private fun assertBuzzed(names: String = "KM") {
        assertEquals(listOf(names), loud)
        assertEquals(names, shown())
        assertFalse(quiet)
        assertFalse("watches get it", flag(Notification.FLAG_LOCAL_ONLY))
        assertFalse(flag(Notification.FLAG_ONLY_ALERT_ONCE))
        assertEquals(0L, visit.buzzDueNanos)
        assertEquals("settled before posting", listOf(0L), owedWhilePosting.takeLast(1))
    }

    // --- which alerts are silent first ---

    @Test fun `an alert 80 s after car speed is silent, kept off a watch, and owes a buzz 25 s later`() {
        alertAfterDriving()
        assertSilent()
        val alarm = buzzAlarm()!!
        assertEquals(AlarmManager.ELAPSED_REALTIME_WAKEUP, alarm.type)
        assertEquals(25_000L, alarm.triggerAtMs - visit.postedElapsedNanos / 1_000_000L)
        assertEquals(visit.buzzDueNanos / 1_000_000L, alarm.triggerAtMs)
        assertTrue(alarm.isAllowWhileIdle)
        assertEquals(visit.attemptToken, alarmIntent().getLongExtra(SilentFirst.EXTRA_TOKEN, 0L))
        assertTrue("registered", File("src/main/AndroidManifest.xml").readText().contains("android:name=\".BuzzReceiver\""))
        assertEquals("counted once, as today", 1, ArrivalDiagnostics.read(context).lines().count { it == "OUTCOME_POSTED" })
        assertNotNull(CooldownStore(context).lastMerchantNotified("K"))
    }

    @Test fun `only a sharp car-speed fix from the last 120 s makes an alert silent`() {
        for ((name, car) in mapOf(
            "119 s" to { alertAfterDriving(119_000) },
            "8 mps" to { alertAfterDriving(speed = 8f) },
            "50 m" to { alertAfterDriving(accuracy = 50f) },
        )) { fresh(); car(); assertSilent(name) }
        for ((name, car) in mapOf(
            "121 s" to { alertAfterDriving(121_000) },
            "7.9 mps" to { alertAfterDriving(speed = 7.9f) },
            "51 m" to { alertAfterDriving(accuracy = 51f) },
        )) { fresh(); car(); assertLoudAtOnce(name) }
    }

    /** Background ENTERs come late: the fix still says when the phone was in a car. */
    @Test fun `a car-speed fix delivered 40 s late with the ENTER counts by its own time`() {
        enter(3.0, fix(-60.0, 12f, ageMs = 40_000))
        assertEquals("not motion for the arrival rules", 0L, RecentMotionStore.latest(context))
        runChecks { fix() }
        assertSilent()
    }

    @Test fun `dense, uncertain and walk-in alerts buzz at once`() {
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

        fresh()
        stopAt(3.0)
        assertLoudAtOnce("no car speed")
    }

    @Test fun `without exact alarms the alert buzzes at once`() {
        ShadowAlarmManager.setCanScheduleExactAlarms(false)
        alertAfterDriving()
        assertLoudAtOnce("refused")
    }

    @Implements(AlarmManager::class)
    class ThrowingAlarms : ShadowAlarmManager() {
        @Implementation override fun setExactAndAllowWhileIdle(type: Int, triggerAtTime: Long, operation: PendingIntent) =
            throw SecurityException("revoked")
    }

    @Test @Config(shadows = [ThrowingAlarms::class])
    fun `an alarm that cannot be set makes the alert buzz at once`() {
        alertAfterDriving()
        assertLoudAtOnce("throws")
    }

    // --- the alarm ---

    @Test fun `still there, slower than a car, no fix or no permission buzzes once, as the same alert`() {
        for ((name, look) in mapOf<String, () -> Location?>(
            "slow" to { fix() },
            "5 mps" to { fix(speed = 5f) },
            "no fix" to { null },
            "no permission" to { location.failureException = SecurityException(); location.shouldFail = true; null },
        )) {
            fresh()
            alertAfterDriving()
            val before = visit
            val displayed = alert!!.`when`
            fireBuzz(at = look)
            assertBuzzed()
            assertEquals(name, before.copy(buzzDueNanos = 0L), visit)
            assertEquals(name, before.attemptToken, feedbackToken())
            assertEquals(name, displayed, alert!!.`when`)
            assertEquals(name, before.shownSampleMillis!! + 30 * 60_000L, SystemClock.elapsedRealtime() + alert!!.timeoutAfter)
        }
        assertEquals("a buzz is no second alert", 4, ArrivalDiagnostics.read(context).lines().count { it == "OUTCOME_POSTED" })
    }

    @Test fun `driving off or far away withdraws the alert without a sound`() {
        for (away in listOf({ fix(60.0, 12f) }, { fix(400.0, 1f) })) {
            fresh()
            alertAfterDriving()
            fireBuzz(at = away)
            assertNull(alert)
            assertTrue(visit.departed)
            assertEquals(emptyList<String>(), loud)
        }
    }

    @Test fun `a fix the look could not accept still withdraws the alert`() {
        alertAfterDriving()
        fireBuzz { fix(500.0, 12f, accuracy = 80f) }
        assertNull(alert)
        assertEquals(emptyList<String>(), loud)
    }

    @Test fun `car speed too rough to end the visit stays silent until a check at the stores`() {
        alertAfterDriving()
        fireBuzz { fix(30.0, 12f, accuracy = 30f) }
        assertFalse(visit.departed)
        assertSilent()
        SystemClock.sleep(20_000L)
        stopAt(3.0)
        assertBuzzed()
    }

    @Test fun `car speed another receiver saw during the look holds the buzz too`() {
        alertAfterDriving()
        location.holdCallback = true
        fireBuzz { null }
        transition(Geofence.GEOFENCE_TRANSITION_EXIT, fix(40.0, 12f, accuracy = 30f))
        val look = location.heldSuccessCallback!!
        location.holdCallback = false
        SystemClock.sleep(9_000L)
        look(null)
        ShadowLooper.idleMainLooper()
        assertFalse(visit.departed)
        assertSilent()
    }

    @Test fun `an alert restored by Undo while waiting stays silent and off the watch`() {
        alertAfterDriving()
        val token = feedbackToken()
        AlertFeedbackReceiver().onReceive(context, shadowOf(alert!!.actions[0].actionIntent).savedIntent)
        AlertFeedback.undo(context, token)
        assertSilent()
        fireBuzz { fix() }
        assertBuzzed()
        AlertFeedbackReceiver().onReceive(context, shadowOf(alert!!.actions[0].actionIntent).savedIntent)
        AlertFeedback.undo(context, token)
        assertFalse("after the buzz as before", quiet)
        assertEquals(1, loud.size)
    }

    @Test fun `with notifications off the armed alarm finds nothing to do`() {
        shadowOf(nm).setNotificationsEnabled(false)
        RecentMotionStore.observe(context, fix(-900.0, 12f).observation())
        SystemClock.sleep(60_000L)
        stopAt(3.0)
        assertNull(VisitLock.read(context))
        location.callCount = 0
        fireBuzz { fix() }
        assertEquals(0, location.callCount)
        assertEquals(emptyList<String>(), loud)
    }

    /** Below Android 12 exact alarms need no permission; below 8 there are no channels. */
    @Test @Config(sdk = [24, 30])
    fun `older Android is silent first and buzzes too`() {
        ShadowAlarmManager.setCanScheduleExactAlarms(false)
        alertAfterDriving()
        assertEquals(emptyList<String>(), loud)
        assertTrue(flag(Notification.FLAG_LOCAL_ONLY))
        assertNull(alert!!.sound)
        assertNull(alert!!.vibrate)
        fireBuzz { fix() }
        assertEquals(listOf("KM"), loud)
        assertFalse(flag(Notification.FLAG_LOCAL_ONLY))
    }

    @Test fun `a slow fix from before pulling away does not decide the buzz`() {
        alertAfterDriving()
        location.highAccuracyFix = { fix(60.0, 12f) }
        fireBuzz { fix(ageMs = 5_000) }
        assertNull(alert)
        assertEquals(emptyList<String>(), loud)
    }

    @Test fun `a departure before the alarm leaves it nothing to do`() {
        alertAfterDriving()
        SystemClock.sleep(9_000L)
        transition(Geofence.GEOFENCE_TRANSITION_EXIT, fix(90.0, 12f))
        assertNull(alert)
        location.callCount = 0
        fireBuzz { fix() }
        assertEquals("no look either", 0, location.callCount)
        assertEquals(emptyList<String>(), loud)
    }

    /** On time the 3 s age limit already implies it; the floor holds whenever the look runs. */
    @Test fun `a fix from before the alert neither withdraws it nor hides driving off`() {
        alertAfterDriving()
        val before = fix(-200.0, 12f, ageMs = 1_000)
        val slowBefore = fix(ageMs = 1_000)
        SystemClock.sleep(5_000L)
        val intent = alarmIntent()
        alarms.cancel(buzzAlarm()!!.operation!!)
        location.highAccuracyFix = { null }
        fireBuzz(intent) { before }
        assertBuzzed()

        fresh()
        alertAfterDriving()
        val slow = Location(slowBefore).apply { elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos() - 1_000_000_000L }
        SystemClock.sleep(5_000L)
        val second = alarmIntent()
        alarms.cancel(buzzAlarm()!!.operation!!)
        location.highAccuracyFix = { fix(60.0, 12f) }
        fireBuzz(second) { slow }
        assertNull(alert)
        assertEquals(emptyList<String>(), loud)
    }

    @Test fun `the receiver finishes its broadcast once, with or without a look`() {
        /** Delivered by the system: an ordered broadcast answers when its receiver has finished. */
        fun fire(token: Long): Int {
            var finished = 0
            context.sendOrderedBroadcast(Intent(alarmIntent()).setComponent(null).putExtra(SilentFirst.EXTRA_TOKEN, token), null,
                object : BroadcastReceiver() { override fun onReceive(context: Context, intent: Intent) { finished++ } },
                null, 0, null, null)
            ShadowLooper.idleMainLooper()
            if (location.callCount > 0) assertEquals("still looking", 0, finished)
            location.settle()
            ShadowLooper.idleMainLooper()
            return finished
        }
        context.registerReceiver(BuzzReceiver(), IntentFilter(SilentFirst.ACTION), Context.RECEIVER_NOT_EXPORTED)
        alertAfterDriving()
        location.callCount = 0
        location.nextFix = null
        assertEquals(1, fire(visit.attemptToken!! + 1))
        assertEquals(emptyList<String>(), loud)
        assertEquals(1, fire(visit.attemptToken!!))
        assertBuzzed()
    }

    // --- corrections, and alerts that no longer want a buzz ---

    @Test fun `a list corrected while waiting stays silent and off the watch, and the buzz carries it`() {
        alertAfterDriving()
        val intent = alarmIntent()
        stopAt(25.0)
        assertEquals("MK", shown())
        assertSilent()
        assertTrue(flag(Notification.FLAG_ONLY_ALERT_ONCE))
        fireBuzz(intent) { fix() }
        assertBuzzed("MK")
        stopAt(-10.0)
        assertEquals("K", shown())
        assertFalse("a correction after the buzz is an ordinary one", quiet)
        assertEquals(1, loud.size)
    }

    @Test fun `a dismissed, opened or marked alert does not buzz, even during the look`() {
        val ends = mapOf<String, () -> Unit>(
            "gone" to { NotificationHelper.cancelDwell(context) },
            "marked" to { AlertFeedbackReceiver().onReceive(context, shadowOf(alert!!.actions[0].actionIntent).savedIntent) },
        )
        for ((name, end) in ends) for (duringLook in listOf(false, true)) {
            fresh()
            alertAfterDriving()
            if (!duringLook) end()
            location.holdCallback = duringLook
            fireBuzz { fix() }
            if (duringLook) { end(); location.heldSuccessCallback!!.invoke(fix()) }
            location.holdCallback = false
            assertEquals("$name during=$duringLook", emptyList<String>(), loud)
        }
    }

    @Test fun `a first store muted meanwhile gets no buzz, another one is left out`() {
        alertAfterDriving()
        write("K", muted = true)
        fireBuzz { fix() }
        assertEquals(emptyList<String>(), loud)
        assertEquals(0L, visit.buzzDueNanos)

        fresh()
        alertAfterDriving()
        write("M", muted = true)
        fireBuzz { fix() }
        assertBuzzed("K")
    }

    // --- late, lost and repeated ---

    @Test fun `an alarm three minutes late still buzzes, one past the alert's lifetime does not`() {
        alertAfterDriving()
        fireBuzz(lateMs = 180_000L) { fix() }
        assertBuzzed()

        fresh()
        alertAfterDriving()
        fireBuzz(lateMs = 30 * 60_000L) { fix() }
        assertEquals(emptyList<String>(), loud)
    }

    @Test fun `a later check at the stores buzzes for an alarm that never ran, corrected first and only once`() {
        alertAfterDriving()
        val lost = alarmIntent()
        alarms.cancel(buzzAlarm()!!.operation!!)
        SystemClock.sleep(30_000L)
        stopAt(25.0)
        assertBuzzed("MK")
        fireBuzz(lost) { fix() }
        stopAt(3.0)
        assertEquals(1, loud.size)
    }

    @Test fun `a check held at the stores during the look does not make it buzz twice`() {
        alertAfterDriving()
        SystemClock.sleep(17_000L)
        enter(3.0)
        location.holdCallback = true
        fireBuzz { null }
        val look = location.heldSuccessCallback!!
        location.holdCallback = false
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

    // --- what a report says about it ---

    /** Each alert's `buzz` in the newest report, frozen now; empty when that made none. */
    private fun reported(): List<String> {
        if (DiagnosticsController.get(context).freezePendingReports(header) == 0) return emptyList()
        return DiagnosticsDatabase(context).use { db ->
            db.readableDatabase.rawQuery("SELECT payload FROM outbox ORDER BY rowid DESC LIMIT 1", null).use {
                it.moveToFirst()
                val attempts = JSONObject(String(it.getBlob(0), Charsets.UTF_8)).getJSONObject("content").getJSONArray("attempts")
                (0 until attempts.length()).map(attempts::getJSONObject).filter { a -> a.getString("notification") == "submitted" }
                    .map { a -> a.optString("buzz", "absent") }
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

    private fun exit(speed: Float = 12f) = transition(Geofence.GEOFENCE_TRANSITION_EXIT, fix(90.0, speed))
    private fun mark() = AlertFeedbackReceiver().onReceive(context, shadowOf(alert!!.actions[0].actionIntent).savedIntent)
    private fun loseAlarm() = alarms.cancel(buzzAlarm()!!.operation!!)

    @Test fun `a report says buzzed for an alarm on time, late when it started over 10 s after`() {
        assertEquals("buzzed", endingOf { fireBuzz { fix() } })
        assertEquals("buzzed", endingOf { fireBuzz(lateMs = 9_900L) { fix() } })
        assertEquals("the look's 8 s are not late", "buzzed", endingOf {
            location.holdCallback = true
            fireBuzz(lateMs = 5_000L) { fix() }
            SystemClock.sleep(8_000L)
            location.heldSuccessCallback!!.invoke(fix())
            location.holdCallback = false
            assertEquals(1, loud.size)
        })
        assertEquals("buzzed_late", endingOf { fireBuzz(lateMs = 10_100L) { fix() } })
    }

    @Test fun `a report says late for a buzz by a later check at the stores`() {
        assertEquals("buzzed_late", endingOf {
            loseAlarm()
            SystemClock.sleep(30_000L)
            stopAt(3.0)
            assertBuzzed()
        })
        assertEquals("after a look too rough to tell", "buzzed_late", endingOf {
            fireBuzz { fix(30.0, 12f, accuracy = 30f) }
            SystemClock.sleep(20_000L)
            stopAt(3.0)
            assertBuzzed()
        })
    }

    @Test fun `a report says withdrawn when the phone left before the buzz, not after it`() {
        assertEquals("before the alarm", "withdrawn", endingOf { SystemClock.sleep(9_000L); exit(); fireBuzz { fix() } })
        assertEquals("seen by its look", "withdrawn", endingOf { fireBuzz { fix(60.0, 12f) } })
        fresh()
        alertAfterDriving()
        stopAt(400.0)
        fireBuzz { fix(400.0) }
        assertEquals("left for another alert, which has its own", listOf("withdrawn", "buzzed"), reported())
        assertEquals("buzzed first", "buzzed", endingOf { fireBuzz { fix() }; SystemClock.sleep(5_000L); exit(); assertTrue(visit.departed) })
    }

    @Test fun `a report says only not buzzed when the alert was gone or marked, also when the phone left since`() {
        assertEquals("gone", "not_buzzed", endingOf { NotificationHelper.cancelDwell(context); fireBuzz { fix() } })
        assertEquals("then left", "not_buzzed", endingOf {
            NotificationHelper.cancelDwell(context)
            SystemClock.sleep(9_000L)
            exit()
            fireBuzz { fix() }
        })
        assertEquals("marked", "not_buzzed", endingOf { mark(); fireBuzz { fix() } })
        assertEquals("during the look", "not_buzzed", endingOf {
            location.holdCallback = true
            fireBuzz { fix() }
            NotificationHelper.cancelDwell(context)
            location.heldSuccessCallback!!.invoke(fix())
            location.holdCallback = false
        })
        assertEquals("seen by a later check", "not_buzzed", endingOf {
            loseAlarm()
            NotificationHelper.cancelDwell(context)
            SystemClock.sleep(30_000L)
            stopAt(3.0)
        })
    }

    @Test fun `a report says not buzzed when it came due but could not post`() {
        assertEquals("muted", "not_buzzed", endingOf { write("K", muted = true); fireBuzz { fix() } })
        assertEquals("expired", "not_buzzed", endingOf {
            NotificationHelper.cancelDwell(context) // Android's timeout
            fireBuzz(lateMs = 30 * 60_000L) { fix() }
        })
        assertEquals("notifications off", "not_buzzed", endingOf {
            shadowOf(nm).setNotificationsEnabled(false)
            nm.cancelAll()
            fireBuzz { fix() }
            shadowOf(nm).setNotificationsEnabled(true)
        })
        assertEquals("store alerts off", "not_buzzed", endingOf {
            val intent = alarmIntent()
            plugin("unregisterAll")
            fireBuzz(intent) { fix() }
        })
    }

    @Test fun `a report says pending for a buzz that never came or a newer alert replaced`() {
        assertEquals("lost", "pending", endingOf { loseAlarm(); expireHold() })
        assertEquals("still driving", "pending", endingOf { fireBuzz { fix(30.0, 12f, accuracy = 30f) }; expireHold() })
        assertEquals("a newer alert's visit", "pending", endingOf {
            VisitLock.write(context, visit.copy(attemptToken = visit.attemptToken!! + 1))
            fireBuzz { fix() }
            expireHold()
        })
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
        assertSilent()
        fireBuzz { fix() }
        assertBuzzed()
        assertEquals(0, rows())

        DiagnosticsController.get(context).setSharing(true)
        fresh()
        alertAfterDriving()
        DiagnosticsController.get(context).setSharing(false) // turned off while the buzz is owed
        fireBuzz { fix() }
        assertBuzzed()
        assertEquals(0, rows())

        val recorder = ArrivalObserver.recorder
        ArrivalObserver.recorder = { error("diagnostics broken") }
        try {
            fresh()
            alertAfterDriving()
            assertSilent()
            fireBuzz { fix() }
            assertBuzzed()
            fresh()
            alertAfterDriving()
            fireBuzz { fix(60.0, 12f) }
            assertNull(alert)
            assertTrue(visit.departed)
        } finally {
            ArrivalObserver.recorder = recorder
        }
    }

    // --- process, boot, account, a new alert ---

    @Test fun `the buzz survives the process and is dropped by a reboot`() {
        alertAfterDriving()
        val stored = visit
        GeofencePlugin.accountEpoch = 0L // in memory only
        assertEquals(stored, visit)
        fireBuzz { fix() }
        assertBuzzed()

        fresh()
        alertAfterDriving()
        BootIdentity.testBootCount = 2
        assertEquals(0L, visit.buzzDueNanos)
        fireBuzz { fix() }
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
            val intent = alarmIntent()
            if (!duringLook) plugin(method)
            location.holdCallback = duringLook
            location.callCount = 0
            fireBuzz(intent) { fix() }
            if (duringLook) { plugin(method); location.heldSuccessCallback!!.invoke(fix(speed = 12f)) }
            else assertEquals("$method: no look", 0, location.callCount)
            location.holdCallback = false
            assertEquals("$method during=$duringLook", emptyList<String>(), loud)
            assertNull(alert)
            assertNull(VisitLock.read(context))
            assertEquals("the old account's fix is not the next one's drive", 0L, RecentMotionStore.latestCarSpeed(context))
            AccountState.sync(context, "synthetic-user")
        }
    }

    @Test fun `a new alert within 25 s has its own buzz, and the old alarm does not touch it`() {
        alertAfterDriving()
        val old = visit.attemptToken
        val oldIntent = Intent(alarmIntent())
        stopAt(400.0)
        assertEquals("Z", shown())
        assertSilent()
        assertNotEquals(old, visit.attemptToken)
        assertEquals("one alarm, the new one", visit.attemptToken, alarmIntent().getLongExtra(SilentFirst.EXTRA_TOKEN, 0L))
        location.callCount = 0
        BuzzReceiver().onReceive(context, oldIntent)
        location.settle()
        assertEquals(0, location.callCount)
        assertSilent()
        fireBuzz { fix(400.0) }
        assertBuzzed("Z")
    }

    @Test fun `a visit saved without the buzz field loads and owes none`() {
        alertAfterDriving()
        val prefs = context.getSharedPreferences("swipewise_visit_lock", Context.MODE_PRIVATE)
        val saved = JSONObject(prefs.getString("visit", null)!!)
        assertNotNull(saved.remove("buzzDue"))
        val expected = visit.copy(buzzDueNanos = 0L)
        prefs.edit().putString("visit", saved.toString()).commit()
        assertEquals(expected, visit)
        fireBuzz { fix() }
        assertEquals(emptyList<String>(), loud)
    }

    @Test fun `car time is kept with diagnostics off, newest first, for this account and boot only`() {
        DiagnosticsController.get(context).setSharing(false)
        alertAfterDriving()
        assertSilent()
        val car = fix(speed = 12f, ageMs = 60_000)
        RecentMotionStore.observe(context, car.observation())
        assertEquals(car.elapsedRealtimeNanos, RecentMotionStore.latestCarSpeed(context))
        RecentMotionStore.observe(context, fix(speed = 12f, ageMs = 70_000).observation())
        RecentMotionStore.observe(context, fix(speed = 12f, ageMs = -5_000).observation())
        assertEquals("not an older one, nor the future", car.elapsedRealtimeNanos, RecentMotionStore.latestCarSpeed(context))
        BootIdentity.testBootCount = 2
        assertEquals(0L, RecentMotionStore.latestCarSpeed(context))
        BootIdentity.testBootCount = 1
        GeofencePlugin.incrementAccountEpoch(context)
        assertEquals(0L, RecentMotionStore.latestCarSpeed(context))
    }
}
