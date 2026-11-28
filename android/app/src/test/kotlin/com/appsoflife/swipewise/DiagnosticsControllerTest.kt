package com.appsoflife.swipewise

import android.content.ContentValues
import android.content.Context
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.Executor

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DiagnosticsControllerTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val origin = "https://diagnostics.example"
    private lateinit var database: DiagnosticsDatabase
    private lateinit var controller: DiagnosticsController
    private val queued = mutableListOf<Runnable>()
    // Simulates a full writer queue without running anything.
    private var rejectWrites = false
    private val writer = Executor {
        if (rejectWrites) throw java.util.concurrent.RejectedExecutionException()
        queued.add(it)
    }

    @Before fun setup() {
        File(context.noBackupFilesDir, "diagnostics-v1.db").delete()
        database = DiagnosticsDatabase(context)
        controller = DiagnosticsController(database, origin, writer)
        assertTrue(origin.startsWith("https://"))
    }

    @After fun cleanup() { database.close() }

    private fun configure(action: DiagnosticsController.DisclosureAction, preference: Boolean? = null) =
        controller.configure(1, origin, action, preference)

    private fun count(table: String): Int = database.readableDatabase.rawQuery("SELECT COUNT(*) FROM $table", null).use {
        it.moveToFirst()
        it.getInt(0)
    }

    private fun observe() = controller.observeHealth(
        DiagnosticsController.Discovery.CACHE_ONLY,
        DiagnosticsController.Registration.REGISTERED,
        DiagnosticsController.Cache.HIT,
        false,
    )

    private fun start() = DiagnosticsController.AttemptStart(
        DiagnosticsReport.Context.BASELINE, 30, DiagnosticsReport.VerificationMode.BALANCED,
        DiagnosticsReport.EntryQuality.COMPATIBLE,
        DiagnosticsReport.Capabilities(
            DiagnosticsReport.Availability.UNKNOWN, DiagnosticsReport.Availability.UNKNOWN,
            DiagnosticsReport.LocationPermission.UNKNOWN, DiagnosticsReport.Availability.UNKNOWN,
            DiagnosticsReport.Availability.UNKNOWN, DiagnosticsReport.Availability.UNKNOWN,
            DiagnosticsReport.Availability.UNKNOWN, DiagnosticsReport.Availability.UNKNOWN,
        ),
    )
    private fun drain() { queued.toList().forEach { it.run() }; queued.clear() }
    private fun header() = DiagnosticsController.ReportHeader(
        39, 1, DiagnosticsReport.Manufacturer.GOOGLE, 34, start().capabilities,
    )
    private fun completeAttempt(token: Long) {
        controller.beginAttempt(token, start())
        controller.observeAttemptEvent(token, DiagnosticsReport.Event(DiagnosticsReport.Stage.ENTER, 0))
        controller.finishAttempt(token, DiagnosticsReport.Outcome.VERIFIED, DiagnosticsReport.Notification.NOT_ATTEMPTED)
    }
    private class FakeClaimClock : DiagnosticsController.ClaimClock {
        var now = System.currentTimeMillis()
        var uptime = 1_000_000L
        var bootCount = 1
        override fun wall() = now
        override fun elapsed() = uptime
        override fun boot() = bootCount
        fun advance(ms: Long) { now += ms; uptime += ms }
    }
    private fun claimController(clock: FakeClaimClock): DiagnosticsController {
        controller = DiagnosticsController(database, origin, writer, clock) { header() }
        controller.configure(1, origin, DiagnosticsController.DisclosureAction.CONTINUE_WITH)
        completeAttempt(987654321)
        drain()
        assertNotNull(freeze())
        return controller
    }
    /** Freezes everything pending; returns the newest report, or null when nothing was made. */
    private fun freeze(): String? {
        if (controller.freezePendingReports(header()) == 0) return null
        return database.readableDatabase.rawQuery("SELECT report_id FROM outbox ORDER BY rowid DESC LIMIT 1", null)
            .use { if (it.moveToFirst()) it.getString(0) else null }
    }
    private fun payload(id: String): ByteArray? =
        database.readableDatabase.rawQuery("SELECT payload FROM outbox WHERE report_id=?", arrayOf(id))
            .use { if (it.moveToFirst()) it.getBlob(0) else null }
    private fun frozenContent(id: String) =
        org.json.JSONObject(String(requireNotNull(payload(id)), Charsets.UTF_8)).getJSONObject("content")

    @Test fun `default is on but observation requires configuration and affirmative disclosure`() {
        val initial = controller.getState()
        assertTrue(initial.sharingPreference)
        assertTrue(initial.disclosureRequired)
        assertFalse(initial.effectiveCollection)
        assertEquals("disclosure", initial.blockedReason)
        observe()
        assertTrue(queued.isEmpty())
        assertFalse(configure(DiagnosticsController.DisclosureAction.NONE).effectiveCollection)
        assertTrue(configure(DiagnosticsController.DisclosureAction.CONTINUE_WITH).effectiveCollection)
        observe()
        queued.removeAt(0).run()
        assertEquals(1, count("health_events"))
        val map = controller.getState().toMap()
        assertEquals(
            setOf("sharingPreference", "disclosureRequired", "effectiveCollection", "blockedReason",
                "pendingAttempts", "pendingReports", "deletionReceipts", "deletionStatus",
                "budgetRemaining", "nextAvailableAt", "lastUpload", "reconfirmRequired"),
            map.keys,
        )
        assertEquals(mapOf("state" to "idle", "finishedAt" to null, "failureReason" to null), map["lastUpload"])
        assertEquals(8, map["budgetRemaining"])
        assertTrue(File(context.noBackupFilesDir, "diagnostics-v1.db").exists())
        assertFalse(context.getDatabasePath("diagnostics-v1.db").exists())
    }

    @Test fun `explicit off survives configure and process-style reopen`() {
        configure(DiagnosticsController.DisclosureAction.CONTINUE_WITHOUT)
        assertEquals("off", configure(DiagnosticsController.DisclosureAction.CONTINUE_WITH, true).blockedReason)
        database.close()
        database = DiagnosticsDatabase(context)
        controller = DiagnosticsController(database, origin, writer)
        assertFalse(controller.getState().sharingPreference)
        assertEquals("off", configure(DiagnosticsController.DisclosureAction.NONE, true).blockedReason)
        assertTrue(controller.setSharing(true).effectiveCollection)
    }

    @Test fun `queued observations from revoked generation cannot commit even after reenable`() {
        configure(DiagnosticsController.DisclosureAction.CONTINUE_WITH)
        observe()
        assertEquals(1, queued.size)
        controller.setSharing(false)
        controller.setSharing(true)
        queued.removeAt(0).run()
        assertEquals(0, count("health_events"))
        observe()
        queued.removeAt(0).run()
        assertEquals(1, count("health_events"))
    }

    @Test fun `signout clears content but retains receipts and explicit off`() {
        configure(DiagnosticsController.DisclosureAction.CONTINUE_WITH)
        val db = database.writableDatabase
        db.insertOrThrow("receipts", null, ContentValues().apply {
            put("report_id", "test")
            put("capability", ByteArray(32))
            put("retain_until", Long.MAX_VALUE)
            put("sent", 1)
        })
        observe()
        queued.removeAt(0).run()
        controller.setSharing(false)
        val signedOut = controller.revokeForSignOut()
        assertEquals("off", signedOut.blockedReason)
        assertEquals(0, signedOut.pendingReports)
        assertEquals(1, signedOut.deletionReceipts)
        assertEquals(0, count("health_events"))
        assertEquals(1, count("receipts"))
        database.close()
        database = DiagnosticsDatabase(context)
        controller = DiagnosticsController(database, origin, writer)
        assertEquals(1, controller.getState().deletionReceipts)
        assertFalse(controller.getState().sharingPreference)
        controller.setSharing(true)
        assertEquals("signed_out", controller.getState().blockedReason)
        assertFalse(configure(DiagnosticsController.DisclosureAction.NONE).effectiveCollection)
        assertTrue(configure(DiagnosticsController.DisclosureAction.CONTINUE_WITH).effectiveCollection)
    }

    @Test fun `origin mismatch and disclosure downgrade fail without granting collection`() {
        assertThrows(IllegalArgumentException::class.java) {
            controller.configure(1, "https://attacker.invalid", DiagnosticsController.DisclosureAction.CONTINUE_WITH)
        }
        assertFalse(controller.getState().effectiveCollection)
        controller.configure(2, origin, DiagnosticsController.DisclosureAction.CONTINUE_WITH)
        assertThrows(IllegalArgumentException::class.java) {
            controller.configure(1, origin, DiagnosticsController.DisclosureAction.CONTINUE_WITH)
        }
        assertTrue(controller.getState().effectiveCollection)
    }

    @Test fun `new disclosure version clears content and requires renewed action`() {
        configure(DiagnosticsController.DisclosureAction.CONTINUE_WITH)
        observe()
        queued.removeAt(0).run()
        val state = controller.configure(2, origin, DiagnosticsController.DisclosureAction.NONE)
        assertFalse(state.effectiveCollection)
        assertTrue(state.disclosureRequired)
        assertEquals(0, count("health_events"))
    }

    @Test fun `affirmative disclosure without persisted trusted configuration is ineffective`() {
        configure(DiagnosticsController.DisclosureAction.CONTINUE_WITH)
        database.writableDatabase.execSQL("UPDATE authorization SET origin=NULL WHERE id=1")
        assertEquals("configuration", controller.getState().blockedReason)
        observe()
        assertTrue(queued.isEmpty())
        assertTrue(configure(DiagnosticsController.DisclosureAction.NONE).effectiveCollection)
    }

    @Test fun `observation submitted before cold bootstrap completes is recorded off caller`() {
        configure(DiagnosticsController.DisclosureAction.CONTINUE_WITH)
        database.close()
        database = DiagnosticsDatabase(context)
        controller = DiagnosticsController(database, origin, writer)
        controller.bootstrap()
        observe()
        assertEquals(2, queued.size)
        assertEquals(0, count("health_events")) // the caller did no disk work
        drain()
        assertEquals(1, count("health_events"))
    }

    @Test fun `observation queued before bootstrap is judged by the state it was submitted under`() {
        observe() // not bootstrapped; committed state still requires disclosure
        assertEquals(1, queued.size)
        configure(DiagnosticsController.DisclosureAction.CONTINUE_WITH) // grant lands before the writer runs
        drain()
        assertEquals(0, count("health_events"))
        observe()
        drain()
        assertEquals(1, count("health_events"))
    }

    @Test fun `failed mutation keeps collection derived from committed state`() {
        controller = DiagnosticsController(database, origin, writer) { header() }
        configure(DiagnosticsController.DisclosureAction.CONTINUE_WITH)
        database.writableDatabase.execSQL(
            "CREATE TRIGGER reject_outbox BEFORE INSERT ON outbox BEGIN SELECT RAISE(ABORT, 'test'); END",
        )
        assertThrows(android.database.SQLException::class.java) {
            controller.reportIssue(DiagnosticsReport.FeedbackLabel.MISSED, null, false)
        }
        observe()
        assertEquals(1, queued.size)
        drain()
        assertEquals(1, count("health_events"))
    }

    @Test fun `observations racing non revoking mutations are never silently dropped`() {
        val submitted = mutableListOf<Runnable>()
        controller = DiagnosticsController(database, origin, Executor { synchronized(submitted) { submitted.add(it) } })
        configure(DiagnosticsController.DisclosureAction.CONTINUE_WITH)
        val pool = java.util.concurrent.Executors.newSingleThreadExecutor()
        val running = java.util.concurrent.CountDownLatch(1)
        val stop = java.util.concurrent.atomic.AtomicBoolean(false)
        val calls = 20_000
        try {
            val mutations = pool.submit { while (!stop.get()) { controller.deleteSent(); running.countDown() } }
            assertTrue(running.await(10, java.util.concurrent.TimeUnit.SECONDS))
            repeat(calls) { observe() } // every call overlaps the deleteSent loop
            stop.set(true)
            mutations.get()
        } finally {
            pool.shutdownNow()
        }
        assertEquals(calls, submitted.size)
        submitted.take(3).forEach { it.run() }
        assertEquals(1, count("health_events"))
    }

    @Test fun `attempts cannot capture before disclosure or after revocation`() {
        controller.getState()
        controller.beginAttempt(987654321L, start())
        assertTrue(queued.isEmpty())
        configure(DiagnosticsController.DisclosureAction.CONTINUE_WITH)
        controller.beginAttempt(987654321L, start())
        controller.setSharing(false)
        controller.setSharing(true)
        drain()
        assertEquals(0, count("attempts"))
        controller.setSharing(false)
        controller.beginAttempt(987654321L, start())
        assertTrue(queued.isEmpty())
    }

    @Test fun `attempt projection caps events marks drops and never exposes token`() {
        configure(DiagnosticsController.DisclosureAction.CONTINUE_WITH)
        controller.beginAttempt(987654321L, start())
        repeat(22) {
            controller.observeAttemptEvent(987654321L, DiagnosticsReport.Event(DiagnosticsReport.Stage.ALARM, it))
        }
        controller.finishAttempt(987654321L, DiagnosticsReport.Outcome.SUPPRESSED_MUTED, DiagnosticsReport.Notification.NOT_ATTEMPTED)
        drain()
        database.readableDatabase.rawQuery("SELECT dropped_events FROM attempts", null).use {
            it.moveToFirst()
            assertEquals(2, it.getInt(0))
        }
        val id = requireNotNull(freeze())
        assertFalse(String(requireNotNull(payload(id)), Charsets.UTF_8).contains("987654321"))
        val content = frozenContent(id)
        val health = content.getJSONObject("health")
        assertTrue(health.getBoolean("incomplete"))
        assertEquals(2, health.getInt("droppedEvents"))
        assertEquals(1, health.getInt("observedAttempts"))
        val attempt = content.getJSONArray("attempts").getJSONObject(0)
        assertEquals(20, attempt.getJSONArray("events").length())
        assertTrue(attempt.getBoolean("incomplete"))
        assertEquals("suppressed_muted", attempt.getString("outcome"))
    }

    @Test fun `attempt capacity is uniform and counts dropped attempts`() {
        configure(DiagnosticsController.DisclosureAction.CONTINUE_WITH)
        repeat(129) { controller.beginAttempt(it.toLong(), start()) }
        drain()
        assertEquals(128, count("attempts"))
        database.readableDatabase.rawQuery("SELECT observed, dropped FROM attempt_counts", null).use {
            it.moveToFirst()
            assertEquals(129, it.getInt(0))
            assertEquals(1, it.getInt(1))
        }
    }

    @Test fun `delete sent queues retained receipts while off in bounded batches`() {
        configure(DiagnosticsController.DisclosureAction.CONTINUE_WITH)
        repeat(33) { n ->
            database.writableDatabase.insertOrThrow("receipts", null, ContentValues().apply {
                put("report_id", "00000000-0000-4000-8000-%012d".format(n))
                put("capability", ByteArray(32) { n.toByte() })
                put("retain_until", Long.MAX_VALUE)
                put("sent", 1) // never-sent receipts are deleted locally
            })
        }
        controller.revokeForSignOut()
        controller.setSharing(false)
        val state = controller.deleteSent()
        assertEquals("off", state.blockedReason)
        assertEquals("queued", state.deletionStatus)
        assertEquals(33, state.deletionReceipts)
        val batch = requireNotNull(controller.nextDeletionBatch())
        val bytes = batch.bytes()
        assertEquals(32, batch.reportIds.size)
        assertTrue(bytes.size <= 8192)
        val body = org.json.JSONObject(String(bytes, Charsets.UTF_8))
        assertEquals(32, body.getJSONArray("reports").length())
        assertEquals(33, count("receipts"))
    }

    @Test fun `receipt insert failure rolls back outbox and consumption`() {
        configure(DiagnosticsController.DisclosureAction.CONTINUE_WITH)
        completeAttempt(1)
        observe()
        drain()
        database.writableDatabase.execSQL(
            "CREATE TRIGGER reject_receipt BEFORE INSERT ON receipts BEGIN SELECT RAISE(ABORT, 'test'); END",
        )
        assertThrows(android.database.SQLException::class.java) { freeze() }
        assertEquals(1, count("attempts"))
        assertEquals(1, count("health_events"))
        assertEquals(0, count("outbox"))
        assertEquals(0, count("receipts"))
        database.writableDatabase.execSQL("DROP TRIGGER reject_receipt")
        assertNotNull(freeze())
    }

    @Test fun `stale stored rows cannot be frozen without current disclosure`() {
        controller.configure(1, origin, DiagnosticsController.DisclosureAction.NONE)
        database.writableDatabase.insertOrThrow("health_events", null, ContentValues().apply {
            put("generation", 1); put("captured_at", System.currentTimeMillis())
            put("discovery", "unknown"); put("registration", "unknown"); put("cache", "unknown")
            put("incomplete", 0)
        })
        assertNull(freeze())
        assertEquals(1, count("health_events"))
        assertEquals(0, count("outbox"))
        assertEquals(0, count("receipts"))
    }

    @Test fun `receipt capacity blocks freeze without evicting capabilities or observations`() {
        configure(DiagnosticsController.DisclosureAction.CONTINUE_WITH)
        completeAttempt(1)
        drain()
        repeat(DiagnosticsDatabase.MAX_RECEIPTS) { n ->
            database.writableDatabase.insertOrThrow("receipts", null, ContentValues().apply {
                put("report_id", "00000000-0000-4000-8000-%012d".format(n))
                put("capability", ByteArray(32) { n.toByte() })
                put("retain_until", Long.MAX_VALUE)
                put("sent", 1)
            })
        }
        assertNull(freeze())
        assertEquals(DiagnosticsDatabase.MAX_RECEIPTS, count("receipts"))
        assertEquals(1, count("attempts"))
        assertEquals(0, count("outbox"))
    }

    @Test fun `claim and budget roll back if receipt marker cannot persist`() {
        val clock = FakeClaimClock()
        claimController(clock)
        database.writableDatabase.execSQL(
            "CREATE TRIGGER reject_claim BEFORE UPDATE OF sent ON receipts BEGIN SELECT RAISE(ABORT, 'test'); END",
        )
        assertThrows(android.database.SQLException::class.java) { controller.claimNextReport() }
        assertEquals(0, count("budget_claims"))
        database.writableDatabase.execSQL("DROP TRIGGER reject_claim")
        assertNotNull(controller.claimNextReport())
    }

    @Test fun `stale same-generation content cannot be claimed after off`() {
        val clock = FakeClaimClock()
        claimController(clock)
        controller.setSharing(false)
        val db = database.writableDatabase
        val generation = db.rawQuery("SELECT generation FROM authorization", null).use { it.moveToFirst(); it.getLong(0) }
        val id = "00000000-0000-4000-8000-000000000099"
        db.insertOrThrow("outbox", null, ContentValues().apply {
            put("report_id", id); put("generation", generation); put("captured_at", clock.now)
            put("expires_at", clock.now + 60_000); put("payload", byteArrayOf(1)); put("batch_id", "stale")
        })
        db.insertOrThrow("receipts", null, ContentValues().apply {
            put("report_id", id); put("capability", ByteArray(32))
            put("retain_until", clock.now + 93L * 24 * 60 * 60 * 1000)
        })
        assertNull(controller.claimNextReport())
        assertEquals(0, count("budget_claims"))
    }

    @Test fun `live unfinished attempt waits for deadline then freezes incomplete after restart`() {
        val clock = FakeClaimClock()
        controller = DiagnosticsController(database, origin, writer, clock)
        configure(DiagnosticsController.DisclosureAction.CONTINUE_WITH)
        controller.beginAttempt(123, start().copy(deadlineElapsedMillis = clock.uptime + 5000))
        drain()
        controller = DiagnosticsController(database, origin, writer, clock)
        controller.getState()
        assertNull(freeze())
        clock.uptime += 5001
        val id = requireNotNull(freeze())
        val content = frozenContent(id)
        assertTrue(content.getJSONObject("health").getBoolean("incomplete"))
        assertTrue(content.getJSONArray("attempts").getJSONObject(0).getBoolean("incomplete"))
        assertEquals("incomplete", content.getJSONArray("attempts").getJSONObject(0).getString("outcome"))
    }

    @Test fun `expired unfinished attempts become counted incomplete drops`() {
        val clock = FakeClaimClock()
        controller = DiagnosticsController(database, origin, writer, clock)
        configure(DiagnosticsController.DisclosureAction.CONTINUE_WITH)
        controller.beginAttempt(123, start())
        drain()
        database.writableDatabase.execSQL("UPDATE attempts SET captured_at=?",
            arrayOf(System.currentTimeMillis() - 49L * 60 * 60 * 1000))
        val id = requireNotNull(freeze())
        val content = frozenContent(id)
        assertEquals(0, content.getJSONArray("attempts").length())
        assertEquals(1, content.getJSONObject("health").getInt("droppedAttempts"))
        assertTrue(content.getJSONObject("health").getBoolean("incomplete"))
    }

    @Test fun `receipts with pending content never prune`() {
        val clock = FakeClaimClock()
        claimController(clock)
        database.writableDatabase.execSQL("UPDATE receipts SET retain_until=?", arrayOf<Any>(clock.now - 1))
        controller.getState()
        assertEquals(1, count("outbox"))
        assertEquals(1, count("receipts"))
    }

    @Test fun `boot change invalidates unfinished attempt without waiting old deadline`() {
        val clock = FakeClaimClock()
        controller = DiagnosticsController(database, origin, writer, clock)
        configure(DiagnosticsController.DisclosureAction.CONTINUE_WITH)
        controller.beginAttempt(42, start().copy(deadlineElapsedMillis = clock.uptime + 600_000))
        drain()
        clock.bootCount++
        clock.uptime = 100
        val id = requireNotNull(freeze())
        val content = frozenContent(id)
        assertTrue(content.getJSONArray("attempts").getJSONObject(0).getBoolean("incomplete"))
    }

    private fun rejectEvent(token: Long) {
        rejectWrites = true
        controller.observeAttemptEvent(token, DiagnosticsReport.Event(DiagnosticsReport.Stage.ENTER, 0))
        rejectWrites = false
    }
    private fun currentGeneration(): Long =
        database.readableDatabase.rawQuery("SELECT generation FROM authorization WHERE id=1", null).use {
            it.moveToFirst(); it.getLong(0)
        }

    @Test fun `freeze between rejected event and its queued begin keeps attempt incomplete`() {
        configure(DiagnosticsController.DisclosureAction.CONTINUE_WITH)
        controller.beginAttempt(7, start()) // queued, not yet run
        rejectEvent(7) // writer queue full
        val dropOnly = frozenContent(requireNotNull(freeze()))
        assertEquals(0, dropOnly.getJSONArray("attempts").length())
        assertEquals(1, dropOnly.getJSONObject("health").getInt("droppedEvents"))
        controller.finishAttempt(7, DiagnosticsReport.Outcome.VERIFIED, DiagnosticsReport.Notification.NOT_ATTEMPTED)
        completeAttempt(8) // begun after the rejection: unaffected
        drain()
        val content = frozenContent(requireNotNull(freeze()))
        val attempts = content.getJSONArray("attempts")
        assertEquals(2, attempts.length())
        assertTrue(attempts.getJSONObject(0).getBoolean("incomplete"))
        assertFalse(attempts.getJSONObject(1).getBoolean("incomplete"))
        assertTrue(content.getJSONObject("health").getBoolean("incomplete"))
    }

    @Test fun `uncertain begin marker is generation scoped across revocation`() {
        configure(DiagnosticsController.DisclosureAction.CONTINUE_WITH)
        controller.beginAttempt(7, start())
        rejectEvent(7)
        controller.setSharing(false)
        controller.setSharing(true)
        controller.beginAttempt(8, start()) // new generation, queued
        rejectEvent(8)
        val dropOnly = frozenContent(requireNotNull(freeze()))
        assertEquals(1, dropOnly.getJSONObject("health").getInt("droppedEvents")) // revoked drop not counted
        controller.finishAttempt(8, DiagnosticsReport.Outcome.VERIFIED, DiagnosticsReport.Notification.NOT_ATTEMPTED)
        completeAttempt(9)
        drain() // revoked begin(7) is discarded
        val content = frozenContent(requireNotNull(freeze()))
        val attempts = content.getJSONArray("attempts")
        assertEquals(2, attempts.length())
        assertTrue(attempts.getJSONObject(0).getBoolean("incomplete"))
        assertFalse(attempts.getJSONObject(1).getBoolean("incomplete"))
        assertEquals(0, content.getJSONObject("health").getInt("droppedEvents"))
        assertEquals(0, count("attempts"))
    }

    @Test fun `fresh rejection after old counter row expired is still reported`() {
        configure(DiagnosticsController.DisclosureAction.CONTINUE_WITH)
        // Relative to now to avoid calendar-dependent tests.
        database.writableDatabase.execSQL(
            "INSERT INTO attempt_counts(generation,captured_at,observed,dropped) VALUES (?,?,1,1)",
            arrayOf<Any>(currentGeneration(), System.currentTimeMillis() - 49L * 60 * 60 * 1000),
        )
        rejectEvent(1)
        val health = frozenContent(requireNotNull(freeze())).getJSONObject("health")
        assertEquals(1, health.getInt("droppedEvents"))
        assertEquals(0, health.getInt("droppedAttempts")) // the expired count is not resurrected
        assertTrue(health.getBoolean("incomplete"))
    }

    @Test fun `recent rejection survives expiry of the older counter row it was added after`() {
        configure(DiagnosticsController.DisclosureAction.CONTINUE_WITH)
        database.writableDatabase.execSQL(
            "INSERT INTO attempt_counts(generation,captured_at,observed,dropped) VALUES (?,?,1,1)",
            arrayOf<Any>(currentGeneration(), System.currentTimeMillis() - 2L * 60 * 60 * 1000),
        )
        rejectEvent(1)
        observe()
        drain() // flushes the rejection into counters
        // Only the older row ages past retention; the recent rejection must not go with it.
        database.writableDatabase.execSQL("UPDATE attempt_counts SET captured_at=? WHERE captured_at<?",
            arrayOf<Any>(System.currentTimeMillis() - 49L * 60 * 60 * 1000, System.currentTimeMillis() - 60L * 60 * 1000))
        val health = frozenContent(requireNotNull(freeze())).getJSONObject("health")
        assertEquals(1, health.getInt("droppedEvents"))
        assertEquals(0, health.getInt("droppedAttempts"))
        assertTrue(health.getBoolean("incomplete"))
    }

    @Test fun `health only drop marks the report but not later attempts incomplete`() {
        configure(DiagnosticsController.DisclosureAction.CONTINUE_WITH)
        rejectWrites = true
        observe()
        rejectWrites = false
        observe() // flushes the health drop into the counters
        completeAttempt(1)
        drain()
        val content = frozenContent(requireNotNull(freeze()))
        assertFalse(content.getJSONArray("attempts").getJSONObject(0).getBoolean("incomplete"))
        assertTrue(content.getJSONObject("health").getBoolean("incomplete")) // dropped content is still reported
    }

    @Test fun `delete sent removes never transmitted receipts locally`() {
        val clock = FakeClaimClock()
        claimController(clock)
        val sent = requireNotNull(controller.claimNextReport())
        completeAttempt(2)
        drain()
        assertNotNull(freeze())
        val state = controller.deleteSent()
        assertEquals(0, count("outbox"))
        assertEquals(1, state.deletionReceipts)
        assertEquals(listOf(sent.reportId), requireNotNull(controller.nextDeletionBatch()).reportIds)
    }

    @Test fun `drop counters are stamped with the injected clock`() {
        val clock = FakeClaimClock().apply { now -= 5_000 }
        controller = DiagnosticsController(database, origin, writer, clock)
        configure(DiagnosticsController.DisclosureAction.CONTINUE_WITH)
        rejectEvent(1)
        observe()
        drain()
        database.readableDatabase.rawQuery("SELECT captured_at FROM attempt_counts", null).use {
            assertTrue(it.moveToFirst())
            assertEquals(clock.now, it.getLong(0))
        }
    }
    @Test fun `health keeps only the latest summary but folds earlier incompleteness`() {
        configure(DiagnosticsController.DisclosureAction.CONTINUE_WITH)
        controller.observeHealth(DiagnosticsController.Discovery.AVAILABLE, DiagnosticsController.Registration.PARTIAL,
            DiagnosticsController.Cache.MISS, true)
        repeat(501) { observe() }
        drain()
        assertEquals(1, count("health_events"))
        database.readableDatabase.rawQuery("SELECT discovery, incomplete FROM health_events", null).use {
            it.moveToFirst()
            assertEquals("cache_only", it.getString(0))
            assertEquals(1, it.getInt(1))
        }
    }

    @Test fun `legacy inspection rows stay capped at 500 and never make a report alone`() {
        configure(DiagnosticsController.DisclosureAction.CONTINUE_WITH)
        repeat(501) { controller.observeLegacy(ArrivalDiagnostics.Event.BOOT) }
        drain()
        assertEquals(500, count("health_events"))
        assertNull(freeze())
    }

    @Test fun `one freeze packages every pending attempt in order with minute offsets`() {
        val clock = FakeClaimClock()
        controller = DiagnosticsController(database, origin, writer, clock) { header() }
        configure(DiagnosticsController.DisclosureAction.CONTINUE_WITH)
        repeat(100) {
            completeAttempt(it.toLong())
            drain()
            clock.advance(61_000)
        }
        assertEquals(100, controller.getState().pendingAttempts)
        assertEquals(1, controller.freezePendingReports(header()))
        assertEquals(1, count("outbox"))
        assertEquals(0, count("attempts"))
        val content = frozenContent(requireNotNull(freeze() ?: database.readableDatabase
            .rawQuery("SELECT report_id FROM outbox", null).use { it.moveToFirst(); it.getString(0) }))
        val attempts = content.getJSONArray("attempts")
        assertEquals(100, attempts.length())
        assertEquals(100, content.getJSONObject("health").getInt("observedAttempts"))
        assertFalse(content.getJSONObject("health").getBoolean("incomplete"))
        val offsets = (0 until 100).map { attempts.getJSONObject(it).getInt("startedOffsetSeconds") }
        assertTrue(offsets.all { it % 60 == 0 })
        assertEquals(offsets.sortedDescending(), offsets) // oldest first
        // Attempt i started (100 - i) × 61 s before capture.
        assertEquals(60, offsets.last())
        assertEquals(6060, offsets.first())
        val state = controller.getState()
        assertEquals(100, state.pendingAttempts) // packaged but not yet sent
        assertEquals(1, state.pendingReports)
    }

    @Test fun `only a report over 128 KiB is split and nothing is lost`() {
        configure(DiagnosticsController.DisclosureAction.CONTINUE_WITH)
        repeat(30) { token ->
            controller.beginAttempt(token.toLong(), start())
            repeat(20) { elapsed ->
                controller.observeAttemptEvent(token.toLong(), DiagnosticsReport.Event(
                    DiagnosticsReport.Stage.ACQUISITION_RESULT, elapsed,
                    check = DiagnosticsReport.Check.RECHECK, scheduledDelayMs = 30_000, acquisitionMs = 8_000,
                    fixAge = DiagnosticsReport.FixAge.S15_60, fixAccuracy = DiagnosticsReport.FixAccuracy.M0_25,
                    acquisitionCompletion = DiagnosticsReport.AcquisitionCompletion.ACTIVE_UPDATE,
                    outcome = DiagnosticsReport.Outcome.VERIFIED, capabilities = start().capabilities,
                ))
            }
            controller.finishAttempt(token.toLong(), DiagnosticsReport.Outcome.VERIFIED, DiagnosticsReport.Notification.NOT_ATTEMPTED)
            drain()
        }
        assertEquals(30, count("attempts")) // about 11 KB each
        assertEquals(3, controller.freezePendingReports(header()))
        assertEquals(0, count("attempts"))
        val ids = database.readableDatabase.rawQuery("SELECT report_id FROM outbox ORDER BY rowid", null)
            .use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }
        assertEquals(3, ids.size)
        val first = frozenContent(ids[0])
        assertTrue(requireNotNull(payload(ids[0])).size in 110_000..131_072)
        ids.forEach { assertTrue(requireNotNull(payload(it)).size <= 131_072) }
        assertTrue(first.getJSONObject("health").getBoolean("incomplete")) // the rest follows
        assertEquals(30, ids.sumOf { frozenContent(it).getJSONArray("attempts").length() })
    }

    @Test fun `freeze atomically consumes observations and retains immutable receipt`() {
        controller = DiagnosticsController(database, origin, writer) { header() }
        controller.beginAttempt(987654321L, start())
        assertNull(freeze())
        configure(DiagnosticsController.DisclosureAction.CONTINUE_WITH)
        completeAttempt(987654321L)
        observe()
        drain()
        val before = System.currentTimeMillis()
        val reportId = requireNotNull(freeze())
        val report = org.json.JSONObject(String(requireNotNull(payload(reportId)), Charsets.UTF_8))
        assertEquals(2, report.getInt("schemaVersion"))
        assertEquals(reportId, report.getString("reportId"))
        assertEquals(1, report.getJSONObject("content").getJSONArray("attempts").length())
        assertEquals(0, count("attempts"))
        assertEquals(0, count("health_events"))
        assertEquals(1, count("receipts"))
        database.readableDatabase.rawQuery("SELECT capability, retain_until, sent FROM receipts WHERE report_id=?", arrayOf(reportId)).use {
            assertTrue(it.moveToFirst())
            assertEquals(32, it.getBlob(0).size)
            val encoded = android.util.Base64.encodeToString(it.getBlob(0),
                android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING or android.util.Base64.NO_WRAP)
            assertEquals(report.getString("deletionCapability"), encoded)
            assertTrue(it.getLong(1) >= before + 92L * 24 * 60 * 60 * 1000 + 60 * 60 * 1000)
            assertEquals(0, it.getInt(2))
        }
        assertNull(freeze())
        completeAttempt(42)
        drain()
        val second = requireNotNull(freeze())
        assertNotEquals(reportId, second)
        assertEquals(2, count("receipts"))
    }

    @Test fun `opting out deletes never sent receipts but keeps possibly sent ones`() {
        val clock = FakeClaimClock()
        claimController(clock)
        val sent = requireNotNull(controller.claimNextReport())
        completeAttempt(2)
        drain()
        assertNotNull(freeze())
        assertEquals(2, count("receipts"))
        controller.setSharing(false)
        assertEquals(0, count("outbox"))
        database.readableDatabase.rawQuery("SELECT report_id FROM receipts", null).use {
            assertTrue(it.moveToFirst())
            assertEquals(sent.reportId, it.getString(0))
            assertFalse(it.moveToNext())
        }
    }

    @Test fun `turning sharing back on keeps a problem report queued while off`() {
        controller = DiagnosticsController(database, origin, writer) { header() }
        configure(DiagnosticsController.DisclosureAction.CONTINUE_WITH)
        controller.setSharing(false)
        controller.reportIssue(DiagnosticsReport.FeedbackLabel.MISSED, null, true)
        assertEquals(1, count("outbox"))
        val state = controller.setSharing(true)
        assertTrue(state.effectiveCollection)
        assertEquals(1, state.pendingReports)
        assertEquals(1, count("receipts"))
        assertEquals(DiagnosticsController.Sendable.READY, controller.sendable())
        assertNotNull(controller.claimNextReport())
    }

    @Test fun `expired pending bytes are pruned with their never sent receipt`() {
        configure(DiagnosticsController.DisclosureAction.CONTINUE_WITH)
        controller = DiagnosticsController(database, origin, writer) { header() }
        completeAttempt(1)
        drain()
        val id = requireNotNull(freeze())
        database.writableDatabase.execSQL("UPDATE outbox SET expires_at=? WHERE report_id=?",
            arrayOf<Any>(System.currentTimeMillis() - 1, id))
        controller.getState()
        assertNull(payload(id))
        assertEquals(0, count("outbox"))
        assertEquals(0, count("receipts"))
    }

    @Test fun `claim marks the receipt sent and spends one budget unit per distinct report`() {
        val clock = FakeClaimClock()
        claimController(clock)
        val claim = requireNotNull(controller.claimNextReport())
        val bytes = claim.bytes()
        bytes[0] = 0
        assertNotEquals(0, claim.bytes()[0].toInt())
        database.readableDatabase.rawQuery("SELECT sent FROM receipts WHERE report_id=?", arrayOf(claim.reportId)).use {
            assertTrue(it.moveToFirst())
            assertEquals(1, it.getInt(0))
        }
        // Retries of the same report (lost response, 401 refresh, next run) are free.
        repeat(20) { assertEquals(claim.reportId, requireNotNull(controller.claimNextReport()).reportId) }
        assertEquals(1, count("budget_claims"))
        assertEquals(7, controller.getState().budgetRemaining)
    }

    /** One upload: report, send and acknowledge everything pending. */
    @Test fun `budget does not depend on boot or uptime so daily reboots cannot lock it`() {
        val clock = FakeClaimClock()
        controller = DiagnosticsController(database, origin, writer, clock) { header() }
        configure(DiagnosticsController.DisclosureAction.CONTINUE_WITH)
        repeat(8) {
            controller.reportIssue(DiagnosticsReport.FeedbackLabel.MISSED, null, false)
            controller.dropClaim(requireNotNull(controller.claimNextReport()))
        }
        controller.reportIssue(DiagnosticsReport.FeedbackLabel.MISSED, null, false)
        assertNull(controller.claimNextReport())
        // Reboot every few hours: uptime never reaches 24 h, the boot count keeps changing.
        repeat(6) {
            clock.now += 4L * 60 * 60 * 1000 + 1
            clock.uptime = 1_000
            clock.bootCount++
        }
        assertNotNull(controller.claimNextReport())
        clock.bootCount = -1
        assertNotNull(controller.claimNextReport())
    }

    @Test fun `a clock set backwards cannot block sending and a bogus future claim is pruned`() {
        val clock = FakeClaimClock()
        controller = DiagnosticsController(database, origin, writer, clock) { header() }
        configure(DiagnosticsController.DisclosureAction.CONTINUE_WITH)
        repeat(2) { controller.reportIssue(DiagnosticsReport.FeedbackLabel.MISSED, null, false) }
        database.writableDatabase.execSQL("INSERT INTO budget_claims VALUES ('future', ?)", arrayOf<Any>(clock.now + 30L * 24 * 60 * 60 * 1000))
        database.writableDatabase.execSQL("INSERT INTO budget_claims VALUES ('skew', ?)", arrayOf<Any>(clock.now + 30 * 60 * 1000))
        assertEquals(7, controller.getState().budgetRemaining) // within 1 h ahead still counts
        assertNotNull(controller.claimNextReport())
        database.readableDatabase.rawQuery("SELECT batch_id FROM budget_claims ORDER BY batch_id", null).use {
            val ids = buildList { while (it.moveToNext()) add(it.getString(0)) }
            assertFalse("future" in ids)
            assertTrue("skew" in ids)
        }
    }
    @Test fun `missing receipt blocks claim and terminal drop retains capability`() {
        val clock = FakeClaimClock()
        claimController(clock)
        database.writableDatabase.delete("receipts", null, null)
        assertNull(controller.claimNextReport())
        database.writableDatabase.delete("outbox", null, null)
        completeAttempt(2)
        drain()
        assertNotNull(freeze())
        val claim = requireNotNull(controller.claimNextReport())
        controller.dropClaim(claim)
        assertEquals(0, count("outbox"))
        assertEquals(1, count("receipts"))
    }

    @Test fun `off blocks later claims and an in flight ack still extends the receipt`() {
        val clock = FakeClaimClock()
        claimController(clock)
        val claim = requireNotNull(controller.claimNextReport())
        assertTrue(controller.attachClaimCall(claim) {})
        controller.detachClaimCall(claim)
        controller.setSharing(false)
        assertNull(controller.claimNextReport())
        assertFalse(controller.attachClaimCall(claim) {})
        assertFalse(controller.acknowledgeClaim(claim, "wrong", 2_000_000_000))
        assertTrue(controller.acknowledgeClaim(claim, claim.reportId, 2_000_000_000))
        database.readableDatabase.rawQuery("SELECT retain_until FROM receipts", null).use {
            assertTrue(it.moveToFirst())
            assertTrue(it.getLong(0) >= 2_000_000_000L * 1000 + 60 * 60 * 1000)
        }
    }

    @Test fun `content expiry stops a claim from starting`() {
        val clock = FakeClaimClock()
        claimController(clock)
        database.writableDatabase.execSQL("UPDATE outbox SET expires_at=?", arrayOf(clock.now + 1000))
        val claim = requireNotNull(controller.claimNextReport())
        assertTrue(controller.attachClaimCall(claim) {})
        clock.advance(1000)
        assertFalse(controller.attachClaimCall(claim) {})
        assertNull(controller.claimNextReport())
        assertEquals(1, count("receipts")) // sent: possibly on the server
    }

    @Test fun `receipts expire by wall clock only once nothing is pending`() {
        val clock = FakeClaimClock()
        claimController(clock)
        val claim = requireNotNull(controller.claimNextReport())
        assertTrue(controller.acknowledgeClaim(claim, claim.reportId, clock.now / 1000 + 60))
        val horizon = 92L * 24 * 60 * 60 * 1000 + 60 * 60 * 1000 + 60_000
        clock.now += horizon - 1
        controller.getState()
        assertEquals(1, count("receipts"))
        clock.now += 2
        clock.bootCount = -1 // no boot dependency
        controller.getState()
        assertEquals(0, count("receipts"))
    }

    @Test fun `upload outcome is persisted with the injected clock and sending is live only`() {
        val clock = FakeClaimClock()
        controller = DiagnosticsController(database, origin, writer, clock)
        controller.setSending(true)
        assertEquals("sending", controller.getState().lastUpload.state)
        controller.setSending(false)
        controller.recordUpload(DiagnosticsController.FailureReason.OFFLINE)
        controller = DiagnosticsController(database, origin, writer, clock)
        assertEquals(DiagnosticsController.LastUpload("failed", clock.now, DiagnosticsController.FailureReason.OFFLINE),
            controller.getState().lastUpload)
        clock.advance(5)
        controller.recordUpload(null)
        assertEquals(mapOf("state" to "sent", "finishedAt" to clock.now, "failureReason" to null),
            controller.getState().toMap()["lastUpload"])
    }
    /** One upload: report, send and acknowledge everything pending. */
    private fun upload() {
        while (true) {
            val claim = controller.claimNextReport() ?: return
            assertTrue(controller.acknowledgeClaim(claim, claim.reportId, 2_000_000_000))
        }
    }
    private fun heavyAttempts(n: Int, from: Int = 0) = repeat(n) { i ->
        val token = (from + i).toLong()
        controller.beginAttempt(token, start())
        repeat(20) { elapsed ->
            controller.observeAttemptEvent(token, DiagnosticsReport.Event(
                DiagnosticsReport.Stage.ACQUISITION_RESULT, elapsed, check = DiagnosticsReport.Check.RECHECK,
                scheduledDelayMs = 30_000, acquisitionMs = 8_000, fixAge = DiagnosticsReport.FixAge.S15_60,
                fixAccuracy = DiagnosticsReport.FixAccuracy.M0_25,
                acquisitionCompletion = DiagnosticsReport.AcquisitionCompletion.ACTIVE_UPDATE,
                outcome = DiagnosticsReport.Outcome.VERIFIED, capabilities = start().capabilities,
            ))
        }
        controller.finishAttempt(token, DiagnosticsReport.Outcome.VERIFIED, DiagnosticsReport.Notification.NOT_ATTEMPTED)
        drain()
    }

    @Test fun `budget allows 8 uploads per trailing 24 h then reopens`() {
        val clock = FakeClaimClock()
        controller = DiagnosticsController(database, origin, writer, clock) { header() }
        configure(DiagnosticsController.DisclosureAction.CONTINUE_WITH)
        val first = clock.now
        repeat(8) {
            controller.reportIssue(DiagnosticsReport.FeedbackLabel.MISSED, null, false)
            upload()
            clock.advance(60_000)
        }
        controller.reportIssue(DiagnosticsReport.FeedbackLabel.MISSED, null, false)
        assertEquals(DiagnosticsController.Sendable.LIMITED, controller.sendable())
        assertNull(controller.claimNextReport())
        val state = controller.getState()
        assertEquals(0, state.budgetRemaining)
        assertEquals(first + 24L * 60 * 60 * 1000, state.nextAvailableAt)
        clock.now = requireNotNull(state.nextAvailableAt) + 1
        assertEquals(DiagnosticsController.Sendable.READY, controller.sendable())
        assertNotNull(controller.claimNextReport())
    }

    @Test fun `every report of a split upload shares one budget unit`() {
        configure(DiagnosticsController.DisclosureAction.CONTINUE_WITH)
        controller = DiagnosticsController(database, origin, writer) { header() }
        heavyAttempts(30)
        assertEquals(3, controller.freezePendingReports(header()))
        upload()
        assertEquals(0, count("outbox"))
        assertEquals(7, controller.getState().budgetRemaining)
    }

    @Test fun `reports frozen while an upload waits join it and still cost one unit`() {
        configure(DiagnosticsController.DisclosureAction.CONTINUE_WITH)
        controller = DiagnosticsController(database, origin, writer) { header() }
        heavyAttempts(15)
        controller.freezePendingReports(header()) // offline: nothing claimed
        heavyAttempts(15, from = 100)
        controller.freezePendingReports(header())
        controller.reportIssue(DiagnosticsReport.FeedbackLabel.LATE, null, false)
        assertTrue(count("outbox") >= 3)
        assertEquals(1, database.readableDatabase.rawQuery("SELECT COUNT(DISTINCT batch_id) FROM outbox", null)
            .use { it.moveToFirst(); it.getInt(0) })
        upload()
        assertEquals(7, controller.getState().budgetRemaining)
        // Once counted, the next upload is a new unit.
        completeAttempt(999)
        drain()
        controller.freezePendingReports(header())
        upload()
        assertEquals(6, controller.getState().budgetRemaining)
    }

    @Test fun `an interrupted split finishes in a later run for free`() {
        configure(DiagnosticsController.DisclosureAction.CONTINUE_WITH)
        controller = DiagnosticsController(database, origin, writer) { header() }
        heavyAttempts(30)
        controller.freezePendingReports(header())
        val firstClaim = requireNotNull(controller.claimNextReport())
        assertTrue(controller.acknowledgeClaim(firstClaim, firstClaim.reportId, 2_000_000_000))
        // The connection drops; the rest goes out in the retry run.
        repeat(8) { database.writableDatabase.execSQL("INSERT INTO budget_claims VALUES (?, ?)", arrayOf<Any>("other-$it", System.currentTimeMillis())) }
        assertEquals(DiagnosticsController.Sendable.READY, controller.sendable())
        upload()
        assertEquals(0, count("outbox"))
    }

    @Test fun `an exhausted budget sends nothing rather than part of the pending upload`() {
        configure(DiagnosticsController.DisclosureAction.CONTINUE_WITH)
        controller = DiagnosticsController(database, origin, writer) { header() }
        // A counted report still waiting for a retry, then a new upload with no budget left.
        controller.reportIssue(DiagnosticsReport.FeedbackLabel.MISSED, null, false)
        requireNotNull(controller.claimNextReport())
        val now = System.currentTimeMillis()
        repeat(7) { database.writableDatabase.execSQL("INSERT INTO budget_claims VALUES (?, ?)", arrayOf<Any>("other-$it", now)) }
        heavyAttempts(30)
        controller.freezePendingReports(header())
        assertEquals(DiagnosticsController.Sendable.LIMITED, controller.sendable())
        assertNull(controller.claimNextReport())
        assertEquals(4, count("outbox"))
    }

    @Test fun `a disclosure bump keeps an on choice and asks a confirmed user once`() {
        configure(DiagnosticsController.DisclosureAction.CONTINUE_WITH)
        observe()
        drain()
        assertFalse(controller.getState().reconfirmRequired)
        val bumped = controller.configure(2, origin, DiagnosticsController.DisclosureAction.NONE)
        assertTrue(bumped.sharingPreference) // not silently lost
        assertFalse(bumped.effectiveCollection) // nothing recorded until confirmed
        assertTrue(bumped.disclosureRequired)
        assertTrue(bumped.reconfirmRequired)
        assertEquals(0, count("health_events")) // collected under the old disclosure
        database.close()
        database = DiagnosticsDatabase(context)
        controller = DiagnosticsController(database, origin, writer)
        assertTrue(controller.configure(2, origin, DiagnosticsController.DisclosureAction.NONE).reconfirmRequired)
        val confirmed = controller.configure(2, origin, DiagnosticsController.DisclosureAction.CONTINUE_WITH)
        assertTrue(confirmed.effectiveCollection)
        assertFalse(confirmed.reconfirmRequired)
        assertEquals(false, confirmed.toMap()["reconfirmRequired"])
    }

    @Test fun `a bump asks only users who had confirmed and kept sharing on`() {
        configure(DiagnosticsController.DisclosureAction.NONE) // shown, never confirmed
        assertFalse(controller.configure(2, origin, DiagnosticsController.DisclosureAction.NONE).reconfirmRequired)
        controller.configure(2, origin, DiagnosticsController.DisclosureAction.CONTINUE_WITH)
        controller.setSharing(false)
        assertFalse(controller.configure(3, origin, DiagnosticsController.DisclosureAction.NONE).reconfirmRequired)
    }

    @Test fun `turning sharing off answers the reconfirm and sign out keeps it pending`() {
        configure(DiagnosticsController.DisclosureAction.CONTINUE_WITH)
        controller.configure(2, origin, DiagnosticsController.DisclosureAction.NONE)
        controller.revokeForSignOut()
        assertTrue(controller.getState().reconfirmRequired)
        assertTrue(controller.setSharing(true).reconfirmRequired) // a restored "on" is no answer
        assertFalse(controller.setSharing(false).reconfirmRequired)
        assertFalse(controller.setSharing(true).reconfirmRequired)
    }

}
