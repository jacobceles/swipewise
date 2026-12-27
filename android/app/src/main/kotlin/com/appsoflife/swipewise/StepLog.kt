package com.appsoflife.swipewise

import android.app.ActivityManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock

/// TEMPORARY, debug builds only: measures whether a receiver gets the step count, also in a process
/// that has just started, before anything relies on it. One line per reading, no decision.
internal object StepLog {
    /// Starting an app for a broadcast takes it well under this; older means it was already running.
    private const val NEW_PROCESS_MS = 5_000L

    /// Reads the step counter beside a receiver's decision; returns what the receiver calls instead of
    /// [finish] once it has decided. The reading starts after the receiver's own work has, and the
    /// broadcast ends when both are done: ending it with the decision would take away the few
    /// seconds in which Android lets a background app read a sensor, and measure that instead.
    /// Release builds read nothing and get [finish] back.
    fun beside(context: Context, receiver: String, finish: () -> Unit): () -> Unit {
        if (!WalkinLog.isActive) return finish
        val processMs = SystemClock.elapsedRealtime() - Process.getStartElapsedRealtime()
        val epoch = GeofencePlugin.currentAccountEpoch(context)
        var open = 2
        var decidedMs: Long? = null
        fun leave() { if (--open == 0) finish() }
        Handler(Looper.getMainLooper()).post {
            val device = device(context)
            Steps.read(context) { reading ->
                try {
                    val heldMs = decidedMs?.let { SystemClock.elapsedRealtime() - it } ?: 0L
                    // Signed out meanwhile: the count and the log are the old account's.
                    if (GeofencePlugin.currentAccountEpoch(context) == epoch) WalkinLog.w("steps at=$receiver " +
                        "${describe(context, reading)} held_ms=$heldMs new_process=${processMs < NEW_PROCESS_MS} " +
                        "process_age_ms=$processMs $device")
                } catch (e: Exception) {
                    WalkinLog.w("steps at=$receiver read=log_failed ${e.javaClass.simpleName}")
                } finally {
                    leave()
                }
            }
        }
        return { decidedMs = SystemClock.elapsedRealtime(); leave() }
    }

    private fun describe(context: Context, reading: Steps.Reading): String {
        val now = SystemClock.elapsedRealtimeNanos()
        fun age(nanos: Long?) = nanos?.let { (now - it) / 1_000_000_000L }
        return when (reading) {
            is Steps.Reading.None -> "read=${reading.why.name.lowercase()} ms=${reading.waitedMs} " +
                "wheels_age_s=${age(Steps.wheels(context))}"
            is Steps.Reading.Count -> {
                val since = Steps.record(context, reading)
                "read=ok ms=${reading.waitedMs} " +
                    "step_age_s=${age(reading.stepNanos.takeIf { it in 1..now })} " +
                    "wheels_steps=${since.sinceWheels} wheels_age_s=${age(since.wheelsNanos)} " +
                    "wheels_gap_s=${since.wheelsGapNanos?.div(1_000_000_000L)} " +
                    "prev_steps=${if (since.wentBackwards) "backwards" else since.sincePrevious} prev_age_s=${age(since.previousNanos)}"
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
