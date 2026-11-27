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

    @Before fun setup() {
        File(context.noBackupFilesDir, "diagnostics-v1.db").delete()
        db = DiagnosticsDatabase(context)
        controller = DiagnosticsController(db, origin, Executor { it.run() })
        server.start()
    }

    @After fun cleanup() {
        server.close()
        db.close()
    }

    @Test fun `a failing freeze cannot block queued deletions`() {
        db.writableDatabase.execSQL(
            "INSERT INTO receipts(report_id, capability, retain_until, last_claim) VALUES (?,?,?,?)",
            arrayOf<Any>("00000000-0000-4000-8000-000000000001", ByteArray(32), Long.MAX_VALUE, "transmitted"),
        )
        controller.deleteSent()
        server.enqueue(MockResponse.Builder().code(200).body("""{"schemaVersion":1,"status":"processed"}""").build())
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            chain.proceed(chain.request().newBuilder().url(server.url(chain.request().url.encodedPath)).build())
        }.build()
        val uploader = DiagnosticsUploader(controller, { null }, client)
        try {
            DiagnosticsWorker.run(controller, uploader, { error("header unavailable") }) { false }
        } catch (_: IllegalStateException) {
            // doWork contains this; deletions must already have been sent.
        }
        assertEquals(1, server.requestCount)
        assertEquals(0, db.readableDatabase.rawQuery("SELECT COUNT(*) FROM receipts", null).use { it.moveToFirst(); it.getInt(0) })
    }

    @Test fun `a failing freeze cannot block already frozen reports`() {
        val unknown = DiagnosticsReport.Availability.UNKNOWN
        val header = DiagnosticsController.ReportHeader(39, 1, DiagnosticsReport.Manufacturer.GOOGLE, 34,
            DiagnosticsReport.Capabilities(unknown, unknown, DiagnosticsReport.LocationPermission.UNKNOWN,
                unknown, unknown, unknown, unknown, unknown))
        controller = DiagnosticsController(db, origin, Executor { it.run() }, headerSource = { header })
        controller.configure(1, origin, DiagnosticsController.DisclosureAction.CONTINUE_WITH)
        controller.reportIssue(DiagnosticsReport.FeedbackLabel.MISSED, null, true)
        val id = db.readableDatabase.rawQuery("SELECT report_id FROM outbox", null).use { it.moveToFirst(); it.getString(0) }
        server.enqueue(MockResponse.Builder().code(200)
            .body("""{"schemaVersion":1,"reportId":"$id","status":"accepted","expiresAtEpochSeconds":2000000000}""").build())
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            chain.proceed(chain.request().newBuilder().url(server.url(chain.request().url.encodedPath)).build())
        }.build()
        val uploader = DiagnosticsUploader(controller, { "synthetic-app-check" }, client)
        DiagnosticsWorker.run(controller, uploader, { error("freeze keeps failing") }) { false }
        assertEquals(1, server.requestCount)
        assertEquals(0, db.readableDatabase.rawQuery("SELECT COUNT(*) FROM outbox", null).use { it.moveToFirst(); it.getInt(0) })
    }
}
