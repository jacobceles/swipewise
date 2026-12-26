package com.appsoflife.swipewise

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.location.Location
import android.os.SystemClock
import com.google.android.gms.location.Geofence
import java.io.File
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * A later check at the alert's own stores corrects the visible alert, receiver level and with the
 * real notification. Synthetic stores on one line, in metres north, and relative times only.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AlertCorrectionTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val nm get() = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    private val store get() = GeofenceMetadataStore(context)
    private val location = FakeLocationProvider()
    private val outcomes = mutableListOf<DwellOutcome>()
    private lateinit var diagnostics: AuthorizedDiagnosticsFixture
    private lateinit var ids: List<String>
    private val lat = 40.0
    private val lng = -74.0

    @Before fun setUp() {
        File(context.noBackupFilesDir, "diagnostics-v1.db").delete()
        diagnostics = AuthorizedDiagnosticsFixture(context)
        SystemClock.sleep(10_000_000L)
        BootIdentity.testBootCount = 1
        GeofencePlugin.accountEpoch = 1
        shadowOf(context as android.app.Application)
            .grantPermissions("android.permission.ACCESS_COARSE_LOCATION", "android.permission.ACCESS_FINE_LOCATION")
        DwellAlarms.clearAll(context)
        store.clear()
        ActivityState.clear(context)
        AlertFeedback.clear(context)
        context.getSharedPreferences("swipewise_recent_motion", Context.MODE_PRIVATE).edit().clear().commit()
        resetArrivalPersistence(context)
        location.install()
        QualificationObserver.listener = { e -> e.outcome?.takeIf { e.stage == QualificationObserver.Stage.OUTCOME }?.let(outcomes::add) }
    }

    @After fun tearDown() {
        QualificationObserver.listener = null
        DwellAlarms.clearAll(context)
        AlertFeedback.clear(context)
        location.uninstall()
        diagnostics.close()
        BootIdentity.testBootCount = null
    }

    private fun north(m: Double) = lat + m / 111_195.0

    private fun write(id: String, m: Double, muted: Boolean = false, pickedAt: Long? = null) = store.write(MerchantMeta(id,
        listOf(MerchantOption(id, "Synthetic $id", "Retail", "Synthetic Card", 3.0, lat = north(m), lng = lng,
            muted = muted, pickedAt = pickedAt)), north(m), lng, 100f))

    private fun stores(vararg at: Pair<String, Double>) {
        ids = at.map { it.first }
        at.forEach { (id, m) -> write(id, m) }
    }

    /** K and M are both named at 3 m, M alone at 25 m and K alone at -10 m. */
    private fun kAndM() = stores("K" to 0.0, "M" to 16.0)

    private fun fix(m: Double, accuracy: Float = 10f, speed: Float = 0.3f) = Location("synthetic").apply {
        latitude = north(m)
        longitude = lng
        this.accuracy = accuracy
        this.speed = speed
        elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
    }

    /** An ENTER of every store area, then every check it leads to; with no [measured] fix, on support only. */
    private fun stopAt(m: Double, accuracy: Float = 10f, measured: Boolean = true) {
        MerchantGeofenceReceiver().handleTransition(context, Geofence.GEOFENCE_TRANSITION_ENTER, ids, fix(m, accuracy))
        while (true) {
            val due = ids.mapNotNull { DwellAlarms.getAttempt(context, it) }.filter { it.phase.isWaiting }
                .minByOrNull { it.scheduledDueElapsedNanos } ?: break
            val waitMs = (due.scheduledDueElapsedNanos - SystemClock.elapsedRealtimeNanos() + 999_999L) / 1_000_000L
            if (waitMs > 0) SystemClock.sleep(waitMs)
            location.nextFix = if (measured) fix(m, accuracy) else null
            DwellCheckReceiver().onReceive(context, Intent(context, DwellCheckReceiver::class.java).apply {
                action = "com.appsoflife.swipewise.DWELL_CHECK:${due.geofenceId}"
                putExtra("token", due.token)
                putExtra("recheck_index", due.phase.recheckIndex)
            })
            location.settle()
        }
    }

    private fun postedEarlier(ms: Long) = visit.let { VisitLock.write(context, it.copy(postedAtMillis = it.postedAtMillis - ms)) }

    private val visit get() = VisitLock.read(context)!!
    private val alert: Notification? get() = nm.activeNotifications.singleOrNull()?.notification
    private val silent get() = alert!!.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0
    private val title get() = alert!!.extras.getString(Notification.EXTRA_TITLE)

    /** The stores the alert opens with, in order; the stored copy must always agree. */
    private fun shown(): String {
        val options = JSONObject(shadowOf(alert!!.contentIntent).savedIntent.getStringExtra(NotificationHelper.EXTRA_OPTIONS_JSON)!!)
            .getJSONArray("options")
        val names = (0 until options.length()).joinToString("") { options.getJSONObject(it).getString("merchant_id") }
        assertEquals(names, visit.shown!!.options.joinToString("") { it.merchantId })
        return names
    }

    private fun assertUntouched(names: String) {
        assertEquals(names, shown())
        assertFalse("not posted again", silent)
    }

    @Test fun `a rougher later check at another of the stores puts it first, silently and as the same alert`() {
        stores("T" to 0.0, "B" to 4.0, "H" to 8.0)
        stopAt(0.0, accuracy = 7f)
        assertUntouched("TBH")
        val first = visit
        val token = shadowOf(alert!!.actions[0].actionIntent).savedIntent.getLongExtra(AlertFeedback.EXTRA_TOKEN, 0L)
        val displayed = alert!!.`when`

        val sample = first.shownSampleMillis!!
        SystemClock.sleep(60_000L)
        NotificationHelper.wallClock = { displayed + SystemClock.elapsedRealtime() - sample }
        try { stopAt(5.0, accuracy = 13f) } finally { NotificationHelper.wallClock = System::currentTimeMillis }

        assertEquals("BHT", shown())
        assertTrue(silent)
        assertEquals("You may be at one of these", title)
        assertEquals("displayed time", displayed, alert!!.`when`)
        assertEquals("lifetime", sample + 30 * 60_000L, SystemClock.elapsedRealtime() + alert!!.timeoutAfter)
        alert!!.actions.forEach {
            assertEquals(token, shadowOf(it.actionIntent).savedIntent.getLongExtra(AlertFeedback.EXTRA_TOKEN, 0L))
        }
        assertEquals("the visit keeps what the alert first named", first.stores, visit.stores)
        assertEquals(first.postedAtMillis, visit.postedAtMillis)
        assertEquals(first.postedElapsedNanos, visit.postedElapsedNanos)
        assertEquals(sample, visit.shownSampleMillis)
        assertEquals(first.attemptToken, visit.attemptToken)
        assertTrue("the anchor's time still moves", visit.anchorNanos > first.anchorNanos)
        assertEquals("one alert counted", listOf(DwellOutcome.POSTED), outcomes)
        val counts = ArrivalDiagnostics.read(context).lines()
        assertEquals(1, counts.count { it == "OUTCOME_POSTED" })
        assertTrue("OUTCOME_SAME_VISIT" in counts)
    }

    @Test fun `a store the alert never named blocks the correction`() {
        stores("K" to 0.0, "M" to 16.0, "W" to 40.0)
        stopAt(3.0)
        stopAt(27.0)
        assertUntouched("KM")
    }

    @Test fun `a list shrinks to the store in reach, and the other one is still the same visit`() {
        stores("S" to 0.0, "C" to 16.0)
        stopAt(3.0)
        val named = visit.stores
        stopAt(-10.0)
        assertEquals("S", shown())
        assertTrue(silent)
        assertEquals("You're near Synthetic S", title)
        assertEquals(named, visit.stores)
        postedEarlier(VisitLock.CORRECTION_MS)
        stopAt(25.0)
        assertEquals("S", shown())
        assertEquals("no second alert", listOf(DwellOutcome.POSTED), outcomes)
        assertTrue("still at the alert's stores", visit.sightings.isEmpty())
    }

    @Test fun `another first store keeps the rest, and the first one can lead again`() {
        kAndM()
        stopAt(3.0)
        val posted = visit.postedAtMillis - 60_000L
        postedEarlier(60_000L)
        assertNull(CooldownStore(context).lastMerchantNotified("M"))
        stopAt(25.0)
        assertEquals("MK", shown())
        assertEquals("cooldown from the alert, not from now", posted, CooldownStore(context).lastMerchantNotified("M"))
        stopAt(25.0)
        assertEquals("drifting twice still keeps K", "MK", shown())
        stopAt(-10.0)
        assertEquals("K", shown())
        assertEquals(listOf(DwellOutcome.POSTED), outcomes)
    }

    @Test fun `a single-store alert and an unchanged list are not posted again`() {
        kAndM()
        stopAt(3.0)
        stopAt(3.0)
        assertUntouched("KM")
        resetArrivalPersistence(context)
        stopAt(-10.0)
        stopAt(3.0)
        assertUntouched("K")
    }

    @Test fun `the usual store stays first and may only lose the others`() {
        kAndM()
        write("K", 0.0, pickedAt = 1_000L)
        stopAt(3.0)
        assertEquals("You're probably at Synthetic K", title)
        stopAt(25.0)
        assertUntouched("KM")
        stopAt(-10.0)
        assertEquals("K", shown())
        assertTrue(silent)
        stopAt(25.0)
        assertEquals("still not moved once alone", "K", shown())
    }

    @Test fun `a store picked since the alert leads the usual way`() {
        kAndM()
        stopAt(3.0)
        write("M", 16.0, pickedAt = 1_000L)
        stopAt(3.0)
        assertEquals("MK", shown())
        assertTrue(silent)
        assertEquals("You're probably at Synthetic M", title)
    }

    @Test fun `nothing is corrected from five minutes after the alert`() {
        kAndM()
        stopAt(3.0)
        postedEarlier(VisitLock.CORRECTION_MS)
        stopAt(25.0)
        assertUntouched("KM")
    }

    @Test fun `an opened or dismissed alert does not come back`() {
        kAndM()
        stopAt(3.0)
        NotificationHelper.cancelDwell(context)
        stopAt(25.0)
        assertNull(alert)
        assertEquals("K", visit.shown!!.primary.merchantId)
        assertNull(CooldownStore(context).lastMerchantNotified("M"))
    }

    @Test fun `a marked alert keeps its Marked notice`() {
        kAndM()
        stopAt(3.0)
        AlertFeedbackReceiver().onReceive(context, shadowOf(alert!!.actions[0].actionIntent).savedIntent)
        assertEquals("Marked: none of these", title)
        stopAt(25.0)
        assertEquals("Marked: none of these", title)
        assertEquals("K", visit.shown!!.primary.merchantId)
    }

    @Test fun `after a departure the next check is a new alert, not a correction`() {
        kAndM()
        stopAt(3.0)
        val token = visit.attemptToken
        SystemClock.sleep(1_000L)
        VisitLock.observeDeparture(context, fix(3.0, speed = 12f))
        assertNull(alert)
        stopAt(25.0)
        assertUntouched("M")
        assertNotEquals(token, visit.attemptToken)
    }

    @Test fun `a store muted since the alert is left out`() {
        stores("K" to 0.0, "M" to 16.0, "T" to 14.0)
        stopAt(3.0)
        assertUntouched("KTM")
        write("T", 14.0, muted = true)
        stopAt(16.0)
        assertEquals("MK", shown())
    }

    @Test fun `a check without its own fix corrects nothing`() {
        kAndM()
        stopAt(3.0)
        stopAt(25.0, measured = false)
        assertUntouched("KM")
    }

    @Test fun `a verified check gives an uncertain alert the resolved wording`() {
        kAndM()
        stopAt(3.0, measured = false)
        assertEquals("Nearby card advice", title)
        assertTrue(visit.shown!!.approximate)
        stopAt(25.0)
        assertEquals("MK", shown())
        assertEquals("You may be at one of these", title)
        assertFalse(visit.shown!!.approximate)
        assertEquals(listOf(DwellOutcome.POSTED_APPROXIMATE), outcomes)
    }

    @Test fun `a visit saved without the shown list still holds and is never corrected`() {
        kAndM()
        stopAt(3.0)
        val prefs = context.getSharedPreferences("swipewise_visit_lock", Context.MODE_PRIVATE)
        val saved = JSONObject(prefs.getString("visit", null)!!)
        assertNotNull(saved.remove("shown"))
        assertNotNull(saved.remove("shownSample"))
        prefs.edit().putString("visit", saved.toString()).commit()
        assertEquals(listOf("K", "M"), visit.merchantIds)
        assertNull(visit.shown)
        stopAt(25.0)
        assertFalse(silent)
        assertEquals("You may be at one of these", title)
        assertEquals(listOf(DwellOutcome.POSTED), outcomes)
    }

    @Test fun `the alert's sample time does not outlive a reboot`() {
        kAndM()
        stopAt(3.0)
        BootIdentity.testBootCount = 2
        assertNull(visit.shownSampleMillis)
        stopAt(25.0)
        assertUntouched("KM")
        assertEquals(listOf(DwellOutcome.POSTED), outcomes)
    }
}
