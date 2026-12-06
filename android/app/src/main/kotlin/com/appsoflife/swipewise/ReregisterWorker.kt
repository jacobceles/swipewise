package com.appsoflife.swipewise

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.work.Worker
import androidx.work.WorkerParameters
import io.flutter.FlutterInjector
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.embedding.engine.dart.DartExecutor
import io.flutter.plugins.GeneratedPluginRegistrant
import io.flutter.plugin.common.MethodChannel
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

internal interface ReregisterEngine {
    fun run(result: MethodChannel.Result)
    fun destroy()
}

open class ReregisterWorker(context: Context, params: WorkerParameters) :
    Worker(context, params) {

    @Volatile private var stopRun: (() -> Unit)? = null
    /** What asked for this run (diagnostics only); Dart reports it with the registration. */
    @Volatile internal var runTrigger: DiagnosticsReport.RegistrationTrigger? = null

    /// Never Result.retry(): WorkManager's retry ignores the backoff and the driving check.
    /// A failed or stopped run stays owed to [PendingReregister] and its fallback alarm.
    override fun doWork(): Result {
        val served = PendingReregister.generation(applicationContext)
        if (isStopped) return retryLater(served)
        runTrigger = ReregisterTrigger.forRun(applicationContext, tags)
        // Idempotent; re-asserts the activity subscription on every background
        // re-register while alerts are on, so an app update or a missed boot
        // can't leave it off.
        ActivitySubscriber.startIfAlertsOn(applicationContext)
        // Never fence the road: the 12-hour validation run (or a boot) mid-drive
        // registered fences around a highway (2026-10-17). Leave it owed; the
        // settle transition or the fallback alarm runs it on arrival.
        if (ActivityState.isLikelyDriving(applicationContext)) {
            WalkinLog.w("worker: driving -> defer until settled")
            PendingReregister.request(applicationContext, FootReregister.COOLDOWN_MS, "driving")
            try {
                DiagnosticsController.get(applicationContext).observeRegistration(DiagnosticsReport.RegistrationHealth(
                    runTrigger, DiagnosticsReport.RegistrationOutcome.DEFERRED_DRIVING))
            } catch (_: Exception) {
                // Diagnostics never affect registration.
            }
            return Result.success()
        }
        val latch = completionLatch()
        val outcome = AtomicReference<Boolean?>(null)
        val main = Handler(Looper.getMainLooper())
        // Only the main thread reads or replaces the owned engine.
        var engine: ReregisterEngine? = null

        fun destroyEngine() {
            val owned = engine
            engine = null
            try { owned?.destroy() } catch (_: Throwable) { }
        }

        fun finish(success: Boolean) {
            if (!outcome.compareAndSet(null, success && !isStopped)) return
            val cleanup = Runnable {
                try { destroyEngine() } finally { latch.countDown() }
            }
            if (Looper.myLooper() == Looper.getMainLooper()) cleanup.run()
            else main.post(cleanup)
        }

        stopRun = { finish(false) }

        // A FlutterEngine must be created and driven on the MAIN thread.
        // doWork() runs on a WorkManager background thread, so post the whole
        // engine lifecycle to the main looper and block here on a latch until
        // Dart calls back. Previously the engine was constructed directly on
        // this background thread, which threw before any Dart ran — that's why
        // the background re-registration never actually executed.
        if (isStopped) finish(false)
        else main.post {
            if (outcome.get() != null || isStopped) {
                finish(false)
                return@post
            }
            try {
                val createEngine = prepareEngine()
                // Loader initialization may have outlived cancellation.
                if (outcome.get() != null || isStopped) {
                    finish(false)
                    return@post
                }
                val created = createEngine()
                engine = created
                // Cancellation can win while construction is in flight,
                // including reentrant stop before createEngine returns.
                if (outcome.get() != null || isStopped) {
                    destroyEngine()
                    finish(false)
                    return@post
                }
                created.run(object : MethodChannel.Result {
                    override fun success(result: Any?) { finish(result == true) }
                    override fun error(code: String, message: String?, details: Any?) { finish(false) }
                    override fun notImplemented() { finish(false) }
                })
            } catch (_: Throwable) {
                finish(false)
            }
        }
        var interrupted = false
        try {
            awaitCompletion(latch)
        } catch (_: InterruptedException) {
            interrupted = true
        } finally {
            finish(false)
        }
        val result = if (isStopped || outcome.get() != true) retryLater(served) else Result.success()
        // Restored after the persisted retry: a blocking prefs commit would clear it.
        if (interrupted) Thread.currentThread().interrupt()
        return result
    }

    private fun retryLater(served: Long): Result {
        PendingReregister.retryLater(applicationContext, "worker_failed", served)
        return Result.success()
    }

    override fun onStopped() { stopRun?.invoke() }

    internal open fun completionLatch(): CountDownLatch = CountDownLatch(1)

    internal open fun awaitCompletion(latch: CountDownLatch) {
        latch.await(2, TimeUnit.MINUTES)
    }

    internal open fun prepareEngine(): () -> ReregisterEngine {
        val loader = FlutterInjector.instance().flutterLoader()
        if (!loader.initialized()) {
            loader.startInitialization(applicationContext)
        }
        loader.ensureInitializationComplete(applicationContext, null)
        return {
            val engine = FlutterEngine(applicationContext)
            object : ReregisterEngine {
                override fun run(result: MethodChannel.Result) {
                    try {
                        GeneratedPluginRegistrant.registerWith(engine)
                    } catch (_: Throwable) {
                        // Some plugins may fail to register in a background isolate;
                        // the ones we need (sqflite, http, geolocator) are robust.
                    }
                    // GeofencePlugin is a manual plugin — GeneratedPluginRegistrant
                    // doesn't know it, and MainActivity only adds it to the UI
                    // engine. Without it here the Dart side's registerSet call has
                    // no native handler (MissingPluginException), so add it.
                    engine.plugins.add(GeofencePlugin())
                    val entrypoint = DartExecutor.DartEntrypoint(
                        loader.findAppBundlePath(),
                        REREGISTER_ENTRYPOINT,
                    )
                    engine.dartExecutor.executeDartEntrypoint(entrypoint)
                    val channel = MethodChannel(
                        engine.dartExecutor.binaryMessenger,
                        REREGISTER_CHANNEL,
                    )
                    channel.invokeMethod("run", mapOf("uiAlive" to MainActivity.uiAlive,
                        "trigger" to runTrigger?.name?.lowercase(java.util.Locale.ROOT)), result)
                }

                override fun destroy() { engine.destroy() }
            }
        }
    }

    companion object {
        const val REREGISTER_ENTRYPOINT = "geofenceReregisterEntrypoint"
        const val REREGISTER_CHANNEL = "com.appsoflife/geofence-reregister"
    }
}
