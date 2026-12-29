package com.appsoflife.swipewise

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.hardware.Sensor
import android.hardware.SensorManager
import android.location.Location
import android.os.Process
import android.os.SystemClock
import com.google.android.gms.location.Geofence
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
 * The step counter: what it reads, keeps and logs, and that no receiver depends on an answer.
 * Synthetic store, relative times only.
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
        /** Answers inside [listen], before it returns. */
        var atOnce = false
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
            if (atOnce) event(count, stepNanos)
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
        for (name in listOf("swipewise_arrival", "swipewise_recent_motion", "swipewise_reregister"))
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

    /** One log line, as a receiver reading before it decides. */
    private fun measure(count: Long = sensor.count, lastStepS: Long = 60): String {
        sensor.count = count
        sensor.stepNanos = ago(lastStepS)
        Arrival.readSteps(context, "check") {}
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

    @Test fun `an answer that comes while registering also ends the listening, without a timeout`() {
        sensor.atOnce = true
        sensor.delayMs = null
        assertEquals(100L, (readOnce() as Steps.Reading.Count).count)
    }

    @Test fun `evidence saved by an older build reads back, and its drive is not judged`() {
        fun drive() = Arrival.sawFix(context, fix(speed = 12f).observation(), SystemClock.elapsedRealtimeNanos())
        drive()
        val prefs = context.getSharedPreferences("swipewise_arrival", Context.MODE_PRIVATE)
        val old = org.json.JSONObject(prefs.getString("evidence", null)!!).apply { remove("driveStart"); remove("vehicle") }
        prefs.edit().putString("evidence", old.toString()).commit()
        val wheels = Arrival.evidence(context).wheels
        assertTrue(wheels > 0L)
        SystemClock.sleep(90_000)
        drive()
        assertTrue(Arrival.evidence(context).wheels > wheels)
        assertNull(Arrival.evidence(context).activitySilent(SystemClock.elapsedRealtimeNanos()))
        SystemClock.sleep(6 * 60_000L)
        drive()
        SystemClock.sleep(90_000)
        drive()
        assertEquals("the next drive", true, Arrival.evidence(context).activitySilent(SystemClock.elapsedRealtimeNanos()))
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

    private fun walked() = Arrival.evidence(context).walked

    @Test fun `counting starts at the first reading after the wheels, never at one from before`() {
        measure(100)
        SystemClock.sleep(20_000)
        RecentMotionStore.observe(context, fix(speed = 4f, accuracy = 25f, ageS = 9).observation())
        measure(112, lastStepS = 1)
        assertEquals("9", field("wheels_age_s"))
        assertEquals("the 12 may be from before the drive", "0", field("wheels_steps"))
        assertEquals("9 s of steps after the wheels are missing", "-9", field("wheels_gap_s"))
        assertEquals("12", field("prev_steps"))
        assertEquals("20", field("prev_age_s"))
        SystemClock.sleep(10_000)
        measure(121, lastStepS = 1)
        assertEquals("9", field("wheels_steps"))
        assertEquals("1", field("step_age_s"))
    }

    @Test fun `a reading without a step since the wheels makes the count exact`() {
        RecentMotionStore.observe(context, fix(speed = 12f).observation())
        SystemClock.sleep(10_000)
        measure(480, lastStepS = 300) // walked to the car, then nothing
        assertEquals("0", field("wheels_steps"))
        assertEquals("0", field("wheels_gap_s"))
        measure(494, lastStepS = 2)
        assertEquals("14", field("wheels_steps"))
    }

    @Test fun `a reboot, another account or an unknown boot starts from nothing`() {
        fun drive() {
            RecentMotionStore.observe(context, fix(speed = 12f).observation())
            measure(100)
            assertEquals(0L, walked())
        }
        fun assertNothingKnown(why: String) {
            measure(105, lastStepS = 1)
            for (name in listOf("wheels_steps", "wheels_age_s", "prev_steps")) assertEquals("$why $name", "null", field(name))
            assertNull(why, walked())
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

    @Test fun `a count that falls within a boot is said to`() {
        RecentMotionStore.observe(context, fix(speed = 12f).observation())
        measure(500)
        measure(3, lastStepS = 0)
        assertEquals("backwards", field("prev_steps"))
        assertEquals("0", field("wheels_steps"))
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
        Arrival.readSteps(context, "check") { finished++ }
        idle(100)
        GeofencePlugin.incrementAccountEpoch(context)
        idle(400)
        assertEquals(1, finished)
        assertTrue(lines().isEmpty())
        assertTrue(context.getSharedPreferences("swipewise_arrival", Context.MODE_PRIVATE).all.isEmpty())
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

    private fun fence(transition: Int, at: Location) = Intent()
        .putExtra("com.google.android.location.intent.extra.transition", transition)
        .putExtra("com.google.android.location.intent.extra.geofence_list", ArrayList<ByteArray>())
        .putExtra("com.google.android.location.intent.extra.triggering_location", at)

    /** Each delivers a fence event, and the name its reading is logged under. */
    private val fences = listOf<Triple<String, () -> BroadcastReceiver, Int>>(
        Triple("enter", ::MerchantGeofenceReceiver, Geofence.GEOFENCE_TRANSITION_ENTER),
        Triple("exit", ::MerchantGeofenceReceiver, Geofence.GEOFENCE_TRANSITION_EXIT),
        Triple("boundary", ::BoundaryGeofenceReceiver, Geofence.GEOFENCE_TRANSITION_EXIT))

    @Test fun `every fence event reads the steps after its own work, so the walk in counts from there`() {
        for ((name, receiver, transition) in fences) {
            resetArrivalPersistence(context)
            sensor.delayMs = 700
            sensor.count = 100
            sensor.stepNanos = ago(1)
            val ended = receiver().deliver(fence(transition, fix(speed = 5f, ageS = 3)))
            assertTrue("$name: its fix is seen first", Arrival.evidence(context).wheels > 0L)
            assertFalse(name, ended())
            idle(700)
            assertTrue(name, ended())
            assertEquals(name, field("at"))
            SystemClock.sleep(10_000)
            sensor.delayMs = 0
            measure(110, lastStepS = 1)
            assertEquals(name, 10L, walked())
        }
    }

    @Test fun `a fence event that gets no reading says nothing about the phone, and ends in 2 s`() {
        for ((name, receiver, transition) in fences) {
            resetArrivalPersistence(context)
            sensor.delayMs = 0
            measure()
            sensor.delayMs = null
            val ended = receiver().deliver(fence(transition, fix(speed = 12f)))
            idle(Steps.LIMIT_MS)
            assertTrue(name, ended())
            assertEquals("timeout", field("read"))
            assertTrue("$name: only alarms are sure to be allowed", Arrival.evidence(context).readable)
        }
    }

    @Test fun `a check looks for its fix once the steps are read, 2 s later at most`() {
        sensor.delayMs = 900
        val ended = check()
        idle(899)
        assertEquals("reading first", 1 to 0, sensor.registered to location.callCount)
        assertFalse(ended())
        idle(1)
        assertEquals(1, poster.postedMetas.size)
        assertTrue(ended())
        assertEquals("check", field("at"))
        assertEquals("900", field("ms"))
        assertEquals("0", field("held_ms"))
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
            idle(Steps.LIMIT_MS)
            assertEquals("$outcome: posted", listOf("a"), poster.postedMetas.map { it.primary.merchantId })
            assertTrue("$outcome: broadcast ended", ended())
            assertEquals(outcome, field("read"))
        }
    }

    @Test fun `a release build reads and decides the same, and logs nothing`() {
        WalkinLog.enabled = false
        WalkinLog.fileEnabled = false
        val ended = check()
        idle()
        assertEquals(1, poster.postedMetas.size)
        assertTrue(ended())
        assertEquals(1, sensor.registered)
        assertTrue(lines().isEmpty())
    }

    @Test fun `lines carry no coordinates or store`() {
        RecentMotionStore.observe(context, fix(speed = 12f).observation())
        check()
        idle(Steps.LIMIT_MS)
        assertTrue(Regex("steps at=check read=ok( [a-z_]+=(-?\\d+|null|true|false|backwards))+").matches(lines().single()))
        assertFalse(context.getSharedPreferences("swipewise_arrival", Context.MODE_PRIVATE).all.keys.any { "lat" in it || "lng" in it })
    }
}
