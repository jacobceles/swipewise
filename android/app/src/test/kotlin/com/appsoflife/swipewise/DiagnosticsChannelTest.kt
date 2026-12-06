package com.appsoflife.swipewise

import android.content.Context
import android.os.Looper
import com.google.android.gms.location.LocationServices
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DiagnosticsChannelTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private lateinit var diagnostics: AuthorizedDiagnosticsFixture
    private val plugin = GeofencePlugin()

    @Before fun setUp() {
        diagnostics = AuthorizedDiagnosticsFixture(context) {
            DiagnosticsController.ReportHeader(39, 1, DiagnosticsReport.Manufacturer.GOOGLE, 34,
                DiagnosticsReport.Capabilities(
                    DiagnosticsReport.Availability.ENABLED, DiagnosticsReport.Availability.UNKNOWN,
                    DiagnosticsReport.LocationPermission.FOREGROUND_COARSE, DiagnosticsReport.Availability.UNKNOWN,
                    DiagnosticsReport.Availability.UNKNOWN, DiagnosticsReport.Availability.UNKNOWN,
                    DiagnosticsReport.Availability.UNKNOWN, DiagnosticsReport.Availability.UNKNOWN,
                ))
        }
        plugin.initialize(context, LocationServices.getGeofencingClient(context))
    }

    @After fun tearDown() = diagnostics.close()

    /** Returns the success value, or the error code prefixed with "error:". */
    private fun call(method: String, args: Map<String, Any?>? = null): Any? {
        var outcome: Any? = "pending"
        plugin.onMethodCall(MethodCall(method, args), object : MethodChannel.Result {
            override fun success(result: Any?) { outcome = result }
            override fun error(code: String, message: String?, details: Any?) { outcome = "error:$code" }
            override fun notImplemented() { outcome = "notImplemented" }
        })
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (outcome == "pending" && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        return outcome
    }

    @Test fun `state crosses as the v2 map only`() {
        val state = call("diagnostics.getState") as Map<*, *>
        assertEquals(setOf("sharingPreference", "disclosureRequired", "effectiveCollection", "blockedReason",
            "pendingAttempts", "pendingReports", "deletionReceipts", "deletionStatus",
            "lastUpload"), state.keys)
        assertEquals(true, state["effectiveCollection"])
        assertEquals(setOf("state", "finishedAt", "failureReason"), (state["lastUpload"] as Map<*, *>).keys)
    }

    @Test fun `switching off is authoritative and persisted`() {
        val state = call("diagnostics.setSharing", mapOf("enabled" to false)) as Map<*, *>
        assertEquals(false, state["sharingPreference"])
        assertEquals("off", state["blockedReason"])
        assertEquals("off", (call("diagnostics.getState") as Map<*, *>)["blockedReason"])
    }

    @Test fun `wire enums map exactly and unknown values fail closed`() {
        assertNull(call("diagnostics.observeHealth", mapOf("discovery" to "cache_only",
            "registration" to "registered", "cache" to "hit", "incomplete" to false)))
        assertEquals("error:INVALID_ARGUMENT", call("diagnostics.observeHealth", mapOf("discovery" to "CACHE_ONLY",
            "registration" to "registered", "cache" to "hit", "incomplete" to false)))
        val registration = mapOf("discovery" to "available", "registration" to "registered", "cache" to "miss",
            "incomplete" to false, "registrationTrigger" to "app", "registrationOutcome" to "ok_search",
            "coverageBucket" to "m150_300", "registrationFix" to "last_known_under_60s", "refinementUsed" to "r6_exhausted",
            "coverageLimiter" to "merchant_cap", "fenceCountBucket" to "c50_capped")
        assertNull(call("diagnostics.observeHealth", registration))
        for (key in listOf("registrationTrigger", "registrationOutcome", "coverageBucket", "registrationFix",
            "refinementUsed", "coverageLimiter", "fenceCountBucket")) {
            assertEquals(key, "error:INVALID_ARGUMENT", call("diagnostics.observeHealth", registration + (key to "bogus")))
            assertNull(key, call("diagnostics.observeHealth", registration - key))
        }
        assertEquals("error:INVALID_ARGUMENT", call("diagnostics.reportIssue",
            mapOf("label" to "Missed", "authorizeOneShot" to true)))
        assertEquals("error:INVALID_ARGUMENT", call("diagnostics.setSharing", mapOf("enabled" to "true")))
        assertEquals("error:INVALID_ARGUMENT", call("diagnostics.unknown"))
    }

    @Test fun `untrusted origin is rejected without exposing details`() {
        assertEquals("error:INVALID_ARGUMENT", call("diagnostics.configure", mapOf("disclosureVersion" to 1,
            "trustedR2Origin" to "https://attacker.example", "disclosureAction" to "continue_with")))
    }

    @Test fun `one shot issue report queues an upload request`() {
        val outcome = call("diagnostics.reportIssue",
            mapOf("label" to "missed", "arrivalOffsetBucket" to "m1_5", "authorizeOneShot" to true))
        val state = outcome as? Map<*, *> ?: error("unexpected $outcome")
        assertEquals(1, state["pendingReports"])
    }

    @Test fun `send now changes nothing and a malformed attempt reference fails closed`() {
        val before = call("diagnostics.getState")
        assertEquals(before, call("diagnostics.sendNow"))
        assertEquals("error:INVALID_ARGUMENT", call("diagnostics.reportIssue",
            mapOf("label" to "missed", "authorizeOneShot" to true, "attemptRef" to "1")))
        val linked = call("diagnostics.reportIssue",
            mapOf("label" to "missed", "authorizeOneShot" to false, "attemptRef" to 7)) as Map<*, *>
        assertEquals(1, linked["pendingReports"])
    }
}
