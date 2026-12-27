package com.appsoflife.swipewise

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.google.android.gms.location.Geofence
import com.google.android.gms.location.GeofenceStatusCodes
import com.google.android.gms.location.GeofencingEvent

class BoundaryGeofenceReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        WalkinLog.attach(context)
        val event = GeofencingEvent.fromIntent(intent) ?: return
        if (event.hasError()) {
            WalkinLog.w("boundary: error code=${event.errorCode}")
            if (event.errorCode == GeofenceStatusCodes.GEOFENCE_NOT_AVAILABLE) {
                PendingReregister.resetBackoff(context) // Lost fences: retry promptly, not at a stale backoff.
                PendingReregister.request(context, 0L, force = true)
                ReregisterScheduler.enqueue(context, DiagnosticsReport.RegistrationTrigger.OS_RECOVERY)
            }
            return
        }
        if (event.geofenceTransition != Geofence.GEOFENCE_TRANSITION_EXIT) return
        WalkinState.migrate(context)
        left(context, event)
        Arrival.readStepsLast(context, "boundary", this)
    }

    private fun left(context: Context, event: GeofencingEvent) {
        DiagnosticsController.count(context, DiagnosticsController.RegistrationCount.BOUNDARY_EXIT)
        VisitLock.observeDeparture(context, event.triggeringLocation)
        RecentMotionStore.observe(context, event.triggeringLocation?.observation())
        ArrivalObserver.sawFix(context, event.triggeringLocation?.observation())
        ArrivalObserver.observeUnalertedStay(context, event.triggeringLocation?.observation())

        // Never search mid-drive: a long trip would cross each new boundary again and again, and
        // the fences would lie along the road. Until the phone has arrived the stores stay owed,
        // and [Looks] registers them as soon as it slows down.
        val exitFix = event.triggeringLocation?.observation()
        val verdict = Arrival.judge(context, "boundary EXIT")
        // Too rough to show the phone left (2026-12-23), and the search would likely get no better
        // a fix now: look again in a minute. Nothing else changes; a search already owed keeps its wait.
        if (verdict.arrived && exitFix != null && (!exitFix.hasAccuracy || exitFix.accuracyM > MAX_FIX_ACCURACY_M)) {
            WalkinLog.w("boundary EXIT acc=${exitFix.accuracyM.toInt()} too rough -> look again")
            if (!PendingReregister.isPending(context)) PendingReregister.request(context, ROUGH_RETRY_MS)
            return
        }
        PendingReregister.resetBackoff(context) // A new area: its search gets the short wait again.
        val wait = SearchLimit.remaining(context).takeIf { it > 0L && verdict.arrived } ?: SearchLimit.COOLDOWN_MS
        PendingReregister.request(context, wait)
        if (verdict.arrived) ReregisterScheduler.run(context, DiagnosticsReport.RegistrationTrigger.BOUNDARY, maySearch = true)
        else Looks.start(context, exitFix)
    }

    companion object {
        const val ACTION = "com.appsoflife.swipewise.BOUNDARY"
        /// As `LocationService.maxSearchAccuracyM`.
        private const val MAX_FIX_ACCURACY_M = 100f
        private const val ROUGH_RETRY_MS = 60_000L
    }
}
