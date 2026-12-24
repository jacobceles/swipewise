package com.appsoflife.swipewise

import android.content.Context
import android.os.SystemClock
import java.util.Random

/// A next-door candidate as one confirmation attempt saw it: the visit it belongs
/// to and the sample that first named it, which versions the candidate. The
/// confirmation is stale as soon as the visit's pending candidate is no longer
/// this exact ref.
data class CandidateRef(val visitId: Long, val candidateId: String, val sampleNanos: Long)

/// Where the visit state machine is, derived from the one persisted [VisitLock.Visit]
/// and the clock (expiry is a time transition, evaluated on read).
sealed interface VisitState {
    /// No visit, a confirmed departure, or every lock expired.
    data object None : VisitState

    /// A legacy visit that never named a store: a fixed correction window.
    data class Provisional(val visit: VisitLock.Visit) : VisitState

    /// A named anchor holds nearby alerts. [spentOnly]: its own lock has lapsed and
    /// only spent next-door candidates still hold it.
    data class Visiting(val visit: VisitLock.Visit, val spentOnly: Boolean) : VisitState

    /// As [Visiting], with one independent store awaiting a second sample.
    data class NextDoorPending(val visit: VisitLock.Visit, val candidate: CandidateRef, val spentOnly: Boolean) : VisitState
}

/// What the visit state machine says about one evaluated check.
sealed interface VisitDecision {
    /// No visit holds this check: it may alert (cooldown and posting still apply).
    data object NewVisit : VisitDecision

    /// A confirmation whose candidate was not yet independently stable: look once more.
    data object RecheckCandidate : VisitDecision

    /// Held back as the current visit. [update]: the visit to persist. [confirmNextDoor]:
    /// the check named a new candidate, so arm its confirmation.
    data class Held(
        val rule: HoldRule,
        val update: VisitLock.Visit? = null,
        val confirmNextDoor: Boolean = false,
    ) : VisitDecision
}

/// Why a check was held. [spendsCandidate]: holding is a decision that the user is not
/// at the attempt's next-door candidate (DwellAlarms.reject) rather than no decision.
enum class HoldRule(val spendsCandidate: Boolean) {
    /// A confirmation whose candidate was replaced, re-sampled or not seen again.
    STALE_CONFIRMATION(true),
    /// A candidate already ruled out for this visit.
    SPENT_CANDIDATE(true),
    /// A sample not newer than the anchor cannot judge a candidate.
    NOT_NEWER_THAN_ANCHOR(false),
    /// One candidate at a time.
    OTHER_CANDIDATE_PENDING(true),
    /// Two samples naming the candidate were not independently stable. Not evidence of
    /// absence: the candidate is cleared, not spent, so another store can be named.
    UNSTABLE_CANDIDATE(false),
    /// Uncertain advice never starts a new visit near a named anchor.
    UNCERTAIN_NEAR_ANCHOR(false),
    /// The same visit: anchor seen again, candidate first seen, or not yet confirmed.
    SAME_VISIT(true),
}

/// "One walk-in, one notification": after a store alert posts, any other alert
/// within [RADIUS_M] of it for [WINDOW_MS] is the same visit — overlapping
/// fences entered a few seconds apart, or a neighbour's timer firing while the
/// user is still inside. The per-category cooldown never caught these because
/// neighbouring stores have different categories.
///
/// The single owner of visit state: one persisted [Visit], [state] derived from it,
/// [decide] for each evaluated check, and named transitions (pure, plus a
/// context wrapper that reads, applies and writes):
///
/// | Event | Transition |
/// |---|---|
/// | alert posted | [anchored]: a new visit (new id) |
/// | same-store / candidate sample held | [refresh] |
/// | candidate rejected | [spend], via [rejectCandidate] |
/// | reliable EXIT of a spent candidate | [candidatesExited], [confirmationExited] |
/// | newer re-entry into an exited spent candidate | [candidatesReentered] |
/// | raw fence EXIT / ENTER | [fenceExited] / [fenceEntered] |
/// | fresh fix well outside 250 m | [departed] |
/// | boot or account change | [read] drops candidate, spent and anchor-sample state |
/// | window / linger / spent-candidate expiry | [state] |
///
/// Only a verified same-store observation extends a visit. A confirmed stay
/// does not become a new arrival merely because time passed.
///
/// Walking to the shop next door is a new visit: when a sharp fix names the
/// store(s) the user is in and none of them is a store this visit already
/// alerted for, the lock doesn't hold after a second, independently timed sample.
/// Indoor drift can't fake it with one fix: the resolver keeps stores within an
/// accuracy-scaled window (12–25 m) of the closest, so drift beyond that window can
/// make a neighbour the nearest, but that only names a candidate, which needs next-door
/// confirmation (two independent samples) rather than posting. Same-brand
/// stores stay held back as the same visit, while independent businesses with
/// equal card advice can confirm as a next-door visit. A legacy visit that never
/// named a store is [VisitState.Provisional]: a timely sharp look adopts the
/// identity instead of alerting again (Costco Tire Service, then Costco Wholesale).
object VisitLock {
    const val WINDOW_MS = 20L * 60L * 1000L
    const val LINGER_MS = 2L * 60L * 60L * 1000L
    const val RADIUS_M = 250.0

    const val PROVISIONAL_MS = 5L * 60L * 1000L
    internal const val CONFIRMATION_WINDOW_NANOS = 150_000_000_000L
    /// Past this many spent candidates every candidate counts as spent (storage bound).
    const val MAX_CONSUMED_CANDIDATES = 200
    /// A departure fix must be at least this sharp and this recent. Late is fine: when it was
    /// taken decides what it shows (2026-12-23: Android delivered fixes 18-205 s late).
    const val DEPARTURE_MAX_ACCURACY_M = 100f
    const val DEPARTURE_MAX_FIX_AGE_NANOS = 120_000L * 1_000_000L
    /// A car-speed departure fix must be at least this sharp.
    const val CAR_SPEED_DEPARTURE_MAX_ACCURACY_M = 25f

    /// How a visit ended: a fix well outside it, or a fix at car speed after its alert.
    enum class Departure { FAR, CAR_SPEED }

    private val rng = Random()

    internal fun newId(): Long = rng.nextLong().let { if (it == 0L) 1L else it }

    /// The id of a visit persisted before ids existed, matched by old attempts the
    /// same way: its creation time and named stores.
    internal fun legacyId(createdAtMillis: Long, merchantIds: List<String>): Long =
        31L * createdAtMillis + merchantIds.hashCode()

    /// [fenceId]: the fence the visit alerted from. [merchantIds]:
    /// the store(s) it named. [left]: the user has exited
    /// [fenceId] since. [nextDoorCandidateId]: the independent store named by the
    /// previous check, awaiting a second consecutive check before breaking the
    /// visit lock (guards against a single indoor-drift fix). [id]: changes only
    /// when the anchor does; attempts reference the visit by it.
    data class Visit(
        val lat: Double,
        val lng: Double,
        val atMillis: Long,
        val fenceId: String? = null,
        val merchantIds: List<String> = emptyList(),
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
        val id: Long = newId(),
        /// When the alert that anchored this visit was posted (elapsed realtime, this boot and
        /// account episode only); the car-speed departure floor of a visit without an anchor fix.
        val postedElapsedNanos: Long = 0L,
        /// The attempt whose alert anchored this visit (diagnostics: was it withdrawn).
        val attemptToken: Long? = null,
    ) {
        fun pendingCandidate(): CandidateRef? =
            nextDoorCandidateId?.let { CandidateRef(id, it, candidateSampleNanos) }
    }

    fun state(visit: Visit?, nowMillis: Long): VisitState {
        if (visit == null) return VisitState.None
        val active = isActive(visit, nowMillis)
        if (!active && !holdsSpentCandidates(visit, nowMillis)) return VisitState.None
        if (active && (!visit.confirmed || visit.merchantIds.isEmpty())) return VisitState.Provisional(visit)
        val candidate = visit.pendingCandidate()
        return if (candidate != null) VisitState.NextDoorPending(visit, candidate, spentOnly = !active)
        else VisitState.Visiting(visit, spentOnly = !active)
    }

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

    /// Returns the merchantId of the new independent store if [resolved]
    /// names a store not yet alerted for in [last], or null otherwise.
    fun nextDoorCandidate(last: Visit, resolved: List<MerchantOption>?): String? {
        if (resolved.isNullOrEmpty() || last.merchantIds.isEmpty()) return null
        if (resolved.any { it.merchantId in last.merchantIds }) return null
        if (resolved.any { it.brandId != null && it.brandId in last.brandIds }) return null
        return resolved.first().merchantId
    }

    /// One evaluated check, as [decide] needs it. [resolved]: the stores a sharp fix
    /// put the user in, or null when the fix couldn't tell. [lat]/[lng]: where the
    /// check places the user (the fix, or the fence for uncertain advice). [dense]: the
    /// check's store area is dense.
    data class Check(
        val attempt: DwellAttempt,
        val fenceId: String,
        val lat: Double?,
        val lng: Double?,
        val resolved: List<MerchantOption>?,
        val approximate: Boolean,
        val observation: FixObservation?,
        val sampleNanos: Long,
        val latestMotionNanos: Long,
        val dense: Boolean,
    )

    /// The visit's verdict on [check]. Pure: the caller persists [VisitDecision.Held.update]
    /// and ends or re-arms the attempt.
    fun decide(visit: Visit?, check: Check, nowMillis: Long): VisitDecision {
        val attempt = check.attempt
        val candidate = visit?.let { nextDoorCandidate(it, check.resolved) }
        val ref = attempt.confirmationOf
        if (attempt.confirmation && ref != null &&
            (visit?.pendingCandidate() != ref || candidate != ref.candidateId)
        ) return VisitDecision.Held(HoldRule.STALE_CONFIRMATION)
        if (visit == null) return VisitDecision.NewVisit
        if (candidate != null && holdsSpentCandidates(visit, nowMillis) &&
            (candidate in visit.consumedCandidates || visit.consumedCandidates.size >= MAX_CONSUMED_CANDIDATES)
        ) return VisitDecision.Held(HoldRule.SPENT_CANDIDATE)

        val near = check.lat != null && check.lng != null &&
            distanceM(visit.lat, visit.lng, check.lat, check.lng) < RADIUS_M
        if (candidate != null && near && state(visit, nowMillis) != VisitState.None) {
            val anchor = visit.anchorObservation
            if (check.observation != null && anchor != null &&
                check.observation.elapsedRealtimeNanos <= anchor.elapsedRealtimeNanos
            ) return VisitDecision.Held(HoldRule.NOT_NEWER_THAN_ANCHOR)
            val pending = visit.nextDoorCandidateId
            if (pending != null && candidate != pending) return VisitDecision.Held(HoldRule.OTHER_CANDIDATE_PENDING)
            if (candidate == pending && !independentSecondSample(visit, check)) {
                val interval = check.sampleNanos - visit.candidateSampleNanos
                return if (attempt.confirmation && !attempt.isRecheck && candidate !in visit.consumedCandidates &&
                    visit.candidateObservation != null && interval in 0..ArrivalPolicy.MAX_BASELINE_INTERVAL_NANOS
                ) VisitDecision.RecheckCandidate else VisitDecision.Held(HoldRule.UNSTABLE_CANDIDATE,
                    visit.copy(nextDoorCandidateId = null, candidateSampleNanos = 0L, candidateObservation = null))
            }
        }

        // Retain a named anchor against uncertain advice even if a raw EXIT shortened its lock.
        if (check.approximate && near && visit.confirmed && !visit.departed &&
            nowMillis - visit.atMillis in 0 until (WINDOW_MS + LINGER_MS)
        ) return VisitDecision.Held(HoldRule.UNCERTAIN_NEAR_ANCHOR)

        if (check.lat != null && check.lng != null &&
            isSameVisit(visit, check.lat, check.lng, nowMillis, check.resolved, check.sampleNanos)
        ) {
            val updated = refresh(visit, nowMillis, check.resolved, check.fenceId, check.sampleNanos,
                check.lat, check.lng, check.observation, check.latestMotionNanos)
            val pending = updated.nextDoorCandidateId
            return VisitDecision.Held(HoldRule.SAME_VISIT, updated,
                confirmNextDoor = pending != null && pending !in updated.consumedCandidates && !attempt.confirmation)
        }
        return VisitDecision.NewVisit
    }

    /// The second sample naming the pending candidate is independent of the first. Dense:
    /// stable (within 20 m) with no motion since the first. Elsewhere, two slow samples
    /// ([ArrivalPolicy.nextDoorPair]): walking in from the car moves 40 m (2026-12-21).
    private fun independentSecondSample(visit: Visit, check: Check): Boolean {
        val first = visit.candidateObservation
        val second = check.observation ?: return false
        if (visit.nextDoorCandidateId in visit.consumedCandidates) return false
        if (!check.dense) return ArrivalPolicy.nextDoorPair(first, second)
        val motion = check.latestMotionNanos
        return ArrivalPolicy.independentlyStable(first, second) &&
            (motion == 0L || first != null && motion < first.elapsedRealtimeNanos)
    }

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

    /// A check held back as the same visit: a provisional visit adopts the sharp
    /// identity (a new anchor, so a new id); the anchor seen again slides the window,
    /// re-anchors [fenceId], clears [left] and drops any candidate; a first-seen
    /// candidate is recorded.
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
                confirmed = true, left = false,
                nextDoorCandidateId = null, candidateSampleNanos = 0L,
                brandIds = resolved.mapNotNull { it.brandId }, id = newId(),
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

    /// An alert posted: a new visit anchored on the stores it named.
    fun anchored(lat: Double, lng: Double, nowMillis: Long, fenceId: String, options: List<MerchantOption>,
        observation: FixObservation?, postedElapsedNanos: Long = 0L, attemptToken: Long? = null): Visit = Visit(
        lat, lng, nowMillis, fenceId,
        options.map { it.merchantId },
        confirmed = true,
        brandIds = options.mapNotNull { it.brandId },
        anchorObservation = observation,
        postedElapsedNanos = postedElapsedNanos,
        attemptToken = attemptToken,
    )

    /// [ref]'s attempt ended on motion, not absence: drop it as the pending candidate, unspent,
    /// so a later look takes a new first sample. Null when [ref] is not pending.
    fun release(visit: Visit, ref: CandidateRef): Visit? =
        if (visit.pendingCandidate() != ref) null
        else visit.copy(nextDoorCandidateId = null, candidateSampleNanos = 0L, candidateObservation = null)

    /// [ref] was decided against: spend it, and drop it as the pending candidate if it still is.
    fun spend(visit: Visit, ref: CandidateRef, nowNanos: Long): Visit? {
        val candidate = ref.candidateId
        if (ref.sampleNanos <= 0L || visit.departed || visit.id != ref.visitId ||
            candidate in visit.consumedCandidates || visit.consumedCandidates.size >= MAX_CONSUMED_CANDIDATES) return null
        val owns = visit.pendingCandidate() == ref
        return visit.copy(
            consumedCandidates = visit.consumedCandidates + candidate,
            consumedAtNanos = visit.consumedAtNanos + (candidate to nowNanos),
            candidateExitNanos = visit.candidateExitNanos - candidate,
            nextDoorCandidateId = if (owns) null else visit.nextDoorCandidateId,
            candidateSampleNanos = if (owns) 0L else visit.candidateSampleNanos,
            candidateObservation = if (owns) null else visit.candidateObservation,
        )
    }

    /// A reliable EXIT, sampled after they were spent, from fences naming spent candidates.
    fun candidatesExited(visit: Visit, optionIds: List<String>, sampleNanos: Long, receiptNanos: Long): Visit? {
        val ids = optionIds.filter {
            it in visit.consumedCandidates && sampleNanos > (visit.consumedAtNanos[it] ?: Long.MAX_VALUE)
        }
        if (ids.isEmpty()) return null
        return visit.copy(candidateExitNanos = visit.candidateExitNanos + ids.associateWith { receiptNanos })
    }

    /// A reliable EXIT ending the confirmation for [ref], sampled after the candidate was first seen.
    fun confirmationExited(visit: Visit, ref: CandidateRef, optionIds: List<String>, sampleNanos: Long,
        receiptNanos: Long): Visit? {
        val candidate = ref.candidateId
        if (visit.departed || visit.id != ref.visitId || candidate !in visit.consumedCandidates ||
            candidate !in optionIds || sampleNanos <= ref.sampleNanos) return null
        return visit.copy(candidateExitNanos = visit.candidateExitNanos + (candidate to receiptNanos))
    }

    /// A fresh fix after their EXIT resolves the user into spent candidates again: unspend them.
    fun candidatesReentered(visit: Visit, optionIds: List<String>, resolvedIds: Set<String>, fixNanos: Long): Visit? {
        val ids = optionIds.filter { id ->
            val exit = visit.candidateExitNanos[id]
            id in resolvedIds && id in visit.consumedCandidates && exit != null && fixNanos > exit
        }.toSet()
        if (ids.isEmpty()) return null
        return visit.copy(
            consumedCandidates = visit.consumedCandidates - ids,
            consumedAtNanos = visit.consumedAtNanos - ids,
            candidateExitNanos = visit.candidateExitNanos - ids,
        )
    }

    /// Raw EXIT of the anchor fence: shortens the linger, is not a departure.
    fun fenceExited(visit: Visit, fenceIds: List<String>): Visit? =
        if (visit.fenceId == null || visit.fenceId !in fenceIds || visit.left) null else visit.copy(left = true)

    /// Re-entry of the anchor fence: an earlier indoor-drift EXIT was a flap.
    fun fenceEntered(visit: Visit, fenceIds: List<String>): Visit? =
        if (visit.fenceId == null || visit.fenceId !in fenceIds || !visit.left) null else visit.copy(left = false)

    /// A departure fix must be sampled after this: the anchor's own sample, or the post when the
    /// alert had none (crossing the lot before the alert is not leaving). 0 after a reboot.
    fun departureFloor(visit: Visit): Long = visit.anchorObservation?.elapsedRealtimeNanos ?: visit.postedElapsedNanos

    /// The visit ends on a sharp fix sampled after [departureFloor] that is well outside it, or
    /// (policy 12) at car speed: drove off from a red light or a quick stop. Far is checked
    /// first. With no floor, car speed fails closed.
    fun departure(visit: Visit, fix: FixObservation, nowNanos: Long): Departure? {
        if (visit.departed) return null
        if (!fix.hasAccuracy || !fix.accuracyM.isFinite() || fix.accuracyM <= 0f ||
            !fix.lat.isFinite() || !fix.lng.isFinite()) return null
        val floor = departureFloor(visit)
        if (nowNanos - fix.elapsedRealtimeNanos !in 0..DEPARTURE_MAX_FIX_AGE_NANOS ||
            fix.elapsedRealtimeNanos <= floor) return null
        if (fix.accuracyM <= DEPARTURE_MAX_ACCURACY_M &&
            distanceM(visit.lat, visit.lng, fix.lat, fix.lng) > RADIUS_M + fix.accuracyM) return Departure.FAR
        val speed = fix.speedMps
        if (floor > 0L && !ArrivalPolicy.isInvalidFix(fix) && fix.accuracyM <= CAR_SPEED_DEPARTURE_MAX_ACCURACY_M &&
            speed != null && speed >= ArrivalPolicy.CAR_SPEED_MPS) return Departure.CAR_SPEED
        return null
    }

    fun departed(visit: Visit, fix: FixObservation, nowNanos: Long): Visit? =
        if (departure(visit, fix, nowNanos) == null) null
        else visit.copy(departed = true, left = true, nextDoorCandidateId = null, candidateSampleNanos = 0L)

    private inline fun update(context: Context, transition: (Visit) -> Visit?): Boolean {
        val visit = read(context) ?: return false
        write(context, transition(visit) ?: return false)
        return true
    }

    /// The attempt's confirmation was decided against (DwellAlarms.reject).
    fun rejectCandidate(context: Context, attempt: DwellAttempt) {
        if (!attempt.confirmation || attempt.bootCount != BootIdentity.getBootCount(context) ||
            attempt.accountEpoch != GeofencePlugin.currentAccountEpoch(context)) return
        val ref = attempt.confirmationOf ?: return
        update(context) { spend(it, ref, SystemClock.elapsedRealtimeNanos()) }
    }

    /// The attempt's confirmation saw motion at a sparse store: its first sample predates it.
    fun releaseCandidate(context: Context, attempt: DwellAttempt) {
        if (!attempt.confirmation || attempt.bootCount != BootIdentity.getBootCount(context) ||
            attempt.accountEpoch != GeofencePlugin.currentAccountEpoch(context)) return
        val ref = attempt.confirmationOf ?: return
        update(context) { release(it, ref) }
    }

    fun recordCandidateExit(context: Context, meta: MerchantMeta, sampleNanos: Long, receiptNanos: Long) {
        update(context) { candidatesExited(it, meta.options.map { o -> o.merchantId }, sampleNanos, receiptNanos) }
    }

    fun recordConfirmationExit(context: Context, attempt: DwellAttempt, meta: MerchantMeta,
        sampleNanos: Long, receiptNanos: Long) {
        val ref = attempt.confirmationOf ?: return
        update(context) { confirmationExited(it, ref, meta.options.map { o -> o.merchantId }, sampleNanos, receiptNanos) }
    }

    fun resetCandidateOnEntry(context: Context, meta: MerchantMeta, fix: FixObservation?, receiptNanos: Long) {
        if (fix == null || !ArrivalPolicy.isFresh(fix, receiptNanos) ||
            !ArrivalEvidence.compatible(context, meta, fix)) return
        if (read(context) == null) return
        val candidates = StoreResolver.candidates(GeofenceMetadataStore(context).readAll().flatMap { it.options },
            fix.lat, fix.lng, meta.radiusM!!.toDouble() + fix.accuracyM)
        val resolved = StoreResolver.resolveAtStore(candidates, fix.accuracyM.toDouble()).orEmpty()
            .map { it.merchantId }.toSet()
        update(context) { candidatesReentered(it, meta.options.map { o -> o.merchantId }, resolved, fix.elapsedRealtimeNanos) }
    }

    /// Record raw EXIT without treating a potentially noisy fence as departure.
    fun markLeft(context: Context, fenceIds: List<String>) {
        update(context) { fenceExited(it, fenceIds) }
    }

    fun clearLeft(context: Context, fenceIds: List<String>) {
        update(context) { fenceEntered(it, fenceIds) }
    }

    /// Raw EXIT can be indoor drift. Only a fresh fix well outside the visit
    /// confirms departure; it is also used by the boundary receiver.
    /// Any fix the app receives (fence ENTER/EXIT, every check): ends the visit when it shows
    /// the phone leaving, withdrawing the alert.
    fun observeDeparture(context: Context, fix: android.location.Location?) {
        if (fix == null) return
        val visit = read(context) ?: return
        val observation = fix.observation()
        val now = SystemClock.elapsedRealtimeNanos()
        val kind = departure(visit, observation, now) ?: return
        write(context, visit.copy(departed = true, left = true, nextDoorCandidateId = null, candidateSampleNanos = 0L))
        // Never coordinates: how it ended, when, and the fix's speed and accuracy.
        val afterS = if (visit.postedElapsedNanos > 0L) (now - visit.postedElapsedNanos) / 1_000_000_000L
            else (System.currentTimeMillis() - visit.createdAtMillis) / 1000L
        WalkinLog.w("visit ended ${kind.name.lowercase(java.util.Locale.ROOT)} after_s=$afterS " +
            "speed=${observation.speedMps} acc=${observation.accuracyM}")
        // When it was taken, never before the alert it ends.
        if (visit.confirmed) CooldownStore(context).departed(visit.merchantIds, maxOf(visit.createdAtMillis,
            System.currentTimeMillis() - (now - observation.elapsedRealtimeNanos) / 1_000_000L))
        NotificationHelper.cancelDwell(context)
        ArrivalObserver.leftAlert(context, observation)
        visit.attemptToken?.let { ArrivalObserver.healed(context, it, kind == Departure.CAR_SPEED, observation) }
    }

    private const val PREFS = "swipewise_visit_lock"

    /// Candidate, spent-candidate and anchor-sample state is elapsed-realtime based:
    /// it survives only within the boot and account episode that wrote it.
    fun read(context: Context): Visit? {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!p.contains("at")) return null
        val boot = BootIdentity.getBootCount(context)
        val sameBoot = boot != BootIdentity.UNKNOWN_BOOT_COUNT && p.getInt("sample_boot", -1) == boot
        val sameEpoch = p.getLong("sample_epoch", Long.MIN_VALUE) == GeofencePlugin.currentAccountEpoch(context)
        val validEpisode = sameBoot && sameEpoch
        val merchantIds = p.getString("ids", "")!!.split(',').filter { it.isNotEmpty() }
        val createdAt = p.getLong("created", p.getLong("at", 0L))
        return Visit(
            Double.fromBits(p.getLong("lat", 0L)),
            Double.fromBits(p.getLong("lng", 0L)),
            p.getLong("at", 0L),
            p.getString("fence", null),
            merchantIds,
            p.getBoolean("left", false),
            if (validEpisode) p.getString("candidate", null) else null,
            createdAt,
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
            if (p.contains("id")) p.getLong("id", 0L) else legacyId(createdAt, merchantIds),
            if (validEpisode) p.getLong("posted_nanos", 0L) else 0L,
            if (p.contains("attempt_token")) p.getLong("attempt_token", 0L) else null,
        )
    }

    private fun readLongMap(raw: String?): Map<String, Long> = try {
        val json = org.json.JSONObject(raw ?: "{}")
        json.keys().asSequence().associateWith { json.getLong(it) }
    } catch (_: Exception) { emptyMap() }

    /// commit(), not apply(): two timers can fire back to back, and the second
    /// must see the first one's visit.
    fun write(context: Context, visit: Visit) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putLong("lat", visit.lat.toRawBits())
            .putLong("lng", visit.lng.toRawBits())
            .putLong("at", visit.atMillis)
            .putString("fence", visit.fenceId)
            .putString("ids", visit.merchantIds.joinToString(","))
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
            .putLong("id", visit.id)
            .putLong("posted_nanos", visit.postedElapsedNanos)
            .apply { visit.attemptToken?.let { putLong("attempt_token", it) } ?: remove("attempt_token") }
            .commit()
    }
}
