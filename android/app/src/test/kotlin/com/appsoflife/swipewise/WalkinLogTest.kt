package com.appsoflife.swipewise

import android.app.PendingIntent
import android.content.Context
import com.google.android.gms.common.api.Api
import com.google.android.gms.common.api.internal.ApiKey
import com.google.android.gms.location.GeofencingClient
import com.google.android.gms.location.GeofencingRequest
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.Tasks
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WalkinLogTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val log get() = File(context.noBackupFilesDir, "walkin-debug.log")
    private val rotated get() = File(context.noBackupFilesDir, "walkin-debug.log.1")

    @Before
    fun setUp() {
        log.delete()
        rotated.delete()
    }

    @After
    fun restore() {
        WalkinLog.enabled = BuildConfig.DEBUG
        WalkinLog.fileEnabled = false
        WalkinLog.attach(context) // Forgets the directory and deletes the files.
        WalkinLog.fileEnabled = BuildConfig.DEBUG
        WalkinLog.maxBytes = 512 * 1024
    }

    /** 2026-12-21: a revisit stayed silent and the log could not say whether the visit ever ended. */
    @Test
    fun `a visit that ends logs how, how long after its alert, and the fix's speed and accuracy only`() {
        BootIdentity.testBootCount = 1
        GeofencePlugin.accountEpoch = 1
        try {
            ShadowLog.clear()
            WalkinLog.enabled = true
            val posted = android.os.SystemClock.elapsedRealtimeNanos()
            VisitLock.write(context, VisitLock.anchored(FixObservation(10.0, 20.0, 10f, posted), System.currentTimeMillis(), "fence",
                listOf(MerchantOption("a", "Synthetic A", "Retail", "Card", 1.0)), uncertain = false, postedElapsedNanos = posted))
            android.os.SystemClock.sleep(65_000L)
            VisitLock.observeDeparture(context, android.location.Location("fused").apply {
                latitude = 10.0; longitude = 20.0; accuracy = 6f; speed = 15f
                elapsedRealtimeNanos = android.os.SystemClock.elapsedRealtimeNanos()
            })
            val line = ShadowLog.getLogsForTag("SW.walkin").map { it.msg }.single { it.startsWith("visit ended") }
            assertEquals("visit ended car_speed after_s=65 speed=15.0 acc=6.0", line)
        } finally {
            BootIdentity.testBootCount = null
        }
    }

    @Test
    fun `release builds write no walk-in lines, which name stores and place ids`() {
        ShadowLog.clear()
        WalkinLog.enabled = false
        WalkinLog.w("registerSet zones=1 ids=m_place-1 Store A")
        assertTrue(ShadowLog.getLogsForTag("SW.walkin").isEmpty())

        WalkinLog.enabled = true
        WalkinLog.w("debug line")
        assertEquals(listOf("debug line"), ShadowLog.getLogsForTag("SW.walkin").map { it.msg })
    }

    @Test
    fun `with the file off nothing is written and an old file is deleted`() {
        WalkinLog.fileEnabled = true
        WalkinLog.attach(context)
        WalkinLog.fileEnabled = false
        WalkinLog.w("fence ENTER cluster")
        assertFalse("No line once the file is off", log.exists())

        log.writeText("old line\n")
        rotated.writeText("older line\n")
        WalkinLog.attach(context)
        assertFalse(log.exists())
        assertFalse(rotated.exists())
        WalkinLog.w("fence ENTER cluster")
        assertFalse(log.exists())
    }

    @Test
    fun `only debug builds default the file on`() {
        val source = File("src/main/kotlin/com/appsoflife/swipewise/Walkin.kt").readText()
        assertTrue(source.contains("fileEnabled: Boolean = BuildConfig.DEBUG"))
    }

    @Test
    fun `the file rotates once and stays bounded`() {
        WalkinLog.fileEnabled = true
        WalkinLog.maxBytes = 200
        WalkinLog.attach(context)
        repeat(50) { WalkinLog.w("line $it padding padding padding") }
        assertTrue(rotated.exists())
        val lineBound = 120
        assertTrue(log.length() < 200 + lineBound)
        assertTrue(rotated.length() < 200 + lineBound)
        assertTrue(log.readText().contains("line 49 "))
    }

    @Test
    fun `a line carries the UTC time and the uptime`() {
        WalkinLog.fileEnabled = true
        WalkinLog.attach(context)
        WalkinLog.w("dwell decision POST")
        val line = log.readText()
        assertTrue(line, Regex("""^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(\.\d+)?Z \[\+\d+s] dwell decision POST\n$""")
            .matches(line))
    }

    @Test
    fun `sign-out deletes the debug log`() {
        WalkinLog.fileEnabled = true
        val plugin = GeofencePlugin().apply { initialize(context, RemovingClient()) }
        WalkinLog.w("fence ENTER cluster")
        WalkinLog.alert(listOf("alert token=1 fence=m_a"))
        rotated.writeText("older line\n")
        File(context.noBackupFilesDir, "walkin-alerts.log.1").writeText("older alert\n")
        assertTrue(log.exists())
        assertTrue(File(context.noBackupFilesDir, "walkin-alerts.log").exists())

        val result = ChannelResult()
        plugin.onMethodCall(MethodCall("clearAccountState", null), result)
        ShadowLooper.idleMainLooper()
        assertEquals(1, result.calls)
        assertFalse(log.exists())
        assertFalse(rotated.exists())
        assertFalse(File(context.noBackupFilesDir, "walkin-alerts.log").exists())
        assertFalse(File(context.noBackupFilesDir, "walkin-alerts.log.1").exists())
    }

    @Test
    fun `the alert record rotates once on its own and is off with the file`() {
        val record = File(context.noBackupFilesDir, "walkin-alerts.log")
        WalkinLog.fileEnabled = true
        WalkinLog.alertMaxBytes = 200
        WalkinLog.attach(context)
        try {
            repeat(50) { WalkinLog.alert(listOf("alert token=$it", "  #1 offered edge=0")) }
            assertTrue(File(context.noBackupFilesDir, "walkin-alerts.log.1").exists())
            assertTrue(record.length() < 200 + 120)
            assertTrue(record.readText().contains("alert token=49\n"))
            assertFalse("The walk-in log is a separate file", log.exists())
        } finally {
            WalkinLog.alertMaxBytes = 256 * 1024
        }
        WalkinLog.fileEnabled = false
        WalkinLog.attach(context)
        assertFalse(record.exists())
        WalkinLog.alert(listOf("alert token=50"))
        assertFalse(record.exists())
    }

    @Test
    fun `sign-out deletes pending alert feedback before it returns`() {
        val plugin = GeofencePlugin().apply { initialize(context, RemovingClient()) }
        val prefs = context.getSharedPreferences("swipewise_alert_feedback", Context.MODE_PRIVATE)
        prefs.edit().putString("7", "{\"meta\":\"Shop A\"}").commit()

        val result = ChannelResult()
        plugin.onMethodCall(MethodCall("clearAccountState", null), result)
        ShadowLooper.idleMainLooper()
        assertEquals(1, result.calls)
        assertTrue(prefs.all.isEmpty())
    }

    private class ChannelResult : MethodChannel.Result {
        var calls = 0
        override fun success(result: Any?) { calls++ }
        override fun error(code: String, message: String?, details: Any?) { calls++ }
        override fun notImplemented() { calls++ }
    }

    private class RemovingClient : GeofencingClient {
        override fun getApiKey(): ApiKey<Api.ApiOptions.NoOptions> = error("No real GMS client in offline tests")
        override fun addGeofences(request: GeofencingRequest, pi: PendingIntent): Task<Void> = error("Unexpected add")
        override fun removeGeofences(pi: PendingIntent): Task<Void> = Tasks.forResult(null)
        override fun removeGeofences(ids: List<String>): Task<Void> = Tasks.forResult(null)
    }
}
