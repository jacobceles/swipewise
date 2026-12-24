package com.appsoflife.swipewise

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager

/// Enqueues the one-shot geofence re-registration [ReregisterWorker].
/// Shared by [BoundaryGeofenceReceiver] (crossed into a new area),
/// [ActivityTransitionReceiver] (settled after a drive), and
/// [ReregisterFallbackReceiver] (safety-net alarm and [SettleProbe]) so the WorkManager
/// wiring lives in one place.
///
/// Expedited: a plain OneTimeWorkRequest can be deferred for minutes under
/// Doze/battery-saver — fatal here, because the whole point is fencing the
/// stores around the user *before* they walk into one. Expedited jobs run
/// near-immediately; if the app's expedited quota is exhausted the request
/// silently degrades to a normal one instead of being dropped.
object ReregisterScheduler {
    const val UNIQUE_WORK = "swipewise.geofence.reregister"
    @Volatile var enqueueOverride: ((Context) -> Unit)? = null
    internal var enqueueUniqueWork: (Context, String, ExistingWorkPolicy, OneTimeWorkRequest) -> Unit =
        { context, name, policy, request ->
            WorkManager.getInstance(context).enqueueUniqueWork(name, policy, request)
        }

    /// Every reregister path needs the Places API to find nearby merchants, so
    /// gate the work on connectivity: WorkManager defers it until a network is
    /// available instead of firing offline only to fail and burn a retry. Shared
    /// with [BootReceiver] and [MainActivity]'s periodic validation.
    val networkConstraints: Constraints = Constraints.Builder()
        .setRequiredNetworkType(NetworkType.CONNECTED)
        .build()

    internal fun enqueue(context: Context, trigger: DiagnosticsReport.RegistrationTrigger) {
        ReregisterTrigger.note(context, trigger)
        enqueueOverride?.let { it(context); return }
        val request = OneTimeWorkRequestBuilder<ReregisterWorker>()
            .addTag(ReregisterTrigger.ONCE_TAG)
            .setConstraints(networkConstraints)
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .build()
        // Never interrupt a running engine or accumulate headless engines.
        // Persisted generation/deadline state keeps later recovery owed.
        enqueueUniqueWork(
            context,
            UNIQUE_WORK,
            ExistingWorkPolicy.KEEP,
            request,
        )
    }
}

/// What last asked for a background registration; diagnostics only. One-time requests
/// carry [ONCE_TAG]; the 12-hour validation request does not, so an untagged run is periodic.
/// KEEP coalesces requests, so a run reports the latest one before it started.
internal object ReregisterTrigger {
    const val ONCE_TAG = "swipewise.reregister.once"
    private const val PREFS = "swipewise_reregister"
    private const val KEY = "trigger"

    fun note(context: Context, trigger: DiagnosticsReport.RegistrationTrigger) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, trigger.name).apply()
    }

    fun forRun(context: Context, tags: Set<String>): DiagnosticsReport.RegistrationTrigger? {
        if (ONCE_TAG !in tags) return DiagnosticsReport.RegistrationTrigger.PERIODIC
        val stored = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null)
        return DiagnosticsReport.RegistrationTrigger.entries.firstOrNull { it.name == stored }
    }
}

/// When the last re-registration on foot (boundary EXIT, not driving) ran.
/// In a dense area the boundary is only 150–300 m, so walking — or slow city
/// traffic that activity recognition calls walking — crossed it every minute
/// and ran a fresh Places search each time (4 in 4 min, 2026-10-17).
object FootReregister {
    const val COOLDOWN_MS = 5L * 60L * 1000L
    const val BYPASS_MIN_MS = 60_000L
    private const val PREFS = "swipewise_reregister"
    private const val KEY_AT = "foot_at"

    fun tooSoon(context: Context, nowMillis: Long): Boolean =
        remaining(context, nowMillis) > 0L

    fun remaining(context: Context, nowMillis: Long = android.os.SystemClock.elapsedRealtime()): Long {
        val p = prefs(context)
        if (p.getInt("foot_boot", -1) != BootIdentity.getBootCount(context)) return 0L
        return (p.getLong(KEY_AT, -COOLDOWN_MS) + COOLDOWN_MS - nowMillis).coerceIn(0L, COOLDOWN_MS)
    }

    /// When the last search on foot or after a settle was marked (elapsed realtime, this boot); 0 when none.
    fun lastRun(context: Context): Long {
        val p = prefs(context)
        return if (p.getInt("foot_boot", -1) == BootIdentity.getBootCount(context)) p.getLong(KEY_AT, 0L) else 0L
    }

    fun mark(context: Context, nowMillis: Long) {
        prefs(context).edit().putLong(KEY_AT, nowMillis)
            .putInt("foot_boot", BootIdentity.getBootCount(context)).apply()
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}

/// Recovery stays owed until a registration for its generation succeeds.
object PendingReregister {
    private const val PREFS = "swipewise_reregister"
    private const val KEY_PENDING = "pending"
    private const val KEY_BACKOFF = "backoff_step"
    private val BACKOFF_MS = longArrayOf(5L * 60_000L, 15L * 60_000L, 60L * 60_000L)
    /// Reasons whose settle skips the 5 min foot cooldown (60 s since the last run still applies).
    val BYPASS_REASONS = setOf("driving", "post_drive", "os_recovery")

    fun generation(context: Context): Long = prefs(context).getLong("generation", 0L)

    fun forceRecovery(context: Context): Boolean = prefs(context).getBoolean("force", false)

    fun due(context: Context, now: Long = android.os.SystemClock.elapsedRealtime()): Long {
        val p = prefs(context)
        return if (p.getInt("boot", -1) == BootIdentity.getBootCount(context)) p.getLong("due", now) else now
    }

    fun request(context: Context, delayMs: Long, reason: String, force: Boolean = false,
        now: Long = android.os.SystemClock.elapsedRealtime()): Long {
        val p = prefs(context)
        val next = generation(context) + 1L
        val deadline = if (isPending(context)) minOf(due(context, now), now + delayMs) else now + delayMs
        p.edit().putBoolean(KEY_PENDING, true).putLong("generation", next)
            .putLong("due", deadline).putString("reason", reason)
            .putInt("boot", BootIdentity.getBootCount(context))
            .putBoolean("force", force || forceRecovery(context)).commit()
        ReregisterFallbackReceiver.arm(context)
        return next
    }

    /// A partial search or a failed worker: retry at 5, then 15, then 60 min. The due
    /// replaces the placeholder of the run that just finished ([servedGeneration]); a
    /// newer request that arrived meanwhile keeps its earlier due and reason. The first
    /// failure keeps a [BYPASS_REASONS] reason, so the next settle retries it; later ones
    /// take [reason] and wait for the backoff.
    fun retryLater(context: Context, reason: String, servedGeneration: Long,
        now: Long = android.os.SystemClock.elapsedRealtime()) {
        val p = prefs(context)
        val step = p.getInt(KEY_BACKOFF, 0)
        val delay = BACKOFF_MS[minOf(step, BACKOFF_MS.lastIndex)]
        val owed = isPending(context)
        val newer = owed && generation(context) != servedGeneration
        val edit = p.edit().putBoolean(KEY_PENDING, true)
            .putLong("due", if (newer) minOf(due(context, now), now + delay) else now + delay)
            .putInt("boot", BootIdentity.getBootCount(context))
            .putInt(KEY_BACKOFF, step + 1)
        if (!newer && !(step == 0 && reason(context) in BYPASS_REASONS)) edit.putString("reason", reason)
        if (!owed) edit.putLong("generation", generation(context) + 1L)
        edit.commit()
        ReregisterFallbackReceiver.arm(context)
    }

    /// A healthy registration, a boundary EXIT or a settle after a drive.
    fun resetBackoff(context: Context) {
        prefs(context).edit().remove(KEY_BACKOFF).commit()
    }

    fun defer(context: Context, delayMs: Long, now: Long = android.os.SystemClock.elapsedRealtime()) {
        prefs(context).edit().putLong("due", now + delayMs)
            .putInt("boot", BootIdentity.getBootCount(context)).commit()
        ReregisterFallbackReceiver.arm(context)
    }

    /// Fences are in place, but from a partial search or a rough fix: [retryLater], in one step
    /// with the registration, so a process death in between can't lose what is owed.
    fun registeredPartly(context: Context, servedGeneration: Long) {
        if (generation(context) == servedGeneration) {
            prefs(context).edit().remove("force").commit()
            SettleProbe.stop(context)
        }
        retryLater(context, "coverage", servedGeneration)
    }

    fun complete(context: Context, expectedGeneration: Long): Boolean {
        resetBackoff(context)
        if (generation(context) != expectedGeneration) return false
        prefs(context).edit().putBoolean(KEY_PENDING, false).remove("due").remove("force").remove("reason").commit()
        ReregisterFallbackReceiver.cancel(context)
        SettleProbe.stop(context)
        return true
    }

    fun isPending(context: Context): Boolean =
        prefs(context).getBoolean(KEY_PENDING, false)

    fun reason(context: Context): String? = prefs(context).getString("reason", null)

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
