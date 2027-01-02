package com.appsoflife.swipewise

import android.app.NotificationManager
import android.content.Context
import android.location.Location
import android.os.Build
import android.os.SystemClock
import androidx.core.app.NotificationManagerCompat
import com.appsoflife.swipewise.DiagnosticsReport.AcquisitionCompletion
import com.appsoflife.swipewise.DiagnosticsReport.Outcome
import com.google.android.gms.location.ActivityTransition
import com.google.android.gms.location.DetectedActivity

/**
 * Diagnostics observer for the arrival pipeline. It only reads attempt state and
 * enqueues categorical observations; every call swallows failures so it can never
 * change an arrival decision, timing or ordering. No IDs, names or coordinates leave here.
 */
internal object ArrivalObserver {
    private const val NANOS_PER_MS = 1_000_000L
    private const val MAX_MS = 3_600_000L
    private const val DEADLINE_GRACE_MS = 2 * 60_000L
    /** The last fix at car speed: boot and sample time only. Diagnostics only, never read by arrivals. */
    private const val CAR_SPEED_PREFS = "swipewise_diagnostics_car_speed"

    /** Test seam only. */
    @Volatile internal var recorder: (Context) -> DiagnosticsController = { DiagnosticsController.get(it) }
    @Volatile internal var captureCapabilities: (Context) -> DiagnosticsReport.Capabilities =
        { DiagnosticsEnvironment.capture(it).capabilities }

    /** The one DwellOutcome → wire outcome mapping. Exhaustive by construction. */
    fun outcomeOf(outcome: DwellOutcome): Outcome = when (outcome) {
        DwellOutcome.POSTED -> Outcome.VERIFIED
        DwellOutcome.POSTED_APPROXIMATE -> Outcome.APPROXIMATE
        DwellOutcome.NO_META -> Outcome.CANCELLED_INVALIDATED
        DwellOutcome.OUTSIDE_FENCE -> Outcome.REJECTED_OUTSIDE
        DwellOutcome.NO_FIX_TIMEOUT -> Outcome.REJECTED_NO_FIX
        DwellOutcome.NO_FIX_NULL -> Outcome.REJECTED_NO_FIX
        DwellOutcome.NO_FIX_ERROR -> Outcome.REJECTED_NO_FIX
        DwellOutcome.NO_FIX_SECURITY -> Outcome.REJECTED_SECURITY
        DwellOutcome.INVALID_FIX -> Outcome.REJECTED_INVALID
        DwellOutcome.STALE_FIX -> Outcome.REJECTED_STALE
        DwellOutcome.MUTED -> Outcome.SUPPRESSED_MUTED
        DwellOutcome.MERCHANT_COOLDOWN -> Outcome.SUPPRESSED_COOLDOWN
        DwellOutcome.MOVING_RECHECK -> Outcome.REJECTED_MOTION
        DwellOutcome.COARSE_RECHECK -> Outcome.REJECTED_COARSE
        DwellOutcome.NOT_AT_STORE -> Outcome.REJECTED_OUTSIDE
        DwellOutcome.NOTIFICATIONS_OFF -> Outcome.NOTIFICATIONS_DISABLED
        DwellOutcome.SAME_VISIT -> Outcome.SUPPRESSED_SAME_VISIT
    }

    /** Only exact completion reasons; a sample without a known source stays absent. */
    fun completionOf(result: AcquisitionResult): AcquisitionCompletion? = when (result.end) {
        AcquisitionEnd.SAMPLE -> when (result.source) {
            AcquisitionSource.CURRENT -> AcquisitionCompletion.CURRENT
            AcquisitionSource.ACTIVE_UPDATE -> AcquisitionCompletion.ACTIVE_UPDATE
            null -> null
        }
        AcquisitionEnd.TIMEOUT -> AcquisitionCompletion.TIMEOUT
        AcquisitionEnd.SECURITY -> AcquisitionCompletion.SECURITY
        AcquisitionEnd.ERROR -> AcquisitionCompletion.API_ERROR
    }

    /** Arrival policy 3 and 4 details for one decision event; each stays absent when unknown. */
    data class Detail(
        val motionReject: DiagnosticsReport.MotionRejectReason? = null,
        val stopProof: DiagnosticsReport.StopProof? = null,
        /** Unmuted stores offered after resolution, at most [StoreResolver.MAX_OPTIONS] (8). */
        val candidates: Int? = null,
        val truncated: Boolean? = null,
        val nearest: DiagnosticsReport.NearestStore? = null,
        val activity: DiagnosticsReport.ActivityKind? = null,
        val activityAge: DiagnosticsReport.ActivityAge? = null,
        val fixSpeed: DiagnosticsReport.FixSpeed? = null,
        /** Kept only on a same-visit decision. */
        val sameVisitRule: DiagnosticsReport.SameVisitRule? = null,
        val displacement: DiagnosticsReport.Displacement? = null,
        val lastCarSpeed: DiagnosticsReport.CarSpeedGap? = null,
        val storeApproach: DiagnosticsReport.StoreApproach? = null,
        val runnerUpGap: DiagnosticsReport.RunnerUpGap? = null,
        val visitBreak: DiagnosticsReport.VisitBreak? = null,
    )

    /**
     * What a dwell check knew when it decided: the activity, and with a [fix] (accepted
     * or not) its nearest store and speed, and its distance from a [prior] fix. Empty when
     * nothing would be recorded.
     */
    fun atCheck(context: Context, fix: Location?, nowNanos: Long, prior: FixObservation? = null): Detail = try {
        if (!recorder(context).mayRecord()) Detail() else {
            val (activity, age) = activityOf(ActivityState.getObservation(context, nowNanos), nowNanos)
            val current = fix?.observation()
            Detail(nearest = fix?.let { nearestStore(context, it) },
                fixSpeed = fix?.let { DiagnosticsReport.FixSpeed.of(if (it.hasSpeed()) it.speed else null) },
                activity = activity, activityAge = age,
                displacement = current?.let { displacement(prior, it) },
                lastCarSpeed = lastCarSpeed(context, nowNanos),
                storeApproach = current?.let { storeApproach(context, prior, it) },
                runnerUpGap = fix?.let { runnerUpGap(context, it) })
        }
    } catch (_: Exception) {
        Detail()
    }

    /** Only an ENTER names the activity; its age is unknown with it. */
    internal fun activityOf(observation: ActivityObservation?, nowNanos: Long):
        Pair<DiagnosticsReport.ActivityKind, DiagnosticsReport.ActivityAge> {
        val kind = when {
            observation == null || observation.transitionType != ActivityTransition.ACTIVITY_TRANSITION_ENTER ->
                DiagnosticsReport.ActivityKind.UNKNOWN
            observation.type == DetectedActivity.STILL -> DiagnosticsReport.ActivityKind.STILL
            observation.type == DetectedActivity.WALKING -> DiagnosticsReport.ActivityKind.WALKING
            observation.type == DetectedActivity.IN_VEHICLE -> DiagnosticsReport.ActivityKind.IN_VEHICLE
            else -> DiagnosticsReport.ActivityKind.UNKNOWN
        }
        if (observation == null || kind == DiagnosticsReport.ActivityKind.UNKNOWN) {
            return DiagnosticsReport.ActivityKind.UNKNOWN to DiagnosticsReport.ActivityAge.UNKNOWN
        }
        return kind to DiagnosticsReport.ActivityAge.of(nowNanos - observation.elapsedRealtimeNanos)
    }

    /** How far this check's fix is from the attempt's earlier one; null unless both are valid and this one is newer. */
    internal fun displacement(prior: FixObservation?, current: FixObservation): DiagnosticsReport.Displacement? =
        if (prior == null || ArrivalPolicy.isInvalidFix(prior) || ArrivalPolicy.isInvalidFix(current) ||
            current.elapsedRealtimeNanos <= prior.elapsedRealtimeNanos) null
        else DiagnosticsReport.Displacement.of(distanceM(prior.lat, prior.lng, current.lat, current.lng))

    /** The visit rule that held a check; null when the visit lets it alert. */
    internal fun sameVisitRule(decision: VisitDecision): DiagnosticsReport.SameVisitRule? = when (decision) {
        is VisitDecision.NewVisit -> null
        is VisitDecision.Recheck -> DiagnosticsReport.SameVisitRule.RECHECK_CANDIDATE
        is VisitDecision.Held ->
            if (decision.rule == HoldRule.SAME_VISIT && decision.confirmNextDoor) DiagnosticsReport.SameVisitRule.FIRST_CANDIDATE_ARMED
            else DiagnosticsReport.SameVisitRule.valueOf(decision.rule.name)
    }

    /** Bucket of the fix's distance to the edge of the nearest registered store; null when none or on error.
     *  Only [atCheck] calls it, after its own mayRecord check. */
    fun nearestStore(context: Context, fix: Location): DiagnosticsReport.NearestStore? =
        nearestM(context, fix.latitude, fix.longitude)?.let { DiagnosticsReport.NearestStore.of(it) }

    private fun nearestM(context: Context, lat: Double, lng: Double): Double? = try {
        val stores = GeofenceMetadataStore(context).readAll().flatMap { it.options }
        StoreResolver.nearestM(StoreResolver.candidates(stores, lat, lng, Double.MAX_VALUE))
    } catch (_: Exception) {
        null
    }

    /**
     * Second-nearest minus nearest store edge, over the stores [nearestM] measures (plaza pins
     * dropped when a store is in reach), one entry per store. Null on error.
     */
    private fun runnerUpGap(context: Context, fix: Location): DiagnosticsReport.RunnerUpGap? = try {
        val stores = GeofenceMetadataStore(context).readAll().flatMap { it.options }
        val eligible = StoreResolver.candidates(stores, fix.latitude, fix.longitude, Double.MAX_VALUE)
            .filter { it.option.walkinEligible }
        val sorted = eligible.filterNot { it.option.plaza }.ifEmpty { eligible }
            .sortedBy { it.distanceM }.distinctBy { it.option.merchantId }
        // No store at all: no bucket, like nearestStoreBucket.
        if (sorted.isEmpty()) null
        else DiagnosticsReport.RunnerUpGap.of(if (sorted.size < 2) null else sorted[1].distanceM - sorted[0].distanceM)
    } catch (_: Exception) {
        null
    }

    /**
     * The phone was seen leaving the spot of the last alert, at [fix] (a reliable EXIT of the
     * visit's fence, or a fix 250 m away). Sets the stay of alerts posted before it.
     */
    fun leftAlert(context: Context, fix: FixObservation) = guard {
        if (!recorder(context).mayRecord()) return@guard
        val now = SystemClock.elapsedRealtimeNanos()
        if (fix.elapsedRealtimeNanos > now) return@guard
        recorder(context).observeStay(System.currentTimeMillis() - (now - fix.elapsedRealtimeNanos) / NANOS_PER_MS)
    }

    /**
     * The alert of attempt [token] was withdrawn at car speed ([healed]) or its visit ended far
     * away, as [fix] showed. Its sample time decides the half hour, read here so the queue cannot age it.
     */
    fun healed(context: Context, token: Long, healed: Boolean, fix: FixObservation) = guard {
        if (!recorder(context).mayRecord()) return@guard
        val now = SystemClock.elapsedRealtimeNanos()
        if (fix.elapsedRealtimeNanos > now) return@guard
        recorder(context).observeHealed(token, healed, System.currentTimeMillis() - (now - fix.elapsedRealtimeNanos) / NANOS_PER_MS)
    }

    /** An ordinary store's precise alert was posted: what [Arrival] knew at [nowNanos]. Before its [buzz]. */
    fun arrival(context: Context, token: Long, verdict: Arrival.Verdict, nowNanos: Long) = guard {
        if (!recorder(context).mayRecord()) return@guard
        val evidence = Arrival.evidence(context)
        recorder(context).observeArrival(token, verdict.proof?.let(::proofOf), evidence.stepsReadable, evidence.activitySilent(nowNanos))
    }

    /** Steps and activity are one value: which of the two showed it is not disclosed. */
    private fun proofOf(proof: Arrival.Proof): DiagnosticsReport.ArrivalProof = when (proof) {
        Arrival.Proof.NO_WHEELS -> DiagnosticsReport.ArrivalProof.NO_WHEELS
        Arrival.Proof.STEPS, Arrival.Proof.ACTIVITY -> DiagnosticsReport.ArrivalProof.ON_FOOT
        Arrival.Proof.STAYED -> DiagnosticsReport.ArrivalProof.STAYED
    }

    /**
     * The alert of attempt [token] was posted quietly (PENDING), or its buzz ended as [buzz].
     * [proof] and [rolledIn]: why it buzzed.
     */
    fun buzz(context: Context, token: Long, buzz: DiagnosticsReport.Buzz, proof: Arrival.Proof? = null,
        rolledIn: Boolean? = null) = guard {
        if (recorder(context).mayRecord()) recorder(context).observeBuzz(token, buzz, proof?.let(::proofOf), rolledIn)
    }

    /** [visit] is about to end by a departure: its alert goes unheard when it still owes its buzz. */
    fun buzzWithdrawn(context: Context, visit: VisitLock.Visit) = guard {
        if (Looks.waiting(context) == visit) visit.attemptToken?.let { buzz(context, it, DiagnosticsReport.Buzz.WITHDRAWN) }
    }

    /**
     * The alert of attempt [token] no longer waits for its buzz ([Looks]). Why is not
     * recorded: it could say what the user did. Nothing when it buzzed already or a newer alert
     * took its place; a withdrawn one has its ending.
     */
    fun buzzUnwanted(context: Context, token: Long) = guard {
        val visit = VisitLock.read(context)
        if (visit != null && (visit.attemptToken != token || !visit.quiet)) return@guard
        buzz(context, token, DiagnosticsReport.Buzz.NOT_BUZZED)
    }

    /**
     * Any fix the app received (a fence's triggering location, a check's fix): when it is fresh,
     * sharp and reliably outside registered store areas, it ends the stay of unalerted attempts
     * started on them. The clock is read here, by the caller, so the queue cannot age the fix.
     */
    fun observeUnalertedStay(context: Context, fix: FixObservation?) = guard {
        if (fix == null || !recorder(context).mayRecord()) return@guard
        val now = SystemClock.elapsedRealtimeNanos()
        val wall = System.currentTimeMillis()
        if (!ArrivalPolicy.isFresh(fix, now)) return@guard
        val keys = GeofenceMetadataStore(context).readAll().filter { m ->
            m.lat != null && m.lng != null && m.radiusM != null &&
                ArrivalPolicy.reliableExit(fix, FenceGeometry(m.lat, m.lng, m.radiusM), now)
        }.map { fenceKey(it.geofenceId) }.toSet()
        if (keys.isEmpty()) return@guard
        recorder(context).observeUnalertedStay(keys, wall - (now - fix.elapsedRealtimeNanos) / NANOS_PER_MS)
    }

    /** Store areas replaced or removed: their unalerted stays can no longer be seen. */
    fun fencesRemoved(context: Context, geofenceIds: Collection<String>) = guard {
        if (geofenceIds.isEmpty() || !recorder(context).mayRecord()) return@guard
        recorder(context).fencesRemoved(geofenceIds.map(::fenceKey).toSet())
    }

    fun allFencesRemoved(context: Context) = guard {
        if (!recorder(context).mayRecord()) return@guard
        recorder(context).allFencesRemoved()
    }

    /** One-way key of a store area's local id, so its exit can be matched; never leaves the phone. */
    internal fun fenceKey(geofenceId: String): String =
        java.security.MessageDigest.getInstance("SHA-256").digest(geofenceId.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    /** Same validity rule as [displacement]: both fixes valid and this one newer. */
    internal fun storeApproach(context: Context, prior: FixObservation?, current: FixObservation): DiagnosticsReport.StoreApproach? {
        if (displacement(prior, current) == null) return null
        val before = nearestM(context, prior!!.lat, prior.lng) ?: return null
        val after = nearestM(context, current.lat, current.lng) ?: return null
        return DiagnosticsReport.StoreApproach.of(before, after)
    }

    /**
     * Any fix the app already received (a fence's triggering location, a check's fix). One at
     * [DiagnosticsReport.CarSpeedGap.CAR_SPEED_MPS] or faster is remembered (its time only) and
     * sets the departure of alerts posted before it. Diagnostics only: arrivals never read it.
     */
    fun sawFix(context: Context, fix: FixObservation?) = guard {
        if (fix == null || !recorder(context).mayRecord()) return@guard
        val speed = fix.speedMps ?: return@guard
        if (ArrivalPolicy.isInvalidFix(fix) || fix.accuracyM > ArrivalPolicy.MAX_ACCURACY_M ||
            speed < DiagnosticsReport.CarSpeedGap.CAR_SPEED_MPS) return@guard
        val now = SystemClock.elapsedRealtimeNanos()
        if (fix.elapsedRealtimeNanos > now) return@guard
        recorder(context).observeCarSpeed(System.currentTimeMillis() - (now - fix.elapsedRealtimeNanos) / NANOS_PER_MS,
            BootIdentity.getBootCount(context), fix.elapsedRealtimeNanos)
    }

    /** Only [DiagnosticsController.observeCarSpeed] calls it, once collection is known to be on. */
    internal fun rememberCarSpeed(context: Context, boot: Int, sampleNanos: Long) {
        val prefs = context.getSharedPreferences(CAR_SPEED_PREFS, Context.MODE_PRIVATE)
        if (prefs.getInt("boot", BootIdentity.UNKNOWN_BOOT_COUNT) != boot || prefs.getLong("sample", 0L) < sampleNanos) {
            prefs.edit().putInt("boot", boot).putLong("sample", sampleNanos).commit()
        }
    }

    /** How long before [nowNanos] the last car-speed fix was; NONE when unknown or over 30 minutes. */
    internal fun lastCarSpeed(context: Context, nowNanos: Long): DiagnosticsReport.CarSpeedGap {
        val prefs = context.getSharedPreferences(CAR_SPEED_PREFS, Context.MODE_PRIVATE)
        val boot = BootIdentity.getBootCount(context)
        val sample = prefs.getLong("sample", 0L)
        if (boot == BootIdentity.UNKNOWN_BOOT_COUNT || prefs.getInt("boot", BootIdentity.UNKNOWN_BOOT_COUNT) != boot ||
            sample <= 0L) return DiagnosticsReport.CarSpeedGap.NONE
        return DiagnosticsReport.CarSpeedGap.of((nowNanos - sample) / NANOS_PER_MS)
    }

    fun clearCarSpeed(context: Context) {
        context.getSharedPreferences(CAR_SPEED_PREFS, Context.MODE_PRIVATE).edit().clear().commit()
    }

    /** New attempt armed: begin, then ENTER (or NEXT_DOOR) and ARM. */
    fun armed(context: Context, attempt: DwellAttempt, meta: MerchantMeta?, entry: Location?, dwellSeconds: Int) = guard {
        // Capturing capabilities costs ~10 binder calls; skip it when nothing would be recorded.
        if (!recorder(context).mayRecord()) return@guard
        val start = DiagnosticsController.AttemptStart(
            context = when {
                meta == null -> DiagnosticsReport.Context.UNKNOWN
                meta.dense -> DiagnosticsReport.Context.DENSE
                meta.options.any { it.category == "Gas" } -> DiagnosticsReport.Context.GAS
                else -> DiagnosticsReport.Context.BASELINE
            },
            effectiveDwellSeconds = dwellSeconds.coerceIn(1, 3600),
            // The first check's fix-age limit (DwellCheckReceiver): 15 s dense, 120 s after ENTER otherwise.
            verificationMode = when {
                meta == null -> DiagnosticsReport.VerificationMode.UNKNOWN
                meta.dense || attempt.returnRound > 0 -> DiagnosticsReport.VerificationMode.FRESH_REQUIRED
                else -> DiagnosticsReport.VerificationMode.BALANCED
            },
            entryQuality = entryQuality(entry, attempt.entryReceiptNanos),
            capabilities = capabilities(context),
            deadlineElapsedMillis = (attempt.deadlineElapsedNanos + NANOS_PER_MS - 1) / NANOS_PER_MS + DEADLINE_GRACE_MS,
            contextSource = meta?.contextSource,
            returnRound = attempt.returnRound.takeIf { it > 0 },
            fenceRadius = meta?.radiusM?.let { DiagnosticsReport.FenceRadius.of(it) },
            fenceKey = fenceKey(attempt.geofenceId),
        )
        val controller = recorder(context)
        controller.beginAttempt(attempt.token, start)
        val first = if (attempt.isNextDoor) DiagnosticsReport.Stage.NEXT_DOOR else DiagnosticsReport.Stage.ENTER
        controller.observeAttemptEvent(attempt.token, DiagnosticsReport.Event(first, ms(attempt, attempt.entryReceiptNanos),
            enterLag = if (attempt.isNextDoor) null else enterLagBucket(entry, attempt.entryReceiptNanos),
            entrySpeed = if (attempt.isNextDoor) null
                else DiagnosticsReport.FixSpeed.of(if (entry != null && entry.hasSpeed()) entry.speed else null)))
        controller.observeAttemptEvent(attempt.token, DiagnosticsReport.Event(DiagnosticsReport.Stage.ARM,
            ms(attempt, attempt.entryReceiptNanos), scheduledDelayMs = ms(attempt, attempt.scheduledDueElapsedNanos)))
    }

    fun alarm(context: Context, attempt: DwellAttempt, nowNanos: Long) = guard {
        event(context, attempt, DiagnosticsReport.Event(DiagnosticsReport.Stage.ALARM, ms(attempt, nowNanos), check(attempt),
            scheduledDelayMs = ms(attempt, attempt.scheduledDueElapsedNanos)))
    }

    fun acquired(context: Context, attempt: DwellAttempt, startNanos: Long, fix: Location?, completion: AcquisitionCompletion?) = guard {
        val now = SystemClock.elapsedRealtimeNanos()
        val waited = (now - startNanos) / NANOS_PER_MS
        event(context, attempt, DiagnosticsReport.Event(DiagnosticsReport.Stage.ACQUISITION_RESULT, ms(attempt, now),
            check(attempt), acquisitionMs = waited.takeIf { it in 0L..8_000L }?.toInt(),
            fixAge = ageBucket(fix, now), fixAccuracy = accuracyBucket(fix), acquisitionCompletion = completion,
            fixPostEnter = if (attempt.isNextDoor) null
                else DiagnosticsReport.FixPostEnter.of(fix?.elapsedRealtimeNanos, attempt.entryReceiptNanos)))
    }

    /** [attempt] is the re-validated one, so its support is the one the advice used. */
    fun fallback(context: Context, attempt: DwellAttempt) = guard {
        val support = attempt.supportingObservation
        event(context, attempt, DiagnosticsReport.Event(DiagnosticsReport.Stage.FALLBACK,
            ms(attempt, SystemClock.elapsedRealtimeNanos()), check(attempt),
            supportSpeed = support?.let { DiagnosticsReport.FixSpeed.of(it.speedMps) },
            supportPostEnter = support?.let { DiagnosticsReport.FixPostEnter.of(it.elapsedRealtimeNanos, attempt.entryReceiptNanos) }))
    }

    fun submitted(context: Context, attempt: DwellAttempt, posted: Boolean) = guard {
        val outcome = when (notification(context, posted)) {
            DiagnosticsReport.Notification.SUBMITTED -> Outcome.NOTIFICATION_SUBMITTED
            DiagnosticsReport.Notification.DISABLED -> Outcome.NOTIFICATIONS_DISABLED
            else -> Outcome.NOTIFICATION_FAILED
        }
        event(context, attempt, DiagnosticsReport.Event(DiagnosticsReport.Stage.NOTIFICATION_SUBMISSION,
            ms(attempt, SystemClock.elapsedRealtimeNanos()), check(attempt), outcome = outcome))
    }

    /** A dwell-check decision; terminal unless the same attempt was re-armed for a recheck. */
    fun decided(context: Context, attempt: DwellAttempt, outcome: DwellOutcome, detail: Detail = Detail()) = guard {
        val stored = DwellAlarms.getAttemptRaw(context, attempt.geofenceId)
        val live = stored?.token == attempt.token && stored.phase.isRecheckWaiting
        val notification = when (outcome) {
            DwellOutcome.POSTED, DwellOutcome.POSTED_APPROXIMATE -> DiagnosticsReport.Notification.SUBMITTED
            DwellOutcome.NOTIFICATIONS_OFF -> notification(context, false)
            else -> DiagnosticsReport.Notification.NOT_ATTEMPTED
        }
        val final = if (notification == DiagnosticsReport.Notification.FAILED) Outcome.NOTIFICATION_FAILED else outcomeOf(outcome)
        val count = detail.candidates?.let { DiagnosticsReport.CandidateCount.of(it) }
        event(context, attempt, DiagnosticsReport.Event(DiagnosticsReport.Stage.DECISION,
            ms(attempt, SystemClock.elapsedRealtimeNanos()), check(attempt),
            outcome = if (live) Outcome.RECHECK_SCHEDULED else final,
            motionReject = detail.motionReject, stopProof = detail.stopProof,
            candidateCount = count, candidatesTruncated = detail.truncated.takeIf { count != null },
            nearestStore = detail.nearest, activity = detail.activity, activityAge = detail.activityAge,
            fixSpeed = detail.fixSpeed, sameVisitRule = detail.sameVisitRule.takeIf { outcome == DwellOutcome.SAME_VISIT },
            displacement = detail.displacement, lastCarSpeed = detail.lastCarSpeed, storeApproach = detail.storeApproach,
            runnerUpGap = detail.runnerUpGap, visitBreak = detail.visitBreak))
        if (!live) recorder(context).finishAttempt(attempt.token, final, notification)
    }

    /** EXIT, invalidation or expiry ended the attempt outside a dwell-check decision. */
    fun cancelled(context: Context, attempt: DwellAttempt, outcome: Outcome) = guard {
        event(context, attempt, DiagnosticsReport.Event(DiagnosticsReport.Stage.CANCELLATION,
            ms(attempt, SystemClock.elapsedRealtimeNanos()), outcome = outcome))
        recorder(context).finishAttempt(attempt.token, outcome, DiagnosticsReport.Notification.NOT_ATTEMPTED)
    }

    /** EXPIRED only when the attempt truly outlived its deadline on this boot; any other cause is an invalidation. */
    fun invalidated(context: Context, attempt: DwellAttempt, nowNanos: Long) = guard {
        cancelled(context, attempt, invalidationOutcome(attempt, nowNanos, BootIdentity.getBootCount(context)))
    }

    internal fun invalidationOutcome(attempt: DwellAttempt, nowNanos: Long, currentBoot: Int): Outcome {
        val sameBoot = attempt.bootCount != BootIdentity.UNKNOWN_BOOT_COUNT && attempt.bootCount == currentBoot
        return if (sameBoot && nowNanos > attempt.deadlineElapsedNanos + DwellAlarms.OVERDUE_GRACE_NANOS)
            Outcome.EXPIRED else Outcome.CANCELLED_INVALIDATED
    }

    /** An uncertain EXIT quarantined, but did not end, the attempt. */
    fun quarantined(context: Context, attempt: DwellAttempt) = guard {
        event(context, attempt, DiagnosticsReport.Event(DiagnosticsReport.Stage.CANCELLATION,
            ms(attempt, SystemClock.elapsedRealtimeNanos()), outcome = Outcome.EXIT_QUARANTINED))
    }

    /** What an ordinary arrival's look recorded so far, by attempt. Main looper only. */
    private val held = mutableMapOf<Long, MutableList<DiagnosticsReport.Event>>()

    /**
     * A report holds 20 events per attempt. One of an ordinary arrival's looks ([DwellAttempt.looks])
     * that only says "look again" leaves none; the one that ends the attempt leaves all of its own.
     * An uncertain EXIT during a look stays either way, in its place: events are written in order.
     */
    private fun event(context: Context, attempt: DwellAttempt, event: DiagnosticsReport.Event) = guard {
        if (attempt.looks > 0) {
            if (event.stage in LOOKING || event.outcome == Outcome.EXIT_QUARANTINED)
                return@guard held.getOrPut(attempt.token) { mutableListOf() }.plusAssign(event)
            val again = event.outcome == Outcome.RECHECK_SCHEDULED
            held.remove(attempt.token)?.filter { !again || it.outcome == Outcome.EXIT_QUARANTINED }
                ?.forEach { recorder(context).observeAttemptEvent(attempt.token, it) }
            if (again) return@guard
        }
        recorder(context).observeAttemptEvent(attempt.token, event)
    }

    private val LOOKING = setOf(DiagnosticsReport.Stage.ALARM, DiagnosticsReport.Stage.ACQUISITION_RESULT,
        DiagnosticsReport.Stage.FALLBACK)

    private inline fun guard(block: () -> Unit) {
        try {
            block()
        } catch (_: Throwable) {
            // Diagnostics never affect arrivals.
        }
    }

    private fun ms(attempt: DwellAttempt, atNanos: Long): Int =
        ((atNanos - attempt.createdAtElapsedNanos) / NANOS_PER_MS).coerceIn(0, MAX_MS).toInt()

    private fun check(attempt: DwellAttempt) = when {
        attempt.isRecheck -> DiagnosticsReport.Check.RECHECK
        attempt.isNextDoor -> DiagnosticsReport.Check.NEXT_DOOR
        else -> DiagnosticsReport.Check.INITIAL
    }

    internal fun entryQuality(entry: Location?, receiptNanos: Long): DiagnosticsReport.EntryQuality {
        val fix = entry?.observation() ?: return DiagnosticsReport.EntryQuality.MISSING
        return when {
            ArrivalPolicy.isInvalidFix(fix) -> DiagnosticsReport.EntryQuality.INVALID
            fix.elapsedRealtimeNanos > receiptNanos -> DiagnosticsReport.EntryQuality.FUTURE
            receiptNanos - fix.elapsedRealtimeNanos > ArrivalPolicy.MAX_FIX_AGE_NANOS -> DiagnosticsReport.EntryQuality.STALE
            fix.accuracyM > ArrivalPolicy.MAX_ACCURACY_M -> DiagnosticsReport.EntryQuality.COARSE
            else -> DiagnosticsReport.EntryQuality.COMPATIBLE
        }
    }

    /** ENTER receipt minus the triggering location's time, both on the monotonic clock. */
    internal fun enterLagBucket(entry: Location?, receiptNanos: Long): DiagnosticsReport.EnterLag {
        val sample = entry?.elapsedRealtimeNanos ?: return DiagnosticsReport.EnterLag.UNKNOWN
        val lag = receiptNanos - sample
        return when {
            sample <= 0L || lag < 0L -> DiagnosticsReport.EnterLag.UNKNOWN
            lag <= 15_000L * NANOS_PER_MS -> DiagnosticsReport.EnterLag.S0_15
            lag <= 30_000L * NANOS_PER_MS -> DiagnosticsReport.EnterLag.S15_30
            lag <= 60_000L * NANOS_PER_MS -> DiagnosticsReport.EnterLag.S30_60
            lag <= 120_000L * NANOS_PER_MS -> DiagnosticsReport.EnterLag.S60_120
            else -> DiagnosticsReport.EnterLag.OVER120
        }
    }

    internal fun ageBucket(fix: Location?, nowNanos: Long): DiagnosticsReport.FixAge {
        if (fix == null) return DiagnosticsReport.FixAge.MISSING
        val sample = fix.elapsedRealtimeNanos
        val age = nowNanos - sample
        return when {
            sample <= 0L -> DiagnosticsReport.FixAge.INVALID
            age < 0L -> DiagnosticsReport.FixAge.FUTURE
            age <= 15_000L * NANOS_PER_MS -> DiagnosticsReport.FixAge.S0_15
            age <= 60_000L * NANOS_PER_MS -> DiagnosticsReport.FixAge.S15_60
            age <= 120_000L * NANOS_PER_MS -> DiagnosticsReport.FixAge.S60_120
            else -> DiagnosticsReport.FixAge.OVER120
        }
    }

    internal fun accuracyBucket(fix: Location?): DiagnosticsReport.FixAccuracy {
        if (fix == null || !fix.hasAccuracy()) return DiagnosticsReport.FixAccuracy.MISSING
        val accuracy = fix.accuracy
        return when {
            !accuracy.isFinite() || accuracy <= 0f -> DiagnosticsReport.FixAccuracy.INVALID
            accuracy <= 10f -> DiagnosticsReport.FixAccuracy.M0_10
            accuracy <= 25f -> DiagnosticsReport.FixAccuracy.M10_25
            accuracy <= 50f -> DiagnosticsReport.FixAccuracy.M25_50
            accuracy <= 75f -> DiagnosticsReport.FixAccuracy.M50_75
            accuracy <= 150f -> DiagnosticsReport.FixAccuracy.M75_150
            else -> DiagnosticsReport.FixAccuracy.OVER150
        }
    }

    private fun notification(context: Context, posted: Boolean): DiagnosticsReport.Notification {
        if (posted) return DiagnosticsReport.Notification.SUBMITTED
        val manager = NotificationManagerCompat.from(context)
        val blocked = !manager.areNotificationsEnabled() || Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            manager.getNotificationChannel(NotificationHelper.CHANNEL_ID)?.importance == NotificationManager.IMPORTANCE_NONE
        return if (blocked) DiagnosticsReport.Notification.DISABLED else DiagnosticsReport.Notification.FAILED
    }

    private fun capabilities(context: Context): DiagnosticsReport.Capabilities = try {
        captureCapabilities(context)
    } catch (_: Exception) {
        val unknown = DiagnosticsReport.Availability.UNKNOWN
        DiagnosticsReport.Capabilities(unknown, unknown, DiagnosticsReport.LocationPermission.UNKNOWN,
            unknown, unknown, unknown, unknown, unknown)
    }
}
