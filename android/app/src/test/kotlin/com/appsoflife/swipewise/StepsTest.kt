package com.appsoflife.swipewise

import android.app.AlarmManager
import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.hardware.Sensor
import android.hardware.SensorManager
import android.location.Location
import android.os.Process
import android.os.SystemClock
import java.time.Duration
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.SensorEventBuilder
import org.robolectric.shadows.ShadowAlarmManager
import org.robolectric.shadows.ShadowBroadcastPendingResult
import org.robolectric.shadows.ShadowLog
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowSensor
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter

/**
 * The step counter beside the store check, settle probe and buzz: what it reads, what it logs, and
 * that no decision or broadcast depends on it. Synthetic store, relative times only.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class StepsTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val location = FakeLocationProvider()
    private val poster = FakeNotificationPoster()
    private val sensor = FakeSteps()
    private val lat = 40.0
    private val lng = -74.0

    /** Answers [delayMs] after registering (null: never), like Android always on the main looper. */
    private class FakeSteps : Steps.Source {
        var count = 100L
        var stepNanos = 0L
        var delayMs: Long? = 0L
        var absent = false
        var failure: Exception? = null
        var registered = 0
        var open = 0
        lateinit var event: (Long, Long) -> Unit

        override fun listen(context: Context, event: (count: Long, stepNanos: Long) -> Unit): (() -> Unit)? {
            registered++
            failure?.let { throw it }
            if (absent) return null
            this.event = event
            open++
            delayMs?.let { android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ event(count, stepNanos) }, it) }
            return { open-- }
        }
    }

    @Before fun setUp() {
        SystemClock.sleep(10_000_000L)
        BootIdentity.testBootCount = 1
        GeofencePlugin.accountEpoch = 1
        shadowOf(context as Application).grantPermissions("android.permission.ACCESS_COARSE_LOCATION",
            "android.permission.ACCESS_FINE_LOCATION", "android.permission.ACTIVITY_RECOGNITION")
        for (name in listOf("swipewise_steps", "swipewise_recent_motion", "swipewise_reregister"))
            context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
        DwellAlarms.clearAll(context)
        ActivityState.clear(context)
        resetArrivalPersistence(context)
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        location.install()
        DwellCheckReceiver.notificationPoster = poster
        ReregisterScheduler.enqueueOverride = {}
        Steps.source = sensor
        sensor.stepNanos = ago(60)
        ShadowLog.clear()
    }

    @After fun tearDown() {
        ShadowLooper.idleMainLooper(8_000L, java.util.concurrent.TimeUnit.MILLISECONDS)
        location.uninstall()
        Steps.source = Steps.StepCounter
        DwellCheckReceiver.notificationPoster = DefaultNotificationPoster
        ReregisterScheduler.enqueueOverride = null
        ShadowAlarmManager.setCanScheduleExactAlarms(false)
        WalkinLog.enabled = BuildConfig.DEBUG
        WalkinLog.fileEnabled = BuildConfig.DEBUG
        BootIdentity.testBootCount = null
    }

    private fun ago(seconds: Long) = SystemClock.elapsedRealtimeNanos() - seconds * 1_000_000_000L
    private fun idle(ms: Long = 0) = shadowOf(android.os.Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
    private fun lines() = ShadowLog.getLogsForTag("SW.walkin").map { it.msg }.filter { it.startsWith("steps ") }
    private fun field(name: String, line: String = lines().last()) = Regex("(?:^| )$name=(\\S+)").find(line)?.groupValues?.get(1)

    private fun fix(speed: Float = 0.3f, accuracy: Float = 10f, ageS: Long = 0) = Location("synthetic").apply {
        latitude = lat; longitude = lng
        this.accuracy = accuracy
        this.speed = speed
        elapsedRealtimeNanos = ago(ageS)
    }

    private fun readOnce(): Steps.Reading {
        val got = mutableListOf<Steps.Reading>()
        Steps.read(context) { got += it }
        idle(Steps.LIMIT_MS)
        assertEquals("nothing keeps listening", 0, sensor.open)
        return got.single()
    }

    /** One log line, as a receiver whose decision ends at once. */
    private fun measure(count: Long = sensor.count, lastStepS: Long = 60): String {
        sensor.count = count
        sensor.stepNanos = ago(lastStepS)
        StepLog.beside(context, "check") {}()
        idle()
        return lines().last()
    }

    // --- one reading ---

    @Test fun `the first reading is taken with how long it took, once`() {
        sensor.delayMs = 340
        val got = mutableListOf<Steps.Reading>()
        Steps.read(context) { got += it }
        idle(339)
        assertTrue(got.isEmpty())
        idle(1)
        val reading = got.single() as Steps.Reading.Count
        assertEquals(100L, reading.count)
        assertEquals(sensor.stepNanos, reading.stepNanos)
        assertEquals(340L, reading.waitedMs)
        assertEquals(0, sensor.open)
        sensor.event(101, ago(0))
        idle(Steps.LIMIT_MS)
        assertEquals("one answer", 1, got.size)
    }

    @Test fun `a silent sensor times out after 2 s and a late event is ignored`() {
        sensor.delayMs = null
        val got = mutableListOf<Steps.Reading>()
        Steps.read(context) { got += it }
        idle(1_999)
        assertTrue(got.isEmpty())
        idle(1)
        assertEquals(Steps.Reading.None(Steps.Missing.TIMEOUT, 2_000L), got.single())
        assertEquals(0, sensor.open)
        sensor.event(100, ago(0))
        assertEquals(1, got.size)
    }

    @Test fun `no permission never touches the sensor`() {
        shadowOf(context as Application).denyPermissions("android.permission.ACTIVITY_RECOGNITION")
        assertEquals(Steps.Missing.NO_PERMISSION, (readOnce() as Steps.Reading.None).why)
        assertEquals(0, sensor.registered)
    }

    @Test @Config(sdk = [28]) fun `before Android 10 the counter needs no permission`() {
        shadowOf(context as Application).denyPermissions("android.permission.ACTIVITY_RECOGNITION")
        assertTrue(readOnce() is Steps.Reading.Count)
    }

    @Test fun `no sensor and a refused one are told apart`() {
        sensor.absent = true
        assertEquals(Steps.Missing.NO_SENSOR, (readOnce() as Steps.Reading.None).why)
        sensor.failure = SecurityException("synthetic")
        assertEquals(Steps.Missing.REFUSED, (readOnce() as Steps.Reading.None).why)
    }

    @Test fun `the real source reads Android's step counter and lets go of it`() {
        Steps.source = Steps.StepCounter
        assertEquals(Steps.Missing.NO_SENSOR, (readOnce() as Steps.Reading.None).why)
        val manager = shadowOf(context.getSystemService(Context.SENSOR_SERVICE) as SensorManager)
        val counter = ShadowSensor.newInstance(Sensor.TYPE_STEP_COUNTER)
        manager.addSensor(counter)
        val got = mutableListOf<Steps.Reading>()
        Steps.read(context) { got += it }
        assertEquals(1, manager.listeners.size)
        manager.sendSensorEventToListeners(SensorEventBuilder.newBuilder().setSensor(counter)
            .setValues(floatArrayOf(4321f)).setTimestamp(ago(5)).build())
        idle()
        val reading = got.single() as Steps.Reading.Count
        assertEquals(4321L, reading.count)
        assertTrue(reading.stepNanos in 1..reading.atNanos)
        assertTrue(manager.listeners.isEmpty())
    }

    // --- steps since the last wheels fix ---

    @Test fun `the count starts again at a sharp fix of 4 mps or more, by its own time`() {
        measure(100)
        SystemClock.sleep(20_000)
        RecentMotionStore.observe(context, fix(speed = 3.9f).observation())
        RecentMotionStore.observe(context, fix(speed = 12f, accuracy = 25.1f).observation())
        RecentMotionStore.observe(context, fix(speed = 12f, ageS = -5).observation())
        assertNull("too slow, too rough, in the future", Steps.wheels(context))
        RecentMotionStore.observe(context, fix(speed = 4f, accuracy = 25f, ageS = 10).observation())
        RecentMotionStore.observe(context, fix(speed = 12f, ageS = 15).observation())
        SystemClock.sleep(10_000)
        measure(112, lastStepS = 1)
        assertEquals("20", field("wheels_age_s"))
        assertEquals("12", field("wheels_steps"))
        // Read 10 s before the fix, so up to 10 s of it may be from before the drive.
        assertEquals("10", field("wheels_gap_s"))
        assertEquals("1", field("step_age_s"))
        assertEquals("12", field("prev_steps"))
        assertEquals("30", field("prev_age_s"))
    }

    @Test fun `a reading without a step since the fix makes the count exact, and later ones add to it`() {
        measure(100)
        SystemClock.sleep(600_000)
        RecentMotionStore.observe(context, fix(speed = 12f).observation())
        SystemClock.sleep(10_000)
        measure(480, lastStepS = 300) // walked to the car, then nothing
        assertEquals("0", field("wheels_steps"))
        assertEquals("0", field("wheels_gap_s"))
        assertEquals("380", field("prev_steps"))
        SystemClock.sleep(10_000)
        measure(494, lastStepS = 2)
        assertEquals("14", field("wheels_steps"))
        assertEquals("0", field("wheels_gap_s"))
        assertEquals("20", field("wheels_age_s"))
    }

    @Test fun `a fix older than the last reading uses it only when no step came between`() {
        measure(100)
        SystemClock.sleep(30_000)
        measure(130, lastStepS = 20)
        RecentMotionStore.observe(context, fix(speed = 12f, ageS = 10).observation())
        measure(133, lastStepS = 1)
        assertEquals("3", field("wheels_steps"))
        assertEquals("0", field("wheels_gap_s"))
        SystemClock.sleep(30_000)
        measure(150, lastStepS = 2)
        RecentMotionStore.observe(context, fix(speed = 12f, ageS = 10).observation())
        measure(150, lastStepS = 2)
        assertEquals("from the older count: an upper limit", "20", field("wheels_steps"))
        assertEquals("30", field("wheels_gap_s"))
    }

    @Test fun `without a count from before the fix the steps since are unknown, not zero`() {
        RecentMotionStore.observe(context, fix(speed = 12f, ageS = 30).observation())
        measure(100, lastStepS = 5)
        assertEquals("30", field("wheels_age_s"))
        for (name in listOf("wheels_steps", "wheels_gap_s", "prev_steps", "prev_age_s")) assertEquals(name, "null", field(name))
    }

    @Test fun `a reboot, another account or an unknown boot starts from nothing`() {
        fun drive() {
            measure(100)
            RecentMotionStore.observe(context, fix(speed = 12f).observation())
        }
        fun assertNothingKnown(why: String) {
            measure(105, lastStepS = 1)
            for (name in listOf("wheels_steps", "wheels_age_s", "prev_steps")) assertEquals("$why $name", "null", field(name))
        }
        drive()
        BootIdentity.testBootCount = 2
        assertNothingKnown("reboot")
        drive()
        GeofencePlugin.incrementAccountEpoch(context)
        assertNothingKnown("account")
        drive()
        BootIdentity.testBootCount = BootIdentity.UNKNOWN_BOOT_COUNT
        assertNothingKnown("unknown boot")
        assertNothingKnown("unknown boot, again")
    }

    @Test fun `a count that falls within a boot voids the one before`() {
        measure(500)
        RecentMotionStore.observe(context, fix(speed = 12f).observation())
        SystemClock.sleep(10_000)
        measure(3, lastStepS = 1)
        assertEquals("backwards", field("prev_steps"))
        assertEquals("null", field("wheels_steps"))
        assertEquals("10", field("wheels_age_s"))
        measure(8, lastStepS = 1)
        assertEquals("5", field("prev_steps"))
        assertEquals("null", field("wheels_steps"))
    }

    // --- the line ---

    @Test fun `a failed reading says why and still names the last wheels fix`() {
        RecentMotionStore.observe(context, fix(speed = 12f, ageS = 7).observation())
        sensor.absent = true
        val line = measure()
        assertEquals("no_sensor", field("read"))
        assertEquals("7", field("wheels_age_s"))
        assertNull(field("wheels_steps", line))
    }

    @Test fun `the line tells a process started for the broadcast from one already running`() {
        fun startedAgo(ms: Long) = ReflectionHelpers.setStaticField(Process::class.java, "sStartElapsedRealtime",
            SystemClock.elapsedRealtime() - ms)
        try {
            startedAgo(700)
            measure()
            assertEquals("true", field("new_process"))
            assertEquals("700", field("process_age_ms"))
            startedAgo(5_000)
            measure()
            assertEquals("false", field("new_process"))
        } finally {
            ReflectionHelpers.setStaticField(Process::class.java, "sStartElapsedRealtime", 0L)
        }
        assertTrue(field("screen_on") in listOf("true", "false"))
        assertTrue(field("app_open") in listOf("true", "false"))
    }

    @Test fun `signed out during the reading, nothing is kept or logged`() {
        sensor.delayMs = 500
        var finished = 0
        StepLog.beside(context, "check") { finished++ }()
        idle(100)
        GeofencePlugin.incrementAccountEpoch(context)
        idle(400)
        assertEquals(1, finished)
        assertTrue(lines().isEmpty())
        assertTrue(context.getSharedPreferences("swipewise_steps", Context.MODE_PRIVATE).all.isEmpty())
    }

    // --- the receivers ---

    private fun store() = MerchantMeta("fence", listOf(MerchantOption("a", "Synthetic", "Retail", "Synthetic Card", 3.0,
        lat = lat, lng = lng)), lat, lng, 100f)

    /** Delivers as Android does, so goAsync works; returns whether the broadcast has ended. */
    private fun BroadcastReceiver.deliver(intent: Intent): () -> Boolean {
        val pending = ReflectionHelpers.callStaticMethod<BroadcastReceiver.PendingResult>(ShadowBroadcastPendingResult::class.java,
            "create", ClassParameter.from(Int::class.java, 0), ClassParameter.from(String::class.java, null),
            ClassParameter.from(android.os.Bundle::class.java, null), ClassParameter.from(Boolean::class.java, false))
        ReflectionHelpers.callInstanceMethod<Unit>(this, "setPendingResult",
            ClassParameter.from(BroadcastReceiver.PendingResult::class.java, pending))
        onReceive(context, intent)
        return { Shadow.extract<ShadowBroadcastPendingResult>(pending).future.isDone }
    }

    private fun check(): () -> Boolean {
        resetArrivalPersistence(context)
        GeofenceMetadataStore(context).write(store())
        val attempt = DwellAlarms.arm(context, "fence", 10)!!
        SystemClock.sleep(10_000)
        location.nextFix = fix()
        return DwellCheckReceiver().deliver(Intent(context, DwellCheckReceiver::class.java).apply {
            action = "com.appsoflife.swipewise.DWELL_CHECK:fence"
            putExtra("token", attempt.token)
            putExtra("recheck_index", 0)
        })
    }

    @Test fun `a check posts at once and its broadcast ends with the reading`() {
        sensor.delayMs = 900
        val ended = check()
        assertEquals("the look for a fix comes first", 1 to 0, location.callCount to sensor.registered)
        idle()
        assertEquals("posted before the reading", 1, poster.postedMetas.size)
        assertTrue(lines().isEmpty())
        assertFalse("held for the reading", ended())
        idle(900)
        assertTrue(ended())
        assertEquals("check", field("at"))
        assertEquals("900", field("ms"))
        assertEquals("900", field("held_ms"))
    }

    @Test fun `a broadcast that waits for its fix is not ended by the reading`() {
        sensor.delayMs = 50
        location.holdCallback = true
        val ended = check()
        idle(1_000)
        assertEquals("0", field("held_ms"))
        assertFalse("the check still waits for its fix", ended())
        location.heldSuccessCallback!!.invoke(fix())
        assertTrue(ended())
        assertEquals(1, poster.postedMetas.size)
    }

    @Test fun `whatever the sensor does, the check decides the same and its broadcast ends`() {
        val cases = mapOf<String, () -> Unit>(
            "ok" to {},
            "timeout" to { sensor.delayMs = null },
            "no_sensor" to { sensor.delayMs = 0; sensor.absent = true },
            "refused" to { sensor.failure = IllegalStateException("synthetic") },
            "no_permission" to { shadowOf(context as Application).denyPermissions("android.permission.ACTIVITY_RECOGNITION") },
        )
        for ((outcome, arrange) in cases) {
            arrange()
            poster.postedMetas.clear()
            val ended = check()
            idle()
            assertEquals("$outcome: posted at once", listOf("a"), poster.postedMetas.map { it.primary.merchantId })
            idle(Steps.LIMIT_MS)
            assertTrue("$outcome: broadcast ended", ended())
            assertEquals(outcome, field("read"))
        }
    }

    @Test fun `a probe settles at once and its broadcast ends with the reading`() {
        sensor.delayMs = 900
        SettleProbe.start(context, fix(speed = 12f, ageS = 1).observation())
        SystemClock.sleep(SettleProbe.INTERVAL_MS)
        location.nextFix = fix(speed = 0f)
        var searches = 0
        ReregisterScheduler.enqueueOverride = { searches++ }
        val ended = SettleProbeReceiver().deliver(Intent(context, SettleProbeReceiver::class.java))
        idle()
        assertEquals(1, searches)
        assertFalse(ended())
        idle(900)
        assertTrue(ended())
        assertEquals("probe", field("at"))
    }

    @Test fun `a buzz comes at once and its broadcast ends with the reading`() {
        DwellCheckReceiver.notificationPoster = DefaultNotificationPoster
        RecentMotionStore.observe(context, fix(speed = 12f).observation())
        SystemClock.sleep(30_000)
        check()
        idle(Steps.LIMIT_MS)
        assertTrue("owed", VisitLock.read(context)!!.buzzDueNanos > 0L)
        SystemClock.sleep(SilentFirst.BUZZ_DELAY_MS)
        val alarm = shadowOf(context.getSystemService(Context.ALARM_SERVICE) as AlarmManager).scheduledAlarms
            .map { shadowOf(it.operation!!).savedIntent }.single { it.component?.className == BuzzReceiver::class.java.name }
        sensor.delayMs = 900
        location.nextFix = fix()
        val ended = BuzzReceiver().deliver(alarm)
        idle()
        assertEquals("buzzed before the reading", 0L, VisitLock.read(context)!!.buzzDueNanos)
        assertFalse(ended())
        idle(900)
        assertTrue(ended())
        assertEquals("buzz", field("at"))
    }

    @Test fun `a release build reads, keeps and logs nothing, and ends the broadcast with the decision`() {
        WalkinLog.enabled = false
        WalkinLog.fileEnabled = false
        RecentMotionStore.observe(context, fix(speed = 12f, ageS = 200).observation())
        val ended = check()
        idle()
        assertEquals(1, poster.postedMetas.size)
        assertTrue(ended())
        assertEquals(0, sensor.registered)
        assertTrue(lines().isEmpty())
        assertTrue(context.getSharedPreferences("swipewise_steps", Context.MODE_PRIVATE).all.isEmpty())
    }

    @Test fun `lines carry no coordinates or store`() {
        RecentMotionStore.observe(context, fix(speed = 12f).observation())
        check()
        idle(Steps.LIMIT_MS)
        assertTrue(Regex("steps at=check read=ok( [a-z_]+=(-?\\d+|null|true|false|backwards))+").matches(lines().single()))
        assertFalse(context.getSharedPreferences("swipewise_steps", Context.MODE_PRIVATE).all.keys.any { "lat" in it || "lng" in it })
    }
}
