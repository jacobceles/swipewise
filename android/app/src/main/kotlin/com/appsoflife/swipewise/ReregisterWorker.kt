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
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** How a run ended. Only [WORKER_FAILED] counts as a failed registration here: Dart
 *  reports its own outcome before answering, so [DART_FALSE] was already counted.
 *  [NOT_RUN]: there was nothing to do, or not now. */
internal enum class RunOutcome { DART_OK, DART_FALSE, WORKER_FAILED, NOT_RUN }

internal interface ReregisterEngine {
    fun run(result: MethodChannel.Result)
    fun destroy()
}

open class ReregisterWorker(context: Context, params: WorkerParameters) :
    Worker(context, params) {

    @Volatile private var stopRun: (() -> Unit)? = null
    /** What asked for this run (diagnostics only); Dart reports it with the registration. */
    @Volatile internal var runTrigger: DiagnosticsReport.RegistrationTrigger? = null
    private val savedOnly = params.inputData.getBoolean(ReregisterScheduler.SAVED_ONLY, false)

    /// Never Result.retry(): WorkManager's retry ignores the backoff and the driving check.
    /// A failed or stopped run stays owed to [PendingReregister] and its fallback alarm.
    override fun doWork(): Result {
        WalkinLog.attach(applicationContext)
        // A run on the saved list and one that may search are separate work: one engine at a time.
        engineLock.withLock { register() }
        return Result.success()
    }

    /// Waits here for a run on the main thread, which owns the engine, the evidence and what is owed.
    private fun register() {
        val latch = completionLatch()
        val outcome = AtomicReference<RunOutcome?>(null)
        val main = Handler(Looper.getMainLooper())
        // Only the main thread reads or replaces these.
        var engine: ReregisterEngine? = null
        var served: Long? = null

        fun destroyEngine() {
            val owned = engine
            engine = null
            try { owned?.destroy() } catch (_: Throwable) { }
        }

        fun finish(result: RunOutcome) {
            // A stop that came first wins over a later success.
            val ended = if (result == RunOutcome.DART_OK && isStopped) RunOutcome.WORKER_FAILED else result
            if (!outcome.compareAndSet(null, ended)) return
            // Always posted, even on the main thread: a "done" from Dart arrives inside the
            // engine's own channel callback, and the engine must not be destroyed under it.
            main.post {
                try {
                    destroyEngine()
                    settle(ended, served ?: PendingReregister.generation(applicationContext))
                } finally { latch.countDown() }
            }
        }

        stopRun = { finish(RunOutcome.WORKER_FAILED) }

        // A FlutterEngine must be created and driven on the MAIN thread.
        // doWork() runs on a WorkManager background thread, so post the whole
        // run to the main looper and block here on a latch until Dart calls
        // back. Previously the engine was constructed directly on this
        // background thread, which threw before any Dart ran — that's why the
        // background re-registration never actually executed.
        if (isStopped) finish(RunOutcome.WORKER_FAILED)
        else main.post {
            if (outcome.get() != null || isStopped) {
                finish(RunOutcome.WORKER_FAILED)
                return@post
            }
            try {
                served = PendingReregister.generation(applicationContext)
                if (!isDue()) return@post finish(RunOutcome.NOT_RUN)
                val createEngine = prepareEngine()
                // Loader initialization may have outlived cancellation.
                if (outcome.get() != null || isStopped) {
                    finish(RunOutcome.WORKER_FAILED)
                    return@post
                }
                val created = createEngine()
                engine = created
                // Cancellation can win while construction is in flight,
                // including reentrant stop before createEngine returns.
                if (outcome.get() != null || isStopped) {
                    destroyEngine()
                    finish(RunOutcome.WORKER_FAILED)
                    return@post
                }
                created.run(object : MethodChannel.Result {
                    override fun success(result: Any?) {
                        finish(if (result == true) RunOutcome.DART_OK else RunOutcome.DART_FALSE)
                    }
                    override fun error(code: String, message: String?, details: Any?) { finish(RunOutcome.WORKER_FAILED) }
                    override fun notImplemented() { finish(RunOutcome.WORKER_FAILED) }
                })
            } catch (_: Throwable) {
                finish(RunOutcome.WORKER_FAILED)
            }
        }
        var interrupted = false
        try {
            awaitCompletion(latch)
        } catch (_: InterruptedException) {
            interrupted = true
        } finally {
            // A stop or timeout after Dart finished changes nothing: the registration is done.
            finish(RunOutcome.WORKER_FAILED)
        }
        if (interrupted) Thread.currentThread().interrupt()
    }

    /** Whether to start an engine now. */
    private fun isDue(): Boolean {
        val context = applicationContext
        WalkinState.migrate(context)
        if (savedOnly && !PendingReregister.isPending(context)) return false // Registered meanwhile.
        runTrigger = ReregisterTrigger.forRun(context, tags)
        // Idempotent; re-asserts the activity subscription on every background
        // re-register while alerts are on, so an app update or a missed boot
        // can't leave it off.
        ActivitySubscriber.startIfAlertsOn(context)
        // Never fence the road: the 12-hour validation run (or a boot) mid-drive
        // registered fences around a highway (2026-10-17). Leave it owed; the
        // first slow look runs it.
        if (Arrival.judge(context, "worker").state != Arrival.State.ON_WHEELS) return true
        if (!savedOnly) SearchLimit.ended(context, searched = false)
        PendingReregister.request(context, SearchLimit.COOLDOWN_MS)
        Looks.startIfIdle(context)
        try {
            DiagnosticsController.get(context).observeRegistration(DiagnosticsReport.RegistrationHealth(
                runTrigger, DiagnosticsReport.RegistrationOutcome.DEFERRED_DRIVING))
        } catch (_: Exception) {
            // Diagnostics never affect registration.
        }
        return false
    }

    /** What a failed run leaves owed. A worker failure (timeout, stop, engine or channel) had no Dart
     *  to count it. A run on the saved list that found nothing changes nothing: the stores stay owed
     *  as they were. */
    private fun settle(outcome: RunOutcome, served: Long) {
        if (outcome == RunOutcome.DART_OK || outcome == RunOutcome.NOT_RUN || savedOnly) return
        if (outcome == RunOutcome.WORKER_FAILED)
            DiagnosticsController.count(applicationContext, DiagnosticsController.RegistrationCount.FAILED)
        PendingReregister.retryLater(applicationContext, served)
    }

    override fun onStopped() { stopRun?.invoke() }

    /** Dart pulls its arguments with "ready", then reports "done" with status ok, false or error,
     *  and whether it searched. */
    internal fun handshake(call: MethodCall, reply: MethodChannel.Result, done: MethodChannel.Result) {
        when (call.method) {
            "ready" -> {
                val place = Looks.place(applicationContext)
                reply.success(mapOf("uiAlive" to (MainActivity.uiAlive.get() > 0),
                    "trigger" to runTrigger?.name?.lowercase(java.util.Locale.ROOT),
                    "savedOnly" to savedOnly, "lat" to place?.lat, "lng" to place?.lng))
            }
            "done" -> {
                reply.success(null)
                if (!savedOnly) call.argument<Boolean>("searched")?.let { SearchLimit.ended(applicationContext, it) }
                when (call.argument<String>("status")) {
                    "ok" -> done.success(true)
                    "false" -> done.success(false)
                    else -> done.error("dart_error", null, null)
                }
            }
            else -> reply.notImplemented()
        }
    }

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
                    // The handler is in place before Dart starts, so Dart's "ready" can't
                    // arrive before anyone listens.
                    MethodChannel(engine.dartExecutor.binaryMessenger, REREGISTER_CHANNEL)
                        .setMethodCallHandler { call, reply -> handshake(call, reply, result) }
                    val entrypoint = DartExecutor.DartEntrypoint(
                        loader.findAppBundlePath(),
                        REREGISTER_ENTRYPOINT,
                    )
                    engine.dartExecutor.executeDartEntrypoint(entrypoint)
                }

                override fun destroy() { engine.destroy() }
            }
        }
    }

    companion object {
        private val engineLock = ReentrantLock()
        const val REREGISTER_ENTRYPOINT = "geofenceReregisterEntrypoint"
        const val REREGISTER_CHANNEL = "com.appsoflife/geofence-reregister"
    }
}
