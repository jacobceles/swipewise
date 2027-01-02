package com.appsoflife.swipewise

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.location.Location
import android.os.Build
import android.os.Process
import android.os.SystemClock
import org.json.JSONObject
import java.util.Random

enum class AttemptPhase {
    ARMED,
    FETCHING_INITIAL,
    RECHECK_ARMED,
    FETCHING_RECHECK,
    /// A dense arrival's second recheck (policy 15), never followed by a third, or one of an
    /// ordinary arrival's [DwellAttempt.looks].
    RECHECK2_ARMED,
    FETCHING_RECHECK2,
    COMPLETED;

    /// Waiting for its alarm.
    val isWaiting: Boolean get() = this == ARMED || this == RECHECK_ARMED || this == RECHECK2_ARMED
    val isFetching: Boolean get() = this == FETCHING_INITIAL || this == FETCHING_RECHECK || this == FETCHING_RECHECK2
    val isRecheckWaiting: Boolean get() = this == RECHECK_ARMED || this == RECHECK2_ARMED
    /// 0 for the first check, 1 and 2 for the rechecks; -1 when completed.
    val recheckIndex: Int get() = when (this) {
        ARMED, FETCHING_INITIAL -> 0
        RECHECK_ARMED, FETCHING_RECHECK -> 1
        RECHECK2_ARMED, FETCHING_RECHECK2 -> 2
        COMPLETED -> -1
    }
    /// The phase a delivered alarm moves a waiting attempt to.
    val fetching: AttemptPhase get() = when (this) {
        ARMED -> FETCHING_INITIAL
        RECHECK_ARMED -> FETCHING_RECHECK
        RECHECK2_ARMED -> FETCHING_RECHECK2
        else -> this
    }
}

data class DwellAttempt(
    val token: Long,
    val geofenceId: String,
    val accountEpoch: Long,
    val metadataGeneration: Long,
    val bootCount: Int,
    val createdAtElapsedNanos: Long,
    val scheduledDueElapsedNanos: Long,
    val deadlineElapsedNanos: Long,
    val phase: AttemptPhase = AttemptPhase.ARMED,
    val isNextDoor: Boolean = false,
    val confirmation: Boolean = false,
    val fetchingPid: Int? = null,
    val initialLat: Double? = null,
    val initialLng: Double? = null,
    val initialAccuracyM: Float? = null,
    val initialElapsedNanos: Long? = null,
    /// Reported speed of the initial sample, so the recheck's prior is the real first check.
    val initialSpeedMps: Float? = null,
    val entryObservation: FixObservation? = null,
    val entryReceiptNanos: Long = 0L,
    val supportingObservation: FixObservation? = null,
    val quarantineNanos: Long = 0L,
    val lastUncertainExitNanos: Long = 0L,
    val motionBoundaryNanos: Long = 0L,
    val stopProvenThroughNanos: Long = 0L,
    val motionRecheck: Boolean = false,
    /// A confirmation's first reading: its own fix must be an independent one, sampled later.
    val sightingNanos: Long = 0L,
    /// Looks armed after the recheck, while the phone was still on its way
    /// ([DwellCheckReceiver.mayLookOn]).
    val looks: Int = 0,
    /// An area come back to ([Looks.comeBack]): when it was really entered, and which return
    /// this is. 0 for an arrival of its own.
    val enteredNanos: Long = 0L,
    val returnRound: Int = 0,
) {
    /// The sample time of the ENTER fix, or when the ENTER came without one.
    val entryNanos: Long get() = entryObservation?.elapsedRealtimeNanos ?: enteredNanos.takeIf { it > 0L } ?: entryReceiptNanos

    val isRecheck: Boolean get() = phase.recheckIndex >= 1

    /// Which check the alarm is for, never the same twice.
    val alarmIndex: Int get() = phase.recheckIndex + looks

    fun toJson(): String = JSONObject().apply {
        put("token", token)
        put("geofenceId", geofenceId)
        put("accountEpoch", accountEpoch)
        put("metadataGeneration", metadataGeneration)
        put("bootCount", bootCount)
        put("createdAtElapsedNanos", createdAtElapsedNanos)
        put("scheduledDueElapsedNanos", scheduledDueElapsedNanos)
        put("deadlineElapsedNanos", deadlineElapsedNanos)
        put("phase", phase.name)
        put("isNextDoor", isNextDoor)
        put("confirmation", confirmation)
        if (fetchingPid != null) put("fetchingPid", fetchingPid)
        if (initialLat != null) put("initialLat", initialLat)
        if (initialLng != null) put("initialLng", initialLng)
        if (initialAccuracyM != null) put("initialAccuracyM", initialAccuracyM.toDouble())
        if (initialElapsedNanos != null) put("initialElapsedNanos", initialElapsedNanos)
        if (initialSpeedMps != null) put("initialSpeedMps", initialSpeedMps.toDouble())
        entryObservation?.let { put("entryObservation", it.json()) }
        put("entryReceiptNanos", entryReceiptNanos)
        supportingObservation?.let { put("supportingObservation", it.json()) }
        put("quarantineNanos", quarantineNanos)
        put("lastUncertainExitNanos", lastUncertainExitNanos)
        put("motionBoundaryNanos", motionBoundaryNanos)
        put("stopProvenThroughNanos", stopProvenThroughNanos)
        put("motionRecheck", motionRecheck)
        put("sightingNanos", sightingNanos)
        put("looks", looks)
        put("enteredNanos", enteredNanos)
        put("returnRound", returnRound)
    }.toString()

    companion object {
        fun fromJson(json: String): DwellAttempt? = try {
            val o = JSONObject(json)
            val createdAt = o.getLong("createdAtElapsedNanos")
            DwellAttempt(
                token = o.getLong("token"),
                geofenceId = o.getString("geofenceId"),
                accountEpoch = o.getLong("accountEpoch"),
                metadataGeneration = o.getLong("metadataGeneration"),
                bootCount = o.optInt("bootCount", BootIdentity.UNKNOWN_BOOT_COUNT),
                createdAtElapsedNanos = createdAt,
                scheduledDueElapsedNanos = o.getLong("scheduledDueElapsedNanos"),
                deadlineElapsedNanos = o.getLong("deadlineElapsedNanos"),
                phase = AttemptPhase.valueOf(o.optString("phase", AttemptPhase.ARMED.name)),
                isNextDoor = o.optBoolean("isNextDoor", false),
                confirmation = o.optBoolean("confirmation", false),
                fetchingPid = if (o.has("fetchingPid") && !o.isNull("fetchingPid")) o.getInt("fetchingPid") else null,
                initialLat = if (o.has("initialLat") && !o.isNull("initialLat")) o.getDouble("initialLat") else null,
                initialLng = if (o.has("initialLng") && !o.isNull("initialLng")) o.getDouble("initialLng") else null,
                initialAccuracyM = if (o.has("initialAccuracyM") && !o.isNull("initialAccuracyM")) o.getDouble("initialAccuracyM").toFloat() else null,
                initialElapsedNanos = if (o.has("initialElapsedNanos") && !o.isNull("initialElapsedNanos")) o.getLong("initialElapsedNanos") else null,
                initialSpeedMps = if (o.has("initialSpeedMps") && !o.isNull("initialSpeedMps")) o.getDouble("initialSpeedMps").toFloat() else null,
                entryObservation = observationFromJson(o.optJSONObject("entryObservation")),
                entryReceiptNanos = o.optLong("entryReceiptNanos", 0L),
                supportingObservation = observationFromJson(o.optJSONObject("supportingObservation")),
                quarantineNanos = o.optLong("quarantineNanos", 0L),
                lastUncertainExitNanos = o.optLong("lastUncertainExitNanos", 0L),
                motionBoundaryNanos = o.optLong("motionBoundaryNanos", 0L),
                stopProvenThroughNanos = o.optLong("stopProvenThroughNanos", 0L),
                motionRecheck = o.optBoolean("motionRecheck", false),
                // Attempts armed by 1.0.53 or older keep it under their candidate.
                sightingNanos = o.optLong("sightingNanos", o.optJSONObject("confirmationOf")?.optLong("sampleNanos") ?: 0L),
                looks = o.optInt("looks", 0),
                enteredNanos = o.optLong("enteredNanos", 0L),
                returnRound = o.optInt("returnRound", 0),
            )
        } catch (_: Exception) {
            null
        }
    }
}

/// One-shot dwell timers with durable attempt tokens, one per merchant geofence.
/// Armed on geofence ENTER (or next-door check), cancelled on EXIT; firing wakes
/// [DwellCheckReceiver], which verifies the user is still at the fence before posting.
object DwellAlarms {
    /// The deadline's recheck budget is never below this (the recheck floor before 1.0.47).
    const val MIN_RECHECK_BUDGET_SECONDS = 30
    private const val LATE_ALARM_SLACK_SECONDS = 120
    private const val ACTION_PREFIX = "com.appsoflife.swipewise.DWELL_CHECK:"
    private const val EXTRA_TOKEN = "token"
    private const val EXTRA_RECHECK_INDEX = "recheck_index"
    /// Alarms armed before 1.0.47 carry only this flag.
    private const val EXTRA_RECHECK = "recheck"
    private const val EXTRA_NEXT_DOOR = "next_door"
    private const val LEGACY_ARMED_PREFS = "swipewise_dwell_armed" // no longer written; removed by clearAll
    private const val PREFS_ATTEMPTS = "swipewise_dwell_attempts"
    internal const val OVERDUE_GRACE_NANOS = 30_000_000_000L // 30s grace for alarm firing delay

    private val rng = Random()

    fun isArmed(
        context: Context,
        geofenceId: String,
        nowElapsedNanos: Long = SystemClock.elapsedRealtimeNanos(),
    ): Boolean {
        val attempt = getAttempt(context, geofenceId, nowElapsedNanos) ?: return false
        return attempt.phase.isWaiting || attempt.phase.isFetching
    }

    fun isAbandonedFetching(attempt: DwellAttempt): Boolean {
        if (!attempt.phase.isFetching) return false
        return attempt.fetchingPid != null && attempt.fetchingPid != Process.myPid()
    }

    private fun isExpiredOrInvalid(
        context: Context,
        geofenceId: String,
        attempt: DwellAttempt,
        nowElapsedNanos: Long,
    ): Boolean {
        val currentBoot = BootIdentity.getBootCount(context)
        return currentBoot == BootIdentity.UNKNOWN_BOOT_COUNT ||
            attempt.bootCount != currentBoot ||
            attempt.accountEpoch != GeofencePlugin.currentAccountEpoch(context) ||
            attempt.metadataGeneration != GeofenceMetadataStore(context).generation(geofenceId) ||
            nowElapsedNanos < attempt.createdAtElapsedNanos ||
            nowElapsedNanos > attempt.deadlineElapsedNanos + OVERDUE_GRACE_NANOS ||
            attempt.phase == AttemptPhase.COMPLETED ||
            isAbandonedFetching(attempt)
    }

    internal fun getAttemptRaw(context: Context, geofenceId: String): DwellAttempt? {
        val raw = prefsAttempts(context).getString(geofenceId, null) ?: return null
        return DwellAttempt.fromJson(raw)
    }

    /// Pure read: the live attempt, or null. Never cancels or notifies; stale
    /// records are discarded only by [invalidateIfStale].
    fun getAttempt(
        context: Context,
        geofenceId: String,
        nowElapsedNanos: Long = SystemClock.elapsedRealtimeNanos(),
    ): DwellAttempt? {
        val attempt = getAttemptRaw(context, geofenceId) ?: return null
        return attempt.takeUnless { isExpiredOrInvalid(context, geofenceId, it, nowElapsedNanos) }
    }

    /// Pure read: the live attempt owned by [token], or null.
    fun validateAttempt(
        context: Context,
        geofenceId: String,
        token: Long,
        nowElapsedNanos: Long = SystemClock.elapsedRealtimeNanos(),
    ): DwellAttempt? {
        if (token == 0L) return null
        return getAttempt(context, geofenceId, nowElapsedNanos)?.takeIf { it.token == token }
    }

    /// The one place a stale attempt is discarded: reports it and cancels that
    /// token only. Called at lifecycle entry points (alarm, fence transition, arm).
    fun invalidateIfStale(
        context: Context,
        geofenceId: String,
        nowElapsedNanos: Long = SystemClock.elapsedRealtimeNanos(),
    ) {
        val attempt = getAttemptRaw(context, geofenceId) ?: return
        if (!isExpiredOrInvalid(context, geofenceId, attempt, nowElapsedNanos)) return
        ArrivalObserver.invalidated(context, attempt, nowElapsedNanos)
        cancel(context, geofenceId, attempt.token)
    }

    fun updatePhase(
        context: Context,
        geofenceId: String,
        token: Long,
        newPhase: AttemptPhase,
        nowElapsedNanos: Long = SystemClock.elapsedRealtimeNanos(),
    ): DwellAttempt? {
        val attempt = validateAttempt(context, geofenceId, token, nowElapsedNanos) ?: return null
        val pid = if (newPhase.isFetching) {
            Process.myPid()
        } else {
            null
        }
        val updated = attempt.copy(phase = newPhase, fetchingPid = pid)
        saveAttempt(context, updated)
        return updated
    }

    fun arm(
        context: Context,
        geofenceId: String,
        dwellSeconds: Int,
        nextDoor: Boolean = false,
        triggeringLocation: Location? = null,
        confirmation: Boolean = false,
        sightingNanos: Long = 0L,
        nowElapsedNanos: Long = SystemClock.elapsedRealtimeNanos(),
        enteredNanos: Long = 0L,
        returnRound: Int = 0,
    ): DwellAttempt? {
        val bootCount = BootIdentity.getBootCount(context)
        if (bootCount == BootIdentity.UNKNOWN_BOOT_COUNT) {
            WalkinLog.w("dwell arm $geofenceId: unknown boot count -> failing closed")
            return null
        }

        invalidateIfStale(context, geofenceId, nowElapsedNanos)
        val existing = getAttemptRaw(context, geofenceId)
        if (existing != null && !nextDoor && isArmed(context, geofenceId, nowElapsedNanos)) {
            WalkinLog.w("dwell arm $geofenceId: already active with token ${existing.token}; keeping dwell countdown")
            return existing
        }

        val token = generateToken()
        val createdAt = nowElapsedNanos
        val meta = GeofenceMetadataStore(context).read(geofenceId)
        val deadline = createdAt + deadlineSeconds(dwellSeconds, meta, nextDoor) * 1_000_000_000L
        val scheduledDue = nowElapsedNanos + dwellSeconds * 1_000_000_000L

        var initLat: Double? = null
        var initLng: Double? = null
        var initAcc: Float? = null
        var initElapsed: Long? = null
        var initSpeed: Float? = null
        val entry = triggeringLocation?.observation()?.takeUnless { ArrivalPolicy.isInvalidFix(it) }

        if (entry != null && entry.accuracyM <= StoreResolver.MAX_ACCURACY_M) {
            val ageNanos = nowElapsedNanos - entry.elapsedRealtimeNanos
            if (ageNanos in 0..ArrivalPolicy.MAX_FIX_AGE_NANOS) {
                initLat = entry.lat
                initLng = entry.lng
                initAcc = entry.accuracyM
                initElapsed = entry.elapsedRealtimeNanos
                initSpeed = entry.speedMps
            }
        }

        val support = if (meta != null) ArrivalEvidence.support(context, meta, entry, nowElapsedNanos) else null
        val attempt = DwellAttempt(
            token = token,
            geofenceId = geofenceId,
            accountEpoch = GeofencePlugin.currentAccountEpoch(context),
            metadataGeneration = GeofenceMetadataStore(context).generation(geofenceId),
            bootCount = bootCount,
            createdAtElapsedNanos = createdAt,
            scheduledDueElapsedNanos = scheduledDue,
            deadlineElapsedNanos = deadline,
            phase = AttemptPhase.ARMED,
            isNextDoor = nextDoor,
            confirmation = confirmation,
            initialLat = initLat,
            initialLng = initLng,
            initialAccuracyM = initAcc,
            initialElapsedNanos = initElapsed,
            initialSpeedMps = initSpeed,
            entryObservation = entry,
            entryReceiptNanos = nowElapsedNanos,
            supportingObservation = support,
            sightingNanos = sightingNanos,
            enteredNanos = enteredNanos,
            returnRound = returnRound,
        )

        saveAttempt(context, attempt)

        scheduleAlarm(context, geofenceId, dwellSeconds, attempt)
        ArrivalObserver.armed(context, attempt, meta, triggeringLocation, dwellSeconds)
        return attempt
    }

    /// Seconds from arming to an attempt's deadline: the wait, every recheck it may still arm,
    /// and 120 s of slack for late alarms. The recheck budget is never below the one before
    /// 1.0.47 (the wait again, at least 30 s), so late-alarm phones keep all of their slack.
    internal fun deadlineSeconds(dwellSeconds: Int, meta: MerchantMeta?, nextDoor: Boolean): Int =
        dwellSeconds + maxOf(dwellSeconds, MIN_RECHECK_BUDGET_SECONDS,
            DwellCheckReceiver.recheckBudgetSeconds(meta, nextDoor)) + LATE_ALARM_SLACK_SECONDS

    /// Arms the first recheck from the first check, with [allowSecond] a dense arrival's second
    /// from the first, or with [look] an ordinary arrival's next look from any recheck. The
    /// deadline stays: [DwellCheckReceiver.mayLookOn] arms no look that would not fit it.
    fun armRecheck(
        context: Context,
        geofenceId: String,
        recheckSeconds: Int,
        attempt: DwellAttempt,
        priorObservation: FixObservation?,
        nowElapsedNanos: Long = SystemClock.elapsedRealtimeNanos(),
        motionRecheck: Boolean = false,
        allowSecond: Boolean = false,
        look: Boolean = false,
    ): DwellAttempt? {
        val validated = validateAttempt(context, geofenceId, attempt.token, nowElapsedNanos) ?: return null
        val nextPhase = when {
            validated.phase == AttemptPhase.FETCHING_INITIAL -> AttemptPhase.RECHECK_ARMED
            validated.phase == AttemptPhase.FETCHING_RECHECK && allowSecond -> AttemptPhase.RECHECK2_ARMED
            validated.phase.isFetching && look -> AttemptPhase.RECHECK2_ARMED
            else -> return null
        }

        val updated = validated.copy(
            phase = nextPhase,
            scheduledDueElapsedNanos = nowElapsedNanos + recheckSeconds * 1_000_000_000L,
            initialLat = priorObservation?.lat ?: validated.initialLat,
            initialLng = priorObservation?.lng ?: validated.initialLng,
            initialAccuracyM = priorObservation?.accuracyM ?: validated.initialAccuracyM,
            initialElapsedNanos = priorObservation?.elapsedRealtimeNanos ?: validated.initialElapsedNanos,
            initialSpeedMps = if (priorObservation != null) priorObservation.speedMps else validated.initialSpeedMps,
            // Only a real reported speed marks motion; activity or displacement alone does not.
            motionBoundaryNanos = maxOf(RecentMotionStore.boundary(context, validated),
                if (motionRecheck && priorObservation?.speedMps != null &&
                    priorObservation.speedMps > ArrivalPolicy.MOVING_SPEED_MPS) priorObservation.elapsedRealtimeNanos else 0L),
            motionRecheck = validated.motionRecheck || motionRecheck,
            looks = validated.looks + if (look && nextPhase == AttemptPhase.RECHECK2_ARMED) 1 else 0,
        )
        saveAttempt(context, updated)

        scheduleAlarm(context, geofenceId, recheckSeconds, updated)
        return updated
    }

    private fun scheduleAlarm(context: Context, geofenceId: String, dwellSeconds: Int, attempt: DwellAttempt) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val pi = pendingIntent(context, geofenceId, attempt.token, attempt.alarmIndex, attempt.isNextDoor)
        val at = SystemClock.elapsedRealtime() + dwellSeconds * 1000L

        val exact = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                am.canScheduleExactAlarms()
            } catch (_: Exception) {
                false
            }
        } else {
            true
        }
        WalkinLog.w("dwell arm $geofenceId: delay_s=$dwellSeconds exact=$exact recheck=${attempt.alarmIndex} next_door=${attempt.isNextDoor} token=${attempt.token}",
        )
        try {
            if (exact) {
                am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi)
            } else {
                am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi)
            }
        } catch (e: SecurityException) {
            WalkinLog.w("dwell arm $geofenceId: exact permission revoked -> inexact")
            am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi)
        }
    }

    /// Whether [geofenceId] is free for a check of its own, from an ENTER or next door. Another one
    /// keeps its place; a return ([Looks.comeBack]) to an ordinary store gives way, being slower.
    fun makeWay(context: Context, geofenceId: String): Boolean {
        val existing = getAttempt(context, geofenceId) ?: return true
        if (existing.returnRound == 0 || GeofenceMetadataStore(context).read(geofenceId)?.dense != false) return false
        cancel(context, geofenceId)
        return true
    }

    /// Ends the attempt. It says nothing about any store or the visit: only a reading does.
    fun cancel(context: Context, geofenceId: String, token: Long? = null) {
        val existing = getAttemptRaw(context, geofenceId)
        if (token != null && existing != null && existing.token != token) {
            // Token mismatch: does not own this attempt (e.g. replacement attempt exists)
            return
        }
        if (token == null && existing != null) ArrivalObserver.cancelled(context, existing, DiagnosticsReport.Outcome.CANCELLED_INVALIDATED)
        if (existing != null) DwellCheckReceiver.cancelAcquisition(geofenceId, existing.token)
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        am.cancel(pendingIntent(context, geofenceId, existing?.token ?: 0L))
        prefsAttempts(context).edit().remove(geofenceId).commit()
    }

    /// Live attempts waiting for an alarm due by [byNanos], earliest first. One taken early leaves
    /// its alarm set: a delivery that no longer matches the attempt's phase does nothing.
    fun due(context: Context, byNanos: Long): List<DwellAttempt> = prefsAttempts(context).all.keys
        .mapNotNull { getAttempt(context, it) }
        .filter { it.phase.isWaiting && it.scheduledDueElapsedNanos <= byNanos }
        .sortedWith(compareBy({ it.scheduledDueElapsedNanos }, { it.geofenceId }))

    fun clearAll(context: Context) {
        context.deleteSharedPreferences(LEGACY_ARMED_PREFS)
        WalkinLog.deleteLegacyFile(context)
        prefsAttempts(context).edit().clear().commit()
    }

    fun cancelAll(context: Context) {
        WalkinLog.deleteLegacyFile(context)
        prefsAttempts(context).all.keys.toList().forEach { cancel(context, it) }
    }

    fun geofenceIdFromIntent(intent: Intent): String? =
        intent.action?.takeIf { it.startsWith(ACTION_PREFIX) }
            ?.removePrefix(ACTION_PREFIX)

    fun tokenFromIntent(intent: Intent): Long = intent.getLongExtra(EXTRA_TOKEN, 0L)

    fun recheckIndex(intent: Intent): Int =
        if (intent.hasExtra(EXTRA_RECHECK_INDEX)) intent.getIntExtra(EXTRA_RECHECK_INDEX, -1)
        else if (intent.getBooleanExtra(EXTRA_RECHECK, false)) 1 else 0

    private fun saveAttempt(context: Context, attempt: DwellAttempt) {
        prefsAttempts(context).edit().putString(attempt.geofenceId, attempt.toJson()).commit()
    }

    fun updateEvidence(context: Context, attempt: DwellAttempt, update: (DwellAttempt) -> DwellAttempt): DwellAttempt? {
        val current = validateAttempt(context, attempt.geofenceId, attempt.token) ?: return null
        val updated = update(current)
        saveAttempt(context, updated)
        return updated
    }

    private fun generateToken(): Long {
        val t = rng.nextLong()
        return if (t == 0L) 1L else t
    }

    private fun prefsAttempts(context: Context) =
        context.getSharedPreferences(PREFS_ATTEMPTS, Context.MODE_PRIVATE)

    private fun pendingIntent(
        context: Context,
        geofenceId: String,
        token: Long,
        recheckIndex: Int = 0,
        nextDoor: Boolean = false,
    ): PendingIntent {
        val intent = Intent(context, DwellCheckReceiver::class.java).apply {
            action = ACTION_PREFIX + geofenceId
            putExtra(EXTRA_TOKEN, token)
            putExtra(EXTRA_RECHECK_INDEX, recheckIndex)
            putExtra(EXTRA_NEXT_DOOR, nextDoor)
        }
        return PendingIntent.getBroadcast(
            context,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }
}
