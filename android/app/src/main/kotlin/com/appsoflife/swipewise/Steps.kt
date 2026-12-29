package com.appsoflife.swipewise

import android.content.Context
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

/// Android's step counter: one reading with a limit. A reading that fails says nothing; it never
/// means "no steps". [Arrival] keeps what the readings add up to. Main looper only.
internal object Steps {
    const val LIMIT_MS = 2_000L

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
        if (ended) return listening() // Answered before there was anything to stop.
        stop = listening
        handler.postDelayed(timeout, LIMIT_MS)
    }
}
