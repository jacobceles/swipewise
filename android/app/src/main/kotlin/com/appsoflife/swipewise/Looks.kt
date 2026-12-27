package com.appsoflife.swipewise

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Build
import android.os.SystemClock
import androidx.core.content.edit
import com.google.android.gms.tasks.CancellationTokenSource
import org.json.JSONObject

/// Looks again, by alarm, while something waits for the answer [Arrival] can't give yet.
///
/// **Stores to register** after leaving the fenced area on wheels: a look every [INTERVAL_MS]. The
/// first below car speed registers the saved stores around it, which is free. Where they don't cover
/// the place, the next look comes [AGAIN_MS] later and may search: the phone is still slow or
/// standing, was proven on foot, or lost the sky (went indoors), and then around the slow fix.
///
/// Not tracking: only the newest slow fix is kept, on the phone, until the stores are registered.
internal object Looks {
    const val INTERVAL_MS = 60_000L
    const val AGAIN_MS = 20_000L
    /// Looks in a row that did not measure a car speed. One that did starts the count again.
    const val MAX_SLOW_LOOKS = 10
    /// No drive is followed longer than this; the fallback alarm still owes the stores.
    const val MAX_DRIVE_MS = 2 * 60 * 60_000L
    private const val SLACK_MS = 1_000L

    private const val PREFS = "swipewise_looks"
    private const val KEY_TOKEN = "search_token"
    private const val KEY_START = "search_start"
    private const val KEY_AT = "search_at"
    private const val KEY_COUNT = "search_count"
    private const val KEY_SLOW = "search_slow"
    private const val KEY_SEEN = "search_seen"
    private const val REQ_LOOK = 3004

    private data class Search(val token: Long, val startMs: Long, val atMs: Long, val count: Int, val slow: FixObservation?,
        val seenNanos: Long)

    /// The fenced area was left on wheels or just after: [exit] is the first look when it is fresh and
    /// slow. Looks count from when it was taken: a late one may be of a car that has parked since.
    fun start(context: Context, exit: FixObservation?) {
        val now = SystemClock.elapsedRealtime()
        val takenMs = exit?.takeIf { !ArrivalPolicy.isInvalidFix(it) }?.let { it.elapsedRealtimeNanos / 1_000_000L } ?: now
        save(context) {
            clearSearch()
            putLong(KEY_TOKEN, java.util.Random().nextLong()).putLong(KEY_START, now).putInt(KEY_COUNT, 0)
            putLong(KEY_AT, (takenMs + INTERVAL_MS).coerceIn(now, now + INTERVAL_MS))
        }
        if (exit != null && (exit.speedMps ?: Float.MAX_VALUE) < ArrivalPolicy.CAR_SPEED_MPS &&
            ArrivalPolicy.isFresh(exit, SystemClock.elapsedRealtimeNanos())) seen(context, exit)
        arm(context)
    }

    fun startIfIdle(context: Context) {
        if (search(context) == null) start(context, null)
    }

    /// Where a registration that runs now belongs: the slow fix that asked for it.
    fun place(context: Context): FixObservation? = search(context)?.slow?.takeIf {
        SystemClock.elapsedRealtimeNanos() - it.elapsedRealtimeNanos in 0..ArrivalPolicy.MAX_IN_FENCE_FIX_AGE_NANOS
    }

    /// The stores are registered.
    fun stopSearch(context: Context) {
        save(context) { clearSearch() }
        arm(context)
    }

    fun clear(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit(commit = true) { clear() }
        arm(context)
    }

    fun look(context: Context, finish: () -> Unit) {
        val now = SystemClock.elapsedRealtime()
        val search = search(context)?.takeIf { now >= it.atMs - SLACK_MS }
        if (search != null && now - search.startMs >= MAX_DRIVE_MS) stopSearch(context)
        val searching = search != null && now - search.startMs < MAX_DRIVE_MS
        if (!searching) {
            arm(context)
            return finish()
        }
        // The next one already, in case the process dies during this one.
        save(context) { putLong(KEY_AT, now + INTERVAL_MS) }
        arm(context)
        val epoch = GeofencePlugin.currentAccountEpoch(context)
        Arrival.readSteps(context, "probe") {
            val cts = CancellationTokenSource()
            FreshLocationAcquisition.acquire(context, { search!!.seenNanos }, ArrivalPolicy.MAX_FIX_AGE_MS, cts.token) { result ->
                try {
                    if (GeofencePlugin.currentAccountEpoch(context) == epoch) looked(context, search!!, result)
                } finally {
                    cts.cancel()
                    finish()
                }
            }
        }
    }

    private fun looked(context: Context, search: Search, result: AcquisitionResult) {
        result.fix?.let { fix ->
            VisitLock.observeDeparture(context, fix)
            RecentMotionStore.observe(context, fix.observation())
            ArrivalObserver.sawFix(context, fix.observation())
            ArrivalObserver.observeUnalertedStay(context, fix.observation())
        }
        // The look took up to 10 s: a registration, a new drive or a sign-out may have ended this one.
        if (search(context)?.token == search.token) {
            if (result.end == AcquisitionEnd.SECURITY) stopSearch(context)
            // Only a fix the acquisition accepted (fresh, sharp, newer than the last) says where the
            // phone is now: on a timeout it reports its latest, which may be the last one again.
            else seen(context, if (result.accepted) result.fix?.observation() else null)
        }
        arm(context)
    }

    /// One look at the search: register, search or look again.
    private fun seen(context: Context, fix: FixObservation?) {
        val search = search(context) ?: return
        val now = SystemClock.elapsedRealtime()
        val speed = fix?.speedMps
        val verdict = Arrival.judge(context, "look")
        if (speed != null && speed >= ArrivalPolicy.CAR_SPEED_MPS) {
            WalkinLog.w("look ${search.count + 1}: speed=$speed -> still driving")
            return save(context) {
                putInt(KEY_COUNT, 0).putLong(KEY_AT, now + INTERVAL_MS).putLong(KEY_SEEN, fix.elapsedRealtimeNanos).remove(KEY_SLOW)
            }
        }
        val again = search.slow != null
        save(context) {
            putInt(KEY_COUNT, search.count + 1)
            putLong(KEY_AT, now + if (speed != null && !again) AGAIN_MS else INTERVAL_MS)
            if (speed != null) putLong(KEY_SEEN, fix.elapsedRealtimeNanos).putString(KEY_SLOW, fix.json().toString())
        }
        val asked = (speed != null || again || verdict.arrived) &&
            ReregisterScheduler.run(context, DiagnosticsReport.RegistrationTrigger.FALLBACK, maySearch = again || verdict.arrived)
        WalkinLog.w("look ${search.count + 1}: speed=$speed acc=${fix?.accuracyM} again=$again -> ${if (asked) "register" else "wait"}")
        if (search.count + 1 >= MAX_SLOW_LOOKS) stopSearch(context)
    }

    // --- This boot's and account's state, and its one alarm. Main looper only. ---

    private fun prefs(context: Context): SharedPreferences? = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).takeIf {
        val boot = BootIdentity.getBootCount(context)
        boot != BootIdentity.UNKNOWN_BOOT_COUNT && it.getInt("boot", BootIdentity.UNKNOWN_BOOT_COUNT) == boot &&
            it.getLong("epoch", Long.MIN_VALUE) == GeofencePlugin.currentAccountEpoch(context)
    }

    private fun save(context: Context, change: SharedPreferences.Editor.() -> Unit) {
        val boot = BootIdentity.getBootCount(context)
        if (boot == BootIdentity.UNKNOWN_BOOT_COUNT) return // The fallback alarm still owes the stores.
        val current = prefs(context) != null
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit(commit = true) {
            if (!current) clear()
            putInt("boot", boot).putLong("epoch", GeofencePlugin.currentAccountEpoch(context))
            change()
        }
    }

    private fun SharedPreferences.Editor.clearSearch() {
        for (key in listOf(KEY_TOKEN, KEY_START, KEY_AT, KEY_COUNT, KEY_SLOW, KEY_SEEN)) remove(key)
    }

    private fun search(context: Context): Search? = prefs(context)?.takeIf { it.contains(KEY_TOKEN) }?.let { p ->
        Search(p.getLong(KEY_TOKEN, 0L), p.getLong(KEY_START, 0L), p.getLong(KEY_AT, 0L), p.getInt(KEY_COUNT, 0),
            p.getString(KEY_SLOW, null)?.let { observationFromJson(JSONObject(it)) }, p.getLong(KEY_SEEN, 0L))
    }

    private fun arm(context: Context) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val pi = PendingIntent.getBroadcast(context, REQ_LOOK, Intent(context, LookReceiver::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val at = search(context)?.atMs ?: return am.cancel(pi)
        val exact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || am.canScheduleExactAlarms()
        try {
            if (exact) return am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi)
        } catch (_: SecurityException) {
            // Taken away since the question.
        }
        am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi)
    }
}

class LookReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        WalkinLog.attach(context)
        val pending: PendingResult? = goAsync()
        Looks.look(context) { pending?.finish() }
    }
}
