package com.appsoflife.swipewise

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * Where a fence's dense/sparse context came from: this registration's search, a stored fence's
 * earlier context, or the sparse default. Diagnostics only; top-level because [MerchantMeta] keeps it.
 */
enum class ContextSource { SEARCH, STORED, DEFAULT }

/** Closed v2 wire projection. No operational token or arbitrary text has a field here. */
internal object DiagnosticsReport {
    private fun Enum<*>.wire() = name.lowercase(Locale.ROOT)

    enum class Availability { ENABLED, DISABLED, UNKNOWN }
    enum class LocationPermission { NONE, FOREGROUND_COARSE, FOREGROUND_PRECISE, BACKGROUND_COARSE, BACKGROUND_PRECISE, UNKNOWN }
    enum class Manufacturer { GOOGLE, SAMSUNG, ONEPLUS, OPPO, VIVO, XIAOMI, MOTOROLA, SONY, NOTHING, OTHER, UNKNOWN }
    enum class Context { BASELINE, DENSE, GAS, UNKNOWN }
    /** How old a fix the first check accepts: FRESH_REQUIRED 15 s (dense), BALANCED 120 s after ENTER (sparse). Wire names are frozen. */
    enum class VerificationMode { BALANCED, FRESH_REQUIRED, NONE, UNKNOWN }
    enum class EntryQuality { COMPATIBLE, MISSING, INVALID, FUTURE, STALE, COARSE, UNKNOWN }
    enum class Notification { NOT_ATTEMPTED, SUBMITTED, DISABLED, FAILED, UNKNOWN }
    enum class Stage { ENTER, ARM, ALARM, ACQUISITION_START, ACQUISITION_RESULT, DECISION, FALLBACK, CANCELLATION, NEXT_DOOR, NOTIFICATION_SUBMISSION }
    enum class Check { INITIAL, RECHECK, NEXT_DOOR }
    enum class FixAge { MISSING, INVALID, FUTURE, S0_15, S15_60, S60_120, OVER120, UNKNOWN }
    /** OVER50 is legacy (1.0.37 and older), read-only so queued rows still parse; never emitted since policy 7. */
    // M0_25 (policy 9 and older) split into M0_10 and M10_25 in policy 10; still parses.
    enum class FixAccuracy { MISSING, INVALID, M0_10, M10_25, M25_50, M50_75, M75_150, OVER150, M0_25, OVER50, UNKNOWN }
    /** How late Android delivered a fence ENTER, as a duration bucket; never a time. */
    enum class EnterLag { S0_15, S15_30, S30_60, S60_120, OVER120, UNKNOWN }
    enum class AcquisitionCompletion { CURRENT, ACTIVE_UPDATE, NULL, TIMEOUT, ACTIVE_UNAVAILABLE, SECURITY, API_ERROR, CANCELLED }
    enum class Outcome {
        ARMED, RECHECK_SCHEDULED, VERIFIED, APPROXIMATE, REJECTED_NO_SUPPORT, REJECTED_MOTION,
        EXIT_QUARANTINED, CANCELLED_EXIT, CANCELLED_INVALIDATED, EXPIRED, SUPPRESSED_SAME_VISIT,
        SUPPRESSED_MUTED, SUPPRESSED_COOLDOWN, REJECTED_NO_FIX, REJECTED_STALE, REJECTED_COARSE,
        REJECTED_INVALID, REJECTED_OUTSIDE, REJECTED_SECURITY, NEXT_DOOR_HELD, NEXT_DOOR_CONSUMED,
        NOTIFICATION_SUBMITTED, NOTIFICATIONS_DISABLED, NOTIFICATION_FAILED, INCOMPLETE,
    }
    enum class FeedbackLabel { HELPFUL_CORRECT, LATE, MISSED, UNWANTED_WRONG_PLACE, DUPLICATE, UNKNOWN, UNWANTED_PASSING }
    enum class Offset { UNDER1M, M1_5, M5_15, OVER15M, UNKNOWN }
    /** Whether the app has store areas registered; never how many or which. */
    enum class StoreAreas { REGISTERED, NOT_REGISTERED, UNKNOWN }

    // Arrival policy 3 details (v2 README): fixed rule names and buckets, never a raw value.
    /** The rule that held an alert back for motion. */
    enum class MotionRejectReason { SPEED, DISPLACEMENT, AR_DRIVING, AR_WALKING, RECENT_MOTION, STABILITY_FAILED, POST_DRIVE_UNCONFIRMED }
    /** What proved the stop when the arrival policy verified it. */
    enum class StopProof { STILL_ONLY, TWO_SAMPLE, POST_DRIVE_RECHECK, LIVE_DWELL, SLOW_RECHECK }
    enum class CandidateCount {
        ONE, TWO_TO_FOUR, FIVE_TO_EIGHT;
        companion object {
            fun of(count: Int): CandidateCount? = when (count) {
                1 -> ONE
                in 2..4 -> TWO_TO_FOUR
                in 5..StoreResolver.MAX_OPTIONS -> FIVE_TO_EIGHT
                else -> null
            }
        }
    }
    /** Fix to the edge of the nearest registered store; upper bounds inclusive. */
    enum class NearestStore {
        // M15_35 (policy 9 and older) split into M15_25 and M25_35 in policy 10; still parses.
        M0_15, M15_25, M25_35, M35_60, OVER60, M15_35;
        companion object {
            fun of(metres: Double): NearestStore = when {
                metres <= 15.0 -> M0_15
                metres <= 25.0 -> M15_25
                metres <= 35.0 -> M25_35
                metres <= 60.0 -> M35_60
                else -> OVER60
            }
        }
    }
    enum class RegistrationTrigger { BOUNDARY, AR_SETTLE, VEHICLE_EXIT, FALLBACK, PERIODIC, APP, BOOT, UPDATE, OS_RECOVERY }
    enum class RegistrationOutcome { OK_CACHE, OK_SEARCH, PARTIAL, DEFERRED_DRIVING, FAILED_LOCATION, FAILED_PLACES, FAILED_GMS, FAILED_OTHER }
    enum class Coverage { M0_75, M75_150, M150_300, OVER300 }
    enum class RegistrationFix { FRESH, LAST_KNOWN_UNDER_60S, RETRY, FAILED }

    // Arrival policy 4 details (v2 README): buckets and rule names, never a raw value.
    /** The latest activity-recognition ENTER; anything else is UNKNOWN. */
    enum class ActivityKind { STILL, WALKING, IN_VEHICLE, UNKNOWN }
    /** How long ago that transition was; upper bounds inclusive. */
    enum class ActivityAge {
        S0_60, M1_5, M5_30, M30_120, OVER120M, UNKNOWN;
        companion object {
            fun of(ageNanos: Long): ActivityAge = when {
                ageNanos <= 60_000_000_000L -> S0_60
                ageNanos <= 5 * 60_000_000_000L -> M1_5
                ageNanos <= 30 * 60_000_000_000L -> M5_30
                ageNanos <= 120 * 60_000_000_000L -> M30_120
                else -> OVER120M
            }
        }
    }
    /**
     * The speed a fix reported, in m/s; upper bounds inclusive. MPS0_5_2 is legacy (1.0.38 and
     * older), read-only so queued rows still parse; never emitted since policy 8.
     */
    enum class FixSpeed {
        // OVER2 (policy 9 and older) split in policy 10; OVER8 is car speed (CarSpeedGap).
        MISSING, MPS0_0_5, MPS0_5_1, MPS1_2, MPS2_5, MPS5_8, OVER8, OVER2, MPS0_5_2;
        companion object {
            fun of(speedMps: Float?): FixSpeed = when {
                speedMps == null || !speedMps.isFinite() || speedMps < 0f -> MISSING
                speedMps <= 0.5f -> MPS0_0_5
                speedMps <= 1f -> MPS0_5_1
                speedMps <= 2f -> MPS1_2
                speedMps <= 5f -> MPS2_5
                speedMps < CarSpeedGap.CAR_SPEED_MPS -> MPS5_8
                else -> OVER8
            }
        }
    }
    /** A fix's time minus the ENTER receipt, both monotonic; upper bounds inclusive. */
    enum class FixPostEnter {
        PRE_ENTER, S0_5, S5_15, S15_60, OVER60, UNKNOWN;
        companion object {
            fun of(fixNanos: Long?, receiptNanos: Long): FixPostEnter {
                if (fixNanos == null || fixNanos <= 0L || receiptNanos <= 0L) return UNKNOWN
                val delta = fixNanos - receiptNanos
                return when {
                    delta <= 0L -> PRE_ENTER
                    delta <= 5_000_000_000L -> S0_5
                    delta <= 15_000_000_000L -> S5_15
                    delta <= 60_000_000_000L -> S15_60
                    else -> OVER60
                }
            }
        }
    }
    /** What ended the last alert's visit while it still held (policy 14). */
    enum class VisitBreak { PAIR, AWAY, OVER_UNCERTAIN }
    /** What showed that the phone had arrived, when an ordinary alert made its sound (policy 18). */
    enum class ArrivalProof { NO_WHEELS, ON_FOOT, STAYED }
    /** How the buzz of an alert posted quietly first ended (policy 16 and later); PENDING: not, or not known. */
    enum class Buzz { BUZZED, BUZZED_LATE, WITHDRAWN, NOT_BUZZED, PENDING }
    /** What held a check as the same visit: [HoldRule] names, then the two re-arming rules.
     *  STALE_CONFIRMATION, SPENT_CANDIDATE and OTHER_CANDIDATE_PENDING: only in attempts stored before policy 14. */
    enum class SameVisitRule {
        STALE_CONFIRMATION, SPENT_CANDIDATE, NOT_NEWER_THAN_ANCHOR, OTHER_CANDIDATE_PENDING, UNSTABLE_CANDIDATE,
        UNCERTAIN_NEAR_ANCHOR, SAME_VISIT, RECHECK_CANDIDATE, FIRST_CANDIDATE_ARMED,
    }
    /** Distance between the attempt's earlier fix and this one; upper bounds inclusive. */
    enum class Displacement {
        M0_10, M10_20, M20_35, M35_75, OVER75;
        companion object {
            fun of(metres: Double): Displacement = when {
                metres <= 10.0 -> M0_10
                metres <= 20.0 -> M10_20
                metres <= 35.0 -> M20_35
                metres <= 75.0 -> M35_75
                else -> OVER75
            }
        }
    }
    // Arrival policy 9 details (v2 README): buckets only, never a time, speed or distance.
    /**
     * Time between two moments, bucketed up to 30 minutes; upper bounds inclusive. Used for
     * an alert's departure (alert to the first fix at [CAR_SPEED_MPS]) and for the last such
     * fix before a check. NONE: none within 30 minutes.
     */
    enum class CarSpeedGap {
        S0_60, M1_3, M3_10, M10_30, NONE;
        companion object {
            /** Faster than running or everyday cycling: the phone is in a vehicle. */
            const val CAR_SPEED_MPS = ArrivalPolicy.CAR_SPEED_MPS
            const val WINDOW_MS = 30 * 60_000L
            fun of(gapMs: Long): CarSpeedGap = when {
                gapMs < 0L || gapMs > WINDOW_MS -> NONE
                gapMs <= 60_000L -> S0_60
                gapMs <= 3 * 60_000L -> M1_3
                gapMs <= 10 * 60_000L -> M3_10
                else -> M10_30
            }
        }
    }
    /** How the distance to the nearest store changed from the attempt's earlier fix to this one. */
    enum class StoreApproach {
        CLOSER, SAME, FARTHER;
        companion object {
            /** The smallest [Displacement] bucket: a smaller change is GPS noise. */
            const val SAME_M = 10.0
            fun of(priorM: Double, currentM: Double): StoreApproach = when {
                currentM < priorM - SAME_M -> CLOSER
                currentM > priorM + SAME_M -> FARTHER
                else -> SAME
            }
        }
    }
    // Arrival policy 10 details (v2 README): buckets only.
    /** How long after a posted alert the phone was first seen leaving it; upper bounds inclusive. */
    enum class Stay {
        S0_30, S30_60, M1_3, M3_10, M10_30, NONE;
        companion object {
            fun of(gapMs: Long): Stay = when {
                gapMs < 0L || gapMs > CarSpeedGap.WINDOW_MS -> NONE
                gapMs <= 30_000L -> S0_30
                gapMs <= 60_000L -> S30_60
                gapMs <= 3 * 60_000L -> M1_3
                gapMs <= 10 * 60_000L -> M3_10
                else -> M10_30
            }
        }
    }
    /** Radius of the fence whose ENTER started the attempt (100 m, or larger for a big store). */
    enum class FenceRadius {
        M0_100, M100_150, OVER150;
        companion object {
            fun of(metres: Float): FenceRadius = when {
                metres <= 100f -> M0_100
                metres <= 150f -> M100_150
                else -> OVER150
            }
        }
    }
    /** How much farther the second-nearest store's edge is than the nearest's; NONE with one store. */
    enum class RunnerUpGap {
        NONE, M0_15, M15_35, OVER35;
        companion object {
            fun of(gapM: Double?): RunnerUpGap = when {
                gapM == null -> NONE
                gapM <= 15.0 -> M0_15
                gapM <= 35.0 -> M15_35
                else -> OVER35
            }
        }
    }
    enum class Refinement { NONE, R2, R4, R6_EXHAUSTED }
    enum class CoverageLimiter { PARTIAL_ERROR, MERCHANT_CAP, PLACES_CAP, NONE }
    enum class FenceCount { ZERO, C1_10, C11_30, C31_49, C50_CAPPED }

    /** Registration events since the last report (at most 48 h), sent only as buckets. */
    data class RegistrationSummary(
        val ok: Int,
        val partial: Int,
        val deferredDriving: Int,
        val failed: Int,
        val boundaryExits: Int,
        val vehicleExits: Int,
    ) {
        fun json(): JSONObject = JSONObject().put("ok", bucket(ok)).put("partial", bucket(partial))
            .put("deferredDriving", bucket(deferredDriving)).put("failed", bucket(failed))
            .put("boundaryExits", bucket(boundaryExits)).put("vehicleExits", bucket(vehicleExits))

        private fun bucket(count: Int) = when {
            count <= 0 -> "none"
            count <= 2 -> "c1_2"
            count <= 5 -> "c3_5"
            count <= 15 -> "c6_15"
            else -> "over15"
        }
    }

    /** The last store-area registration observed; alert reports only, never the daily health check. */
    data class RegistrationHealth(
        val trigger: RegistrationTrigger? = null,
        val outcome: RegistrationOutcome? = null,
        val coverage: Coverage? = null,
        val fix: RegistrationFix? = null,
        val refinement: Refinement? = null,
        val limiter: CoverageLimiter? = null,
        val fenceCount: FenceCount? = null,
    ) {
        /** Wire keys; also the stored form. */
        fun json() = JSONObject().apply {
            trigger?.let { put("registrationTrigger", it.wire()) }
            outcome?.let { put("registrationOutcome", it.wire()) }
            coverage?.let { put("coverageBucket", it.wire()) }
            fix?.let { put("registrationFix", it.wire()) }
            refinement?.let { put("refinementUsed", it.wire()) }
            limiter?.let { put("coverageLimiter", it.wire()) }
            fenceCount?.let { put("fenceCountBucket", it.wire()) }
        }

        companion object {
            fun fromStored(stored: String): RegistrationHealth = JSONObject(stored).let { json ->
                fun value(key: String) = if (json.has(key)) json.getString(key) else null
                RegistrationHealth(value("registrationTrigger")?.let { enumValue(it) },
                    value("registrationOutcome")?.let { enumValue(it) }, value("coverageBucket")?.let { enumValue(it) },
                    value("registrationFix")?.let { enumValue(it) }, value("refinementUsed")?.let { enumValue(it) },
                    value("coverageLimiter")?.let { enumValue(it) }, value("fenceCountBucket")?.let { enumValue(it) })
            }
        }
    }

    /** What Battery Saver does to the location right now (policy 19, PowerManager's LOCATION_MODE_*); UNCHANGED with it off. */
    enum class LocationPowerSave { UNCHANGED, GPS_OFF, ALL_OFF, FOREGROUND_ONLY, THROTTLED }

    data class Capabilities(
        val notifications: Availability,
        val notificationChannel: Availability,
        val locationPermission: LocationPermission,
        val activityPermission: Availability,
        val exactAlarm: Availability,
        val batterySaver: Availability,
        val backgroundRestricted: Availability,
        val ignoresBatteryOptimizations: Availability,
        /** Null before Android 9, or when it could not be read. */
        val locationPowerSave: LocationPowerSave? = null,
    ) {
        fun json() = JSONObject()
            .put("notifications", notifications.wire())
            .put("notificationChannel", notificationChannel.wire())
            .put("locationPermission", locationPermission.wire())
            .put("activityPermission", activityPermission.wire())
            .put("exactAlarm", exactAlarm.wire())
            .put("batterySaver", batterySaver.wire())
            .put("backgroundRestricted", backgroundRestricted.wire())
            .put("ignoresBatteryOptimizations", ignoresBatteryOptimizations.wire())
            .apply { locationPowerSave?.let { put("locationPowerSave", it.wire()) } }
    }

    data class Health(
        val discovery: DiagnosticsController.Discovery,
        val registration: DiagnosticsController.Registration,
        val cache: DiagnosticsController.Cache,
        val observedAttempts: Int,
        val droppedAttempts: Int,
        val droppedEvents: Int,
        val incomplete: Boolean,
        val registrationHealth: RegistrationHealth? = null,
        val registrationSummary: RegistrationSummary? = null,
    ) {
        init {
            require(observedAttempts in 0..65535 && droppedAttempts in 0..65535 && droppedEvents in 0..65535)
        }
        fun json() = JSONObject()
            .put("discovery", discovery.wire)
            .put("registration", registration.wire)
            .put("cache", cache.wire)
            .put("observedAttempts", observedAttempts)
            .put("droppedAttempts", droppedAttempts)
            .put("droppedEvents", droppedEvents)
            .put("incomplete", incomplete)
            .apply {
                val detail = registrationHealth?.json() ?: return@apply
                detail.keys().forEach { put(it, detail.get(it)) }
            }
            .apply { registrationSummary?.let { put("registrationSummary", it.json()) } }
    }

    data class Event(
        val stage: Stage,
        val elapsedMs: Int,
        val check: Check? = null,
        val scheduledDelayMs: Int? = null,
        val acquisitionMs: Int? = null,
        val fixAge: FixAge? = null,
        val fixAccuracy: FixAccuracy? = null,
        val acquisitionCompletion: AcquisitionCompletion? = null,
        val outcome: Outcome? = null,
        val capabilities: Capabilities? = null,
        val enterLag: EnterLag? = null,
        val motionReject: MotionRejectReason? = null,
        val stopProof: StopProof? = null,
        val candidateCount: CandidateCount? = null,
        val candidatesTruncated: Boolean? = null,
        val nearestStore: NearestStore? = null,
        val activity: ActivityKind? = null,
        val activityAge: ActivityAge? = null,
        val fixSpeed: FixSpeed? = null,
        val sameVisitRule: SameVisitRule? = null,
        val displacement: Displacement? = null,
        val entrySpeed: FixSpeed? = null,
        val fixPostEnter: FixPostEnter? = null,
        val supportSpeed: FixSpeed? = null,
        val supportPostEnter: FixPostEnter? = null,
        val lastCarSpeed: CarSpeedGap? = null,
        val storeApproach: StoreApproach? = null,
        val runnerUpGap: RunnerUpGap? = null,
        val visitBreak: VisitBreak? = null,
    ) {
        init {
            require(elapsedMs in 0..3_600_000)
            require(scheduledDelayMs == null || scheduledDelayMs in 0..3_600_000)
            require(acquisitionMs == null || acquisitionMs in 0..8_000)
        }
        fun json(seq: Int) = JSONObject()
            .put("seq", seq).put("stage", stage.wire()).put("elapsedMs", elapsedMs)
            .apply {
                check?.let { put("check", it.wire()) }
                scheduledDelayMs?.let { put("scheduledDelayMs", it) }
                acquisitionMs?.let { put("acquisitionMs", it) }
                fixAge?.let { put("fixAgeBucket", it.wire()) }
                fixAccuracy?.let { put("fixAccuracyBucket", it.wire()) }
                enterLag?.let { put("enterLagBucket", it.wire()) }
                acquisitionCompletion?.let { put("acquisitionCompletion", it.wire()) }
                outcome?.let { put("outcome", it.wire()) }
                capabilities?.let { put("capabilities", it.json()) }
                motionReject?.let { put("motionRejectReason", it.wire()) }
                stopProof?.let { put("stopProof", it.wire()) }
                candidateCount?.let { put("candidateCount", it.wire()) }
                candidatesTruncated?.let { put("candidatesTruncated", it) }
                nearestStore?.let { put("nearestStoreBucket", it.wire()) }
                activity?.let { put("activityState", it.wire()) }
                activityAge?.let { put("activityAgeBucket", it.wire()) }
                fixSpeed?.let { put("fixSpeedBucket", it.wire()) }
                sameVisitRule?.let { put("sameVisitRule", it.wire()) }
                displacement?.let { put("displacementBucket", it.wire()) }
                entrySpeed?.let { put("entrySpeedBucket", it.wire()) }
                fixPostEnter?.let { put("fixPostEnterBucket", it.wire()) }
                supportSpeed?.let { put("supportSpeedBucket", it.wire()) }
                supportPostEnter?.let { put("supportPostEnterBucket", it.wire()) }
                lastCarSpeed?.let { put("lastCarSpeedBucket", it.wire()) }
                storeApproach?.let { put("storeApproach", it.wire()) }
                runnerUpGap?.let { put("runnerUpGapBucket", it.wire()) }
                visitBreak?.let { put("visitBreak", it.wire()) }
            }
    }

    data class Attempt(
        val attemptId: String,
        // Whole minutes from attempt start to report capture; never an absolute time.
        val startedOffsetSeconds: Int,
        val context: Context,
        val effectiveDwellSeconds: Int,
        val verificationMode: VerificationMode,
        val entryQuality: EntryQuality,
        val capabilities: Capabilities,
        val outcome: Outcome,
        val notification: Notification,
        val incomplete: Boolean,
        val events: List<Event>,
        val contextSource: ContextSource? = null,
        /** Posted alerts only: see [CarSpeedGap]. */
        val departure: CarSpeedGap? = null,
        val fenceRadius: FenceRadius? = null,
        /** Posted alerts only: see [Stay]. */
        val stay: Stay? = null,
        val unalertedStay: Stay? = null,
        val healed: Boolean? = null,
        /** Alerts posted silently first only: see [Buzz]. */
        val buzz: Buzz? = null,
        /** Ordinary alerts only, like the next two: see [ArrivalProof]. */
        val arrivalProof: ArrivalProof? = null,
        val stepsReadable: Boolean? = null,
        /** Activity recognition missed the drive before the alert. */
        val activitySilent: Boolean? = null,
        /** With a [buzz] that buzzed: the phone had moved at a parking lot's speeds before the alert. */
        val rolledIn: Boolean? = null,
        /** Which coming back to a crowded place these checks were (policy 19); null for the arrival's own. */
        val returnRound: Int? = null,
    ) {
        init {
            require(uuid.matches(attemptId))
            require(departure == null || notification == Notification.SUBMITTED)
            require(stay == null || notification == Notification.SUBMITTED)
            require(healed == null || notification == Notification.SUBMITTED)
            require(buzz == null || notification == Notification.SUBMITTED)
            require(arrivalProof == null && stepsReadable == null && activitySilent == null || notification == Notification.SUBMITTED)
            require(rolledIn == null || buzz == Buzz.BUZZED || buzz == Buzz.BUZZED_LATE)
            require(returnRound == null || returnRound in 1..2 && context == Context.DENSE)
            require(unalertedStay == null || notification != Notification.SUBMITTED)
            require(startedOffsetSeconds in 0..MAX_OFFSET_SECONDS && startedOffsetSeconds % 60 == 0)
            require(effectiveDwellSeconds in 1..3600 && events.size <= 20)
            require(events.zipWithNext().all { (a, b) -> a.elapsedMs <= b.elapsedMs })
        }
        fun json() = JSONObject()
            .put("attemptId", attemptId).put("startedOffsetSeconds", startedOffsetSeconds).put("context", context.wire())
            .apply { contextSource?.let { put("contextSource", it.wire()) } }
            .apply { departure?.let { put("departureBucket", it.wire()) } }
            .apply { fenceRadius?.let { put("fenceRadiusBucket", it.wire()) } }
            .apply { stay?.let { put("stayBucket", it.wire()) } }
            .apply { unalertedStay?.let { put("unalertedStayBucket", it.wire()) } }
            .apply { healed?.let { put("healed", it) } }
            .apply { buzz?.let { put("buzz", it.wire()) } }
            .apply { arrivalProof?.let { put("arrivalProof", it.wire()) } }
            .apply { stepsReadable?.let { put("stepsReadable", it) } }
            .apply { activitySilent?.let { put("activitySilent", it) } }
            .apply { rolledIn?.let { put("rolledIn", it) } }
            .apply { returnRound?.let { put("returnRound", it) } }
            .put("effectiveDwellSeconds", effectiveDwellSeconds).put("verificationMode", verificationMode.wire())
            .put("entryQuality", entryQuality.wire()).put("capabilities", capabilities.json())
            .put("outcome", outcome.wire()).put("notification", notification.wire())
            .put("incomplete", incomplete)
            .put("events", JSONArray().apply { events.forEachIndexed { i, event -> put(event.json(i)) } })
    }

    data class Feedback(val label: FeedbackLabel, val attemptId: String? = null, val arrivalOffset: Offset? = null) {
        init { require(attemptId == null || uuid.matches(attemptId)) }
        fun json() = JSONObject().put("label", label.wire()).apply {
            attemptId?.let { put("attemptId", it) }
            arrivalOffset?.let { put("arrivalOffsetBucket", it.wire()) }
        }
    }

    data class Content(
        val disclosureVersion: Int,
        val appBuild: Int,
        val arrivalPolicyVersion: Int,
        val manufacturer: Manufacturer,
        val androidApi: Int,
        val capabilities: Capabilities,
        val health: Health,
        val attempts: List<Attempt>,
        val feedback: Feedback? = null,
    ) {
        init {
            require(disclosureVersion in 1..65535 && appBuild > 0 && arrivalPolicyVersion in 1..65535)
            require(androidApi in 23..99 && attempts.size <= MAX_ATTEMPTS)
            require(attempts.map { it.attemptId }.toSet().size == attempts.size)
            require(feedback?.attemptId == null || attempts.any { it.attemptId == feedback.attemptId })
            require(health.observedAttempts >= attempts.size + health.droppedAttempts ||
                (health.observedAttempts == 65535 && health.incomplete))
            require(health.droppedAttempts == 0 || health.incomplete)
            require(health.droppedEvents == 0 || health.incomplete)
            require(attempts.none { it.incomplete } || health.incomplete)
        }
        fun json() = JSONObject().put("disclosureVersion", disclosureVersion).put("appBuild", appBuild)
            .put("arrivalPolicyVersion", arrivalPolicyVersion).put("manufacturer", manufacturer.wire())
            .put("androidApi", androidApi).put("capabilities", capabilities.json()).put("health", health.json())
            .put("attempts", JSONArray().apply { attempts.forEach { put(it.json()) } })
            .apply { feedback?.let { put("feedback", it.json()) } }
    }

    /**
     * The daily health check: setup state only. It has no visit, alert, timing, place or
     * ID field, and no deletion capability (tool/diagnostics_protocol/v2/README.md).
     */
    data class HealthCheck(
        val appBuild: Int,
        val manufacturer: Manufacturer,
        val androidApi: Int,
        val capabilities: Capabilities,
        val storeAreas: StoreAreas,
    ) {
        init { require(appBuild > 0 && androidApi in 23..99) }

        /** [reportId] is fresh and random for every send; it only makes a retry idempotent. */
        fun serialize(reportId: String): ByteArray {
            require(uuid.matches(reportId))
            val content = JSONObject().put("appBuild", appBuild).put("manufacturer", manufacturer.wire())
                .put("androidApi", androidApi).put("capabilities", capabilities.json())
                .put("storeAreas", storeAreas.wire())
            return JSONObject().put("schemaVersion", 2).put("kind", "health").put("reportId", reportId)
                .put("content", content).toString().toByteArray(Charsets.UTF_8)
        }
    }

    const val MAX_ATTEMPTS = 1000
    // A server CPU bound (tool/diagnostics_protocol/v2/README.md).
    const val MAX_BYTES = 131_072
    const val MAX_OFFSET_SECONDS = 172_800

    /** Whole minutes from [startedAt] to [capturedAt], both wall-clock ms. */
    fun startedOffsetSeconds(capturedAt: Long, startedAt: Long): Int =
        ((capturedAt - startedAt).coerceIn(0, MAX_OFFSET_SECONDS * 1000L) / 60_000 * 60).toInt()

    private val uuid = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$")
    private val capability = Regex("^[A-Za-z0-9_-]{42}[AEIMQUYcgkosw048]$")

    private inline fun <reified T : Enum<T>> enumValue(value: String): T =
        enumValueOf(value.uppercase(Locale.ROOT))

    private fun capabilitiesFromStored(json: JSONObject) = Capabilities(
        enumValue(json.getString("notifications")), enumValue(json.getString("notificationChannel")),
        enumValue(json.getString("locationPermission")), enumValue(json.getString("activityPermission")),
        enumValue(json.getString("exactAlarm")), enumValue(json.getString("batterySaver")),
        enumValue(json.getString("backgroundRestricted")), enumValue(json.getString("ignoresBatteryOptimizations")),
        if (json.has("locationPowerSave")) enumValue(json.getString("locationPowerSave")) else null,
    )

    /** Only for rows produced by our typed observer; reconstructs the closed model before freezing. */
    fun attemptFromStored(json: JSONObject, attemptId: String, startedOffsetSeconds: Int): Attempt {
        val array = json.getJSONArray("events")
        val events = (0 until array.length()).map { i ->
            val event = array.getJSONObject(i)
            require(event.getInt("seq") == i)
            Event(
                enumValue(event.getString("stage")), event.getInt("elapsedMs"),
                if (event.has("check")) enumValue(event.getString("check")) else null,
                if (event.has("scheduledDelayMs")) event.getInt("scheduledDelayMs") else null,
                if (event.has("acquisitionMs")) event.getInt("acquisitionMs") else null,
                if (event.has("fixAgeBucket")) enumValue(event.getString("fixAgeBucket")) else null,
                if (event.has("fixAccuracyBucket")) enumValue(event.getString("fixAccuracyBucket")) else null,
                if (event.has("acquisitionCompletion")) enumValue(event.getString("acquisitionCompletion")) else null,
                if (event.has("outcome")) enumValue(event.getString("outcome")) else null,
                if (event.has("capabilities")) capabilitiesFromStored(event.getJSONObject("capabilities")) else null,
                if (event.has("enterLagBucket")) enumValue(event.getString("enterLagBucket")) else null,
                if (event.has("motionRejectReason")) enumValue(event.getString("motionRejectReason")) else null,
                if (event.has("stopProof")) enumValue(event.getString("stopProof")) else null,
                if (event.has("candidateCount")) enumValue(event.getString("candidateCount")) else null,
                if (event.has("candidatesTruncated")) event.getBoolean("candidatesTruncated") else null,
                if (event.has("nearestStoreBucket")) enumValue(event.getString("nearestStoreBucket")) else null,
                if (event.has("activityState")) enumValue(event.getString("activityState")) else null,
                if (event.has("activityAgeBucket")) enumValue(event.getString("activityAgeBucket")) else null,
                if (event.has("fixSpeedBucket")) enumValue(event.getString("fixSpeedBucket")) else null,
                if (event.has("sameVisitRule")) enumValue(event.getString("sameVisitRule")) else null,
                if (event.has("displacementBucket")) enumValue(event.getString("displacementBucket")) else null,
                if (event.has("entrySpeedBucket")) enumValue(event.getString("entrySpeedBucket")) else null,
                if (event.has("fixPostEnterBucket")) enumValue(event.getString("fixPostEnterBucket")) else null,
                if (event.has("supportSpeedBucket")) enumValue(event.getString("supportSpeedBucket")) else null,
                if (event.has("supportPostEnterBucket")) enumValue(event.getString("supportPostEnterBucket")) else null,
                if (event.has("lastCarSpeedBucket")) enumValue(event.getString("lastCarSpeedBucket")) else null,
                if (event.has("storeApproach")) enumValue(event.getString("storeApproach")) else null,
                if (event.has("runnerUpGapBucket")) enumValue(event.getString("runnerUpGapBucket")) else null,
                if (event.has("visitBreak")) enumValue(event.getString("visitBreak")) else null,
            )
        }
        return Attempt(
            attemptId, startedOffsetSeconds, enumValue(json.getString("context")), json.getInt("effectiveDwellSeconds"),
            enumValue(json.getString("verificationMode")), enumValue(json.getString("entryQuality")),
            capabilitiesFromStored(json.getJSONObject("capabilities")), enumValue(json.getString("outcome")),
            enumValue(json.getString("notification")), json.getBoolean("incomplete"), events,
            if (json.has("contextSource")) enumValue(json.getString("contextSource")) else null,
            if (json.has("departureBucket")) enumValue(json.getString("departureBucket")) else null,
            if (json.has("fenceRadiusBucket")) enumValue(json.getString("fenceRadiusBucket")) else null,
            if (json.has("stayBucket")) enumValue(json.getString("stayBucket")) else null,
            if (json.has("unalertedStayBucket")) enumValue(json.getString("unalertedStayBucket")) else null,
            if (json.has("healed")) json.getBoolean("healed") else null,
            if (json.has("buzz")) enumValue(json.getString("buzz")) else null,
            if (json.has("arrivalProof")) enumValue(json.getString("arrivalProof")) else null,
            if (json.has("stepsReadable")) json.getBoolean("stepsReadable") else null,
            if (json.has("activitySilent")) json.getBoolean("activitySilent") else null,
            if (json.has("rolledIn")) json.getBoolean("rolledIn") else null,
            if (json.has("returnRound")) json.getInt("returnRound") else null,
        )
    }

    fun serialize(reportId: String, deletionCapability: String, content: Content): ByteArray {
        require(uuid.matches(reportId) && capability.matches(deletionCapability))
        // Copy list membership and revalidate at the serialization boundary.
        val snapshot = content.copy(attempts = content.attempts.map { it.copy(events = it.events.toList()) })
        val bytes = JSONObject().put("schemaVersion", 2).put("reportId", reportId)
            .put("deletionCapability", deletionCapability).put("content", snapshot.json())
            .toString().toByteArray(Charsets.UTF_8)
        require(bytes.size <= MAX_BYTES)
        return bytes
    }
}
