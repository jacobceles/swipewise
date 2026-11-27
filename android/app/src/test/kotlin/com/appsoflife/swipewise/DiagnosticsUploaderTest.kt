package com.appsoflife.swipewise

import android.content.Context
import java.io.File
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.SocketEffect
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Synthetic local server only; no live service, credential or real App Check token. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DiagnosticsUploaderTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val origin = "https://diagnostics.example"
    private lateinit var db: DiagnosticsDatabase
    private lateinit var controller: DiagnosticsController
    private val server = MockWebServer()
    private val tokenCalls = mutableListOf<Boolean>()
    private var token: String? = "synthetic-app-check"
    private class Clock : DiagnosticsController.ClaimClock {
        var now = System.currentTimeMillis()
        override fun wall() = now
        override fun elapsed() = 100_000L
        override fun boot() = 1
        override fun process() = "fixture-process"
        override fun processStartElapsed() = 0L
    }
    private val clock = Clock()
    private val header = DiagnosticsController.ReportHeader(
        39, 1, DiagnosticsReport.Manufacturer.GOOGLE, 34,
        DiagnosticsReport.Capabilities(
            DiagnosticsReport.Availability.ENABLED, DiagnosticsReport.Availability.UNKNOWN,
            DiagnosticsReport.LocationPermission.FOREGROUND_COARSE, DiagnosticsReport.Availability.UNKNOWN,
            DiagnosticsReport.Availability.UNKNOWN, DiagnosticsReport.Availability.UNKNOWN,
            DiagnosticsReport.Availability.UNKNOWN, DiagnosticsReport.Availability.UNKNOWN,
        ),
    )

    @Before fun setup() {
        File(context.noBackupFilesDir, "diagnostics-v1.db").delete()
        db = DiagnosticsDatabase(context)
        controller = DiagnosticsController(db, origin, Executor { it.run() }, clock) { header }
        controller.configure(1, origin, DiagnosticsController.DisclosureAction.CONTINUE_WITH)
        controller.reportIssue(DiagnosticsReport.FeedbackLabel.MISSED, null, true)
        clock.now = System.currentTimeMillis()
        server.start()
    }

    @After fun cleanup() {
        server.close()
        db.close()
    }

    private fun uploader(deadlineMs: Long = 5_000L, elapsedNow: Long = clock.elapsed()): DiagnosticsUploader {
        // The trusted HTTPS origin is fixed; tests route it to the local server.
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            assertEquals("https", request.url.scheme)
            assertEquals("diagnostics.example", request.url.host)
            chain.proceed(request.newBuilder().url(server.url(request.url.encodedPath)).build())
        }.build()
        return DiagnosticsUploader(controller, { force -> tokenCalls.add(force); token }, client, deadlineMs) { elapsedNow }
    }

    private fun count(sql: String) = db.readableDatabase.rawQuery(sql, null).use { it.moveToFirst(); it.getInt(0) }
    private fun reportId() = db.readableDatabase.rawQuery("SELECT report_id FROM outbox", null).use {
        assertTrue(it.moveToFirst()); it.getString(0)
    }
    private fun spent() = count("SELECT COALESCE((SELECT count FROM transmission_budget WHERE id=1), 0)")
    private fun respond(code: Int, body: String = "") =
        server.enqueue(MockResponse.Builder().code(code).body(body).build())
    private fun ack(id: String, extra: String = "") =
        """{"schemaVersion":1,"reportId":"$id","status":"accepted","expiresAtEpochSeconds":2000000000$extra}"""

    @Test fun `verified ACK acknowledges and keeps only the receipt`() {
        val id = reportId()
        respond(200, ack(id))
        assertEquals(DiagnosticsUploader.Result.ACKNOWLEDGED, uploader().sendNextReport())
        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals(DiagnosticsUploader.REPORTS_PATH, request.url.encodedPath)
        assertEquals("synthetic-app-check", request.headers["X-Firebase-AppCheck"])
        assertNull(request.headers["Authorization"])
        assertTrue(request.headers["Content-Type"]!!.startsWith("application/json"))
        assertTrue(request.body!!.utf8().contains(id))
        assertEquals(0, count("SELECT COUNT(*) FROM outbox"))
        assertEquals(1, count("SELECT COUNT(*) FROM receipts WHERE server_expiry_seconds=2000000000"))
    }

    @Test fun `unverifiable 200 bodies never acknowledge`() {
        val id = reportId()
        for (body in listOf(
            ack("00000000-0000-4000-8000-000000000001"),
            ack(id, ""","extra":1"""),
            """{"schemaVersion":1,"schemaVersion":1,"reportId":"$id","status":"accepted","expiresAtEpochSeconds":2000000000}""",
            ack(id, ""","pad":"${"x".repeat(5000)}""""),
        )) {
            respond(200, body)
            assertEquals(DiagnosticsUploader.Result.RETRY, uploader().sendNextReport())
            assertEquals(1, count("SELECT COUNT(*) FROM outbox"))
            assertEquals(0, count("SELECT COUNT(*) FROM receipts WHERE server_expiry_seconds IS NOT NULL"))
        }
    }

    @Test fun `invalid conflicting or oversize upload is terminal and keeps the receipt`() {
        listOf(400, 409, 413).forEachIndexed { index, code ->
            if (index > 0) {
                controller.reportIssue(DiagnosticsReport.FeedbackLabel.MISSED, null, true)
                clock.now = System.currentTimeMillis()
            }
            respond(code, """{"schemaVersion":1,"error":"invalid_report"}""")
            assertEquals(DiagnosticsUploader.Result.TERMINAL, uploader().sendNextReport())
            assertEquals(0, count("SELECT COUNT(*) FROM outbox"))
            assertEquals(index + 1, count("SELECT COUNT(*) FROM receipts"))
        }
    }

    @Test fun `one forced refresh after 401 spends a second claim`() {
        val id = reportId()
        respond(401, """{"schemaVersion":1,"error":"unauthorized"}""")
        respond(200, ack(id))
        assertEquals(DiagnosticsUploader.Result.ACKNOWLEDGED, uploader().sendNextReport())
        assertEquals(listOf(false, true), tokenCalls)
        assertEquals(2, server.requestCount)
        assertEquals(2, spent())
    }

    @Test fun `second 401 retries later without a third request`() {
        respond(401); respond(401); respond(200, ack(reportId()))
        assertEquals(DiagnosticsUploader.Result.RETRY, uploader().sendNextReport())
        assertEquals(2, server.requestCount)
        assertEquals(1, count("SELECT COUNT(*) FROM outbox WHERE lease_id IS NULL"))
    }

    @Test fun `rate limit unavailable redirect and dropped connection retry later`() {
        respond(429); respond(503)
        server.enqueue(MockResponse.Builder().code(302).addHeader("Location", server.url("/elsewhere")).build())
        server.enqueue(MockResponse.Builder().onRequestStart(SocketEffect.CloseSocket()).build())
        repeat(4) { assertEquals(DiagnosticsUploader.Result.RETRY, uploader().sendNextReport()) }
        assertEquals(4, server.requestCount)
        // The fourth connection drops before a request line is recorded.
        repeat(3) { assertEquals(DiagnosticsUploader.REPORTS_PATH, server.takeRequest().url.encodedPath) }
        assertEquals(1, count("SELECT COUNT(*) FROM outbox WHERE lease_id IS NULL"))
    }

    @Test fun `absolute deadline cancels a stalled response`() {
        server.enqueue(MockResponse.Builder().headersDelay(5, TimeUnit.SECONDS).body(ack(reportId())).build())
        val started = System.nanoTime()
        assertEquals(DiagnosticsUploader.Result.RETRY, uploader(deadlineMs = 300).sendNextReport())
        assertTrue(System.nanoTime() - started < TimeUnit.SECONDS.toNanos(3))
    }

    @Test fun `turning sharing off cancels an in-flight upload and keeps the receipt`() {
        server.enqueue(MockResponse.Builder().headersDelay(5, TimeUnit.SECONDS).body(ack(reportId())).build())
        val pool = Executors.newSingleThreadExecutor()
        try {
            val result = pool.submit<DiagnosticsUploader.Result> { uploader(deadlineMs = 10_000).sendNextReport() }
            assertNotNull(server.takeRequest(5, TimeUnit.SECONDS))
            val started = System.nanoTime()
            controller.setSharing(false)
            assertEquals(DiagnosticsUploader.Result.RETRY, result.get(3, TimeUnit.SECONDS))
            assertTrue(System.nanoTime() - started < TimeUnit.SECONDS.toNanos(3))
        } finally {
            pool.shutdownNow()
        }
        assertEquals(1, count("SELECT COUNT(*) FROM receipts"))
        assertEquals(0, count("SELECT COUNT(*) FROM receipts WHERE server_expiry_seconds IS NOT NULL"))
    }

    @Test fun `oversized response stops reading at the bound`() {
        // 4097 bytes arrive at once; the rest trickles in. A bounded read returns immediately.
        server.enqueue(MockResponse.Builder().body("x".repeat(20_000)).throttleBody(4097, 3, TimeUnit.SECONDS).build())
        val started = System.nanoTime()
        assertEquals(DiagnosticsUploader.Result.RETRY, uploader(deadlineMs = 20_000).sendNextReport())
        assertTrue(System.nanoTime() - started < TimeUnit.SECONDS.toNanos(2))
    }

    @Test fun `no token means no claim and no budget spent`() {
        token = null
        assertEquals(DiagnosticsUploader.Result.NO_TOKEN, uploader().sendNextReport())
        assertEquals(0, server.requestCount)
        assertEquals(0, spent())
    }

    // Only transmitted receipts reach the server; never-sent ones are deleted locally.
    private fun markTransmitted() = db.writableDatabase.execSQL("UPDATE receipts SET last_claim='transmitted'")

    @Test fun `deletion works while off signed out and without a token`() {
        markTransmitted()
        controller.setSharing(false)
        controller.revokeForSignOut()
        controller.deleteSent()
        token = null
        respond(200, """{"schemaVersion":1,"status":"processed"}""")
        assertEquals(DiagnosticsUploader.Result.ACKNOWLEDGED, uploader().sendDeletions())
        val request = server.takeRequest()
        assertEquals(DiagnosticsUploader.DELETE_PATH, request.url.encodedPath)
        assertNull(request.headers["X-Firebase-AppCheck"])
        assertEquals(1, org.json.JSONObject(request.body!!.utf8()).getJSONArray("reports").length())
        assertTrue(tokenCalls.isEmpty())
        assertEquals(0, count("SELECT COUNT(*) FROM receipts"))
        assertEquals(DiagnosticsUploader.Result.NOTHING, uploader().sendDeletions())
    }

    @Test fun `unverified or failed deletion keeps receipts for retry`() {
        markTransmitted()
        controller.deleteSent()
        for (body in listOf("""{"schemaVersion":1,"status":"processed","x":1}""", "", """{"schemaVersion":1,"error":"unavailable"}""")) {
            respond(if (body.contains("error")) 503 else 200, body)
            assertEquals(DiagnosticsUploader.Result.RETRY, uploader().sendDeletions())
            assertEquals(1, count("SELECT COUNT(*) FROM receipts WHERE delete_requested=1"))
        }
    }

    @Test fun `nothing queued for deletion sends nothing`() {
        assertEquals(DiagnosticsUploader.Result.NOTHING, uploader().sendDeletions())
        assertEquals(0, server.requestCount)
    }

    @Test fun `nothing claimable never asks for an App Check token`() {
        controller.setSharing(false)
        assertEquals(DiagnosticsUploader.Result.NOTHING, uploader().sendNextReport())
        controller.setSharing(true) // eligible again, but the outbox is empty
        assertEquals(DiagnosticsUploader.Result.NOTHING, uploader().sendNextReport())
        assertTrue(tokenCalls.isEmpty())
        assertEquals(0, server.requestCount)
        assertEquals(0, spent())
    }

    @Test fun `per call timeout is bounded by the claim deadline`() {
        server.enqueue(MockResponse.Builder().headersDelay(5, TimeUnit.SECONDS).body(ack(reportId())).build())
        val started = System.nanoTime()
        // The claim ends 30 s after clock.elapsed(); only 300 ms of it remain when the call starts.
        val late = uploader(deadlineMs = 20_000, elapsedNow = clock.elapsed() + 29_700)
        assertEquals(DiagnosticsUploader.Result.RETRY, late.sendNextReport())
        assertTrue(System.nanoTime() - started < TimeUnit.SECONDS.toNanos(3))
    }

    @Test fun `report ack string form never exposes the report id`() {
        val id = reportId()
        val parsed = requireNotNull(DiagnosticsResponse.reportAck(ack(id).toByteArray(), id))
        assertFalse(parsed.toString().contains(id))
    }

    @Test fun `exhausted daily budget sends nothing`() {
        repeat(8) {
            controller.completeClaim(requireNotNull(controller.claimNextReport()), DiagnosticsController.ClaimResult.RETRY)
        }
        assertEquals(DiagnosticsUploader.Result.NOTHING, uploader().sendNextReport())
        assertEquals(0, server.requestCount)
    }
}
