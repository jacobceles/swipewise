package com.appsoflife.swipewise

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import com.google.android.gms.location.ActivityTransition
import com.google.android.gms.location.ActivityTransitionEvent
import com.google.android.gms.location.DetectedActivity
import com.google.android.gms.location.Geofence
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** The receivers feed health.registrationSummary; diagnostics never change what they do. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RegistrationCountersTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private lateinit var diagnostics: AuthorizedDiagnosticsFixture

    @Before fun setup() {
        diagnostics = AuthorizedDiagnosticsFixture(context)
        SystemClock.sleep(1_000_000L)
        BootIdentity.testBootCount = 1
        context.getSharedPreferences("swipewise_reregister", Context.MODE_PRIVATE).edit().clear().commit()
        ActivityState.clear(context)
        ReregisterScheduler.enqueueOverride = { }
    }

    @After fun cleanup() {
        ReregisterScheduler.enqueueOverride = null
        BootIdentity.testBootCount = null
        diagnostics.close()
    }

    private fun counted(kind: String): Int = DiagnosticsDatabase(context).use { db ->
        db.readableDatabase.rawQuery("SELECT COUNT(*) FROM registration_counters WHERE kind=?", arrayOf(kind))
            .use { it.moveToFirst(); it.getInt(0) }
    }

    @Test fun `each boundary EXIT counts once`() {
        val exit = Intent().putExtra("com.google.android.location.intent.extra.transition", Geofence.GEOFENCE_TRANSITION_EXIT)
            .putExtra("com.google.android.location.intent.extra.geofence_list", ArrayList<ByteArray>())
        BoundaryGeofenceReceiver().onReceive(context, exit)
        BoundaryGeofenceReceiver().onReceive(context, exit)
        assertEquals(2, counted("boundary_exit"))
    }

    @Test fun `a batch that left a vehicle counts once`() {
        val now = SystemClock.elapsedRealtimeNanos()
        ActivityTransitionReceiver().handleTransitions(context, listOf(
            ActivityTransitionEvent(DetectedActivity.IN_VEHICLE, ActivityTransition.ACTIVITY_TRANSITION_EXIT, now - 3_000L),
            ActivityTransitionEvent(DetectedActivity.IN_VEHICLE, ActivityTransition.ACTIVITY_TRANSITION_ENTER, now - 2_000L),
            ActivityTransitionEvent(DetectedActivity.WALKING, ActivityTransition.ACTIVITY_TRANSITION_ENTER, now - 1_000L),
        ), now)
        assertEquals(1, counted("vehicle_exit"))
        // A batch without leaving a vehicle counts nothing.
        ActivityTransitionReceiver().handleTransitions(context, listOf(
            ActivityTransitionEvent(DetectedActivity.STILL, ActivityTransition.ACTIVITY_TRANSITION_ENTER, now - 500L),
        ), now)
        assertEquals(1, counted("vehicle_exit"))
    }
}
