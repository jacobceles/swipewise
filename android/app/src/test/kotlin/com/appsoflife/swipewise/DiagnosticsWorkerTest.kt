package com.appsoflife.swipewise

import android.content.Context
import java.io.File
import java.util.concurrent.Executor
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Synthetic local server only; no live service or App Check token. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DiagnosticsWorkerTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val origin = "https://diagnostics.example"
    private lateinit var db: DiagnosticsDatabase
    private lateinit var controller: DiagnosticsController
    private val server = MockWebServer()
    private val unknown = DiagnosticsReport.Availability.UNKNOWN
    private val header = DiagnosticsController.ReportHeader(39, 1, DiagnosticsReport.Manufacturer.GOOGLE, 34,
        DiagnosticsReport.Capabilities(unknown, unknown, DiagnosticsReport.LocationPermission.UNKNOWN,
            unknown, unknown, unknown, unknown, unknown))
    private val start = DiagnosticsController.AttemptStart(
        DiagnosticsReport.Context.BASELINE, 30, DiagnosticsReport.VerificationMode.BALANCED,
        DiagnosticsReport.EntryQuality.COMPATIBLE, header.capabilities,
    )

    @Before fun setup() {
        File(context.noBackupFilesDir, "diagnostics-v1.db").delete()
        db = DiagnosticsDatabase(context)
        controller = DiagnosticsController(db, origin, Executor { it.run() }, headerSource = { header })
        server.start()
    }

    @After fun cleanup() {
        server.close()
        db.close()
    }

    private fun uploader(token: String? = "synthetic-app-check"): DiagnosticsUploader {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            chain.proceed(chain.request().newBuilder().url(server.url(chain.request().url.encodedPath)).build())
        }.build()
        return DiagnosticsUploader(controller, { token }, client)
    }
    private fun count(sql: String) = db.readableDatabase.rawQuery(sql, null).use { it.moveToFirst(); it.getInt(0) }
    private fun ackEveryReport() {
        server.dispatcher = object : mockwebserver3.Dispatcher() {
            override fun dispatch(request: mockwebserver3.RecordedRequest): MockResponse {
                val id = org.json.JSONObject(request.body!!.utf8()).getString("reportId")
                return MockResponse.Builder().code(200)
                    .body("""{"schemaVersion":1,"reportId":"$id","status":"accepted","expiresAtEpochSeconds":2000000000}""").build()
            }
        }
    }
    private fun attempts(n: Int) = repeat(n) {
        controller.beginAttempt(it.toLong(), start)
        controller.finishAttempt(it.toLong(), DiagnosticsReport.Outcome.VERIFIED, DiagnosticsReport.Notification.SUBMITTED)
    }

    @Test fun `a failing freeze cannot block queued deletions`() {
        db.writableDatabase.execSQL(
            "INSERT INTO receipts(report_id, capability, retain_until, sent) VALUES (?,?,?,1)",
            arrayOf<Any>("00000000-0000-4000-8000-000000000001", ByteArray(32), Long.MAX_VALUE),
        )
        controller.deleteSent()
        server.enqueue(MockResponse.Builder().code(200).body("""{"schemaVersion":1,"status":"processed"}""").build())
        // Must not throw: run() isolates the freeze failure itself.
        assertFalse(DiagnosticsWorker.run(controller, uploader(null), { error("header unavailable") }) { false })
        assertEquals(1, server.requestCount)
        assertEquals(0, count("SELECT COUNT(*) FROM receipts"))
    }

    @Test fun `a failing freeze cannot block already frozen reports`() {
        controller.configure(1, origin, DiagnosticsController.DisclosureAction.CONTINUE_WITH)
        controller.reportIssue(DiagnosticsReport.FeedbackLabel.MISSED, null, true)
        ackEveryReport()
        DiagnosticsWorker.run(controller, uploader(), { error("freeze keeps failing") }) { false }
        assertEquals(1, server.requestCount)
        assertEquals(0, count("SELECT COUNT(*) FROM outbox"))
    }

    @Test fun `one run sends every pending attempt in one report and records success`() {
        controller.configure(1, origin, DiagnosticsController.DisclosureAction.CONTINUE_WITH)
        attempts(40)
        ackEveryReport()
        assertFalse(DiagnosticsWorker.run(controller, uploader(), { header }) { false })
        assertEquals(1, server.requestCount)
        val body = org.json.JSONObject(server.takeRequest().body!!.utf8())
        assertEquals(2, body.getInt("schemaVersion"))
        assertEquals(40, body.getJSONObject("content").getJSONArray("attempts").length())
        val state = controller.getState()
        assertEquals(0, state.pendingAttempts)
        assertEquals("sent", state.lastUpload.state)
        assertNull(state.lastUpload.failureReason)
        assertEquals(7, state.budgetRemaining)
    }

    @Test fun `a split upload still goes out in one run`() {
        controller.configure(1, origin, DiagnosticsController.DisclosureAction.CONTINUE_WITH)
        repeat(30) { token ->
            controller.beginAttempt(token.toLong(), start)
            repeat(20) { elapsed ->
                controller.observeAttemptEvent(token.toLong(), DiagnosticsReport.Event(
                    DiagnosticsReport.Stage.ACQUISITION_RESULT, elapsed, check = DiagnosticsReport.Check.RECHECK,
                    scheduledDelayMs = 30_000, acquisitionMs = 8_000, fixAge = DiagnosticsReport.FixAge.S15_60,
                    fixAccuracy = DiagnosticsReport.FixAccuracy.M0_25,
                    acquisitionCompletion = DiagnosticsReport.AcquisitionCompletion.ACTIVE_UPDATE,
                    outcome = DiagnosticsReport.Outcome.VERIFIED, capabilities = header.capabilities,
                ))
            }
            controller.finishAttempt(token.toLong(), DiagnosticsReport.Outcome.VERIFIED, DiagnosticsReport.Notification.SUBMITTED)
        }
        ackEveryReport()
        assertFalse(DiagnosticsWorker.run(controller, uploader(), { header }) { false })
        assertEquals(3, server.requestCount)
        var sent = 0
        repeat(3) { sent += org.json.JSONObject(server.takeRequest().body!!.utf8()).getJSONObject("content").getJSONArray("attempts").length() }
        assertEquals(30, sent)
        val state = controller.getState()
        assertEquals(0, state.pendingAttempts)
        assertEquals(0, state.pendingReports)
        assertEquals(7, state.budgetRemaining) // one upload, one unit
        assertEquals("sent", state.lastUpload.state)
    }

    @Test fun `offline keeps the report, records the reason and asks to retry`() {
        controller.configure(1, origin, DiagnosticsController.DisclosureAction.CONTINUE_WITH)
        attempts(3)
        server.enqueue(MockResponse.Builder().onRequestStart(mockwebserver3.SocketEffect.CloseSocket()).build())
        assertTrue(DiagnosticsWorker.run(controller, uploader(), { header }) { false })
        val state = controller.getState()
        assertEquals(DiagnosticsController.LastUpload("failed", state.lastUpload.finishedAt, DiagnosticsController.FailureReason.OFFLINE),
            state.lastUpload)
        assertNotNull(state.lastUpload.finishedAt)
        assertEquals(3, state.pendingAttempts)
        assertEquals(1, state.pendingReports)
        // The retry resends the same report without a second budget unit.
        ackEveryReport()
        assertFalse(DiagnosticsWorker.run(controller, uploader(), { header }) { false })
        assertEquals(7, controller.getState().budgetRemaining)
        assertEquals("sent", controller.getState().lastUpload.state)
    }

    @Test fun `server errors and a missing token retry while terminal rejection does not`() {
        controller.configure(1, origin, DiagnosticsController.DisclosureAction.CONTINUE_WITH)
        controller.reportIssue(DiagnosticsReport.FeedbackLabel.MISSED, null, false)
        assertTrue(DiagnosticsWorker.run(controller, uploader(null), { header }) { false })
        assertEquals(DiagnosticsController.FailureReason.UNAVAILABLE, controller.getState().lastUpload.failureReason)
        server.enqueue(MockResponse.Builder().code(503).build())
        assertTrue(DiagnosticsWorker.run(controller, uploader(), { header }) { false })
        assertEquals(DiagnosticsController.FailureReason.SERVER, controller.getState().lastUpload.failureReason)
        server.enqueue(MockResponse.Builder().code(400).body("""{"schemaVersion":1,"error":"invalid_report"}""").build())
        assertFalse(DiagnosticsWorker.run(controller, uploader(), { header }) { false })
        assertEquals(DiagnosticsController.FailureReason.SERVER, controller.getState().lastUpload.failureReason)
        assertEquals(0, controller.getState().pendingReports)
    }

    @Test fun `an exhausted budget is reported as limit without retrying`() {
        controller.configure(1, origin, DiagnosticsController.DisclosureAction.CONTINUE_WITH)
        attempts(1)
        val now = System.currentTimeMillis()
        repeat(8) { db.writableDatabase.execSQL("INSERT INTO budget_claims VALUES (?, ?)", arrayOf<Any>("other-$it", now)) }
        assertFalse(DiagnosticsWorker.run(controller, uploader(), { header }) { false })
        assertEquals(0, server.requestCount)
        val state = controller.getState()
        assertEquals(DiagnosticsController.FailureReason.LIMIT, state.lastUpload.failureReason)
        assertEquals(now + 24L * 60 * 60 * 1000, state.nextAvailableAt)
    }

    @Test fun `a failed deletion asks to retry and nothing to send leaves the outcome alone`() {
        db.writableDatabase.execSQL(
            "INSERT INTO receipts(report_id, capability, retain_until, sent) VALUES (?,?,?,1)",
            arrayOf<Any>("00000000-0000-4000-8000-000000000001", ByteArray(32), Long.MAX_VALUE),
        )
        controller.deleteSent()
        server.enqueue(MockResponse.Builder().code(503).build())
        assertTrue(DiagnosticsWorker.run(controller, uploader(), { header }) { false })
        assertEquals(1, count("SELECT COUNT(*) FROM receipts"))
        assertEquals("idle", controller.getState().lastUpload.state)
    }
}
