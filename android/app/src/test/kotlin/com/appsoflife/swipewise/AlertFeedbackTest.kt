package com.appsoflife.swipewise

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.location.Location
import android.os.SystemClock
import java.io.File
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The one-tap "Wrong place" / "None of these" button on a store alert, and its Undo. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AlertFeedbackTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val nm get() = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    private lateinit var diagnostics: AuthorizedDiagnosticsFixture
    private val controller get() = DiagnosticsController.get(context)
    private val single = MerchantMeta("fence", listOf(MerchantOption("a", "Shop A", "Dining", "Card A", 3.0)))
    private val cluster = MerchantMeta("fence", listOf(
        MerchantOption("a", "Shop A", "Dining", "Card A", 3.0),
        MerchantOption("b", "Shop B", "Dining", "Card B", 2.0),
    ))
    private val header = DiagnosticsController.ReportHeader(
        39, 1, DiagnosticsReport.Manufacturer.GOOGLE, 34,
        DiagnosticsReport.Capabilities(
            DiagnosticsReport.Availability.ENABLED, DiagnosticsReport.Availability.UNKNOWN,
            DiagnosticsReport.LocationPermission.FOREGROUND_COARSE, DiagnosticsReport.Availability.UNKNOWN,
            DiagnosticsReport.Availability.UNKNOWN, DiagnosticsReport.Availability.UNKNOWN,
            DiagnosticsReport.Availability.UNKNOWN, DiagnosticsReport.Availability.UNKNOWN,
        ),
    )

    @Before fun setUp() {
        File(context.noBackupFilesDir, "diagnostics-v1.db").delete()
        diagnostics = AuthorizedDiagnosticsFixture(context)
        SystemClock.sleep(1_000_000L)
        BootIdentity.testBootCount = 1
        GeofencePlugin.accountEpoch = 1
    }

    @After fun tearDown() {
        diagnostics.close()
        BootIdentity.testBootCount = null
        DwellAlarms.clearAll(context)
    }

    private fun post(meta: MerchantMeta, token: Long? = TOKEN) =
        assertTrue(NotificationHelper(context).postDwell(meta, SystemClock.elapsedRealtime(), token))
    private fun shown(): Notification = nm.activeNotifications.single().notification
    private fun title(n: Notification = shown()) = n.extras.getString(Notification.EXTRA_TITLE)
    private fun body(n: Notification = shown()) = n.extras.getCharSequence(Notification.EXTRA_TEXT).toString()
    private fun actions(n: Notification = shown()) = n.actions?.map { it.title.toString() } ?: emptyList()
    private fun press(pi: PendingIntent = shown().actions[0].actionIntent) =
        AlertFeedbackReceiver().onReceive(context, shadowOf(pi).savedIntent)

    private fun attempt(token: Long = TOKEN) {
        controller.beginAttempt(token, DiagnosticsController.AttemptStart(
            DiagnosticsReport.Context.BASELINE, 30, DiagnosticsReport.VerificationMode.BALANCED,
            DiagnosticsReport.EntryQuality.COMPATIBLE, header.capabilities,
        ))
        controller.finishAttempt(token, DiagnosticsReport.Outcome.VERIFIED, DiagnosticsReport.Notification.SUBMITTED)
    }

    /** Every report frozen so far, oldest first. */
    private fun reports(): List<JSONObject> {
        controller.freezePendingReports(header)
        val db = DiagnosticsDatabase(context)
        try {
            return db.readableDatabase.rawQuery("SELECT payload FROM outbox ORDER BY rowid", null).use { c ->
                buildList { while (c.moveToNext()) add(JSONObject(String(c.getBlob(0), Charsets.UTF_8)).getJSONObject("content")) }
            }
        } finally {
            db.close()
        }
    }
    private fun feedbacks() = reports().mapNotNull { it.optJSONObject("feedback") }

    // T1: which alerts get the button.

    @Test fun `single store alerts offer Wrong place and lists offer None of these`() {
        post(single)
        assertEquals(listOf("Wrong place"), actions())
        post(single.copy(approximate = true))
        assertEquals("You may be near Shop A", title())
        assertEquals(listOf("Wrong place"), actions())
        post(cluster)
        assertEquals("You may be at one of these", title())
        assertEquals(listOf("None of these"), actions())
        post(cluster.copy(usualFirst = true))
        assertEquals("You're probably at Shop A", title())
        assertEquals(listOf("None of these"), actions())
        post(cluster.copy(approximate = true))
        assertEquals("Nearby card advice", title())
        assertEquals(listOf("None of these"), actions())
        val pi = shown().actions[0].actionIntent
        assertTrue(shadowOf(pi).isBroadcastIntent)
        assertTrue(shadowOf(pi).flags and PendingIntent.FLAG_IMMUTABLE != 0)
        assertNotEquals(shadowOf(shown().contentIntent).requestCode, shadowOf(pi).requestCode)
    }

    @Test fun `no button with sharing off or without an attempt`() {
        post(single, token = null)
        assertEquals(emptyList<String>(), actions())
        controller.setSharing(false)
        post(single)
        assertEquals(emptyList<String>(), actions())
        post(cluster)
        assertEquals(emptyList<String>(), actions())
    }

    @Test fun `a dwell alert carries its own attempt token`() {
        val location = FakeLocationProvider()
        val meta = MerchantMeta("mvp", listOf(MerchantOption("shop", "Shop", "Dining", "Card A", 3.0, lat = 40.0, lng = -74.0)),
            lat = 40.0, lng = -74.0, radiusM = 100f, dwellSeconds = MerchantMeta.DEFAULT_DWELL_SECONDS)
        org.robolectric.Shadows.shadowOf(context as android.app.Application)
            .grantPermissions("android.permission.ACCESS_COARSE_LOCATION", "android.permission.ACCESS_FINE_LOCATION")
        GeofenceMetadataStore(context).apply { clear(); write(meta) }
        ActivityState.clear(context)
        resetArrivalPersistence(context)
        location.install()
        try {
            val attempt = DwellAlarms.arm(context, "mvp", MerchantMeta.DEFAULT_DWELL_SECONDS)!!
            SystemClock.sleep(MerchantMeta.DEFAULT_DWELL_SECONDS * 1_000L)
            location.nextFix = Location("test").apply {
                latitude = 40.0; longitude = -74.0; accuracy = 12f
                elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
            }
            DwellCheckReceiver().receive(context, Intent(context, DwellCheckReceiver::class.java).apply {
                action = "com.appsoflife.swipewise.DWELL_CHECK:mvp"
                putExtra("token", attempt.token)
            }, location)
            location.settle()
            assertEquals("You're near Shop", title())
            assertEquals(attempt.token, shadowOf(shown().actions[0].actionIntent).savedIntent
                .getLongExtra(AlertFeedback.EXTRA_TOKEN, 0L))
        } finally {
            location.uninstall()
        }
    }

    // T2: pressing replaces the alert and changes nothing else.

    private val arrivalPrefs = listOf("swipewise_account_state", "swipewise_activity_state", "swipewise_recent_motion",
        "swipewise_dwell_armed", "swipewise_dwell_attempts", "swipewise_cooldowns", "swipewise_geofence_meta",
        "swipewise_reregister", "swipewise_visit_lock", "swipewise_resident", "swipewise_walkin_state")
    private fun arrivalState() = arrivalPrefs.associateWith {
        context.getSharedPreferences(it, Context.MODE_PRIVATE).all.toSortedMap().toString()
    } + mapOf(
        "alarms" to shadowOf(context.getSystemService(android.app.AlarmManager::class.java)).scheduledAlarms.size.toString(),
        "patches" to GeofencePlugin.optionPatches.keys.toString(),
    )

    @Test fun `pressing marks the alert and changes no arrival state`() {
        val muted = single.copy(options = single.options + MerchantOption("m", "Muted", "Dining", null, null, muted = true, pickedAt = 5L),
            lat = 40.0, lng = -74.0, radiusM = 100f)
        GeofenceMetadataStore(context).write(muted)
        val armed = DwellAlarms.arm(context, "fence", 60)!!
        CooldownStore(context).markNotified(single.primary, System.currentTimeMillis() - 1_000L)
        VisitLock.write(context, VisitLock.Visit(40.0, -74.0, System.currentTimeMillis(), "fence", listOf("a")))
        post(single, armed.token)
        val before = arrivalState()
        press()
        assertEquals(before, arrivalState())
        assertEquals("Marked as wrong place", title())
        assertEquals("Thanks — this helps fix store alerts.", body())
        assertEquals(listOf("Undo"), actions())
        assertEquals(10_000L, shown().timeoutAfter)
        assertTrue(shown().flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
        assertEquals(1, nm.activeNotifications.size)
        assertNull(shown().contentIntent)

        post(cluster, armed.token + 1)
        press()
        assertEquals("Marked: none of these", title())
        assertEquals(listOf("Undo"), actions())
    }

    // T3: the label waits out the Undo window.

    @Test fun `a report frozen within ten seconds of the press has no feedback`() {
        attempt()
        post(single)
        press()
        SystemClock.sleep(5_000L)
        val first = reports()
        assertEquals(1, first.size)
        assertFalse(first.single().has("feedback"))
    }

    @Test fun `after ten seconds the label is linked to its attempt in the same report`() {
        attempt(TOKEN - 1)
        attempt()
        post(single)
        press()
        SystemClock.sleep(10_000L)
        val report = reports().single()
        val feedback = report.getJSONObject("feedback")
        assertEquals("unwanted_wrong_place", feedback.getString("label"))
        assertEquals(report.getJSONArray("attempts").getJSONObject(1).getString("attemptId"), feedback.getString("attemptId"))
        assertEquals(1, feedbacks().size) // committed once, then cleared
    }

    // T4: Undo.

    @Test fun `undo within ten seconds restores the alert and sends nothing`() {
        attempt()
        post(cluster)
        val original = Triple(title(), body(), actions())
        val ttl = shown().timeoutAfter
        press()
        SystemClock.sleep(3_000L)
        press(shown().actions.single().actionIntent) // Undo
        assertEquals(original, Triple(title(), body(), actions()))
        assertEquals(ttl - 3_000L, shown().timeoutAfter)
        assertNotNull(shown().contentIntent)
        SystemClock.sleep(10_000L)
        assertTrue(feedbacks().isEmpty())
    }

    @Test fun `the alert shown again by undo does not alert again but a new alert does`() {
        post(single)
        assertEquals(0, shown().flags and Notification.FLAG_ONLY_ALERT_ONCE)
        press()
        press(shown().actions.single().actionIntent) // Undo
        assertEquals("You're near Shop A", title())
        assertNotEquals(0, shown().flags and Notification.FLAG_ONLY_ALERT_ONCE)
        post(cluster)
        assertEquals(0, shown().flags and Notification.FLAG_ONLY_ALERT_ONCE)
    }

    @Test fun `a label pressed before a reboot is due at the next freeze`() {
        post(single)
        press()
        // The old boot's uptime ran ahead of this one's.
        val prefs = context.getSharedPreferences("swipewise_alert_feedback", Context.MODE_PRIVATE)
        val entry = JSONObject(prefs.getString(TOKEN.toString(), null)!!)
        prefs.edit().putString(TOKEN.toString(), entry.put("pressed_at", SystemClock.elapsedRealtime() + 3_600_000L).toString()).commit()
        BootIdentity.testBootCount = 2
        assertEquals("unwanted_wrong_place", feedbacks().single().getString("label"))
    }

    @Test fun `undo after the alert expired clears the notice and sends nothing`() {
        attempt()
        post(single)
        press()
        SystemClock.sleep(NotificationHelper.ARRIVAL_TTL_MS)
        press(shown().actions.single().actionIntent) // Undo, too late to show the alert again
        assertTrue(nm.activeNotifications.isEmpty())
        assertTrue(feedbacks().isEmpty())
    }

    @Test fun `a damaged pending entry is dropped and never blocks reports`() {
        attempt()
        post(single)
        press()
        context.getSharedPreferences("swipewise_alert_feedback", Context.MODE_PRIVATE).edit()
            .putString("not-a-token", "{broken").commit()
        SystemClock.sleep(10_000L)
        assertEquals("unwanted_wrong_place", feedbacks().single().getString("label"))
        assertFalse(context.getSharedPreferences("swipewise_alert_feedback", Context.MODE_PRIVATE).contains("not-a-token"))
    }

    // T5: stray presses.

    @Test fun `a press after a sign out or user switch records nothing`() {
        attempt()
        post(single)
        GeofencePlugin.incrementAccountEpoch(context)
        press()
        assertTrue(nm.activeNotifications.isEmpty())
        SystemClock.sleep(10_000L)
        assertTrue(feedbacks().isEmpty())
    }

    @Test fun `turning sharing off before the commit drops the label`() {
        post(single)
        press()
        controller.setSharing(false)
        controller.setSharing(true)
        SystemClock.sleep(10_000L)
        assertTrue(feedbacks().isEmpty())
    }

    @Test fun `a second press neither duplicates nor delays the label`() {
        attempt()
        post(single)
        val button = shown().actions[0].actionIntent
        press(button)
        SystemClock.sleep(6_000L)
        press(button)
        SystemClock.sleep(5_000L)
        assertEquals(1, feedbacks().size)
    }

    @Test fun `a label whose attempt was already sent goes unlinked in the next report`() {
        attempt()
        post(single)
        press()
        assertFalse(reports().single().has("feedback"))
        SystemClock.sleep(10_000L)
        val all = reports()
        assertEquals(2, all.size)
        assertEquals(0, all[1].getJSONArray("attempts").length())
        assertEquals("unwanted_wrong_place", all[1].getJSONObject("feedback").getString("label"))
        assertFalse(all[1].getJSONObject("feedback").has("attemptId"))
    }

    private companion object {
        const val TOKEN = 4242L
    }
}
