package com.appsoflife.swipewise

import android.content.Context
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.time.Instant
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/// One line per decision in the walk-in pipeline, at WARN in logcat so a missed or
/// doubled notification on a connected phone can still be explained.
///
/// Release builds write no text file: structured, consented diagnostics live in
/// the private SQLite recorder. Debug builds keep a bounded copy in no-backup storage,
/// deleted on sign-out. Captures written by earlier debug builds
/// (which may name stores) are deleted by [deleteLegacyFile].
object WalkinLog {
    private const val TAG = "SW.walkin"
    private const val LEGACY_FILE = "walkin.log"

    private const val DEBUG_FILE = "walkin-debug.log"
    private const val ROTATED_FILE = "walkin-debug.log.1"

    /// Debug builds: each posted alert's store table and the feedback on it. The walk-in
    /// log rolls over in about two days, before a travelling phone is back at the laptop.
    private const val ALERT_FILE = "walkin-alerts.log"
    private const val ALERT_ROTATED_FILE = "walkin-alerts.log.1"

    /// Lines name stores and Place IDs, so release builds write none.
    @Volatile internal var enabled: Boolean = BuildConfig.DEBUG

    /// Debug builds also keep the lines on disk (logcat holds about a minute), so a
    /// field miss can be explained later. Never coordinates, tokens or user IDs.
    @Volatile internal var fileEnabled: Boolean = BuildConfig.DEBUG
    internal var maxBytes: Long = 512 * 1024
    internal var alertMaxBytes: Long = 256 * 1024
    @Volatile private var dir: File? = null

    /// Callers skip building costly lines when nothing would record them.
    internal val isActive: Boolean get() = enabled || fileEnabled

    /// Every native entry point calls this; with the file off it deletes any old capture.
    fun attach(context: Context) {
        val noBackup = context.applicationContext.noBackupFilesDir
        synchronized(this) {
            if (fileEnabled) {
                dir = noBackup
            } else {
                dir = null
                delete(noBackup)
            }
        }
    }

    /// Sign-out: the lines name the previous user's stores.
    fun clear(context: Context) = synchronized(this) { delete(context.applicationContext.noBackupFilesDir) }

    private fun delete(noBackup: File) {
        try {
            for (name in listOf(DEBUG_FILE, ROTATED_FILE, ALERT_FILE, ALERT_ROTATED_FILE)) File(noBackup, name).delete()
        } catch (_: Exception) {}
    }

    /// One-time cleanup of the retired text capture; a no-op when absent.
    fun deleteLegacyFile(context: Context) {
        try { java.io.File(context.applicationContext.filesDir, LEGACY_FILE).delete() } catch (_: Exception) {}
    }

    fun w(message: String) {
        if (enabled) Log.w(TAG, message)
        append(DEBUG_FILE, ROTATED_FILE, maxBytes, "${stamp()} $message\n")
    }

    /// Debug builds only: lines kept in the alert record, the first one stamped.
    fun alert(lines: List<String>) {
        if (lines.isEmpty()) return
        append(ALERT_FILE, ALERT_ROTATED_FILE, alertMaxBytes, "${stamp()} ${lines.joinToString("\n")}\n")
    }

    private fun stamp() = "${Instant.now()} [+${SystemClock.elapsedRealtime() / 1000}s]"

    private fun append(name: String, rotatedName: String, limit: Long, text: String) {
        val target = dir ?: return
        if (!fileEnabled) return
        try {
            synchronized(this) {
                val file = File(target, name)
                if (file.length() >= limit) {
                    val rotated = File(target, rotatedName)
                    rotated.delete()
                    file.renameTo(rotated)
                }
                file.appendText(text)
            }
        } catch (_: Exception) {}
    }
}

/// Which store the user is actually in, decided when a dwell timer fires.
///
/// The fence that fired is only a hint: fences overlap (a strip mall's
/// storefronts sit 20-60 m apart and each fence is 100 m), and a cluster fence
/// lists every store within 50 m. With a fresh fix we can do better — look at
/// every fenced store near the user and name the closest one, falling back to a
/// short "one of these" list only when stores are genuinely too close to tell
/// apart at the fix's accuracy.
object StoreResolver {
    /// A second store farther than the closest one by more than the fix's
    /// accuracy, clamped to this range, is ruled out.
    const val MIN_AMBIGUITY_M = 12.0
    const val MAX_AMBIGUITY_M = 25.0

    /// A fix's accuracy is the circle the phone is in two times out of three; this much wider holds
    /// it nineteen times out of twenty. On a city trip the restaurant someone sat in was
    /// 15 m from a 13 m fix, and another 49 m from a 49 m one, both past the list's end.
    private const val LIKELY_CIRCLE = 1.6

    /// At most this many stores in a "you may be at one of these" list. Four cut the
    /// store the user was in from a strip plaza's six storefronts within a 17 m fix
    /// (2026-12-19); the notification text names a few and counts the rest.
    const val MAX_OPTIONS = 8

    /// A fix worse than this can't order stores 25 m apart; name the fence's
    /// own stores instead (capped, closest first).
    const val MAX_ACCURACY_M = 50f

    /// A store must be this close (to its edge) for the user to count as inside it.
    /// A red light 93 m from a nail salon passed the fence check (fence + accuracy +
    /// slack) and posted it (2026-10-17). The fix's accuracy adds no reach (owner,
    /// 2026-12-24: of five alerts for stores past 60 m, none was known right), unless
    /// it is too rough to measure 60 m at all (past [MAX_ACCURACY_M]).
    const val AT_STORE_M = 60.0

    data class Candidate(val option: MerchantOption, val distanceM: Double)

    private fun reachM(accuracyM: Double) = if (accuracyM > MAX_ACCURACY_M) AT_STORE_M + accuracyM else AT_STORE_M

    fun atStore(nearestM: Double, accuracyM: Double): Boolean = nearestM <= reachM(accuracyM)

    /// Stores within [reachM] of the fix, measured to the store's edge rather
    /// than its pin: a big-box store's pin can sit 150 m from where the user
    /// stands inside, while the coffee shop out front is 90 m away.
    fun candidates(options: List<MerchantOption>, lat: Double, lng: Double, reachM: Double): List<Candidate> =
        options.mapNotNull { o ->
            if (!o.walkinEligible || o.lat == null || o.lng == null) {
                null
            } else {
                Candidate(o, maxOf(0.0, distanceM(lat, lng, o.lat, o.lng) - o.footprintM))
            }
        }.filter { it.distanceM <= reachM }

    /// The fallback list when nothing could be resolved: at most [MAX_OPTIONS],
    /// closest to ([lat], [lng]) first; stores without a position go last.
    fun capped(all: List<MerchantOption>, lat: Double?, lng: Double?): List<MerchantOption> =
        uncapped(all, lat, lng).take(MAX_OPTIONS)

    /// Diagnostics only: [capped] cut stores past [MAX_OPTIONS].
    fun cappedTruncated(all: List<MerchantOption>, lat: Double?, lng: Double?): Boolean =
        uncapped(all, lat, lng).size > MAX_OPTIONS

    private fun uncapped(all: List<MerchantOption>, lat: Double?, lng: Double?): List<MerchantOption> {
        val eligible = all.filter { it.walkinEligible }
        val options = eligible.filterNot { it.plaza }.ifEmpty { eligible }
        if (lat == null || lng == null) return foldSameAdvice(options)
        return foldSameAdvice(
            options.sortedBy { o ->
                if (o.lat == null || o.lng == null) Double.MAX_VALUE else distanceM(lat, lng, o.lat, o.lng)
            },
        )
    }

    /// [candidates] are stores within reach of the fix (any order). Returns the
    /// ones to offer, closest first: one store when it is clearly the closest,
    /// else the few that are all about as close.
    ///
    /// A plaza's own pin is dropped whenever a real store is in reach: it sits
    /// mid-lot with a big-box footprint, so it always measured closest and led
    /// the list ahead of the store the user was in (2026-10-19: "JPA Plaza ·
    /// Desi Halal Meat & Fish"). It stays only when it is all there is.
    fun resolve(all: List<Candidate>, accuracyM: Double): List<MerchantOption> =
        resolvedUncapped(all, accuracyM).take(MAX_OPTIONS)

    /// Diagnostics only: [resolve] cut stores past [MAX_OPTIONS].
    fun resolveTruncated(all: List<Candidate>, accuracyM: Double): Boolean =
        resolvedUncapped(all, accuracyM).size > MAX_OPTIONS

    /// How far a store may be and still be offered next to the closest one, [nearestM] away: about
    /// as close, or inside the circle the phone is likely in. A fix that can't order stores at all
    /// (past [MAX_ACCURACY_M]) gets no wider list: it would be everything around.
    fun offeredWithinM(nearestM: Double, accuracyM: Double): Double {
        val aboutAsClose = nearestM + accuracyM.coerceIn(MIN_AMBIGUITY_M, MAX_AMBIGUITY_M)
        return if (accuracyM <= MAX_ACCURACY_M) maxOf(aboutAsClose, LIKELY_CIRCLE * accuracyM) else aboutAsClose
    }

    private fun resolvedUncapped(all: List<Candidate>, accuracyM: Double): List<MerchantOption> {
        val eligible = all.filter { it.option.walkinEligible }
        if (eligible.isEmpty()) return emptyList()
        val candidates = eligible.filterNot { it.option.plaza }.ifEmpty { eligible }
        val sorted = candidates.sortedBy { it.distanceM }
        val withinM = offeredWithinM(sorted.first().distanceM, accuracyM)
        return foldSameAdvice(
            sorted
                .takeWhile { it.distanceM <= withinM }
                .map { it.option },
        )
    }

    /// Resolves the stores of [all] within [atStore] distance for [accuracyM], once the
    /// closest non-plaza one is. Returns `emptyList()` when [all] is
    /// empty (caller falls back to fence options), `null` when the nearest
    /// non-plaza store is too far (`not_at_store`), or the resolved list.
    fun resolveAtStore(all: List<Candidate>, accuracyM: Double): List<MerchantOption>? {
        val nearest = nearestM(all) ?: return emptyList()
        return if (atStore(nearest, accuracyM)) resolve(all.filter { atStore(it.distanceM, accuracyM) }, accuracyM) else null
    }

    /// Edge distance to the closest eligible store, a plaza pin only when it is all
    /// there is; null when there is none.
    fun nearestM(all: List<Candidate>): Double? {
        val eligible = all.filter { it.option.walkinEligible }
        return eligible.filterNot { it.option.plaza }.ifEmpty { eligible }.minOfOrNull { it.distanceM }
    }

    /// A matching same-brand main store may name its counters (Costco/pharmacy,
    /// ShopRite/pharmacy). Equal rewards alone never make independent businesses
    /// interchangeable. Keep their names and choices, in nearest-first order.
    fun foldSameAdvice(options: List<MerchantOption>): List<MerchantOption> {
        val unique = options.distinctBy { it.merchantId }
        return unique.map { option ->
            if (option.mainStore || option.brandId.isNullOrBlank()) option
            else unique.firstOrNull {
                it.mainStore && it.brandId == option.brandId &&
                    it.bestCardName == option.bestCardName && it.bestRate == option.bestRate &&
                    it.bestCurrency == option.bestCurrency && it.bestCost == option.bestCost &&
                    it.noCardReason == option.noCardReason && it.offer == option.offer
            } ?: option
        }.distinctBy { it.merchantId }
    }

    /// [options] with the one the user last picked from a "one of these" list
    /// moved to the front ([picks]: merchant id -> when picked; most recent
    /// wins). Nothing is dropped, so visiting the other store is one tap.
    /// Returns whether a pick reordered the list.
    fun preferPicked(options: List<MerchantOption>, picks: Map<String, Long>): Pair<List<MerchantOption>, Boolean> {
        if (options.size < 2) return options to false
        val usual = options.filter { picks.containsKey(it.merchantId) }
            .maxByOrNull { picks.getValue(it.merchantId) } ?: return options to false
        return (listOf(usual) + options.filter { it !== usual }) to true
    }
}

/// What an update has to put right once, before a receiver reads any state.
object WalkinState {
    fun migrate(context: Context) {
        val p = context.getSharedPreferences("swipewise_walkin_state", Context.MODE_PRIVATE)
        val version = p.getInt("version", 0)
        if (version >= 2) return
        // Frequency-based bans; user mutes and picks are untouched.
        if (version < 1) context.getSharedPreferences("swipewise_resident", Context.MODE_PRIVATE).edit().clear().commit()
        toOneArrivalModel(context)
        p.edit().putInt("version", 2).commit()
    }

    /// 1.0.59 and older: a drive seen there still counts, a silent alert still gets its buzz, and
    /// the settle probe's and buzz's alarms and state go. The stores they owed stay owed, and a
    /// running probe goes on as looks.
    private fun toOneArrivalModel(context: Context) {
        val motion = context.getSharedPreferences("swipewise_recent_motion", Context.MODE_PRIVATE)
        val boot = BootIdentity.getBootCount(context)
        if (boot != BootIdentity.UNKNOWN_BOOT_COUNT && motion.getInt("car_boot", -1) == boot &&
            motion.getLong("car_epoch", Long.MIN_VALUE) == GeofencePlugin.currentAccountEpoch(context))
            Arrival.sawCarBeforeUpdate(context, motion.getLong("car_sample", 0L))
        val recovery = context.getSharedPreferences("swipewise_reregister", Context.MODE_PRIVATE)
        val probing = recovery.contains("probe_start") && recovery.getInt("probe_boot", -1) == boot
        fun drop(name: String, key: (String) -> Boolean) = context.getSharedPreferences(name, Context.MODE_PRIVATE).let { prefs ->
            prefs.edit().apply { prefs.all.keys.filter(key).forEach(::remove) }.commit()
        }
        drop("swipewise_recent_motion") { it.startsWith("car_") }
        drop("swipewise_reregister") { it.startsWith("probe_") || it.startsWith("foot_") || it == "reason" }
        drop("swipewise_steps") { true }
        val alarms = context.getSystemService(Context.ALARM_SERVICE) as android.app.AlarmManager
        for ((request, receiver, action) in listOf(Triple(3002, "SettleProbeReceiver", null),
            Triple(3003, "BuzzReceiver", "com.appsoflife.swipewise.ALERT_BUZZ"))) {
            val intent = android.content.Intent(action).setClassName(context, "com.appsoflife.swipewise.$receiver")
            android.app.PendingIntent.getBroadcast(context, request, intent,
                android.app.PendingIntent.FLAG_NO_CREATE or android.app.PendingIntent.FLAG_IMMUTABLE)?.let {
                alarms.cancel(it)
                it.cancel()
            }
        }
        Looks.startBuzz(context)
        if (probing && PendingReregister.isPending(context)) Looks.startIfIdle(context)
    }
}

/// Great-circle distance in metres. Pure Kotlin (not android.location) so the
/// decisions above are unit-testable on the JVM.
fun distanceM(lat1: Double, lng1: Double, lat2: Double, lng2: Double): Double {
    val r = 6_371_000.0
    val dLat = Math.toRadians(lat2 - lat1)
    val dLng = Math.toRadians(lng2 - lng1)
    val a = sin(dLat / 2) * sin(dLat / 2) +
        cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * sin(dLng / 2) * sin(dLng / 2)
    return r * 2 * atan2(sqrt(a), sqrt(1 - a))
}
