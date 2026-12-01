package com.appsoflife.swipewise

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/** Closed v2 wire projection. No operational token or arbitrary text has a field here. */
internal object DiagnosticsReport {
    private fun Enum<*>.wire() = name.lowercase(Locale.ROOT)

    enum class Availability { ENABLED, DISABLED, UNKNOWN }
    enum class LocationPermission { NONE, FOREGROUND_COARSE, FOREGROUND_PRECISE, BACKGROUND_COARSE, BACKGROUND_PRECISE, UNKNOWN }
    enum class Manufacturer { GOOGLE, SAMSUNG, ONEPLUS, OPPO, VIVO, XIAOMI, MOTOROLA, SONY, NOTHING, OTHER, UNKNOWN }
    enum class Context { BASELINE, DENSE, GAS, UNKNOWN }
    /** BALANCED: the sparse first check, which accepts a cached fix up to 15 s old. Its request is high accuracy since arrival policy 2; the wire name is frozen. */
    enum class VerificationMode { BALANCED, FRESH_REQUIRED, NONE, UNKNOWN }
    enum class EntryQuality { COMPATIBLE, MISSING, INVALID, FUTURE, STALE, COARSE, UNKNOWN }
    enum class Notification { NOT_ATTEMPTED, SUBMITTED, DISABLED, FAILED, UNKNOWN }
    enum class Stage { ENTER, ARM, ALARM, ACQUISITION_START, ACQUISITION_RESULT, DECISION, FALLBACK, CANCELLATION, NEXT_DOOR, NOTIFICATION_SUBMISSION }
    enum class Check { INITIAL, RECHECK, NEXT_DOOR }
    enum class FixAge { MISSING, INVALID, FUTURE, S0_15, S15_60, S60_120, OVER120, UNKNOWN }
    enum class FixAccuracy { MISSING, INVALID, M0_25, M25_50, OVER50, UNKNOWN }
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
    enum class FeedbackLabel { HELPFUL_CORRECT, LATE, MISSED, UNWANTED_WRONG_PLACE, DUPLICATE, UNKNOWN }
    enum class Offset { UNDER1M, M1_5, M5_15, OVER15M, UNKNOWN }
    /** Whether the app has store areas registered; never how many or which. */
    enum class StoreAreas { REGISTERED, NOT_REGISTERED, UNKNOWN }

    data class Capabilities(
        val notifications: Availability,
        val notificationChannel: Availability,
        val locationPermission: LocationPermission,
        val activityPermission: Availability,
        val exactAlarm: Availability,
        val batterySaver: Availability,
        val backgroundRestricted: Availability,
        val ignoresBatteryOptimizations: Availability,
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
    }

    data class Health(
        val discovery: DiagnosticsController.Discovery,
        val registration: DiagnosticsController.Registration,
        val cache: DiagnosticsController.Cache,
        val observedAttempts: Int,
        val droppedAttempts: Int,
        val droppedEvents: Int,
        val incomplete: Boolean,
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
    ) {
        init {
            require(uuid.matches(attemptId))
            require(startedOffsetSeconds in 0..MAX_OFFSET_SECONDS && startedOffsetSeconds % 60 == 0)
            require(effectiveDwellSeconds in 1..3600 && events.size <= 20)
            require(events.zipWithNext().all { (a, b) -> a.elapsedMs <= b.elapsedMs })
        }
        fun json() = JSONObject()
            .put("attemptId", attemptId).put("startedOffsetSeconds", startedOffsetSeconds).put("context", context.wire())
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
            )
        }
        return Attempt(
            attemptId, startedOffsetSeconds, enumValue(json.getString("context")), json.getInt("effectiveDwellSeconds"),
            enumValue(json.getString("verificationMode")), enumValue(json.getString("entryQuality")),
            capabilitiesFromStored(json.getJSONObject("capabilities")), enumValue(json.getString("outcome")),
            enumValue(json.getString("notification")), json.getBoolean("incomplete"), events,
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
