package com.appsoflife.swipewise

import android.content.Context
import android.content.Intent
import android.location.Location
import android.os.SystemClock
import com.appsoflife.swipewise.DiagnosticsReport.Outcome
import com.google.android.gms.location.ActivityTransition
import com.google.android.gms.location.DetectedActivity
import com.google.android.gms.location.Geofence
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
class ArrivalObserverTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val store get() = GeofenceMetadataStore(context)
    private val location = FakeLocationProvider()
    private val notifications = FakeNotificationPoster()
    private lateinit var diagnostics: AuthorizedDiagnosticsFixture
    private val meta = MerchantMeta("obs", listOf(
        MerchantOption("shop", "Shop", "Dining", "Card A", 3.0, lat = 40.0, lng = -74.0),
    ), lat = 40.0, lng = -74.0, radiusM = 100f, dwellSeconds = 60)

    @Before fun setUp() {
        diagnostics = AuthorizedDiagnosticsFixture(context) {
            val unknown = DiagnosticsReport.Availability.UNKNOWN
            DiagnosticsController.ReportHeader(39, 1, DiagnosticsReport.Manufacturer.GOOGLE, 34,
                DiagnosticsReport.Capabilities(unknown, unknown, DiagnosticsReport.LocationPermission.UNKNOWN,
                    unknown, unknown, unknown, unknown, unknown))
        }
        SystemClock.sleep(1_000_000L)
        BootIdentity.testBootCount = 1
        org.robolectric.Shadows.shadowOf(context as android.app.Application)
            .grantPermissions("android.permission.ACCESS_COARSE_LOCATION", "android.permission.ACCESS_FINE_LOCATION")
        GeofencePlugin.accountEpoch = 1
        store.clear()
        store.write(meta)
        ActivityState.clear(context)
        context.getSharedPreferences("swipewise_visit_lock", Context.MODE_PRIVATE).edit().clear().commit()
        location.install()
        DwellCheckReceiver.notificationPoster = notifications
    }

    @After fun tearDown() {
        ArrivalObserver.recorder = { DiagnosticsController.get(it) }
        ArrivalObserver.captureCapabilities = { DiagnosticsEnvironment.capture(it).capabilities }
        diagnostics.close()
        DwellAlarms.clearAll(context)
        BootIdentity.testBootCount = null
        location.uninstall()
        DwellCheckReceiver.notificationPoster = DefaultNotificationPoster
    }

    private fun fix(ageMillis: Long = 0, accuracy: Float = 12f) = Location("test").apply {
        latitude = 40.0
        longitude = -74.0
        this.accuracy = accuracy
        elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos() - ageMillis * 1_000_000L
    }

    /** ENTER with a fresh fix, survive the dwell, then a fresh in-fence check. */
    private fun arriveAndCheck(): DwellAttempt {
        val attempt = DwellAlarms.arm(context, "obs", 60, triggeringLocation = fix())!!
        SystemClock.sleep(60_000L)
        location.nextFix = fix()
        DwellCheckReceiver().onReceive(context, Intent(context, DwellCheckReceiver::class.java).apply {
            action = "com.appsoflife.swipewise.DWELL_CHECK:obs"
            putExtra("token", attempt.token)
        })
        location.settle()
        return attempt
    }

    /** Freezes the finished attempts into a report and returns its attempt projection. */
    private fun attempts(): org.json.JSONArray {
        val unknown = DiagnosticsReport.Availability.UNKNOWN
        DiagnosticsController.get(context).freezePendingReports(DiagnosticsController.ReportHeader(
            39, 1, DiagnosticsReport.Manufacturer.GOOGLE, 34, DiagnosticsReport.Capabilities(
                unknown, unknown, DiagnosticsReport.LocationPermission.UNKNOWN, unknown, unknown, unknown, unknown, unknown),
        ))
        return DiagnosticsDatabase(context).use { db ->
            db.readableDatabase.rawQuery("SELECT payload FROM outbox ORDER BY rowid DESC LIMIT 1", null).use {
                if (!it.moveToFirst()) org.json.JSONArray()
                else JSONObject(String(it.getBlob(0), Charsets.UTF_8)).getJSONObject("content").getJSONArray("attempts")
            }
        }
    }
    private fun events(attempt: JSONObject) = attempt.getJSONArray("events").let { a -> (0 until a.length()).map { a.getJSONObject(it) } }

    private fun rawCount(table: String) = DiagnosticsDatabase(context).use { db ->
        db.readableDatabase.rawQuery("SELECT COUNT(*) FROM $table", null).use { it.moveToFirst(); it.getInt(0) }
    }

    @Test fun `every dwell outcome maps explicitly`() {
        val expected = mapOf(
            DwellOutcome.POSTED to Outcome.VERIFIED,
            DwellOutcome.POSTED_APPROXIMATE to Outcome.APPROXIMATE,
            DwellOutcome.NO_META to Outcome.CANCELLED_INVALIDATED,
            DwellOutcome.OUTSIDE_FENCE to Outcome.REJECTED_OUTSIDE,
            DwellOutcome.NO_FIX_TIMEOUT to Outcome.REJECTED_NO_FIX,
            DwellOutcome.NO_FIX_NULL to Outcome.REJECTED_NO_FIX,
            DwellOutcome.NO_FIX_ERROR to Outcome.REJECTED_NO_FIX,
            DwellOutcome.NO_FIX_SECURITY to Outcome.REJECTED_SECURITY,
            DwellOutcome.INVALID_FIX to Outcome.REJECTED_INVALID,
            DwellOutcome.STALE_FIX to Outcome.REJECTED_STALE,
            DwellOutcome.MUTED to Outcome.SUPPRESSED_MUTED,
            DwellOutcome.MERCHANT_COOLDOWN to Outcome.SUPPRESSED_COOLDOWN,
            DwellOutcome.MOVING_RECHECK to Outcome.REJECTED_MOTION,
            DwellOutcome.COARSE_RECHECK to Outcome.REJECTED_COARSE,
            DwellOutcome.NOT_AT_STORE to Outcome.REJECTED_OUTSIDE,
            DwellOutcome.NOTIFICATIONS_OFF to Outcome.NOTIFICATIONS_DISABLED,
            DwellOutcome.SAME_VISIT to Outcome.SUPPRESSED_SAME_VISIT,
        )
        assertEquals(DwellOutcome.entries.toSet(), expected.keys)
        DwellOutcome.entries.forEach { assertEquals(it.name, expected.getValue(it), ArrivalObserver.outcomeOf(it)) }
    }

    @Test fun `buckets and completion follow the frozen boundaries`() {
        val now = SystemClock.elapsedRealtimeNanos()
        fun at(ageMs: Long) = Location("t").apply { elapsedRealtimeNanos = now - ageMs * 1_000_000L }
        assertEquals(DiagnosticsReport.FixAge.MISSING, ArrivalObserver.ageBucket(null, now))
        assertEquals(DiagnosticsReport.FixAge.FUTURE, ArrivalObserver.ageBucket(at(-1), now))
        assertEquals(DiagnosticsReport.FixAge.S0_15, ArrivalObserver.ageBucket(at(15_000), now))
        assertEquals(DiagnosticsReport.FixAge.S15_60, ArrivalObserver.ageBucket(at(15_001), now))
        assertEquals(DiagnosticsReport.FixAge.S60_120, ArrivalObserver.ageBucket(at(120_000), now))
        assertEquals(DiagnosticsReport.FixAge.OVER120, ArrivalObserver.ageBucket(at(120_001), now))
        assertEquals(DiagnosticsReport.FixAge.INVALID, ArrivalObserver.ageBucket(Location("t"), now))
        assertEquals(DiagnosticsReport.FixAccuracy.MISSING, ArrivalObserver.accuracyBucket(Location("t")))
        // Policy 7 splits the old over50 so a 60 m indoor fix is told apart from 400 m; upper bound inclusive.
        assertEquals(listOf(DiagnosticsReport.FixAccuracy.M10_25, DiagnosticsReport.FixAccuracy.M25_50,
            DiagnosticsReport.FixAccuracy.M25_50, DiagnosticsReport.FixAccuracy.M50_75,
            DiagnosticsReport.FixAccuracy.M50_75, DiagnosticsReport.FixAccuracy.M75_150,
            DiagnosticsReport.FixAccuracy.M75_150, DiagnosticsReport.FixAccuracy.OVER150),
            listOf(25f, 25.1f, 50f, 50.1f, 75f, 75.1f, 150f, 150.1f).map { ArrivalObserver.accuracyBucket(fix(accuracy = it)) })
        assertEquals(DiagnosticsReport.EntryQuality.STALE, ArrivalObserver.entryQuality(fix(ageMillis = 16_000), now))
        assertEquals(DiagnosticsReport.EntryQuality.COARSE, ArrivalObserver.entryQuality(fix(accuracy = 80f), now))
        val timeout = AcquisitionResult(null, AcquisitionEnd.TIMEOUT, false, AcquisitionSource.ACTIVE_UPDATE,
            CurrentLocationEnd.NULL, emptyList())
        assertEquals(DiagnosticsReport.AcquisitionCompletion.TIMEOUT, ArrivalObserver.completionOf(timeout))
        assertEquals(DiagnosticsReport.AcquisitionCompletion.ACTIVE_UPDATE,
            ArrivalObserver.completionOf(timeout.copy(end = AcquisitionEnd.SAMPLE, accepted = true)))
        assertNull(ArrivalObserver.completionOf(timeout.copy(end = AcquisitionEnd.SAMPLE, source = null)))
    }

    @Test fun `ENTER lag buckets follow their boundaries`() {
        val receipt = SystemClock.elapsedRealtimeNanos()
        fun lag(ms: Long) = ArrivalObserver.enterLagBucket(Location("t").apply {
            latitude = 40.0; longitude = -74.0; accuracy = 10f; elapsedRealtimeNanos = receipt - ms * 1_000_000L
        }, receipt)
        assertEquals(DiagnosticsReport.EnterLag.UNKNOWN, ArrivalObserver.enterLagBucket(null, receipt))
        assertEquals(DiagnosticsReport.EnterLag.UNKNOWN, ArrivalObserver.enterLagBucket(Location("t"), receipt))
        assertEquals(DiagnosticsReport.EnterLag.UNKNOWN, lag(-1))
        assertEquals(DiagnosticsReport.EnterLag.S0_15, lag(0))
        assertEquals(DiagnosticsReport.EnterLag.S0_15, lag(15_000))
        assertEquals(DiagnosticsReport.EnterLag.S15_30, lag(15_001))
        assertEquals(DiagnosticsReport.EnterLag.S15_30, lag(30_000))
        assertEquals(DiagnosticsReport.EnterLag.S30_60, lag(30_001))
        assertEquals(DiagnosticsReport.EnterLag.S30_60, lag(60_000))
        assertEquals(DiagnosticsReport.EnterLag.S60_120, lag(60_001))
        assertEquals(DiagnosticsReport.EnterLag.S60_120, lag(120_000))
        assertEquals(DiagnosticsReport.EnterLag.OVER120, lag(120_001))
    }

    @Test fun `ENTER event records only how late Android delivered it`() {
        for (entry in listOf(fix(ageMillis = 40_000), null)) {
            val attempt = DwellAlarms.arm(context, "obs", 60, triggeringLocation = entry)!!
            ArrivalObserver.cancelled(context, attempt, Outcome.CANCELLED_INVALIDATED)
            DwellAlarms.clearAll(context)
        }
        val next = DwellAlarms.arm(context, "obs", 60, nextDoor = true, triggeringLocation = fix(ageMillis = 40_000))!!
        ArrivalObserver.cancelled(context, next, Outcome.CANCELLED_INVALIDATED)
        val firstEvents = attempts().let { a -> (0 until a.length()).map { events(a.getJSONObject(it)).first() } }
        assertEquals(listOf("enter", "enter", "next_door"), firstEvents.map { it.getString("stage") })
        assertEquals("s30_60", firstEvents[0].getString("enterLagBucket"))
        assertEquals("unknown", firstEvents[1].getString("enterLagBucket"))
        assertFalse(firstEvents[2].has("enterLagBucket"))
        // No speed on the ENTER location, or no location: missing; never on a next-door check.
        assertEquals(listOf("missing", "missing"), firstEvents.take(2).map { it.getString("entrySpeedBucket") })
        assertFalse(firstEvents[2].has("entrySpeedBucket"))
        assertEquals(setOf("seq", "stage", "elapsedMs", "enterLagBucket", "entrySpeedBucket"), firstEvents[0].keys().asSequence().toSet())
    }

    @Test fun `ENTER event records the speed the ENTER location reported`() {
        val attempt = DwellAlarms.arm(context, "obs", 60, triggeringLocation = fix().apply { speed = 1.37f })!!
        ArrivalObserver.cancelled(context, attempt, Outcome.CANCELLED_INVALIDATED)
        DwellAlarms.clearAll(context)
        val next = DwellAlarms.arm(context, "obs", 60, nextDoor = true, triggeringLocation = fix().apply { speed = 1.37f })!!
        ArrivalObserver.cancelled(context, next, Outcome.CANCELLED_INVALIDATED)
        val firstEvents = attempts().let { a -> (0 until a.length()).map { events(a.getJSONObject(it)).first() } }
        assertEquals("mps1_2", firstEvents[0].getString("entrySpeedBucket"))
        assertFalse(firstEvents[1].has("entrySpeedBucket"))
    }

    @Test fun `acquisition result says how long after the ENTER its fix was taken`() {
        val attempt = DwellAlarms.arm(context, "obs", 60, triggeringLocation = fix())!!
        SystemClock.sleep(60_000L)
        location.nextFix = fix().apply { elapsedRealtimeNanos = attempt.entryReceiptNanos + 1_600_000_000L }
        check(attempt)
        assertEquals(1, notifications.postedMetas.size)
        // Direct results: 10 s after, exactly at and before the ENTER receipt, then a next-door check.
        for ((offsetMs, nextDoor) in listOf(10_000L to false, 0L to false, -1_000L to false, 1_600L to true)) {
            val armed = DwellAlarms.arm(context, "obs", 60, nextDoor = nextDoor, triggeringLocation = fix())!!
            ArrivalObserver.acquired(context, armed, SystemClock.elapsedRealtimeNanos(),
                fix().apply { elapsedRealtimeNanos = armed.entryReceiptNanos + offsetMs * 1_000_000L }, null)
            ArrivalObserver.cancelled(context, armed, Outcome.CANCELLED_INVALIDATED)
            DwellAlarms.clearAll(context)
        }
        val results = attempts().let { a -> (0 until a.length()).map { i ->
            events(a.getJSONObject(i)).single { it.getString("stage") == "acquisition_result" }
        } }
        assertEquals(listOf("s0_5", "s5_15", "pre_enter", "pre_enter"), results.take(4).map { it.getString("fixPostEnterBucket") })
        assertFalse(results[4].has("fixPostEnterBucket"))
    }

    @Test fun `JCPenney replay - approximate advice names the support it fell back on`() {
        store.write(meta.copy(dwellSeconds = 15))
        // A walking-pace, 58 m ENTER location: support for advice, too coarse to verify.
        val attempt = DwellAlarms.arm(context, "obs", 15,
            triggeringLocation = fix(ageMillis = 1_000, accuracy = 58f).apply { speed = 1.37f })!!
        assertNotNull(attempt.supportingObservation)
        SystemClock.sleep(15_000L)
        // The first check only ever sees a 59 m fix without speed, taken 154 ms after the ENTER.
        location.nextFix = fix(accuracy = 59f).apply { elapsedRealtimeNanos = attempt.entryReceiptNanos + 154_000_000L }
        check(attempt)
        val armed = DwellAlarms.getAttemptRaw(context, "obs")!!
        assertEquals(AttemptPhase.RECHECK_ARMED, armed.phase)
        SystemClock.sleep((armed.scheduledDueElapsedNanos - SystemClock.elapsedRealtimeNanos()) / 1_000_000L)
        location.nextFix = null
        receive(attempt.token, recheck = true)
        assertTrue(notifications.postedMetas.single().approximate)
        val recorded = attempts().getJSONObject(0)
        assertEquals("approximate", recorded.getString("outcome"))
        val fallback = events(recorded).single { it.getString("stage") == "fallback" }
        assertEquals("missing", fallback.getString("supportSpeedBucket"))
        assertEquals("s0_5", fallback.getString("supportPostEnterBucket"))
    }

    @Test fun `an unaccepted dense fix records how far it is from the ENTER fix`() {
        store.write(meta.copy(dense = true))
        // A fresh ENTER fix is the attempt's initial fix; a 20 s old one is only its ENTER observation.
        for (entryAgeMs in listOf(0L, 20_000L)) {
            val attempt = DwellAlarms.arm(context, "obs", 60, triggeringLocation = fix(ageMillis = entryAgeMs, accuracy = 15f))!!
            assertEquals(entryAgeMs == 0L, attempt.initialLat != null)
            assertNotNull(attempt.entryObservation)
            SystemClock.sleep(60_000L)
            // ~5 m north, taken 30 s after the ENTER: too old for the dense 15 s limit, never accepted,
            // and too rough to complete a pair.
            location.nextFix = fix(ageMillis = 30_000, accuracy = 30f).apply { latitude = 40.000045 }
            check(attempt)
            ArrivalObserver.cancelled(context, attempt, Outcome.CANCELLED_INVALIDATED)
            DwellAlarms.clearAll(context)
        }
        val decisions = attempts().let { a -> (0 until a.length()).map { i ->
            events(a.getJSONObject(i)).first { it.getString("stage") == "decision" }
        } }
        assertEquals(listOf("recheck_scheduled", "recheck_scheduled"), decisions.map { it.getString("outcome") })
        assertEquals(listOf("m0_10", "m0_10"), decisions.map { it.getString("displacementBucket") })
    }

    @Test fun `a return to a crowded place says which one it is`() {
        store.write(meta.copy(dense = true))
        for (round in 0..2) {
            val attempt = DwellAlarms.arm(context, "obs", 10, returnRound = round)!!
            ArrivalObserver.cancelled(context, attempt, Outcome.CANCELLED_INVALIDATED)
            DwellAlarms.clearAll(context)
        }
        val recorded = attempts()
        assertFalse(recorded.getJSONObject(0).has("returnRound"))
        assertEquals(listOf(1, 2), (1..2).map { recorded.getJSONObject(it).getInt("returnRound") })
    }

    @Test fun `a return to an ordinary store keeps its context and says it needs a fresh fix`() {
        for (round in 0..1) {
            val attempt = DwellAlarms.arm(context, "obs", 10, returnRound = round)!!
            ArrivalObserver.cancelled(context, attempt, Outcome.CANCELLED_INVALIDATED)
            DwellAlarms.clearAll(context)
        }
        val recorded = attempts()
        assertEquals(listOf("baseline balanced", "baseline fresh_required"), (0..1).map { i ->
            recorded.getJSONObject(i).let { "${it.getString("context")} ${it.getString("verificationMode")}" } })
        assertEquals(1, recorded.getJSONObject(1).getInt("returnRound"))
    }

    @Test fun `the attempt names where its fence context came from`() {
        store.write(meta.copy(contextSource = ContextSource.SEARCH))
        val searched = DwellAlarms.arm(context, "obs", 60, triggeringLocation = fix())!!
        ArrivalObserver.cancelled(context, searched, Outcome.CANCELLED_INVALIDATED)
        DwellAlarms.clearAll(context)
        store.write(meta)
        val legacy = DwellAlarms.arm(context, "obs", 60, triggeringLocation = fix())!!
        ArrivalObserver.cancelled(context, legacy, Outcome.CANCELLED_INVALIDATED)
        val recorded = attempts()
        assertEquals("search", recorded.getJSONObject(0).getString("contextSource"))
        assertFalse(recorded.getJSONObject(1).has("contextSource"))
    }

    @Test fun `verified post finishes one attempt with its timeline`() {
        val attempt = arriveAndCheck()
        assertEquals(1, notifications.postedMetas.size)
        val deadline = DiagnosticsDatabase(context).use { db ->
            db.readableDatabase.rawQuery("SELECT deadline_elapsed FROM attempts", null).use { it.moveToFirst(); it.getLong(0) }
        }
        assertEquals((attempt.deadlineElapsedNanos + 999_999) / 1_000_000 + 120_000, deadline)

        val recorded = attempts()
        assertEquals(1, recorded.length())
        val a = recorded.getJSONObject(0)
        assertEquals("verified", a.getString("outcome"))
        assertEquals("submitted", a.getString("notification"))
        assertFalse(a.getBoolean("incomplete"))
        assertEquals("baseline", a.getString("context"))
        assertEquals("balanced", a.getString("verificationMode"))
        assertEquals("compatible", a.getString("entryQuality"))
        assertEquals(60, a.getInt("effectiveDwellSeconds"))
        val events = events(a)
        assertEquals(listOf("enter", "arm", "alarm", "acquisition_result", "notification_submission", "decision"),
            events.map { it.getString("stage") })
        assertEquals(60_000, events[1].getInt("scheduledDelayMs"))
        assertEquals(60_000, events[2].getInt("elapsedMs"))
        assertEquals("initial", events[2].getString("check"))
        assertEquals("current", events[3].getString("acquisitionCompletion"))
        assertEquals("s0_15", events[3].getString("fixAgeBucket"))
        assertEquals("m10_25", events[3].getString("fixAccuracyBucket"))
        assertEquals("notification_submitted", events[4].getString("outcome"))
        assertEquals("verified", events[5].getString("outcome"))
        // The random attemptId (hex and dashes only) can contain "-74" by chance.
        val text = org.json.JSONObject(a.toString()).apply { remove("attemptId") }.toString()
        listOf(attempt.token.toString(), "obs", "shop", "Shop", "40.0", "-74").forEach { assertFalse(it, text.contains(it)) }

    }

    @Test fun `muted and same visit terminals finish without a submission`() {
        store.write(meta.copy(options = listOf(meta.primary.copy(muted = true))))
        arriveAndCheck()
        store.write(meta)
        arriveAndCheck() // posts
        arriveAndCheck() // same stay
        assertEquals(1, notifications.postedMetas.size)

        val recorded = attempts().let { a -> (0 until a.length()).map { a.getJSONObject(it) } }
        assertEquals(listOf("suppressed_muted", "verified", "suppressed_same_visit"), recorded.map { it.getString("outcome") })
        assertEquals(listOf("not_attempted", "submitted", "not_attempted"), recorded.map { it.getString("notification") })
        listOf(recorded[0], recorded[2]).forEach { a ->
            assertFalse(a.getBoolean("incomplete"))
            assertEquals(a.getString("outcome"), events(a).last().getString("outcome"))
            assertTrue(events(a).none { it.getString("stage") == "notification_submission" })
        }
    }

    @Test fun `sharing off records nothing`() {
        DiagnosticsController.get(context).setSharing(false)
        arriveAndCheck()
        assertEquals(1, notifications.postedMetas.size)
        assertEquals(0, rawCount("attempts"))
        assertEquals(0, rawCount("attempt_events"))
    }

    @Test fun `a throwing recorder does not change the arrival`() {
        var calls = 0
        ArrivalObserver.recorder = { calls++; throw IllegalStateException("recorder down") }
        val attempt = arriveAndCheck()
        assertTrue(calls > 0)
        assertEquals(1, notifications.postedMetas.size)
        assertNull(DwellAlarms.getAttemptRaw(context, attempt.geofenceId))
        assertEquals(listOf("shop"), VisitLock.read(context)!!.merchantIds)
    }

    @Test fun `capabilities are captured only when the recorder may record`() {
        var captures = 0
        val unknown = DiagnosticsReport.Availability.UNKNOWN
        ArrivalObserver.captureCapabilities = {
            captures++
            DiagnosticsReport.Capabilities(unknown, unknown, DiagnosticsReport.LocationPermission.UNKNOWN,
                unknown, unknown, unknown, unknown, unknown)
        }
        DiagnosticsController.get(context).setSharing(false)
        DwellAlarms.arm(context, "obs", 60, triggeringLocation = fix())
        assertEquals(0, captures)
        DwellAlarms.clearAll(context)
        DiagnosticsController.get(context).setSharing(true)
        DiagnosticsController.get(context).configure(1, "https://diagnostics.example",
            DiagnosticsController.DisclosureAction.CONTINUE_WITH)
        DwellAlarms.arm(context, "obs", 60, triggeringLocation = fix())
        assertEquals(1, captures)
    }

    @Test fun `expired only when the deadline truly passed on this boot`() {
        val attempt = DwellAlarms.arm(context, "obs", 60, triggeringLocation = fix())!!
        val late = attempt.deadlineElapsedNanos + DwellAlarms.OVERDUE_GRACE_NANOS + 1
        assertEquals(DiagnosticsReport.Outcome.EXPIRED, ArrivalObserver.invalidationOutcome(attempt, late, attempt.bootCount))
        assertEquals(DiagnosticsReport.Outcome.CANCELLED_INVALIDATED,
            ArrivalObserver.invalidationOutcome(attempt, attempt.deadlineElapsedNanos + 1, attempt.bootCount))
        assertEquals(DiagnosticsReport.Outcome.CANCELLED_INVALIDATED,
            ArrivalObserver.invalidationOutcome(attempt, late, attempt.bootCount + 1))
        assertEquals(DiagnosticsReport.Outcome.CANCELLED_INVALIDATED,
            ArrivalObserver.invalidationOutcome(attempt.copy(bootCount = BootIdentity.UNKNOWN_BOOT_COUNT), late,
                BootIdentity.UNKNOWN_BOOT_COUNT))
    }

    private fun decisions() = attempts().let { a -> (0 until a.length()).map { a.getJSONObject(it) } }
        .map { events(it).last { e -> e.getString("stage") == "decision" } }

    @Test fun `a verified decision records its stop proof, candidates and nearest store`() {
        arriveAndCheck()
        assertEquals(1, notifications.postedMetas.size)
        val decision = decisions().single()
        assertEquals("verified", decision.getString("outcome"))
        // The ENTER fix and this one, 60 s apart and still: two samples.
        assertEquals("two_sample", decision.getString("stopProof"))
        assertEquals("one", decision.getString("candidateCount"))
        assertFalse(decision.getBoolean("candidatesTruncated"))
        assertEquals("m0_15", decision.getString("nearestStoreBucket"))
        assertFalse(decision.has("motionRejectReason"))
        // No car speed seen; the ENTER fix was as close to the store as this one.
        assertEquals("none", decision.getString("lastCarSpeedBucket"))
        assertEquals("same", decision.getString("storeApproach"))
    }

    // Policy 9 (field case 2026-12, red lights): a check says how long ago the phone was last
    // at car speed and whether it moved toward the store since the attempt's earlier fix.
    @Test fun `a decision records the last car speed and whether it moved toward the store`() {
        // A car-speed fix 30 s before the ENTER: 90 s before the check.
        ArrivalObserver.sawFix(context, fix(ageMillis = 30_000).apply { speed = 12f }.observation())
        // ENTER ~67 m north of the store, then a check at the store.
        val attempt = DwellAlarms.arm(context, "obs", 60, triggeringLocation = fix().apply { latitude = 40.0006 })!!
        SystemClock.sleep(60_000L)
        location.nextFix = fix()
        check(attempt)
        ArrivalObserver.cancelled(context, attempt, Outcome.CANCELLED_INVALIDATED)
        val decision = decisions().single()
        assertEquals("m1_3", decision.getString("lastCarSpeedBucket"))
        assertEquals("closer", decision.getString("storeApproach"))
    }

    // Gemini review: on a cold start the controller has not read its state yet and still
    // records; a car-speed fix seen then must not be kept when diagnostics are off.
    @Test fun `a car-speed fix seen before a cold start knows diagnostics are off is not kept`() {
        DiagnosticsController.get(context).setSharing(false)
        val queued = mutableListOf<Runnable>()
        DiagnosticsDatabase(context).use { database ->
            val cold = DiagnosticsController(database, "https://diagnostics.example", java.util.concurrent.Executor { queued.add(it) })
            assertTrue(cold.mayRecord())
            ArrivalObserver.recorder = { cold }
            ArrivalObserver.sawFix(context, fix().apply { speed = 12f }.observation())
            while (queued.isNotEmpty()) queued.removeAt(0).run()
        }
        assertEquals(DiagnosticsReport.CarSpeedGap.NONE, ArrivalObserver.lastCarSpeed(context, SystemClock.elapsedRealtimeNanos()))
    }

    @Test fun `the attempt names its fence size and the decision how far the next store is`() {
        // A second store ~22 m north of the first; the fix is at the first.
        store.write(meta.copy(radiusM = 180f, options = meta.options + meta.primary.copy(
            merchantId = "next", name = "Next", lat = 40.0002, lng = -74.0)))
        arriveAndCheck()
        val attempt = attempts().getJSONObject(0)
        assertEquals("over150", attempt.getString("fenceRadiusBucket"))
        assertEquals("m15_35", events(attempt).last { it.getString("stage") == "decision" }.getString("runnerUpGapBucket"))
    }

    @Test fun `one store has no runner-up and a sharp fix is m0_10`() {
        arriveAndCheck()
        val attempt = attempts().getJSONObject(0)
        assertEquals("m0_100", attempt.getString("fenceRadiusBucket"))
        val decision = events(attempt).last { it.getString("stage") == "decision" }
        assertEquals("none", decision.getString("runnerUpGapBucket"))
        assertEquals("m10_25", events(attempt).first { it.getString("stage") == "acquisition_result" }.getString("fixAccuracyBucket"))
        // fix() is 12 m; a 10 m fix is m0_10.
        assertEquals(DiagnosticsReport.FixAccuracy.M0_10, ArrivalObserver.accuracyBucket(fix(accuracy = 10f)))
    }

    private fun stay() = DiagnosticsDatabase(context).use { db ->
        db.readableDatabase.rawQuery("SELECT stay FROM attempts", null).use { it.moveToFirst(); it.getString(0) }
    }

    @Test fun `leaving 250 m behind ends a posted alert's stay`() {
        arriveAndCheck()
        SystemClock.sleep(20_000L)
        VisitLock.observeDeparture(context, fix().apply { latitude = 40.004 }) // ~445 m north
        assertEquals("s0_30", stay())
    }

    // The gap's buckets are pinned in DiagnosticsControllerTest; here, which EXITs count.
    @Test fun `a reliable EXIT of the alerted fence ends its stay, another fence's does not`() {
        arriveAndCheck()
        // ~167 m north: out of the 100 m fence, inside 250 m.
        // An EXIT sampled no later than the visit's anchor fix says nothing.
        MerchantGeofenceReceiver().handleTransition(context,
            com.google.android.gms.location.Geofence.GEOFENCE_TRANSITION_EXIT, listOf("obs"), fix().apply { latitude = 40.0015 })
        assertNull(stay())
        SystemClock.sleep(5_000L)
        val outside = fix().apply { latitude = 40.0015 }
        MerchantGeofenceReceiver().handleTransition(context,
            com.google.android.gms.location.Geofence.GEOFENCE_TRANSITION_EXIT, listOf("elsewhere"), outside)
        assertNull(stay())
        MerchantGeofenceReceiver().handleTransition(context,
            com.google.android.gms.location.Geofence.GEOFENCE_TRANSITION_EXIT, listOf("obs"), outside)
        assertEquals("s0_30", stay())
    }

    private fun column(name: String): String? = DiagnosticsDatabase(context).use { db ->
        db.readableDatabase.rawQuery("SELECT $name FROM attempts", null).use {
            it.moveToFirst(); if (it.isNull(0)) null else it.getString(0)
        }
    }

    // Policy 12: how long the phone stayed in a store area that did not alert.
    @Test fun `an unalerted attempt's stay ends at a reliable exit of its own store area only`() {
        MerchantGeofenceReceiver().handleTransition(context,
            com.google.android.gms.location.Geofence.GEOFENCE_TRANSITION_ENTER, listOf("obs"), fix().apply { speed = 6f })
        assertNotNull(column("fence_key"))
        SystemClock.sleep(20_000L)
        ArrivalObserver.observeUnalertedStay(context, fix().observation()) // still inside
        ArrivalObserver.observeUnalertedStay(context, fix(ageMillis = 16_000).apply { latitude = 40.0015 }.observation()) // stale
        ArrivalObserver.observeUnalertedStay(context, fix(accuracy = 80f).apply { latitude = 40.0015 }.observation()) // blurry
        assertNull(column("unalerted_stay"))
        MerchantGeofenceReceiver().handleTransition(context,
            com.google.android.gms.location.Geofence.GEOFENCE_TRANSITION_EXIT, listOf("obs"), fix().apply { latitude = 40.0015 })
        assertEquals("s0_30", column("unalerted_stay"))
        assertNull("the key is forgotten once the stay is known", column("fence_key"))
    }

    @Test fun `removing or replacing an unalerted attempt's store area forgets its key`() {
        MerchantGeofenceReceiver().handleTransition(context,
            com.google.android.gms.location.Geofence.GEOFENCE_TRANSITION_ENTER, listOf("obs"), fix().apply { speed = 6f })
        assertNotNull(column("fence_key"))
        val store = GeofenceMetadataStore(context)
        val meta = store.read("obs")!!
        store.write(meta.copy(radiusM = meta.radiusM!! + 50f))
        assertNull(column("fence_key"))
    }

    // Policy 12: an alert withdrawn by a car-speed departure is marked healed; one ended far away is not.
    @Test fun `a car-speed departure marks the alert healed, a far one does not`() {
        arriveAndCheck()
        SystemClock.sleep(5_000L)
        VisitLock.observeDeparture(context, fix().apply { latitude = 40.001; speed = 12f }) // ~110 m, car speed
        assertEquals("1", column("healed"))
        DwellAlarms.clearAll(context)
        DiagnosticsDatabase(context).use { it.writableDatabase.execSQL("DELETE FROM attempts") }
        resetArrivalPersistence(context)
        arriveAndCheck()
        SystemClock.sleep(5_000L)
        VisitLock.observeDeparture(context, fix().apply { latitude = 40.004; speed = 12f }) // ~445 m: far wins
        assertEquals("0", column("healed"))
    }

    @Test fun `turning diagnostics off forgets the last car speed`() {
        ArrivalObserver.sawFix(context, fix().apply { speed = 12f }.observation())
        val now = SystemClock.elapsedRealtimeNanos()
        assertEquals(DiagnosticsReport.CarSpeedGap.S0_60, ArrivalObserver.lastCarSpeed(context, now))
        DiagnosticsController.get(context).setSharing(false)
        assertEquals(DiagnosticsReport.CarSpeedGap.NONE, ArrivalObserver.lastCarSpeed(context, now))
    }

    @Test fun `a check's own car-speed fix is not its last car speed`() {
        val attempt = DwellAlarms.arm(context, "obs", 60, triggeringLocation = fix())!!
        SystemClock.sleep(60_000L)
        location.nextFix = fix().apply { speed = 12f }
        check(attempt)
        ArrivalObserver.cancelled(context, attempt, Outcome.CANCELLED_INVALIDATED)
        // Its own speed is fixSpeedBucket; lastCarSpeedBucket is what came before it.
        assertEquals("none", decisions().single().getString("lastCarSpeedBucket"))
    }

    @Test fun `a posted alert's departure comes from the next car-speed fence location`() {
        arriveAndCheck()
        SystemClock.sleep(20_000L)
        fun enter(speed: Float, accuracy: Float = 12f) = MerchantGeofenceReceiver().handleTransition(
            context, com.google.android.gms.location.Geofence.GEOFENCE_TRANSITION_ENTER, emptyList(),
            fix(accuracy = accuracy).apply { this.speed = speed })
        enter(7.9f) // a fast run or a bike, not a car
        enter(20f, accuracy = 500f) // too coarse to trust its speed
        fun departure() = DiagnosticsDatabase(context).use { db ->
            db.readableDatabase.rawQuery("SELECT departure FROM attempts", null).use { it.moveToFirst(); it.getString(0) }
        }
        assertNull(departure())
        enter(8f)
        assertEquals("s0_60", departure())
        assertEquals("s0_60", attempts().getJSONObject(0).getString("departureBucket"))
    }

    @Test fun `more than eight resolved stores are reported as truncated`() {
        store.write(meta.copy(options = (1..10).map {
            MerchantOption("s$it", "Store $it", "Dining", "Card A", 3.0, lat = 40.0, lng = -74.0)
        }))
        arriveAndCheck()
        assertEquals(8, notifications.postedMetas.single().options.size)
        val decision = decisions().single()
        assertEquals("five_to_eight", decision.getString("candidateCount"))
        assertTrue(decision.getBoolean("candidatesTruncated"))
    }

    @Test fun `the nearest store bucket is measured from the fix to the store edge`() {
        // ~45 m north of the fix: inside the fence, still close enough to be named.
        store.write(meta.copy(options = listOf(meta.primary.copy(lat = 40.0004, lng = -74.0))))
        arriveAndCheck()
        assertEquals("m35_60", decisions().single().getString("nearestStoreBucket"))
    }

    /** ENTER without a fix, survive the dwell, then a check that finds no fix. */
    private fun arriveWithoutFix() {
        val attempt = DwellAlarms.arm(context, "obs", 60, triggeringLocation = null)!!
        SystemClock.sleep(60_000L)
        location.nextFix = null
        DwellCheckReceiver().onReceive(context, Intent(context, DwellCheckReceiver::class.java).apply {
            action = "com.appsoflife.swipewise.DWELL_CHECK:obs"
            putExtra("token", attempt.token)
        })
        location.settle()
    }

    /** Policy 12: the first check lacking support takes its recheck; only then is motion the reason. */
    private fun recheckWithoutFix() {
        val attempt = DwellAlarms.getAttempt(context, "obs")!!
        assertEquals("missing support earns the recheck", AttemptPhase.RECHECK_ARMED, attempt.phase)
        SystemClock.sleep(DwellCheckReceiver.SPARSE_RECHECK_SECONDS * 1_000L)
        location.nextFix = null
        receive(attempt.token, recheck = true)
    }

    /**
     * The looks of a phone on its way, to the last one; [each] runs before every one. What [deliver]
     * returns runs once the check has asked for its fix.
     */
    private fun lookOn(deliver: (DwellAttempt) -> (() -> Unit)? = { null }, each: () -> Location? = { null }): Int {
        var looks = 0
        while (true) {
            val attempt = DwellAlarms.getAttempt(context, "obs") ?: return looks
            SystemClock.sleep(maxOf(0L, attempt.scheduledDueElapsedNanos / 1_000_000L + 1 - SystemClock.elapsedRealtime()))
            location.nextFix = each()
            val meanwhile = deliver(attempt)
            DwellCheckReceiver().onReceive(context, Intent(context, DwellCheckReceiver::class.java).apply {
                action = "com.appsoflife.swipewise.DWELL_CHECK:obs"
                putExtra("token", attempt.token)
                putExtra("recheck_index", attempt.alarmIndex)
            })
            meanwhile?.invoke()
            location.settle()
            looks++
        }
    }

    /** 20 events are all a report holds: only the look that ends the attempt is in it. */
    @Test fun `looks that only look again leave no trace, the last one all of its own`() {
        for (stops in listOf(true, false)) {
            VisitLock.read(context)?.let { VisitLock.write(context, it.copy(departed = true)) }
            CooldownStore.clear(context)
            DwellAlarms.arm(context, "obs", 10, triggeringLocation = fix().apply { speed = 9f })!!
            var n = 0
            val checks = lookOn { fix().apply { speed = if (stops && ++n == 10) 0f else 5f } }
            assertEquals("two checks and eight looks", 10, checks)
            val attempt = attempts().getJSONObject(0)
            assertFalse(attempt.getBoolean("incomplete"))
            assertEquals(if (stops) "verified" else "rejected_motion", attempt.getString("outcome"))
            assertEquals(listOf("enter", "arm") + List(2) { listOf("alarm", "acquisition_result", "decision") }.flatten() +
                listOf("alarm", "acquisition_result") + (if (stops) listOf("notification_submission") else emptyList()) + "decision",
                events(attempt).map { it.getString("stage") })
            assertEquals(listOf("recheck_scheduled", "recheck_scheduled", attempt.getString("outcome")),
                events(attempt).filter { it.getString("stage") == "decision" }.map { it.getString("outcome") })
            assertEquals("when it looked last", 100, events(attempt).last().getInt("elapsedMs") / 1_000)
        }
    }

    /** It comes while a look waits for its fix: one that only looks again leaves the EXIT alone, the last one all in order. */
    @Test fun `an uncertain EXIT during a look is in the report, and in its place`() {
        fun moving() = fix().apply { speed = 5f }
        for ((during, last) in listOf(2 to listOf("cancellation", "alarm", "acquisition_result", "decision"),
            8 to listOf("alarm", "cancellation", "acquisition_result", "decision"))) {
            DwellAlarms.arm(context, "obs", 10, triggeringLocation = fix().apply { speed = 9f })!!
            val checks = lookOn(deliver = { look ->
                location.holdCallback = look.looks == during
                if (look.looks != during) null else {
                    {
                        val release = location.heldSuccessCallback!!
                        location.holdCallback = false
                        SystemClock.sleep(1_000L)
                        MerchantGeofenceReceiver().handleTransition(context, Geofence.GEOFENCE_TRANSITION_EXIT, listOf("obs"),
                            fix(accuracy = 60f).apply { speed = 5f; latitude = 40.0008 })
                        SystemClock.sleep(1_000L)
                        release(moving())
                    }
                }
            }) { moving() }
            assertEquals(10, checks)
            val attempt = attempts().getJSONObject(0)
            assertFalse("during look $during", attempt.getBoolean("incomplete"))
            assertEquals("during look $during", listOf("enter", "arm") +
                List(2) { listOf("alarm", "acquisition_result", "decision") }.flatten() + last,
                events(attempt).map { it.getString("stage") })
        }
    }

    @Test fun `an EXIT during the looks is the one ending`() {
        val attempt = DwellAlarms.arm(context, "obs", 10, triggeringLocation = fix().apply { speed = 9f })!!
        var n = 0
        lookOn {
            if (++n == 5) MerchantGeofenceReceiver().handleTransition(context, Geofence.GEOFENCE_TRANSITION_EXIT, listOf("obs"),
                fix().apply { speed = 9f; latitude = 40.002 })
            fix().apply { speed = 5f }
        }
        assertNull(DwellAlarms.getAttemptRaw(context, attempt.geofenceId))
        val reported = attempts().getJSONObject(0)
        assertEquals("cancelled_exit", reported.getString("outcome"))
        assertEquals("cancellation", events(reported).last().getString("stage"))
    }

    @Test fun `recent motion refuses advice as motion even without support`() {
        RecentMotionStore.observe(context, fix().apply { speed = 5f }.observation())
        SystemClock.sleep(10_000L)
        arriveWithoutFix()
        recheckWithoutFix()
        lookOn()
        assertTrue(notifications.postedMetas.isEmpty())
        assertNull(DwellAlarms.getAttempt(context, "obs"))
        val decision = decisions().single()
        assertEquals("rejected_motion", decision.getString("outcome"))
        assertEquals("recent_motion", decision.getString("motionRejectReason"))
    }

    @Test fun `driving refuses advice as driving even without support`() {
        Arrival.sawActivity(context, DetectedActivity.IN_VEHICLE, ActivityTransition.ACTIVITY_TRANSITION_ENTER,
            SystemClock.elapsedRealtimeNanos())
        arriveWithoutFix()
        recheckWithoutFix()
        lookOn {
            Arrival.sawActivity(context, DetectedActivity.IN_VEHICLE, ActivityTransition.ACTIVITY_TRANSITION_ENTER,
                SystemClock.elapsedRealtimeNanos())
            null
        }
        assertTrue(notifications.postedMetas.isEmpty())
        assertNull(DwellAlarms.getAttempt(context, "obs"))
        val decision = decisions().single()
        assertEquals("rejected_motion", decision.getString("outcome"))
        assertEquals("ar_driving", decision.getString("motionRejectReason"))
    }

    @Test fun `a motion recheck that finds no fix refuses advice as motion`() {
        val attempt = DwellAlarms.arm(context, "obs", 60, triggeringLocation = fix())!!
        SystemClock.sleep(60_000L)
        location.nextFix = fix().apply { speed = 5f }
        receive(attempt.token)
        val armed = DwellAlarms.getAttemptRaw(context, "obs")!!
        assertEquals(AttemptPhase.RECHECK_ARMED, armed.phase)
        // The motion recheck comes first in the refusal order, so it names the rule.
        SystemClock.sleep((armed.scheduledDueElapsedNanos - SystemClock.elapsedRealtimeNanos()) / 1_000_000L)
        location.nextFix = null
        receive(attempt.token, recheck = true)
        lookOn()
        assertTrue(notifications.postedMetas.isEmpty())
        val decision = events(attempts().getJSONObject(0)).last { it.getString("stage") == "decision" }
        assertEquals("rejected_motion", decision.getString("outcome"))
        assertEquals("recent_motion", decision.getString("motionRejectReason"))
    }

    // The debug log rolls over in about two days; a posted alert keeps its whole store table
    // (no coordinates) in its own file, so a wrong list can be explained weeks later.
    @Test fun `a posted alert keeps its store table and its feedback in the debug alert record`() {
        val record = java.io.File(context.noBackupFilesDir, "walkin-alerts.log")
        WalkinLog.fileEnabled = true
        WalkinLog.attach(context)
        try {
            store.write(meta.copy(options = meta.options + listOf(
                meta.primary.copy(merchantId = "next", name = "Next", lat = 40.0002, lng = -74.0),
                meta.primary.copy(merchantId = "chain", name = "Chain", lat = 40.00065, lng = -74.0,
                    footprintM = 80.0, placeType = "discount_store", brandId = "chain-brand"),
            )))
            val attempt = arriveAndCheck()
            val lines = record.readText()
            assertTrue(lines, lines.contains("alert token=${attempt.token} fence=obs"))
            // A 12 m fix: Shop and Chain (edge 0 by its footprint) are offered, Next is cut.
            assertTrue(lines, Regex("""#[12] offered edge=0 pin=72 foot=80 type=discount_store brand=chain-brand .*"Chain"""").containsMatchIn(lines))
            assertTrue(lines, Regex("""#[12] offered edge=0 pin=0 foot=0 .*"Shop"""").containsMatchIn(lines))
            assertTrue(lines, Regex("""#3 cut edge=22 pin=22 foot=0 .*"Next"""").containsMatchIn(lines))
            // Never a coordinate (the time stamp's fraction follows a colon).
            assertFalse(lines, Regex("""(?<![:\d])\d{1,3}\.\d{3,}""").containsMatchIn(lines))

            // The press comes in a new process: nothing has attached the log yet.
            WalkinLog.fileEnabled = false
            WalkinLog.attach(context)
            WalkinLog.fileEnabled = true
            fun press(action: String, label: AlertFeedback.Label? = null) = AlertFeedbackReceiver().onReceive(context,
                android.content.Intent(action).apply {
                    putExtra(AlertFeedback.EXTRA_TOKEN, attempt.token)
                    putExtra(AlertFeedback.EXTRA_EPOCH, GeofencePlugin.currentAccountEpoch(context))
                    putExtra(AlertFeedback.EXTRA_META, AlertFeedback.metaJson(meta))
                    label?.let { putExtra(AlertFeedback.EXTRA_LABEL, it.name) }
                })
            press(AlertFeedback.ACTION_MARK, AlertFeedback.Label.WRONG_STORE)
            press(AlertFeedback.ACTION_UNDO)
            val after = record.readText()
            assertTrue(after, after.contains("feedback token=${attempt.token} label=WRONG_STORE"))
            assertTrue(after, after.contains("feedback_undo token=${attempt.token}"))
        } finally {
            WalkinLog.fileEnabled = false
            WalkinLog.attach(context)
            WalkinLog.fileEnabled = BuildConfig.DEBUG
        }
        assertFalse("Release builds and a cleared log keep no record", record.exists())
    }

    @Test fun `the dwell check writes its lines to the debug log file`() {
        WalkinLog.fileEnabled = false
        WalkinLog.attach(context) // No directory remembered, as after a process restart.
        WalkinLog.fileEnabled = true
        try {
            RecentMotionStore.observe(context, fix().apply { speed = 5f }.observation())
            SystemClock.sleep(10_000L)
            arriveWithoutFix()
            recheckWithoutFix()
            val lines = java.io.File(context.noBackupFilesDir, "walkin-debug.log").readText()
            assertTrue(lines, lines.contains("acq obs "))
            assertTrue(lines, lines.contains("fallback refused obs reason=RecentMotion"))
        } finally {
            WalkinLog.fileEnabled = false
            WalkinLog.attach(context)
            WalkinLog.fileEnabled = BuildConfig.DEBUG
        }
    }

    private fun receive(token: Long, recheck: Boolean = false) {
        DwellCheckReceiver().onReceive(context, Intent(context, DwellCheckReceiver::class.java).apply {
            action = "com.appsoflife.swipewise.DWELL_CHECK:obs"
            putExtra("token", token)
            putExtra("recheck", recheck)
        })
        location.settle()
    }

    @Test fun `revoked location permission refuses advice as security even without support`() {
        org.robolectric.Shadows.shadowOf(context as android.app.Application)
            .denyPermissions("android.permission.ACCESS_COARSE_LOCATION", "android.permission.ACCESS_FINE_LOCATION")
        arriveWithoutFix()
        assertTrue(notifications.postedMetas.isEmpty())
        assertNull(DwellAlarms.getAttempt(context, "obs"))
        assertEquals("rejected_security", decisions().single().getString("outcome"))
    }

    @Test fun `a motion recheck records the rule that held the alert back`() {
        val attempt = DwellAlarms.arm(context, "obs", 60, triggeringLocation = fix())!!
        SystemClock.sleep(60_000L)
        location.nextFix = fix().apply { speed = 5f }
        DwellCheckReceiver().onReceive(context, Intent(context, DwellCheckReceiver::class.java).apply {
            action = "com.appsoflife.swipewise.DWELL_CHECK:obs"
            putExtra("token", attempt.token)
        })
        location.settle()
        assertTrue(notifications.postedMetas.isEmpty())
        assertEquals(AttemptPhase.RECHECK_ARMED, DwellAlarms.getAttemptRaw(context, "obs")!!.phase)
        ArrivalObserver.cancelled(context, attempt, Outcome.CANCELLED_INVALIDATED)
        val decision = events(attempts().getJSONObject(0)).first { it.getString("stage") == "decision" }
        assertEquals("recheck_scheduled", decision.getString("outcome"))
        assertEquals("speed", decision.getString("motionRejectReason"))
        assertEquals("m0_15", decision.getString("nearestStoreBucket"))
        assertFalse(decision.has("stopProof"))
        assertFalse(decision.has("candidateCount"))
    }

    @Test fun `verification mode says how old a fix the first check accepts`() {
        val sparseNextDoor = DwellAlarms.arm(context, "obs", 60, nextDoor = true, triggeringLocation = fix())!!
        ArrivalObserver.cancelled(context, sparseNextDoor, Outcome.CANCELLED_INVALIDATED)
        DwellAlarms.clearAll(context)
        store.write(meta.copy(dense = true))
        val dense = DwellAlarms.arm(context, "obs", 60, triggeringLocation = fix())!!
        ArrivalObserver.cancelled(context, dense, Outcome.CANCELLED_INVALIDATED)
        val modes = attempts().let { a -> (0 until a.length()).map { a.getJSONObject(it).getString("verificationMode") } }
        assertEquals(listOf("balanced", "fresh_required"), modes)
    }

    private fun check(attempt: DwellAttempt) {
        DwellCheckReceiver().onReceive(context, Intent(context, DwellCheckReceiver::class.java).apply {
            action = "com.appsoflife.swipewise.DWELL_CHECK:obs"
            putExtra("token", attempt.token)
        })
        location.settle()
    }

    private fun activity(type: Int, agoMillis: Long) = ActivityState.set(context, type,
        ActivityTransition.ACTIVITY_TRANSITION_ENTER, SystemClock.elapsedRealtimeNanos() - agoMillis * 1_000_000L,
        System.currentTimeMillis())

    @Test fun `a verified decision records the activity, the fix speed and how far it moved since the first fix`() {
        activity(DetectedActivity.STILL, 0)
        val attempt = DwellAlarms.arm(context, "obs", 60, triggeringLocation = fix())!!
        SystemClock.sleep(60_000L)
        // ~15 m north of the ENTER fix, reporting 0.3 m/s.
        location.nextFix = fix().apply { latitude = 40.000135; speed = 0.3f }
        check(attempt)
        val decision = decisions().single()
        assertEquals("verified", decision.getString("outcome"))
        assertEquals("still", decision.getString("activityState"))
        // STILL entered when the fence was; the check ran 60 s later.
        assertEquals("s0_60", decision.getString("activityAgeBucket"))
        assertEquals("mps0_0_5", decision.getString("fixSpeedBucket"))
        assertEquals("m10_20", decision.getString("displacementBucket"))
        assertFalse(decision.has("sameVisitRule"))
    }

    @Test fun `without activity or speed the decision says unknown and missing`() {
        arriveAndCheck()
        val decision = decisions().single()
        assertEquals("unknown", decision.getString("activityState"))
        assertEquals("unknown", decision.getString("activityAgeBucket"))
        assertEquals("missing", decision.getString("fixSpeedBucket"))
        assertEquals("m0_10", decision.getString("displacementBucket"))
    }

    @Test fun `activity counts only ENTER transitions and ages in buckets`() {
        val now = SystemClock.elapsedRealtimeNanos()
        val minute = 60_000_000_000L
        fun of(type: Int, transition: Int, ago: Long) =
            ArrivalObserver.activityOf(ActivityObservation(type, transition, now - ago), now)
        val enter = ActivityTransition.ACTIVITY_TRANSITION_ENTER
        assertEquals(DiagnosticsReport.ActivityKind.UNKNOWN to DiagnosticsReport.ActivityAge.UNKNOWN,
            ArrivalObserver.activityOf(null, now))
        assertEquals(DiagnosticsReport.ActivityKind.UNKNOWN to DiagnosticsReport.ActivityAge.UNKNOWN,
            of(DetectedActivity.IN_VEHICLE, ActivityTransition.ACTIVITY_TRANSITION_EXIT, minute))
        assertEquals(DiagnosticsReport.ActivityKind.UNKNOWN to DiagnosticsReport.ActivityAge.UNKNOWN,
            of(DetectedActivity.UNKNOWN, enter, minute))
        assertEquals(DiagnosticsReport.ActivityKind.WALKING to DiagnosticsReport.ActivityAge.M1_5,
            of(DetectedActivity.WALKING, enter, 2 * minute))
        assertEquals(DiagnosticsReport.ActivityKind.IN_VEHICLE to DiagnosticsReport.ActivityAge.OVER120M,
            of(DetectedActivity.IN_VEHICLE, enter, 121 * minute))
        assertEquals(DiagnosticsReport.ActivityKind.STILL to DiagnosticsReport.ActivityAge.M5_30,
            of(DetectedActivity.STILL, enter, 6 * minute))
    }

    @Test fun `displacement needs a valid earlier fix taken at another time`() {
        val now = SystemClock.elapsedRealtimeNanos()
        val current = FixObservation(40.0, -74.0, 10f, now, null)
        val earlier = current.copy(lat = 40.0009, elapsedRealtimeNanos = now - 30_000_000_000L)
        assertEquals(DiagnosticsReport.Displacement.OVER75, ArrivalObserver.displacement(earlier, current))
        assertNull(ArrivalObserver.displacement(null, current))
        assertNull(ArrivalObserver.displacement(earlier.copy(elapsedRealtimeNanos = now), current))
        assertNull("A fix older than the earlier one is not a later position",
            ArrivalObserver.displacement(earlier.copy(elapsedRealtimeNanos = now + 1), current))
        assertNull(ArrivalObserver.displacement(earlier.copy(lat = Double.NaN), current))
    }

    @Test fun `visit rules name what held the check`() {
        assertNull(ArrivalObserver.sameVisitRule(VisitDecision.NewVisit(null)))
        assertEquals(DiagnosticsReport.SameVisitRule.RECHECK_CANDIDATE, ArrivalObserver.sameVisitRule(VisitDecision.Recheck(visitAt(0.0, 0.0, "a"))))
        assertEquals(DiagnosticsReport.SameVisitRule.FIRST_CANDIDATE_ARMED,
            ArrivalObserver.sameVisitRule(VisitDecision.Held(HoldRule.SAME_VISIT, confirmNextDoor = true)))
        for (rule in HoldRule.entries) {
            assertEquals(rule.name, ArrivalObserver.sameVisitRule(VisitDecision.Held(rule))!!.name)
        }
    }

    @Test fun `an alert that ended a visit says what ended it, the first one nothing`() {
        arriveAndCheck()
        assertFalse(decisions().last().has("visitBreak"))
        VisitLock.write(context, VisitLock.anchored(fix(ageMillis = 1_000).apply { latitude = 40.0014 }.observation(), // ~156 m
            System.currentTimeMillis() - 10 * 60_000L, "elsewhere",
            listOf(MerchantOption("x", "X", "Dining", "Card", 1.0, lat = 40.0014, lng = -74.0)), uncertain = false))
        CooldownStore.clear(context)
        arriveAndCheck()
        assertEquals("away", decisions().last().getString("visitBreak"))
    }

    @Test fun `a second check in the same visit records the same visit rule`() {
        arriveAndCheck()
        assertEquals(1, notifications.postedMetas.size)
        DwellAlarms.clearAll(context)
        arriveAndCheck()
        assertEquals(1, notifications.postedMetas.size)
        val held = decisions().last()
        assertEquals("suppressed_same_visit", held.getString("outcome"))
        assertEquals("same_visit", held.getString("sameVisitRule"))
    }

    @Test fun `muted stores are not counted as candidates`() {
        store.write(meta.copy(options = meta.options + MerchantOption("muted", "Muted", "Dining", "Card A", 3.0,
            lat = 40.00005, lng = -74.0, muted = true)))
        arriveAndCheck()
        assertEquals(listOf("shop"), notifications.postedMetas.single().options.map { it.merchantId })
        assertEquals("one", decisions().single().getString("candidateCount"))
    }

    @Test fun `a stale fix still records where it was and the activity on the no-fix decision`() {
        activity(DetectedActivity.WALKING, 0)
        val attempt = DwellAlarms.arm(context, "obs", 60, triggeringLocation = fix())!!
        SystemClock.sleep(60_000L)
        // Sampled before the ENTER: never accepted by the first check.
        location.nextFix = fix(ageMillis = 90_000).apply { speed = 1.2f }
        check(attempt)
        val decision = decisions().single()
        assertTrue(decision.getString("outcome"), decision.getString("outcome") in setOf("rejected_stale", "approximate"))
        assertEquals("m0_15", decision.getString("nearestStoreBucket"))
        assertEquals("mps1_2", decision.getString("fixSpeedBucket"))
        assertEquals("walking", decision.getString("activityState"))
        // The 60 s wait plus the acquisition that never accepted the fix.
        assertEquals("m1_5", decision.getString("activityAgeBucket"))
        assertFalse(decision.has("displacementBucket"))
    }

    @Test fun `a check without any fix records the activity but no fix detail`() {
        activity(DetectedActivity.STILL, 0)
        val attempt = DwellAlarms.arm(context, "obs", 60, triggeringLocation = fix())!!
        SystemClock.sleep(60_000L)
        location.nextFix = null
        check(attempt)
        val decision = decisions().single()
        assertEquals("still", decision.getString("activityState"))
        assertFalse(decision.has("fixSpeedBucket"))
        assertFalse(decision.has("nearestStoreBucket"))
        assertFalse(decision.has("displacementBucket"))
    }
}
