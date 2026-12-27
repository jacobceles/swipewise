package com.appsoflife.swipewise

import android.content.Context
import android.location.Location
import android.os.SystemClock
import org.json.JSONObject

internal fun Location.observation() = FixObservation(
    latitude, longitude, accuracy, elapsedRealtimeNanos, if (hasSpeed()) speed else null, hasAccuracy(),
)

internal fun FixObservation.json() = JSONObject().apply {
    put("lat", lat); put("lng", lng); put("accuracy", accuracyM.toDouble())
    put("sample", elapsedRealtimeNanos); put("hasAccuracy", hasAccuracy)
    speedMps?.let { put("speed", it.toDouble()) }
}

internal fun observationFromJson(o: JSONObject?): FixObservation? = try {
    o?.let { FixObservation(it.getDouble("lat"), it.getDouble("lng"), it.getDouble("accuracy").toFloat(),
        it.getLong("sample"), if (it.has("speed")) it.getDouble("speed").toFloat() else null,
        it.optBoolean("hasAccuracy", true)) }
} catch (_: Exception) { null }

internal object ArrivalEvidence {
    const val ENTRY_SUPPORT_AGE_NANOS = 60_000_000_000L

    fun compatible(context: Context, meta: MerchantMeta, fix: FixObservation,
        maxAccuracyM: Float = ArrivalPolicy.MAX_ACCURACY_M): Boolean {
        if (ArrivalPolicy.isInvalidFix(fix) || fix.accuracyM > maxAccuracyM) return false
        val fence = if (meta.lat != null && meta.lng != null && meta.radiusM != null)
            FenceGeometry(meta.lat, meta.lng, meta.radiusM) else return false
        if (ArrivalPolicy.isInvalidFence(fence) ||
            distanceM(fix.lat, fix.lng, fence.lat, fence.lng) > fence.radiusM) return false
        val candidates = StoreResolver.candidates(GeofenceMetadataStore(context).readAll().flatMap { it.options },
            fix.lat, fix.lng, fence.radiusM.toDouble() + fix.accuracyM)
        val picked = StoreResolver.resolveAtStore(candidates, fix.accuracyM.toDouble()) ?: return false
        return picked.any { candidate -> meta.options.any { it.merchantId == candidate.merchantId } }
    }

    /** Support for approximate advice only; quarantine clearing separately requires [ArrivalPolicy.isFresh] (50 m). */
    fun support(context: Context, meta: MerchantMeta, fix: FixObservation?, receipt: Long): FixObservation? =
        fix?.takeIf { receipt - it.elapsedRealtimeNanos in 0..ENTRY_SUPPORT_AGE_NANOS &&
            (it.speedMps == null || it.speedMps <= ArrivalPolicy.MOVING_SPEED_MPS) &&
            compatible(context, meta, it, ArrivalPolicy.MAX_APPROXIMATE_SUPPORT_ACCURACY_M) }

    /** Retained stale data cannot verify an arrival, but newer credible contradiction must not be hidden by entry support. */
    fun retainedContradiction(meta: MerchantMeta, attempt: DwellAttempt, fix: FixObservation?, now: Long): DwellOutcome? {
        val support = attempt.supportingObservation ?: return null
        if (fix == null || ArrivalPolicy.isInvalidFix(fix) || fix.accuracyM > ArrivalPolicy.MAX_ACCURACY_M ||
            now - fix.elapsedRealtimeNanos !in 0..ArrivalPolicy.MAX_IN_FENCE_FIX_AGE_NANOS ||
            fix.elapsedRealtimeNanos <= support.elapsedRealtimeNanos) return null
        if (fix.speedMps != null && fix.speedMps > ArrivalPolicy.MOVING_SPEED_MPS) return DwellOutcome.MOVING_RECHECK
        val fence = if (meta.lat != null && meta.lng != null && meta.radiusM != null)
            FenceGeometry(meta.lat, meta.lng, meta.radiusM) else return null
        if (ArrivalPolicy.isInvalidFence(fence)) return null
        return if (distanceM(fix.lat, fix.lng, fence.lat, fence.lng) - fix.accuracyM > fence.radiusM)
            DwellOutcome.OUTSIDE_FENCE else null
    }
}

/**
 * One reported-speed boundary, not a route or an activity/car classifier, and the time of the
 * newest fix at car speed ([SilentFirst]). Main-looper callers only.
 */
internal object RecentMotionStore {
    private const val PREFS = "swipewise_recent_motion"
    private const val CAR = "car_"
    private const val LOOKBACK_NANOS = 60_000_000_000L

    fun observe(context: Context, fix: FixObservation?, now: Long = SystemClock.elapsedRealtimeNanos()) {
        if (fix == null || ArrivalPolicy.isInvalidFix(fix) || fix.speedMps == null) return
        // Only measured so far (see [StepLog]), so release builds keep nothing.
        if (WalkinLog.isActive) Steps.sawFix(context, fix, now)
        // By its own time, however late it came: that is when the phone was in a car.
        if (fix.speedMps >= ArrivalPolicy.CAR_SPEED_MPS && fix.accuracyM <= ArrivalPolicy.MAX_ACCURACY_M &&
            fix.elapsedRealtimeNanos <= now) record(context, CAR, fix)
        if (ArrivalPolicy.isFresh(fix, now) && fix.speedMps > ArrivalPolicy.MOVING_SPEED_MPS) record(context, "", fix)
    }

    private fun record(context: Context, prefix: String, fix: FixObservation) {
        val boot = BootIdentity.getBootCount(context)
        if (boot == BootIdentity.UNKNOWN_BOOT_COUNT || sample(context, prefix) >= fix.elapsedRealtimeNanos) return
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putInt("${prefix}boot", boot)
            .putLong("${prefix}epoch", GeofencePlugin.currentAccountEpoch(context))
            .putLong("${prefix}sample", fix.elapsedRealtimeNanos).commit()
    }

    fun latest(context: Context): Long = sample(context, "")

    /** When the phone was last measured at car speed (elapsed nanos); 0 when never in this boot and account. */
    fun latestCarSpeed(context: Context): Long = sample(context, CAR)

    private fun sample(context: Context, prefix: String): Long {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val boot = BootIdentity.getBootCount(context)
        if (boot == BootIdentity.UNKNOWN_BOOT_COUNT || p.getInt("${prefix}boot", -1) != boot ||
            p.getLong("${prefix}epoch", -1) != GeofencePlugin.currentAccountEpoch(context)) return 0L
        return p.getLong("${prefix}sample", 0L).takeIf { it in 1..SystemClock.elapsedRealtimeNanos() } ?: 0L
    }

    fun boundary(context: Context, attempt: DwellAttempt): Long {
        val sample = latest(context)
        val relevant = sample >= attempt.createdAtElapsedNanos ||
            attempt.createdAtElapsedNanos - sample in 0..LOOKBACK_NANOS
        return maxOf(attempt.motionBoundaryNanos,
            if (sample > attempt.stopProvenThroughNanos && relevant) sample else 0L)
    }
}
