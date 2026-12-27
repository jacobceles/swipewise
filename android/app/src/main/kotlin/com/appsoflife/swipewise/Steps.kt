package com.appsoflife.swipewise

import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.core.content.ContextCompat
import androidx.core.content.edit

/// Android's step counter: one reading with a limit, and the steps taken since the phone last moved
/// on wheels. A reading that fails says nothing; it never means "no steps". Main looper only.
internal object Steps {
    const val LIMIT_MS = 2_000L
    /// On wheels: a sharp fix at least this fast.
    const val WHEELS_SPEED_MPS = 4f
    const val WHEELS_MAX_ACCURACY_M = 25f

    enum class Missing { NO_PERMISSION, NO_SENSOR, REFUSED, TIMEOUT }

    sealed class Reading {
        abstract val waitedMs: Long

        /** [count] since boot, the last of them taken at [stepNanos], read at [atNanos] (both elapsed realtime). */
        data class Count(val count: Long, val stepNanos: Long, val atNanos: Long, override val waitedMs: Long) : Reading()

        data class None(val why: Missing, override val waitedMs: Long) : Reading()
    }

    /** The sensor seam: tests replace only the sensor. */
    interface Source {
        /**
         * Reports every event to [event] on the main looper until the returned function is called.
         * Null when the phone has no step counter; throws when Android refuses to register.
         */
        fun listen(context: Context, event: (count: Long, stepNanos: Long) -> Unit): (() -> Unit)?
    }

    private val handler = Handler(Looper.getMainLooper())

    object StepCounter : Source {
        override fun listen(context: Context, event: (count: Long, stepNanos: Long) -> Unit): (() -> Unit)? {
            val manager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
            val counter = manager.getDefaultSensor(Sensor.TYPE_STEP_COUNTER) ?: return null
            val listener = object : SensorEventListener {
                override fun onSensorChanged(e: SensorEvent) = event(e.values[0].toLong(), e.timestamp)
                override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
            }
            check(manager.registerListener(listener, counter, SensorManager.SENSOR_DELAY_NORMAL, 0, handler)) { "refused" }
            return { manager.unregisterListener(listener) }
        }
    }

    @Volatile var source: Source = StepCounter

    /// Calls [done] once, within [LIMIT_MS]: the counter's first reading, or why there is none.
    fun read(context: Context, done: (Reading) -> Unit) {
        val start = SystemClock.elapsedRealtime()
        fun waited() = SystemClock.elapsedRealtime() - start
        // Before Android 10 the counter needs no permission.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && ContextCompat.checkSelfPermission(context,
                "android.permission.ACTIVITY_RECOGNITION") != PackageManager.PERMISSION_GRANTED) {
            return done(Reading.None(Missing.NO_PERMISSION, waited()))
        }
        var stop: (() -> Unit)? = null
        var ended = false
        fun end(reading: Reading) {
            if (ended) return
            ended = true
            stop?.invoke()
            done(reading)
        }
        val timeout = Runnable { end(Reading.None(Missing.TIMEOUT, waited())) }
        val listening = try {
            source.listen(context.applicationContext) { count, stepNanos ->
                handler.removeCallbacks(timeout)
                end(Reading.Count(count, stepNanos, SystemClock.elapsedRealtimeNanos(), waited()))
            }
        } catch (_: Exception) {
            return end(Reading.None(Missing.REFUSED, waited()))
        }
        if (listening == null) return end(Reading.None(Missing.NO_SENSOR, waited()))
        stop = listening
        handler.postDelayed(timeout, LIMIT_MS)
    }

    // --- Steps since the last wheels fix ---

    private const val PREFS = "swipewise_steps"

    /** A step count and the elapsed-realtime time it held at; [stepNanos]: the last step in it. */
    private data class Known(val count: Long, val atNanos: Long, val stepNanos: Long)

    /**
     * What a reading adds up to; null: not known in this boot and account.
     * [sinceWheels] counts from [wheelsGapNanos] before the last wheels fix (0: from the fix itself),
     * so with a gap it is an upper limit.
     */
    data class Since(
        val wheelsNanos: Long?,
        val sinceWheels: Long?,
        val wheelsGapNanos: Long?,
        val sincePrevious: Long?,
        val previousNanos: Long?,
        /** The counter fell within one boot: everything counted before is void. */
        val wentBackwards: Boolean,
    )

    /// Every fix the arrival code receives: a sharp one at wheels speed starts the count again, by its
    /// own time. Fence events can't wait for the sensor, so the count then is the newest one that
    /// held at the fix, and [record] makes it exact when no step came since.
    fun sawFix(context: Context, fix: FixObservation, nowNanos: Long) {
        val speed = fix.speedMps ?: return
        val at = fix.elapsedRealtimeNanos
        if (ArrivalPolicy.isInvalidFix(fix) || speed < WHEELS_SPEED_MPS || fix.accuracyM > WHEELS_MAX_ACCURACY_M ||
            at > nowNanos || at <= (wheels(context) ?: 0L)) return
        val last = known(context, "read")
        val base = when {
            last == null -> null
            last.atNanos <= at -> last
            noStepSince(last, at) -> last.copy(atNanos = at)
            // Read after this fix, with a step in between: the older count is the best limit.
            else -> known(context, "base")
        }
        save(context) { putLong("wheels", at).put("base", base) }
    }

    /// Keeps [reading] for the next one and says what came since.
    fun record(context: Context, reading: Reading.Count): Since {
        val previous = known(context, "read")
        val wheels = wheels(context)
        val now = Known(reading.count, reading.atNanos, reading.stepNanos)
        val backwards = previous != null && now.count < previous.count
        val base = if (wheels != null && noStepSince(now, wheels)) now.copy(atNanos = wheels)
            else known(context, "base").takeUnless { backwards }
        save(context) { put("read", now).put("base", base) }
        return Since(wheels, base?.let { now.count - it.count }, base?.let { wheels?.minus(it.atNanos) },
            previous?.takeUnless { backwards }?.let { now.count - it.count }, previous?.atNanos, backwards)
    }

    /// When the phone was last measured on wheels (elapsed nanos); null when never in this boot and account.
    fun wheels(context: Context): Long? = prefs(context)?.getLong("wheels", 0L)?.takeIf { it > 0L }

    private fun noStepSince(known: Known, nanos: Long) = known.stepNanos in 1..minOf(nanos, known.atNanos)

    /** This boot's and account's prefs; null when they hold another's, or the boot is unknown. */
    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).takeIf {
        val boot = BootIdentity.getBootCount(context)
        boot != BootIdentity.UNKNOWN_BOOT_COUNT && it.getInt("boot", BootIdentity.UNKNOWN_BOOT_COUNT) == boot &&
            it.getLong("epoch", Long.MIN_VALUE) == GeofencePlugin.currentAccountEpoch(context)
    }

    private fun known(context: Context, key: String): Known? = prefs(context)?.takeIf { it.contains("${key}_count") }
        ?.let { Known(it.getLong("${key}_count", 0L), it.getLong("${key}_at", 0L), it.getLong("${key}_step", 0L)) }

    private fun save(context: Context, change: SharedPreferences.Editor.() -> Unit) {
        val boot = BootIdentity.getBootCount(context)
        if (boot == BootIdentity.UNKNOWN_BOOT_COUNT) return
        val current = prefs(context) != null
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit {
            if (!current) clear()
            putInt("boot", boot).putLong("epoch", GeofencePlugin.currentAccountEpoch(context))
            change()
        }
    }

    private fun SharedPreferences.Editor.put(key: String, known: Known?) =
        if (known == null) remove("${key}_count").remove("${key}_at").remove("${key}_step")
        else putLong("${key}_count", known.count).putLong("${key}_at", known.atNanos).putLong("${key}_step", known.stepNanos)
}
