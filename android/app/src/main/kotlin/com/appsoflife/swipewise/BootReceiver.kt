package com.appsoflife.swipewise

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy

interface BootWorkScheduler {
    fun scheduleBootReregister(context: Context)
}

object DefaultBootWorkScheduler : BootWorkScheduler {
    override fun scheduleBootReregister(context: Context) {
        val request = OneTimeWorkRequestBuilder<ReregisterWorker>()
            .addTag(ReregisterTrigger.ONCE_TAG)
            .setConstraints(ReregisterScheduler.networkConstraints)
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .build()
        ReregisterScheduler.enqueueUniqueWork(
            context,
            ReregisterScheduler.UNIQUE_WORK,
            ExistingWorkPolicy.KEEP,
            request,
        )
    }
}

/// Android wipes geofences on reboot, so we re-register from the same
/// background path used for boundary EXIT — spawn a Flutter engine, run the
/// reregister entrypoint, and bail.
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        WalkinLog.attach(context)
        if (intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            // An update keeps OS fences and their stored waits; registering rewrites
            // them with this build's waits instead of waiting for the next app open,
            // reboot or boundary EXIT. Live attempts are left alone.
            WalkinLog.w("update: enqueueing re-register")
            // An update can drop the activity subscription; re-assert it while alerts are on.
            ActivitySubscriber.startIfAlertsOn(context)
            PendingReregister.request(context, 0L, "update")
            ReregisterTrigger.note(context, DiagnosticsReport.RegistrationTrigger.UPDATE)
            workScheduler.scheduleBootReregister(context)
            return
        }
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        WalkinLog.w("boot: restarting activity recognition, enqueueing re-register")
        ArrivalDiagnostics.record(context, ArrivalDiagnostics.Event.BOOT)
        ActivityState.clear(context)
        ActivitySubscriber.startIfAlertsOn(context)
        DwellAlarms.clearAll(context)
        PendingReregister.request(context, 0L, "boot", force = true)
        ReregisterTrigger.note(context, DiagnosticsReport.RegistrationTrigger.BOOT)
        workScheduler.scheduleBootReregister(context)
    }

    companion object {
        @Volatile
        var workScheduler: BootWorkScheduler = DefaultBootWorkScheduler
    }
}
