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
    data object MovedAway : FallbackRefusal()
}

interface NotificationPoster {
    fun postDwell(context: Context, meta: MerchantMeta, sampleElapsedMillis: Long): Boolean

    /** A dwell attempt's alert, which may offer feedback on that attempt; [quiet]: see [Looks]. */
    fun postDwell(context: Context, meta: MerchantMeta, sampleElapsedMillis: Long, attemptToken: Long, quiet: Boolean = false): Boolean =
        postDwell(context, meta, sampleElapsedMillis)

    /** Corrects the alert still showing, silently and in place; false when it is gone. */
    fun updateDwell(context: Context, meta: MerchantMeta, sampleElapsedMillis: Long, attemptToken: Long, quiet: Boolean): Boolean = false
}

object DefaultNotificationPoster : NotificationPoster {
    override fun postDwell(context: Context, meta: MerchantMeta, sampleElapsedMillis: Long): Boolean =
        NotificationHelper(context).postDwell(meta, sampleElapsedMillis)

    override fun postDwell(context: Context, meta: MerchantMeta, sampleElapsedMillis: Long, attemptToken: Long, quiet: Boolean): Boolean =
        NotificationHelper(context).postDwell(meta, sampleElapsedMillis, attemptToken, quiet = quiet)

    override fun updateDwell(context: Context, meta: MerchantMeta, sampleElapsedMillis: Long, attemptToken: Long, quiet: Boolean): Boolean =
        NotificationHelper.isShowing(context) &&
            NotificationHelper(context).postDwell(meta, sampleElapsedMillis, attemptToken, silent = true, quiet = quiet)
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
        if (!attempt.phase.isWaiting || attempt.alarmIndex != intentIndex) {
            WalkinLog.w("dwell $geofenceId: phase mismatch (attempt=${attempt.phase} ${attempt.alarmIndex}, alarm=$intentIndex) token=$token",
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
        val batch = CheckBatch(1 + others.size) {
            try { Looks.buzzIfArrived(context) } finally { pending?.finish() }
        }
        Arrival.readSteps(context, "check") {
            (listOf(own) + others).forEach { check(context, it, nowNanos, batch) }
            batch.leave()
        }
    }

    /// A check taken off its alarm: the attempt as it waited, as it now fetches, and its fence.
    private class Started(val waited: DwellAttempt, val fetching: DwellAttempt, val meta: MerchantMeta)

    /// [attempt]'s fence. Coming back, every area is checked as a dense one: someone passing the store
    /// a minute later is no arrival, and a proven stop needs no uncertain advice.
    private fun fenceOf(context: Context, attempt: DwellAttempt): MerchantMeta? =
        GeofenceMetadataStore(context).read(attempt.geofenceId)?.let { if (attempt.returnRound > 0) it.copy(dense = true) else it }

    private fun begin(context: Context, attempt: DwellAttempt, nowNanos: Long): Started? {
        val geofenceId = attempt.geofenceId
        val token = attempt.token
        val fetchingAttempt = DwellAlarms.updatePhase(context, geofenceId, token, attempt.phase.fetching) ?: return null
        ArrivalObserver.alarm(context, attempt, nowNanos)

        val meta = fenceOf(context, attempt)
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
        // checks, and rechecks with no motion or driving); dense, next-door, quarantined and
        // motion checks need 15 s. An arrival's must be sampled after ENTER (see [minimumSampleNanos]).
        val sparse = !meta.dense && fetchingAttempt.quarantineNanos == 0L
        val denseArrival = isDenseArrival(meta, fetchingAttempt)
        // Policy 12: an activity reading alone no longer demands a fresh fix at an ordinary store.
        val maxAgeMs = if (sparse && !fetchingAttempt.isNextDoor && (!attempt.isRecheck ||
                !fetchingAttempt.motionRecheck && RecentMotionStore.boundary(context, fetchingAttempt) == 0L))
            ArrivalPolicy.MAX_IN_FENCE_FIX_AGE_MS else ArrivalPolicy.MAX_FIX_AGE_MS
        // Decided once, when the look starts: a dense arrival's last look waits for a fix that can
        // pair with its first sample, so the second look's 14 s old one cannot answer it.
        val pairFloorNanos = if (denseArrival && !mayRecheckAgain(context, meta, fetchingAttempt))
            densePairFloorNanos(initialObservation(fetchingAttempt), nowNanos) else 0L
        fun minimumNanos(): Long = DwellAlarms.validateAttempt(context, geofenceId, token)
            ?.let { maxOf(minimumSampleNanos(it, sparse || meta.dense), pairFloorNanos) } ?: Long.MAX_VALUE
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
                    // Before the observers below: verdictWithFix observes the fix it is given.
                    val paired = if (denseArrival) retainedPair(context, current, result, minimumNanos()) else null
                    if (paired != null) {
                        verdictWithFix(context, meta, paired, current, batch, completesPair = true)
                        return@finishOnce
                    }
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
                        // A usable next-door fix resolving to no registered store.
                        DwellAlarms.cancel(context, geofenceId, token)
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
                        val rearmed = if (contradiction.second == DwellOutcome.MOVING_RECHECK)
                            lookAgain(context, meta, current, contradiction.first, motionRecheck = true)
                        else null
                        if (rearmed == null) DwellAlarms.cancel(context, geofenceId, token)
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
                    val poorFix = result.fix?.observation()
                    val noSupport = when (fallbackRefusal(context, meta, supported, now, poorFix)) {
                        FallbackRefusal.NoSupport, is FallbackRefusal.SupportExpired,
                        is FallbackRefusal.SupportIncompatible, FallbackRefusal.MovedAway -> true
                        FallbackRefusal.Driving, FallbackRefusal.MotionRecheck, FallbackRefusal.RecentMotion ->
                            !supported.isNextDoor && supportRefusal(context, meta, supported, now) != null
                        else -> false
                    }
                    val mayLookAgain = if (denseArrival) mayRecheckAgain(context, meta, supported) else !supported.isRecheck
                    if (mayLookAgain &&
                        (meta.dense || retainedOutcome == DwellOutcome.COARSE_RECHECK || beforeUncertainExit || noSupport)) {
                        // A coarse, stale or missing measurement is not evidence of absence: one
                        // fresh recheck, two for a dense arrival. Dense still never falls back afterwards.
                        quarantineRecheck(context, meta, supported, outcome, seen)
                        return@finishOnce
                    }
                    verdictWithoutFix(context, meta, supported, outcome, seen, poorFix)
                }
            }
        }
    }

    /**
     * Policy 15: indoors a dense arrival's look often times out while the phone still returns a
     * fix 15-120 s old. The newest one may be the second sample of the attempt's pair (never a
     * first one, and never a stop on its own); null when it does not complete it.
     */
    private fun retainedPair(context: Context, attempt: DwellAttempt, result: AcquisitionResult, minimumNanos: Long): Location? {
        if (result.end != AcquisitionEnd.TIMEOUT) return null
        // retainedEvidence stops at three samples; the newest usable one may only be the latest fix.
        val latest = result.fix?.takeIf { it.accuracy <= ArrivalPolicy.MAX_ACCURACY_M }
        val fix = (result.retainedEvidence + listOfNotNull(latest)).maxByOrNull { it.elapsedRealtimeNanos } ?: return null
        return fix.takeIf {
            it.elapsedRealtimeNanos > minimumNanos &&
                SystemClock.elapsedRealtimeNanos() - it.elapsedRealtimeNanos <= ArrivalPolicy.MAX_IN_FENCE_FIX_AGE_NANOS &&
                ArrivalPolicy.densePair(initialObservation(attempt), it.observation(), RecentMotionStore.boundary(context, attempt))
        }
    }

    /** [completesPair]: [fix] is a [retainedPair], which may be older than a check's 15 s. */
    private fun verdictWithFix(
        context: Context,
        meta: MerchantMeta,
        fix: Location,
        attempt: DwellAttempt,
        batch: CheckBatch,
        completesPair: Boolean = false,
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
            val usable = (completesPair || ArrivalPolicy.isFresh(currentObs, nowElapsedNanos)) &&
                currentObs.elapsedRealtimeNanos > attempt.quarantineNanos &&
                ArrivalEvidence.compatible(context, meta, currentObs)
            if (!usable) {
                val fence = FenceGeometry(meta.lat!!, meta.lng!!, meta.radiusM!!)
                if (ArrivalPolicy.reliableExit(currentObs, fence, nowElapsedNanos) &&
                    currentObs.elapsedRealtimeNanos > attempt.quarantineNanos) {
                    DwellAlarms.cancel(context, meta.geofenceId, attempt.token)
                    done(context, attempt, meta, DwellOutcome.OUTSIDE_FENCE, detail = atFix)
                } else {
                    quarantineRecheck(context, meta, attempt, DwellOutcome.NO_FIX_NULL, atFix, currentObs)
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
            entryFixNanos = attempt.entryNanos,
            mayRecheckAgain = mayRecheckAgain(context, meta, attempt),
            onWheels = Arrival.onWheels(context),
        )

        QualificationObserver.emit(QualificationObserver.Event(QualificationObserver.Stage.DECISION,
            attempt.geofenceId, attempt.token, decision.verdict, decision.outcome))
        val measured = DwellFix(decision.distanceM, fix.accuracy, decision.allowedM)
        val detail = atFix.copy(motionReject = decision.motionReject, stopProof = decision.stopProof)
        WalkinLog.w("dwell decision $decision dense=${meta.dense} recheck=${attempt.isRecheck} " +
                "speed=${currentObs.speedMps} ${ActivityState.diagnostic(context, nowElapsedNanos)}",
        )

        when (decision.verdict) {
            ArrivalVerdict.FALLBACK -> fallbackAdvice(context, attempt, decision.outcome, detail, currentObs)
            ArrivalVerdict.RECHECK -> {
                // Null keeps the sample the attempt has.
                val prior = currentObs.takeUnless {
                    isDenseArrival(meta, attempt) && ArrivalPolicy.keepsFirstSample(priorObs, it, motion)
                }
                val rearmed = lookAgain(context, meta, attempt, prior, decision.motionRecheck)
                if (rearmed != null) {
                    done(context, attempt, meta, decision.outcome, measured, detail)
                } else {
                    DwellAlarms.cancel(context, meta.geofenceId, attempt.token)
                    ArrivalObserver.decided(context, attempt, decision.outcome, detail)
                }
            }
            ArrivalVerdict.REJECT -> {
                DwellAlarms.cancel(context, meta.geofenceId, attempt.token)
                done(context, attempt, meta, decision.outcome, measured, detail)
            }
            ArrivalVerdict.VERIFIED -> {
                val resolved = resolveAtFix(context, meta, currentObs, decision.allowedM.toDouble())
                if (resolved == null) {
                    logNearest(context, meta.geofenceId, fix)
                    // Waiting at the entrance of the parking lot is no arrival yet, but no refusal either.
                    if (attempt.looks == 0 || lookAgain(context, meta, attempt, currentObs, motionRecheck = true) == null)
                        DwellAlarms.cancel(context, meta.geofenceId, attempt.token)
                    done(context, attempt, meta, DwellOutcome.NOT_AT_STORE, measured, detail)
                    return
                }
                // The stop is proven past the motion evidence: it must not hold back this post.
                if (motion > 0L) DwellAlarms.updateEvidence(context, live) {
                    it.copy(motionBoundaryNanos = 0L, stopProvenThroughNanos = maxOf(it.stopProvenThroughNanos, motion),
                        motionRecheck = false)
                }
                maybePost(context, resolved.meta, attempt, currentObs, measured, detail.copy(truncated = resolved.truncated), batch)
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
    private class Resolved(val meta: MerchantMeta, val truncated: Boolean)

    /** The stores [fix] is at, nearest first, on the store area that owns the nearest. */
    private fun resolveAtFix(
        context: Context,
        meta: MerchantMeta,
        fix: FixObservation,
        reach: Double,
    ): Resolved? {
        if (!fix.hasAccuracy || fix.accuracyM > StoreResolver.MAX_ACCURACY_M) {
            WalkinLog.w("dwell ${meta.geofenceId}: fix acc=${fix.accuracyM.toInt()} too coarse -> fail closed")
            return null
        }
        val allMetas = GeofenceMetadataStore(context).readAll()
        val candidates = StoreResolver.candidates(
            allMetas.flatMap { it.options },
            fix.lat,
            fix.lng,
            reach,
        )
        if (candidates.isEmpty()) {
            if (meta.options.any { it.lat != null && it.lng != null } || meta.options.none { it.walkinEligible }) {
                WalkinLog.w("dwell ${meta.geofenceId}: no candidates within reach -> fail closed")
                return null
            }
            return Resolved(meta.copy(options = StoreResolver.capped(meta.options, fix.lat, fix.lng)),
                StoreResolver.cappedTruncated(meta.options, fix.lat, fix.lng))
        }
        val picked = StoreResolver.resolveAtStore(candidates, fix.accuracyM.toDouble())
        if (picked.isNullOrEmpty()) {
            WalkinLog.w("dwell ${meta.geofenceId}: resolution returned empty -> fail closed")
            return null
        }
        // Dense or not is the nearest store's own area's, whichever area's check found it.
        val owner = allMetas.firstOrNull { m -> m.options.any { it.merchantId == picked.first().merchantId } } ?: meta
        return Resolved(owner.copy(options = picked),
            StoreResolver.resolveTruncated(candidates, fix.accuracyM.toDouble()))
    }

    private fun nextDoorCompatible(context: Context, meta: MerchantMeta, fix: Location): Boolean {
        val reach = maxOf(meta.radiusM!!.toDouble() + fix.accuracy + ArrivalPolicy.SLACK_M,
            VisitLock.RADIUS_M + fix.accuracy)
        val candidates = StoreResolver.candidates(GeofenceMetadataStore(context).readAll().flatMap { it.options },
            fix.latitude, fix.longitude, reach)
        return !StoreResolver.resolveAtStore(candidates, fix.accuracy.toDouble()).isNullOrEmpty()
    }

    /// The attempt's next check, armed; null when it has none left.
    private fun lookAgain(context: Context, meta: MerchantMeta, attempt: DwellAttempt, prior: FixObservation?,
        motionRecheck: Boolean): DwellAttempt? =
        DwellAlarms.armRecheck(context, meta.geofenceId, recheckSeconds(meta, attempt), attempt, prior,
            motionRecheck = motionRecheck, allowSecond = isDenseArrival(meta, attempt), look = mayLookOn(context, meta, attempt))

    private fun verdictWithoutFix(
        context: Context,
        meta: MerchantMeta,
        attempt: DwellAttempt,
        outcome: DwellOutcome,
        detail: ArrivalObserver.Detail,
        /** The fix the check got but could not use. */
        poorFix: FixObservation? = null,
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
            fallbackAdvice(context, attempt, outcome, detail, poorFix)
        }
    }

    private fun quarantineRecheck(
        context: Context,
        meta: MerchantMeta,
        attempt: DwellAttempt,
        outcome: DwellOutcome,
        detail: ArrivalObserver.Detail = ArrivalObserver.Detail(),
        /** What an ordinary arrival's look measured: the next one needs a newer sample. */
        measured: FixObservation? = null,
    ) {
        // An uncertain EXIT ends no looks, but starts none.
        val rearmed = if (attempt.isRecheck && !meta.dense && attempt.looks == 0) null
            else lookAgain(context, meta, attempt, measured.takeIf { attempt.looks > 0 }, motionRecheck = false)
        if (rearmed == null) {
            DwellAlarms.cancel(context, meta.geofenceId, attempt.token)
        }
        done(context, attempt, meta, outcome, detail = detail)
    }

    private fun fallbackAdvice(
        context: Context,
        attempt: DwellAttempt,
        reason: DwellOutcome,
        detail: ArrivalObserver.Detail,
        seen: FixObservation?,
    ) {
        val current = DwellAlarms.validateAttempt(context, attempt.geofenceId, attempt.token) ?: return
        val meta = fenceOf(context, current) ?: return
        val refusal = fallbackRefusal(context, meta, current, SystemClock.elapsedRealtimeNanos(), seen)
        if (refusal != null) {
            if (WalkinLog.isActive) WalkinLog.w("fallback refused ${attempt.geofenceId} reason=$refusal")
            // Refused for movement, it may still stop here.
            val onItsWay = refusal == FallbackRefusal.Driving || refusal == FallbackRefusal.MotionRecheck ||
                refusal == FallbackRefusal.RecentMotion
            if (!onItsWay || !mayLookOn(context, meta, current) || lookAgain(context, meta, current, null, motionRecheck = true) == null)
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
        // What the support fix is at, not everything in the fence (2026-12-23: a stop named by its
        // fence listed another shop). Support too rough to tell stores apart keeps the fence's list.
        val support = current.supportingObservation ?: return
        val named = if (support.accuracyM <= StoreResolver.MAX_ACCURACY_M)
            resolveAtFix(context, meta, support, (meta.radiusM ?: 0f) + support.accuracyM.toDouble())
        else fenceStores(context, meta)
        if (named == null) {
            if (current.looks == 0 || lookAgain(context, meta, current, null, motionRecheck = true) == null)
                DwellAlarms.cancel(context, attempt.geofenceId, attempt.token)
            done(context, attempt, meta, DwellOutcome.NOT_AT_STORE, detail = detail)
            return
        }
        // Support newer than every movement proves the stop past it, as a verified fix does:
        // the movement must not hold back this post.
        val horizon = motionHorizon(context, current)
        if ((horizon > 0L || current.motionRecheck) && DwellAlarms.updateEvidence(context, current) {
                it.copy(motionBoundaryNanos = 0L, motionRecheck = false,
                    stopProvenThroughNanos = maxOf(it.stopProvenThroughNanos, horizon))
            } == null) return
        maybePost(context, named.meta.copy(approximate = true), attempt, support,
            detail = detail.copy(truncated = named.truncated))
    }

    private fun fenceStores(context: Context, meta: MerchantMeta): Resolved {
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
        return Resolved(meta.copy(options = StoreResolver.capped(offered, meta.lat, meta.lng)),
            StoreResolver.cappedTruncated(offered, meta.lat, meta.lng))
    }

    /** Why uncertain fence advice is refused for [attempt], in precedence order; null allows it. [seen]: the check's own poor fix. */
    private fun fallbackRefusal(context: Context, meta: MerchantMeta, attempt: DwellAttempt, nowNanos: Long,
        seen: FixObservation?): FallbackRefusal? {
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
            Arrival.onWheels(context) && !afterMotion -> FallbackRefusal.Driving
            attempt.motionRecheck && !afterMotion -> FallbackRefusal.MotionRecheck
            RecentMotionStore.boundary(context, attempt) > 0L && !afterMotion -> FallbackRefusal.RecentMotion
            else -> supportRefusal(context, meta, attempt, nowNanos)
                ?: FallbackRefusal.MovedAway.takeIf { ArrivalEvidence.movedAway(context, attempt.supportingObservation!!, seen) }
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
            // Left the store without reaching another one: the older fix stands, for [fallbackRefusal] to compare.
            attempt.supportingObservation?.let { ArrivalEvidence.movedAway(context, it, obs) } == true &&
                !ArrivalEvidence.atAStore(context, obs) -> "moved_away"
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
        context: Context, attempt: DwellAttempt, meta: MerchantMeta, fix: FixObservation, detail: ArrivalObserver.Detail,
    ) {
        if (!WalkinLog.fileEnabled) return
        try {
            val metas = GeofenceMetadataStore(context).readAll()
            val fence = metas.firstOrNull { it.geofenceId == attempt.geofenceId }
            val kind = if (meta.approximate) "approximate" else "resolved"
            val nearest = StoreResolver.nearestM(StoreResolver.candidates(metas.flatMap { it.options }, fix.lat, fix.lng, Double.MAX_VALUE))
            val within = nearest?.let { StoreResolver.offeredWithinM(it, fix.accuracyM.toDouble()).toInt() }
            val head = "alert token=${attempt.token} fence=${attempt.geofenceId} owner=${meta.geofenceId} kind=$kind " +
                "acc=${fix.accuracyM.toInt()} " +
                "within=$within radius=${fence?.radiusM?.toInt()} dense=${fence?.dense} usual=${meta.usualFirst} " +
                "truncated=${detail.truncated} stop=${detail.stopProof?.name} break=${detail.visitBreak?.name}"
            val offered = meta.options.map { it.merchantId }.toSet()
            val rows = metas.flatMap { it.options }.distinctBy { it.merchantId }
                .mapNotNull { o -> if (o.lat == null || o.lng == null) null else o to distanceM(fix.lat, fix.lng, o.lat, o.lng) }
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
        attempt: DwellAttempt,
        /** Where the phone was measured: the check's own fix, or the support behind uncertain advice. */
        observation: FixObservation,
        fix: DwellFix? = null,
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

        // A stop, whatever comes of it: nothing here is left to come back for.
        Looks.stopped(context)
        if (found.options.isEmpty() || isOptionMuted(found.primary) || found.options.all(::isOptionMuted)) {
            DwellAlarms.cancel(context, attempt.geofenceId, attempt.token)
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
        val previous = VisitLock.read(context)
        val decision = VisitLock.decide(previous, VisitLock.Check(
            fix = observation, stores = found.options, verified = !meta.approximate, dense = meta.dense,
            confirmation = attempt.confirmation, isRecheck = attempt.isRecheck,
            latestMotionNanos = RecentMotionStore.latest(context), fenceId = meta.geofenceId,
        ), now)
        val held = counted.copy(sameVisitRule = ArrivalObserver.sameVisitRule(decision))
        when (decision) {
            is VisitDecision.NewVisit -> Unit
            is VisitDecision.Recheck -> {
                VisitLock.write(context, decision.update)
                val rearmed = DwellAlarms.armRecheck(context, attempt.geofenceId,
                    recheckSeconds(meta, currentAttempt), currentAttempt, observation)
                if (rearmed == null) DwellAlarms.cancel(context, attempt.geofenceId, attempt.token)
                done(context, attempt, meta, DwellOutcome.SAME_VISIT, fix, held)
                return
            }
            is VisitDecision.Held -> {
                WalkinLog.w("visit ${attempt.geofenceId}: held ${decision.rule}")
                // Same visit with nothing to confirm: a verified fix at the alert's own stores.
                val atStores = decision.rule == HoldRule.SAME_VISIT && !decision.confirmNextDoor
                decision.update?.let { VisitLock.write(context, if (atStores) correctAlert(context, it, meta, now) else it) }
                DwellAlarms.cancel(context, attempt.geofenceId, attempt.token)
                val sampleNanos = observation.elapsedRealtimeNanos
                if (decision.confirmNextDoor) batch?.lookAgain(sampleNanos, secondLook(context, meta, sampleNanos))
                done(context, attempt, meta, DwellOutcome.SAME_VISIT, fix, held)
                return
            }
        }
        if (!cooldown.mayAlert(primary.merchantId, now)) {
            DwellAlarms.cancel(context, attempt.geofenceId, attempt.token)
            done(context, attempt, meta, DwellOutcome.MERCHANT_COOLDOWN, fix, counted)
            return
        }
        val nowElapsedNanos = SystemClock.elapsedRealtimeNanos()
        val verifiedAt = (if (meta.approximate) nowElapsedNanos else minOf(observation.elapsedRealtimeNanos, nowElapsedNanos)) / 1_000_000L
        // Red light, drive-through or parking space: until that shows, the alert waits quietly.
        val arrival = if (meta.approximate || meta.dense) null else Arrival.judge(context, "alert")
        val quiet = arrival?.arrived == false && Looks.canWait(context)
        val posted = notificationPoster.postDwell(context, meta, verifiedAt, attempt.token, quiet)
        ArrivalObserver.submitted(context, attempt, posted)
        if (!posted) {
            DwellAlarms.cancel(context, attempt.geofenceId, attempt.token)
            done(context, attempt, meta, DwellOutcome.NOTIFICATIONS_OFF, fix, counted)
            return
        }
        arrival?.let { ArrivalObserver.arrival(context, attempt.token, it, nowElapsedNanos) }
        if (quiet) ArrivalObserver.buzz(context, attempt.token, DiagnosticsReport.Buzz.PENDING)
        if (previous != null && VisitLock.leftSpot(previous, observation)) cooldown.left(previous.merchantIds, now)
        VisitLock.write(context, VisitLock.anchored(observation, now, meta.geofenceId, meta.options,
            uncertain = meta.approximate, postedElapsedNanos = nowElapsedNanos, attemptToken = attempt.token)
            .copy(shown = meta, shownSampleMillis = verifiedAt, quiet = quiet))
        Looks.startBuzz(context)
        val alerted = counted.copy(visitBreak = decision.ended)
        recordAlert(context, attempt, meta, observation, alerted)
        cooldown.markNotified(primary, now)
        DwellAlarms.cancel(context, attempt.geofenceId, attempt.token)
        QualificationObserver.emit(QualificationObserver.Event(QualificationObserver.Stage.OUTCOME,
            attempt.geofenceId, attempt.token,
            outcome = if (meta.approximate) DwellOutcome.POSTED_APPROXIMATE else DwellOutcome.POSTED))
        done(context, attempt, meta, if (meta.approximate) DwellOutcome.POSTED_APPROXIMATE else DwellOutcome.POSTED, fix, alerted)
    }

    /**
     * A list posted while parking is often better by the next check: updates the visible alert
     * without a sound ([VisitLock.corrected] is the rule). Still the same alert: its stores, post
     * time, lifetime and feedback stay. Returns the visit to keep.
     */
    private fun correctAlert(context: Context, visit: VisitLock.Visit, found: MerchantMeta, now: Long): VisitLock.Visit {
        val shown = visit.shown ?: return visit
        val sample = visit.shownSampleMillis ?: return visit
        val token = visit.attemptToken ?: return visit
        if (now - visit.postedAtMillis !in 0 until VisitLock.CORRECTION_MS ||
            token in AlertFeedback.labelledTokens(context)) return visit
        // Today's cards and mutes; a store no longer registered keeps what the alert said.
        val options = (shown.options + GeofenceMetadataStore(context).readAll().flatMap { it.options })
            .associateBy { it.merchantId }.filterValues { !it.muted }
        val ids = VisitLock.corrected(visit.merchantIds, shown.options.map { it.merchantId },
            found.options.map { it.merchantId }, options.keys, shown.usualFirst) ?: return visit
        // A list shrunk to the usual store alone still has it first.
        val meta = found.copy(options = ids.map(options::getValue), usualFirst = found.usualFirst || shown.usualFirst)
        if (!notificationPoster.updateDwell(context, meta, sample, token, quiet = visit.quiet)) return visit
        val firstChanged = meta.primary.merchantId != shown.primary.merchantId
        if (firstChanged) CooldownStore(context).markNotified(meta.primary, visit.postedAtMillis)
        WalkinLog.w("alert corrected stores=${shown.options.size}->${meta.options.size} first_changed=$firstChanged")
        return visit.copy(shown = meta)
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
        // Away from every store, in an ordinary area: in a parking lot the person is often still on the way to one.
        val onTheWay = outcome == DwellOutcome.NOT_AT_STORE && !attempt.isNextDoor &&
            GeofenceMetadataStore(context).read(attempt.geofenceId)?.dense == false
        if (outcome !in UNPROVEN && !onTheWay) {
            if (attempt.returnRound > 0) Looks.leftArea(context, attempt.geofenceId, SystemClock.elapsedRealtimeNanos())
        } else if ((isDenseArrival(meta, attempt) || onTheWay) && !DwellAlarms.isArmed(context, attempt.geofenceId))
            Looks.unproven(context, attempt)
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
        /// Endings that say neither "stopped here" nor "not here".
        private val UNPROVEN = setOf(DwellOutcome.STALE_FIX, DwellOutcome.NO_FIX_NULL, DwellOutcome.NO_FIX_TIMEOUT,
            DwellOutcome.NO_FIX_ERROR, DwellOutcome.COARSE_RECHECK, DwellOutcome.MOVING_RECHECK)

        /// Arms the confirmation of a reading at [meta]'s store when its batch ends, up to 16 s
        /// later: not if that store area, the account or the store's own waiting check says otherwise.
        internal fun secondLook(context: Context, meta: MerchantMeta, sampleNanos: Long): () -> Unit {
            val store = GeofenceMetadataStore(context)
            val epoch = GeofencePlugin.currentAccountEpoch(context)
            val generation = store.generation(meta.geofenceId)
            return {
                if (GeofencePlugin.currentAccountEpoch(context) == epoch && store.generation(meta.geofenceId) == generation &&
                    DwellAlarms.makeWay(context, meta.geofenceId))
                    DwellAlarms.arm(context, meta.geofenceId, confirmationSeconds(meta), nextDoor = true,
                        confirmation = true, sightingNanos = sampleNanos)
            }
        }

        /// Delay before a next-door confirmation. The dense arrival's own looks have already
        /// ended. Confirmation and its possible recheck must fit VisitLock's 150 s
        /// sample window: see TimingCouplingTest.
        internal fun confirmationSeconds(meta: MerchantMeta): Int =
            if (meta.dense) DENSE_CONFIRMATION_SECONDS else maxOf(meta.dwellSeconds, MIN_CONFIRMATION_SECONDS)

        /// A check's fix must be sampled after this: any uncertain EXIT; with [afterEnter], other
        /// than next door, the ENTER receipt; for a next-door confirmation, at least the
        /// independent interval after its first reading (VisitLock pairs the two), and on a
        /// next-door recheck, as long after the first look's own fix. One of an ordinary arrival's
        /// [DwellAttempt.looks] needs one newer than the last it measured and than any movement:
        /// the provider may still offer the fix of 10 s ago.
        internal fun minimumSampleNanos(attempt: DwellAttempt, afterEnter: Boolean): Long {
            fun after(sample: Long?) = if (sample == null || sample == 0L) 0L
                else sample + ArrivalPolicy.MIN_INDEPENDENT_INTERVAL_NANOS - 1
            val ownFirst = if (attempt.isNextDoor && attempt.isRecheck) attempt.initialElapsedNanos else null
            val entry = if (afterEnter && !attempt.isNextDoor) attempt.entryReceiptNanos else 0L
            val seen = if (attempt.looks > 0) maxOf(attempt.motionBoundaryNanos, attempt.initialElapsedNanos ?: 0L) else 0L
            return maxOf(attempt.lastUncertainExitNanos, entry, seen, after(attempt.sightingNanos), after(ownFirst))
        }

        /// Time a dense last look keeps for a fix to arrive once one can pair.
        private const val PAIR_FLOOR_MARGIN_MS = 2_000L

        /// The floor of a dense arrival's last look: [ArrivalPolicy.DENSE_MIN_PAIR_NANOS] after
        /// [first], when the look reaches that with [PAIR_FLOOR_MARGIN_MS] to spare. 0 when it
        /// doesn't, or when [first] is too rough to pair: then any fix after ENTER will do, since
        /// STILL can decide.
        internal fun densePairFloorNanos(first: FixObservation?, startNanos: Long): Long {
            if (first == null || first.accuracyM > ArrivalPolicy.MAX_STABLE_FIX_ACCURACY_M) return 0L
            val pairs = first.elapsedRealtimeNanos + ArrivalPolicy.DENSE_MIN_PAIR_NANOS
            return if (pairs <= startNanos + (ArrivalPolicy.FIX_BUDGET_MS - PAIR_FLOOR_MARGIN_MS) * 1_000_000L) pairs - 1 else 0L
        }

        // Receivers, fused callbacks, and alarm cancellation run on the main looper.
        private val activeAcquisitions = mutableMapOf<Pair<String, Long>, () -> Unit>()

        /// The first checks after an ENTER in a dense area (policy 15), not a next-door check.
        private fun isDenseArrival(meta: MerchantMeta, attempt: DwellAttempt): Boolean = meta.dense && !attempt.isNextDoor

        /// Delay before a recheck. Dense next-door checks recheck once after 30 s. Everything
        /// else rechecks after 10 s (sparse next door since 2026-12-21), an ordinary arrival's looks
        /// too, and a dense arrival's second recheck (policy 15) comes 15 s after that. A
        /// confirmation and its recheck must fit VisitLock's 150 s sample window: see TimingCouplingTest.
        internal fun recheckSeconds(meta: MerchantMeta, attempt: DwellAttempt): Int = when {
            meta.dense && attempt.isNextDoor -> DENSE_RECHECK_SECONDS
            meta.dense && attempt.isRecheck -> DENSE_SECOND_RECHECK_SECONDS
            else -> SPARSE_RECHECK_SECONDS
        }

        /// Every recheck delay an attempt on [meta] may still arm, but for an ordinary arrival's
        /// looks, which live on what is left; the attempt's deadline covers them all. Unknown
        /// metadata gets the longest budget any fence may arm.
        internal fun recheckBudgetSeconds(meta: MerchantMeta?, nextDoor: Boolean): Int = when {
            meta == null -> maxOf(DENSE_RECHECK_SECONDS, SPARSE_RECHECK_SECONDS + DENSE_SECOND_RECHECK_SECONDS)
            meta.dense && nextDoor -> DENSE_RECHECK_SECONDS
            nextDoor -> SPARSE_RECHECK_SECONDS
            meta.dense -> SPARSE_RECHECK_SECONDS + DENSE_SECOND_RECHECK_SECONDS
            else -> SPARSE_RECHECK_SECONDS
        }

        /// Whether the check now running may arm another recheck when it sees movement: any first
        /// check, a dense arrival's first recheck, and an ordinary arrival's as long as it [mayLookOn].
        internal fun mayRecheckAgain(meta: MerchantMeta, attempt: DwellAttempt, nowNanos: Long, arrived: Boolean): Boolean = when {
            attempt.phase == AttemptPhase.FETCHING_INITIAL -> true
            meta.dense -> attempt.phase == AttemptPhase.FETCHING_RECHECK && !attempt.isNextDoor
            else -> mayLookOn(meta, attempt, nowNanos, arrived)
        }

        private fun mayRecheckAgain(context: Context, meta: MerchantMeta, attempt: DwellAttempt): Boolean =
            SystemClock.elapsedRealtimeNanos().let { mayRecheckAgain(meta, attempt, it, Arrival.evidence(context).judge(it).arrived) }

        /// Whether an ordinary arrival gets one more look. "Not there yet" is not "not coming":
        /// Android sends no second ENTER while the phone stays in the area, so an attempt that
        /// ended because the car still moved missed the stop after it (2026-12-27, a drive-through).
        /// Only for a phone still on its way ([Arrival]) when the looks begin: a walk past shops gets
        /// none, a walk in from the car ends none. [MAX_LOOKS], inside the deadline the attempt
        /// always had; an EXIT or a fix out of reach ends it sooner.
        internal fun mayLookOn(meta: MerchantMeta, attempt: DwellAttempt, nowNanos: Long, arrived: Boolean): Boolean =
            !meta.dense && !attempt.isNextDoor && attempt.looks < MAX_LOOKS && (attempt.looks > 0 || !arrived) &&
                nowNanos + (SPARSE_RECHECK_SECONDS * 1_000L + ArrivalPolicy.FIX_BUDGET_MS) * 1_000_000L <= attempt.deadlineElapsedNanos

        private fun mayLookOn(context: Context, meta: MerchantMeta, attempt: DwellAttempt): Boolean =
            SystemClock.elapsedRealtimeNanos().let { mayLookOn(meta, attempt, it, Arrival.evidence(context).judge(it).arrived) }

        private const val DENSE_RECHECK_SECONDS = 30
        internal const val SPARSE_RECHECK_SECONDS = 10
        internal const val DENSE_SECOND_RECHECK_SECONDS = 15
        /// Every logged car that stopped in the area had done so 75 s after its second moving check.
        /// Battery Saver's 72 alarms an hour ([Looks]) still hold these for three overlapping areas.
        internal const val MAX_LOOKS = 8

        internal fun cancelAcquisition(geofenceId: String, token: Long) {
            activeAcquisitions.remove(geofenceId to token)?.invoke()
        }

        @Volatile
        var notificationPoster: NotificationPoster = DefaultNotificationPoster
    }
}
