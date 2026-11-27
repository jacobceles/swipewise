package com.appsoflife.swipewise

import android.content.Context
import android.database.sqlite.SQLiteFullException
import java.io.File
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DiagnosticsStorageBoundsTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val file: File get() = File(context.noBackupFilesDir, "diagnostics-v1.db")
    private lateinit var database: DiagnosticsDatabase
    private lateinit var controller: DiagnosticsController
    private var reject = false
    private val writer = Executor { if (reject) throw RejectedExecutionException() else it.run() }
    private val origin = "https://diagnostics.example"
    private val unknown = DiagnosticsReport.Availability.UNKNOWN
    private val caps = DiagnosticsReport.Capabilities(
        unknown, unknown, DiagnosticsReport.LocationPermission.UNKNOWN, unknown, unknown, unknown, unknown, unknown,
    )
    private val header = DiagnosticsController.ReportHeader(39, 1, DiagnosticsReport.Manufacturer.UNKNOWN, 34, caps)
    private val start = DiagnosticsController.AttemptStart(
        DiagnosticsReport.Context.BASELINE, 30, DiagnosticsReport.VerificationMode.BALANCED,
        DiagnosticsReport.EntryQuality.UNKNOWN, caps,
    )
    private fun enable() = controller.configure(1, origin, DiagnosticsController.DisclosureAction.CONTINUE_WITH)
    private fun health() = controller.observeHealth(
        DiagnosticsController.Discovery.UNKNOWN, DiagnosticsController.Registration.UNKNOWN,
        DiagnosticsController.Cache.UNKNOWN, false,
    )
    private fun count(table: String) = database.readableDatabase.rawQuery("SELECT COUNT(*) FROM $table", null).use {
        it.moveToFirst(); it.getInt(0)
    }

    @Before fun setup() {
        file.delete()
        database = DiagnosticsDatabase(context)
        controller = DiagnosticsController(database, origin, writer) { header }
    }

    @After fun cleanup() { database.close() }

    @Test fun `rejected work saturates bounded counters and appears in frozen health`() {
        enable()
        reject = true
        repeat(65_540) { controller.beginAttempt(it.toLong(), start) }
        controller.observeAttemptEvent(42, DiagnosticsReport.Event(DiagnosticsReport.Stage.ENTER, 0))
        health()
        reject = false
        health()
        val batch = controller.selectAttemptBatch()
        assertEquals(65535, batch.observedAttempts)
        assertEquals(65535, batch.droppedAttempts)
        assertEquals(1, batch.droppedEvents)
        assertTrue(batch.incomplete)
        val id = requireNotNull(controller.freezePendingReport(header))
        val report = JSONObject(String(requireNotNull(controller.pendingReportBytes(id)), Charsets.UTF_8))
        val summary = report.getJSONObject("content").getJSONObject("health")
        assertEquals(65535, summary.getInt("droppedAttempts"))
        assertEquals(1, summary.getInt("droppedEvents"))
        assertTrue(summary.getBoolean("incomplete"))
    }

    @Test fun `revocation discards old generation queue drops`() {
        enable()
        reject = true
        controller.observeAttemptEvent(4, DiagnosticsReport.Event(DiagnosticsReport.Stage.ENTER, 0))
        controller.beginAttempt(4, start)
        reject = false
        controller.setSharing(false)
        controller.setSharing(true)
        health()
        var batch = controller.selectAttemptBatch()
        assertEquals(0, batch.droppedAttempts)
        assertEquals(0, batch.droppedEvents)
        assertFalse(batch.incomplete)
        reject = true
        health()
        reject = false
        controller.revokeForSignOut()
        enable()
        health()
        batch = controller.selectAttemptBatch()
        assertFalse(batch.incomplete)
    }

    @Test fun `freeze flushes queue drops without a later observer commit`() {
        enable()
        reject = true
        controller.beginAttempt(1, start)
        health()
        reject = false
        val id = requireNotNull(controller.freezePendingReport(header))
        val health = JSONObject(String(requireNotNull(controller.pendingReportBytes(id)), Charsets.UTF_8))
            .getJSONObject("content").getJSONObject("health")
        assertTrue(health.getBoolean("incomplete"))
        assertEquals(1, health.getInt("observedAttempts"))
        assertEquals(1, health.getInt("droppedAttempts"))
    }

    @Test fun `rejected event marks retained finished attempt incomplete`() {
        enable()
        controller.beginAttempt(55, start)
        reject = true
        controller.observeAttemptEvent(55, DiagnosticsReport.Event(DiagnosticsReport.Stage.ENTER, 0))
        reject = false
        controller.finishAttempt(55, DiagnosticsReport.Outcome.VERIFIED, DiagnosticsReport.Notification.NOT_ATTEMPTED)
        val id = requireNotNull(controller.freezePendingReport(header))
        val content = JSONObject(String(requireNotNull(controller.pendingReportBytes(id)), Charsets.UTF_8)).getJSONObject("content")
        assertTrue(content.getJSONObject("health").getBoolean("incomplete"))
        assertTrue(content.getJSONArray("attempts").getJSONObject(0).getBoolean("incomplete"))
    }

    @Test fun `rejected event before queued begin still marks its attempt incomplete`() {
        val pending = mutableListOf<Runnable>()
        val delayed = Executor { if (reject) throw RejectedExecutionException() else pending.add(it) }
        controller = DiagnosticsController(database, origin, delayed) { header }
        enable()
        controller.beginAttempt(55, start)
        reject = true
        controller.observeAttemptEvent(55, DiagnosticsReport.Event(DiagnosticsReport.Stage.ENTER, 0))
        reject = false
        pending.removeAt(0).run()
        controller.finishAttempt(55, DiagnosticsReport.Outcome.VERIFIED, DiagnosticsReport.Notification.NOT_ATTEMPTED)
        pending.removeAt(0).run()
        val id = requireNotNull(controller.freezePendingReport(header))
        val content = JSONObject(String(requireNotNull(controller.pendingReportBytes(id)), Charsets.UTF_8)).getJSONObject("content")
        assertTrue(content.getJSONArray("attempts").getJSONObject(0).getBoolean("incomplete"))
    }

    @Test fun `rejected finish remains live until operational deadline then freezes incomplete`() {
        val clock = object : DiagnosticsController.ClaimClock {
            var nowElapsed = 100_000L
            override fun wall() = System.currentTimeMillis()
            override fun elapsed() = nowElapsed
            override fun boot() = 1
            override fun process() = "test-process"
            override fun processStartElapsed() = 0L
        }
        controller = DiagnosticsController(database, origin, writer, clock) { header }
        enable()
        controller.beginAttempt(55, start.copy(deadlineElapsedMillis = clock.nowElapsed + 1000))
        reject = true
        controller.finishAttempt(55, DiagnosticsReport.Outcome.VERIFIED, DiagnosticsReport.Notification.NOT_ATTEMPTED)
        reject = false
        assertNotNull(controller.freezePendingReport(header)) // A drop-only summary, not the live attempt.
        assertEquals(1, count("attempts"))
        clock.nowElapsed += 1001
        val id = requireNotNull(controller.freezePendingReport(header))
        val content = JSONObject(String(requireNotNull(controller.pendingReportBytes(id)), Charsets.UTF_8)).getJSONObject("content")
        assertTrue(content.getJSONArray("attempts").getJSONObject(0).getBoolean("incomplete"))
    }

    @Test fun `multibatch totals count selected attempts and a dropped attempt exactly once`() {
        enable()
        repeat(33) {
            controller.beginAttempt(it.toLong(), start)
            controller.finishAttempt(it.toLong(), DiagnosticsReport.Outcome.VERIFIED, DiagnosticsReport.Notification.NOT_ATTEMPTED)
        }
        reject = true
        controller.beginAttempt(999, start)
        reject = false
        val first = requireNotNull(controller.freezePendingReport(header))
        val firstContent = JSONObject(String(requireNotNull(controller.pendingReportBytes(first)), Charsets.UTF_8)).getJSONObject("content")
        val second = requireNotNull(controller.freezePendingReport(header))
        val secondContent = JSONObject(String(requireNotNull(controller.pendingReportBytes(second)), Charsets.UTF_8)).getJSONObject("content")
        assertEquals(32, firstContent.getJSONArray("attempts").length())
        assertEquals(1, firstContent.getJSONObject("health").getInt("droppedAttempts"))
        assertEquals(33, firstContent.getJSONObject("health").getInt("observedAttempts"))
        assertEquals(1, secondContent.getJSONArray("attempts").length())
        assertEquals(0, secondContent.getJSONObject("health").getInt("droppedAttempts"))
        assertEquals(1, secondContent.getJSONObject("health").getInt("observedAttempts"))
    }

    @Test fun `delete journal and bounded database remain bounded through churn and full disk`() {
        enable()
        val db = database.writableDatabase
        db.rawQuery("PRAGMA journal_mode", null).use { it.moveToFirst(); assertEquals("delete", it.getString(0)) }
        assertTrue(db.maximumSize <= DiagnosticsDatabase.MAX_DATABASE_BYTES)
        repeat(40) { n ->
            controller.reportIssue(DiagnosticsReport.FeedbackLabel.MISSED, null, false)
            controller.setSharing(false)
            controller.setSharing(true)
            assertTrue("database at $n", file.length() <= DiagnosticsDatabase.MAX_DATABASE_BYTES)
            assertFalse(File("${file.path}-wal").exists())
            assertFalse(File("${file.path}-shm").exists())
            assertFalse(File("${file.path}-journal").exists())
        }
        assertEquals(40, count("receipts"))
        db.execSQL("UPDATE receipts SET last_claim='transmitted'") // never-sent receipts are deleted locally
        db.execSQL("CREATE TABLE test_padding (data BLOB)")
        while (file.length() < 3L * 1024 * 1024) {
            db.execSQL("INSERT INTO test_padding VALUES (zeroblob(262144))")
        }
        assertThrows(IllegalStateException::class.java) {
            controller.reportIssue(DiagnosticsReport.FeedbackLabel.MISSED, null, false)
        }
        assertEquals(0, count("outbox"))
        assertEquals("queued", controller.deleteSent().deletionStatus)
        assertEquals(40, count("receipts"))
        var full = false
        repeat(32) {
            if (!full) {
                try { db.execSQL("INSERT INTO test_padding VALUES (zeroblob(262144))") }
                catch (_: SQLiteFullException) { full = true }
            }
        }
        assertTrue("real SQLite page limit must stop growth", full)
        assertTrue(file.length() <= DiagnosticsDatabase.MAX_DATABASE_BYTES)
        assertEquals(40, count("receipts"))
        val journal = File("${file.path}-journal")
        db.beginTransaction()
        try {
            db.execSQL("UPDATE test_padding SET data=randomblob(262144)")
            assertTrue("rollback journal must exist during a write", journal.exists())
            assertTrue("rollback journal bound", journal.length() <= 5L * 1024 * 1024)
        } finally {
            db.endTransaction()
        }
        assertFalse(journal.exists())
        // A failing observer must not throw into the arrival path or delete receipts.
        health()
        assertEquals(40, count("receipts"))
        assertFalse(File("${file.path}-wal").exists())
    }

    @Test fun `old pending content prunes without touching receipts`() {
        enable()
        controller.beginAttempt(1, start)
        controller.finishAttempt(1, DiagnosticsReport.Outcome.VERIFIED, DiagnosticsReport.Notification.NOT_ATTEMPTED)
        health()
        val id = requireNotNull(controller.freezePendingReport(header))
        controller.beginAttempt(2, start)
        health()
        val db = database.writableDatabase
        // Relative to now, so the test does not age with the calendar.
        val expired = System.currentTimeMillis() - 49L * 60 * 60 * 1000
        db.execSQL("UPDATE attempts SET captured_at=?", arrayOf(expired))
        db.execSQL("UPDATE health_events SET captured_at=?", arrayOf(expired))
        db.execSQL("UPDATE outbox SET expires_at=?", arrayOf(System.currentTimeMillis() - 1))
        controller.beginAttempt(3, start)
        health()
        assertNull(controller.pendingReportBytes(id))
        assertEquals(1, count("attempts"))
        assertEquals(1, count("health_events"))
        assertEquals(0, count("outbox"))
        assertEquals(1, count("receipts"))
    }

    @Test fun `logical outbox bytes count toward content admission`() {
        enable()
        val db = database.writableDatabase
        repeat(30) { n ->
            val id = "00000000-0000-4000-8000-%012d".format(n)
            db.insertOrThrow("outbox", null, android.content.ContentValues().apply {
                put("report_id", id); put("generation", 1); put("captured_at", System.currentTimeMillis())
                put("expires_at", System.currentTimeMillis() + 60_000); put("payload", ByteArray(60_000))
            })
            db.insertOrThrow("receipts", null, android.content.ContentValues().apply {
                put("report_id", id); put("capability", ByteArray(32)); put("retain_until", Long.MAX_VALUE)
            })
        }
        assertThrows(IllegalStateException::class.java) {
            controller.reportIssue(DiagnosticsReport.FeedbackLabel.MISSED, null, false)
        }
        assertEquals(30, count("outbox"))
        assertEquals(30, count("receipts"))
        assertTrue(file.length() <= DiagnosticsDatabase.MAX_DATABASE_BYTES)
    }

    @Test fun `corrupt database fails closed without deleting its bytes`() {
        enable()
        controller.reportIssue(DiagnosticsReport.FeedbackLabel.MISSED, null, false)
        database.close()
        val damaged = file.readBytes().also { it[0] = 0 }
        file.writeBytes(damaged)
        // This controller was enabled before corruption: the observer attempts I/O
        // on its executor but must contain the storage failure.
        health()
        assertArrayEquals(damaged, file.readBytes())
        database = DiagnosticsDatabase(context)
        controller = DiagnosticsController(database, origin, writer) { header }
        assertThrows(Exception::class.java) { controller.getState() }
        health()
        assertArrayEquals(damaged, file.readBytes())
    }
}
