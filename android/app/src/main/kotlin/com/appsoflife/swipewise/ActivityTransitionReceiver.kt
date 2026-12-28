package com.appsoflife.swipewise

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import com.google.android.gms.location.ActivityTransition
import com.google.android.gms.location.ActivityTransitionEvent
import com.google.android.gms.location.ActivityTransitionResult
import com.google.android.gms.location.DetectedActivity

class ActivityTransitionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        WalkinLog.attach(context)
        if (!ActivityTransitionResult.hasResult(intent)) return
        val result = ActivityTransitionResult.extractResult(intent) ?: return
        handleTransitions(context, result.transitionEvents)
    }

    fun handleTransitions(
        context: Context,
        rawEvents: List<ActivityTransitionEvent>,
        nowElapsedNanos: Long = SystemClock.elapsedRealtimeNanos(),
    ) {
        WalkinState.migrate(context)
        if (rawEvents.isEmpty()) return

        // Filter future-invalid events BEFORE updating lastEvent
        val validTimeEvents = rawEvents.filter { it.elapsedRealTimeNanos in 1..nowElapsedNanos }
        if (validTimeEvents.isEmpty()) return

        val ordered = validTimeEvents.sortedBy { it.elapsedRealTimeNanos }
        val lastNanos = ActivityState.lastEventElapsedRealtimeNanos(context)
        val freshEvents = ordered.filter { it.elapsedRealTimeNanos > lastNanos }
        if (freshEvents.isEmpty()) return

        val initialObs = ActivityState.getObservation(context, nowElapsedNanos)
        var currentActivity = initialObs?.type ?: DetectedActivity.UNKNOWN
        var currentTransition = initialObs?.transitionType ?: ActivityTransition.ACTIVITY_TRANSITION_EXIT

        var sawWalkingToStill = false
        var pendingReregisterNeeded = false
        var sawVehicleExit = false

        for (event in freshEvents) {
            val prevActivity = currentActivity

            val leftVehicle = event.activityType == DetectedActivity.IN_VEHICLE &&
                event.transitionType == ActivityTransition.ACTIVITY_TRANSITION_EXIT
            currentActivity = if (leftVehicle) DetectedActivity.UNKNOWN else event.activityType
            currentTransition = event.transitionType

            if (leftVehicle || (prevActivity == DetectedActivity.IN_VEHICLE && currentActivity != DetectedActivity.IN_VEHICLE)) {
                sawVehicleExit = true
            }

            if (sawVehicleExit && !PendingReregister.isPending(context) && GeofenceMetadataStore(context).readBoundary() != null) {
                PendingReregister.request(context, SearchLimit.COOLDOWN_MS)
            }
            // Leaving the vehicle is itself the arrival; no STILL/WALKING ENTER may follow.
            if (leftVehicle && PendingReregister.isPending(context)) {
                pendingReregisterNeeded = true
            }

            // Latch walking-to-still; unlatch if user begins walking or driving again
            if (prevActivity == DetectedActivity.WALKING &&
                currentActivity == DetectedActivity.STILL &&
                currentTransition == ActivityTransition.ACTIVITY_TRANSITION_ENTER
            ) {
                sawWalkingToStill = true
            } else if (currentActivity == DetectedActivity.IN_VEHICLE || currentActivity == DetectedActivity.WALKING) {
                sawWalkingToStill = false
            }

            val settled = currentTransition == ActivityTransition.ACTIVITY_TRANSITION_ENTER &&
                (currentActivity == DetectedActivity.STILL || currentActivity == DetectedActivity.WALKING)
            if (settled && PendingReregister.isPending(context)) {
                pendingReregisterNeeded = true
            }

            ActivityState.set(
                context,
                currentActivity,
                event.transitionType,
                event.elapsedRealTimeNanos,
                System.currentTimeMillis(),
            )

            Arrival.sawActivity(context, event.activityType, event.transitionType, event.elapsedRealTimeNanos)
            WalkinLog.w("activity type=${event.activityType} transition=${event.transitionType} " +
                    "nanos=${event.elapsedRealTimeNanos} pending_reregister=${PendingReregister.isPending(context)}",
            )
        }
        if (sawVehicleExit) DiagnosticsController.count(context, DiagnosticsController.RegistrationCount.VEHICLE_EXIT)

        if (pendingReregisterNeeded) {
            val verdict = Arrival.judge(context, "activity")
            // A failed retry keeps backing off; only a new drive starts over. On foot that run tried
            // this place's saved stores too, and a drive's stops are for the looks.
            if (sawVehicleExit && verdict.state != Arrival.State.ON_WHEELS) PendingReregister.resetBackoff(context)
            if (verdict.state != Arrival.State.ON_WHEELS &&
                !PendingReregister.backingOff(context, SystemClock.elapsedRealtime())) {
                ReregisterScheduler.run(context, if (sawVehicleExit) DiagnosticsReport.RegistrationTrigger.VEHICLE_EXIT
                    else DiagnosticsReport.RegistrationTrigger.AR_SETTLE, maySearch = verdict.arrived)
                if (!verdict.arrived) Looks.startIfIdle(context)
            }
        }
        Looks.buzzIfArrived(context)
        if (sawWalkingToStill && currentActivity == DetectedActivity.STILL) {
            armNextDoorCheck(context)
        }
    }

    private fun armNextDoorCheck(context: Context) {
        val visit = VisitLock.read(context)
        if (visit == null || !VisitLock.holds(visit, System.currentTimeMillis())) return
        val fenceId = visit.fenceId ?: return
        val meta = GeofenceMetadataStore(context).read(fenceId) ?: return
        if (DwellAlarms.isArmed(context, fenceId)) return
        val seconds = DwellCheckReceiver.confirmationSeconds(meta)
        DwellAlarms.arm(context, fenceId, seconds, nextDoor = true)
        WalkinLog.w("visit: still after walking -> next-door check $fenceId in ${seconds}s")
    }

    companion object {
        const val ACTION = "com.appsoflife.swipewise.ACTIVITY"
    }
}
