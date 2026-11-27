package com.appsoflife.swipewise

import android.content.Context
import android.location.Location
import android.os.SystemClock
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationResult
import com.google.android.gms.tasks.CancellationTokenSource
import com.google.android.gms.tasks.TaskCompletionSource
import com.google.android.gms.tasks.Tasks
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FreshLocationAcquisitionTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private fun location(ageMs: Long, accuracy: Float = 10f): Location = Location("synthetic").apply {
        latitude = 40.0
        longitude = -74.0
        this.accuracy = accuracy
        elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos() - ageMs * 1_000_000L
    }

    @Test fun `shared stale request keeps boundaries and cancellation independent`() {
        SystemClock.sleep(100_000L)
        val oldCurrent = FreshLocationAcquisition.requestCurrent
        val oldUpdates = FreshLocationAcquisition.requestUpdates
        val oldRemove = FreshLocationAcquisition.removeUpdates
        val initial = TaskCompletionSource<Location>()
        var calls = 0
        var updateCalls = 0
        var removals = 0
        var callback: LocationCallback? = null
        val one = CancellationTokenSource()
        val two = CancellationTokenSource()
        val three = CancellationTokenSource()
        var first: AcquisitionResult? = null
        var second: AcquisitionResult? = null
        var third: AcquisitionResult? = null
        try {
            FreshLocationAcquisition.requestCurrent = { _, _, _ -> calls++; initial.task }
            FreshLocationAcquisition.requestUpdates = { _, request, cb ->
                updateCalls++
                assertEquals(2, request.maxUpdates)
                assertEquals(0L, request.maxUpdateAgeMillis)
                callback = cb
                Tasks.forResult(null)
            }
            FreshLocationAcquisition.removeUpdates = { _, _ -> removals++ }
            val now = SystemClock.elapsedRealtimeNanos()
            FreshLocationAcquisition.acquire(context, { now - 30_000_000_000L }, { 15_000_000_000L }, one.token) { first = it }
            FreshLocationAcquisition.acquire(context, { now + 1_000_000_000L }, { 15_000_000_000L }, two.token) { second = it }
            FreshLocationAcquisition.acquire(context, { 0L }, { 15_000_000_000L }, three.token) { third = it }
            three.cancel()
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            initial.setResult(location(30_000))
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            assertEquals(1, calls)
            assertEquals(1, updateCalls)
            callback!!.onLocationResult(LocationResult.create(listOf(location(0))))
            assertEquals(AcquisitionEnd.SAMPLE, first!!.end)
            assertTrue(first!!.accepted)
            assertEquals(AcquisitionSource.ACTIVE_UPDATE, first!!.source)
            assertEquals(CurrentLocationEnd.SAMPLE, first!!.currentEnd)
            assertNull(second)
            assertNull(third)
            SystemClock.sleep(2_000L)
            callback!!.onLocationResult(LocationResult.create(listOf(location(0))))
            assertEquals(AcquisitionEnd.SAMPLE, second!!.end)
            assertEquals(1, removals)
        } finally {
            one.cancel(); two.cancel(); three.cancel()
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            FreshLocationAcquisition.requestCurrent = oldCurrent
            FreshLocationAcquisition.requestUpdates = oldUpdates
            FreshLocationAcquisition.removeUpdates = oldRemove
        }
    }

    @Test fun `timeout retains stale sample and cleans update request`() {
        SystemClock.sleep(100_000L)
        val oldCurrent = FreshLocationAcquisition.requestCurrent
        val oldUpdates = FreshLocationAcquisition.requestUpdates
        val oldRemove = FreshLocationAcquisition.removeUpdates
        val initial = TaskCompletionSource<Location>()
        val token = CancellationTokenSource()
        var result: AcquisitionResult? = null
        var removals = 0
        try {
            FreshLocationAcquisition.requestCurrent = { _, _, _ -> initial.task }
            FreshLocationAcquisition.requestUpdates = { _, _, _ -> Tasks.forResult(null) }
            FreshLocationAcquisition.removeUpdates = { _, _ -> removals++ }
            val stale = location(30_000)
            FreshLocationAcquisition.acquire(context, { 0L }, { 15_000_000_000L }, token.token) { result = it }
            initial.setResult(stale)
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(8_001, TimeUnit.MILLISECONDS)
            assertEquals(AcquisitionEnd.TIMEOUT, result!!.end)
            assertEquals(stale.elapsedRealtimeNanos, result!!.fix!!.elapsedRealtimeNanos)
            assertFalse(result!!.accepted)
            assertEquals(AcquisitionSource.CURRENT, result!!.source)
            assertEquals(1, removals)
        } finally {
            token.cancel()
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            FreshLocationAcquisition.requestCurrent = oldCurrent
            FreshLocationAcquisition.requestUpdates = oldUpdates
            FreshLocationAcquisition.removeUpdates = oldRemove
        }
    }

    @Test fun `update security failure is not masked by retained stale fix`() {
        SystemClock.sleep(100_000L)
        val oldCurrent = FreshLocationAcquisition.requestCurrent
        val oldUpdates = FreshLocationAcquisition.requestUpdates
        val oldRemove = FreshLocationAcquisition.removeUpdates
        val initial = TaskCompletionSource<Location>()
        val token = CancellationTokenSource()
        var result: AcquisitionResult? = null
        try {
            FreshLocationAcquisition.requestCurrent = { _, _, _ -> initial.task }
            FreshLocationAcquisition.requestUpdates = { _, _, _ -> Tasks.forException(SecurityException()) }
            FreshLocationAcquisition.removeUpdates = { _, _ -> }
            FreshLocationAcquisition.acquire(context, { 0L }, { 15_000_000_000L }, token.token) { result = it }
            initial.setResult(location(30_000))
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            assertEquals(AcquisitionEnd.SECURITY, result!!.end)
            assertNotNull(result!!.fix)
        } finally {
            token.cancel()
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            FreshLocationAcquisition.requestCurrent = oldCurrent
            FreshLocationAcquisition.requestUpdates = oldUpdates
            FreshLocationAcquisition.removeUpdates = oldRemove
        }
    }

    @Test fun `late joiner cannot extend shared eight second budget`() {
        SystemClock.sleep(100_000L)
        val oldCurrent = FreshLocationAcquisition.requestCurrent
        val oldUpdates = FreshLocationAcquisition.requestUpdates
        val oldRemove = FreshLocationAcquisition.removeUpdates
        val initial = TaskCompletionSource<Location>()
        val firstToken = CancellationTokenSource()
        val lateToken = CancellationTokenSource()
        var first: AcquisitionResult? = null
        var late: AcquisitionResult? = null
        var updates = 0
        try {
            FreshLocationAcquisition.requestCurrent = { _, _, _ -> initial.task }
            FreshLocationAcquisition.requestUpdates = { _, _, _ -> updates++; Tasks.forResult(null) }
            FreshLocationAcquisition.removeUpdates = { _, _ -> }
            FreshLocationAcquisition.acquire(context, { 0L }, { 15_000_000_000L }, firstToken.token) { first = it }
            initial.setResult(location(30_000))
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(7_000, TimeUnit.MILLISECONDS)
            FreshLocationAcquisition.acquire(context, { 0L }, { 15_000_000_000L }, lateToken.token) { late = it }
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(1_001, TimeUnit.MILLISECONDS)
            assertEquals(1, updates)
            assertEquals(AcquisitionEnd.TIMEOUT, first!!.end)
            assertEquals(AcquisitionEnd.TIMEOUT, late!!.end)
        } finally {
            firstToken.cancel(); lateToken.cancel()
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            FreshLocationAcquisition.requestCurrent = oldCurrent
            FreshLocationAcquisition.requestUpdates = oldUpdates
            FreshLocationAcquisition.removeUpdates = oldRemove
        }
    }

    @Test fun `same consumer boundary moves while current location is held`() {
        SystemClock.sleep(100_000L)
        val oldCurrent = FreshLocationAcquisition.requestCurrent
        val oldUpdates = FreshLocationAcquisition.requestUpdates
        val oldRemove = FreshLocationAcquisition.removeUpdates
        val initial = TaskCompletionSource<Location>()
        val token = CancellationTokenSource()
        var result: AcquisitionResult? = null
        var callback: LocationCallback? = null
        var boundary = 0L
        try {
            FreshLocationAcquisition.requestCurrent = { _, _, _ -> initial.task }
            FreshLocationAcquisition.requestUpdates = { _, _, cb -> callback = cb; Tasks.forResult(null) }
            FreshLocationAcquisition.removeUpdates = { _, _ -> }
            FreshLocationAcquisition.acquire(context, { boundary }, { 15_000_000_000L }, token.token) { result = it }
            val before = location(0)
            SystemClock.sleep(1L)
            boundary = SystemClock.elapsedRealtimeNanos()
            initial.setResult(before)
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            assertNull(result)
            SystemClock.sleep(1L)
            callback!!.onLocationResult(LocationResult.create(listOf(location(0))))
            assertEquals(AcquisitionEnd.SAMPLE, result!!.end)
            assertTrue(result!!.fix!!.elapsedRealtimeNanos > boundary)
        } finally {
            token.cancel()
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            FreshLocationAcquisition.requestCurrent = oldCurrent
            FreshLocationAcquisition.requestUpdates = oldUpdates
            FreshLocationAcquisition.removeUpdates = oldRemove
        }
    }
}
