package com.appsoflife.swipewise

import android.app.Application
import android.content.Context
import android.os.Looper
import android.os.SystemClock
import androidx.work.Configuration
import androidx.work.ForegroundUpdater
import androidx.work.ListenableWorker.Result
import androidx.work.ProgressUpdater
import androidx.work.WorkInfo
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import androidx.work.impl.utils.futures.SettableFuture
import androidx.work.impl.utils.taskexecutor.WorkManagerTaskExecutor
import com.google.android.gms.location.ActivityTransition
import com.google.android.gms.location.DetectedActivity
import io.flutter.plugin.common.MethodChannel
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.coroutines.EmptyCoroutineContext

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ReregisterWorkerLifecycleTest {
    private lateinit var context: Context
    private val running = mutableListOf<ControlledWorker>()

    @Before fun setup() {
        context = RuntimeEnvironment.getApplication()
        shadowOf(context as Application).denyPermissions("android.permission.ACTIVITY_RECOGNITION")
        SystemClock.sleep(1_000_000L)
        BootIdentity.testBootCount = 1
        ActivityState.clear(context)
        resetArrivalPersistence(context)
        context.getSharedPreferences("swipewise_reregister", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @After fun cleanup() {
        running.forEach { it.releaseWait.countDown() }
        running.forEach { it.future.get(5, TimeUnit.SECONDS) }
        ShadowLooper.idleMainLooper()
        ReregisterFallbackReceiver.cancel(context)
        BootIdentity.testBootCount = null
    }

    @Test fun `true callback succeeds and tears down once on main thread`() {
        val worker = startWorker()
        worker.engine.callback.success(true)
        val result = finish(worker)

        assertEquals(Result.success(), result)
        assertFalse("A successful run leaves nothing owed", PendingReregister.isPending(context))
        assertEquals(1 to 1, worker.engine.destroyCount to worker.completion.releases)
        assertEquals(Looper.getMainLooper(), worker.prepareLooper)
        assertEquals(Looper.getMainLooper(), worker.engine.createLooper)
        assertEquals(Looper.getMainLooper(), worker.engine.runLooper)
        assertEquals(Looper.getMainLooper(), worker.engine.destroyLooper)
    }

    @Test fun `a done from Dart does not destroy the engine until its callback has returned`() {
        val worker = startWorker()
        // Dart's "done" arrives on the main thread, inside the engine's own channel callback.
        worker.handshake(io.flutter.plugin.common.MethodCall("done", mapOf("status" to "ok")),
            RecordingResult(), worker.engine.callback)
        assertEquals("Destroying the engine inside its channel callback", 0, worker.engine.destroyCount)

        ShadowLooper.idleMainLooper()
        assertEquals(1, worker.engine.destroyCount)
        assertEquals(Result.success(), finish(worker))
        assertEquals(1 to 1, worker.engine.destroyCount to worker.completion.releases)
    }

    @Test fun `false error and missing channel callbacks retry with one teardown`() {
        val replies: List<(MethodChannel.Result) -> Unit> = listOf(
            { it.success(false) }, { it.error("synthetic_error", null, null) }, { it.notImplemented() },
        )
        for (reply in replies) {
            context.getSharedPreferences("swipewise_reregister", Context.MODE_PRIVATE).edit().clear().commit()
            val worker = startWorker()
            reply(worker.engine.callback)
            assertEquals(Result.success(), finish(worker))
            assertOwedWithBackoff()
            assertEquals(1 to 1, worker.engine.destroyCount to worker.completion.releases)
        }
    }

    /// WorkManager never retries: the failure is owed to the fallback alarm at the backoff.
    private fun assertOwedWithBackoff() {
        assertTrue(PendingReregister.isPending(context))
        assertEquals(SystemClock.elapsedRealtime() + SearchLimit.COOLDOWN_MS, PendingReregister.due(context))
        assertNotNull(shadowOf(context.getSystemService(Context.ALARM_SERVICE) as android.app.AlarmManager).nextScheduledAlarm)
    }

    @Test fun `worker startup subscribes activity recognition only while alerts are on`() {
        shadowOf(context as Application).grantPermissions("android.permission.ACTIVITY_RECOGNITION")
        val original = ActivitySubscriber.requestUpdates
        var calls = 0
        ActivitySubscriber.requestUpdates = { _, _, _ -> calls++; com.google.android.gms.tasks.Tasks.forResult(null) }
        try {
            GeofenceMetadataStore(context).clear()
            finish(startWorker().also { it.engine.callback.success(true) })
            assertEquals("Alerts off: no boundary is registered", 0, calls)

            GeofenceMetadataStore(context).writeBoundary(40.5, -74.85, 1000f)
            finish(startWorker().also { it.engine.callback.success(true) })
            assertEquals(1, calls)
        } finally {
            ActivitySubscriber.requestUpdates = original
        }
    }

    @Test fun `failed periodic run with nothing owed is retried by the fallback alarm`() {
        val worker = startWorker()
        worker.engine.callback.success(false)
        assertEquals(Result.success(), finish(worker))
        assertOwedWithBackoff()
    }

    @Test fun `failed boot run keeps forced recovery owed at the backoff`() {
        PendingReregister.request(context, 0L, force = true)
        val worker = startWorker()
        worker.engine.callback.error("synthetic_error", null, null)
        assertEquals(Result.success(), finish(worker))
        assertOwedWithBackoff()
        assertTrue(PendingReregister.forceRecovery(context))
    }

    @Test fun `never callback timeout destroys engine and releases completion while recovery remains owed`() {
        val generation = PendingReregister.request(context, 0L, force = true)
        val worker = startWorker()

        assertEquals(Result.success(), finish(worker)) // Controlled wait returns at the production timeout boundary.
        assertTrue(PendingReregister.isPending(context))
        assertTrue(PendingReregister.forceRecovery(context))
        assertEquals(generation, PendingReregister.generation(context))
        assertEquals("Timeout must destroy its engine and release completion once", 1 to 1,
            worker.engine.destroyCount to worker.completion.releases)
    }

    @Test fun `late callback after timeout cannot complete or destroy again`() {
        val worker = startWorker()
        assertEquals(Result.success(), finish(worker))
        val terminalCounts = worker.engine.destroyCount to worker.completion.releases

        worker.engine.callback.success(true)

        assertEquals("Callback no longer owns a timed-out engine or completion", terminalCounts,
            worker.engine.destroyCount to worker.completion.releases)
    }

    @Test fun `stop tears down engine and releases wait before callback or timeout`() {
        val generation = PendingReregister.request(context, 0L)
        val worker = startWorker()

        worker.stop(WorkInfo.STOP_REASON_CANCELLED_BY_APP)
        ShadowLooper.idleMainLooper()

        assertTrue(worker.isStopped)
        assertTrue(PendingReregister.isPending(context))
        assertEquals(generation, PendingReregister.generation(context))
        assertEquals("Stop must destroy its engine and release completion once", 1 to 1,
            worker.engine.destroyCount to worker.completion.releases)
    }

    @Test fun `late callback after stop cannot complete or destroy again`() {
        val worker = startWorker()
        worker.stop(WorkInfo.STOP_REASON_CANCELLED_BY_APP)
        ShadowLooper.idleMainLooper()
        val stoppedCounts = worker.engine.destroyCount to worker.completion.releases

        worker.engine.callback.success(true)

        assertEquals("Stopped callback cannot reacquire lifecycle ownership", stoppedCounts,
            worker.engine.destroyCount to worker.completion.releases)
    }

    @Test fun `stop wins before success callback and cannot report successful work`() {
        val worker = startWorker()
        worker.stop(WorkInfo.STOP_REASON_CANCELLED_BY_APP)
        worker.engine.callback.success(true)

        assertTrue(worker.isStopped)
        assertEquals(Result.success(), finish(worker))
        assertTrue("A callback after stop must not drop the owed work", PendingReregister.isPending(context))
        assertEquals(1 to 1, worker.engine.destroyCount to worker.completion.releases)
    }

    @Test fun `completed success followed by stop cannot tear down or complete twice`() {
        val worker = startWorker()
        worker.engine.callback.success(true)
        assertEquals(Result.success(), finish(worker))

        worker.stop(WorkInfo.STOP_REASON_CANCELLED_BY_APP)
        ShadowLooper.idleMainLooper()

        assertTrue(worker.isStopped)
        assertEquals(1 to 1, worker.engine.destroyCount to worker.completion.releases)
    }

    @Test fun `stop after a finished Dart run neither retries nor counts a failure`() {
        AuthorizedDiagnosticsFixture(context).use {
            val worker = startWorker()
            worker.engine.callback.success(true)
            worker.stop(WorkInfo.STOP_REASON_CANCELLED_BY_APP)

            assertEquals(Result.success(), finish(worker))
            assertEquals(1 to 1, worker.engine.destroyCount to worker.completion.releases)
            assertFalse("The registration finished; nothing is owed", PendingReregister.isPending(context))
            assertEquals(0, failedCount())
        }
    }

    @Test fun `Dart answering false retries without counting a worker failure`() {
        AuthorizedDiagnosticsFixture(context).use {
            val worker = startWorker()
            worker.engine.callback.success(false)
            assertEquals(Result.success(), finish(worker))
            assertOwedWithBackoff()
            assertEquals("Dart already reported its own outcome", 0, failedCount())
        }
    }

    @Test fun `each worker failure counts one failed registration`() {
        val failures: List<() -> ControlledWorker> = listOf(
            { startWorker() }, // timeout
            { startWorker(prepareFailure = IllegalStateException("synthetic injector failure")) },
            { startWorker().also { it.engine.callback.error("dart_error", null, null) } },
            { startWorker(drainMain = false).also { it.stop(WorkInfo.STOP_REASON_CANCELLED_BY_APP) } },
            { startWorker(before = { it.stop(WorkInfo.STOP_REASON_CANCELLED_BY_APP) }) },
        )
        AuthorizedDiagnosticsFixture(context).use {
            failures.forEachIndexed { index, fail ->
                context.getSharedPreferences("swipewise_reregister", Context.MODE_PRIVATE).edit().clear().commit()
                val before = failedCount()
                assertEquals(Result.success(), finish(fail()))
                assertEquals("failure $index", 1, failedCount() - before)
                assertTrue("failure $index stays owed", PendingReregister.isPending(context))
            }
        }
    }

    @Test fun `handshake hands Dart its arguments on ready and maps done to the run result`() {
        ReregisterTrigger.note(context, DiagnosticsReport.RegistrationTrigger.BOUNDARY)
        val worker = ControlledWorker(context, parameters(listOf(ReregisterTrigger.ONCE_TAG)))
        worker.runTrigger = ReregisterTrigger.forRun(context, setOf(ReregisterTrigger.ONCE_TAG))
        val reply = RecordingResult()
        MainActivity.uiAlive.set(1)
        try {
            worker.handshake(io.flutter.plugin.common.MethodCall("ready", null), reply, RecordingResult())
        } finally {
            MainActivity.uiAlive.set(0)
        }
        assertEquals(mapOf("uiAlive" to true, "trigger" to "boundary", "savedOnly" to false, "lat" to null, "lng" to null),
            reply.value)

        for ((status, expected) in listOf("ok" to "success:true", "false" to "success:false", "error" to "error:dart_error")) {
            val done = RecordingResult()
            worker.handshake(io.flutter.plugin.common.MethodCall("done", mapOf("status" to status)), RecordingResult(), done)
            assertEquals(status, expected, done.outcome)
        }
        val unknown = RecordingResult()
        worker.handshake(io.flutter.plugin.common.MethodCall("run", null), unknown, RecordingResult())
        assertEquals("notImplemented", unknown.outcome)
    }

    private fun failedCount(): Int = DiagnosticsDatabase(context).use { db ->
        db.readableDatabase.rawQuery("SELECT COUNT(*) FROM registration_counters WHERE kind='failed'", null)
            .use { it.moveToFirst(); it.getInt(0) }
    }

    private class RecordingResult : MethodChannel.Result {
        var outcome: String? = null
        var value: Any? = null
        override fun success(result: Any?) { outcome = "success:$result"; value = result }
        override fun error(code: String, message: String?, details: Any?) { outcome = "error:$code" }
        override fun notImplemented() { outcome = "notImplemented" }
    }

    @Test fun `duplicate terminal callbacks cannot destroy or release completion twice`() {
        val worker = startWorker()
        worker.engine.callback.success(true)
        worker.engine.callback.error("late_duplicate", null, null)

        assertEquals(Result.success(), finish(worker))
        assertEquals("Only the first terminal callback owns teardown and completion", 1 to 1,
            worker.engine.destroyCount to worker.completion.releases)
    }

    @Test fun `initialization failure after engine creation retries and destroys engine`() {
        val worker = startWorker(runFailure = IllegalStateException("synthetic channel initialization failure"))

        assertEquals(Result.success(), finish(worker))
        assertEquals(1, worker.created)
        assertEquals("An engine acquired before initialization failure still needs teardown", 1 to 1,
            worker.engine.destroyCount to worker.completion.releases)
    }

    @Test fun `failure before engine creation retries without phantom teardown`() {
        val worker = startWorker(createFailure = IllegalStateException("synthetic loader failure"))

        assertEquals(Result.success(), finish(worker))
        assertEquals(0, worker.created)
        assertEquals(0 to 1, worker.engine.destroyCount to worker.completion.releases)
    }

    @Test fun `synchronous success followed by initialization throw completes only once`() {
        val worker = startWorker(runReply = {
            it.success(true)
            throw IllegalStateException("synthetic throw after synchronous reply")
        })

        assertEquals(Result.success(), finish(worker))
        assertEquals(1 to 1, worker.engine.destroyCount to worker.completion.releases)
        assertEquals(Looper.getMainLooper(), worker.engine.destroyLooper)
    }

    @Test fun `throwing engine destruction still releases completion once`() {
        val worker = startWorker(destroyFailure = IllegalStateException("synthetic destroy failure"))

        worker.engine.callback.success(true)
        worker.engine.callback.notImplemented()

        assertEquals(Result.success(), finish(worker))
        assertEquals(1 to 1, worker.engine.destroyCount to worker.completion.releases)
    }

    @Test fun `timeout before main initialization cannot create a new engine`() {
        val worker = startWorker(drainMain = false)

        assertEquals(Result.success(), finish(worker))

        assertEquals(0, worker.created)
        assertEquals(0 to 1, worker.engine.destroyCount to worker.completion.releases)
    }

    @Test fun `interrupted wait restores interrupt flag tears down and ignores late callback`() {
        val generation = PendingReregister.request(context, 0L, force = true)
        val worker = startWorker()

        worker.thread.interrupt()

        assertEquals(Result.success(), worker.future.get(5, TimeUnit.SECONDS))
        ShadowLooper.idleMainLooper()
        assertTrue(worker.waitInterrupted)
        assertTrue(worker.interruptedOnReturn)
        assertEquals(1 to 1, worker.engine.destroyCount to worker.completion.releases)
        assertEquals(Looper.getMainLooper(), worker.engine.destroyLooper)
        assertTrue(PendingReregister.isPending(context))
        assertTrue(PendingReregister.forceRecovery(context))
        assertEquals(generation, PendingReregister.generation(context))
        worker.engine.callback.success(true)
        assertEquals(1 to 1, worker.engine.destroyCount to worker.completion.releases)
    }

    @Test fun `background stop owns cancellation before queued main cleanup`() {
        val worker = startWorker()
        val stop = Thread { worker.stop(WorkInfo.STOP_REASON_CANCELLED_BY_APP) }
        stop.start()
        stop.join(5000L)
        assertFalse(stop.isAlive)
        assertTrue(worker.isStopped)
        assertEquals(0, worker.engine.destroyCount)

        worker.engine.callback.success(true)

        assertEquals(Result.success(), finish(worker))
        assertEquals(1 to 1, worker.engine.destroyCount to worker.completion.releases)
        assertEquals(Looper.getMainLooper(), worker.engine.destroyLooper)
    }

    @Test fun `reentrant stop during engine creation destroys acquired engine without running Dart`() {
        val worker = startWorker(onCreate = { it.stop(WorkInfo.STOP_REASON_CANCELLED_BY_APP) })

        assertEquals(Result.success(), finish(worker))
        assertEquals(1, worker.created)
        assertNull(worker.engine.runLooper)
        assertEquals(1 to 1, worker.engine.destroyCount to worker.completion.releases)
        assertEquals(Looper.getMainLooper(), worker.engine.destroyLooper)
    }

    @Test fun `timeout during engine creation destroys acquired engine without running Dart`() {
        val worker = startWorker(onCreate = {
            it.releaseWait.countDown()
            assertEquals(Result.success(), it.future.get(5, TimeUnit.SECONDS))
        })

        assertEquals(Result.success(), finish(worker))
        assertEquals(1, worker.created)
        assertNull(worker.engine.runLooper)
        assertEquals(1 to 1, worker.engine.destroyCount to worker.completion.releases)
        assertEquals(Looper.getMainLooper(), worker.engine.destroyLooper)
    }

    @Test fun `engine preparation failure releases completion without creating engine`() {
        val worker = startWorker(prepareFailure = IllegalStateException("synthetic injector failure"))

        assertEquals(Result.success(), finish(worker))
        assertEquals(0, worker.created)
        assertEquals(0 to 1, worker.engine.destroyCount to worker.completion.releases)
    }

    @Test fun `stop during loader preparation cannot construct an engine`() {
        val worker = startWorker(onPrepare = { it.stop(WorkInfo.STOP_REASON_CANCELLED_BY_APP) })

        assertEquals(Result.success(), finish(worker))
        assertEquals(1, worker.prepared)
        assertEquals(Looper.getMainLooper(), worker.prepareLooper)
        assertEquals(0, worker.created)
        assertEquals(0 to 1, worker.engine.destroyCount to worker.completion.releases)
    }

    @Test fun `timeout during loader preparation cannot construct an engine`() {
        val worker = startWorker(onPrepare = {
            it.releaseWait.countDown()
            assertEquals(Result.success(), it.future.get(5, TimeUnit.SECONDS))
        })

        assertEquals(Result.success(), finish(worker))
        assertEquals(1, worker.prepared)
        assertEquals(0, worker.created)
        assertEquals(0 to 1, worker.engine.destroyCount to worker.completion.releases)
    }

    @Test fun `already stopped worker does not initialize or report success`() {
        val worker = startWorker(before = { it.stop(WorkInfo.STOP_REASON_CANCELLED_BY_APP) })

        assertEquals(Result.success(), finish(worker))
        assertOwedWithBackoff()
        assertEquals(0, worker.prepared)
        assertEquals(0, worker.created)
        assertEquals(0 to 1, worker.engine.destroyCount to worker.completion.releases)
    }

    @Test fun `stop before main initialization cannot create a new engine`() {
        val worker = startWorker(drainMain = false)
        worker.stop(WorkInfo.STOP_REASON_CANCELLED_BY_APP)

        ShadowLooper.idleMainLooper()

        assertTrue(worker.isStopped)
        assertEquals("Queued main-thread initialization must not outlive stopped work", 0, worker.created)
        assertEquals(Result.success(), finish(worker))
    }

    @Test fun `driving defers without constructing engine and preserves forced recovery`() {
        PendingReregister.request(context, 0L, force = true)
        Arrival.sawActivity(context, DetectedActivity.IN_VEHICLE, ActivityTransition.ACTIVITY_TRANSITION_ENTER,
            SystemClock.elapsedRealtimeNanos())
        SearchLimit.ran(context, SystemClock.elapsedRealtime(), reserve = true)
        val worker = startWorker()

        assertEquals(Result.success(), finish(worker))
        assertEquals(0, worker.prepared)
        assertEquals(0, worker.created)
        assertTrue(PendingReregister.isPending(context))
        assertTrue(PendingReregister.forceRecovery(context))
        assertEquals("the search it did not make is free again", 0L, SearchLimit.remaining(context))
        assertFalse("not a failure", context.getSharedPreferences("swipewise_reregister", Context.MODE_PRIVATE).contains("backoff_step"))
        assertNotNull("and looks for the stop", shadowOf(context.getSystemService(Context.ALARM_SERVICE) as android.app.AlarmManager)
            .scheduledAlarms.singleOrNull { shadowOf(it.operation!!).savedIntent.component?.className == LookReceiver::class.java.name })
    }

    /** The receivers change it on the main thread, reading before they write: so must a run. */
    @Test fun `what is owed changes on the main thread only`() {
        fun prefs() = context.getSharedPreferences("swipewise_reregister", Context.MODE_PRIVATE).all.toString()
        val before = prefs()
        val failed = startWorker(drainMain = false)
        failed.stop(WorkInfo.STOP_REASON_CANCELLED_BY_APP)
        failed.releaseWait.countDown()
        assertEquals(Result.success(), failed.future.get(5, TimeUnit.SECONDS))
        assertEquals(before, prefs())
        ShadowLooper.idleMainLooper()
        assertOwedWithBackoff()

        val owed = prefs()
        Arrival.sawActivity(context, DetectedActivity.IN_VEHICLE, ActivityTransition.ACTIVITY_TRANSITION_ENTER,
            SystemClock.elapsedRealtimeNanos())
        val driving = startWorker(drainMain = false)
        assertEquals(owed, prefs())
        finish(driving)
        assertNotEquals(owed, prefs())
    }

    @Test fun `the first run after an update knows of a drive 1_0_59 saw`() {
        context.getSharedPreferences("swipewise_walkin_state", Context.MODE_PRIVATE).edit().putInt("version", 1).commit()
        context.getSharedPreferences("swipewise_recent_motion", Context.MODE_PRIVATE).edit().putInt("car_boot", 1)
            .putLong("car_epoch", GeofencePlugin.currentAccountEpoch(context))
            .putLong("car_sample", SystemClock.elapsedRealtimeNanos()).commit()
        val worker = startWorker()
        assertEquals("no fences on the road", 0, worker.created)
        finish(worker)
    }

    /** What Dart is told with "ready", and its "done" back. */
    private fun ControlledWorker.ready(): Map<*, *> {
        val reply = RecordingResult()
        handshake(io.flutter.plugin.common.MethodCall("ready", null), reply, engine.callback)
        return reply.value as Map<*, *>
    }
    private fun ControlledWorker.done(ok: Boolean, searched: Boolean) = handshake(io.flutter.plugin.common.MethodCall("done",
        mapOf("status" to if (ok) "ok" else "false", "searched" to searched)), RecordingResult(), engine.callback)

    private fun slowLook() {
        val now = SystemClock.elapsedRealtimeNanos()
        Arrival.sawFix(context, FixObservation(10.0, 20.0, 8f, now - 30_000_000_000L, 15f), now)
        ReregisterScheduler.enqueueOverride = {}
        try {
            PendingReregister.request(context, SearchLimit.COOLDOWN_MS)
            val slow = FixObservation(10.5, 20.5, 8f, now, 6f)
            Arrival.sawFix(context, slow, now)
            Looks.start(context, slow)
        } finally {
            ReregisterScheduler.enqueueOverride = null
        }
    }

    @Test fun `a slow look's run uses the saved list around its fix, and finding nothing changes nothing`() {
        slowLook()
        val before = context.getSharedPreferences("swipewise_reregister", Context.MODE_PRIVATE).all.toString()
        val worker = startWorker(savedOnly = true)
        assertEquals("rolling at 6 m/s is no reason to wait", 1, worker.created)
        val ready = worker.ready()
        assertEquals(listOf<Any?>(true, 10.5, 20.5), listOf("savedOnly", "lat", "lng").map(ready::get))
        worker.done(ok = false, searched = false)
        assertEquals(Result.success(), finish(worker))
        val prefs = context.getSharedPreferences("swipewise_reregister", Context.MODE_PRIVATE)
        assertEquals("owed as it was: no failure, no backoff", before, prefs.all.toString())
    }

    @Test fun `a run on the saved list starts nothing once the stores are registered`() {
        slowLook()
        PendingReregister.complete(context, PendingReregister.generation(context))
        val worker = startWorker(savedOnly = true)
        assertEquals(Result.success(), finish(worker))
        assertEquals(0, worker.created)
    }

    @Test fun `a run that was let search and did not gives the 5 min back`() {
        for ((searched, remaining) in listOf(false to 0L, true to SearchLimit.COOLDOWN_MS)) {
            SearchLimit.ran(context, SystemClock.elapsedRealtime(), reserve = true)
            val worker = startWorker()
            assertEquals(false, worker.ready()["savedOnly"])
            worker.done(ok = true, searched = searched)
            finish(worker)
            assertEquals("searched=$searched", remaining, SearchLimit.remaining(context))
        }
        val periodic = startWorker()
        periodic.done(ok = true, searched = false)
        finish(periodic)
        assertEquals("another run's search still counts", SearchLimit.COOLDOWN_MS, SearchLimit.remaining(context))
        SystemClock.sleep(SearchLimit.COOLDOWN_MS)
        SearchLimit.ran(context, SystemClock.elapsedRealtime(), reserve = true)
        val died = startWorker()
        died.engine.callback.error("synthetic_error", null, null)
        finish(died)
        assertEquals("it may have searched", SearchLimit.COOLDOWN_MS, SearchLimit.remaining(context))
    }

    @Test fun `two kinds of run never have an engine at once`() {
        val search = startWorker()
        PendingReregister.request(context, SearchLimit.COOLDOWN_MS)
        val saved = ControlledWorker(context, parameters(savedOnly = true))
        saved.future = FutureTask { saved.doWork() }
        running.add(saved)
        Thread(saved.future).start()
        assertFalse(saved.waiting.await(300, TimeUnit.MILLISECONDS))
        search.engine.callback.success(true)
        finish(search)
        assertTrue(saved.waiting.await(5, TimeUnit.SECONDS))
        ShadowLooper.idleMainLooper()
        assertEquals(1, saved.created)
        saved.engine.callback.success(true)
        finish(saved)
    }

    @Test fun `a one-time run carries the trigger that asked for it, a periodic run says periodic`() {
        ReregisterTrigger.note(context, DiagnosticsReport.RegistrationTrigger.BOUNDARY)
        val once = startWorker(tags = listOf(ReregisterTrigger.ONCE_TAG))
        assertEquals(DiagnosticsReport.RegistrationTrigger.BOUNDARY, once.runTrigger)
        once.engine.callback.success(true)
        finish(once)
        val periodic = startWorker()
        assertEquals(DiagnosticsReport.RegistrationTrigger.PERIODIC, periodic.runTrigger)
        periodic.engine.callback.success(true)
        finish(periodic)
    }

    @Test fun `a driving deferral is recorded as the registration outcome`() {
        AuthorizedDiagnosticsFixture(context).use {
            ReregisterTrigger.note(context, DiagnosticsReport.RegistrationTrigger.VEHICLE_EXIT)
            Arrival.sawActivity(context, DetectedActivity.IN_VEHICLE, ActivityTransition.ACTIVITY_TRANSITION_ENTER,
                SystemClock.elapsedRealtimeNanos())
            assertEquals(Result.success(), finish(startWorker(listOf(ReregisterTrigger.ONCE_TAG))))
            val stored = DiagnosticsDatabase(context).use { db ->
                db.readableDatabase.rawQuery("SELECT registration_detail FROM health_events", null)
                    .use { c -> c.moveToFirst(); c.getString(0) }
            }
            assertEquals(DiagnosticsReport.RegistrationHealth(DiagnosticsReport.RegistrationTrigger.VEHICLE_EXIT,
                DiagnosticsReport.RegistrationOutcome.DEFERRED_DRIVING), DiagnosticsReport.RegistrationHealth.fromStored(stored))
        }
    }

    private fun startWorker(
        tags: List<String> = emptyList(),
        savedOnly: Boolean = false,
        drainMain: Boolean = true,
        runFailure: Exception? = null,
        createFailure: Exception? = null,
        destroyFailure: Exception? = null,
        prepareFailure: Exception? = null,
        runReply: ((MethodChannel.Result) -> Unit)? = null,
        onCreate: ((ControlledWorker) -> Unit)? = null,
        onPrepare: ((ControlledWorker) -> Unit)? = null,
        before: ((ControlledWorker) -> Unit)? = null,
    ): ControlledWorker {
        val worker = ControlledWorker(context, parameters(tags, savedOnly))
        worker.engine.runFailure = runFailure
        worker.engine.destroyFailure = destroyFailure
        worker.engine.runReply = runReply
        worker.createFailure = createFailure
        worker.prepareFailure = prepareFailure
        worker.onCreate = onCreate
        worker.onPrepare = onPrepare
        before?.invoke(worker)
        worker.future = FutureTask {
            val result = worker.doWork()
            worker.interruptedOnReturn = Thread.currentThread().isInterrupted
            result
        }
        running.add(worker)
        worker.thread = Thread(worker.future, "reregister-worker-test")
        worker.thread.start()
        assertTrue("Worker did not reach controlled wait", worker.waiting.await(5, TimeUnit.SECONDS))
        if (drainMain) ShadowLooper.idleMainLooper()
        return worker
    }

    private fun finish(worker: ControlledWorker): Result {
        worker.releaseWait.countDown()
        val result = worker.future.get(5, TimeUnit.SECONDS)
        ShadowLooper.idleMainLooper()
        return result
    }

    private fun parameters(tags: List<String> = emptyList(), savedOnly: Boolean = false): WorkerParameters {
        val direct = Executor { it.run() }
        val configuration = Configuration.Builder().setExecutor(direct).setTaskExecutor(direct).build()
        return WorkerParameters(
            UUID.randomUUID(), workDataOf(ReregisterScheduler.SAVED_ONLY to savedOnly), tags, WorkerParameters.RuntimeExtras(), 0, 0,
            direct, EmptyCoroutineContext, WorkManagerTaskExecutor(direct), configuration.workerFactory,
            ProgressUpdater { _, _, _ -> SettableFuture.create<Void>().apply { set(null) } },
            ForegroundUpdater { _, _, _ -> SettableFuture.create<Void>().apply { set(null) } },
        )
    }

    private class RecordingLatch : CountDownLatch(1) {
        var releases = 0
        override fun countDown() { releases++; super.countDown() }
    }

    private class FakeEngine : ReregisterEngine {
        lateinit var callback: MethodChannel.Result
        var runFailure: Exception? = null
        var destroyFailure: Exception? = null
        var runReply: ((MethodChannel.Result) -> Unit)? = null
        var createLooper: Looper? = null
        var runLooper: Looper? = null
        var destroyLooper: Looper? = null
        var destroyCount = 0
        override fun run(result: MethodChannel.Result) {
            runLooper = Looper.myLooper()
            runFailure?.let { throw it }
            callback = result
            runReply?.invoke(result)
        }
        override fun destroy() {
            destroyCount++
            destroyLooper = Looper.myLooper()
            destroyFailure?.let { throw it }
        }
    }

    private class ControlledWorker(context: Context, params: WorkerParameters) : ReregisterWorker(context, params) {
        val engine = FakeEngine()
        val completion = RecordingLatch()
        val waiting = CountDownLatch(1)
        val releaseWait = CountDownLatch(1)
        lateinit var future: FutureTask<Result>
        lateinit var thread: Thread
        var interruptedOnReturn = false
        var waitInterrupted = false
        var prepared = 0
        var prepareLooper: Looper? = null
        var created = 0
        var createFailure: Exception? = null
        var prepareFailure: Exception? = null
        var onCreate: ((ControlledWorker) -> Unit)? = null
        var onPrepare: ((ControlledWorker) -> Unit)? = null
        override fun completionLatch(): CountDownLatch = completion
        override fun prepareEngine(): () -> ReregisterEngine {
            prepared++
            prepareLooper = Looper.myLooper()
            prepareFailure?.let { throw it }
            onPrepare?.invoke(this)
            return {
                createFailure?.let { throw it }
                created++
                engine.createLooper = Looper.myLooper()
                onCreate?.invoke(this)
                engine
            }
        }
        override fun awaitCompletion(latch: CountDownLatch) {
            assertSame(completion, latch)
            waiting.countDown()
            try {
                check(releaseWait.await(5, TimeUnit.SECONDS)) { "Test did not release controlled wait" }
            } catch (e: InterruptedException) {
                waitInterrupted = true
                throw e
            }
        }
    }
}
