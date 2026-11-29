package com.appsoflife.swipewise

import android.content.Context
import java.io.File
import java.util.concurrent.Executor
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** The daily health check. Synthetic local server only; no live service or App Check token. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DiagnosticsHealthCheckTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val origin = "https://diagnostics.example"
    private lateinit var db: DiagnosticsDatabase
    private lateinit var controller: DiagnosticsController
    private val server = MockWebServer()
    private val unknown = DiagnosticsReport.Availability.UNKNOWN
    private val header = DiagnosticsController.ReportHeader(45, 1, DiagnosticsReport.Manufacturer.GOOGLE, 34,
        DiagnosticsReport.Capabilities(unknown, unknown, DiagnosticsReport.LocationPermission.UNKNOWN,
            unknown, unknown, unknown, unknown, unknown))
    private val check = DiagnosticsReport.HealthCheck(45, DiagnosticsReport.Manufacturer.GOOGLE, 34,
        header.capabilities, DiagnosticsReport.StoreAreas.REGISTERED)
    private val start = DiagnosticsController.AttemptStart(
        DiagnosticsReport.Context.BASELINE, 30, DiagnosticsReport.VerificationMode.BALANCED,
        DiagnosticsReport.EntryQuality.COMPATIBLE, header.capabilities,
    )
    private class Clock : DiagnosticsController.ClaimClock {
        var now = 1_800_000_000_000L
        override fun wall() = now
        override fun elapsed() = 100_000L
        override fun boot() = 1
    }
    private val clock = Clock()
    private val day = 24L * 60 * 60 * 1000
    // Per path and kind; every other request is answered by [respond].
    private var healthStatus = 200
    private var alertStatus = 200
    private val bodies = mutableListOf<JSONObject>()

    @Before fun setup() {
        File(context.noBackupFilesDir, "diagnostics-v1.db").delete()
        db = DiagnosticsDatabase(context)
        controller = controller(origin)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = JSONObject(request.body!!.utf8())
                synchronized(bodies) { bodies.add(body) }
                val status = if (body.optString("kind") == "health") healthStatus else alertStatus
                if (status != 200) return MockResponse.Builder().code(status).build()
                return MockResponse.Builder().code(200).body("""{"schemaVersion":1,"reportId":"${body.getString("reportId")}",""" +
                    """"status":"accepted","expiresAtEpochSeconds":2000000000}""").build()
            }
        }
        server.start()
    }

    @After fun cleanup() {
        server.close()
        db.close()
    }

    private fun controller(expected: String) =
        DiagnosticsController(db, expected, Executor { it.run() }, clock) { header }

    private fun uploader(token: String? = "synthetic-app-check"): DiagnosticsUploader {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            assertEquals("diagnostics.example", chain.request().url.host)
            chain.proceed(chain.request().newBuilder().url(server.url(chain.request().url.encodedPath)).build())
        }.build()
        return DiagnosticsUploader(controller, { token }, client)
    }

    /** One periodic run (the only kind that sends a health check). */
    private fun periodic(token: String? = "synthetic-app-check") =
        DiagnosticsWorker.run(controller, uploader(token), { header }, { check }) { false }

    private fun healthBodies() = synchronized(bodies) { bodies.filter { it.optString("kind") == "health" } }
    private fun count(sql: String) = db.readableDatabase.rawQuery(sql, null).use { it.moveToFirst(); it.getInt(0) }

    @Test fun `sends with sharing off, before the disclosure and signed out`() {
        periodic()
        assertEquals(1, healthBodies().size)
        // Sharing explicitly off.
        controller.configure(2, origin, DiagnosticsController.DisclosureAction.CONTINUE_WITHOUT)
        assertEquals("off", controller.getState().blockedReason)
        clock.now += day
        periodic()
        assertEquals(2, healthBodies().size)
        // Signed out.
        controller.setSharing(true)
        controller.revokeForSignOut()
        assertEquals("signed_out", controller.getState().blockedReason)
        clock.now += day
        periodic()
        assertEquals(3, healthBodies().size)
    }

    @Test fun `the wire body is the health check alone, under a fresh random ID each time`() {
        periodic()
        clock.now += day
        periodic()
        val (first, second) = healthBodies()
        for (body in listOf(first, second)) {
            assertEquals(setOf("schemaVersion", "kind", "reportId", "content"), body.keys().asSequence().toSet())
            assertEquals(2, body.getInt("schemaVersion"))
            assertEquals(setOf("appBuild", "manufacturer", "androidApi", "capabilities", "storeAreas"),
                body.getJSONObject("content").keys().asSequence().toSet())
            assertEquals("registered", body.getJSONObject("content").getString("storeAreas"))
        }
        assertNotEquals(first.getString("reportId"), second.getString("reportId"))
        // Nothing is stored for it: no outbox row and no deletion receipt.
        assertEquals(0, count("SELECT COUNT(*) FROM outbox"))
        assertEquals(0, count("SELECT COUNT(*) FROM receipts"))
    }

    @Test fun `at most once per 24 hours by the wall clock`() {
        periodic()
        periodic()
        clock.now += day - 1
        periodic()
        assertEquals(1, healthBodies().size)
        clock.now += 1
        periodic()
        assertEquals(2, healthBodies().size)
        // A clock set back before the last check does not stall the schedule.
        clock.now -= 10 * day
        periodic()
        assertEquals(3, healthBodies().size)
    }

    @Test fun `a failed check is tried again on the next periodic run`() {
        healthStatus = 503
        periodic()
        assertEquals(1, healthBodies().size)
        healthStatus = 200
        periodic()
        assertEquals(2, healthBodies().size)
        periodic()
        assertEquals(2, healthBodies().size) // acknowledged: not due again for 24 h
        clock.now += day
        healthStatus = 400 // e.g. a server older than the health check
        periodic()
        periodic()
        assertEquals(4, healthBodies().size)
    }

    @Test fun `no token or no network counts as not sent`() {
        periodic(token = null)
        assertEquals(0, healthBodies().size)
        periodic()
        assertEquals(1, healthBodies().size)
    }

    @Test fun `only periodic runs send it, never Send now or a problem report`() {
        controller.configure(2, origin, DiagnosticsController.DisclosureAction.CONTINUE_WITH)
        controller.reportIssue(DiagnosticsReport.FeedbackLabel.MISSED, null, false)
        DiagnosticsWorker.run(controller, uploader(), { header }) { false }
        assertEquals(1, synchronized(bodies) { bodies.size })
        assertEquals(0, healthBodies().size)
    }

    @Test fun `gated only by the build's diagnostics origin`() {
        controller = controller("")
        periodic()
        assertEquals(0, server.requestCount)
        // Dart's configured origin is not needed: a fresh install has none.
        controller = controller(origin)
        periodic()
        assertEquals(1, healthBodies().size)
    }

    @Test fun `never changes what the app shows`() {
        val before = controller.getState()
        healthStatus = 503
        periodic()
        healthStatus = 200
        periodic()
        assertEquals(2, healthBodies().size)
        val after = controller.getState()
        assertEquals(before, after)
        assertEquals(0, after.pendingAttempts)
        assertEquals(0, after.pendingReports)
        assertEquals(0, after.deletionReceipts)
        assertEquals("idle", after.lastUpload.state)
        // Delete sent reports has nothing to delete either.
        controller.deleteSent()
        assertEquals(0, count("SELECT COUNT(*) FROM receipts"))
    }

    @Test fun `in a run with alert reports, the shown outcome is the alert reports' alone`() {
        controller.configure(2, origin, DiagnosticsController.DisclosureAction.CONTINUE_WITH)
        controller.beginAttempt(1, start)
        controller.finishAttempt(1, DiagnosticsReport.Outcome.VERIFIED, DiagnosticsReport.Notification.SUBMITTED)
        healthStatus = 503
        assertFalse(periodic()) // a failed health check never asks WorkManager to retry
        assertEquals(1, healthBodies().size)
        var state = controller.getState()
        assertEquals("sent", state.lastUpload.state)
        assertNull(state.lastUpload.failureReason)
        assertEquals(0, state.pendingAttempts)
        // And the reverse: a sent health check does not hide a failed alert upload.
        controller.beginAttempt(2, start)
        controller.finishAttempt(2, DiagnosticsReport.Outcome.VERIFIED, DiagnosticsReport.Notification.SUBMITTED)
        healthStatus = 200
        alertStatus = 503
        assertTrue(periodic())
        assertEquals(2, healthBodies().size)
        state = controller.getState()
        assertEquals("failed", state.lastUpload.state)
        assertEquals(DiagnosticsController.FailureReason.SERVER, state.lastUpload.failureReason)
        assertEquals(1, state.pendingAttempts)
        assertEquals(1, state.pendingReports)
    }

    @Test fun `a stopped run sends nothing`() {
        DiagnosticsWorker.run(controller, uploader(), { header }, { check }) { true }
        assertEquals(0, server.requestCount)
    }
}
