package com.appsoflife.swipewise

import android.content.Context
import androidx.core.content.edit
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.workDataOf

/// Asks for a background registration, [ReregisterWorker]. Shared by every receiver, so the
/// WorkManager wiring and the limit on paid searches live in one place.
///
/// Expedited: a plain OneTimeWorkRequest can be deferred for minutes under
/// Doze/battery-saver — fatal here, because the whole point is fencing the
/// stores around the user *before* they walk into one. Expedited jobs run
/// near-immediately; if the app's expedited quota is exhausted the request
/// silently degrades to a normal one instead of being dropped.
object ReregisterScheduler {
    const val UNIQUE_WORK = "swipewise.geofence.reregister"
    /// Its own work: one that may search waits for a network, this one needs none.
    const val SAVED_WORK = "swipewise.geofence.reregister.saved"
    internal const val SAVED_ONLY = "saved_only"
    @Volatile var enqueueOverride: ((Context) -> Unit)? = null
    internal var enqueueUniqueWork: (Context, String, ExistingWorkPolicy, OneTimeWorkRequest) -> Unit =
        { context, name, policy, request ->
            WorkManager.getInstance(context).enqueueUniqueWork(name, policy, request)
        }

    /// A path that may need the Places API to find nearby merchants is
    /// gated on connectivity: WorkManager defers it until a network is
    /// available instead of firing offline only to fail and burn a retry. Shared
    /// with [BootReceiver] and [MainActivity]'s periodic validation.
    val networkConstraints: Constraints = Constraints.Builder()
        .setRequiredNetworkType(NetworkType.CONNECTED)
        .build()

    /// The stores are owed: register them from the saved list, or with [maySearch] and
    /// [SearchLimit]'s leave also by a search. False when it is too soon for either.
    internal fun run(context: Context, trigger: DiagnosticsReport.RegistrationTrigger, maySearch: Boolean): Boolean {
        val now = android.os.SystemClock.elapsedRealtime()
        // The run that failed tried the saved list too.
        if (PendingReregister.backingOff(context, now)) return false
        val search = maySearch && SearchLimit.remaining(context, now) == 0L
        if (!search && SearchLimit.ranWithin(context, SearchLimit.RUN_GAP_MS, now)) return false
        SearchLimit.ran(context, now, reserve = search)
        if (search) PendingReregister.defer(context, SearchLimit.COOLDOWN_MS)
        enqueue(context, trigger, savedOnly = !search)
        return true
    }

    internal fun enqueue(context: Context, trigger: DiagnosticsReport.RegistrationTrigger, savedOnly: Boolean = false) {
        ReregisterTrigger.note(context, trigger)
        enqueueOverride?.let { it(context); return }
        val request = OneTimeWorkRequestBuilder<ReregisterWorker>()
            .addTag(ReregisterTrigger.ONCE_TAG)
            .setInputData(workDataOf(SAVED_ONLY to savedOnly))
            .setConstraints(if (savedOnly) Constraints.NONE else networkConstraints)
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .build()
        // Never interrupt a running engine or accumulate headless engines.
        // Persisted generation/deadline state keeps later recovery owed.
        enqueueUniqueWork(
            context,
            if (savedOnly) SAVED_WORK else UNIQUE_WORK,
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

/// A search costs money, so the receivers ask for at most one per [COOLDOWN_MS]: in a dense area
/// the boundary is only 150–300 m, and crossing it on foot or between red lights ran a fresh
/// Places search each time (4 in 4 min, 2026-10-17). Registering from the saved list is free and
/// only keeps [RUN_GAP_MS], since every run starts an engine.
object SearchLimit {
    const val COOLDOWN_MS = 5L * 60L * 1000L
    const val RUN_GAP_MS = 60_000L
    private const val PREFS = "swipewise_reregister"
    private const val KEY_SEARCHED = "searched_at"
    /// Set aside for a run that has not said yet whether it searched.
    private const val KEY_RESERVED = "search_reserved"
    private const val KEY_RAN = "ran_at"

    fun remaining(context: Context, nowMillis: Long = android.os.SystemClock.elapsedRealtime()): Long =
        since(context, KEY_SEARCHED, nowMillis)?.let { (COOLDOWN_MS - it).coerceIn(0L, COOLDOWN_MS) } ?: 0L

    fun ranWithin(context: Context, ms: Long, nowMillis: Long): Boolean =
        since(context, KEY_RAN, nowMillis)?.let { it in 0 until ms } == true

    /// A run goes out. One that may search counts as a search until it says otherwise: it may die first.
    fun ran(context: Context, nowMillis: Long, reserve: Boolean) = save(context) {
        putLong(KEY_RAN, nowMillis)
        if (reserve) putLong(KEY_SEARCHED, nowMillis).putBoolean(KEY_RESERVED, true)
    }

    /// A run that was allowed to search ended, having [searched] or not.
    fun ended(context: Context, searched: Boolean, nowMillis: Long = android.os.SystemClock.elapsedRealtime()) {
        val reserved = prefs(context).getBoolean(KEY_RESERVED, false)
        save(context) {
            if (searched) putLong(KEY_SEARCHED, nowMillis) else if (reserved) remove(KEY_SEARCHED)
            remove(KEY_RESERVED)
        }
    }

    /// Milliseconds since [key]'s time in this boot; null when there is none.
    private fun since(context: Context, key: String, nowMillis: Long): Long? = prefs(context).takeIf {
        it.contains(key) && it.getInt("search_boot", -1) == BootIdentity.getBootCount(context)
    }?.let { nowMillis - it.getLong(key, 0L) }

    private fun save(context: Context, change: android.content.SharedPreferences.Editor.() -> Unit) {
        val boot = BootIdentity.getBootCount(context)
        val current = prefs(context).getInt("search_boot", -1) == boot
        prefs(context).edit(commit = true) {
            if (!current) remove(KEY_SEARCHED).remove(KEY_RAN).remove(KEY_RESERVED)
            putInt("search_boot", boot)
            change()
        }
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

    fun generation(context: Context): Long = prefs(context).getLong("generation", 0L)

    fun forceRecovery(context: Context): Boolean = prefs(context).getBoolean("force", false)

    fun due(context: Context, now: Long = android.os.SystemClock.elapsedRealtime()): Long {
        val p = prefs(context)
        return if (p.getInt("boot", -1) == BootIdentity.getBootCount(context)) p.getLong("due", now) else now
    }

    fun request(context: Context, delayMs: Long, force: Boolean = false,
        now: Long = android.os.SystemClock.elapsedRealtime()): Long {
        val p = prefs(context)
        val next = generation(context) + 1L
        val deadline = if (isPending(context)) minOf(due(context, now), now + delayMs) else now + delayMs
        p.edit().putBoolean(KEY_PENDING, true).putLong("generation", next)
            .putLong("due", deadline)
            .putInt("boot", BootIdentity.getBootCount(context))
            .putBoolean("force", force || forceRecovery(context)).commit()
        ReregisterFallbackReceiver.arm(context)
        return next
    }

    /// A partial search or a failed worker: retry at 5, then 15, then 60 min. The due
    /// replaces the placeholder of the run that just finished ([servedGeneration]); a
    /// newer request that arrived meanwhile keeps its earlier due.
    fun retryLater(context: Context, servedGeneration: Long,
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
        if (!owed) edit.putLong("generation", generation(context) + 1L)
        edit.commit()
        ReregisterFallbackReceiver.arm(context)
    }

    /// Whether a failed run is waiting out its delay.
    fun backingOff(context: Context, now: Long): Boolean =
        isPending(context) && prefs(context).getInt(KEY_BACKOFF, 0) > 0 && now < due(context, now)

    /// A healthy registration, a boundary EXIT or the end of a drive.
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
            Looks.stopSearch(context)
        }
        retryLater(context, servedGeneration)
    }

    fun complete(context: Context, expectedGeneration: Long): Boolean {
        resetBackoff(context)
        if (generation(context) != expectedGeneration) return false
        prefs(context).edit().putBoolean(KEY_PENDING, false).remove("due").remove("force").commit()
        ReregisterFallbackReceiver.cancel(context)
        Looks.stopSearch(context)
        return true
    }

    fun isPending(context: Context): Boolean =
        prefs(context).getBoolean(KEY_PENDING, false)

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
