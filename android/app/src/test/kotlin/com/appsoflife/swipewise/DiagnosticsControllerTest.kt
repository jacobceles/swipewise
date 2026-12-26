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
        controller = DiagnosticsController(database, origin, writer) { header() }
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

    /** Every report's content, oldest first. */
    private fun allReports(): List<org.json.JSONObject> =
        database.readableDatabase.rawQuery("SELECT payload FROM outbox ORDER BY rowid", null).use {
            buildList { while (it.moveToNext()) add(org.json.JSONObject(String(it.getBlob(0), Charsets.UTF_8)).getJSONObject("content")) }
        }

    // The Dec 21 report said build 63, but build 62 had recorded 38 of its 45 checks.
    @Test fun `after an update each check is reported under the version that recorded it`() {
        controller = DiagnosticsController(database, origin, writer) { header() }
        configure(DiagnosticsController.DisclosureAction.CONTINUE_WITH)
        completeAttempt(1)
        completeAttempt(2)
        drain()
        val updated = header().copy(appBuild = 40, arrivalPolicyVersion = 2)
        controller = DiagnosticsController(database, origin, writer) { updated }
        completeAttempt(3)
        observe()
        drain()

        assertEquals(2, controller.freezePendingReports(updated))

        val (old, new) = allReports()
        assertEquals(listOf(39, 1, 2), listOf(old.getInt("appBuild"), old.getInt("arrivalPolicyVersion"), old.getJSONArray("attempts").length()))
        assertEquals(listOf(40, 2, 1), listOf(new.getInt("appBuild"), new.getInt("arrivalPolicyVersion"), new.getJSONArray("attempts").length()))
        // The setup state is the sending build's, so it goes only with that build's checks.
        assertEquals("unknown", old.getJSONObject("health").getString("registration"))
        assertEquals("registered", new.getJSONObject("health").getString("registration"))
        assertEquals(0, count("attempts"))
    }

    @Test fun `a new policy on the same build number is a different version`() {
        controller = DiagnosticsController(database, origin, writer) { header() }
        configure(DiagnosticsController.DisclosureAction.CONTINUE_WITH)
        completeAttempt(1)
        drain()
        assertEquals(1, controller.freezePendingReports(header().copy(arrivalPolicyVersion = 2)))
        assertEquals(1, allReports().single().getInt("arrivalPolicyVersion"))
    }

    @Test fun `a problem report names the version of the check it links to, or else the app's own`() {
        controller = DiagnosticsController(database, origin, writer) { header() }
        configure(DiagnosticsController.DisclosureAction.CONTINUE_WITH)
        completeAttempt(1)
        drain()
        val updated = header().copy(appBuild = 40)
        controller = DiagnosticsController(database, origin, writer) { updated }
        completeAttempt(2)
        drain()
        val oldRow = database.readableDatabase.rawQuery("SELECT id FROM attempts WHERE token=1", null)
            .use { it.moveToFirst(); it.getLong(0) }

        controller.reportIssue(DiagnosticsReport.FeedbackLabel.MISSED, null, false)
        controller.reportIssue(DiagnosticsReport.FeedbackLabel.LATE, null, false, oldRow)

        val (unlinked, linked) = allReports()
        assertEquals(40, unlinked.getInt("appBuild"))
        assertEquals(1, unlinked.getJSONArray("attempts").length())
        assertEquals(39, linked.getInt("appBuild"))
        assertEquals(linked.getJSONArray("attempts").getJSONObject(0).getString("attemptId"),
            linked.getJSONObject("feedback").getString("attemptId"))
    }

    // Policy 9: whether an alert was followed by car speed, and how soon, labels red lights
    // and drive-bys without asking the user. Only the bucket of the gap is kept.
    @Test fun `a posted alert's departure is the first car-speed fix after it`() {
        val clock = FakeClaimClock()
        controller = DiagnosticsController(database, origin, writer, clock) { header() }
        configure(DiagnosticsController.DisclosureAction.CONTINUE_WITH)
        fun alert(token: Long, posted: Boolean = true) {
            controller.beginAttempt(token, start())
            controller.finishAttempt(token, DiagnosticsReport.Outcome.VERIFIED,
                if (posted) DiagnosticsReport.Notification.SUBMITTED else DiagnosticsReport.Notification.NOT_ATTEMPTED)
            drain()
        }
        alert(1)
        alert(2, posted = false)
        clock.advance(90_000L)
        controller.observeCarSpeed(clock.now - 5_000L, 1, 1L) // 85 s after alert 1
        controller.observeCarSpeed(clock.now, 1, 1L) // only the first counts
        drain()
        alert(3)
        controller.observeCarSpeed(clock.now - 1_000L, 1, 1L) // sampled before alert 3 was posted
        drain()
        clock.advance(DiagnosticsReport.CarSpeedGap.WINDOW_MS + 1_000L)
        controller.observeCarSpeed(clock.now, 1, 1L) // alert 3's window is over
        drain()
        alert(4) // window still open at the freeze
        val attempts = frozenContent(requireNotNull(freeze())).getJSONArray("attempts")
        val departures = (0 until attempts.length()).map { attempts.getJSONObject(it).optString("departureBucket", "absent") }
        assertEquals(listOf("m1_3", "absent", "none", "absent"), departures)
    }

    // Policy 10: how long the phone stayed after an alert labels it without a tap; a red
    // light is left within a minute, a real stop is not.
    @Test fun `a posted alert's stay is the first time it is seen leaving after it`() {
        val clock = FakeClaimClock()
        controller = DiagnosticsController(database, origin, writer, clock) { header() }
        configure(DiagnosticsController.DisclosureAction.CONTINUE_WITH)
        fun alert(token: Long, posted: Boolean = true) {
            controller.beginAttempt(token, start())
            controller.finishAttempt(token, DiagnosticsReport.Outcome.VERIFIED,
                if (posted) DiagnosticsReport.Notification.SUBMITTED else DiagnosticsReport.Notification.NOT_ATTEMPTED)
            drain()
        }
        alert(1)
        alert(2, posted = false)
        clock.advance(45_000L)
        controller.observeStay(clock.now - 5_000L) // 40 s after alert 1
        controller.observeStay(clock.now) // only the first counts
        drain()
        alert(3)
        controller.observeStay(clock.now - 1_000L) // left before alert 3 was posted
        drain()
        clock.advance(DiagnosticsReport.CarSpeedGap.WINDOW_MS + 1_000L)
        controller.observeStay(clock.now) // alert 3's window is over
        drain()
        alert(4) // window still open at the freeze
        val attempts = frozenContent(requireNotNull(freeze())).getJSONArray("attempts")
        val stays = (0 until attempts.length()).map { attempts.getJSONObject(it).optString("stayBucket", "absent") }
        assertEquals(listOf("s30_60", "absent", "none", "absent"), stays)
    }

    // Policy 12: an alert withdrawn by a car-speed departure is a red light or a drive-by.
    @Test fun `a posted alert is healed when withdrawn at car speed, false when it ended otherwise or aged out`() {
        val clock = FakeClaimClock()
        controller = DiagnosticsController(database, origin, writer, clock) { header() }
        configure(DiagnosticsController.DisclosureAction.CONTINUE_WITH)
        fun alert(token: Long, posted: Boolean = true) {
            controller.beginAttempt(token, start())
            controller.finishAttempt(token, DiagnosticsReport.Outcome.VERIFIED,
                if (posted) DiagnosticsReport.Notification.SUBMITTED else DiagnosticsReport.Notification.NOT_ATTEMPTED)
        }
        alert(1); controller.observeHealed(1, true, clock.now)
        alert(2); controller.observeHealed(2, false, clock.now); controller.observeHealed(2, true, clock.now) // the first ending counts
        alert(3, posted = false); controller.observeHealed(3, true, clock.now)
        alert(4); alert(5)
        drain()
        controller.observeHealed(5, true, clock.now - 1_000L) // sampled before alert 5 was posted
        clock.advance(DiagnosticsReport.CarSpeedGap.WINDOW_MS + 5_000L)
        // The departure's sample time decides, not when the writer got to it.
        controller.observeHealed(4, true, clock.now - 10_000L) // sampled inside alert 4's half hour
        controller.observeHealed(5, true, clock.now) // too late: its window is over
        alert(6) // window still open at the freeze
        drain()
        val attempts = frozenContent(requireNotNull(freeze())).getJSONArray("attempts")
        val healed = (0 until attempts.length()).map { attempts.getJSONObject(it).opt("healed")?.toString() ?: "absent" }
        assertEquals(listOf("true", "false", "absent", "true", "false", "absent"), healed)
    }

    // Policy 16: how the buzz of an alert posted silently ended.
    private fun silentAlert(token: Long) {
        controller.beginAttempt(token, start())
        controller.observeBuzz(token, DiagnosticsReport.Buzz.PENDING)
        controller.finishAttempt(token, DiagnosticsReport.Outcome.VERIFIED, DiagnosticsReport.Notification.SUBMITTED)
    }
    private fun buzzes() = allReports().map { report ->
        val attempts = report.getJSONArray("attempts")
        (0 until attempts.length()).map { attempts.getJSONObject(it).optString("buzz", "absent") }
    }

    @Test fun `a buzz has one ending, and only an alert posted silently has any`() {
        controller = DiagnosticsController(database, origin, writer) { header() }
        configure(DiagnosticsController.DisclosureAction.CONTINUE_WITH)
        val endings = DiagnosticsReport.Buzz.entries - DiagnosticsReport.Buzz.PENDING
        endings.forEachIndexed { i, first ->
            silentAlert(i.toLong())
            controller.observeBuzz(i.toLong(), first)
            DiagnosticsReport.Buzz.entries.forEach { controller.observeBuzz(i.toLong(), it) }
        }
        controller.beginAttempt(90, start())
        controller.finishAttempt(90, DiagnosticsReport.Outcome.VERIFIED, DiagnosticsReport.Notification.SUBMITTED)
        endings.forEach { controller.observeBuzz(90, it) }
        drain()
        assertNotNull(freeze())
        assertEquals(listOf(listOf("buzzed", "buzzed_late", "withdrawn", "not_buzzed", "absent")), buzzes())
    }

    @Test fun `a report waits for the buzz, up to the alert's lifetime`() {
        val clock = FakeClaimClock()
        controller = DiagnosticsController(database, origin, writer, clock) { header() }
        configure(DiagnosticsController.DisclosureAction.CONTINUE_WITH)
        silentAlert(1); silentAlert(2)
        completeAttempt(3)
        drain()
        assertEquals("only what an upload sends", 1, controller.getState().pendingAttempts)
        freeze()
        clock.advance(60_000L)
        controller.observeBuzz(1, DiagnosticsReport.Buzz.BUZZED)
        drain()
        freeze()
        clock.advance(NotificationHelper.ARRIVAL_TTL_MS - 60_000L - 1L)
        assertNull("the lost one still waits", freeze())
        clock.advance(1L)
        freeze()
        assertEquals(listOf(listOf("absent"), listOf("buzzed"), listOf("pending")), buzzes())
        assertEquals(0, count("attempts"))
    }

    // Policy 12: how long the phone stayed in a store area that did not alert (a miss or a pass-by).
    @Test fun `an unalerted attempt's stay is the first reliable exit of its own store area`() {
        val clock = FakeClaimClock()
        controller = DiagnosticsController(database, origin, writer, clock) { header() }
        configure(DiagnosticsController.DisclosureAction.CONTINUE_WITH)
        fun attempt(token: Long, posted: Boolean = false, finish: Boolean = true) {
            controller.beginAttempt(token, start().copy(fenceKey = "k$token"))
            if (finish) controller.finishAttempt(token, if (posted) DiagnosticsReport.Outcome.VERIFIED
                else DiagnosticsReport.Outcome.REJECTED_MOTION,
                if (posted) DiagnosticsReport.Notification.SUBMITTED else DiagnosticsReport.Notification.NOT_ATTEMPTED)
        }
        attempt(1)
        attempt(2)
        attempt(3, posted = true)
        attempt(6, finish = false)
        drain()
        clock.advance(45_000L)
        controller.observeUnalertedStay(setOf("k1", "k3", "k6"), clock.now - 5_000L) // 40 s after they started
        controller.observeUnalertedStay(setOf("k1"), clock.now) // only the first counts
        controller.fencesRemoved(setOf("k2")) // its store area was replaced: never resolved
        controller.finishAttempt(6, DiagnosticsReport.Outcome.VERIFIED, DiagnosticsReport.Notification.SUBMITTED)
        drain()
        // An alerted attempt keeps neither its store-area hash nor a stay seen while it was checking.
        database.readableDatabase.rawQuery("SELECT fence_key, unalerted_stay FROM attempts WHERE token IN (3, 6)", null).use {
            while (it.moveToNext()) assertTrue(it.isNull(0) && it.isNull(1))
        }
        attempt(4)
        drain()
        clock.advance(DiagnosticsReport.CarSpeedGap.WINDOW_MS + 1_000L)
        attempt(5) // window still open at the freeze
        drain()
        val attempts = frozenContent(requireNotNull(freeze())).getJSONArray("attempts")
        val stays = (0 until attempts.length()).map { attempts.getJSONObject(it).optString("unalertedStayBucket", "absent") }
        // Tokens in insert order: 1, 2, 3, 6, 4, 5.
        assertEquals(listOf("s30_60", "absent", "absent", "absent", "none", "absent"), stays)
    }

    @Test fun `removing every store area stops every open unalerted stay`() {
        val clock = FakeClaimClock()
        controller = DiagnosticsController(database, origin, writer, clock) { header() }
        configure(DiagnosticsController.DisclosureAction.CONTINUE_WITH)
        controller.beginAttempt(1, start().copy(fenceKey = "k1"))
        controller.finishAttempt(1, DiagnosticsReport.Outcome.REJECTED_MOTION, DiagnosticsReport.Notification.NOT_ATTEMPTED)
        controller.allFencesRemoved()
        drain()
        clock.advance(DiagnosticsReport.CarSpeedGap.WINDOW_MS + 1_000L)
        val attempts = frozenContent(requireNotNull(freeze())).getJSONArray("attempts")
        assertEquals("absent", attempts.getJSONObject(0).optString("unalertedStayBucket", "absent"))
    }

    @Test fun `policy 10 bucket boundaries`() {
        assertEquals(DiagnosticsReport.FixSpeed.MPS1_2, DiagnosticsReport.FixSpeed.of(2f))
        assertEquals(DiagnosticsReport.FixSpeed.MPS2_5, DiagnosticsReport.FixSpeed.of(2.01f))
        assertEquals(DiagnosticsReport.FixSpeed.MPS2_5, DiagnosticsReport.FixSpeed.of(5f))
        assertEquals(DiagnosticsReport.FixSpeed.MPS5_8, DiagnosticsReport.FixSpeed.of(7.99f))
        assertEquals(DiagnosticsReport.FixSpeed.OVER8, DiagnosticsReport.FixSpeed.of(DiagnosticsReport.CarSpeedGap.CAR_SPEED_MPS)) // car speed is over8
        assertEquals(DiagnosticsReport.NearestStore.M0_15, DiagnosticsReport.NearestStore.of(15.0))
        assertEquals(DiagnosticsReport.NearestStore.M15_25, DiagnosticsReport.NearestStore.of(25.0))
        assertEquals(DiagnosticsReport.NearestStore.M25_35, DiagnosticsReport.NearestStore.of(35.0))
        assertEquals(DiagnosticsReport.NearestStore.M35_60, DiagnosticsReport.NearestStore.of(35.1))
        assertEquals(DiagnosticsReport.Stay.S0_30, DiagnosticsReport.Stay.of(30_000L))
        assertEquals(DiagnosticsReport.Stay.S30_60, DiagnosticsReport.Stay.of(60_000L))
        assertEquals(DiagnosticsReport.Stay.M1_3, DiagnosticsReport.Stay.of(180_000L))
        assertEquals(DiagnosticsReport.Stay.M3_10, DiagnosticsReport.Stay.of(600_000L))
        assertEquals(DiagnosticsReport.Stay.M10_30, DiagnosticsReport.Stay.of(DiagnosticsReport.CarSpeedGap.WINDOW_MS))
        assertEquals(DiagnosticsReport.Stay.NONE, DiagnosticsReport.Stay.of(DiagnosticsReport.CarSpeedGap.WINDOW_MS + 1))
        assertEquals(DiagnosticsReport.Stay.NONE, DiagnosticsReport.Stay.of(-1L))
        assertEquals(DiagnosticsReport.FenceRadius.M0_100, DiagnosticsReport.FenceRadius.of(100f))
        assertEquals(DiagnosticsReport.FenceRadius.M100_150, DiagnosticsReport.FenceRadius.of(150f))
        assertEquals(DiagnosticsReport.FenceRadius.OVER150, DiagnosticsReport.FenceRadius.of(180f))
        assertEquals(DiagnosticsReport.RunnerUpGap.NONE, DiagnosticsReport.RunnerUpGap.of(null))
        assertEquals(DiagnosticsReport.RunnerUpGap.M0_15, DiagnosticsReport.RunnerUpGap.of(15.0))
        assertEquals(DiagnosticsReport.RunnerUpGap.M15_35, DiagnosticsReport.RunnerUpGap.of(35.0))
        assertEquals(DiagnosticsReport.RunnerUpGap.OVER35, DiagnosticsReport.RunnerUpGap.of(35.1))
        // The values they replace are read-only now: stored rows from 1.0.44 still parse.
        val speeds = (0..3000).map { DiagnosticsReport.FixSpeed.of(it / 100f) }.toSet()
        assertFalse(DiagnosticsReport.FixSpeed.OVER2 in speeds)
        val distances = (0..1000).map { DiagnosticsReport.NearestStore.of(it / 10.0) }.toSet()
        assertFalse(DiagnosticsReport.NearestStore.M15_35 in distances)
        val accuracies = (1..300).map { ArrivalObserver.accuracyBucket(android.location.Location("t").apply { accuracy = it / 2f }) }.toSet()
        assertFalse(DiagnosticsReport.FixAccuracy.M0_25 in accuracies)
    }

    @Test fun `car speed bucket boundaries`() {
        val min = 60_000L
        assertEquals(DiagnosticsReport.CarSpeedGap.S0_60, DiagnosticsReport.CarSpeedGap.of(0L))
        assertEquals(DiagnosticsReport.CarSpeedGap.S0_60, DiagnosticsReport.CarSpeedGap.of(min))
        assertEquals(DiagnosticsReport.CarSpeedGap.M1_3, DiagnosticsReport.CarSpeedGap.of(min + 1))
        assertEquals(DiagnosticsReport.CarSpeedGap.M3_10, DiagnosticsReport.CarSpeedGap.of(3 * min + 1))
        assertEquals(DiagnosticsReport.CarSpeedGap.M10_30, DiagnosticsReport.CarSpeedGap.of(30 * min))
        assertEquals(DiagnosticsReport.CarSpeedGap.NONE, DiagnosticsReport.CarSpeedGap.of(30 * min + 1))
        assertEquals(DiagnosticsReport.CarSpeedGap.NONE, DiagnosticsReport.CarSpeedGap.of(-1L))
        assertEquals(DiagnosticsReport.StoreApproach.CLOSER, DiagnosticsReport.StoreApproach.of(40.0, 29.0))
        assertEquals(DiagnosticsReport.StoreApproach.SAME, DiagnosticsReport.StoreApproach.of(40.0, 30.0))
        assertEquals(DiagnosticsReport.StoreApproach.SAME, DiagnosticsReport.StoreApproach.of(40.0, 50.0))
        assertEquals(DiagnosticsReport.StoreApproach.FARTHER, DiagnosticsReport.StoreApproach.of(40.0, 51.0))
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
        val map = controller.getState().toMap()
        assertEquals(
            setOf("sharingPreference", "disclosureRequired", "effectiveCollection", "blockedReason",
                "pendingAttempts", "pendingReports", "deletionReceipts", "deletionStatus",
                "lastUpload"),
            map.keys,
        )
        assertEquals(mapOf("state" to "idle", "finishedAt" to null, "failureReason" to null), map["lastUpload"])
        assertTrue(File(context.noBackupFilesDir, "diagnostics-v1.db").exists())
        assertFalse(context.getDatabasePath("diagnostics-v1.db").exists())
    }

    @Test fun `explicit off survives configure and process-style reopen`() {
        configure(DiagnosticsController.DisclosureAction.CONTINUE_WITHOUT)
        assertEquals("off", configure(DiagnosticsController.DisclosureAction.CONTINUE_WITH, true).blockedReason)
        database.close()
        database = DiagnosticsDatabase(context)
        controller = DiagnosticsController(database, origin, writer) { header() }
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
        controller = DiagnosticsController(database, origin, writer) { header() }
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
        controller = DiagnosticsController(database, origin, writer) { header() }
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
        controller = DiagnosticsController(database, origin, Executor { synchronized(submitted) { submitted.add(it) } }) { header() }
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

    @Test fun `a claim rolls back if its receipt marker cannot persist`() {
        val clock = FakeClaimClock()
        claimController(clock)
        database.writableDatabase.execSQL(
            "CREATE TRIGGER reject_claim BEFORE UPDATE OF sent ON receipts BEGIN SELECT RAISE(ABORT, 'test'); END",
        )
        assertThrows(android.database.SQLException::class.java) { controller.claimNextReport() }
        assertEquals(0, count("receipts WHERE sent=1"))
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
            put("expires_at", clock.now + 60_000); put("payload", byteArrayOf(1))
        })
        db.insertOrThrow("receipts", null, ContentValues().apply {
            put("report_id", id); put("capability", ByteArray(32))
            put("retain_until", clock.now + 93L * 24 * 60 * 60 * 1000)
        })
        assertNull(controller.claimNextReport())
    }

    @Test fun `live unfinished attempt waits for deadline then freezes incomplete after restart`() {
        val clock = FakeClaimClock()
        controller = DiagnosticsController(database, origin, writer, clock) { header() }
        configure(DiagnosticsController.DisclosureAction.CONTINUE_WITH)
        controller.beginAttempt(123, start().copy(deadlineElapsedMillis = clock.uptime + 5000))
        drain()
        controller = DiagnosticsController(database, origin, writer, clock) { header() }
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
        controller = DiagnosticsController(database, origin, writer, clock) { header() }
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
        controller = DiagnosticsController(database, origin, writer, clock) { header() }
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
        controller = DiagnosticsController(database, origin, writer, clock) { header() }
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

    @Test fun `alert report health carries the last registration, and a driving deferral keeps the fence state`() {
        configure(DiagnosticsController.DisclosureAction.CONTINUE_WITH)
        val ok = DiagnosticsReport.RegistrationHealth(DiagnosticsReport.RegistrationTrigger.BOUNDARY, DiagnosticsReport.RegistrationOutcome.OK_SEARCH,
            DiagnosticsReport.Coverage.M150_300, DiagnosticsReport.RegistrationFix.FRESH)
        controller.observeHealth(DiagnosticsController.Discovery.AVAILABLE, DiagnosticsController.Registration.REGISTERED,
            DiagnosticsController.Cache.MISS, false, ok)
        drain()
        var health = frozenContent(freeze()!!).getJSONObject("health")
        assertEquals("boundary", health.getString("registrationTrigger"))
        assertEquals("ok_search", health.getString("registrationOutcome"))
        assertEquals("m150_300", health.getString("coverageBucket"))
        assertEquals("fresh", health.getString("registrationFix"))

        controller.observeHealth(DiagnosticsController.Discovery.AVAILABLE, DiagnosticsController.Registration.REGISTERED,
            DiagnosticsController.Cache.MISS, false, ok)
        controller.observeRegistration(DiagnosticsReport.RegistrationHealth(DiagnosticsReport.RegistrationTrigger.PERIODIC, DiagnosticsReport.RegistrationOutcome.DEFERRED_DRIVING))
        drain()
        assertEquals(1, count("health_events"))
        health = frozenContent(freeze()!!).getJSONObject("health")
        assertEquals("available", health.getString("discovery"))
        assertEquals("registered", health.getString("registration"))
        assertEquals("periodic", health.getString("registrationTrigger"))
        assertEquals("deferred_driving", health.getString("registrationOutcome"))
        assertFalse(health.has("coverageBucket"))
        assertFalse(health.has("registrationFix"))

        // No registration seen this window: the fence state stays unknown.
        controller.observeRegistration(DiagnosticsReport.RegistrationHealth(DiagnosticsReport.RegistrationTrigger.BOOT, DiagnosticsReport.RegistrationOutcome.DEFERRED_DRIVING))
        drain()
        health = frozenContent(freeze()!!).getJSONObject("health")
        assertEquals("unknown", health.getString("discovery"))
        assertEquals("boot", health.getString("registrationTrigger"))

        // A summary without registration facts sends none.
        observe()
        drain()
        health = frozenContent(freeze()!!).getJSONObject("health")
        assertFalse(health.has("registrationTrigger"))
        assertFalse(health.has("registrationOutcome"))

        // Sharing off: nothing is kept.
        controller.setSharing(false)
        controller.observeRegistration(DiagnosticsReport.RegistrationHealth(DiagnosticsReport.RegistrationTrigger.BOOT, DiagnosticsReport.RegistrationOutcome.DEFERRED_DRIVING))
        drain()
        assertEquals(0, count("health_events"))
    }

    @Test fun `registration counters ride the next alert report, reset when packaged and expire after 48 h`() {
        val clock = FakeClaimClock()
        controller = DiagnosticsController(database, origin, writer, clock) { header() }
        configure(DiagnosticsController.DisclosureAction.CONTINUE_WITH)
        val start = clock.now
        repeat(3) { controller.countRegistration(DiagnosticsController.RegistrationCount.BOUNDARY_EXIT) }
        controller.countRegistration(DiagnosticsController.RegistrationCount.VEHICLE_EXIT)
        drain()
        clock.now += 10 * 60 * 60 * 1000L
        // A window that only has counters is still packaged, and its first counter sets the expiry.
        var id = requireNotNull(freeze())
        var summary = frozenContent(id).getJSONObject("health").getJSONObject("registrationSummary")
        assertEquals(mapOf("ok" to "none", "partial" to "none", "deferredDriving" to "none", "failed" to "none",
            "boundaryExits" to "c3_5", "vehicleExits" to "c1_2"), summary.keys().asSequence().associateWith { summary.getString(it) })
        database.readableDatabase.rawQuery("SELECT expires_at FROM outbox WHERE report_id=?", arrayOf(id)).use {
            assertTrue(it.moveToFirst())
            assertEquals(start + 48L * 60 * 60 * 1000, it.getLong(0))
        }
        assertEquals(0, count("registration_counters"))
        assertNull(freeze())

        // Registration outcomes count themselves; a driving deferral counts as deferred.
        fun registered(outcome: DiagnosticsReport.RegistrationOutcome) = controller.observeHealth(
            DiagnosticsController.Discovery.AVAILABLE, DiagnosticsController.Registration.REGISTERED,
            DiagnosticsController.Cache.MISS, false,
            DiagnosticsReport.RegistrationHealth(DiagnosticsReport.RegistrationTrigger.APP, outcome))
        registered(DiagnosticsReport.RegistrationOutcome.OK_CACHE)
        registered(DiagnosticsReport.RegistrationOutcome.OK_SEARCH)
        registered(DiagnosticsReport.RegistrationOutcome.PARTIAL)
        registered(DiagnosticsReport.RegistrationOutcome.FAILED_PLACES)
        controller.observeRegistration(DiagnosticsReport.RegistrationHealth(DiagnosticsReport.RegistrationTrigger.PERIODIC,
            DiagnosticsReport.RegistrationOutcome.DEFERRED_DRIVING))
        // A health summary without registration facts counts nothing.
        observe()
        drain()
        summary = frozenContent(freeze()!!).getJSONObject("health").getJSONObject("registrationSummary")
        assertEquals(listOf("c1_2", "c1_2", "c1_2", "c1_2", "none", "none"),
            listOf("ok", "partial", "deferredDriving", "failed", "boundaryExits", "vehicleExits").map { summary.getString(it) })
        assertEquals("c1_2", summary.getString("ok"))

        // Older than 48 h: pruned. The bucket saturates, so rows stop at 16 per kind.
        controller.countRegistration(DiagnosticsController.RegistrationCount.BOUNDARY_EXIT)
        drain()
        clock.now += 48L * 60 * 60 * 1000 + 1
        repeat(20) { controller.countRegistration(DiagnosticsController.RegistrationCount.VEHICLE_EXIT) }
        drain()
        assertEquals(16, count("registration_counters"))
        summary = frozenContent(freeze()!!).getJSONObject("health").getJSONObject("registrationSummary")
        assertEquals("none", summary.getString("boundaryExits"))
        assertEquals("over15", summary.getString("vehicleExits"))

        // An alert report without counters has no summary.
        observe()
        drain()
        assertFalse(frozenContent(freeze()!!).getJSONObject("health").has("registrationSummary"))

        // Sign-out clears them, and nothing is counted while collection is off.
        controller.countRegistration(DiagnosticsController.RegistrationCount.BOUNDARY_EXIT)
        drain()
        assertEquals(1, count("registration_counters"))
        controller.revokeForSignOut()
        assertEquals(0, count("registration_counters"))
        assertFalse(controller.mayRecord())
        controller.countRegistration(DiagnosticsController.RegistrationCount.BOUNDARY_EXIT)
        drain()
        assertEquals(0, count("registration_counters"))
    }

    @Test fun `registration counters are not kept with sharing off`() {
        configure(DiagnosticsController.DisclosureAction.CONTINUE_WITH)
        controller.setSharing(false)
        controller.countRegistration(DiagnosticsController.RegistrationCount.VEHICLE_EXIT)
        drain()
        assertEquals(0, count("registration_counters"))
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
        controller = DiagnosticsController(database, origin, writer, clock) { header() }
        controller.setSending(true)
        assertEquals("sending", controller.getState().lastUpload.state)
        controller.setSending(false)
        controller.recordUpload(DiagnosticsController.FailureReason.OFFLINE)
        controller = DiagnosticsController(database, origin, writer, clock) { header() }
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

    // The app confirms an on choice at every start (startDiagnostics), so a bump
    // never prompts: native only discards what was collected under the old text.
    @Test fun `a disclosure bump keeps an on choice and the app confirms it again`() {
        configure(DiagnosticsController.DisclosureAction.CONTINUE_WITH)
        observe()
        drain()
        val bumped = controller.configure(2, origin, DiagnosticsController.DisclosureAction.NONE)
        assertTrue(bumped.sharingPreference) // not silently lost
        assertTrue(bumped.disclosureRequired)
        assertFalse(bumped.toMap().containsKey("reconfirmRequired"))
        assertEquals(0, count("health_events")) // collected under the old disclosure
        val confirmed = controller.configure(2, origin, DiagnosticsController.DisclosureAction.CONTINUE_WITH)
        assertTrue(confirmed.effectiveCollection)
        assertFalse(confirmed.disclosureRequired)
        observe()
        drain()
        assertEquals(1, count("health_events"))
    }

    @Test fun `a disclosure bump keeps an off choice off`() {
        configure(DiagnosticsController.DisclosureAction.CONTINUE_WITH)
        controller.setSharing(false)
        val bumped = controller.configure(2, origin, DiagnosticsController.DisclosureAction.NONE)
        assertFalse(bumped.sharingPreference)
        assertEquals("off", bumped.blockedReason)
    }

    /** A finished attempt row of another generation, as left on a phone by an older build. */
    private fun insertStranded(generation: Long, token: Long) {
        database.writableDatabase.execSQL(
            "INSERT INTO attempts (token, generation, captured_at, summary, outcome, notification, finished) " +
                "VALUES (?,?,?,'{}','verified','not_attempted',1)",
            arrayOf<Any>(token, generation, System.currentTimeMillis()),
        )
    }
    private fun generation(): Long = database.readableDatabase
        .rawQuery("SELECT generation FROM authorization WHERE id=1", null).use { it.moveToFirst(); it.getLong(0) }

    // Field bug (1.0.28): "3 alert checks waiting", Send now, "All reports sent", still 3.
    @Test fun `waiting counts exactly what an upload sends and a run clears it`() {
        controller = DiagnosticsController(database, origin, writer) { header() }
        configure(DiagnosticsController.DisclosureAction.CONTINUE_WITH)
        completeAttempt(1)
        completeAttempt(2)
        controller.beginAttempt(3, start()) // in progress: sent once it finishes
        drain()
        insertStranded(generation() - 1, 4)
        assertEquals(2, controller.getState().pendingAttempts)
        assertTrue(controller.freezePendingReports(header()) >= 1)
        assertEquals(2, controller.getState().pendingAttempts) // packaged, not yet sent
        upload()
        controller.recordUpload(null)
        val after = controller.getState()
        assertEquals("sent", after.lastUpload.state)
        assertEquals(0, after.pendingAttempts)
        assertEquals(0, after.pendingReports)
        // No stranded rows: only the in-progress attempt of this generation is kept.
        database.readableDatabase.rawQuery("SELECT token, generation, finished FROM attempts", null).use {
            assertTrue(it.moveToFirst())
            assertEquals(3, it.getLong(0)); assertEquals(generation(), it.getLong(1)); assertEquals(0, it.getInt(2))
            assertFalse(it.moveToNext())
        }
        // An upload with nothing new keeps the count at 0.
        assertEquals(0, controller.freezePendingReports(header()))
        upload()
        assertEquals(0, controller.getState().pendingAttempts)
        controller.finishAttempt(3, DiagnosticsReport.Outcome.VERIFIED, DiagnosticsReport.Notification.NOT_ATTEMPTED)
        drain()
        assertEquals(1, controller.getState().pendingAttempts)
    }

    @Test fun `an attempt outside the retention window is not waiting`() {
        configure(DiagnosticsController.DisclosureAction.CONTINUE_WITH)
        completeAttempt(1)
        drain()
        database.writableDatabase.execSQL("UPDATE attempts SET captured_at=?",
            arrayOf<Any>(System.currentTimeMillis() + 60 * 60 * 1000)) // a clock set back
        assertEquals(0, controller.getState().pendingAttempts)
    }

    @Test fun `claim marks the receipt sent and a retry resends the same report`() {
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
        // Lost response, 401 refresh, next run: the same report again.
        repeat(20) { assertEquals(claim.reportId, requireNotNull(controller.claimNextReport()).reportId) }
    }

    @Test fun `there is no daily limit so many consecutive runs all send`() {
        controller = DiagnosticsController(database, origin, writer) { header() }
        configure(DiagnosticsController.DisclosureAction.CONTINUE_WITH)
        repeat(30) { run ->
            completeAttempt(run.toLong())
            drain()
            if (run % 3 == 0) heavyAttempts(15, from = 1000 + run * 20) // some runs split
            assertTrue(controller.freezePendingReports(header()) >= 1)
            upload()
            assertEquals("run $run", 0, count("outbox"))
            assertEquals(DiagnosticsController.Sendable.NONE, controller.sendable())
        }
        assertFalse(controller.getState().toMap().containsKey("budgetRemaining"))
    }

    @Test fun `delete sent counts only reports that may be on the server`() {
        val clock = FakeClaimClock()
        claimController(clock)
        assertEquals(0, controller.getState().deletionReceipts) // frozen, never sent
        requireNotNull(controller.claimNextReport())
        assertEquals(1, controller.getState().deletionReceipts)
    }

}
