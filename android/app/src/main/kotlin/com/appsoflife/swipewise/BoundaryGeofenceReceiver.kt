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
                PendingReregister.request(context, 0L, "os_recovery", force = true)
                ReregisterScheduler.enqueue(context, DiagnosticsReport.RegistrationTrigger.OS_RECOVERY)
            }
            return
        }
        if (event.geofenceTransition != Geofence.GEOFENCE_TRANSITION_EXIT) return
        DiagnosticsController.count(context, DiagnosticsController.RegistrationCount.BOUNDARY_EXIT)
        VisitLock.observeDeparture(context, event.triggeringLocation)
        RecentMotionStore.observe(context, event.triggeringLocation?.observation())
        ArrivalObserver.sawFix(context, event.triggeringLocation?.observation())
        ArrivalObserver.observeUnalertedStay(context, event.triggeringLocation?.observation())

        // Don't re-register mid-drive — you'd cross each new boundary again and
        // again on a long trip. Instead defer: remember a re-registration is
        // owed, and let [ActivityTransitionReceiver] run it the moment the user
        // goes STILL/WALKING (i.e. parks / arrives). No churn during the drive,
        // geofences land at the destination. A car-speed EXIT fix is a drive even
        // when AR is silent; then [SettleProbe] looks for the stop in AR's place.
        val arDriving = ActivityState.isLikelyDriving(context)
        val exitFix = event.triggeringLocation?.observation()
        val carSpeed = !arDriving && SettleProbe.atCarSpeed(exitFix, android.os.SystemClock.elapsedRealtimeNanos())
        val driving = arDriving || carSpeed
        WalkinLog.w("boundary EXIT driving=$driving car_speed=$carSpeed${if (driving) " -> defer" else ""}")
        // Too rough to show the phone left (2026-12-23), and the search would likely get no better
        // a fix now: look again in a minute. Nothing else changes; a search already owed keeps its wait.
        if (!driving && exitFix != null && (!exitFix.hasAccuracy || exitFix.accuracyM > MAX_FIX_ACCURACY_M)) {
            WalkinLog.w("boundary EXIT acc=${exitFix.accuracyM.toInt()} too rough -> look again")
            if (!PendingReregister.isPending(context)) PendingReregister.request(context, ROUGH_RETRY_MS, "boundary")
            return
        }
        PendingReregister.resetBackoff(context) // A new area: its search gets the short wait again.
        if (driving) {
            PendingReregister.request(context, FootReregister.COOLDOWN_MS, "driving")
            // Safety net: if activity recognition never delivers the settle
            // event, this alarm consumes the pending flag on its own.
            ReregisterFallbackReceiver.arm(context)
            if (carSpeed && exitFix != null) SettleProbe.start(context, exitFix)
            return
        }

        // On foot: at most one search per FootReregister.COOLDOWN_MS. A later
        // crossing leaves it owed; the fallback alarm runs it.
        val now = android.os.SystemClock.elapsedRealtime()
        if (FootReregister.tooSoon(context, now)) {
            WalkinLog.w("boundary EXIT on foot within 5 min of last search -> defer")
            PendingReregister.request(context, FootReregister.remaining(context, now), "boundary")
            return
        }
        FootReregister.mark(context, now)
        PendingReregister.request(context, FootReregister.COOLDOWN_MS, "boundary")
        ReregisterScheduler.enqueue(context, DiagnosticsReport.RegistrationTrigger.BOUNDARY)
    }

    companion object {
        const val ACTION = "com.appsoflife.swipewise.BOUNDARY"
        /// As `LocationService.maxSearchAccuracyM`.
        private const val MAX_FIX_ACCURACY_M = 100f
        private const val ROUGH_RETRY_MS = 60_000L
    }
}
