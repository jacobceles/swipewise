package com.appsoflife.swipewise

import android.content.ContentValues
import android.content.Context
import java.io.File
import java.util.concurrent.Executor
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
class DiagnosticsFeedbackTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val origin = "https://diagnostics.example"
    private lateinit var db: DiagnosticsDatabase
    private lateinit var controller: DiagnosticsController
    private var enabled = DiagnosticsReport.Availability.ENABLED
    private val queued = mutableListOf<Runnable>()
    private class Clock : DiagnosticsController.ClaimClock {
        var now = System.currentTimeMillis()
        var elapsed = 100_000L
        override fun wall() = now
        override fun elapsed() = elapsed
        override fun boot() = 1
        override fun process() = "fixture-process"
        override fun processStartElapsed() = 0L
    }
    private val clock = Clock()
    private fun header() = DiagnosticsController.ReportHeader(
        39, 1, DiagnosticsReport.Manufacturer.GOOGLE, 34,
        DiagnosticsReport.Capabilities(
            enabled, DiagnosticsReport.Availability.UNKNOWN, DiagnosticsReport.LocationPermission.FOREGROUND_COARSE,
            DiagnosticsReport.Availability.UNKNOWN, DiagnosticsReport.Availability.UNKNOWN, DiagnosticsReport.Availability.UNKNOWN,
            DiagnosticsReport.Availability.UNKNOWN, DiagnosticsReport.Availability.UNKNOWN,
        ),
    )

    @Before fun setup() {
        File(context.noBackupFilesDir, "diagnostics-v1.db").delete()
        db = DiagnosticsDatabase(context)
        controller = DiagnosticsController(db, origin, Executor { queued.add(it) }, clock) { header() }
    }
    @After fun cleanup() { db.close() }
    private fun configure(action: DiagnosticsController.DisclosureAction) = controller.configure(1, origin, action)
    private fun count(table: String) = db.readableDatabase.rawQuery("SELECT COUNT(*) FROM $table", null).use {
        it.moveToFirst(); it.getInt(0)
    }
    private fun firstReport(): JSONObject = db.readableDatabase.rawQuery("SELECT payload FROM outbox ORDER BY rowid LIMIT 1", null).use {
        assertTrue(it.moveToFirst())
        JSONObject(String(it.getBlob(0), Charsets.UTF_8))
    }

    @Test fun `one shot before disclosure requires configured origin and explicit submit`() {
        assertThrows(IllegalArgumentException::class.java) {
            controller.reportIssue(DiagnosticsReport.FeedbackLabel.MISSED, null, true)
        }
        configure(DiagnosticsController.DisclosureAction.NONE)
        assertThrows(IllegalArgumentException::class.java) {
            controller.reportIssue(DiagnosticsReport.FeedbackLabel.MISSED, null, false)
        }
        val state = controller.reportIssue(DiagnosticsReport.FeedbackLabel.MISSED, DiagnosticsReport.Offset.M5_15, true)
        assertTrue(state.sharingPreference)
        assertTrue(state.disclosureRequired)
        assertFalse(state.effectiveCollection)
        assertEquals("queued", state.uploadStatus)
        enabled = DiagnosticsReport.Availability.DISABLED
        val content = firstReport().getJSONObject("content")
        assertEquals("enabled", content.getJSONObject("capabilities").getString("notifications"))
        assertEquals(0, content.getJSONArray("attempts").length())
        assertEquals(0, content.getJSONObject("health").getInt("observedAttempts"))
        assertEquals("missed", content.getJSONObject("feedback").getString("label"))
        assertEquals(1, count("receipts"))
        clock.now = System.currentTimeMillis()
        val claim = requireNotNull(controller.claimNextReport())
        assertTrue(controller.canStartClaim(claim))
        assertFalse(controller.getState().effectiveCollection)
        controller.observeHealth(DiagnosticsController.Discovery.AVAILABLE, DiagnosticsController.Registration.REGISTERED,
            DiagnosticsController.Cache.HIT, false)
        assertTrue(queued.isEmpty())
    }

    @Test fun `off one shot has no history no preference flip and does not authorize ordinary rows`() {
        configure(DiagnosticsController.DisclosureAction.CONTINUE_WITH)
        controller.observeHealth(DiagnosticsController.Discovery.AVAILABLE, DiagnosticsController.Registration.REGISTERED,
            DiagnosticsController.Cache.HIT, false)
        controller.beginAttempt(987654321, DiagnosticsController.AttemptStart(
            DiagnosticsReport.Context.BASELINE, 30, DiagnosticsReport.VerificationMode.BALANCED,
            DiagnosticsReport.EntryQuality.COMPATIBLE, header().capabilities,
        ))
        controller.finishAttempt(987654321, DiagnosticsReport.Outcome.VERIFIED, DiagnosticsReport.Notification.NOT_ATTEMPTED)
        queued.toList().forEach { it.run() }; queued.clear()
        assertEquals(1, count("attempts"))
        controller.setSharing(false)
        val state = controller.reportIssue(DiagnosticsReport.FeedbackLabel.DUPLICATE, null, true)
        assertFalse(state.sharingPreference)
        assertEquals("off", state.blockedReason)
        val content = firstReport().getJSONObject("content")
        assertEquals(0, content.getJSONArray("attempts").length())
        assertEquals("unknown", content.getJSONObject("health").getString("discovery"))
        assertEquals(0, count("health_events"))
        assertEquals(0, count("attempts"))
        val generation = db.readableDatabase.rawQuery("SELECT generation FROM authorization", null).use { it.moveToFirst(); it.getLong(0) }
        val id = "00000000-0000-4000-8000-000000000099"
        db.writableDatabase.insertOrThrow("outbox", null, ContentValues().apply {
            put("report_id", id); put("generation", generation); put("captured_at", clock.now - 10)
            put("expires_at", clock.now + 60_000); put("payload", byteArrayOf(1))
        })
        db.writableDatabase.insertOrThrow("receipts", null, ContentValues().apply {
            put("report_id", id); put("capability", ByteArray(32)); put("retain_until", clock.now + 93L * 24 * 60 * 60 * 1000)
        })
        clock.now = System.currentTimeMillis()
        val claim = requireNotNull(controller.claimNextReport())
        assertNotEquals(id, claim.reportId)
        assertTrue(controller.canStartClaim(claim))
        controller.completeClaim(claim, DiagnosticsController.ClaimResult.TERMINAL)
        assertNull(controller.claimNextReport())
        assertFalse(controller.getState().sharingPreference)
    }

    @Test fun `repeat off and signout revoke queued or claimed one shot but keep receipts`() {
        configure(DiagnosticsController.DisclosureAction.CONTINUE_WITHOUT)
        controller.reportIssue(DiagnosticsReport.FeedbackLabel.MISSED, null, true)
        clock.now = System.currentTimeMillis()
        val claim = requireNotNull(controller.claimNextReport())
        controller.setSharing(false)
        assertFalse(controller.canStartClaim(claim))
        assertNull(controller.claimNextReport())
        assertEquals(0, count("outbox"))
        assertEquals(1, count("receipts"))
        controller.reportIssue(DiagnosticsReport.FeedbackLabel.LATE, null, true)
        controller.revokeForSignOut()
        assertEquals(0, count("outbox"))
        assertEquals(2, count("receipts"))
        assertThrows(IllegalArgumentException::class.java) {
            controller.reportIssue(DiagnosticsReport.FeedbackLabel.MISSED, null, true)
        }
    }

    @Test fun `send now persists intent without claiming or spending budget`() {
        configure(DiagnosticsController.DisclosureAction.CONTINUE_WITHOUT)
        controller.reportIssue(DiagnosticsReport.FeedbackLabel.UNKNOWN, null, true)
        db.writableDatabase.execSQL("UPDATE outbox SET send_requested=0")
        val result = controller.sendNow()
        assertEquals("queued", result.uploadStatus)
        assertEquals(0, count("transmission_budget"))
        db.readableDatabase.rawQuery("SELECT send_requested FROM outbox", null).use {
            assertTrue(it.moveToFirst()); assertEquals(1, it.getInt(0))
        }
    }

    @Test fun `ordinary feedback requires effective automatic consent`() {
        configure(DiagnosticsController.DisclosureAction.CONTINUE_WITH)
        val state = controller.reportIssue(DiagnosticsReport.FeedbackLabel.LATE, DiagnosticsReport.Offset.UNDER1M, false)
        assertTrue(state.effectiveCollection)
        assertTrue(state.sharingPreference)
        db.readableDatabase.rawQuery("SELECT one_shot FROM outbox", null).use {
            assertTrue(it.moveToFirst()); assertEquals(0, it.getInt(0))
        }
        clock.now = System.currentTimeMillis()
        assertNotNull(controller.claimNextReport())
    }

    @Test fun `native header captures standard permissions without requesting them`() {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        @Suppress("DEPRECATION")
        info.versionCode = 39
        org.robolectric.Shadows.shadowOf(context.packageManager).installPackage(info)
        val application = context as android.app.Application
        val shadow = org.robolectric.Shadows.shadowOf(application)
        shadow.grantPermissions(android.Manifest.permission.ACCESS_COARSE_LOCATION)
        shadow.denyPermissions(android.Manifest.permission.ACCESS_FINE_LOCATION, android.Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        val header = DiagnosticsEnvironment.capture(context)
        assertEquals(39, header.appBuild)
        assertEquals(DiagnosticsReport.LocationPermission.FOREGROUND_COARSE, header.capabilities.locationPermission)
        assertEquals(1, header.arrivalPolicyVersion)
    }

    @Test fun `send now does not override spent budget`() {
        configure(DiagnosticsController.DisclosureAction.CONTINUE_WITHOUT)
        controller.reportIssue(DiagnosticsReport.FeedbackLabel.MISSED, null, true)
        clock.now = System.currentTimeMillis()
        repeat(8) {
            val claim = requireNotNull(controller.claimNextReport())
            controller.completeClaim(claim, DiagnosticsController.ClaimResult.RETRY)
        }
        assertEquals("budget_exhausted", controller.sendNow().uploadStatus)
        assertNull(controller.claimNextReport())
        db.readableDatabase.rawQuery("SELECT count FROM transmission_budget", null).use {
            assertTrue(it.moveToFirst()); assertEquals(8, it.getInt(0))
        }
    }

    @Test fun `off racing a one shot claim prevents any post revoke start`() {
        configure(DiagnosticsController.DisclosureAction.CONTINUE_WITHOUT)
        controller.reportIssue(DiagnosticsReport.FeedbackLabel.MISSED, null, true)
        clock.now = System.currentTimeMillis()
        val latch = java.util.concurrent.CountDownLatch(1)
        val pool = java.util.concurrent.Executors.newFixedThreadPool(2)
        try {
            val claim = pool.submit<DiagnosticsController.ReportClaim?> { latch.await(); controller.claimNextReport() }
            val revoke = pool.submit { latch.await(); controller.setSharing(false) }
            latch.countDown()
            val result = claim.get()
            revoke.get()
            if (result != null) assertFalse(controller.canStartClaim(result))
            assertNull(controller.claimNextReport())
            assertEquals(0, count("outbox"))
            assertEquals(1, count("receipts"))
        } finally {
            pool.shutdownNow()
        }
    }

    @Test fun `one shot fails closed if native expected origin changes`() {
        configure(DiagnosticsController.DisclosureAction.CONTINUE_WITHOUT)
        controller.reportIssue(DiagnosticsReport.FeedbackLabel.MISSED, null, true)
        clock.now = System.currentTimeMillis()
        val claim = requireNotNull(controller.claimNextReport())
        controller = DiagnosticsController(db, "https://other.example", Executor { queued.add(it) }, clock) { header() }
        assertFalse(controller.canStartClaim(claim))
        assertNull(controller.claimNextReport())
        assertFalse(controller.getState().sharingPreference)
        assertEquals(1, count("receipts"))
    }
}
