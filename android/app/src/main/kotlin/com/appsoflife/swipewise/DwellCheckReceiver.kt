package com.appsoflife.swipewise

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.location.Location
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.google.android.gms.location.CurrentLocationRequest
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationToken
import com.google.android.gms.tasks.CancellationTokenSource

object DefaultLocationProvider {
    private class SharedFix(val task: com.google.android.gms.tasks.Task<Location>, val cancellation: CancellationTokenSource) {
        var consumers = 0
    }
    // Receivers and task listeners run on the main thread. Share only requests
    // with identical bounds; one fence EXIT must not cancel another's verifier.
    private val inFlight = mutableMapOf<Triple<Int, Long, Long>, SharedFix>()

    fun getCurrentLocation(
        context: Context,
        priority: Int,
        durationMillis: Long,
        maxUpdateAgeMillis: Long,
        cancellationToken: CancellationToken,
        onSuccess: (Location?) -> Unit,
        onFailure: (Exception) -> Unit,
    ) {
        val key = Triple(priority, durationMillis, maxUpdateAgeMillis)
        val shared = inFlight[key]?.takeUnless { it.task.isComplete || it.cancellation.token.isCancellationRequested } ?: run {
            val cancellation = CancellationTokenSource()
            val request = CurrentLocationRequest.Builder().setPriority(priority)
                .setDurationMillis(durationMillis).setMaxUpdateAgeMillis(maxUpdateAgeMillis).build()
            val task = FreshLocationAcquisition.requestCurrent(context, request, cancellation.token)
            SharedFix(task, cancellation).also { job ->
                inFlight[key] = job
                job.task.addOnCompleteListener { if (inFlight[key] === job) inFlight.remove(key) }
            }
        }
        shared.consumers++
        cancellationToken.onCanceledRequested {
            shared.consumers--
            if (shared.consumers == 0) {
                shared.cancellation.cancel()
                if (inFlight[key] === shared) inFlight.remove(key)
            }
        }
        shared.task.addOnSuccessListener { fix -> if (!cancellationToken.isCancellationRequested) onSuccess(fix) }
            .addOnFailureListener { e -> if (!cancellationToken.isCancellationRequested) onFailure(e) }
    }
}

interface NotificationPoster {
    fun postDwell(context: Context, meta: MerchantMeta, verifiedAtMillis: Long): Boolean
}

object DefaultNotificationPoster : NotificationPoster {
    override fun postDwell(context: Context, meta: MerchantMeta, verifiedAtMillis: Long): Boolean =
        NotificationHelper(context).postDwell(meta, verifiedAtMillis)
}

/// Fires when a dwell timer armed on fence ENTER survives its full delay
/// (no EXIT cancelled it). Fresh fixes refine the advice; unavailable/stale
/// fixes use uncertain fence advice unless driving. The live attempt, account
/// and geometry checks still apply on every path.
class DwellCheckReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        WalkinState.migrate(context)
        val geofenceId = DwellAlarms.geofenceIdFromIntent(intent) ?: return
        val token = DwellAlarms.tokenFromIntent(intent)
        DwellAlarms.invalidateIfStale(context, geofenceId)
        val attempt = DwellAlarms.validateAttempt(context, geofenceId, token)
        if (attempt == null) {
            WalkinLog.w(context, "dwell $geofenceId: invalid, overdue, or cancelled attempt (token=$token)")
            return
        }

        val intentIsRecheck = DwellAlarms.isRecheck(intent)
        val expectedPhase = if (intentIsRecheck) AttemptPhase.RECHECK_ARMED else AttemptPhase.ARMED
        if (attempt.phase != expectedPhase) {
            WalkinLog.w(
                context,
                "dwell $geofenceId: phase mismatch (attempt=${attempt.phase}, intentIsRecheck=$intentIsRecheck) token=$token",
            )
            return
        }

        val nowNanos = SystemClock.elapsedRealtimeNanos()
        if (nowNanos < attempt.scheduledDueElapsedNanos - EARLY_DELIVERY_TOLERANCE_NANOS) {
            WalkinLog.w(
                context,
                "dwell $geofenceId: premature delivery (now=$nowNanos < due=${attempt.scheduledDueElapsedNanos}) token=$token",
            )
            return
        }

        val nextPhase = if (intentIsRecheck) AttemptPhase.FETCHING_RECHECK else AttemptPhase.FETCHING_INITIAL
        val fetchingAttempt = DwellAlarms.updatePhase(context, geofenceId, token, nextPhase) ?: return
        ArrivalObserver.alarm(context, attempt, nowNanos)

        DwellAlarms.markFired(context, geofenceId)
        val meta = GeofenceMetadataStore(context).read(geofenceId)
        if (meta == null) {
            WalkinLog.w(context, "dwell $geofenceId: no_meta (fence set replaced mid-dwell)")
            DwellAlarms.cancel(context, geofenceId, token)
            ArrivalObserver.decided(context, attempt, DwellOutcome.NO_META)
            return
        }
        if (meta.lat == null || meta.lng == null || meta.radiusM == null ||
            ArrivalPolicy.isInvalidFence(FenceGeometry(meta.lat, meta.lng, meta.radiusM))) {
            WalkinLog.w(context, "dwell $geofenceId: missing or invalid geometry -> fail closed")
            done(context, attempt, meta, DwellOutcome.NO_META)
            DwellAlarms.cancel(context, geofenceId, token)
            return
        }

        val pending = goAsync()
        val cts = CancellationTokenSource()
        val handler = Handler(Looper.getMainLooper())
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
                    WalkinLog.w(context, "dwell $geofenceId: attempt invalidated or phase mismatch mid-flight (token=$token)")
                }
            } finally {
                activeAcquisitions.remove(geofenceId to token)
                cts.cancel()
                pending?.finish()
            }
        }

        val timeoutRunnable = Runnable {
            finishOnce { current ->
                ArrivalObserver.acquired(context, attempt, nowNanos, null, DiagnosticsReport.AcquisitionCompletion.TIMEOUT)
                verdictWithoutFix(context, meta, current, DwellOutcome.NO_FIX_TIMEOUT)
            }
        }
        handler.postDelayed(timeoutRunnable, ArrivalPolicy.FIX_BUDGET_MS)
        activeAcquisitions[geofenceId to token] = {
            handler.removeCallbacks(timeoutRunnable)
            finishOnce { }
        }

        try {
            val needsFreshHighAccuracy = intentIsRecheck || fetchingAttempt.isNextDoor || meta.dense || fetchingAttempt.quarantineNanos > 0
            if (needsFreshHighAccuracy) {
                handler.removeCallbacks(timeoutRunnable)
                FreshLocationAcquisition.acquire(context,
                    { DwellAlarms.validateAttempt(context, geofenceId, token)?.lastUncertainExitNanos ?: Long.MAX_VALUE },
                    {
                        val current = DwellAlarms.validateAttempt(context, geofenceId, token)
                        if (current != null && current.isNextDoor && !meta.dense && current.quarantineNanos == 0L)
                            ArrivalPolicy.MAX_IN_FENCE_FIX_AGE_NANOS else ArrivalPolicy.MAX_FIX_AGE_NANOS
                    },
                    cts.token,
                    accepts = { fix ->
                        val current = DwellAlarms.validateAttempt(context, geofenceId, token)
                        current != null && (!current.isNextDoor || fix.hasSpeed() && fix.speed > ArrivalPolicy.MOVING_SPEED_MPS ||
                            nextDoorCompatible(context, meta, fix))
                    }) { result ->
                    finishOnce { current ->
                        ArrivalObserver.acquired(context, attempt, nowNanos, result.fix, ArrivalObserver.completionOf(result))
                        if (result.end == AcquisitionEnd.SECURITY) {
                            verdictWithoutFix(context, meta, current, DwellOutcome.NO_FIX_SECURITY)
                        } else if (result.fix != null && result.accepted) {
                            verdictWithFix(context, meta, result.fix, current)
                        } else {
                            RecentMotionStore.observe(context, result.fix?.observation())
                            if (result.rejectedFix != null) {
                                // A usable next-door fix resolving to no registered store is a definite
                                // rejection, not a missing fix.
                                DwellAlarms.reject(context, geofenceId, token)
                                done(context, attempt, meta, DwellOutcome.NOT_AT_STORE)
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
                                if (!current.isRecheck) {
                                    val rearmed = DwellAlarms.armRecheck(context, geofenceId,
                                        recheckSeconds(meta, current),
                                        current, contradiction.first, motionRecheck = true)
                                    if (rearmed == null) DwellAlarms.cancel(context, geofenceId, token)
                                } else {
                                    DwellAlarms.cancel(context, geofenceId, token)
                                }
                                done(context, attempt, meta, contradiction.second)
                                return@finishOnce
                            }
                            val retainedOutcome = result.fix?.let {
                                when {
                                    !it.hasAccuracy() || it.accuracy > ArrivalPolicy.MAX_ACCURACY_M -> DwellOutcome.COARSE_RECHECK
                                    !ArrivalPolicy.isFresh(it.observation(), SystemClock.elapsedRealtimeNanos()) -> DwellOutcome.STALE_FIX
                                    else -> null
                                }
                            }
                            if (meta.dense && !current.isRecheck && retainedOutcome != null) {
                                // A coarse or stale measurement is not evidence of absence:
                                // one fresh recheck. Dense still never falls back afterwards.
                                quarantineRecheck(context, meta, current, retainedOutcome)
                                return@finishOnce
                            }
                            verdictWithoutFix(context, meta, current,
                                retainedOutcome ?: if (result.end == AcquisitionEnd.TIMEOUT) DwellOutcome.NO_FIX_TIMEOUT else DwellOutcome.NO_FIX_ERROR)
                        }
                    }
                }
                return
            }
            DefaultLocationProvider.getCurrentLocation(
                context = context,
                priority = Priority.PRIORITY_BALANCED_POWER_ACCURACY,
                durationMillis = ArrivalPolicy.FIX_BUDGET_MS,
                maxUpdateAgeMillis = ArrivalPolicy.MAX_FIX_AGE_MS,
                cancellationToken = cts.token,
                onSuccess = { fix ->
                    handler.removeCallbacks(timeoutRunnable)
                    finishOnce { current ->
                        ArrivalObserver.acquired(context, attempt, nowNanos, fix, if (fix == null)
                            DiagnosticsReport.AcquisitionCompletion.NULL else DiagnosticsReport.AcquisitionCompletion.CURRENT)
                        if (fix == null) {
                            verdictWithoutFix(context, meta, current, DwellOutcome.NO_FIX_NULL)
                        } else {
                            verdictWithFix(context, meta, fix, current)
                        }
                    }
                },
                onFailure = { error ->
                    handler.removeCallbacks(timeoutRunnable)
                    finishOnce { current ->
                        val status = (error as? com.google.android.gms.common.api.ApiException)?.statusCode
                        WalkinLog.w(context, "dwell location failed ${error.javaClass.simpleName} status=$status")
                        val outcome = if (error is SecurityException) DwellOutcome.NO_FIX_SECURITY else DwellOutcome.NO_FIX_ERROR
                        ArrivalObserver.acquired(context, attempt, nowNanos, null, if (error is SecurityException)
                            DiagnosticsReport.AcquisitionCompletion.SECURITY else DiagnosticsReport.AcquisitionCompletion.API_ERROR)
                        verdictWithoutFix(context, meta, current, outcome)
                    }
                },
            )
        } catch (_: SecurityException) {
            handler.removeCallbacks(timeoutRunnable)
            finishOnce { current ->
                ArrivalObserver.acquired(context, attempt, nowNanos, null, DiagnosticsReport.AcquisitionCompletion.SECURITY)
                verdictWithoutFix(context, meta, current, DwellOutcome.NO_FIX_SECURITY)
            }
        }
    }

    private fun verdictWithFix(
        context: Context,
        meta: MerchantMeta,
        fix: Location,
        attempt: DwellAttempt,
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
        if (attempt.lastUncertainExitNanos > 0L &&
            currentObs.elapsedRealtimeNanos <= attempt.lastUncertainExitNanos) {
            quarantineRecheck(context, meta, attempt, DwellOutcome.STALE_FIX)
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
                    done(context, attempt, meta, DwellOutcome.OUTSIDE_FENCE)
                } else {
                    quarantineRecheck(context, meta, attempt, DwellOutcome.NO_FIX_NULL)
                }
                return
            }
            DwellAlarms.updateEvidence(context, attempt) { current ->
                if (currentObs.elapsedRealtimeNanos > current.quarantineNanos)
                    current.copy(quarantineNanos = 0L, supportingObservation = currentObs)
                else current
            }
        }
        val priorObs = if (attempt.initialLat != null && attempt.initialLng != null &&
            attempt.initialAccuracyM != null && attempt.initialElapsedNanos != null
        ) {
            FixObservation(
                lat = attempt.initialLat,
                lng = attempt.initialLng,
                accuracyM = attempt.initialAccuracyM,
                elapsedRealtimeNanos = attempt.initialElapsedNanos,
                hasAccuracy = true,
            )
        } else {
            null
        }

        val fence = FenceGeometry(meta.lat!!, meta.lng!!, meta.radiusM!!)
        val activity = ActivityState.getObservation(context, nowElapsedNanos)

        val live = DwellAlarms.validateAttempt(context, meta.geofenceId, attempt.token) ?: return
        val motion = RecentMotionStore.boundary(context, live)
        if (motion > 0L) {
            val stable = priorObs != null && priorObs.elapsedRealtimeNanos > motion &&
                ArrivalPolicy.independentlyStable(priorObs, currentObs) &&
                ArrivalEvidence.compatible(context, meta, priorObs) &&
                ArrivalEvidence.compatible(context, meta, currentObs)
            val orderedStop = ActivityState.orderedStopAfter(context, motion, currentObs, nowElapsedNanos) &&
                ArrivalEvidence.compatible(context, meta, currentObs)
            if (!stable && !orderedStop) {
                val rearmed = DwellAlarms.armRecheck(context, meta.geofenceId,
                    recheckSeconds(meta, live),
                    live, currentObs.takeIf { it.elapsedRealtimeNanos > motion }, nowElapsedNanos)
                if (rearmed == null) {
                    DwellAlarms.reject(context, meta.geofenceId, attempt.token)
                }
                done(context, attempt, meta, DwellOutcome.MOVING_RECHECK)
                return
            }
            DwellAlarms.updateEvidence(context, live) {
                it.copy(motionBoundaryNanos = 0L, stopProvenThroughNanos = motion, motionRecheck = false)
            }
        }

        val decision = ArrivalPolicy.evaluate(
            currentFix = currentObs,
            priorFix = priorObs,
            fence = fence,
            activity = activity,
            isRecheck = attempt.isRecheck,
            isNextDoor = attempt.isNextDoor,
            nowElapsedNanos = nowElapsedNanos,
            dense = meta.dense,
        )

        QualificationObserver.emit(QualificationObserver.Event(QualificationObserver.Stage.DECISION,
            attempt.geofenceId, attempt.token, decision.verdict, decision.outcome))
        val measured = DwellFix(decision.distanceM, fix.accuracy, decision.allowedM)
        WalkinLog.w(
            context,
            "dwell decision $decision dense=${meta.dense} recheck=${attempt.isRecheck} " +
                "speed=${currentObs.speedMps} ${ActivityState.diagnostic(context, nowElapsedNanos)}",
        )

        when (decision.verdict) {
            ArrivalVerdict.FALLBACK -> fallbackAdvice(context, attempt, decision.outcome)
            ArrivalVerdict.RECHECK -> {
                val rearmed = DwellAlarms.armRecheck(
                    context = context,
                    geofenceId = meta.geofenceId,
                    dwellSeconds = recheckSeconds(meta, attempt),
                    attempt = attempt,
                    priorObservation = currentObs,
                    nowElapsedNanos = nowElapsedNanos,
                    motionRecheck = decision.motionRecheck,
                )
                if (rearmed != null) {
                    done(context, attempt, meta, decision.outcome, measured)
                } else {
                    DwellAlarms.reject(context, meta.geofenceId, attempt.token)
                    ArrivalObserver.decided(context, attempt, decision.outcome)
                }
            }
            ArrivalVerdict.REJECT -> {
                if (decision.outcome == DwellOutcome.STALE_FIX || decision.outcome == DwellOutcome.INVALID_FIX)
                    DwellAlarms.cancel(context, meta.geofenceId, attempt.token)
                else DwellAlarms.reject(context, meta.geofenceId, attempt.token)
                done(context, attempt, meta, decision.outcome, measured)
            }
            ArrivalVerdict.VERIFIED -> {
                val resolved = resolveAtFix(context, meta, fix, decision.allowedM.toDouble())
                if (resolved == null) {
                    DwellAlarms.reject(context, meta.geofenceId, attempt.token)
                    done(context, attempt, meta, DwellOutcome.NOT_AT_STORE, measured)
                    return
                }
                val (found, byFix) = resolved
                if (DwellAlarms.validateAttempt(context, meta.geofenceId, attempt.token) == null) {
                    return
                }
                VisitLock.observeDeparture(context, fix)
                maybePost(context, found, measured, fix.latitude, fix.longitude, byFix, attempt, fix.elapsedRealtimeNanos, currentObs)
            }
        }
    }

    private fun resolveAtFix(
        context: Context,
        meta: MerchantMeta,
        fix: Location,
        reach: Double,
    ): Pair<MerchantMeta, Boolean>? {
        if (!fix.hasAccuracy() || fix.accuracy > StoreResolver.MAX_ACCURACY_M) {
            WalkinLog.w(context, "dwell ${meta.geofenceId}: fix acc=${fix.accuracy.toInt()} too coarse -> fail closed")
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
                WalkinLog.w(context, "dwell ${meta.geofenceId}: no candidates within reach -> fail closed")
                return null
            }
            return meta.copy(options = StoreResolver.capped(meta.options, fix.latitude, fix.longitude)) to false
        }
        val picked = StoreResolver.resolveAtStore(candidates, fix.accuracy.toDouble())
        if (picked.isNullOrEmpty()) {
            WalkinLog.w(context, "dwell ${meta.geofenceId}: resolution returned empty -> fail closed")
            return null
        }
        val ownerFenceId = allMetas.firstOrNull { m ->
            m.options.any { it.merchantId == picked.first().merchantId }
        }?.geofenceId ?: meta.geofenceId
        return meta.copy(geofenceId = ownerFenceId, options = picked) to true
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
    ) {
        WalkinLog.w(context, "dwell no fix $outcome ${ActivityState.diagnostic(context)}")
        if (attempt.confirmation && outcome != DwellOutcome.NO_FIX_SECURITY) {
            quarantineRecheck(context, meta, attempt, outcome)
            return
        }
        if (outcome == DwellOutcome.NO_FIX_SECURITY) {
            DwellAlarms.cancel(context, meta.geofenceId, attempt.token)
            done(context, attempt, meta, outcome)
        } else if (attempt.quarantineNanos > 0L) {
            quarantineRecheck(context, meta, attempt, outcome)
        } else {
            fallbackAdvice(context, attempt, outcome)
        }
    }

    private fun quarantineRecheck(context: Context, meta: MerchantMeta, attempt: DwellAttempt, outcome: DwellOutcome) {
        val rearmed = DwellAlarms.armRecheck(context, meta.geofenceId,
            recheckSeconds(meta, attempt), attempt, null)
        if (rearmed == null) {
            DwellAlarms.cancel(context, meta.geofenceId, attempt.token)
        }
        done(context, attempt, meta, outcome)
    }

    private fun fallbackAdvice(context: Context, attempt: DwellAttempt, reason: DwellOutcome) {
        val current = DwellAlarms.validateAttempt(context, attempt.geofenceId, attempt.token) ?: return
        val meta = GeofenceMetadataStore(context).read(attempt.geofenceId) ?: return
        val now = SystemClock.elapsedRealtimeNanos()
        val support = current.supportingObservation
        if (current.quarantineNanos > 0L || current.motionRecheck ||
            RecentMotionStore.boundary(context, current) > 0L || support == null ||
            now - support.elapsedRealtimeNanos !in 0..ArrivalPolicy.MAX_FALLBACK_SUPPORT_AGE_NANOS ||
            !ArrivalEvidence.compatible(context, meta, support, ArrivalPolicy.MAX_APPROXIMATE_SUPPORT_ACCURACY_M)) {
            DwellAlarms.cancel(context, attempt.geofenceId, attempt.token)
            done(context, attempt, meta, reason)
            return
        }
        if (meta.dense) {
            DwellAlarms.cancel(context, meta.geofenceId, attempt.token)
            done(context, attempt, meta, reason)
            return
        }
        if (attempt.isNextDoor) {
            DwellAlarms.cancel(context, attempt.geofenceId, attempt.token)
            done(context, attempt, meta, reason)
            return
        }
        val granted = android.content.pm.PackageManager.PERMISSION_GRANTED
        if (androidx.core.content.ContextCompat.checkSelfPermission(context, "android.permission.ACCESS_COARSE_LOCATION") != granted &&
            androidx.core.content.ContextCompat.checkSelfPermission(context, "android.permission.ACCESS_FINE_LOCATION") != granted) {
            DwellAlarms.cancel(context, attempt.geofenceId, attempt.token)
            done(context, attempt, meta, DwellOutcome.NO_FIX_SECURITY)
            return
        }
        if (ActivityState.isLikelyDriving(context)) {
            DwellAlarms.cancel(context, attempt.geofenceId, attempt.token)
            done(context, attempt, meta, DwellOutcome.MOVING_RECHECK)
            return
        }
        val event = when (reason) {
            DwellOutcome.STALE_FIX -> ArrivalDiagnostics.Event.FALLBACK_STALE
            DwellOutcome.COARSE_RECHECK -> ArrivalDiagnostics.Event.FALLBACK_COARSE
            else -> ArrivalDiagnostics.Event.FALLBACK_NO_FIX
        }
        ArrivalDiagnostics.record(context, event)
        ArrivalObserver.fallback(context, attempt)
        WalkinLog.w(context, "dwell ${attempt.geofenceId}: uncertain fence advice after ${reason.wire}")
        val options = if (meta.lat != null && meta.lng != null && meta.radiusM != null) {
            val metaBrands = meta.options.mapNotNull { it.brandId }.filter { it.isNotBlank() }.toSet()
            val reach = meta.radiusM + StoreResolver.AT_STORE_M
            val sameBrandMainStores = GeofenceMetadataStore(context).readAll()
                .flatMap { it.options }
                .filter { o ->
                    o.mainStore && o.brandId != null && o.brandId in metaBrands &&
                        o.lat != null && o.lng != null &&
                        distanceM(meta.lat, meta.lng, o.lat, o.lng) <= reach
                }
            val folded = meta.options.map { opt ->
                StoreResolver.foldSameAdvice(listOf(opt) + sameBrandMainStores).first()
            }.distinctBy { it.merchantId }
            StoreResolver.capped(folded, meta.lat, meta.lng)
        } else {
            StoreResolver.capped(meta.options, meta.lat, meta.lng)
        }
        maybePost(context, meta.copy(options = options, approximate = true), attempt = attempt,
            sampleNanos = SystemClock.elapsedRealtimeNanos())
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
    ) {
        val currentAttempt = DwellAlarms.validateAttempt(context, attempt.geofenceId, attempt.token)
        if (currentAttempt == null) {
            WalkinLog.w(context, "dwell ${attempt.geofenceId}: attempt invalidated before post")
            return
        }
        if (currentAttempt.quarantineNanos > 0L ||
            RecentMotionStore.boundary(context, currentAttempt) > 0L ||
            (metaIsApproximate(found) && currentAttempt.motionRecheck)) {
            DwellAlarms.cancel(context, attempt.geofenceId, attempt.token)
            done(context, attempt, found, DwellOutcome.MOVING_RECHECK, fix)
            return
        }

        val muted = MutedStore(context)
        fun isOptionMuted(o: MerchantOption) = o.muted || muted.isMuted(o.merchantId)
        if (found.options.isEmpty() || isOptionMuted(found.primary) || found.options.all(::isOptionMuted)) {
            DwellAlarms.reject(context, attempt.geofenceId, attempt.token)
            QualificationObserver.emit(QualificationObserver.Event(QualificationObserver.Stage.OUTCOME,
                attempt.geofenceId, attempt.token, outcome = DwellOutcome.MUTED))
            done(context, attempt, found, DwellOutcome.MUTED, fix)
            return
        }
        val unmutedOptions = found.options.filterNot(::isOptionMuted)
        val (ordered, usualFirst) = StoreResolver.preferPicked(
            unmutedOptions,
            PickStore(context).picks(unmutedOptions.map { it.merchantId }),
        )
        val meta = found.copy(options = ordered, usualFirst = usualFirst)
        val cooldown = CooldownStore(context)
        val now = System.currentTimeMillis()
        val primary = meta.primary
        val visitLat = atLat ?: meta.lat
        val visitLng = atLng ?: meta.lng
        val lastVisit = VisitLock.read(context)
        val resolved = if (byFix) meta.options else null
        val candidate = lastVisit?.let { VisitLock.nextDoorCandidate(it, resolved) }
        if (attempt.confirmation && attempt.confirmationCandidateId != null &&
            (lastVisit == null || lastVisit.createdAtMillis != attempt.confirmationAnchorCreatedAtMillis ||
                lastVisit.merchantIds != attempt.confirmationAnchorMerchantIds ||
                lastVisit.nextDoorCandidateId != attempt.confirmationCandidateId ||
                lastVisit.candidateSampleNanos != attempt.confirmationCandidateSampleNanos ||
                candidate != attempt.confirmationCandidateId)) {
            DwellAlarms.reject(context, attempt.geofenceId, attempt.token)
            done(context, attempt, meta, DwellOutcome.SAME_VISIT, fix)
            return
        }
        if (VisitLock.holdsSpentCandidates(lastVisit, now) && candidate != null &&
            (candidate in lastVisit.consumedCandidates || lastVisit.consumedCandidates.size >= VisitLock.MAX_CONSUMED_CANDIDATES)) {
            DwellAlarms.reject(context, attempt.geofenceId, attempt.token)
            done(context, attempt, meta, DwellOutcome.SAME_VISIT, fix)
            return
        }
        val candidateInVisit = lastVisit != null && visitLat != null && visitLng != null &&
            (VisitLock.isActive(lastVisit, now, visitLat, visitLng) ||
                (VisitLock.holdsSpentCandidates(lastVisit, now) &&
                    distanceM(lastVisit.lat, lastVisit.lng, visitLat, visitLng) < VisitLock.RADIUS_M)) && candidate != null
        if (candidateInVisit && lastVisit != null && candidate != null) {
            if (observation != null && lastVisit.anchorObservation != null &&
                observation.elapsedRealtimeNanos <= lastVisit.anchorObservation.elapsedRealtimeNanos) {
                DwellAlarms.cancel(context, attempt.geofenceId, attempt.token)
                done(context, attempt, meta, DwellOutcome.SAME_VISIT, fix)
                return
            }
            if (lastVisit.nextDoorCandidateId != null && candidate != lastVisit.nextDoorCandidateId) {
                DwellAlarms.reject(context, attempt.geofenceId, attempt.token)
                done(context, attempt, meta, DwellOutcome.SAME_VISIT, fix)
                return
            }
            val first = lastVisit.candidateObservation
            val motion = RecentMotionStore.latest(context)
            val stable = candidate == lastVisit.nextDoorCandidateId &&
                candidate !in lastVisit.consumedCandidates && observation != null &&
                ArrivalPolicy.independentlyStable(first, observation) &&
                (motion == 0L || first != null && motion < first.elapsedRealtimeNanos)
            if (!stable && (candidate == lastVisit.nextDoorCandidateId || candidate in lastVisit.consumedCandidates ||
                    lastVisit.consumedCandidates.size >= VisitLock.MAX_CONSUMED_CANDIDATES)) {
                val interval = sampleNanos - lastVisit.candidateSampleNanos
                if (attempt.confirmation && !attempt.isRecheck && candidate !in lastVisit.consumedCandidates &&
                    lastVisit.candidateObservation != null &&
                    interval in 0..ArrivalPolicy.MAX_BASELINE_INTERVAL_NANOS) {
                    val rearmed = DwellAlarms.armRecheck(context, attempt.geofenceId,
                        recheckSeconds(meta, currentAttempt), currentAttempt, observation)
                    if (rearmed != null) {
                        done(context, attempt, meta, DwellOutcome.SAME_VISIT, fix)
                        return
                    }
                }
                DwellAlarms.reject(context, attempt.geofenceId, attempt.token)
                done(context, attempt, meta, DwellOutcome.SAME_VISIT, fix)
                return
            }
        }

        // An uncertain neighbour isn't evidence of a new visit. Retain the
        // confirmed anchor even if a raw EXIT shortened its normal lock.
        if (meta.approximate && lastVisit != null && lastVisit.confirmed && !lastVisit.departed &&
            now - lastVisit.atMillis in 0 until (VisitLock.WINDOW_MS + VisitLock.LINGER_MS) &&
            visitLat != null && visitLng != null &&
            distanceM(lastVisit.lat, lastVisit.lng, visitLat, visitLng) < VisitLock.RADIUS_M
        ) {
            DwellAlarms.cancel(context, attempt.geofenceId, attempt.token)
            done(context, attempt, meta, DwellOutcome.SAME_VISIT, fix)
            return
        }

        if (visitLat != null && visitLng != null &&
            VisitLock.isSameVisit(lastVisit, visitLat, visitLng, now, resolved, sampleNanos)
        ) {
            val refreshed = VisitLock.refresh(lastVisit!!, now, resolved, meta.geofenceId, sampleNanos,
                visitLat, visitLng, observation, RecentMotionStore.latest(context))
            VisitLock.write(context, refreshed)
            DwellAlarms.reject(context, attempt.geofenceId, attempt.token)
            if (refreshed.nextDoorCandidateId != null &&
                refreshed.nextDoorCandidateId !in refreshed.consumedCandidates &&
                !attempt.confirmation &&
                !DwellAlarms.isArmed(context, meta.geofenceId)) {
                DwellAlarms.arm(context, meta.geofenceId, confirmationSeconds(meta), nextDoor = true, confirmation = true)
            }
            done(context, attempt, meta, DwellOutcome.SAME_VISIT, fix)
            return
        }
        val lastMerchant = cooldown.lastMerchantNotified(primary.merchantId)
        if (lastMerchant != null && now - lastMerchant < MERCHANT_COOLDOWN_MS) {
            DwellAlarms.reject(context, attempt.geofenceId, attempt.token)
            done(context, attempt, meta, DwellOutcome.MERCHANT_COOLDOWN, fix)
            return
        }
        val verifiedAt = if (meta.approximate) now else
            now - ((SystemClock.elapsedRealtimeNanos() - sampleNanos).coerceAtLeast(0L) / 1_000_000L)
        val posted = notificationPoster.postDwell(context, meta, verifiedAt)
        ArrivalObserver.submitted(context, attempt, posted)
        if (!posted) {
            DwellAlarms.cancel(context, attempt.geofenceId, attempt.token)
            done(context, attempt, meta, DwellOutcome.NOTIFICATIONS_OFF, fix)
            return
        }
        if (visitLat != null && visitLng != null) {
            val notifiedOptions = meta.options
            VisitLock.write(
                context,
                VisitLock.Visit(
                    visitLat,
                    visitLng,
                    now,
                    meta.geofenceId,
                    notifiedOptions.map { it.merchantId },
                    notifiedOptions.map { VisitLock.adviceOf(it) },
                    confirmed = true,
                    brandIds = notifiedOptions.mapNotNull { it.brandId },
                    anchorObservation = observation,
                ),
            )
        }
        cooldown.markNotified(primary, now)
        DwellAlarms.cancel(context, attempt.geofenceId, attempt.token)
        QualificationObserver.emit(QualificationObserver.Event(QualificationObserver.Stage.OUTCOME,
            attempt.geofenceId, attempt.token,
            outcome = if (meta.approximate) DwellOutcome.POSTED_APPROXIMATE else DwellOutcome.POSTED))
        done(context, attempt, meta, if (meta.approximate) DwellOutcome.POSTED_APPROXIMATE else DwellOutcome.POSTED, fix)
    }

    private fun metaIsApproximate(meta: MerchantMeta) = meta.approximate

    private fun done(context: Context, attempt: DwellAttempt, meta: MerchantMeta, outcome: DwellOutcome, fix: DwellFix? = null) {
        ArrivalObserver.decided(context, attempt, outcome)
        ArrivalDiagnostics.outcome(context, outcome)
        WalkinLog.w(
            context,
            "dwell ${meta.geofenceId}: ${outcome.wire} " +
                meta.options.joinToString("|") { it.name } +
                (fix?.let { " dist=${it.distanceM.toInt()}m acc=${it.accuracyM.toInt()}m" } ?: ""),
        )
    }

    companion object {
        /// Alarms may be delivered this much before their due time.
        private const val EARLY_DELIVERY_TOLERANCE_NANOS = 1_000_000_000L
        private const val DENSE_CONFIRMATION_SECONDS = 30
        private const val MIN_CONFIRMATION_SECONDS = 15

        /// Delay before a next-door confirmation. The dense arrival wait has already
        /// elapsed. Confirmation and its possible recheck must fit VisitLock's 150 s
        /// sample window: see TimingCouplingTest.
        internal fun confirmationSeconds(meta: MerchantMeta): Int =
            if (meta.dense) DENSE_CONFIRMATION_SECONDS else maxOf(meta.dwellSeconds, MIN_CONFIRMATION_SECONDS)
        private const val MERCHANT_COOLDOWN_MS = 6L * 60L * 60L * 1000L
        // Receivers, fused callbacks, and alarm cancellation run on the main looper.
        private val activeAcquisitions = mutableMapOf<Pair<String, Long>, () -> Unit>()

        /// Delay before a recheck. Dense and next-door checks use a short fixed
        /// delay so a confirmation and its recheck fit VisitLock's 150 s sample
        /// window; others wait the fence dwell. DwellAlarms applies its 30 s floor.
        internal fun recheckSeconds(meta: MerchantMeta, attempt: DwellAttempt): Int =
            if (meta.dense || attempt.isNextDoor) SHORT_RECHECK_SECONDS else meta.dwellSeconds

        private const val SHORT_RECHECK_SECONDS = 60

        internal fun cancelAcquisition(geofenceId: String, token: Long) {
            activeAcquisitions.remove(geofenceId to token)?.invoke()
        }

        @Volatile
        var notificationPoster: NotificationPoster = DefaultNotificationPoster
    }
}
