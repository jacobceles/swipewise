package com.appsoflife.swipewise

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.location.Location
import android.os.SystemClock
import com.google.android.gms.tasks.CancellationTokenSource

/** Why uncertain fence advice is refused, in [DwellCheckReceiver]'s precedence order. */
private sealed class FallbackRefusal {
    data object Dense : FallbackRefusal()
    data object NextDoor : FallbackRefusal()
    data object NoPermission : FallbackRefusal()
    data object Quarantine : FallbackRefusal()
    data object Driving : FallbackRefusal()
    data object MotionRecheck : FallbackRefusal()
    data object RecentMotion : FallbackRefusal()
    data object NoSupport : FallbackRefusal()
    data class SupportExpired(val ageMs: Long) : FallbackRefusal()
    data class SupportIncompatible(val accM: Float, val distM: Int) : FallbackRefusal()
}

interface NotificationPoster {
    fun postDwell(context: Context, meta: MerchantMeta, sampleElapsedMillis: Long): Boolean

    /** A dwell attempt's alert, which may offer feedback on that attempt. */
    fun postDwell(context: Context, meta: MerchantMeta, sampleElapsedMillis: Long, attemptToken: Long): Boolean =
        postDwell(context, meta, sampleElapsedMillis)
}

object DefaultNotificationPoster : NotificationPoster {
    override fun postDwell(context: Context, meta: MerchantMeta, sampleElapsedMillis: Long): Boolean =
        NotificationHelper(context).postDwell(meta, sampleElapsedMillis)

    override fun postDwell(context: Context, meta: MerchantMeta, sampleElapsedMillis: Long, attemptToken: Long): Boolean =
        NotificationHelper(context).postDwell(meta, sampleElapsedMillis, attemptToken)
}

/// The checks one alarm runs together (2026-12-23: seven due at once ran one after another,
/// 8 s each, because a process handles one alarm broadcast at a time). Finishes the broadcast
/// once, after every check left; the extra hold is the starting loop's, since a check can
/// complete inside it. Main looper only.
internal class CheckBatch(checks: Int, private val finish: () -> Unit) {
    private var open = checks + 1
    private var newest = Long.MIN_VALUE
    private var arm: (() -> Unit)? = null

    /// A check wants a second look. One per batch, armed at the end: a store area still being
    /// checked in this batch would swallow it.
    fun lookAgain(sampleNanos: Long, arm: () -> Unit) {
        if (sampleNanos <= newest) return
        newest = sampleNanos
        this.arm = arm
    }

    fun leave() {
        if (--open > 0) return
        try { arm?.invoke() } finally { finish() }
    }
}

/// Fires when a dwell timer armed on fence ENTER survives its full delay
/// (no EXIT cancelled it). Fresh fixes refine the advice; unavailable/stale
/// fixes use uncertain fence advice unless driving. The live attempt, account
/// and geometry checks still apply on every path.
class DwellCheckReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        WalkinLog.attach(context)
        WalkinState.migrate(context)
        val geofenceId = DwellAlarms.geofenceIdFromIntent(intent) ?: return
        val token = DwellAlarms.tokenFromIntent(intent)
        DwellAlarms.invalidateIfStale(context, geofenceId)
        val attempt = DwellAlarms.validateAttempt(context, geofenceId, token)
        if (attempt == null) {
            WalkinLog.w("dwell $geofenceId: invalid, overdue, or cancelled attempt (token=$token)")
            return
        }

        // The alarm names the check it was armed for: a replayed earlier alarm never runs a later check.
        val intentIndex = DwellAlarms.recheckIndex(intent)
        if (!attempt.phase.isWaiting || attempt.phase.recheckIndex != intentIndex) {
            WalkinLog.w("dwell $geofenceId: phase mismatch (attempt=${attempt.phase}, recheckIndex=$intentIndex) token=$token",
            )
            return
        }

        val nowNanos = SystemClock.elapsedRealtimeNanos()
        if (nowNanos < attempt.scheduledDueElapsedNanos - EARLY_DELIVERY_TOLERANCE_NANOS) {
            WalkinLog.w("dwell $geofenceId: premature delivery (now=$nowNanos < due=${attempt.scheduledDueElapsedNanos}) token=$token",
            )
            return
        }

        val own = begin(context, attempt, nowNanos) ?: return
        val others = DwellAlarms.due(context, nowNanos + EARLY_DELIVERY_TOLERANCE_NANOS)
            .mapNotNull { begin(context, it, nowNanos) }
        val pending = goAsync()
        val batch = CheckBatch(1 + others.size) { pending?.finish() }
        (listOf(own) + others).forEach { check(context, it, nowNanos, batch) }
        batch.leave()
    }

    /// A check taken off its alarm: the attempt as it waited, as it now fetches, and its fence.
    private class Started(val waited: DwellAttempt, val fetching: DwellAttempt, val meta: MerchantMeta)

    private fun begin(context: Context, attempt: DwellAttempt, nowNanos: Long): Started? {
        val geofenceId = attempt.geofenceId
        val token = attempt.token
        val fetchingAttempt = DwellAlarms.updatePhase(context, geofenceId, token, attempt.phase.fetching) ?: return null
        ArrivalObserver.alarm(context, attempt, nowNanos)

        val meta = GeofenceMetadataStore(context).read(geofenceId)
        if (meta == null) {
            WalkinLog.w("dwell $geofenceId: no_meta (fence set replaced mid-dwell)")
            DwellAlarms.cancel(context, geofenceId, token)
            ArrivalObserver.decided(context, attempt, DwellOutcome.NO_META)
            return null
        }
        if (meta.lat == null || meta.lng == null || meta.radiusM == null ||
            ArrivalPolicy.isInvalidFence(FenceGeometry(meta.lat, meta.lng, meta.radiusM))) {
            WalkinLog.w("dwell $geofenceId: missing or invalid geometry -> fail closed")
            done(context, attempt, meta, DwellOutcome.NO_META)
            DwellAlarms.cancel(context, geofenceId, token)
            return null
        }
        return Started(attempt, fetchingAttempt, meta)
    }

    private fun check(context: Context, started: Started, nowNanos: Long, batch: CheckBatch) {
        val attempt = started.waited
        val fetchingAttempt = started.fetching
        val meta = started.meta
        val geofenceId = attempt.geofenceId
        val token = attempt.token
        val cts = CancellationTokenSource()
        var finished = false

        fun finishOnce(block: (DwellAttempt) -> Unit) {
            if (finished) return
            finished = true
            try {
                val currentAttempt = DwellAlarms.validateAttempt(context, geofenceId, token)
                if (currentAttempt != null && currentAttempt.phase == fetchingAttempt.phase) {
                    block(currentAttempt)
                } else {
                    DwellAlarms.invalidateIfStale(context, geofenceId)
                    WalkinLog.w("dwell $geofenceId: attempt invalidated or phase mismatch mid-flight (token=$token)")
                }
            } finally {
                activeAcquisitions.remove(geofenceId to token)
                cts.cancel()
                batch.leave()
            }
        }

        activeAcquisitions[geofenceId to token] = { finishOnce { } }

        // One acquisition for every check; FreshLocationAcquisition owns the 8 s budget. Sparse
        // unquarantined checks other than next door may use a cached fix up to 120 s old (first
        // checks, and rechecks with no motion or driving), but only one sampled after ENTER;
        // dense, next-door, quarantined and motion checks need 15 s (see [minimumSampleNanos]).
        val sparse = !meta.dense && fetchingAttempt.quarantineNanos == 0L
        // Policy 12: an activity reading alone no longer demands a fresh fix at an ordinary store.
        val maxAgeMs = if (sparse && !fetchingAttempt.isNextDoor && (!attempt.isRecheck ||
                !fetchingAttempt.motionRecheck && RecentMotionStore.boundary(context, fetchingAttempt) == 0L))
            ArrivalPolicy.MAX_IN_FENCE_FIX_AGE_MS else ArrivalPolicy.MAX_FIX_AGE_MS
        fun minimumNanos(): Long = DwellAlarms.validateAttempt(context, geofenceId, token)
            ?.let { minimumSampleNanos(it, sparse) } ?: Long.MAX_VALUE
        FreshLocationAcquisition.acquire(context, ::minimumNanos, maxAgeMs, cts.token,
            accepts = { fix ->
                val current = DwellAlarms.validateAttempt(context, geofenceId, token)
                current != null && (!current.isNextDoor || fix.hasSpeed() && fix.speed > ArrivalPolicy.MOVING_SPEED_MPS ||
                    nextDoorCompatible(context, meta, fix))
            }) { result ->
            finishOnce { current ->
                ArrivalObserver.acquired(context, attempt, nowNanos, result.fix, ArrivalObserver.completionOf(result))
                if (WalkinLog.isActive) {
                    val fix = result.fix
                    WalkinLog.w("acq $geofenceId end=${result.end} accepted=${result.accepted} src=${result.source} " +
                        "age_ms=${fix?.let { (SystemClock.elapsedRealtimeNanos() - it.elapsedRealtimeNanos) / 1_000_000L }} " +
                        "acc_m=${fix?.accuracy?.toInt()} spd=${fix?.takeIf { it.hasSpeed() }?.speed} " +
                        "post_enter_ms=${fix?.let { (it.elapsedRealtimeNanos - current.entryReceiptNanos) / 1_000_000L }} " +
                        "support_acc_m=${result.latestSupport?.accuracy?.toInt()}")
                }
                if (result.end == AcquisitionEnd.SECURITY) {
                    verdictWithoutFix(context, meta, current, DwellOutcome.NO_FIX_SECURITY,
                        ArrivalObserver.atCheck(context, result.fix, SystemClock.elapsedRealtimeNanos()))
                } else if (result.fix != null && result.accepted) {
                    verdictWithFix(context, meta, result.fix, current, batch)
                } else {
                    // A rejected next-door fix is sharp even when a newer, blurrier sample became the
                    // newest; both are seen, the older first.
                    val unaccepted = listOfNotNull(result.rejectedFix?.takeIf { it.elapsedRealtimeNanos != result.fix?.elapsedRealtimeNanos }, result.fix)
                    unaccepted.forEach {
                        RecentMotionStore.observe(context, it.observation())
                        VisitLock.observeDeparture(context, it)
                    }
                    // Diagnostics only: the ENTER observation never reaches ArrivalPolicy.evaluate.
                    val seen = ArrivalObserver.atCheck(context, result.rejectedFix ?: result.fix, SystemClock.elapsedRealtimeNanos(),
                        prior = initialObservation(current) ?: current.entryObservation)
                    // After atCheck: a check's own speed is its fixSpeed, not its last car speed.
                    unaccepted.forEach {
                        ArrivalObserver.sawFix(context, it.observation())
                        ArrivalObserver.observeUnalertedStay(context, it.observation())
                    }
                    if (result.rejectedFix != null) {
                        // A usable next-door fix resolving to no registered store is a definite
                        // rejection, not a missing fix.
                        DwellAlarms.reject(context, geofenceId, token)
                        logNearest(context, geofenceId, result.rejectedFix)
                        done(context, attempt, meta, DwellOutcome.NOT_AT_STORE, detail = seen)
                        return@finishOnce
                    }
                    val contradiction = if (!meta.dense && !current.isNextDoor && current.quarantineNanos == 0L)
                        result.retainedEvidence.firstNotNullOfOrNull { evidence ->
                            val observation = evidence.observation()
                            ArrivalEvidence.retainedContradiction(
                                meta, current, observation, SystemClock.elapsedRealtimeNanos(),
                            )?.let { observation to it }
                        }
                    else null
                    if (contradiction != null) {
                        if (current.isRecheck && !mayRecheckAgain(meta, current)) {
                            DwellAlarms.cancel(context, geofenceId, token)
                        } else if (contradiction.second == DwellOutcome.MOVING_RECHECK) {
                            val rearmed = DwellAlarms.armRecheck(context, geofenceId,
                                recheckSeconds(meta, current),
                                current, contradiction.first, motionRecheck = true,
                                allowSecond = mayRecheckAgain(meta, current))
                            if (rearmed == null) DwellAlarms.cancel(context, geofenceId, token)
                        } else {
                            DwellAlarms.reject(context, geofenceId, token)
                        }
                        done(context, attempt, meta, contradiction.second, detail = seen.copy(
                            motionReject = if (contradiction.second == DwellOutcome.MOVING_RECHECK)
                                DiagnosticsReport.MotionRejectReason.SPEED else null))
                        return@finishOnce
                    }
                    val supported = promoteSupport(context, meta, current, result.latestSupport)
                    val now = SystemClock.elapsedRealtimeNanos()
                    val retainedOutcome = result.fix?.let {
                        when {
                            it.elapsedRealtimeNanos <= minimumNanos() -> DwellOutcome.STALE_FIX
                            now - it.elapsedRealtimeNanos !in 0..maxAgeMs * 1_000_000L -> DwellOutcome.STALE_FIX
                            !it.hasAccuracy() || it.accuracy > ArrivalPolicy.MAX_ACCURACY_M -> DwellOutcome.COARSE_RECHECK
                            else -> null
                        }
                    }
                    val outcome = retainedOutcome
                        ?: if (result.end == AcquisitionEnd.TIMEOUT) DwellOutcome.NO_FIX_TIMEOUT else DwellOutcome.NO_FIX_ERROR
                    val beforeUncertainExit = result.fix != null &&
                        result.fix.elapsedRealtimeNanos <= current.lastUncertainExitNanos
                    // A sparse first check that only lacks support gets the recheck too; a refusal
                    // for permission does not. At an ordinary store a motion or driving refusal
                    // without usable support is still missing support (policy 12): rolling in and
                    // losing the sky indoors earns the 10 s recheck.
                    val noSupport = when (fallbackRefusal(context, meta, supported, now)) {
                        FallbackRefusal.NoSupport, is FallbackRefusal.SupportExpired,
                        is FallbackRefusal.SupportIncompatible -> true
                        FallbackRefusal.Driving, FallbackRefusal.MotionRecheck, FallbackRefusal.RecentMotion ->
                            !supported.isNextDoor && supportRefusal(context, meta, supported, now) != null
                        else -> false
                    }
                    if (!supported.isRecheck &&
                        (meta.dense || retainedOutcome == DwellOutcome.COARSE_RECHECK || beforeUncertainExit || noSupport)) {
                        // A coarse, stale or missing measurement is not evidence of absence:
                        // one fresh recheck. Dense still never falls back afterwards.
                        quarantineRecheck(context, meta, supported, outcome, seen)
                        return@finishOnce
                    }
                    verdictWithoutFix(context, meta, supported, outcome, seen)
                }
            }
        }
    }

    private fun verdictWithFix(
        context: Context,
        meta: MerchantMeta,
        fix: Location,
        attempt: DwellAttempt,
        batch: CheckBatch,
    ) {
        val nowElapsedNanos = SystemClock.elapsedRealtimeNanos()
        val currentObs = FixObservation(
            lat = fix.latitude,
            lng = fix.longitude,
            accuracyM = fix.accuracy,
            elapsedRealtimeNanos = fix.elapsedRealtimeNanos,
            speedMps = if (fix.hasSpeed()) fix.speed else null,
            hasAccuracy = fix.hasAccuracy(),
        )
        RecentMotionStore.observe(context, currentObs, nowElapsedNanos)
        // Every check fix may show the phone leaving the last visit, whatever this check decides.
        VisitLock.observeDeparture(context, fix)
        val priorObs = initialObservation(attempt)
        val atFix = ArrivalObserver.atCheck(context, fix, nowElapsedNanos, prior = priorObs)
        // After atCheck: a check's own speed is its fixSpeed, not its last car speed.
        ArrivalObserver.sawFix(context, currentObs)
        ArrivalObserver.observeUnalertedStay(context, currentObs)
        if (attempt.lastUncertainExitNanos > 0L &&
            currentObs.elapsedRealtimeNanos <= attempt.lastUncertainExitNanos) {
            quarantineRecheck(context, meta, attempt, DwellOutcome.STALE_FIX, atFix)
            return
        }
        if (attempt.quarantineNanos > 0L) {
            val usable = ArrivalPolicy.isFresh(currentObs, nowElapsedNanos) &&
                currentObs.elapsedRealtimeNanos > attempt.quarantineNanos &&
                ArrivalEvidence.compatible(context, meta, currentObs)
            if (!usable) {
                val fence = FenceGeometry(meta.lat!!, meta.lng!!, meta.radiusM!!)
                if (ArrivalPolicy.reliableExit(currentObs, fence, nowElapsedNanos) &&
                    currentObs.elapsedRealtimeNanos > attempt.quarantineNanos) {
                    DwellAlarms.reject(context, meta.geofenceId, attempt.token)
                    done(context, attempt, meta, DwellOutcome.OUTSIDE_FENCE, detail = atFix)
                } else {
                    quarantineRecheck(context, meta, attempt, DwellOutcome.NO_FIX_NULL, atFix)
                }
                return
            }
            DwellAlarms.updateEvidence(context, attempt) { current ->
                if (currentObs.elapsedRealtimeNanos > current.quarantineNanos)
                    current.copy(quarantineNanos = 0L, supportingObservation = currentObs)
                else current
            }
        }
        val fence = FenceGeometry(meta.lat!!, meta.lng!!, meta.radiusM!!)
        val activity = ActivityState.getObservation(context, nowElapsedNanos)

        val live = DwellAlarms.validateAttempt(context, meta.geofenceId, attempt.token) ?: return
        val motion = RecentMotionStore.boundary(context, live)

        val decision = ArrivalPolicy.evaluate(
            currentFix = currentObs,
            priorFix = priorObs,
            fence = fence,
            activity = activity,
            isRecheck = attempt.isRecheck,
            isNextDoor = attempt.isNextDoor,
            nowElapsedNanos = nowElapsedNanos,
            dense = meta.dense,
            entryReceiptNanos = attempt.entryReceiptNanos,
            latestMotionNanos = motion,
            entryFixNanos = attempt.entryObservation?.elapsedRealtimeNanos ?: attempt.entryReceiptNanos,
            mayRecheckAgain = mayRecheckAgain(meta, attempt),
        )

        QualificationObserver.emit(QualificationObserver.Event(QualificationObserver.Stage.DECISION,
            attempt.geofenceId, attempt.token, decision.verdict, decision.outcome))
        val measured = DwellFix(decision.distanceM, fix.accuracy, decision.allowedM)
        val detail = atFix.copy(motionReject = decision.motionReject, stopProof = decision.stopProof)
        WalkinLog.w("dwell decision $decision dense=${meta.dense} recheck=${attempt.isRecheck} " +
                "speed=${currentObs.speedMps} ${ActivityState.diagnostic(context, nowElapsedNanos)}",
        )

        when (decision.verdict) {
            ArrivalVerdict.FALLBACK -> fallbackAdvice(context, attempt, decision.outcome, detail)
            ArrivalVerdict.RECHECK -> {
                val rearmed = DwellAlarms.armRecheck(
                    context = context,
                    geofenceId = meta.geofenceId,
                    recheckSeconds = recheckSeconds(meta, attempt),
                    attempt = attempt,
                    priorObservation = currentObs,
                    nowElapsedNanos = nowElapsedNanos,
                    motionRecheck = decision.motionRecheck,
                    allowSecond = mayRecheckAgain(meta, attempt),
                )
                if (rearmed != null) {
                    done(context, attempt, meta, decision.outcome, measured, detail)
                } else {
                    endUnproven(context, meta, attempt, decision.outcome)
                    ArrivalObserver.decided(context, attempt, decision.outcome, detail)
                }
            }
            ArrivalVerdict.REJECT -> {
                endUnproven(context, meta, attempt, decision.outcome)
                done(context, attempt, meta, decision.outcome, measured, detail)
            }
            ArrivalVerdict.VERIFIED -> {
                // The stop is proven past the motion evidence: it must not hold back this post.
                if (motion > 0L) DwellAlarms.updateEvidence(context, live) {
                    it.copy(motionBoundaryNanos = 0L, stopProvenThroughNanos = maxOf(it.stopProvenThroughNanos, motion),
                        motionRecheck = false)
                }
                val resolved = resolveAtFix(context, meta, fix, decision.allowedM.toDouble())
                if (resolved == null) {
                    DwellAlarms.reject(context, meta.geofenceId, attempt.token)
                    logNearest(context, meta.geofenceId, fix)
                    done(context, attempt, meta, DwellOutcome.NOT_AT_STORE, measured, detail)
                    return
                }
                val found = resolved.meta
                if (DwellAlarms.validateAttempt(context, meta.geofenceId, attempt.token) == null) {
                    return
                }
                maybePost(context, found, measured, fix.latitude, fix.longitude, resolved.byFix, attempt, fix.elapsedRealtimeNanos,
                    currentObs, detail.copy(truncated = resolved.truncated), batch)
            }
        }
    }

    /** The attempt's earlier fix, the one the arrival policy compares a check's fix against. */
    private fun initialObservation(attempt: DwellAttempt): FixObservation? =
        if (attempt.initialLat != null && attempt.initialLng != null &&
            attempt.initialAccuracyM != null && attempt.initialElapsedNanos != null
        ) {
            FixObservation(
                lat = attempt.initialLat,
                lng = attempt.initialLng,
                accuracyM = attempt.initialAccuracyM,
                elapsedRealtimeNanos = attempt.initialElapsedNanos,
                speedMps = attempt.initialSpeedMps,
                hasAccuracy = true,
            )
        } else {
            null
        }

    /** [truncated]: more stores qualified than the list shows (diagnostics only). */
    private class Resolved(val meta: MerchantMeta, val byFix: Boolean, val truncated: Boolean)

    private fun resolveAtFix(
        context: Context,
        meta: MerchantMeta,
        fix: Location,
        reach: Double,
    ): Resolved? {
        if (!fix.hasAccuracy() || fix.accuracy > StoreResolver.MAX_ACCURACY_M) {
            WalkinLog.w("dwell ${meta.geofenceId}: fix acc=${fix.accuracy.toInt()} too coarse -> fail closed")
            return null
        }
        val allMetas = GeofenceMetadataStore(context).readAll()
        val candidates = StoreResolver.candidates(
            allMetas.flatMap { it.options },
            fix.latitude,
            fix.longitude,
            reach,
        )
        if (candidates.isEmpty()) {
            if (meta.options.any { it.lat != null && it.lng != null } || meta.options.none { it.walkinEligible }) {
                WalkinLog.w("dwell ${meta.geofenceId}: no candidates within reach -> fail closed")
                return null
            }
            return Resolved(meta.copy(options = StoreResolver.capped(meta.options, fix.latitude, fix.longitude)), false,
                StoreResolver.cappedTruncated(meta.options, fix.latitude, fix.longitude))
        }
        val picked = StoreResolver.resolveAtStore(candidates, fix.accuracy.toDouble())
        if (picked.isNullOrEmpty()) {
            WalkinLog.w("dwell ${meta.geofenceId}: resolution returned empty -> fail closed")
            return null
        }
        val ownerFenceId = allMetas.firstOrNull { m ->
            m.options.any { it.merchantId == picked.first().merchantId }
        }?.geofenceId ?: meta.geofenceId
        return Resolved(meta.copy(geofenceId = ownerFenceId, options = picked), true,
            StoreResolver.resolveTruncated(candidates, fix.accuracy.toDouble()))
    }

    private fun nextDoorCompatible(context: Context, meta: MerchantMeta, fix: Location): Boolean {
        val reach = maxOf(meta.radiusM!!.toDouble() + fix.accuracy + ArrivalPolicy.SLACK_M,
            VisitLock.RADIUS_M + fix.accuracy)
        val candidates = StoreResolver.candidates(GeofenceMetadataStore(context).readAll().flatMap { it.options },
            fix.latitude, fix.longitude, reach)
        return !StoreResolver.resolveAtStore(candidates, fix.accuracy.toDouble()).isNullOrEmpty()
    }

    private fun verdictWithoutFix(
        context: Context,
        meta: MerchantMeta,
        attempt: DwellAttempt,
        outcome: DwellOutcome,
        detail: ArrivalObserver.Detail,
    ) {
        WalkinLog.w("dwell no fix $outcome ${ActivityState.diagnostic(context)}")
        if (attempt.confirmation && outcome != DwellOutcome.NO_FIX_SECURITY) {
            quarantineRecheck(context, meta, attempt, outcome, detail)
            return
        }
        if (outcome == DwellOutcome.NO_FIX_SECURITY) {
            DwellAlarms.cancel(context, meta.geofenceId, attempt.token)
            done(context, attempt, meta, outcome, detail = detail)
        } else if (attempt.quarantineNanos > 0L) {
            quarantineRecheck(context, meta, attempt, outcome, detail)
        } else {
            fallbackAdvice(context, attempt, outcome, detail)
        }
    }

    private fun quarantineRecheck(
        context: Context,
        meta: MerchantMeta,
        attempt: DwellAttempt,
        outcome: DwellOutcome,
        detail: ArrivalObserver.Detail = ArrivalObserver.Detail(),
    ) {
        val rearmed = DwellAlarms.armRecheck(context, meta.geofenceId,
            recheckSeconds(meta, attempt), attempt, null)
        if (rearmed == null) {
            DwellAlarms.cancel(context, meta.geofenceId, attempt.token)
        }
        done(context, attempt, meta, outcome, detail = detail)
    }

    private fun fallbackAdvice(
        context: Context,
        attempt: DwellAttempt,
        reason: DwellOutcome,
        detail: ArrivalObserver.Detail = ArrivalObserver.Detail(),
    ) {
        val current = DwellAlarms.validateAttempt(context, attempt.geofenceId, attempt.token) ?: return
        val meta = GeofenceMetadataStore(context).read(attempt.geofenceId) ?: return
        val refusal = fallbackRefusal(context, meta, current, SystemClock.elapsedRealtimeNanos())
        if (refusal != null) {
            if (WalkinLog.isActive) WalkinLog.w("fallback refused ${attempt.geofenceId} reason=$refusal")
            DwellAlarms.cancel(context, attempt.geofenceId, attempt.token)
            when (refusal) {
                FallbackRefusal.NoPermission -> done(context, attempt, meta, DwellOutcome.NO_FIX_SECURITY, detail = detail)
                FallbackRefusal.Driving -> done(context, attempt, meta, DwellOutcome.MOVING_RECHECK,
                    detail = detail.copy(motionReject = DiagnosticsReport.MotionRejectReason.AR_DRIVING))
                FallbackRefusal.MotionRecheck, FallbackRefusal.RecentMotion -> done(context, attempt, meta,
                    DwellOutcome.MOVING_RECHECK, detail = detail.copy(motionReject = DiagnosticsReport.MotionRejectReason.RECENT_MOTION))
                else -> done(context, attempt, meta, reason, detail = detail)
            }
            return
        }
        val event = when (reason) {
            DwellOutcome.STALE_FIX -> ArrivalDiagnostics.Event.FALLBACK_STALE
            DwellOutcome.COARSE_RECHECK -> ArrivalDiagnostics.Event.FALLBACK_COARSE
            else -> ArrivalDiagnostics.Event.FALLBACK_NO_FIX
        }
        ArrivalDiagnostics.record(context, event)
        ArrivalObserver.fallback(context, current)
        WalkinLog.w("dwell ${attempt.geofenceId}: uncertain fence advice after ${reason.wire}")
        // Support newer than every movement proves the stop past it, as a verified fix does:
        // the movement must not hold back this post.
        val horizon = motionHorizon(context, current)
        if ((horizon > 0L || current.motionRecheck) && DwellAlarms.updateEvidence(context, current) {
                it.copy(motionBoundaryNanos = 0L, motionRecheck = false,
                    stopProvenThroughNanos = maxOf(it.stopProvenThroughNanos, horizon))
            } == null) return
        val offered = if (meta.lat != null && meta.lng != null && meta.radiusM != null) {
            val metaBrands = meta.options.mapNotNull { it.brandId }.filter { it.isNotBlank() }.toSet()
            val reach = meta.radiusM + StoreResolver.AT_STORE_M
            val sameBrandMainStores = GeofenceMetadataStore(context).readAll()
                .flatMap { it.options }
                .filter { o ->
                    o.mainStore && o.brandId != null && o.brandId in metaBrands &&
                        o.lat != null && o.lng != null &&
                        distanceM(meta.lat, meta.lng, o.lat, o.lng) <= reach
                }
            meta.options.map { opt ->
                StoreResolver.foldSameAdvice(listOf(opt) + sameBrandMainStores).first()
            }.distinctBy { it.merchantId }
        } else {
            meta.options
        }
        val options = StoreResolver.capped(offered, meta.lat, meta.lng)
        maybePost(context, meta.copy(options = options, approximate = true), attempt = attempt,
            sampleNanos = SystemClock.elapsedRealtimeNanos(),
            detail = detail.copy(truncated = StoreResolver.cappedTruncated(offered, meta.lat, meta.lng)))
    }

    /** Why uncertain fence advice is refused for [attempt], in precedence order; null allows it. */
    private fun fallbackRefusal(context: Context, meta: MerchantMeta, attempt: DwellAttempt, nowNanos: Long): FallbackRefusal? {
        val granted = android.content.pm.PackageManager.PERMISSION_GRANTED
        // Policy 12: at an ordinary store, slow support sampled after the last movement the
        // phone saw (any fresh fix faster than 2 m/s, or this attempt's own) outranks driving
        // and motion; walking in after parking loses the sky but not the alert.
        val afterMotion = supportAfterMotion(context, attempt)
        return when {
            meta.dense -> FallbackRefusal.Dense
            attempt.isNextDoor -> FallbackRefusal.NextDoor
            androidx.core.content.ContextCompat.checkSelfPermission(context, "android.permission.ACCESS_COARSE_LOCATION") != granted &&
                androidx.core.content.ContextCompat.checkSelfPermission(context, "android.permission.ACCESS_FINE_LOCATION") != granted ->
                FallbackRefusal.NoPermission
            attempt.quarantineNanos > 0L -> FallbackRefusal.Quarantine
            ActivityState.isLikelyDriving(context) && !afterMotion -> FallbackRefusal.Driving
            attempt.motionRecheck && !afterMotion -> FallbackRefusal.MotionRecheck
            RecentMotionStore.boundary(context, attempt) > 0L && !afterMotion -> FallbackRefusal.RecentMotion
            else -> supportRefusal(context, meta, attempt, nowNanos)
        }
    }

    /** Why [attempt]'s support cannot carry approximate advice; null when it can. */
    private fun supportRefusal(context: Context, meta: MerchantMeta, attempt: DwellAttempt, nowNanos: Long): FallbackRefusal? {
        val support = attempt.supportingObservation
        return when {
            support == null -> FallbackRefusal.NoSupport
            nowNanos - support.elapsedRealtimeNanos !in 0..ArrivalPolicy.MAX_FALLBACK_SUPPORT_AGE_NANOS ->
                FallbackRefusal.SupportExpired((nowNanos - support.elapsedRealtimeNanos) / 1_000_000L)
            !ArrivalEvidence.compatible(context, meta, support, ArrivalPolicy.MAX_APPROXIMATE_SUPPORT_ACCURACY_M) ->
                FallbackRefusal.SupportIncompatible(support.accuracyM,
                    if (meta.lat != null && meta.lng != null) distanceM(support.lat, support.lng, meta.lat, meta.lng).toInt() else -1)
            else -> null
        }
    }

    /** The latest movement an ordinary store's support must postdate: any fresh fix over 2 m/s, or the attempt's own. */
    private fun motionHorizon(context: Context, attempt: DwellAttempt): Long =
        maxOf(RecentMotionStore.latest(context), attempt.motionBoundaryNanos)

    private fun supportAfterMotion(context: Context, attempt: DwellAttempt): Boolean {
        val support = attempt.supportingObservation ?: return false
        return support.elapsedRealtimeNanos > motionHorizon(context, attempt)
    }

    /**
     * A check's own fix may stand as approximate support, like the ENTER fix: within 60 s and
     * 75 m, still, compatible, and newer than any support (a cleared quarantine leaves support
     * newer than its uncertain EXIT; a motion recheck falls back only on support newer than the
     * motion, see [fallbackRefusal]). Returns the attempt to use from here on.
     */
    private fun promoteSupport(context: Context, meta: MerchantMeta, attempt: DwellAttempt, latest: Location?): DwellAttempt {
        val obs = latest?.observation()
        val now = SystemClock.elapsedRealtimeNanos()
        val skip = when {
            meta.dense -> "dense"
            attempt.isNextDoor -> "next_door"
            attempt.quarantineNanos != 0L -> "quarantine"
            obs == null -> "no_fix"
            obs.elapsedRealtimeNanos <= (attempt.supportingObservation?.elapsedRealtimeNanos ?: 0L) -> "not_newer"
            ArrivalEvidence.support(context, meta, obs, now) == null -> "unsupported"
            else -> null
        }
        if (skip != null || obs == null) {
            if (WalkinLog.isActive) WalkinLog.w("support_promote ${attempt.geofenceId} skip reason=$skip")
            return attempt
        }
        if (WalkinLog.isActive) WalkinLog.w("support_promote ${attempt.geofenceId} ok acc_m=${obs.accuracyM.toInt()} " +
            "age_ms=${(now - obs.elapsedRealtimeNanos) / 1_000_000L}")
        return DwellAlarms.updateEvidence(context, attempt) { it.copy(supportingObservation = obs) } ?: attempt
    }

    /**
     * Debug builds: a posted alert's whole store table (rank by edge distance, pin distance,
     * footprint, type, brand, offered or cut), so a wrong list can be explained after the
     * walk-in log and the fences have rolled over. Registered walk-in stores only (the store
     * keeps no others). Distances only, never a coordinate.
     */
    private fun recordAlert(
        context: Context, attempt: DwellAttempt, meta: MerchantMeta, lat: Double?, lng: Double?, atFix: Boolean,
        fix: DwellFix?, byFix: Boolean, detail: ArrivalObserver.Detail,
    ) {
        if (!WalkinLog.fileEnabled) return
        try {
            val metas = GeofenceMetadataStore(context).readAll()
            val fence = metas.firstOrNull { it.geofenceId == attempt.geofenceId }
            val kind = if (meta.approximate) "approximate" else if (byFix) "resolved" else "fence"
            val window = fix?.let { it.accuracyM.toDouble().coerceIn(StoreResolver.MIN_AMBIGUITY_M, StoreResolver.MAX_AMBIGUITY_M).toInt() }
            val head = "alert token=${attempt.token} fence=${attempt.geofenceId} owner=${meta.geofenceId} kind=$kind " +
                "at=${if (lat == null || lng == null) "none" else if (atFix) "fix" else "fence"} acc=${fix?.accuracyM?.toInt()} " +
                "window=$window radius=${fence?.radiusM?.toInt()} dense=${fence?.dense} usual=${meta.usualFirst} " +
                "truncated=${detail.truncated} stop=${detail.stopProof?.name}"
            if (lat == null || lng == null) {
                WalkinLog.alert(listOf(head))
                return
            }
            val offered = meta.options.map { it.merchantId }.toSet()
            val rows = metas.flatMap { it.options }.distinctBy { it.merchantId }
                .mapNotNull { o -> if (o.lat == null || o.lng == null) null else o to distanceM(lat, lng, o.lat, o.lng) }
                .sortedBy { (o, pin) -> maxOf(0.0, pin - o.footprintM) }
                .take(ALERT_RECORD_ROWS)
                .mapIndexed { i, (o, pin) ->
                    "  #${i + 1} ${if (o.merchantId in offered) "offered" else "cut"} " +
                        "edge=${maxOf(0.0, pin - o.footprintM).toInt()} pin=${pin.toInt()} foot=${o.footprintM.toInt()} " +
                        "type=${o.placeType} brand=${o.brandId}" +
                        (if (o.plaza) " plaza" else "") + (if (o.muted) " muted" else "") +
                        " id=…${o.merchantId.takeLast(6)} \"${o.name}\""
                }
            WalkinLog.alert(listOf(head) + rows)
        } catch (_: Exception) {}
    }

    /** Distances only: the nearest registered stores to a fix that resolved to none. */
    private fun logNearest(context: Context, geofenceId: String, fix: Location) {
        if (!WalkinLog.isActive) return
        val nearest = GeofenceMetadataStore(context).readAll().flatMap { it.options }
            .mapNotNull { o -> if (o.lat != null && o.lng != null) o.merchantId to distanceM(fix.latitude, fix.longitude, o.lat, o.lng).toInt() else null }
            .sortedBy { it.second }
        WalkinLog.w("dwell $geofenceId: not_at_store nearest_m=${nearest.firstOrNull()?.second} " +
            "top=${nearest.take(3).joinToString(",") { "${it.first}:${it.second}" }}")
    }

    private fun maybePost(
        context: Context,
        found: MerchantMeta,
        fix: DwellFix? = null,
        atLat: Double? = null,
        atLng: Double? = null,
        byFix: Boolean = false,
        attempt: DwellAttempt,
        sampleNanos: Long,
        observation: FixObservation? = null,
        detail: ArrivalObserver.Detail = ArrivalObserver.Detail(),
        batch: CheckBatch? = null,
    ) {
        val currentAttempt = DwellAlarms.validateAttempt(context, attempt.geofenceId, attempt.token)
        if (currentAttempt == null) {
            WalkinLog.w("dwell ${attempt.geofenceId}: attempt invalidated before post")
            return
        }
        fun isOptionMuted(o: MerchantOption) = o.muted
        // Diagnostics count only the stores an alert could name.
        val counted = detail.copy(candidates = found.options.count { !isOptionMuted(it) })
        val recentMotion = RecentMotionStore.boundary(context, currentAttempt) > 0L ||
            (found.approximate && currentAttempt.motionRecheck)
        if (currentAttempt.quarantineNanos > 0L || recentMotion) {
            DwellAlarms.cancel(context, attempt.geofenceId, attempt.token)
            done(context, attempt, found, DwellOutcome.MOVING_RECHECK, fix, counted.copy(
                motionReject = if (recentMotion) DiagnosticsReport.MotionRejectReason.RECENT_MOTION else null))
            return
        }

        if (found.options.isEmpty() || isOptionMuted(found.primary) || found.options.all(::isOptionMuted)) {
            DwellAlarms.reject(context, attempt.geofenceId, attempt.token)
            QualificationObserver.emit(QualificationObserver.Event(QualificationObserver.Stage.OUTCOME,
                attempt.geofenceId, attempt.token, outcome = DwellOutcome.MUTED))
            done(context, attempt, found, DwellOutcome.MUTED, fix, counted)
            return
        }
        val unmutedOptions = found.options.filterNot(::isOptionMuted)
        val (ordered, usualFirst) = StoreResolver.preferPicked(
            unmutedOptions,
            unmutedOptions.mapNotNull { o -> o.pickedAt?.let { o.merchantId to it } }.toMap(),
        )
        val meta = found.copy(options = ordered, usualFirst = usualFirst)
        val cooldown = CooldownStore(context)
        val now = System.currentTimeMillis()
        val primary = meta.primary
        val visitLat = atLat ?: meta.lat
        val visitLng = atLng ?: meta.lng
        val decision = VisitLock.decide(VisitLock.read(context), VisitLock.Check(
            attempt = attempt, fenceId = meta.geofenceId, lat = visitLat, lng = visitLng,
            resolved = if (byFix) meta.options else null, approximate = meta.approximate,
            observation = observation, sampleNanos = sampleNanos,
            latestMotionNanos = RecentMotionStore.latest(context), dense = meta.dense,
        ), now)
        when (decision) {
            VisitDecision.NewVisit -> Unit
            VisitDecision.RecheckCandidate -> {
                val rearmed = DwellAlarms.armRecheck(context, attempt.geofenceId,
                    recheckSeconds(meta, currentAttempt), currentAttempt, observation)
                if (rearmed == null) DwellAlarms.reject(context, attempt.geofenceId, attempt.token)
                done(context, attempt, meta, DwellOutcome.SAME_VISIT, fix,
                    counted.copy(sameVisitRule = ArrivalObserver.sameVisitRule(decision)))
                return
            }
            is VisitDecision.Held -> {
                WalkinLog.w("visit ${attempt.geofenceId}: held ${decision.rule}")
                decision.update?.let { VisitLock.write(context, it) }
                if (decision.rule.spendsCandidate) DwellAlarms.reject(context, attempt.geofenceId, attempt.token)
                else DwellAlarms.cancel(context, attempt.geofenceId, attempt.token)
                if (decision.confirmNextDoor) batch?.lookAgain(sampleNanos) {
                    if (!DwellAlarms.isArmed(context, meta.geofenceId))
                        DwellAlarms.arm(context, meta.geofenceId, confirmationSeconds(meta), nextDoor = true, confirmation = true)
                }
                done(context, attempt, meta, DwellOutcome.SAME_VISIT, fix,
                    counted.copy(sameVisitRule = ArrivalObserver.sameVisitRule(decision)))
                return
            }
        }
        if (!cooldown.mayAlert(primary.merchantId, now)) {
            DwellAlarms.reject(context, attempt.geofenceId, attempt.token)
            done(context, attempt, meta, DwellOutcome.MERCHANT_COOLDOWN, fix, counted)
            return
        }
        val nowElapsedNanos = SystemClock.elapsedRealtimeNanos()
        val verifiedAt = (if (meta.approximate) nowElapsedNanos else minOf(sampleNanos, nowElapsedNanos)) / 1_000_000L
        val posted = notificationPoster.postDwell(context, meta, verifiedAt, attempt.token)
        ArrivalObserver.submitted(context, attempt, posted)
        if (!posted) {
            DwellAlarms.cancel(context, attempt.geofenceId, attempt.token)
            done(context, attempt, meta, DwellOutcome.NOTIFICATIONS_OFF, fix, counted)
            return
        }
        if (visitLat != null && visitLng != null) {
            VisitLock.write(context, VisitLock.anchored(visitLat, visitLng, now, meta.geofenceId, meta.options, observation,
                postedElapsedNanos = nowElapsedNanos, attemptToken = attempt.token))
        }
        recordAlert(context, attempt, meta, visitLat, visitLng, atLat != null, fix, byFix, counted)
        cooldown.markNotified(primary, now)
        DwellAlarms.cancel(context, attempt.geofenceId, attempt.token)
        QualificationObserver.emit(QualificationObserver.Event(QualificationObserver.Stage.OUTCOME,
            attempt.geofenceId, attempt.token,
            outcome = if (meta.approximate) DwellOutcome.POSTED_APPROXIMATE else DwellOutcome.POSTED))
        done(context, attempt, meta, if (meta.approximate) DwellOutcome.POSTED_APPROXIMATE else DwellOutcome.POSTED, fix, counted)
    }

    private fun done(
        context: Context,
        attempt: DwellAttempt,
        meta: MerchantMeta,
        outcome: DwellOutcome,
        fix: DwellFix? = null,
        detail: ArrivalObserver.Detail = ArrivalObserver.Detail(),
    ) {
        ArrivalObserver.decided(context, attempt, outcome, detail)
        ArrivalDiagnostics.outcome(context, outcome)
        WalkinLog.w("dwell ${meta.geofenceId}: ${outcome.wire} " +
                meta.options.joinToString("|") { it.name } +
                (fix?.let { " dist=${it.distanceM.toInt()}m acc=${it.accuracyM.toInt()}m" } ?: ""),
        )
    }

    companion object {
        /// Alarms may be delivered this much before their due time.
        private const val EARLY_DELIVERY_TOLERANCE_NANOS = 1_000_000_000L
        private const val DENSE_CONFIRMATION_SECONDS = 30
        /// Nearest stores kept per alert in the debug alert record.
        private const val ALERT_RECORD_ROWS = 12
        private const val MIN_CONFIRMATION_SECONDS = 15

        /// Delay before a next-door confirmation. The dense arrival wait has already
        /// elapsed. Confirmation and its possible recheck must fit VisitLock's 150 s
        /// sample window: see TimingCouplingTest.
        internal fun confirmationSeconds(meta: MerchantMeta): Int =
            if (meta.dense) DENSE_CONFIRMATION_SECONDS else maxOf(meta.dwellSeconds, MIN_CONFIRMATION_SECONDS)

        /// Ends an attempt the policy did not verify. A missing or stale fix, and motion at a
        /// sparse store (2026-12-21: a store next door rejected for motion stayed spent), say
        /// nothing about absence and spend nothing; dense motion and anything else spend. Sparse
        /// motion also frees a confirmation's candidate: its first sample came before the motion.
        private fun endUnproven(context: Context, meta: MerchantMeta, attempt: DwellAttempt, outcome: DwellOutcome) {
            val sparseMotion = !meta.dense && outcome == DwellOutcome.MOVING_RECHECK
            if (sparseMotion) VisitLock.releaseCandidate(context, attempt)
            if (sparseMotion || outcome == DwellOutcome.STALE_FIX || outcome == DwellOutcome.INVALID_FIX)
                DwellAlarms.cancel(context, meta.geofenceId, attempt.token)
            else DwellAlarms.reject(context, meta.geofenceId, attempt.token)
        }

        /// A check's fix must be sampled after this: any uncertain EXIT; at a sparse store other
        /// than next door, the ENTER receipt; for a next-door confirmation, at least the
        /// independent interval after the sample that named its candidate (VisitLock pairs the
        /// two), and on its recheck, after the confirmation's own fix.
        internal fun minimumSampleNanos(attempt: DwellAttempt, sparse: Boolean): Long {
            val candidate = attempt.confirmationOf?.let { it.sampleNanos + ArrivalPolicy.MIN_INDEPENDENT_INTERVAL_NANOS - 1 } ?: 0L
            val ownFirst = if (attempt.isNextDoor && attempt.isRecheck) attempt.initialElapsedNanos ?: 0L else 0L
            val entry = if (sparse && !attempt.isNextDoor) attempt.entryReceiptNanos else 0L
            return maxOf(attempt.lastUncertainExitNanos, entry, candidate, ownFirst)
        }

        // Receivers, fused callbacks, and alarm cancellation run on the main looper.
        private val activeAcquisitions = mutableMapOf<Pair<String, Long>, () -> Unit>()

        /// Delay before a recheck. Dense checks recheck once after 30 s. Sparse stores, next
        /// door included (2026-12-21), recheck after 10 s, and a big store's second recheck
        /// (armed from the first; never next door) after 15 s more (policy 12). A confirmation
        /// and its recheck must fit VisitLock's 150 s sample window: see TimingCouplingTest.
        internal fun recheckSeconds(meta: MerchantMeta, attempt: DwellAttempt): Int = when {
            meta.dense -> DENSE_RECHECK_SECONDS
            attempt.isRecheck -> BIG_STORE_SECOND_RECHECK_SECONDS
            else -> SPARSE_RECHECK_SECONDS
        }

        /// Every recheck delay an attempt on [meta] may still arm; the attempt's deadline
        /// covers them all. Unknown metadata gets the longest budget any fence may arm.
        internal fun recheckBudgetSeconds(meta: MerchantMeta?, nextDoor: Boolean): Int = when {
            meta == null -> maxOf(DENSE_RECHECK_SECONDS, SPARSE_RECHECK_SECONDS + BIG_STORE_SECOND_RECHECK_SECONDS)
            meta.dense -> DENSE_RECHECK_SECONDS
            nextDoor -> SPARSE_RECHECK_SECONDS
            meta.isBigStore -> SPARSE_RECHECK_SECONDS + BIG_STORE_SECOND_RECHECK_SECONDS
            else -> SPARSE_RECHECK_SECONDS
        }

        /// Whether the check now running may arm another recheck: any first check, and a big
        /// ordinary store's first recheck.
        internal fun mayRecheckAgain(meta: MerchantMeta, attempt: DwellAttempt): Boolean =
            attempt.phase == AttemptPhase.FETCHING_INITIAL ||
                attempt.phase == AttemptPhase.FETCHING_RECHECK && !meta.dense && !attempt.isNextDoor && meta.isBigStore

        private const val DENSE_RECHECK_SECONDS = 30
        internal const val SPARSE_RECHECK_SECONDS = 10
        internal const val BIG_STORE_SECOND_RECHECK_SECONDS = 15

        internal fun cancelAcquisition(geofenceId: String, token: Long) {
            activeAcquisitions.remove(geofenceId to token)?.invoke()
        }

        @Volatile
        var notificationPoster: NotificationPoster = DefaultNotificationPoster
    }
}
