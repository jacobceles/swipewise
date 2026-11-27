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
        var processId = "process-one"
        var processStart = uptime
        override fun wall() = now
        override fun elapsed() = uptime
        override fun boot() = bootCount
        override fun process() = processId
        override fun processStartElapsed() = processStart
        fun advance(ms: Long) { now += ms; uptime += ms }
    }
    private fun claimController(clock: FakeClaimClock): DiagnosticsController {
        controller = DiagnosticsController(database, origin, writer, clock)
        controller.configure(1, origin, DiagnosticsController.DisclosureAction.CONTINUE_WITH)
        completeAttempt(987654321)
        drain()
        assertNotNull(controller.freezePendingReport(header()))
        clock.now = System.currentTimeMillis()
        return controller
    }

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
        assertEquals(
            setOf("sharingPreference", "disclosureRequired", "effectiveCollection", "blockedReason",
                "pendingReports", "deletionReceipts", "uploadStatus", "deletionStatus"),
            controller.getState().toMap().keys,
        )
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
        db.insertOrThrow("outbox", null, ContentValues().apply {
            put("report_id", "test")
            put("generation", 1)
            put("captured_at", 1)
        })
        db.insertOrThrow("receipts", null, ContentValues().apply {
            put("report_id", "test")
            put("capability", ByteArray(32))
            put("retain_until", Long.MAX_VALUE)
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

    @Test fun `health writes prune old entries and cap retained rows`() {
        configure(DiagnosticsController.DisclosureAction.CONTINUE_WITH)
        val db = database.writableDatabase
        db.insertOrThrow("health_events", null, ContentValues().apply {
            put("generation", 1)
            // Relative to now, so this fixture does not expire with calendar time.
            put("captured_at", System.currentTimeMillis() - 49L * 60 * 60 * 1000)
            put("discovery", "unknown")
            put("registration", "unknown")
            put("cache", "unknown")
            put("incomplete", 0)
        })
        repeat(501) { observe() }
        queued.toList().forEach { it.run() }
        queued.clear()
        assertEquals(500, count("health_events"))
        db.rawQuery("SELECT COUNT(*) FROM health_events WHERE discovery='unknown'", null).use {
            it.moveToFirst()
            assertEquals(0, it.getInt(0))
        }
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
            val mutations = pool.submit { while (!stop.get()) { controller.sendNow(); running.countDown() } }
            assertTrue(running.await(10, java.util.concurrent.TimeUnit.SECONDS))
            repeat(calls) { observe() } // every call overlaps the sendNow loop
            stop.set(true)
            mutations.get()
        } finally {
            pool.shutdownNow()
        }
        assertEquals(calls, submitted.size)
        submitted.take(3).forEach { it.run() }
        assertEquals(3, count("health_events"))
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
        val batch = controller.selectAttemptBatch()
        assertTrue(batch.incomplete)
        assertEquals(2, batch.droppedEvents)
        assertEquals(1, batch.observedAttempts)
        val attempt = batch.attempts.getJSONObject(0)
        assertFalse(attempt.toString().contains("987654321"))
        assertEquals(20, attempt.getJSONArray("events").length())
        assertTrue(attempt.getBoolean("incomplete"))
        assertEquals("suppressed_muted", attempt.getString("outcome"))
        database.readableDatabase.rawQuery("SELECT dropped_events FROM attempts", null).use {
            it.moveToFirst()
            assertEquals(2, it.getInt(0))
        }
        assertNotEquals(attempt.getString("attemptId"), controller.selectAttempts().getJSONObject(0).getString("attemptId"))
    }

    @Test fun `selection is limited to 32 and expires old attempts`() {
        configure(DiagnosticsController.DisclosureAction.CONTINUE_WITH)
        repeat(33) { controller.beginAttempt(it.toLong(), start()) }
        drain()
        assertEquals(32, controller.selectAttempts().length())
        // Relative to now to avoid calendar-dependent tests.
        database.writableDatabase.execSQL("UPDATE attempts SET captured_at=? WHERE token=0",
            arrayOf(System.currentTimeMillis() - 49L * 60 * 60 * 1000))
        assertEquals(32, controller.selectAttempts().length())
        controller.beginAttempt(40, start())
        drain()
        assertEquals(33, count("attempts"))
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
                put("last_claim", "transmitted") // never-sent receipts are deleted locally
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

    @Test fun `freeze atomically consumes observations and retains immutable receipt on opt out`() {
        controller.beginAttempt(987654321L, start())
        assertNull(controller.freezePendingReport(header()))
        configure(DiagnosticsController.DisclosureAction.CONTINUE_WITH)
        completeAttempt(987654321L)
        observe()
        drain()
        val before = System.currentTimeMillis()
        val reportId = requireNotNull(controller.freezePendingReport(header()))
        val payload = requireNotNull(controller.pendingReportBytes(reportId))
        val report = org.json.JSONObject(String(payload, Charsets.UTF_8))
        assertEquals(reportId, report.getString("reportId"))
        assertFalse(String(payload, Charsets.UTF_8).contains("987654321"))
        assertEquals(1, report.getJSONObject("content").getJSONArray("attempts").length())
        assertEquals(0, count("attempts"))
        assertEquals(0, count("health_events"))
        assertEquals(1, count("receipts"))
        database.readableDatabase.rawQuery("SELECT capability, retain_until FROM receipts WHERE report_id=?", arrayOf(reportId)).use {
            assertTrue(it.moveToFirst())
            assertEquals(32, it.getBlob(0).size)
            val encoded = android.util.Base64.encodeToString(it.getBlob(0),
                android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING or android.util.Base64.NO_WRAP)
            assertEquals(report.getString("deletionCapability"), encoded)
            assertTrue(it.getLong(1) >= before + 92L * 24 * 60 * 60 * 1000 + 60 * 60 * 1000)
        }
        payload[0] = 0
        assertNotEquals(0, requireNotNull(controller.pendingReportBytes(reportId))[0].toInt())
        assertNull(controller.freezePendingReport(header()))
        completeAttempt(42)
        drain()
        val second = requireNotNull(controller.freezePendingReport(header()))
        assertNotEquals(reportId, second)
        assertEquals(2, count("receipts"))
        controller.setSharing(false)
        assertNull(controller.pendingReportBytes(reportId))
        assertEquals(2, count("receipts"))
        controller.revokeForSignOut()
        assertEquals(2, count("receipts"))
    }

    @Test fun `receipt insert failure rolls back outbox and consumption`() {
        configure(DiagnosticsController.DisclosureAction.CONTINUE_WITH)
        completeAttempt(1)
        observe()
        drain()
        database.writableDatabase.execSQL(
            "CREATE TRIGGER reject_receipt BEFORE INSERT ON receipts BEGIN SELECT RAISE(ABORT, 'test'); END",
        )
        assertThrows(android.database.SQLException::class.java) { controller.freezePendingReport(header()) }
        assertEquals(1, count("attempts"))
        assertEquals(1, count("health_events"))
        assertEquals(0, count("outbox"))
        assertEquals(0, count("receipts"))
        database.writableDatabase.execSQL("DROP TRIGGER reject_receipt")
        assertNotNull(controller.freezePendingReport(header()))
    }

    @Test fun `freeze limits attempts and leaves remaining outcomes for later report`() {
        configure(DiagnosticsController.DisclosureAction.CONTINUE_WITH)
        repeat(33) { completeAttempt(it.toLong()) }
        drain()
        val first = requireNotNull(controller.freezePendingReport(header()))
        val json = org.json.JSONObject(String(requireNotNull(controller.pendingReportBytes(first)), Charsets.UTF_8))
        assertEquals(32, json.getJSONObject("content").getJSONArray("attempts").length())
        assertEquals(32, json.getJSONObject("content").getJSONObject("health").getInt("observedAttempts"))
        assertEquals(1, count("attempts"))
        val second = requireNotNull(controller.freezePendingReport(header()))
        assertNotEquals(first, second)
        val secondJson = org.json.JSONObject(String(requireNotNull(controller.pendingReportBytes(second)), Charsets.UTF_8))
        assertEquals(1, secondJson.getJSONObject("content").getJSONObject("health").getInt("observedAttempts"))
        assertEquals(0, count("attempts"))
    }

    @Test fun `oversized selection trims deterministically and keeps remaining attempts`() {
        configure(DiagnosticsController.DisclosureAction.CONTINUE_WITH)
        repeat(32) { token ->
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
            if (token == 31) {
                controller.observeAttemptEvent(token.toLong(), DiagnosticsReport.Event(DiagnosticsReport.Stage.ALARM, 20))
            }
            controller.finishAttempt(token.toLong(), DiagnosticsReport.Outcome.VERIFIED, DiagnosticsReport.Notification.NOT_ATTEMPTED)
        }
        drain()
        val id = requireNotNull(controller.freezePendingReport(header()))
        val bytes = requireNotNull(controller.pendingReportBytes(id))
        val content = org.json.JSONObject(String(bytes, Charsets.UTF_8)).getJSONObject("content")
        assertTrue(bytes.size <= 65_536)
        assertTrue(content.getJSONObject("health").getBoolean("incomplete"))
        assertEquals(content.getJSONArray("attempts").length(), content.getJSONObject("health").getInt("observedAttempts"))
        assertEquals(0, content.getJSONObject("health").getInt("droppedEvents"))
        assertTrue(content.getJSONArray("attempts").length() in 1..31)
        assertEquals(32 - content.getJSONArray("attempts").length(), count("attempts"))
        var totalEventsDropped = 0
        var totalAttempts = content.getJSONArray("attempts").length()
        while (count("attempts") > 0) {
            val next = requireNotNull(controller.freezePendingReport(header()))
            val nextContent = org.json.JSONObject(String(requireNotNull(controller.pendingReportBytes(next)), Charsets.UTF_8))
                .getJSONObject("content")
            totalEventsDropped += nextContent.getJSONObject("health").getInt("droppedEvents")
            totalAttempts += nextContent.getJSONArray("attempts").length()
        }
        assertEquals(32, totalAttempts)
        assertEquals(1, totalEventsDropped)
    }

    @Test fun `expired pending bytes are inaccessible while receipt remains`() {
        configure(DiagnosticsController.DisclosureAction.CONTINUE_WITH)
        completeAttempt(1)
        drain()
        val id = requireNotNull(controller.freezePendingReport(header()))
        database.writableDatabase.execSQL("UPDATE outbox SET expires_at=? WHERE report_id=?",
            arrayOf<Any>(System.currentTimeMillis() - 1, id))
        assertNull(controller.pendingReportBytes(id))
        assertEquals(0, count("outbox"))
        assertEquals(1, count("receipts"))
    }

    @Test fun `stale stored rows cannot be frozen without current disclosure`() {
        controller.configure(1, origin, DiagnosticsController.DisclosureAction.NONE)
        database.writableDatabase.insertOrThrow("health_events", null, ContentValues().apply {
            put("generation", 1); put("captured_at", System.currentTimeMillis())
            put("discovery", "unknown"); put("registration", "unknown"); put("cache", "unknown")
            put("incomplete", 0)
        })
        assertNull(controller.freezePendingReport(header()))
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
            })
        }
        assertNull(controller.freezePendingReport(header()))
        assertEquals(DiagnosticsDatabase.MAX_RECEIPTS, count("receipts"))
        assertEquals(1, count("attempts"))
        assertEquals(0, count("outbox"))
    }

    @Test fun `claim persists receipt first and retries consume durable budget`() {
        val clock = FakeClaimClock()
        claimController(clock)
        repeat(8) { n ->
            val claim = requireNotNull(controller.claimNextReport())
            assertEquals(30_000, claim.deadlineWallMillis - clock.now)
            assertTrue(controller.canStartClaim(claim))
            assertEquals("sending", controller.getState().uploadStatus)
            val bytes = claim.bytes()
            bytes[0] = 0
            assertNotEquals(0, claim.bytes()[0].toInt())
            database.readableDatabase.rawQuery("SELECT last_claim FROM receipts WHERE report_id=?", arrayOf(claim.reportId)).use {
                assertTrue(it.moveToFirst())
                assertEquals(claim.leaseId, it.getString(0))
            }
            controller.completeClaim(claim, DiagnosticsController.ClaimResult.RETRY)
            database.readableDatabase.rawQuery("SELECT count FROM transmission_budget", null).use {
                assertTrue(it.moveToFirst())
                assertEquals(n + 1, it.getInt(0))
            }
        }
        assertNull(controller.claimNextReport())
        assertEquals("budget_exhausted", controller.getState().uploadStatus)
        controller = DiagnosticsController(database, origin, writer, clock)
        assertNull(controller.claimNextReport())
        clock.now -= 1
        assertNull(controller.claimNextReport())
        clock.now += 1
        clock.advance(24L * 60 * 60 * 1000)
        assertNotNull(controller.claimNextReport())
    }

    @Test fun `claim is exclusive and stale lease is recoverable after deadline`() {
        val clock = FakeClaimClock()
        claimController(clock)
        val start = java.util.concurrent.CountDownLatch(1)
        val pool = java.util.concurrent.Executors.newFixedThreadPool(2)
        try {
            val results = (0..1).map { pool.submit<DiagnosticsController.ReportClaim?> { start.await(); controller.claimNextReport() } }
            start.countDown()
            val claims = results.mapNotNull { it.get() }
            assertEquals(1, claims.size)
            assertNull(controller.claimNextReport())
            clock.advance(30_000)
            assertFalse(controller.canStartClaim(claims.single()))
            val replacement = requireNotNull(controller.claimNextReport())
            assertNotEquals(claims.single().leaseId, replacement.leaseId)
            controller.completeClaim(claims.single(), DiagnosticsController.ClaimResult.TERMINAL)
            assertTrue(controller.canStartClaim(replacement))
        } finally {
            pool.shutdownNow()
        }
    }

    @Test fun `reboot and signout preserve budget and lost ack receipt`() {
        val clock = FakeClaimClock()
        claimController(clock)
        val claim = requireNotNull(controller.claimNextReport())
        controller = DiagnosticsController(database, origin, writer, clock)
        assertNull(controller.claimNextReport())
        clock.bootCount++
        clock.uptime = 1000
        val retry = requireNotNull(controller.claimNextReport())
        assertEquals(claim.reportId, retry.reportId)
        controller.revokeForSignOut()
        assertFalse(controller.canStartClaim(retry))
        assertNull(controller.claimNextReport())
        assertEquals(1, count("receipts"))
        assertFalse(controller.acknowledgeClaim(retry, "wrong", 2_000_000_000))
        assertTrue(controller.acknowledgeClaim(retry, retry.reportId, 2_000_000_000))
        assertEquals(1, count("receipts"))
        database.readableDatabase.rawQuery("SELECT count FROM transmission_budget", null).use {
            it.moveToFirst()
            assertEquals(2, it.getInt(0))
        }
    }

    @Test fun `missing receipt blocks claim and terminal completion retains capability`() {
        val clock = FakeClaimClock()
        claimController(clock)
        database.writableDatabase.delete("receipts", null, null)
        assertNull(controller.claimNextReport())
        database.writableDatabase.delete("outbox", null, null)
        completeAttempt(2)
        drain()
        assertNotNull(controller.freezePendingReport(header()))
        clock.now = System.currentTimeMillis()
        val claim = requireNotNull(controller.claimNextReport())
        controller.completeClaim(claim, DiagnosticsController.ClaimResult.TERMINAL)
        assertEquals(0, count("outbox"))
        assertEquals(1, count("receipts"))
    }

    @Test fun `forward wall jump cannot reset budget without monotonic passage or across reboot`() {
        val clock = FakeClaimClock()
        claimController(clock)
        repeat(8) {
            val claim = requireNotNull(controller.claimNextReport())
            controller.completeClaim(claim, DiagnosticsController.ClaimResult.RETRY)
        }
        clock.now += 24L * 60 * 60 * 1000
        assertNull(controller.claimNextReport())
        clock.bootCount++
        clock.uptime = 0
        assertNull(controller.claimNextReport())
        assertEquals("budget_exhausted", controller.getState().uploadStatus)
        database.readableDatabase.rawQuery("SELECT count FROM transmission_budget", null).use {
            it.moveToFirst()
            assertEquals(8, it.getInt(0))
        }
    }

    @Test fun `claim and budget roll back if receipt marker cannot persist`() {
        val clock = FakeClaimClock()
        claimController(clock)
        database.writableDatabase.execSQL(
            "CREATE TRIGGER reject_claim BEFORE UPDATE OF last_claim ON receipts BEGIN SELECT RAISE(ABORT, 'test'); END",
        )
        assertThrows(android.database.SQLException::class.java) { controller.claimNextReport() }
        assertEquals(0, count("transmission_budget"))
        database.readableDatabase.rawQuery("SELECT lease_id FROM outbox", null).use {
            assertTrue(it.moveToFirst())
            assertTrue(it.isNull(0))
        }
        database.writableDatabase.execSQL("DROP TRIGGER reject_claim")
        assertNotNull(controller.claimNextReport())
    }

    @Test fun `off blocks later claims and old ack cannot acknowledge a replacement claim`() {
        val clock = FakeClaimClock()
        claimController(clock)
        val old = requireNotNull(controller.claimNextReport())
        controller.completeClaim(old, DiagnosticsController.ClaimResult.RETRY)
        val replacement = requireNotNull(controller.claimNextReport())
        assertFalse(controller.acknowledgeClaim(old, old.reportId, 2_000_000_000))
        assertEquals(1, count("outbox"))
        controller.setSharing(false)
        assertNull(controller.claimNextReport())
        assertFalse(controller.canStartClaim(replacement))
        assertTrue(controller.acknowledgeClaim(replacement, replacement.reportId, 2_000_000_000))
        assertEquals(1, count("receipts"))
    }

    @Test fun `claim deadline is bounded by content expiry`() {
        val clock = FakeClaimClock()
        claimController(clock)
        database.writableDatabase.execSQL("UPDATE outbox SET expires_at=?", arrayOf(clock.now + 1000))
        val claim = requireNotNull(controller.claimNextReport())
        assertEquals(clock.now + 1000, claim.deadlineWallMillis)
        assertTrue(controller.canStartClaim(claim))
        clock.advance(1000)
        assertFalse(controller.canStartClaim(claim))
        assertNull(controller.claimNextReport())
        assertEquals(1, count("receipts"))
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
            put("expires_at", clock.now + 60_000); put("payload", byteArrayOf(1))
        })
        db.insertOrThrow("receipts", null, ContentValues().apply {
            put("report_id", id); put("capability", ByteArray(32))
            put("retain_until", clock.now + 93L * 24 * 60 * 60 * 1000)
        })
        assertNull(controller.claimNextReport())
        assertEquals(0, count("transmission_budget"))
    }

    @Test fun `unknown boot recovers stale lease after bounded fresh process wait`() {
        val clock = FakeClaimClock()
        clock.bootCount = -1
        claimController(clock)
        val first = requireNotNull(controller.claimNextReport())
        // Simulate a fresh process with an unknown boot and a reset monotonic clock.
        clock.processId = "process-two"
        clock.uptime = 0
        clock.processStart = 0
        controller = DiagnosticsController(database, origin, writer, clock)
        assertNull(controller.claimNextReport())
        clock.advance(29_999)
        assertNull(controller.claimNextReport())
        clock.advance(1)
        val next = requireNotNull(controller.claimNextReport())
        assertEquals(first.reportId, next.reportId)
        assertNotEquals(first.leaseId, next.leaseId)
    }

    @Test fun `live unfinished attempt waits for deadline then freezes incomplete after restart`() {
        val clock = FakeClaimClock()
        controller = DiagnosticsController(database, origin, writer, clock)
        configure(DiagnosticsController.DisclosureAction.CONTINUE_WITH)
        controller.beginAttempt(123, start().copy(deadlineElapsedMillis = clock.uptime + 5000))
        drain()
        controller = DiagnosticsController(database, origin, writer, clock)
        controller.getState()
        assertNull(controller.freezePendingReport(header()))
        clock.uptime += 5001
        val id = requireNotNull(controller.freezePendingReport(header()))
        val content = org.json.JSONObject(String(requireNotNull(controller.pendingReportBytes(id)), Charsets.UTF_8)).getJSONObject("content")
        assertTrue(content.getJSONObject("health").getBoolean("incomplete"))
        assertTrue(content.getJSONArray("attempts").getJSONObject(0).getBoolean("incomplete"))
        assertEquals("incomplete", content.getJSONArray("attempts").getJSONObject(0).getString("outcome"))
    }

    @Test fun `safe receipt expiry recovers capacity and respects elapsed and rollback`() {
        val clock = FakeClaimClock()
        controller = DiagnosticsController(database, origin, writer, clock)
        configure(DiagnosticsController.DisclosureAction.CONTINUE_WITH)
        val horizon = 92L * 24 * 60 * 60 * 1000 + 60 * 60 * 1000 + 60_000
        controller.getState()
        val credit = database.readableDatabase.rawQuery("SELECT total_elapsed FROM retention_clock", null).use {
            it.moveToFirst(); it.getLong(0)
        }
        repeat(DiagnosticsDatabase.MAX_RECEIPTS) { n ->
            database.writableDatabase.insertOrThrow("receipts", null, ContentValues().apply {
                put("report_id", "00000000-0000-4000-8000-%012d".format(n))
                put("capability", ByteArray(32)); put("retain_until", clock.now + horizon)
                put("created_wall", clock.now); put("created_elapsed", clock.uptime); put("created_boot", clock.bootCount)
                put("created_credit", credit)
                put("delete_requested", n % 2)
            })
        }
        completeAttempt(1)
        drain()
        assertNull(controller.freezePendingReport(header()))
        clock.now += horizon + 1
        controller.getState()
        assertEquals(DiagnosticsDatabase.MAX_RECEIPTS, count("receipts")) // wall advance alone is not proof
        clock.now -= horizon + 1
        clock.uptime += horizon + 1
        controller.getState()
        assertEquals(DiagnosticsDatabase.MAX_RECEIPTS, count("receipts")) // rollback cannot expire them
        clock.now += horizon + 1
        controller.getState()
        assertEquals(0, count("receipts"))
        assertNotNull(controller.freezePendingReport(header()))
    }

    @Test fun `expired unfinished attempts become counted incomplete drops`() {
        val clock = FakeClaimClock()
        controller = DiagnosticsController(database, origin, writer, clock)
        configure(DiagnosticsController.DisclosureAction.CONTINUE_WITH)
        controller.beginAttempt(123, start())
        drain()
        database.writableDatabase.execSQL("UPDATE attempts SET captured_at=?",
            arrayOf(System.currentTimeMillis() - 49L * 60 * 60 * 1000))
        val id = requireNotNull(controller.freezePendingReport(header()))
        val content = org.json.JSONObject(String(requireNotNull(controller.pendingReportBytes(id)), Charsets.UTF_8)).getJSONObject("content")
        assertEquals(0, content.getJSONArray("attempts").length())
        assertEquals(1, content.getJSONObject("health").getInt("droppedAttempts"))
        assertTrue(content.getJSONObject("health").getBoolean("incomplete"))
    }

    @Test fun `lost ack receipt waits full monotonic horizon after reboot before expiry`() {
        val clock = FakeClaimClock()
        claimController(clock)
        val claim = requireNotNull(controller.claimNextReport())
        controller.completeClaim(claim, DiagnosticsController.ClaimResult.RETRY)
        database.writableDatabase.execSQL("UPDATE outbox SET expires_at=?", arrayOf(System.currentTimeMillis() - 1))
        val horizon = 92L * 24 * 60 * 60 * 1000 + 60 * 60 * 1000 + 60_000
        clock.now += horizon + 5000
        clock.bootCount++
        clock.uptime = 100
        controller.getState()
        assertEquals(1, count("receipts"))
        clock.advance(horizon)
        controller.getState()
        assertEquals(0, count("receipts"))
    }

    @Test fun `unexpired receipts and receipts with pending content never prune`() {
        val clock = FakeClaimClock()
        claimController(clock)
        val horizon = 92L * 24 * 60 * 60 * 1000 + 60 * 60 * 1000 + 60_000
        clock.advance(horizon + 5000)
        controller.getState() // Real-clock outbox still exists; simulated wall cannot erase its receipt.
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
        val id = requireNotNull(controller.freezePendingReport(header()))
        val content = org.json.JSONObject(String(requireNotNull(controller.pendingReportBytes(id)), Charsets.UTF_8)).getJSONObject("content")
        assertTrue(content.getJSONArray("attempts").getJSONObject(0).getBoolean("incomplete"))
    }

    @Test fun `receipt elapsed credit accumulates conservatively across reboots`() {
        val clock = FakeClaimClock()
        claimController(clock)
        database.writableDatabase.delete("outbox", null, null)
        val horizon = 92L * 24 * 60 * 60 * 1000 + 60 * 60 * 1000 + 60_000
        clock.advance(horizon / 2)
        controller.getState()
        assertEquals(1, count("receipts"))
        clock.bootCount++
        val nextUptime = horizon - horizon / 2 + 10_000
        clock.now += nextUptime
        clock.uptime = nextUptime
        controller.getState()
        assertEquals(0, count("receipts"))
    }

    private fun frozenContent(id: String) =
        org.json.JSONObject(String(requireNotNull(controller.pendingReportBytes(id)), Charsets.UTF_8)).getJSONObject("content")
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
        val dropOnly = frozenContent(requireNotNull(controller.freezePendingReport(header())))
        assertEquals(0, dropOnly.getJSONArray("attempts").length())
        assertEquals(1, dropOnly.getJSONObject("health").getInt("droppedEvents"))
        controller.finishAttempt(7, DiagnosticsReport.Outcome.VERIFIED, DiagnosticsReport.Notification.NOT_ATTEMPTED)
        completeAttempt(8) // begun after the rejection: unaffected
        drain()
        val content = frozenContent(requireNotNull(controller.freezePendingReport(header())))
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
        val dropOnly = frozenContent(requireNotNull(controller.freezePendingReport(header())))
        assertEquals(1, dropOnly.getJSONObject("health").getInt("droppedEvents")) // revoked drop not counted
        controller.finishAttempt(8, DiagnosticsReport.Outcome.VERIFIED, DiagnosticsReport.Notification.NOT_ATTEMPTED)
        completeAttempt(9)
        drain() // revoked begin(7) is discarded
        val content = frozenContent(requireNotNull(controller.freezePendingReport(header())))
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
        val health = frozenContent(requireNotNull(controller.freezePendingReport(header()))).getJSONObject("health")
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
        val health = frozenContent(requireNotNull(controller.freezePendingReport(header()))).getJSONObject("health")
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
        val content = frozenContent(requireNotNull(controller.freezePendingReport(header())))
        assertFalse(content.getJSONArray("attempts").getJSONObject(0).getBoolean("incomplete"))
        assertTrue(content.getJSONObject("health").getBoolean("incomplete")) // dropped content is still reported
    }

    @Test fun `delete sent removes never transmitted receipts locally`() {
        val clock = FakeClaimClock()
        claimController(clock)
        completeAttempt(2)
        drain()
        assertNotNull(controller.freezePendingReport(header()))
        clock.now = System.currentTimeMillis()
        val sent = requireNotNull(controller.claimNextReport())
        controller.completeClaim(sent, DiagnosticsController.ClaimResult.RETRY)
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
}
