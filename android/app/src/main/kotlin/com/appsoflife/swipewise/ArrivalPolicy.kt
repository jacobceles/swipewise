package com.appsoflife.swipewise

import com.google.android.gms.location.ActivityTransition
import com.google.android.gms.location.DetectedActivity

data class FixObservation(
    val lat: Double,
    val lng: Double,
    val accuracyM: Float,
    val elapsedRealtimeNanos: Long,
    val speedMps: Float? = null,
    val hasAccuracy: Boolean = true,
)

data class FenceGeometry(
    val lat: Double,
    val lng: Double,
    val radiusM: Float,
)

data class ActivityObservation(
    val type: Int,
    val transitionType: Int,
    val elapsedRealtimeNanos: Long,
)

enum class ArrivalVerdict {
    VERIFIED,
    FALLBACK,
    RECHECK,
    REJECT,
}

data class ArrivalDecision(
    val verdict: ArrivalVerdict,
    val outcome: DwellOutcome,
    val distanceM: Float,
    val allowedM: Float,
    val reason: String,
    /// The recheck is owed to motion evidence; the receiver records a motion boundary.
    val motionRecheck: Boolean = false,
)

object ArrivalPolicy {
    const val MAX_ACCURACY_M = 50.0f
    /// Approximate ("location uncertain") advice only. Nov 2026 field logs: real
    /// stops entered at 55–56 m; wrong-place coarse entries were 91–100 m. Pilot
    /// value; every location-confirmed path keeps [MAX_ACCURACY_M].
    const val MAX_APPROXIMATE_SUPPORT_ACCURACY_M = 75.0f
    const val MAX_STABLE_FIX_ACCURACY_M = 25.0f
    const val MAX_COMBINED_STABILITY_UNCERTAINTY_M = 40.0f
    const val MAX_STATIONARY_UNCERTAINTY_RATE_MPS = 0.6f // Heuristic (disp + acc1 + acc2)/dt <= 0.6 m/s
    const val MAX_FIX_AGE_MS = 15_000L
    const val MAX_FIX_AGE_NANOS = MAX_FIX_AGE_MS * 1_000_000L // 15 seconds
    const val MAX_IN_FENCE_FIX_AGE_NANOS = 120_000L * 1_000_000L // 120 seconds for stationary coalesced in-fence fix
    /// Oldest ENTER support that still permits uncertain fence advice. Coupled to
    /// the default dwell: see TimingCouplingTest.
    const val MAX_FALLBACK_SUPPORT_AGE_NANOS = 120_000L * 1_000_000L
    /// Budget of one location acquisition (first check's request and fresh high-accuracy job).
    const val FIX_BUDGET_MS = 8_000L
    /// Minimum dwell on dense fences, applied only by native registration. Coupled
    /// to [MAX_BASELINE_INTERVAL_NANOS]: see TimingCouplingTest.
    const val DENSE_MIN_DWELL_SECONDS = 150
    const val FUTURE_SLACK_NANOS = 1_000L * 1_000_000L // 1 second
    const val SLACK_M = 50.0f
    const val MOVING_SPEED_MPS = 2.0f // Restore the working baseline's brisk-walk cutoff.
    const val STATIONARY_SPEED_CEILING_MPS = 0.5f
    const val MAX_STABLE_DISPLACEMENT_M = 20.0
    const val MAX_STABLE_IMPLIED_SPEED_MPS = 0.4f
    const val MIN_INDEPENDENT_INTERVAL_NANOS = 10_000L * 1_000_000L // 10 seconds
    const val MAX_BASELINE_INTERVAL_NANOS = 150_000L * 1_000_000L // 150 seconds baseline ceiling
    const val AR_MOTION_WINDOW_NANOS = 30L * 60L * 1_000_000_000L // Walking transition may lag a stop.
    const val AR_WALK_WINDOW_NANOS = 2L * 60L * 1_000_000_000L // 2 minutes
    const val AR_DRIVE_LONG_WINDOW_NANOS = 2L * 3600L * 1_000_000_000L // 2 hours

    fun isInvalidFix(fix: FixObservation): Boolean =
        fix.lat.isNaN() || fix.lng.isNaN() || !fix.lat.isFinite() || !fix.lng.isFinite() ||
            fix.lat < -90.0 || fix.lat > 90.0 || fix.lng < -180.0 || fix.lng > 180.0 ||
            !fix.hasAccuracy || fix.accuracyM.isNaN() || fix.accuracyM <= 0f || !fix.accuracyM.isFinite() ||
            (fix.speedMps != null && (fix.speedMps.isNaN() || fix.speedMps < 0f || !fix.speedMps.isFinite())) ||
            fix.elapsedRealtimeNanos <= 0L

    fun isFresh(fix: FixObservation, nowElapsedNanos: Long): Boolean =
        !isInvalidFix(fix) && fix.accuracyM <= MAX_ACCURACY_M &&
            nowElapsedNanos - fix.elapsedRealtimeNanos in 0..MAX_FIX_AGE_NANOS

    fun independentlyStable(prior: FixObservation?, current: FixObservation): Boolean {
        if (prior == null || isInvalidFix(prior) || isInvalidFix(current)) return false
        val interval = current.elapsedRealtimeNanos - prior.elapsedRealtimeNanos
        if (interval !in MIN_INDEPENDENT_INTERVAL_NANOS..MAX_BASELINE_INTERVAL_NANOS) return false
        val seconds = interval / 1_000_000_000.0
        val displacement = distanceM(prior.lat, prior.lng, current.lat, current.lng)
        return prior.accuracyM <= MAX_STABLE_FIX_ACCURACY_M &&
            current.accuracyM <= MAX_STABLE_FIX_ACCURACY_M &&
            prior.accuracyM + current.accuracyM <= MAX_COMBINED_STABILITY_UNCERTAINTY_M &&
            displacement <= MAX_STABLE_DISPLACEMENT_M &&
            displacement / seconds <= MAX_STABLE_IMPLIED_SPEED_MPS &&
            (displacement + prior.accuracyM + current.accuracyM) / seconds <= MAX_STATIONARY_UNCERTAINTY_RATE_MPS &&
            (current.speedMps == null || current.speedMps <= STATIONARY_SPEED_CEILING_MPS)
    }

    fun reliableExit(fix: FixObservation?, fence: FenceGeometry, nowElapsedNanos: Long): Boolean =
        fix != null && !isInvalidFence(fence) && isFresh(fix, nowElapsedNanos) &&
            distanceM(fix.lat, fix.lng, fence.lat, fence.lng) - fix.accuracyM > fence.radiusM

    fun isInvalidFence(fence: FenceGeometry): Boolean =
        fence.lat.isNaN() || fence.lng.isNaN() || !fence.lat.isFinite() || !fence.lng.isFinite() ||
            fence.lat < -90.0 || fence.lat > 90.0 || fence.lng < -180.0 || fence.lng > 180.0 ||
            fence.radiusM.isNaN() || !fence.radiusM.isFinite() || fence.radiusM <= 0f

    private fun decision(
        verdict: ArrivalVerdict,
        outcome: DwellOutcome,
        reason: String,
        dist: Float = 0f,
        allowed: Float = 0f,
        motionRecheck: Boolean = false,
    ) = ArrivalDecision(verdict, outcome, dist, allowed, reason, motionRecheck)

    fun evaluate(
        currentFix: FixObservation,
        priorFix: FixObservation?,
        fence: FenceGeometry?,
        activity: ActivityObservation?,
        isRecheck: Boolean,
        isNextDoor: Boolean = false,
        nowElapsedNanos: Long,
        dense: Boolean = false,
        entryReceiptNanos: Long = 0L,
    ): ArrivalDecision {
        if (fence == null || isInvalidFence(fence)) {
            return decision(ArrivalVerdict.REJECT, DwellOutcome.NO_META, "missing_or_invalid_fence_geometry")
        }

        if (isInvalidFix(currentFix)) {
            return decision(ArrivalVerdict.REJECT, DwellOutcome.INVALID_FIX, "invalid_current_fix")
        }

        val distance = distanceM(currentFix.lat, currentFix.lng, fence.lat, fence.lng).toFloat()
        val allowed = fence.radiusM + currentFix.accuracyM + SLACK_M
        val maxReach = if (isNextDoor) maxOf(allowed, VisitLock.RADIUS_M.toFloat() + currentFix.accuracyM) else allowed

        val ageNanos = nowElapsedNanos - currentFix.elapsedRealtimeNanos
        if (ageNanos < 0L) {
            return decision(ArrivalVerdict.REJECT, DwellOutcome.STALE_FIX, "future_fix")
        }
        if (distance > maxReach) {
            return decision(ArrivalVerdict.REJECT, DwellOutcome.OUTSIDE_FENCE, "outside_fence", distance, maxReach)
        }
        if (currentFix.speedMps != null && currentFix.speedMps > MOVING_SPEED_MPS && ageNanos > MAX_FIX_AGE_NANOS) {
            return decision(ArrivalVerdict.REJECT, DwellOutcome.MOVING_RECHECK, "stale_moving_fix", distance, maxReach)
        }
        // Sparse fences evaluate an in-reach fix up to MAX_IN_FENCE_FIX_AGE_NANOS old as if
        // fresh: the provider can return the 30-60 s old entry fix while the user is
        // stationary in the store. Dense fences, anything older, and (except next-door
        // checks) a fix from before the attempt's ENTER take the stale path: a precise
        // alert needs a sample taken after the user was seen entering. With the 15 s sparse
        // wait the ENTER fix can be at most 15 s old, so its age alone proves nothing.
        val predatesEntry = !isNextDoor && currentFix.elapsedRealtimeNanos <= entryReceiptNanos
        if (predatesEntry || ageNanos > MAX_FIX_AGE_NANOS && (dense || ageNanos > MAX_IN_FENCE_FIX_AGE_NANOS)) {
            val driving = activity != null && activity.type == DetectedActivity.IN_VEHICLE &&
                activity.transitionType == ActivityTransition.ACTIVITY_TRANSITION_ENTER &&
                nowElapsedNanos - activity.elapsedRealtimeNanos in 0 until AR_DRIVE_LONG_WINDOW_NANOS
            return if (driving || isNextDoor || dense) {
                decision(
                    if (dense && !isRecheck && !driving) ArrivalVerdict.RECHECK else ArrivalVerdict.REJECT,
                    if (driving) DwellOutcome.MOVING_RECHECK else DwellOutcome.STALE_FIX,
                    if (driving) "stale_fix_while_driving" else if (dense) "stale_fix_dense" else "stale_fix_next_door",
                    distance,
                    maxReach,
                )
            } else {
                decision(
                    ArrivalVerdict.FALLBACK,
                    DwellOutcome.STALE_FIX,
                    "fence_advice_stale_fix_${ageNanos / 1_000_000}ms",
                    distance,
                    maxReach,
                )
            }
        }

        val hasDefiniteHighSpeed = currentFix.speedMps != null && currentFix.speedMps > MOVING_SPEED_MPS
        val isFreshWalking = activity != null &&
            activity.type == DetectedActivity.WALKING &&
            activity.transitionType == ActivityTransition.ACTIVITY_TRANSITION_ENTER &&
            (nowElapsedNanos - activity.elapsedRealtimeNanos) < AR_WALK_WINDOW_NANOS
        val isFreshDriving = activity != null &&
            activity.type == DetectedActivity.IN_VEHICLE &&
            activity.transitionType == ActivityTransition.ACTIVITY_TRANSITION_ENTER &&
            (nowElapsedNanos - activity.elapsedRealtimeNanos) < AR_MOTION_WINDOW_NANOS

        var hasDisplacementMotion = false
        val isIndependentlyStable = independentlyStable(priorFix, currentFix)

        if (priorFix != null && !isInvalidFix(priorFix) && priorFix.elapsedRealtimeNanos != currentFix.elapsedRealtimeNanos) {
            val dtNanos = currentFix.elapsedRealtimeNanos - priorFix.elapsedRealtimeNanos
            if (dtNanos >= MIN_INDEPENDENT_INTERVAL_NANOS) {
                val dtSec = dtNanos / 1_000_000_000.0
                val disp = distanceM(priorFix.lat, priorFix.lng, currentFix.lat, currentFix.lng)
                val impliedSpeed = disp / dtSec

                if (impliedSpeed > MOVING_SPEED_MPS) {
                    hasDisplacementMotion = true
                }
            }
        }

        val hasDefiniteMotion = hasDefiniteHighSpeed || isFreshDriving || hasDisplacementMotion

        if (dense) {
            // Dense streets take minutes to cross. Neither a surviving timer nor
            // the same cached entry fix proves the user stopped at a business.
            // Vehicle EXIT is deliberately not an exemption (trains do that too).
            val still = activity != null && activity.type == DetectedActivity.STILL &&
                activity.transitionType == ActivityTransition.ACTIVITY_TRANSITION_ENTER &&
                nowElapsedNanos - activity.elapsedRealtimeNanos in 0..AR_WALK_WINDOW_NANOS
            val freshStop = ageNanos <= MAX_FIX_AGE_NANOS &&
                currentFix.accuracyM <= MAX_ACCURACY_M && still &&
                currentFix.speedMps != null && currentFix.speedMps <= STATIONARY_SPEED_CEILING_MPS
            // Independent samples can supersede an older walking transition,
            // but not one that began during or after their stability interval.
            val walkingAfterBaseline = isFreshWalking &&
                (priorFix == null || activity!!.elapsedRealtimeNanos >= priorFix.elapsedRealtimeNanos)
            val stopped = ageNanos <= MAX_FIX_AGE_NANOS &&
                !walkingAfterBaseline && !hasDefiniteHighSpeed && !hasDisplacementMotion && !isFreshDriving &&
                (isIndependentlyStable || freshStop)
            if (stopped) {
                return decision(ArrivalVerdict.VERIFIED, DwellOutcome.POSTED,
                    "verified_dense_stop", distance, allowed)
            }
            return decision(
                if (isRecheck) ArrivalVerdict.REJECT else ArrivalVerdict.RECHECK,
                DwellOutcome.MOVING_RECHECK, "dense_stop_unconfirmed", distance, allowed,
            )
        }

        if (hasDefiniteMotion) {
            val (verdict, reason) = if (!isRecheck) ArrivalVerdict.RECHECK to "definite_motion_initial"
            else ArrivalVerdict.REJECT to "definite_motion_recheck_rejected"
            return decision(verdict, DwellOutcome.MOVING_RECHECK, reason, distance, allowed,
                motionRecheck = verdict == ArrivalVerdict.RECHECK)
        }

        val isStaleDriving = activity != null &&
            activity.type == DetectedActivity.IN_VEHICLE &&
            activity.transitionType == ActivityTransition.ACTIVITY_TRANSITION_ENTER &&
            (nowElapsedNanos - activity.elapsedRealtimeNanos) < AR_DRIVE_LONG_WINDOW_NANOS

        if (isIndependentlyStable) {
            return decision(ArrivalVerdict.VERIFIED, DwellOutcome.POSTED, "verified_independently_stable", distance, allowed)
        }

        if (isStaleDriving) {
            val (verdict, reason) = if (!isRecheck) ArrivalVerdict.RECHECK to "stale_driving_recheck"
            else ArrivalVerdict.REJECT to "stale_driving_rejected"
            return decision(verdict, DwellOutcome.MOVING_RECHECK, reason, distance, allowed,
                motionRecheck = verdict == ArrivalVerdict.RECHECK)
        }

        if (currentFix.accuracyM > MAX_ACCURACY_M) {
            return if (!isRecheck) decision(ArrivalVerdict.RECHECK, DwellOutcome.COARSE_RECHECK, "coarse_fix_initial", distance, allowed)
            else decision(ArrivalVerdict.FALLBACK, DwellOutcome.COARSE_RECHECK, "fence_advice_coarse_recheck", distance, allowed)
        }
        // A surviving live dwell plus a usable in-fence fix is the MVP baseline.
        // Missing STILL or an imperfect second sample must not silently eat it.
        return decision(ArrivalVerdict.VERIFIED, DwellOutcome.POSTED, "verified_fence_dwell", distance, allowed)
    }
}
