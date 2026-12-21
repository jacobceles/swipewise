package com.appsoflife.swipewise

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import com.google.android.gms.tasks.CancellationTokenSource
import org.json.JSONObject

/// Stands in for activity recognition's settle after a boundary EXIT at car speed that AR did
/// not call driving. 2026-12-21: AR had been silent for days; an 18 m/s EXIT counted as on
/// foot, the owed search waited out the five-minute foot deferral, and the stores at the end
/// of the drive were fenced late. [BoundaryGeofenceReceiver] owes that search as a drive and
/// [start]s a chain: an exact alarm every [INTERVAL_MS], at most [MAX_PROBES], one fresh fix
/// each. The first that shows the phone stopped runs the search. Not tracking: the chain keeps
/// only its newest fix, on the phone, to compare the next one with; sign-out clears it.
internal object SettleProbe {
    const val INTERVAL_MS = 60_000L
    const val MAX_PROBES = 10
    /// Two speedless fixes this close are one stop.
    private const val SETTLED_DISTANCE_M = 50.0
    private const val PREFS = "swipewise_reregister"
    private const val KEY_START = "probe_start"
    private const val KEY_COUNT = "probe_count"
    private const val KEY_BOOT = "probe_boot"
    private const val KEY_EPOCH = "probe_epoch"
    private const val KEY_LAST = "probe_last"
    private const val KEY_TOKEN = "probe_token"
    private const val REQ_PROBE = 3002

    enum class Verdict { SETTLED, MOVING, UNKNOWN }

    private data class Chain(val token: Long, val startMs: Long, val count: Int, val last: FixObservation?)

    /// A fresh, sharp fix at car speed: the EXIT was a drive whatever AR says.
    fun atCarSpeed(fix: FixObservation?, nowNanos: Long): Boolean {
        if (fix == null || ArrivalPolicy.isInvalidFix(fix)) return false
        val speed = fix.speedMps ?: return false
        return nowNanos - fix.elapsedRealtimeNanos in 0..ArrivalPolicy.MAX_FIX_AGE_NANOS &&
            fix.accuracyM <= VisitLock.CAR_SPEED_DEPARTURE_MAX_ACCURACY_M && speed >= ArrivalPolicy.CAR_SPEED_MPS
    }

    /// Stopped: at most walking pace, or (no speed) within 50 m of the chain's last fix. No fix,
    /// or one too blurry to name a store, says nothing.
    fun verdict(last: FixObservation?, fix: FixObservation?): Verdict {
        if (fix == null || ArrivalPolicy.isInvalidFix(fix) || fix.accuracyM > ArrivalPolicy.MAX_ACCURACY_M) return Verdict.UNKNOWN
        val speed = fix.speedMps
        if (speed != null) return if (speed <= ArrivalPolicy.MOVING_SPEED_MPS) Verdict.SETTLED else Verdict.MOVING
        if (last == null) return Verdict.UNKNOWN
        return if (distanceM(last.lat, last.lng, fix.lat, fix.lng) <= SETTLED_DISTANCE_M) Verdict.SETTLED else Verdict.MOVING
    }

    /// A new chain from the EXIT fix; replaces any running one.
    fun start(context: Context, exitFix: FixObservation) {
        val boot = BootIdentity.getBootCount(context)
        if (boot == BootIdentity.UNKNOWN_BOOT_COUNT) {
            WalkinLog.w("settle probe: unknown boot count -> fallback alarm only")
            return
        }
        prefs(context).edit().putLong(KEY_TOKEN, java.util.Random().nextLong())
            .putLong(KEY_START, SystemClock.elapsedRealtime()).putInt(KEY_COUNT, 0)
            .putInt(KEY_BOOT, boot).putLong(KEY_EPOCH, GeofencePlugin.currentAccountEpoch(context))
            .putString(KEY_LAST, exitFix.json().toString()).commit()
        arm(context)
    }

    fun probe(context: Context, pending: BroadcastReceiver.PendingResult?) {
        val chain = chain(context)
        val stop = if (chain == null) "no chain" else stopReason(context, chain)
            ?: if (chain.count >= MAX_PROBES) "max probes" else null
        if (chain == null || stop != null) {
            WalkinLog.w("settle probe: stop ($stop)")
            stop(context)
            pending?.finish()
            return
        }
        prefs(context).edit().putInt(KEY_COUNT, chain.count + 1).commit()
        val cts = CancellationTokenSource()
        FreshLocationAcquisition.acquire(context, { chain.last?.elapsedRealtimeNanos ?: 0L },
            ArrivalPolicy.MAX_FIX_AGE_MS, cts.token) { result ->
            try {
                observed(context, chain.token, result)
            } finally {
                cts.cancel()
                pending?.finish()
            }
        }
    }

    /// Why the chain is over, or null: a search or AR's settle has taken over. (A completed
    /// search, the only end of "owed", stops the chain itself: PendingReregister.complete.)
    private fun stopReason(context: Context, chain: Chain): String? = when {
        FootReregister.lastRun(context) > chain.startMs -> "searched"
        ActivityState.isLikelyDriving(context) -> "activity driving"
        else -> null
    }

    private fun observed(context: Context, token: Long, result: AcquisitionResult) {
        // The fix took up to 8 s: sign-out, a new EXIT, a search or AR may have ended this chain.
        val chain = chain(context)?.takeIf { it.token == token } ?: return
        val fix = result.fix
        if (fix != null) {
            val seen = fix.observation()
            VisitLock.observeDeparture(context, fix)
            RecentMotionStore.observe(context, seen)
            ArrivalObserver.sawFix(context, seen)
            ArrivalObserver.observeUnalertedStay(context, seen)
        }
        val stop = stopReason(context, chain) ?: if (result.end == AcquisitionEnd.SECURITY) "no permission" else null
        if (stop != null) {
            WalkinLog.w("settle probe: stop ($stop)")
            stop(context)
            return
        }
        // Only a fix the acquisition accepted (fresh, sharp, newer than the last) is evidence:
        // on a timeout it reports its latest fix, which may be the last one again.
        val observation = if (result.accepted) fix?.observation() else null
        val verdict = verdict(chain.last, observation)
        val now = SystemClock.elapsedRealtime()
        WalkinLog.w("settle probe ${chain.count}: $verdict speed=${observation?.speedMps} acc=${observation?.accuracyM}")
        // Like AR's settle after a drive it skips the foot cooldown. The 60 s since the last
        // search that AR's settle keeps holds by construction: probes start 60 s after the
        // chain, and a search since the chain started ends it.
        if (verdict == Verdict.SETTLED) {
            stop(context)
            FootReregister.mark(context, now)
            PendingReregister.defer(context, FootReregister.COOLDOWN_MS)
            ReregisterScheduler.enqueue(context, DiagnosticsReport.RegistrationTrigger.FALLBACK)
            return
        }
        if (verdict != Verdict.UNKNOWN && observation != null) {
            prefs(context).edit().putString(KEY_LAST, observation.json().toString()).commit()
        }
        if (chain.count >= MAX_PROBES) stop(context) else arm(context)
    }

    private fun chain(context: Context): Chain? {
        val p = prefs(context)
        if (!p.contains(KEY_START) || p.getInt(KEY_BOOT, -1) != BootIdentity.getBootCount(context) ||
            p.getLong(KEY_EPOCH, Long.MIN_VALUE) != GeofencePlugin.currentAccountEpoch(context)) return null
        val last = try { observationFromJson(JSONObject(p.getString(KEY_LAST, null) ?: "")) } catch (_: Exception) { null }
        return Chain(p.getLong(KEY_TOKEN, 0L), p.getLong(KEY_START, 0L), p.getInt(KEY_COUNT, 0), last)
    }

    /// Ends any chain: a settle, a stop condition, or a completed search (PendingReregister.complete).
    fun stop(context: Context) {
        prefs(context).edit().remove(KEY_TOKEN).remove(KEY_START).remove(KEY_COUNT).remove(KEY_BOOT).remove(KEY_EPOCH)
            .remove(KEY_LAST).commit()
        (context.getSystemService(Context.ALARM_SERVICE) as AlarmManager).cancel(pendingIntent(context))
    }

    private fun arm(context: Context) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val at = SystemClock.elapsedRealtime() + INTERVAL_MS
        val pi = pendingIntent(context)
        val exact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            try { am.canScheduleExactAlarms() } catch (_: Exception) { false }
        try {
            if (exact) am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi)
            else am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi)
        } catch (_: SecurityException) {
            am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi)
        }
    }

    private fun pendingIntent(context: Context): PendingIntent = PendingIntent.getBroadcast(context, REQ_PROBE,
        Intent(context, SettleProbeReceiver::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}

class SettleProbeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        WalkinLog.attach(context)
        SettleProbe.probe(context, goAsync())
    }
}
