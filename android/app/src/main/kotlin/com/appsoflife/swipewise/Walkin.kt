package com.appsoflife.swipewise

import android.content.Context
import android.util.Log
import java.io.File
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/// One line per decision in the walk-in pipeline, at WARN in logcat so a missed or
/// doubled notification on a connected phone can still be explained.
///
/// No arrival text file is written any more: structured, consented diagnostics live in
/// the private SQLite recorder. Captures written by earlier debug builds are left alone;
/// [clear] removes the private debug buffer only on sign-out/account reset.
object WalkinLog {
    private const val TAG = "SW.walkin"
    private const val FILE = "walkin.log"

    @Synchronized
    fun clear(context: Context) {
        try { File(context.applicationContext.filesDir, FILE).delete() } catch (_: Exception) {}
    }

    @Suppress("UNUSED_PARAMETER")
    fun w(context: Context, message: String) {
        Log.w(TAG, message)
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
    /// A second store this much farther than the closest one is ruled out.
    const val AMBIGUITY_M = 35.0

    /// At most this many stores in a "you may be at one of these" list.
    const val MAX_OPTIONS = 4

    /// A fix worse than this can't order stores 35 m apart; name the fence's
    /// own stores instead (capped, closest first).
    const val MAX_ACCURACY_M = 50f

    /// The closest store must be this close (to its edge, plus the fix's
    /// accuracy) for the user to count as inside it. A red light 93 m from a
    /// nail salon passed the fence check (fence + accuracy + slack) and
    /// posted it (2026-10-17).
    const val AT_STORE_M = 60.0

    data class Candidate(val option: MerchantOption, val distanceM: Double)

    fun atStore(nearestM: Double, accuracyM: Double): Boolean = nearestM <= AT_STORE_M + accuracyM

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
    fun capped(all: List<MerchantOption>, lat: Double?, lng: Double?): List<MerchantOption> {
        val eligible = all.filter { it.walkinEligible }
        val options = eligible.filterNot { it.plaza }.ifEmpty { eligible }
        if (lat == null || lng == null) return foldSameAdvice(options).take(MAX_OPTIONS)
        return foldSameAdvice(
            options.sortedBy { o ->
                if (o.lat == null || o.lng == null) Double.MAX_VALUE else distanceM(lat, lng, o.lat, o.lng)
            },
        ).take(MAX_OPTIONS)
    }

    /// [candidates] are stores within reach of the fix (any order). Returns the
    /// ones to offer, closest first: one store when it is clearly the closest,
    /// else the few that are all about as close.
    ///
    /// A plaza's own pin is dropped whenever a real store is in reach: it sits
    /// mid-lot with a big-box footprint, so it always measured closest and led
    /// the list ahead of the store the user was in (2026-10-19: "JPA Plaza ·
    /// Desi Halal Meat & Fish"). It stays only when it is all there is.
    fun resolve(all: List<Candidate>): List<MerchantOption> {
        val eligible = all.filter { it.option.walkinEligible }
        if (eligible.isEmpty()) return emptyList()
        val candidates = eligible.filterNot { it.option.plaza }.ifEmpty { eligible }
        val sorted = candidates.sortedBy { it.distanceM }
        val nearest = sorted.first().distanceM
        return foldSameAdvice(
            sorted
                .takeWhile { it.distanceM <= nearest + AMBIGUITY_M }
                .map { it.option },
        ).take(MAX_OPTIONS)
    }

    /// Resolves [all] and verifies the closest non-plaza candidate is within
    /// [atStore] distance for [accuracyM]. Returns `emptyList()` when [all] is
    /// empty (caller falls back to fence options), `null` when the nearest
    /// non-plaza store is too far (`not_at_store`), or the resolved list.
    fun resolveAtStore(all: List<Candidate>, accuracyM: Double): List<MerchantOption>? {
        val picked = resolve(all)
        if (picked.isEmpty()) return emptyList()
        val eligible = all.filter { it.option.walkinEligible }
        val nearest = eligible.filterNot { it.option.plaza }.ifEmpty { eligible }.minOf { it.distanceM }
        return if (atStore(nearest, accuracyM)) picked else null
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
                    it.bestCurrency == option.bestCurrency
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

/// "One walk-in, one notification": after a store alert posts, any other alert
/// within [RADIUS_M] of it for [WINDOW_MS] is the same visit — overlapping
/// fences entered a few seconds apart, or a neighbour's timer firing while the
/// user is still inside. The per-category cooldown never caught these because
/// neighbouring stores have different categories.
///
/// Only a verified same-store observation extends a visit. A confirmed stay
/// does not become a new arrival merely because time passed.
///
/// Walking to the shop next door is a new visit: when a sharp fix names the
/// store(s) the user is in ([resolved]) and none of them is a store this
/// visit already alerted for, the lock doesn't hold. Indoor drift can't fake
/// it: the store the user is really in stays within [StoreResolver.AMBIGUITY_M]
/// of the closest, so it stays in [resolved]. Only a visit whose own alert was
/// named by a sharp fix remembers its stores: a coarse first alert is a guess,
/// and the sharper look minutes later is a correction, not a new store (Costco
/// Tire Service, then Costco Wholesale, 2026-10-17). Same-brand stores stay held
/// back as the same visit, while independent businesses with equal card advice
/// can confirm as a next-door visit.
object VisitLock {
    const val WINDOW_MS = 20L * 60L * 1000L
    const val LINGER_MS = 2L * 60L * 60L * 1000L
    const val RADIUS_M = 250.0

    const val PROVISIONAL_MS = 5L * 60L * 1000L
    internal const val CONFIRMATION_WINDOW_NANOS = 150_000_000_000L
    /// Past this many spent candidates every candidate counts as spent (storage bound).
    const val MAX_CONSUMED_CANDIDATES = 200
    /// A departure fix must be at least this sharp and this recent.
    const val DEPARTURE_MAX_ACCURACY_M = 100f
    const val DEPARTURE_MAX_FIX_AGE_NANOS = 120_000L * 1_000_000L

    /// [fenceId]: the fence the visit alerted from. [merchantIds] / [advice]:
    /// the store(s) it named and their "card|rate", when a sharp fix named them.
    /// [left]: the user has exited [fenceId] since. [nextDoorCandidateId]: the
    /// independent store named by the previous check, awaiting a second
    /// consecutive check before breaking the visit lock (guards against a
    /// single indoor-drift fix).
    data class Visit(
        val lat: Double,
        val lng: Double,
        val atMillis: Long,
        val fenceId: String? = null,
        val merchantIds: List<String> = emptyList(),
        val advice: List<String> = emptyList(),
        val left: Boolean = false,
        val nextDoorCandidateId: String? = null,
        val createdAtMillis: Long = atMillis,
        val confirmed: Boolean = merchantIds.isNotEmpty(),
        val candidateSampleNanos: Long = 0L,
        val departed: Boolean = false,
        val brandIds: List<String> = emptyList(),
        val candidateObservation: FixObservation? = null,
        val consumedCandidates: Set<String> = emptySet(),
        val consumedAtNanos: Map<String, Long> = emptyMap(),
        val candidateExitNanos: Map<String, Long> = emptyMap(),
        val anchorObservation: FixObservation? = null,
    )

    fun adviceOf(o: MerchantOption): String = "${o.bestCardName}|${o.bestRate}"

    fun isActive(last: Visit?, nowMillis: Long): Boolean {
        if (last == null || last.departed || nowMillis < last.createdAtMillis) return false
        val age = nowMillis - last.atMillis
        if (!last.confirmed || last.merchantIds.isEmpty()) return nowMillis - last.createdAtMillis < PROVISIONAL_MS
        return age < WINDOW_MS || (last.fenceId != null && !last.left && age < WINDOW_MS + LINGER_MS)
    }

    /// Spent next-door candidates hold a visit no longer than the visit's own
    /// longest lock (window + linger since its last verified observation), not until reboot.
    fun holdsSpentCandidates(last: Visit?, nowMillis: Long): Boolean =
        last != null && !last.departed && last.consumedCandidates.isNotEmpty() &&
            nowMillis - last.atMillis in 0 until WINDOW_MS + LINGER_MS

    fun isActive(last: Visit?, nowMillis: Long, lat: Double, lng: Double): Boolean =
        isActive(last, nowMillis) && distanceM(last!!.lat, last.lng, lat, lng) < RADIUS_M

    fun isActive(context: Context, nowMillis: Long, lat: Double, lng: Double): Boolean =
        isActive(read(context), nowMillis, lat, lng)

    /// Returns the merchantId of the new independent store if [resolved]
    /// names a store not yet alerted for in [last], or null otherwise.
    fun nextDoorCandidate(last: Visit, resolved: List<MerchantOption>?): String? {
        if (resolved.isNullOrEmpty() || last.merchantIds.isEmpty()) return null
        if (resolved.any { it.merchantId in last.merchantIds }) return null
        if (resolved.any { it.brandId != null && it.brandId in last.brandIds }) return null
        return resolved.first().merchantId
    }

    /// [resolved]: the stores a sharp fix put the user in, or null when the
    /// fix couldn't tell (no fix, coarse fix, fence options as a fallback).
    /// Requires two consecutive checks naming the same new independent store
    /// before treating it as a next-door move.
    fun isSameVisit(
        last: Visit?,
        lat: Double,
        lng: Double,
        nowMillis: Long,
        resolved: List<MerchantOption>? = null,
        sampleNanos: Long = 0L,
    ): Boolean {
        if (last == null || last.departed) return false
        if (distanceM(last.lat, last.lng, lat, lng) >= RADIUS_M) return false
        if (!isActive(last, nowMillis) && !holdsSpentCandidates(last, nowMillis)) return false
        if (!last.confirmed || last.merchantIds.isEmpty()) return true
        if (!resolved.isNullOrEmpty() &&
            (resolved.any { it.merchantId in last.merchantIds } || resolved.any { it.brandId != null && it.brandId in last.brandIds })
        ) return true
        val candidate = nextDoorCandidate(last, resolved)
        val interval = sampleNanos - last.candidateSampleNanos
        val movedNextDoor = candidate != null && candidate == last.nextDoorCandidateId &&
            last.candidateSampleNanos > 0L &&
            interval in ArrivalPolicy.MIN_INDEPENDENT_INTERVAL_NANOS..CONFIRMATION_WINDOW_NANOS
        return !movedNextDoor
    }

    /// Updates [last] when a check is held back as the same visit: slides the
    /// window, anchors [fenceId], clears [left] (we just verified the user is
    /// still here), and records any first-seen [nextDoorCandidate].
    fun refresh(
        last: Visit,
        nowMillis: Long,
        resolved: List<MerchantOption>? = null,
        fenceId: String? = last.fenceId,
        sampleNanos: Long = 0L,
        lat: Double = last.lat,
        lng: Double = last.lng,
        observation: FixObservation? = null,
        motionBoundaryNanos: Long = 0L,
    ): Visit {
        if (resolved.isNullOrEmpty()) return last
        if (!last.confirmed || last.merchantIds.isEmpty()) {
            return if (isActive(last, nowMillis)) last.copy(
                lat = lat, lng = lng, atMillis = nowMillis,
                fenceId = fenceId, merchantIds = resolved.map { it.merchantId },
                advice = resolved.map(::adviceOf), confirmed = true, left = false,
                nextDoorCandidateId = null, candidateSampleNanos = 0L,
                brandIds = resolved.mapNotNull { it.brandId },
            ) else last
        }
        val candidate = nextDoorCandidate(last, resolved)
        if (candidate != null) {
            if (candidate in last.consumedCandidates || last.consumedCandidates.size >= MAX_CONSUMED_CANDIDATES) return last
            if (last.nextDoorCandidateId != null && candidate != last.nextDoorCandidateId) return last
            if (candidate == last.nextDoorCandidateId && sampleNanos - last.candidateSampleNanos in 0..CONFIRMATION_WINDOW_NANOS) return last
            return last.copy(nextDoorCandidateId = candidate, candidateSampleNanos = sampleNanos,
                candidateObservation = observation)
        }
        val previousAnchor = last.anchorObservation
        val stableReturn = observation != null && previousAnchor != null &&
            resolved.any { it.merchantId in last.merchantIds } &&
            motionBoundaryNanos < previousAnchor.elapsedRealtimeNanos &&
            ArrivalPolicy.independentlyStable(previousAnchor, observation)
        val reset = if (stableReturn) last.consumedAtNanos.filterValues { it < previousAnchor!!.elapsedRealtimeNanos }.keys else emptySet()
        return last.copy(
            atMillis = nowMillis, fenceId = fenceId ?: last.fenceId, left = false,
            nextDoorCandidateId = null, candidateSampleNanos = 0L,
            candidateObservation = null,
            consumedCandidates = last.consumedCandidates - reset,
            consumedAtNanos = last.consumedAtNanos - reset,
            candidateExitNanos = last.candidateExitNanos - reset,
            anchorObservation = if (observation != null &&
                observation.elapsedRealtimeNanos > (previousAnchor?.elapsedRealtimeNanos ?: 0L)) observation else previousAnchor,
        )
    }

    private const val PREFS = "swipewise_visit_lock"

    fun read(context: Context): Visit? {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!p.contains("at")) return null
        val boot = BootIdentity.getBootCount(context)
        val sameBoot = boot != BootIdentity.UNKNOWN_BOOT_COUNT && p.getInt("sample_boot", -1) == boot
        val sameEpoch = p.getLong("sample_epoch", Long.MIN_VALUE) == GeofencePlugin.currentAccountEpoch(context)
        val validEpisode = sameBoot && sameEpoch
        return Visit(
            Double.fromBits(p.getLong("lat", 0L)),
            Double.fromBits(p.getLong("lng", 0L)),
            p.getLong("at", 0L),
            p.getString("fence", null),
            p.getString("ids", "")!!.split(',').filter { it.isNotEmpty() },
            p.getString("advice", "")!!.split('\n').filter { it.isNotEmpty() },
            p.getBoolean("left", false),
            if (validEpisode) p.getString("candidate", null) else null,
            p.getLong("created", p.getLong("at", 0L)),
            p.getInt("schema", 0) == 1 && p.getBoolean("confirmed", false),
            if (validEpisode) p.getLong("candidate_sample", 0L) else 0L,
            p.getBoolean("departed", false),
            p.getString("brands", "")!!.split(',').filter { it.isNotEmpty() },
            if (validEpisode) try { observationFromJson(org.json.JSONObject(p.getString("candidate_observation", null) ?: "")) } catch (_: Exception) { null } else null,
            if (validEpisode) try {
                val json = org.json.JSONArray(p.getString("consumed_candidates", "[]"))
                (0 until json.length()).map { json.getString(it) }.toSet()
            } catch (_: Exception) { emptySet() } else emptySet(),
            if (validEpisode) readLongMap(p.getString("consumed_at", null)) else emptyMap(),
            if (validEpisode) readLongMap(p.getString("candidate_exits", null)) else emptyMap(),
            if (validEpisode) try { observationFromJson(org.json.JSONObject(p.getString("anchor_observation", null) ?: "")) } catch (_: Exception) { null } else null,
        )
    }

    private fun readLongMap(raw: String?): Map<String, Long> = try {
        val json = org.json.JSONObject(raw ?: "{}")
        json.keys().asSequence().associateWith { json.getLong(it) }
    } catch (_: Exception) { emptyMap() }

    fun consumeConfirmation(context: Context, attempt: DwellAttempt) {
        if (!attempt.confirmation || attempt.bootCount != BootIdentity.getBootCount(context) ||
            attempt.accountEpoch != GeofencePlugin.currentAccountEpoch(context)) return
        val candidate = attempt.confirmationCandidateId ?: return
        if (attempt.confirmationCandidateSampleNanos <= 0L) return
        val visit = read(context) ?: return
        if (visit.departed || visit.createdAtMillis != attempt.confirmationAnchorCreatedAtMillis ||
            visit.merchantIds != attempt.confirmationAnchorMerchantIds ||
            candidate in visit.consumedCandidates || visit.consumedCandidates.size >= MAX_CONSUMED_CANDIDATES) return
        val ownsCurrent = visit.nextDoorCandidateId == candidate &&
            visit.candidateSampleNanos == attempt.confirmationCandidateSampleNanos
        write(context, visit.copy(
            consumedCandidates = visit.consumedCandidates + candidate,
            consumedAtNanos = visit.consumedAtNanos + (candidate to android.os.SystemClock.elapsedRealtimeNanos()),
            candidateExitNanos = visit.candidateExitNanos - candidate,
            nextDoorCandidateId = if (ownsCurrent) null else visit.nextDoorCandidateId,
            candidateSampleNanos = if (ownsCurrent) 0L else visit.candidateSampleNanos,
            candidateObservation = if (ownsCurrent) null else visit.candidateObservation,
        ))
    }

    fun recordCandidateExit(context: Context, meta: MerchantMeta, sampleNanos: Long, receiptNanos: Long) {
        val visit = read(context) ?: return
        val ids = meta.options.map { it.merchantId }.filter {
            it in visit.consumedCandidates && sampleNanos > (visit.consumedAtNanos[it] ?: Long.MAX_VALUE)
        }
        if (ids.isEmpty()) return
        write(context, visit.copy(candidateExitNanos = visit.candidateExitNanos + ids.associateWith { receiptNanos }))
    }

    fun recordConfirmationExit(context: Context, attempt: DwellAttempt, meta: MerchantMeta,
        sampleNanos: Long, receiptNanos: Long) {
        val candidate = attempt.confirmationCandidateId ?: return
        val visit = read(context) ?: return
        if (visit.departed || visit.createdAtMillis != attempt.confirmationAnchorCreatedAtMillis ||
            visit.merchantIds != attempt.confirmationAnchorMerchantIds ||
            candidate !in visit.consumedCandidates || meta.options.none { it.merchantId == candidate } ||
            sampleNanos <= attempt.confirmationCandidateSampleNanos) return
        write(context, visit.copy(candidateExitNanos = visit.candidateExitNanos + (candidate to receiptNanos)))
    }

    fun resetCandidateOnEntry(context: Context, meta: MerchantMeta, fix: FixObservation?, receiptNanos: Long) {
        if (fix == null || !ArrivalPolicy.isFresh(fix, receiptNanos) ||
            !ArrivalEvidence.compatible(context, meta, fix)) return
        val visit = read(context) ?: return
        val candidates = StoreResolver.candidates(GeofenceMetadataStore(context).readAll().flatMap { it.options },
            fix.lat, fix.lng, meta.radiusM!!.toDouble() + fix.accuracyM)
        val resolved = StoreResolver.resolveAtStore(candidates, fix.accuracyM.toDouble()).orEmpty()
            .map { it.merchantId }.toSet()
        val ids = meta.options.map { it.merchantId }.filter { id ->
            val exit = visit.candidateExitNanos[id]
            id in resolved && id in visit.consumedCandidates && exit != null && fix.elapsedRealtimeNanos > exit
        }.toSet()
        if (ids.isNotEmpty()) write(context, visit.copy(
            consumedCandidates = visit.consumedCandidates - ids,
            consumedAtNanos = visit.consumedAtNanos - ids,
            candidateExitNanos = visit.candidateExitNanos - ids,
        ))
    }

    /// Record raw EXIT without treating a potentially noisy fence as departure.
    fun markLeft(context: Context, fenceIds: List<String>) {
        val visit = read(context) ?: return
        if (visit.fenceId == null || visit.fenceId !in fenceIds || visit.left) return
        write(context, visit.copy(left = true))
    }

    /// The user re-entered [fenceIds]; if the visit's fence is among them, an
    /// earlier indoor-drift EXIT was a flap and the visit can linger again.
    fun clearLeft(context: Context, fenceIds: List<String>) {
        val visit = read(context) ?: return
        if (visit.fenceId == null || visit.fenceId !in fenceIds || !visit.left) return
        write(context, visit.copy(left = false))
    }

    fun clearLeft(context: Context, fenceId: String) = clearLeft(context, listOf(fenceId))

    /// Raw EXIT can be indoor drift. Only a fresh fix well outside the visit
    /// confirms departure; it is also used by the boundary receiver.
    fun observeDeparture(context: Context, fix: android.location.Location?) {
        if (fix == null || !fix.hasAccuracy() || !fix.accuracy.isFinite() || fix.accuracy <= 0f ||
            fix.accuracy > DEPARTURE_MAX_ACCURACY_M || !fix.latitude.isFinite() || !fix.longitude.isFinite()) return
        val age = android.os.SystemClock.elapsedRealtimeNanos() - fix.elapsedRealtimeNanos
        if (age !in 0..DEPARTURE_MAX_FIX_AGE_NANOS) return
        val visit = read(context) ?: return
        if (fix.elapsedRealtimeNanos <= (visit.anchorObservation?.elapsedRealtimeNanos ?: 0L)) return
        if (distanceM(visit.lat, visit.lng, fix.latitude, fix.longitude) > RADIUS_M + fix.accuracy) {
            write(context, visit.copy(departed = true, left = true, nextDoorCandidateId = null, candidateSampleNanos = 0L))
            NotificationHelper.cancelDwell(context)
        }
    }

    /// commit(), not apply(): two timers can fire back to back, and the second
    /// must see the first one's visit.
    fun write(context: Context, visit: Visit) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putLong("lat", visit.lat.toRawBits())
            .putLong("lng", visit.lng.toRawBits())
            .putLong("at", visit.atMillis)
            .putString("fence", visit.fenceId)
            .putString("ids", visit.merchantIds.joinToString(","))
            .putString("advice", visit.advice.joinToString("\n"))
            .putBoolean("left", visit.left)
            .putString("candidate", visit.nextDoorCandidateId)
            .putInt("sample_boot", BootIdentity.getBootCount(context))
            .putLong("sample_epoch", GeofencePlugin.currentAccountEpoch(context))
            .putInt("schema", 1)
            .putLong("created", visit.createdAtMillis)
            .putBoolean("confirmed", visit.confirmed)
            .putLong("candidate_sample", visit.candidateSampleNanos)
            .putBoolean("departed", visit.departed)
            .putString("brands", visit.brandIds.joinToString(","))
            .putString("candidate_observation", visit.candidateObservation?.json()?.toString())
            .putString("consumed_candidates", org.json.JSONArray(visit.consumedCandidates.toList()).toString())
            .putString("consumed_at", org.json.JSONObject(visit.consumedAtNanos).toString())
            .putString("candidate_exits", org.json.JSONObject(visit.candidateExitNanos).toString())
            .putString("anchor_observation", visit.anchorObservation?.json()?.toString())
            .commit()
    }
}

/// One-time retirement of frequency-based bans; user mutes and picks are untouched.
object WalkinState {
    fun migrate(context: Context, nowMillis: Long = System.currentTimeMillis()) {
        val p = context.getSharedPreferences("swipewise_walkin_state", Context.MODE_PRIVATE)
        if (p.getInt("version", 0) >= 1) return
        context.getSharedPreferences("swipewise_resident", Context.MODE_PRIVATE).edit().clear().commit()
        val visit = VisitLock.read(context)
        if (visit != null && !visit.confirmed && !VisitLock.isActive(visit, nowMillis)) {
            context.getSharedPreferences("swipewise_visit_lock", Context.MODE_PRIVATE).edit().clear().commit()
        }
        p.edit().putInt("version", 1).commit()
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
