package com.appsoflife.swipewise

import android.app.Activity
import android.app.AlarmManager
import android.app.Instrumentation
import android.content.Context
import android.location.Location
import android.os.Bundle
import android.os.SystemClock
import com.google.android.gms.location.LocationAvailability
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationResult
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.embedding.engine.dart.DartExecutor
import io.flutter.plugin.common.MethodChannel
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean

/** Observes/delegates real app paths; never manufactures ENTER, a fix or a verdict. */
class GeofenceSmokeInstrumentation : Instrumentation() {
    private lateinit var run: String
    private lateinit var trace: File
    private lateinit var engine: FlutterEngine
    private lateinit var fixture: MethodChannel
    private var sequence = 0
    @Volatile private var ready = false
    @Volatile private var stopped = false
    private var attempts = ""
    private val observations = ArrayBlockingQueue<Pair<Long, QualificationObserver.Event>>(128)
    private val dropped = AtomicBoolean(false)
    // The app's callback -> the observing wrapper registered in its place, so removeUpdates removes the wrapper.
    private val updateWrappers = HashMap<LocationCallback, LocationCallback>()

    override fun onCreate(arguments: Bundle) {
        run = arguments.getString("run_id") ?: error("run nonce required")
        require(run.matches(Regex("q-[a-f0-9]{32}")))
        super.onCreate(arguments)
        start()
    }

    @Synchronized private fun emit(stage: String, data: Any? = null) {
        trace.appendText(JSONObject().put("schema_version", 1).put("run_id", run)
            .put("seq", sequence++).put("elapsed_ns", SystemClock.elapsedRealtimeNanos())
            .put("unix_ms", System.currentTimeMillis()).put("stage", stage)
            .put("data", data ?: JSONObject()).toString() + "\n")
    }

    private fun fix(location: Location?): JSONObject {
        if (location == null) return JSONObject().put("available", false)
        return JSONObject().put("available", true).put("lat", location.latitude).put("lon", location.longitude)
            .put("provider", location.provider).put("elapsed_realtime_ns", location.elapsedRealtimeNanos)
            .put("observed_elapsed_ns", SystemClock.elapsedRealtimeNanos())
            .put("accuracy_m", if (location.hasAccuracy()) location.accuracy else JSONObject.NULL)
            .put("speed_mps", if (location.hasSpeed()) location.speed else JSONObject.NULL)
            .put("is_mock", location.isMock)
    }

    private fun attempt(): JSONObject {
        val prefs = targetContext.getSharedPreferences("swipewise_dwell_attempts", Context.MODE_PRIVATE)
        return JSONObject(prefs.all.mapValues { JSONObject(it.value as String) })
    }

    private fun cooldown(): JSONObject = JSONObject().put("timestamp",
        CooldownStore(targetContext).lastMerchantNotified("qualification-restaurant-v1") ?: JSONObject.NULL)

    @Synchronized private fun observe() {
        while (true) {
            val (at, event) = observations.poll() ?: break
            emit("qualification", JSONObject().put("observed_elapsed_ns", at)
                .put("stage", event.stage.name).put("fence", event.fence)
                .put("token", event.token ?: JSONObject.NULL)
                .put("verdict", event.verdict?.name ?: JSONObject.NULL)
                .put("outcome", event.outcome?.name ?: JSONObject.NULL))
            if (event.stage == QualificationObserver.Stage.OUTCOME && event.outcome == DwellOutcome.MUTED) {
                emit("muted_cooldown_after", cooldown())
            }
        }
        if (dropped.getAndSet(false)) emit("native_error", JSONObject().put("code", "OBSERVER_OVERFLOW"))
        val current = attempt().toString()
        if (attempts != current) { attempts = current; emit("attempts", JSONObject(current)) }
    }

    override fun onStart() {
        trace = File(targetContext.filesDir, "qualification.jsonl")
        require(!trace.exists()) { "fresh fixture process required" }
        emit("instrumentation_started", JSONObject()
            .put("exact_alarm_capable", targetContext.getSystemService(AlarmManager::class.java).canScheduleExactAlarms())
            .put("firebase_initialized", (Class.forName("com.google.firebase.FirebaseApp")
                .getMethod("getApps", Context::class.java).invoke(null, targetContext) as List<*>).isNotEmpty()))
        QualificationObserver.listener = { event ->
            if (!observations.offer(SystemClock.elapsedRealtimeNanos() to event)) dropped.set(true)
        }
        val sdkCurrent = FreshLocationAcquisition.requestCurrent
        val sdkUpdates = FreshLocationAcquisition.requestUpdates
        val sdkRemove = FreshLocationAcquisition.removeUpdates
        runOnMainSync {
            // Observe the real fused SDK beneath the production verifier paths. Observation only: the same
            // locations reach the app's callbacks, on the same looper, in the same Task.
            FreshLocationAcquisition.requestCurrent = { context, request, token ->
                emit("verification_request", JSONObject().put("priority", request.priority).put("duration_ms", request.durationMillis)
                    .put("max_age_ms", request.maxUpdateAgeMillis).put("attempts", attempt()).put("delegate", "DefaultLocationProvider"))
                sdkCurrent(context, request, token)
                    .addOnSuccessListener { location ->
                        emit("verification_sample", JSONObject().put("sample", fix(location)).put("attempts", attempt())
                            .put("source", "CURRENT"))
                    }
                    .addOnFailureListener { error ->
                        emit("verification_failure", JSONObject().put("class", error.javaClass.simpleName))
                    }
            }
            // The second source: the app's updates after a current-location result that is too old. Each
            // location is emitted BEFORE the app's callback sees it, so the attempt is still in its fetch.
            FreshLocationAcquisition.requestUpdates = { context, request, callback ->
                emit("verification_updates_request", JSONObject().put("priority", request.priority)
                    .put("interval_ms", request.intervalMillis).put("attempts", attempt()))
                val wrapper = object : LocationCallback() {
                    override fun onLocationResult(result: LocationResult) {
                        for (location in result.locations) {
                            emit("verification_sample", JSONObject().put("sample", fix(location)).put("attempts", attempt())
                                .put("source", "ACTIVE_UPDATE"))
                        }
                        callback.onLocationResult(result)
                    }

                    override fun onLocationAvailability(availability: LocationAvailability) {
                        callback.onLocationAvailability(availability)
                    }
                }
                updateWrappers[callback] = wrapper
                sdkUpdates(context, request, wrapper)
            }
            FreshLocationAcquisition.removeUpdates = { context, callback ->
                sdkRemove(context, updateWrappers.remove(callback) ?: callback)
            }
            DwellCheckReceiver.notificationPoster = object : NotificationPoster {
                override fun postDwell(context: Context, meta: MerchantMeta, sampleElapsedMillis: Long): Boolean {
                    emit("poster_call", JSONObject().put("fence", meta.geofenceId).put("approximate", meta.approximate)
                        .put("card", meta.primary.bestCardName).put("attempts", attempt()))
                    val submitted = DefaultNotificationPoster.postDwell(context, meta, sampleElapsedMillis)
                    emit("poster_result", JSONObject().put("submitted", submitted))
                    return submitted
                }
            }
            engine = FlutterEngine(targetContext)
            val plugin = GeofencePlugin()
            engine.plugins.add(plugin)
            MethodChannel(engine.dartExecutor.binaryMessenger, GeofencePlugin.CHANNEL).setMethodCallHandler { call, reply ->
                if (call.method == "registerSet") emit("ranking_payload", JSONObject(call.arguments as Map<*, *>))
                plugin.onMethodCall(call, object : MethodChannel.Result {
                    override fun success(result: Any?) {
                        if (call.method == "registerSet") {
                            emit("register_result", JSONObject().put("count", result))
                        }
                        reply.success(result)
                    }
                    override fun error(code: String, message: String?, details: Any?) {
                        emit("native_error", JSONObject().put("method", call.method).put("code", code))
                        reply.error(code, message, details)
                    }
                    override fun notImplemented() = reply.notImplemented()
                })
            }
            fixture = MethodChannel(engine.dartExecutor.binaryMessenger, "swipewise/qualification-fixture")
            fixture.setMethodCallHandler { call, result ->
                when (call.method) {
                    "ready" -> { ready = true; emit("fixture_ready"); result.success(null) }
                    "record" -> {
                        val data = JSONObject(call.arguments as Map<*, *>)
                        emit("seed_readback", data)
                        if (data.optBoolean("muted")) emit("muted_cooldown_before", cooldown())
                        result.success(null)
                    }
                    else -> result.notImplemented()
                }
            }
            engine.dartExecutor.executeDartEntrypoint(DartExecutor.DartEntrypoint.createDefault())
        }
        var commandSequence = 0
        var lastHeartbeat = 0L
        val deadline = SystemClock.elapsedRealtime() + 1_500_000L
        try {
            while (!stopped && SystemClock.elapsedRealtime() < deadline) {
                observe()
                if (SystemClock.elapsedRealtime() - lastHeartbeat >= 10_000L) {
                    emit("heartbeat")
                    lastHeartbeat = SystemClock.elapsedRealtime()
                }
                val command = File(targetContext.filesDir, "qualification-command.json")
                if (ready && command.exists()) {
                    val data = JSONObject(command.readText())
                    require(data.getString("run_id") == run)
                    val seq = data.getInt("seq")
                    if (seq == commandSequence) {
                        commandSequence++
                        val action = data.getString("action")
                        emit("command", data)
                        if (action == "stop") stopped = true else runOnMainSync {
                            fixture.invokeMethod("run", action, object : MethodChannel.Result {
                                override fun success(result: Any?) { emit("command_done", data) }
                                override fun error(code: String, message: String?, details: Any?) {
                                    emit("fixture_error", JSONObject().put("code", code).put("message", message))
                                }
                                override fun notImplemented() { emit("fixture_error") }
                            })
                        }
                    }
                }
                SystemClock.sleep(100)
            }
            observe()
            emit(if (stopped) "instrumentation_finished" else "instrumentation_timeout")
        } finally {
            QualificationObserver.listener = null
            runOnMainSync {
                FreshLocationAcquisition.requestCurrent = sdkCurrent
                FreshLocationAcquisition.requestUpdates = sdkUpdates
                FreshLocationAcquisition.removeUpdates = sdkRemove
                updateWrappers.clear()
                DwellCheckReceiver.notificationPoster = DefaultNotificationPoster
                engine.destroy()
            }
            finish(if (stopped) Activity.RESULT_OK else Activity.RESULT_CANCELED, Bundle())
        }
    }
}
