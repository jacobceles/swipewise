package com.appsoflife.swipewise

import android.content.Context
import android.content.pm.ApplicationInfo
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import androidx.work.workDataOf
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

/**
 * All diagnostics network work runs as one unique one-time work chain, so two runs
 * never overlap. A run sends deletions, freezes everything pending (normally one
 * report) and sends every pending report. The periodic request and any
 * request without [KEY_RUN] (also those queued by older versions) only enqueue that
 * chain, as a periodic run: only a periodic run also sends the daily health check.
 */
class DiagnosticsWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result {
        if (!inputData.getBoolean(KEY_RUN, false)) {
            requestNow(applicationContext, periodic = true)
            return Result.success()
        }
        val retry = try {
            val controller = DiagnosticsController.get(applicationContext)
            val uploader = DiagnosticsUploader(controller, FirebaseAppCheckTokens(applicationContext), client)
            val healthCheck = if (!inputData.getBoolean(KEY_PERIODIC, false)) null
                else { { DiagnosticsEnvironment.healthCheck(applicationContext) } }
            run(controller, uploader, { DiagnosticsEnvironment.capture(applicationContext) }, healthCheck) { isStopped }
        } catch (_: Exception) {
            // Diagnostics failures never affect arrivals; the periodic run tries again.
            false
        }
        // Bounded: after MAX_ATTEMPTS the periodic run takes over, so a later Send now is not stuck behind backoff.
        return if (retry && runAttemptCount + 1 < MAX_ATTEMPTS) Result.retry() else Result.success()
    }

    companion object {
        /**
         * Returns true when a transient failure (offline, server, no token, deletion) should retry.
         * [healthCheck] is set only on periodic runs.
         */
        internal fun run(
            controller: DiagnosticsController,
            uploader: DiagnosticsUploader,
            header: () -> DiagnosticsController.ReportHeader,
            healthCheck: (() -> DiagnosticsReport.HealthCheck)? = null,
            stopped: () -> Boolean,
        ): Boolean {
            // Deletions first and isolated: a failing freeze or upload must never block them.
            var retry = try { !sendDeletions(uploader, stopped) } catch (_: Exception) { true }
            controller.getState() // restores eligibility on a cold, worker-first start
            // Isolated too: a freeze that keeps failing must not stop already-frozen reports.
            try { controller.freezePendingReports(header()) } catch (_: Exception) {}
            controller.setSending(true)
            var failure: DiagnosticsController.FailureReason? = null
            var tried = false
            try {
                while (!stopped()) {
                    val result = uploader.sendNextReport()
                    if (result == DiagnosticsUploader.Result.NOTHING) break
                    tried = true
                    when (result) {
                        DiagnosticsUploader.Result.ACKNOWLEDGED -> continue
                        // The report is gone; carry on with the rest.
                        DiagnosticsUploader.Result.TERMINAL -> { failure = DiagnosticsController.FailureReason.SERVER; continue }
                        DiagnosticsUploader.Result.PAUSED -> failure = DiagnosticsController.FailureReason.PAUSED
                        DiagnosticsUploader.Result.NO_TOKEN -> { failure = DiagnosticsController.FailureReason.UNAVAILABLE; retry = true }
                        DiagnosticsUploader.Result.OFFLINE -> { failure = DiagnosticsController.FailureReason.OFFLINE; retry = true }
                        else -> { failure = DiagnosticsController.FailureReason.SERVER; retry = true }
                    }
                    break
                }
            } finally {
                controller.setSending(false)
            }
            if (tried) controller.recordUpload(failure)
            // After the shown upload state is final, and outside it: the health check's outcome
            // never reaches the app, and a failed one waits for the next periodic run, not a retry.
            if (healthCheck != null && !stopped()) {
                try { if (controller.healthCheckDue()) uploader.sendHealthCheck(healthCheck()) } catch (_: Exception) {}
            }
            return retry
        }

        /** True when every queued deletion was acknowledged. */
        private fun sendDeletions(uploader: DiagnosticsUploader, stopped: () -> Boolean): Boolean {
            while (!stopped()) {
                when (uploader.sendDeletions()) {
                    DiagnosticsUploader.Result.NOTHING -> return true
                    DiagnosticsUploader.Result.ACKNOWLEDGED -> continue
                    else -> return false
                }
            }
            return false
        }

        private const val PERIODIC = "swipewise.diagnostics.periodic"
        private const val WORK = "swipewise.diagnostics"
        internal const val KEY_RUN = "run"
        private const val KEY_PERIODIC = "periodic"
        private const val MAX_ATTEMPTS = 5
        // One client per process: shared connection pool and dispatcher across runs.
        private val client by lazy { OkHttpClient() }
        private val network = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

        /** Idempotent: every 6 h, enqueue the serialized run. */
        fun schedule(context: Context) = enqueue {
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                PERIODIC, ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<DiagnosticsWorker>(6, TimeUnit.HOURS).build(),
            )
        }

        /** Appends one run to the serialized chain; only the periodic request passes [periodic]. */
        fun requestNow(context: Context, periodic: Boolean = false) = enqueue {
            WorkManager.getInstance(context).enqueueUniqueWork(
                // APPEND keeps runs strictly sequential; OR_REPLACE restarts a failed or cancelled chain.
                WORK, ExistingWorkPolicy.APPEND_OR_REPLACE,
                OneTimeWorkRequestBuilder<DiagnosticsWorker>()
                    .setInputData(workDataOf(KEY_RUN to true, KEY_PERIODIC to periodic))
                    .setConstraints(network)
                    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
                    .build(),
            )
        }

        /** Scheduling failure never affects the app or the already-persisted request. */
        private fun enqueue(block: () -> Unit) {
            try { block() } catch (_: Exception) {}
        }
    }
}
