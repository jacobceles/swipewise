package com.appsoflife.swipewise

import android.app.ActivityManager
import android.content.Context
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock

/// TEMPORARY, debug builds only: one line per step reading, to measure on real phones whether a
/// receiver gets the count, also in a process that has just started. No decision reads it.
internal object StepLog {
    /// Starting an app for a broadcast takes it well under this; older means it was already running.
    private const val NEW_PROCESS_MS = 5_000L

    fun processAgeMs(): Long = SystemClock.elapsedRealtime() - Process.getStartElapsedRealtime()

    /// [before], [after]: the evidence around [reading]; [processMs]: how old the process was when
    /// it started. `wheels_steps` counts from `wheels_gap_s` before the last wheels: 0 is the wheels
    /// themselves, up to 10 the reading of the look that saw them, below 0 a reading after them, so
    /// steps in between are missing from it.
    fun write(context: Context, receiver: String, reading: Steps.Reading, before: Arrival.Evidence, after: Arrival.Evidence,
        processMs: Long) {
        if (!WalkinLog.isActive) return
        try {
            WalkinLog.w("steps at=$receiver ${describe(reading, before, after)} held_ms=0 " +
                "new_process=${processMs < NEW_PROCESS_MS} process_age_ms=$processMs ${device(context)}")
        } catch (e: Exception) {
            WalkinLog.w("steps at=$receiver read=log_failed ${e.javaClass.simpleName}")
        }
    }

    private fun describe(reading: Steps.Reading, before: Arrival.Evidence, after: Arrival.Evidence): String {
        val now = SystemClock.elapsedRealtimeNanos()
        fun seconds(nanos: Long?) = nanos?.let { it / 1_000_000_000L }
        val wheels = after.wheels.takeIf { it > 0L }
        val wheelsAge = seconds(wheels?.let { now - it })
        return when (reading) {
            is Steps.Reading.None -> "read=${reading.why.name.lowercase()} ms=${reading.waitedMs} wheels_age_s=$wheelsAge"
            is Steps.Reading.Count -> {
                val previous = before.last
                val since = previous?.let { reading.count - it.count }
                "read=ok ms=${reading.waitedMs} " +
                    "step_age_s=${seconds(reading.stepNanos.takeIf { it in 1..now }?.let { now - it })} " +
                    "wheels_steps=${after.walked} wheels_age_s=$wheelsAge " +
                    "wheels_gap_s=${seconds(after.base?.let { base -> wheels?.minus(base.atNanos) })} " +
                    "prev_steps=${if (since != null && since < 0) "backwards" else since} " +
                    "prev_age_s=${seconds(previous?.let { now - it.atNanos })}"
            }
        }
    }

    private fun device(context: Context): String = try {
        val importance = ActivityManager.RunningAppProcessInfo().also(ActivityManager::getMyMemoryState).importance
        val screenOn = (context.getSystemService(Context.POWER_SERVICE) as PowerManager).isInteractive
        "screen_on=$screenOn app_open=${importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND}"
    } catch (_: Exception) {
        "screen_on=null app_open=null"
    }
}
