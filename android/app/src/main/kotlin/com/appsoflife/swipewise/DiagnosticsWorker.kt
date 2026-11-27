package com.appsoflife.swipewise

import android.content.Context
import android.content.pm.ApplicationInfo
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import com.google.android.gms.tasks.Tasks
import com.google.firebase.FirebaseApp
import com.google.firebase.appcheck.FirebaseAppCheck
import com.google.firebase.appcheck.playintegrity.PlayIntegrityAppCheckProviderFactory
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient

/**
 * Native App Check tokens for a worker that may run before Flutter starts.
 *
 * FlutterFire's `activate` installs a provider every time it runs, replacing any earlier one.
 * Release builds use Play Integrity on both sides, so whichever runs first is harmless.
 * Debuggable builds never install a native provider: that would replace Dart's debug
 * provider. Without Dart in the process they get no token and upload nothing (fail closed).
 */
internal class FirebaseAppCheckTokens(
    context: Context,
    private val debuggable: Boolean =
        context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0,
) : DiagnosticsUploader.TokenProvider {
    private val context = context.applicationContext

    override fun token(forceRefresh: Boolean): String? = try {
        val app = FirebaseApp.getApps(context).firstOrNull { it.name == FirebaseApp.DEFAULT_APP_NAME }
            ?: FirebaseApp.initializeApp(context)
        if (app == null) {
            null
        } else {
            val appCheck = FirebaseAppCheck.getInstance(app)
            if (!debuggable) installReleaseProvider(appCheck)
            Tasks.await(appCheck.getAppCheckToken(forceRefresh), TOKEN_WAIT_S, TimeUnit.SECONDS)
                .token.takeIf { it.isNotEmpty() }
        }
    } catch (_: Exception) {
        null
    }

    companion object {
        private const val TOKEN_WAIT_S = 10L
        @Volatile private var installed = false

        @Synchronized private fun installReleaseProvider(appCheck: FirebaseAppCheck) {
            if (installed) return
            appCheck.installAppCheckProviderFactory(PlayIntegrityAppCheckProviderFactory.getInstance())
            installed = true
        }
    }
}

/** Sends deletions, freezes pending observations, then sends a bounded number of reports. */
class DiagnosticsWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result {
        try {
            val controller = DiagnosticsController.get(applicationContext)
            val uploader = DiagnosticsUploader(controller, FirebaseAppCheckTokens(applicationContext), client)
            run(controller, uploader, { DiagnosticsEnvironment.capture(applicationContext) }) { isStopped }
        } catch (_: Exception) {
            // Diagnostics failures never affect arrivals; the periodic run tries again.
        }
        return Result.success()
    }

    companion object {
        internal fun run(
            controller: DiagnosticsController,
            uploader: DiagnosticsUploader,
            header: () -> DiagnosticsController.ReportHeader,
            stopped: () -> Boolean,
        ) {
            // Deletions first and isolated: a failing freeze or upload must never block them.
            try { uploader.sendDeletions() } catch (_: Exception) {}
            controller.getState() // restores eligibility on a cold, worker-first start
            // Isolated too: a freeze that keeps failing must not stop already-frozen reports.
            try { controller.freezePendingReport(header()) } catch (_: Exception) {}
            repeat(MAX_REPORTS_PER_RUN) {
                if (stopped() || uploader.sendNextReport() != DiagnosticsUploader.Result.ACKNOWLEDGED) return
            }
        }

        private const val PERIODIC = "swipewise.diagnostics.periodic"
        private const val NOW = "swipewise.diagnostics.now"
        private const val MAX_REPORTS_PER_RUN = 4
        // One client per process: shared connection pool and dispatcher across runs.
        private val client by lazy { OkHttpClient() }
        private val network = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

        /** Idempotent; the daily transmission budget is enforced by the controller. */
        fun schedule(context: Context) = enqueue {
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                PERIODIC, ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<DiagnosticsWorker>(6, TimeUnit.HOURS).setConstraints(network).build(),
            )
        }

        /** For Send now and Delete sent; still bounded by the same budget. */
        fun requestNow(context: Context) = enqueue {
            WorkManager.getInstance(context).enqueueUniqueWork(
                // KEEP could drop a Delete sent request made while a NOW run is in flight.
                NOW, ExistingWorkPolicy.APPEND_OR_REPLACE,
                OneTimeWorkRequestBuilder<DiagnosticsWorker>().setConstraints(network).build(),
            )
        }

        /** Scheduling failure never affects the app or the already-persisted request. */
        private fun enqueue(block: () -> Unit) {
            try { block() } catch (_: Exception) {}
        }
    }
}
