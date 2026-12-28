package com.appsoflife.swipewise

import android.content.Intent
import android.os.Bundle
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.io.FileDescriptor
import java.io.PrintWriter

class MainActivity : FlutterActivity() {

    override fun dump(prefix: String, fd: FileDescriptor?, writer: PrintWriter, args: Array<out String>?) {
        if (args?.contains("--arrival-diagnostics") == true) {
            val info = packageManager.getPackageInfo(packageName, 0)
            val versionCode = androidx.core.content.pm.PackageInfoCompat.getLongVersionCode(info)
            writer.println("${prefix}SwipeWise ${info.versionName}+$versionCode arrival diagnostics (UTC epoch ms)")
            writer.print(ArrivalDiagnostics.read(applicationContext))
        } else {
            super.dump(prefix, fd, writer, args)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        uiAlive.incrementAndGet()
        WalkinLog.attach(applicationContext)
        super.onCreate(savedInstanceState)
        captureMerchantFromIntent(intent)
        scheduleGeofenceValidation()
        ActivitySubscriber.startIfAlertsOn(applicationContext)
        DiagnosticsWorker.schedule(applicationContext)
    }

    override fun onResume() {
        super.onResume()
        ActivitySubscriber.startIfAlertsOn(applicationContext)
    }

    override fun onDestroy() {
        uiAlive.decrementAndGet()
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        captureMerchantFromIntent(intent)
    }

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        flutterEngine.plugins.add(GeofencePlugin())
        flutterEngine.plugins.add(LinkProgressPlugin())
        flutterEngine.plugins.add(OfferBankPlugin())
    }

    private fun captureMerchantFromIntent(intent: Intent?) {
        val json = intent?.getStringExtra(NotificationHelper.EXTRA_OPTIONS_JSON)
        // Don't replay account-specific advice on activity recreation after
        // logout has cleared PendingMerchantStore and the notifications.
        intent?.removeExtra(NotificationHelper.EXTRA_OPTIONS_JSON)
        PendingMerchantStore.set(json)
    }

    /// Periodic safety net: re-runs the registration flow every 12h so a
    /// silent OS drop (memory pressure, throttling) doesn't leave the user
    /// without geofences. Idempotent — the flow uses the tile cache when
    /// fresh, so the Places API quota isn't burned.
    private fun scheduleGeofenceValidation() {
        val req = PeriodicWorkRequestBuilder<ReregisterWorker>(
            12, TimeUnit.HOURS,
        ).setConstraints(ReregisterScheduler.networkConstraints).build()
        WorkManager.getInstance(applicationContext).enqueueUniquePeriodicWork(
            VALIDATION_WORK,
            ExistingPeriodicWorkPolicy.KEEP,
            req,
        )
    }

    companion object {
        private const val VALIDATION_WORK = "swipewise.geofence.validate"

        /// The UI engine is up in this process: `ReregisterWorker` tells its
        /// background engine to leave database create/upgrade to it (see
        /// `DatabaseHelper.upgradeElsewhere`). Counts live instances: a recreated
        /// activity's onCreate can run before the old instance's onDestroy.
        @JvmStatic
        val uiAlive = AtomicInteger(0)
    }
}
