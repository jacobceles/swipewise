package com.appsoflife.swipewise

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.DocumentsContract
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import java.util.concurrent.TimeUnit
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
        uiAlive = true
        super.onCreate(savedInstanceState)
        captureMerchantFromIntent(intent)
        scheduleGeofenceValidation()
        ActivitySubscriber.start(applicationContext)
        if (FieldLogFile.hasFolder(applicationContext)) {
            FieldLogFile.startSession(applicationContext)
        } else if (savedInstanceState == null) {
            val picker = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    putExtra(DocumentsContract.EXTRA_INITIAL_URI,
                        Uri.parse("content://com.android.externalstorage.documents/document/primary%3ADocuments"))
                }
            }
            @Suppress("DEPRECATION")
            startActivityForResult(picker, FIELD_LOG_FOLDER)
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != FIELD_LOG_FOLDER || resultCode != RESULT_OK) return
        val tree = data?.data ?: return
        val required = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        val flags = data.flags and required
        if (flags != required) return
        try {
            contentResolver.takePersistableUriPermission(tree,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            FieldLogFile.useFolder(applicationContext, tree)
        } catch (_: SecurityException) {
            // The private diagnostic buffer remains available if access was refused.
        }
    }

    override fun onResume() {
        super.onResume()
        ActivitySubscriber.start(applicationContext)
    }

    override fun onDestroy() {
        uiAlive = false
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
        private const val FIELD_LOG_FOLDER = 1701

        /// The UI engine is up in this process: `ReregisterWorker` tells its
        /// background engine to leave database create/upgrade to it (see
        /// `DatabaseHelper.upgradeElsewhere`).
        @Volatile
        @JvmStatic
        var uiAlive = false
    }
}
