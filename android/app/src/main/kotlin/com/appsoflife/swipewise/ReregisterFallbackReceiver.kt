package com.appsoflife.swipewise

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock

/// Safety net: whatever else was to register the owed stores (a look, an activity event, a run)
/// may come late, fail or never happen. This alarm is armed at the persisted deadline and re-arms
/// while the stores remain owed. On wheels it only makes sure that [Looks] is looking.
///
/// Ticks are cheap receiver wakeups; no engine spins up until we actually
/// run. Inexact alarm on purpose — a few minutes of slip is fine for a net,
/// and it needs no exact-alarm grant.
class ReregisterFallbackReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (!PendingReregister.isPending(context)) {
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (now < PendingReregister.due(context, now)) {
            arm(context)
            return
        }
        if (Arrival.judge(context, "fallback").state == Arrival.State.ON_WHEELS) {
            Looks.startIfIdle(context)
            PendingReregister.defer(context, SearchLimit.COOLDOWN_MS)
            return
        }
        ReregisterScheduler.run(context, DiagnosticsReport.RegistrationTrigger.FALLBACK, maySearch = true)
        // Not allowed to search yet: again when it is.
        if (PendingReregister.due(context, now) <= now)
            PendingReregister.defer(context, maxOf(SearchLimit.remaining(context, now), SearchLimit.RUN_GAP_MS))
    }

    companion object {
        fun cancel(context: Context) {
            (context.getSystemService(Context.ALARM_SERVICE) as AlarmManager).cancel(pendingIntent(context))
        }

        fun arm(context: Context) {
            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            am.setAndAllowWhileIdle(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                maxOf(SystemClock.elapsedRealtime(), PendingReregister.due(context)),
                pendingIntent(context),
            )
        }

        private fun pendingIntent(context: Context): PendingIntent {
            val intent = Intent(context, ReregisterFallbackReceiver::class.java)
            return PendingIntent.getBroadcast(
                context,
                REQ_FALLBACK,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        private const val REQ_FALLBACK = 3001
    }
}
