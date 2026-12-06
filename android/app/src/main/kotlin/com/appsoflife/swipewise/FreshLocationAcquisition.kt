package com.appsoflife.swipewise

import android.content.Context
import android.location.Location
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.annotation.RequiresPermission
import com.google.android.gms.location.CurrentLocationRequest
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationToken
import com.google.android.gms.tasks.CancellationTokenSource
import com.google.android.gms.tasks.Task

internal enum class AcquisitionEnd { SAMPLE, TIMEOUT, ERROR, SECURITY }
internal enum class AcquisitionSource { CURRENT, ACTIVE_UPDATE }
internal enum class CurrentLocationEnd { SAMPLE, NULL, ERROR, SECURITY }
internal data class AcquisitionResult(
    val fix: Location?,
    val end: AcquisitionEnd,
    val accepted: Boolean,
    val source: AcquisitionSource?,
    val currentEnd: CurrentLocationEnd?,
    val retainedEvidence: List<Location>,
    /** Latest usable (fresh, accurate, new) fix that only the caller's predicate refused. */
    val rejectedFix: Location? = null,
    /** Newest valid sample within approximate-support accuracy, whatever the consumer's age or ENTER limits. */
    val latestSupport: Location? = null,
)

/**
 * The one location acquisition for every dwell check: a high-accuracy current
 * request that may return a cached fix up to the job's max age, then new samples
 * for the rest of the 8 s budget. Jobs are keyed by max age, so 15 s and 120 s
 * checks never share a request.
 * The receiver and all fused callbacks are serialized on the main looper.
 * [requestCurrent], [requestUpdates] and [removeUpdates] are the only location
 * seam, so tests replace only the fused SDK, never decision code.
 */
internal object FreshLocationAcquisition {
    private const val BUDGET_MS = ArrivalPolicy.FIX_BUDGET_MS
    private const val CURRENT_BUDGET_MS = 2_500L
    private val handler = Handler(Looper.getMainLooper())

    @Volatile var requestCurrent: (Context, CurrentLocationRequest, CancellationToken) -> Task<Location> = ::current
    @Volatile var requestUpdates: (Context, LocationRequest, LocationCallback) -> Task<Void> = ::updates
    @Volatile var removeUpdates: (Context, LocationCallback) -> Unit = ::remove

    @RequiresPermission(anyOf = ["android.permission.ACCESS_COARSE_LOCATION", "android.permission.ACCESS_FINE_LOCATION"])
    private fun current(context: Context, request: CurrentLocationRequest, token: CancellationToken): Task<Location> =
        LocationServices.getFusedLocationProviderClient(context).getCurrentLocation(request, token)

    @RequiresPermission(anyOf = ["android.permission.ACCESS_COARSE_LOCATION", "android.permission.ACCESS_FINE_LOCATION"])
    private fun updates(context: Context, request: LocationRequest, callback: LocationCallback): Task<Void> =
        LocationServices.getFusedLocationProviderClient(context).requestLocationUpdates(request, callback, Looper.getMainLooper())

    private fun remove(context: Context, callback: LocationCallback) {
        LocationServices.getFusedLocationProviderClient(context).removeLocationUpdates(callback)
    }

    private data class Consumer(
        val minimumNanos: () -> Long,
        val token: CancellationToken,
        val accepts: (Location) -> Boolean,
        val complete: (AcquisitionResult) -> Unit,
        /** Each consumer gets the full budget from when it joined, not the job's remainder. */
        val deadlineMs: Long,
    ) {
        var rejected: Location? = null
    }

    private class Job(val context: Context, val startedMs: Long, val maxAgeMs: Long) {
        val cts = CancellationTokenSource()
        val consumers = mutableListOf<Consumer>()
        var latest: Location? = null
        var latestSupport: Location? = null
        var latestSource: AcquisitionSource? = null
        var currentEnd: CurrentLocationEnd? = null
        // The first three usable samples. A coarse result must not erase an
        // earlier precise contradiction for another consumer.
        val retainedEvidence = mutableListOf<Location>()
        var callback: LocationCallback? = null
        var updatesStarted = false
        var closed = false
        var started = false
        lateinit var timeout: Runnable
    }

    private val active = mutableMapOf<Long, Job>()

    fun acquire(context: Context, minimumNanos: () -> Long, maxAgeMs: Long,
        token: CancellationToken, accepts: (Location) -> Boolean = { true },
        complete: (AcquisitionResult) -> Unit) {
        val nowMs = SystemClock.elapsedRealtime()
        active[maxAgeMs]?.let { expire(it) }
        // Requests are shared only within one budget of the job's start, which
        // bounds a job's lifetime to two budgets.
        val job = active[maxAgeMs]?.takeIf { !it.closed && nowMs - it.startedMs < BUDGET_MS }
            ?: Job(context.applicationContext, nowMs, maxAgeMs).also { active[maxAgeMs] = it }
        val consumer = Consumer(minimumNanos, token, accepts, complete, nowMs + BUDGET_MS)
        job.consumers.add(consumer)
        token.onCanceledRequested { handler.post { cancel(job, consumer) } }
        if (!job.started) start(job)
        else job.latest?.let { deliverEligible(job, it) }
    }

    /** Times out only the consumers whose own deadline has passed; the shared request continues for the rest. */
    private fun expire(job: Job) {
        if (job.closed || !job.started) return
        val nowMs = SystemClock.elapsedRealtime()
        val expired = job.consumers.filter { it.deadlineMs <= nowMs }
        job.consumers.removeAll(expired.toSet())
        if (job.consumers.isEmpty()) close(job)
        else {
            handler.removeCallbacks(job.timeout)
            handler.postDelayed(job.timeout, job.consumers.minOf { it.deadlineMs } - nowMs)
        }
        expired.filterNot { it.token.isCancellationRequested }.forEach {
            it.complete(AcquisitionResult(job.latest, AcquisitionEnd.TIMEOUT, false, job.latestSource, job.currentEnd,
                job.retainedEvidence.map(::Location), it.rejected, job.latestSupport?.let(::Location)))
        }
    }

    private fun start(job: Job) {
        job.started = true
        job.timeout = Runnable { expire(job) }
        handler.postDelayed(job.timeout, BUDGET_MS)
        val request = CurrentLocationRequest.Builder().setPriority(Priority.PRIORITY_HIGH_ACCURACY)
            .setDurationMillis(CURRENT_BUDGET_MS).setMaxUpdateAgeMillis(job.maxAgeMs).build()
        try {
            requestCurrent(job.context, request, job.cts.token)
                .addOnSuccessListener { location ->
                    if (!job.closed) {
                        job.currentEnd = if (location == null) CurrentLocationEnd.NULL else CurrentLocationEnd.SAMPLE
                        if (location != null) observe(job, location, AcquisitionSource.CURRENT)
                        if (!job.closed && job.consumers.isNotEmpty()) startUpdates(job)
                    }
                }
                .addOnFailureListener { error ->
                    if (!job.closed) {
                        job.currentEnd = if (error is SecurityException) CurrentLocationEnd.SECURITY else CurrentLocationEnd.ERROR
                        if (error is SecurityException) finish(job, AcquisitionEnd.SECURITY)
                        else startUpdates(job)
                    }
                }
        } catch (_: SecurityException) {
            job.currentEnd = CurrentLocationEnd.SECURITY
            finish(job, AcquisitionEnd.SECURITY)
        } catch (_: Exception) {
            job.currentEnd = CurrentLocationEnd.ERROR
            startUpdates(job)
        }
    }

    private fun startUpdates(job: Job) {
        if (job.closed || job.updatesStarted) return
        // Covers the latest possible joiner's deadline; close() stops it sooner.
        val remaining = job.startedMs + 2 * BUDGET_MS - SystemClock.elapsedRealtime()
        if (remaining <= 0L) { finish(job, AcquisitionEnd.TIMEOUT); return }
        job.updatesStarted = true
        val request = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 1_000L)
            .setMinUpdateIntervalMillis(1_000L).setMaxUpdateAgeMillis(0L)
            .setMaxUpdateDelayMillis(0L).setDurationMillis(remaining).build()
        val callback = object : LocationCallback() {
            override fun onLocationResult(result: LocationResult) {
                for (location in result.locations) {
                    if (job.closed) return
                    observe(job, location, AcquisitionSource.ACTIVE_UPDATE)
                }
            }
        }
        job.callback = callback
        try {
            requestUpdates(job.context, request, callback).addOnFailureListener {
                finish(job, if (it is SecurityException) AcquisitionEnd.SECURITY else AcquisitionEnd.ERROR)
            }
        } catch (_: SecurityException) {
            finish(job, AcquisitionEnd.SECURITY)
        } catch (_: Exception) {
            finish(job, AcquisitionEnd.ERROR)
        }
    }

    private fun observe(job: Job, location: Location, source: AcquisitionSource) {
        val fix = location.observation()
        val now = SystemClock.elapsedRealtimeNanos()
        if (ArrivalPolicy.isInvalidFix(fix) || fix.elapsedRealtimeNanos > now) return
        if (fix.accuracyM <= ArrivalPolicy.MAX_ACCURACY_M && job.retainedEvidence.size < 3) {
            job.retainedEvidence.add(Location(location))
        }
        if (fix.accuracyM <= ArrivalPolicy.MAX_APPROXIMATE_SUPPORT_ACCURACY_M &&
            fix.elapsedRealtimeNanos > (job.latestSupport?.elapsedRealtimeNanos ?: 0L)) {
            job.latestSupport = Location(location)
        }
        if (fix.elapsedRealtimeNanos <= (job.latest?.elapsedRealtimeNanos ?: 0L)) return
        job.latest = Location(location)
        job.latestSource = source
        deliverEligible(job, location)
    }

    private fun deliverEligible(job: Job, location: Location) {
        val fix = location.observation()
        val now = SystemClock.elapsedRealtimeNanos()
        val eligible = mutableListOf<Consumer>()
        for (consumer in job.consumers) {
            val usable = !consumer.token.isCancellationRequested && fix.elapsedRealtimeNanos > consumer.minimumNanos() &&
                now - fix.elapsedRealtimeNanos in 0..job.maxAgeMs * 1_000_000L &&
                fix.accuracyM <= ArrivalPolicy.MAX_ACCURACY_M
            if (!usable) continue
            if (consumer.accepts(location)) eligible.add(consumer) else consumer.rejected = Location(location)
        }
        job.consumers.removeAll(eligible.toSet())
        if (job.consumers.isEmpty()) close(job)
        eligible.forEach { it.complete(AcquisitionResult(
            location, AcquisitionEnd.SAMPLE, true, job.latestSource, job.currentEnd,
            job.retainedEvidence.map(::Location), latestSupport = job.latestSupport?.let(::Location),
        )) }
    }

    private fun cancel(job: Job, consumer: Consumer) {
        job.consumers.remove(consumer)
        if (job.consumers.isEmpty()) close(job)
    }

    private fun finish(job: Job, end: AcquisitionEnd) {
        if (job.closed) return
        val consumers = job.consumers.toList()
        job.consumers.clear()
        val latest = job.latest
        close(job)
        consumers.filterNot { it.token.isCancellationRequested }.forEach {
            it.complete(AcquisitionResult(latest, end, false, job.latestSource, job.currentEnd,
                job.retainedEvidence.map(::Location), it.rejected, job.latestSupport?.let(::Location)))
        }
    }

    private fun close(job: Job) {
        if (job.closed) return
        job.closed = true
        if (active[job.maxAgeMs] === job) active.remove(job.maxAgeMs)
        if (job.started) handler.removeCallbacks(job.timeout)
        job.cts.cancel()
        job.callback?.let {
            try { removeUpdates(job.context, it) } catch (_: Exception) { }
        }
    }
}
