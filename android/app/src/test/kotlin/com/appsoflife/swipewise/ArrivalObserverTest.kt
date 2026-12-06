package com.appsoflife.swipewise

import android.content.Context
import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import android.location.Location
import android.os.SystemClock
import com.appsoflife.swipewise.DiagnosticsReport.Outcome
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
        val path = context.getDatabasePath("swipewise.db")
        path.parentFile?.mkdirs()
        SQLiteDatabase.openOrCreateDatabase(path, null).use {
            it.execSQL("CREATE TABLE IF NOT EXISTS merchant_notification_cooldown (merchant_id TEXT PRIMARY KEY, last_notified_at INTEGER)")
        }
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
        assertEquals(DiagnosticsReport.FixAccuracy.M0_25, ArrivalObserver.accuracyBucket(fix(accuracy = 25f)))
        assertEquals(DiagnosticsReport.FixAccuracy.M25_50, ArrivalObserver.accuracyBucket(fix(accuracy = 50f)))
        assertEquals(DiagnosticsReport.FixAccuracy.OVER50, ArrivalObserver.accuracyBucket(fix(accuracy = 50.5f)))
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
        assertEquals(setOf("seq", "stage", "elapsedMs", "enterLagBucket"), firstEvents[0].keys().asSequence().toSet())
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
        assertEquals("m0_25", events[3].getString("fixAccuracyBucket"))
        assertEquals("notification_submitted", events[4].getString("outcome"))
        assertEquals("verified", events[5].getString("outcome"))
        val text = a.toString()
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
    }

    @Test fun `more than four resolved stores are reported as truncated`() {
        store.write(meta.copy(options = (1..6).map {
            MerchantOption("s$it", "Store $it", "Dining", "Card A", 3.0, lat = 40.0, lng = -74.0)
        }))
        arriveAndCheck()
        assertEquals(4, notifications.postedMetas.single().options.size)
        val decision = decisions().single()
        assertEquals("two_to_four", decision.getString("candidateCount"))
        assertTrue(decision.getBoolean("candidatesTruncated"))
    }

    @Test fun `the nearest store bucket is measured from the fix to the store edge`() {
        // ~45 m north of the fix: inside the fence, still close enough to be named.
        store.write(meta.copy(options = listOf(meta.primary.copy(lat = 40.0004, lng = -74.0))))
        arriveAndCheck()
        assertEquals("m35_60", decisions().single().getString("nearestStoreBucket"))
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
}
