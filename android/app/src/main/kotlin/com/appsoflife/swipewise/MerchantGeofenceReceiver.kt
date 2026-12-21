package com.appsoflife.swipewise

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.location.Location
import android.os.SystemClock
import com.google.android.gms.location.Geofence
import com.google.android.gms.location.GeofenceStatusCodes
import com.google.android.gms.location.GeofencingEvent

/// Handles merchant-fence ENTER/EXIT. The dwell decision itself is app-side:
/// ENTER arms a one-shot [DwellAlarms] timer for the fence's dwell seconds,
/// EXIT cancels it, and when the timer survives to firing, [DwellCheckReceiver]
/// verifies the user is still at the fence and posts. This replaced the OS
/// GEOFENCE_TRANSITION_DWELL, whose lazy loitering evaluation could run
/// minutes late.
class MerchantGeofenceReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        WalkinLog.attach(context)
        val event = GeofencingEvent.fromIntent(intent)
        if (event == null) {
            WalkinLog.w("fence: no event")
            return
        }
        if (event.hasError()) {
            WalkinLog.w("fence: error code=${event.errorCode}")
            if (event.errorCode == GeofenceStatusCodes.GEOFENCE_NOT_AVAILABLE) {
                PendingReregister.resetBackoff(context) // Lost fences: retry promptly, not at a stale backoff.
                PendingReregister.request(context, 0L, "os_recovery", force = true)
                ReregisterScheduler.enqueue(context, DiagnosticsReport.RegistrationTrigger.OS_RECOVERY)
            }
            return
        }
        val stage = when (event.geofenceTransition) {
            Geofence.GEOFENCE_TRANSITION_ENTER -> QualificationObserver.Stage.ENTER
            Geofence.GEOFENCE_TRANSITION_EXIT -> QualificationObserver.Stage.EXIT
            else -> null
        }
        if (stage != null) event.triggeringGeofences?.forEach {
            QualificationObserver.emit(QualificationObserver.Event(stage, it.requestId, null))
        }
        handleTransition(
            context = context,
            transition = event.geofenceTransition,
            triggeredGeofenceIds = event.triggeringGeofences?.map { it.requestId } ?: emptyList(),
            triggeringLocation = event.triggeringLocation,
        )
    }

    fun handleTransition(
        context: Context,
        transition: Int,
        triggeredGeofenceIds: List<String>,
        triggeringLocation: Location?,
    ) {
        WalkinState.migrate(context)
        val store = GeofenceMetadataStore(context)
        val now = SystemClock.elapsedRealtimeNanos()
        triggeredGeofenceIds.forEach { DwellAlarms.invalidateIfStale(context, it, now) }
        val observation = triggeringLocation?.observation()
        RecentMotionStore.observe(context, observation, now)
        ArrivalObserver.sawFix(context, observation)
        ArrivalObserver.observeUnalertedStay(context, observation)
        WalkinLog.w("fence ${if (transition == Geofence.GEOFENCE_TRANSITION_ENTER) "ENTER" else "EXIT"} " +
                triggeredGeofenceIds.joinToString(",") { id ->
                    id + if (store.read(id) == null) "(no_meta)" else ""
                } + " acc=${triggeringLocation?.accuracy?.toInt()}" +
                if (transition == Geofence.GEOFENCE_TRANSITION_ENTER)
                    " lag=${ArrivalObserver.enterLagBucket(triggeringLocation, now).name.lowercase()}" else "",
        )

        when (transition) {
            Geofence.GEOFENCE_TRANSITION_ENTER -> {
                // Crossing into the next store area at car speed ends the last visit first, so
                // this store is not held as the same visit.
                VisitLock.observeDeparture(context, triggeringLocation)
                VisitLock.clearLeft(context, triggeredGeofenceIds)
                for (gid in triggeredGeofenceIds) {
                    val meta = store.read(gid)
                    if (meta == null) {
                        continue
                    }
                    if (WalkinLog.isActive) logEntrySupport(context, gid, meta, observation, now)
                    VisitLock.resetCandidateOnEntry(context, meta, observation, now)
                    val existing = DwellAlarms.getAttempt(context, gid)
                    if (existing != null) {
                        val support = ArrivalEvidence.support(context, meta, observation, now)
                        if (support != null && ArrivalPolicy.isFresh(support, now) &&
                            support.elapsedRealtimeNanos > existing.quarantineNanos &&
                            support.elapsedRealtimeNanos > (existing.supportingObservation?.elapsedRealtimeNanos ?: 0L)) {
                            DwellAlarms.updateEvidence(context, existing) { current ->
                                if (support.elapsedRealtimeNanos > current.quarantineNanos &&
                                    support.elapsedRealtimeNanos > (current.supportingObservation?.elapsedRealtimeNanos ?: 0L))
                                    current.copy(supportingObservation = support, quarantineNanos = 0L)
                                else current
                            }
                        }
                        continue
                    }
                    DwellAlarms.arm(
                        context,
                        gid,
                        meta.dwellSeconds,
                        triggeringLocation = triggeringLocation,
                    )
                }
            }
            Geofence.GEOFENCE_TRANSITION_EXIT -> {
                val latestEntry = triggeredGeofenceIds.mapNotNull {
                    DwellAlarms.getAttempt(context, it)?.supportingObservation?.elapsedRealtimeNanos
                }.maxOrNull() ?: 0L
                val latestAnchor = VisitLock.read(context)?.anchorObservation?.elapsedRealtimeNanos ?: 0L
                val orderedAfterEntry = observation != null &&
                    observation.elapsedRealtimeNanos > maxOf(latestEntry, latestAnchor)
                if (orderedAfterEntry) VisitLock.observeDeparture(context, triggeringLocation)
                observeLeftVisit(context, store, triggeredGeofenceIds, observation, now)
                for (gid in triggeredGeofenceIds) {
                    val meta = store.read(gid)
                    val fence = if (meta?.lat != null && meta.lng != null && meta.radiusM != null)
                        FenceGeometry(meta.lat, meta.lng, meta.radiusM) else null
                    if (meta != null && fence != null && ArrivalPolicy.reliableExit(observation, fence, now))
                        VisitLock.recordCandidateExit(context, meta, observation!!.elapsedRealtimeNanos, now)
                    val attempt = DwellAlarms.getAttempt(context, gid) ?: continue
                    val lastEntry = maxOf(attempt.supportingObservation?.elapsedRealtimeNanos ?: 0L,
                        attempt.entryObservation?.elapsedRealtimeNanos ?: 0L)
                    // An EXIT sampled before the entry, delivered late, says nothing about it.
                    val newer = observation == null || observation.elapsedRealtimeNanos > lastEntry
                    if (fence != null && ArrivalPolicy.reliableExit(observation, fence, now) &&
                        observation!!.elapsedRealtimeNanos > lastEntry) {
                        DwellAlarms.reject(context, gid, attempt.token)
                        ArrivalObserver.cancelled(context, attempt, DiagnosticsReport.Outcome.CANCELLED_EXIT)
                        if (meta != null) VisitLock.recordConfirmationExit(context, attempt, meta,
                            observation.elapsedRealtimeNanos, now)
                    } else if (newer && (fence == null || !ArrivalPolicy.reliableExit(observation, fence, now))) {
                        DwellAlarms.updateEvidence(context, attempt) {
                            it.copy(quarantineNanos = maxOf(it.quarantineNanos, now),
                                lastUncertainExitNanos = maxOf(it.lastUncertainExitNanos, now))
                        }
                        ArrivalObserver.quarantined(context, attempt)
                    }
                }
                // Indoor geofence drift must cancel the fence attempt, but a
                // coarse EXIT must not shorten a confirmed venue's linger.
                if (orderedAfterEntry && triggeringLocation != null && triggeringLocation.hasAccuracy() &&
                    triggeringLocation.accuracy.isFinite() && triggeringLocation.accuracy > 0f &&
                    triggeringLocation.accuracy <= ArrivalPolicy.MAX_ACCURACY_M &&
                    android.os.SystemClock.elapsedRealtimeNanos() - triggeringLocation.elapsedRealtimeNanos in
                        0..ArrivalPolicy.MAX_FIX_AGE_NANOS
                ) {
                    VisitLock.markLeft(context, triggeredGeofenceIds)
                }
            }
        }
    }

    /// Diagnostics only: a reliable EXIT of the visit's own fence, newer than its anchor, is
    /// the first sign of leaving an alert's spot (a stay of a few seconds is a drive-by).
    private fun observeLeftVisit(context: Context, store: GeofenceMetadataStore, ids: List<String>,
        observation: FixObservation?, now: Long) {
        val visit = VisitLock.read(context) ?: return
        val fenceId = visit.fenceId ?: return
        if (visit.departed || observation == null || fenceId !in ids) return
        if (observation.elapsedRealtimeNanos <= (visit.anchorObservation?.elapsedRealtimeNanos ?: 0L)) return
        val meta = store.read(fenceId) ?: return
        if (meta.lat == null || meta.lng == null || meta.radiusM == null) return
        if (ArrivalPolicy.reliableExit(observation, FenceGeometry(meta.lat, meta.lng, meta.radiusM), now)) {
            ArrivalObserver.leftAlert(context, observation)
        }
    }

    /// Why an ENTER did or did not count as arrival support. No coordinates.
    private fun logEntrySupport(context: Context, gid: String, meta: MerchantMeta,
        observation: FixObservation?, now: Long) {
        val lagMs = observation?.let { (now - it.elapsedRealtimeNanos) / 1_000_000 }
        val acc = observation?.accuracyM?.toInt()
        val spd = observation?.speedMps
        val verdict = if (ArrivalEvidence.support(context, meta, observation, now) != null) "ok"
            else "none(age_ms=$lagMs,acc_m=$acc,spd=$spd)"
        WalkinLog.w("fence ENTER $gid lag_ms=$lagMs acc_m=$acc spd=$spd support=$verdict")
    }

    companion object {
        const val ACTION = "com.appsoflife.swipewise.GEOFENCE"
    }
}
