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
        WalkinState.migrate(context)
        if (intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            // After an update Play services may hold none of our fences (seen on a Pixel,
            // Dec 2026), so an unchanged payload must still re-add them, as after a boot.
            // This also rewrites them with this build's waits. Live attempts are left
            // alone: their alarms survive the update.
            WalkinLog.w("update: enqueueing re-register")
            // An update can drop the activity subscription; re-assert it while alerts are on.
            ActivitySubscriber.startIfAlertsOn(context)
            PendingReregister.request(context, 0L, force = true)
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
        PendingReregister.request(context, 0L, force = true)
        ReregisterTrigger.note(context, DiagnosticsReport.RegistrationTrigger.BOOT)
        workScheduler.scheduleBootReregister(context)
    }

    companion object {
        @Volatile
        var workScheduler: BootWorkScheduler = DefaultBootWorkScheduler
    }
}
