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
    COMPLETED,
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
    val entryObservation: FixObservation? = null,
    val entryReceiptNanos: Long = 0L,
    val supportingObservation: FixObservation? = null,
    val quarantineNanos: Long = 0L,
    val lastUncertainExitNanos: Long = 0L,
    val motionBoundaryNanos: Long = 0L,
    val stopProvenThroughNanos: Long = 0L,
    val motionRecheck: Boolean = false,
    val confirmationCandidateId: String? = null,
    val confirmationCandidateSampleNanos: Long = 0L,
    val confirmationAnchorCreatedAtMillis: Long = 0L,
    val confirmationAnchorMerchantIds: List<String> = emptyList(),
) {
    val isRecheck: Boolean get() = phase == AttemptPhase.RECHECK_ARMED || phase == AttemptPhase.FETCHING_RECHECK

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
        entryObservation?.let { put("entryObservation", it.json()) }
        put("entryReceiptNanos", entryReceiptNanos)
        supportingObservation?.let { put("supportingObservation", it.json()) }
        put("quarantineNanos", quarantineNanos)
        put("lastUncertainExitNanos", lastUncertainExitNanos)
        put("motionBoundaryNanos", motionBoundaryNanos)
        put("stopProvenThroughNanos", stopProvenThroughNanos)
        put("motionRecheck", motionRecheck)
        confirmationCandidateId?.let { put("confirmationCandidateId", it) }
        put("confirmationCandidateSampleNanos", confirmationCandidateSampleNanos)
        put("confirmationAnchorCreatedAtMillis", confirmationAnchorCreatedAtMillis)
        put("confirmationAnchorMerchantIds", org.json.JSONArray(confirmationAnchorMerchantIds))
    }.toString()

    companion object {
        fun fromJson(json: String): DwellAttempt? = try {
            val o = JSONObject(json)
            val createdAt = o.getLong("createdAtElapsedNanos")
            val scheduledDue = if (o.has("scheduledDueElapsedNanos")) o.getLong("scheduledDueElapsedNanos") else createdAt + 60_000_000_000L
            DwellAttempt(
                token = o.getLong("token"),
                geofenceId = o.getString("geofenceId"),
                accountEpoch = o.getLong("accountEpoch"),
                metadataGeneration = o.getLong("metadataGeneration"),
                bootCount = o.optInt("bootCount", BootIdentity.UNKNOWN_BOOT_COUNT),
                createdAtElapsedNanos = createdAt,
                scheduledDueElapsedNanos = scheduledDue,
                deadlineElapsedNanos = o.getLong("deadlineElapsedNanos"),
                phase = AttemptPhase.valueOf(o.optString("phase", AttemptPhase.ARMED.name)),
                isNextDoor = o.optBoolean("isNextDoor", false),
                confirmation = o.optBoolean("confirmation", false),
                fetchingPid = if (o.has("fetchingPid") && !o.isNull("fetchingPid")) o.getInt("fetchingPid") else null,
                initialLat = if (o.has("initialLat") && !o.isNull("initialLat")) o.getDouble("initialLat") else null,
                initialLng = if (o.has("initialLng") && !o.isNull("initialLng")) o.getDouble("initialLng") else null,
                initialAccuracyM = if (o.has("initialAccuracyM") && !o.isNull("initialAccuracyM")) o.getDouble("initialAccuracyM").toFloat() else null,
                initialElapsedNanos = if (o.has("initialElapsedNanos") && !o.isNull("initialElapsedNanos")) o.getLong("initialElapsedNanos") else null,
                entryObservation = observationFromJson(o.optJSONObject("entryObservation")),
                entryReceiptNanos = o.optLong("entryReceiptNanos", 0L),
                supportingObservation = observationFromJson(o.optJSONObject("supportingObservation")),
                quarantineNanos = o.optLong("quarantineNanos", 0L),
                lastUncertainExitNanos = o.optLong("lastUncertainExitNanos", 0L),
                motionBoundaryNanos = o.optLong("motionBoundaryNanos", 0L),
                stopProvenThroughNanos = o.optLong("stopProvenThroughNanos", 0L),
                motionRecheck = o.optBoolean("motionRecheck", false),
                confirmationCandidateId = o.optString("confirmationCandidateId", "").ifEmpty { null },
                confirmationCandidateSampleNanos = o.optLong("confirmationCandidateSampleNanos", 0L),
                confirmationAnchorCreatedAtMillis = o.optLong("confirmationAnchorCreatedAtMillis", 0L),
                confirmationAnchorMerchantIds = o.optJSONArray("confirmationAnchorMerchantIds")?.let { a ->
                    (0 until a.length()).map { a.getString(it) }
                } ?: emptyList(),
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
    const val MIN_RECHECK_SECONDS = 30
    private const val ACTION_PREFIX = "com.appsoflife.swipewise.DWELL_CHECK:"
    private const val EXTRA_TOKEN = "token"
    private const val EXTRA_RECHECK = "recheck"
    private const val EXTRA_NEXT_DOOR = "next_door"
    private const val PREFS = "swipewise_dwell_armed"
    private const val PREFS_ATTEMPTS = "swipewise_dwell_attempts"
    internal const val OVERDUE_GRACE_NANOS = 30_000_000_000L // 30s grace for alarm firing delay

    private val rng = Random()

    fun isArmed(
        context: Context,
        geofenceId: String,
        nowElapsedNanos: Long = SystemClock.elapsedRealtimeNanos(),
    ): Boolean {
        val attempt = getAttempt(context, geofenceId, nowElapsedNanos) ?: return false
        return attempt.phase in setOf(
            AttemptPhase.ARMED,
            AttemptPhase.FETCHING_INITIAL,
            AttemptPhase.RECHECK_ARMED,
            AttemptPhase.FETCHING_RECHECK,
        )
    }

    fun isAbandonedFetching(attempt: DwellAttempt): Boolean {
        if (attempt.phase != AttemptPhase.FETCHING_INITIAL && attempt.phase != AttemptPhase.FETCHING_RECHECK) return false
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
        val pid = if (newPhase == AttemptPhase.FETCHING_INITIAL || newPhase == AttemptPhase.FETCHING_RECHECK) {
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
        recheck: Boolean = false,
        nextDoor: Boolean = false,
        triggeringLocation: Location? = null,
        confirmation: Boolean = false,
        nowElapsedNanos: Long = SystemClock.elapsedRealtimeNanos(),
    ): DwellAttempt? {
        val bootCount = BootIdentity.getBootCount(context)
        if (bootCount == BootIdentity.UNKNOWN_BOOT_COUNT) {
            WalkinLog.w(context, "dwell arm $geofenceId: unknown boot count -> failing closed")
            return null
        }

        invalidateIfStale(context, geofenceId, nowElapsedNanos)
        val existing = getAttemptRaw(context, geofenceId)
        if (existing != null && !recheck && !nextDoor && isArmed(context, geofenceId, nowElapsedNanos)) {
            WalkinLog.w(context, "dwell arm $geofenceId: already active with token ${existing.token}; keeping dwell countdown")
            return existing
        }

        val token = if (recheck && existing != null) existing.token else generateToken()
        val createdAt = if (recheck && existing != null) existing.createdAtElapsedNanos else nowElapsedNanos
        val deadline = if (recheck && existing != null) {
            existing.deadlineElapsedNanos
        } else {
            val recheckBudget = maxOf(dwellSeconds, MIN_RECHECK_SECONDS)
            val totalSeconds = dwellSeconds + recheckBudget + 120
            createdAt + totalSeconds * 1_000_000_000L
        }
        val scheduledDue = nowElapsedNanos + dwellSeconds * 1_000_000_000L

        var initLat: Double? = if (recheck) existing?.initialLat else null
        var initLng: Double? = if (recheck) existing?.initialLng else null
        var initAcc: Float? = if (recheck) existing?.initialAccuracyM else null
        var initElapsed: Long? = if (recheck) existing?.initialElapsedNanos else null
        val entry = triggeringLocation?.observation()?.takeUnless { ArrivalPolicy.isInvalidFix(it) }

        if (!recheck && entry != null &&
            entry.accuracyM <= StoreResolver.MAX_ACCURACY_M
        ) {
            val ageNanos = nowElapsedNanos - entry.elapsedRealtimeNanos
            if (ageNanos in 0..ArrivalPolicy.MAX_FIX_AGE_NANOS) {
                initLat = entry.lat
                initLng = entry.lng
                initAcc = entry.accuracyM
                initElapsed = entry.elapsedRealtimeNanos
            }
        }

        val meta = GeofenceMetadataStore(context).read(geofenceId)
        val support = if (meta != null) ArrivalEvidence.support(context, meta, entry, nowElapsedNanos) else null
        val confirmationVisit = if (confirmation && !recheck) VisitLock.read(context) else null
        val attempt = DwellAttempt(
            token = token,
            geofenceId = geofenceId,
            accountEpoch = GeofencePlugin.currentAccountEpoch(context),
            metadataGeneration = GeofenceMetadataStore(context).generation(geofenceId),
            bootCount = bootCount,
            createdAtElapsedNanos = createdAt,
            scheduledDueElapsedNanos = scheduledDue,
            deadlineElapsedNanos = deadline,
            phase = if (recheck) AttemptPhase.RECHECK_ARMED else AttemptPhase.ARMED,
            isNextDoor = nextDoor,
            confirmation = confirmation,
            initialLat = initLat,
            initialLng = initLng,
            initialAccuracyM = initAcc,
            initialElapsedNanos = initElapsed,
            entryObservation = if (recheck) existing?.entryObservation else entry,
            entryReceiptNanos = if (recheck) existing?.entryReceiptNanos ?: 0L else nowElapsedNanos,
            supportingObservation = if (recheck) existing?.supportingObservation else support,
            quarantineNanos = if (recheck) existing?.quarantineNanos ?: 0L else 0L,
            lastUncertainExitNanos = if (recheck) existing?.lastUncertainExitNanos ?: 0L else 0L,
            motionBoundaryNanos = if (recheck) existing?.motionBoundaryNanos ?: 0L else 0L,
            stopProvenThroughNanos = if (recheck) existing?.stopProvenThroughNanos ?: 0L else 0L,
            motionRecheck = if (recheck) existing?.motionRecheck ?: false else false,
            confirmationCandidateId = if (recheck) existing?.confirmationCandidateId else confirmationVisit?.nextDoorCandidateId,
            confirmationCandidateSampleNanos = if (recheck) existing?.confirmationCandidateSampleNanos ?: 0L
                else confirmationVisit?.candidateSampleNanos ?: 0L,
            confirmationAnchorCreatedAtMillis = if (recheck) existing?.confirmationAnchorCreatedAtMillis ?: 0L
                else confirmationVisit?.createdAtMillis ?: 0L,
            confirmationAnchorMerchantIds = if (recheck) existing?.confirmationAnchorMerchantIds ?: emptyList()
                else confirmationVisit?.merchantIds ?: emptyList(),
        )

        saveAttempt(context, attempt)
        prefs(context).edit()
            .putLong(geofenceId, System.currentTimeMillis() + dwellSeconds * 1000L)
            .apply()

        scheduleAlarm(context, geofenceId, dwellSeconds, attempt)
        if (!(recheck && existing != null)) ArrivalObserver.armed(context, attempt, meta, triggeringLocation, dwellSeconds)
        return attempt
    }

    fun armRecheck(
        context: Context,
        geofenceId: String,
        dwellSeconds: Int,
        attempt: DwellAttempt,
        priorObservation: FixObservation?,
        nowElapsedNanos: Long = SystemClock.elapsedRealtimeNanos(),
        motionRecheck: Boolean = false,
    ): DwellAttempt? {
        val validated = validateAttempt(context, geofenceId, attempt.token, nowElapsedNanos) ?: return null
        if (validated.phase != AttemptPhase.FETCHING_INITIAL) return null

        val recheckSeconds = maxOf(dwellSeconds, MIN_RECHECK_SECONDS)
        val updated = validated.copy(
            phase = AttemptPhase.RECHECK_ARMED,
            scheduledDueElapsedNanos = nowElapsedNanos + recheckSeconds * 1_000_000_000L,
            initialLat = priorObservation?.lat ?: validated.initialLat,
            initialLng = priorObservation?.lng ?: validated.initialLng,
            initialAccuracyM = priorObservation?.accuracyM ?: validated.initialAccuracyM,
            initialElapsedNanos = priorObservation?.elapsedRealtimeNanos ?: validated.initialElapsedNanos,
            motionBoundaryNanos = maxOf(RecentMotionStore.boundary(context, validated),
                if (motionRecheck) priorObservation?.elapsedRealtimeNanos ?: nowElapsedNanos else 0L),
            motionRecheck = validated.motionRecheck || motionRecheck,
        )
        saveAttempt(context, updated)
        prefs(context).edit()
            .putLong(geofenceId, System.currentTimeMillis() + recheckSeconds * 1000L)
            .apply()

        scheduleAlarm(context, geofenceId, recheckSeconds, updated)
        return updated
    }

    private fun scheduleAlarm(context: Context, geofenceId: String, dwellSeconds: Int, attempt: DwellAttempt) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val pi = pendingIntent(context, geofenceId, attempt.token, attempt.isRecheck, attempt.isNextDoor)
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
        WalkinLog.w(
            context,
            "dwell arm $geofenceId: delay_s=$dwellSeconds exact=$exact recheck=${attempt.isRecheck} next_door=${attempt.isNextDoor} token=${attempt.token}",
        )
        try {
            if (exact) {
                am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi)
            } else {
                am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi)
            }
        } catch (e: SecurityException) {
            WalkinLog.w(context, "dwell arm $geofenceId: exact permission revoked -> inexact")
            am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi)
        }
    }

    /// Ends the attempt without judging its next-door candidate: expiry, metadata
    /// rewrites, missing fixes and permission loss are not evidence of absence.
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
        markFired(context, geofenceId)
        prefsAttempts(context).edit().remove(geofenceId).apply()
    }

    /// Ends the attempt with a decision that the user is not at its next-door
    /// candidate, spending that candidate. The only place a confirmation is consumed.
    fun reject(context: Context, geofenceId: String, token: Long) {
        val existing = getAttemptRaw(context, geofenceId)
        if (existing?.token == token) VisitLock.consumeConfirmation(context, existing)
        cancel(context, geofenceId, token)
    }

    fun markFired(context: Context, geofenceId: String) {
        prefs(context).edit().remove(geofenceId).apply()
    }

    fun clearAll(context: Context) {
        prefs(context).edit().clear().apply()
        prefsAttempts(context).edit().clear().apply()
    }

    fun cancelAll(context: Context) {
        prefsAttempts(context).all.keys.toList().forEach { cancel(context, it) }
        prefs(context).all.keys.toList().forEach { cancel(context, it) }
    }

    fun geofenceIdFromIntent(intent: Intent): String? =
        intent.action?.takeIf { it.startsWith(ACTION_PREFIX) }
            ?.removePrefix(ACTION_PREFIX)

    fun tokenFromIntent(intent: Intent): Long = intent.getLongExtra(EXTRA_TOKEN, 0L)

    fun isRecheck(intent: Intent): Boolean = intent.getBooleanExtra(EXTRA_RECHECK, false)

    fun isNextDoor(intent: Intent): Boolean = intent.getBooleanExtra(EXTRA_NEXT_DOOR, false)

    private fun saveAttempt(context: Context, attempt: DwellAttempt) {
        prefsAttempts(context).edit().putString(attempt.geofenceId, attempt.toJson()).apply()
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

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun prefsAttempts(context: Context) =
        context.getSharedPreferences(PREFS_ATTEMPTS, Context.MODE_PRIVATE)

    private fun pendingIntent(
        context: Context,
        geofenceId: String,
        token: Long,
        recheck: Boolean = false,
        nextDoor: Boolean = false,
    ): PendingIntent {
        val intent = Intent(context, DwellCheckReceiver::class.java).apply {
            action = ACTION_PREFIX + geofenceId
            putExtra(EXTRA_TOKEN, token)
            putExtra(EXTRA_RECHECK, recheck)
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
