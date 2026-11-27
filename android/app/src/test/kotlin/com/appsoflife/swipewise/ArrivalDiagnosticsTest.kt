package com.appsoflife.swipewise

import android.content.Context
import java.io.File
import java.util.concurrent.Executor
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
class ArrivalDiagnosticsTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val oldFile: File get() = File(context.noBackupFilesDir, "arrival-diagnostics.log")
    private lateinit var database: DiagnosticsDatabase
    private lateinit var controller: DiagnosticsController
    private lateinit var adapter: ArrivalDiagnostics.Adapter
    private val pending = mutableListOf<Runnable>()

    @Before fun setup() {
        File(context.noBackupFilesDir, "diagnostics-v1.db").delete()
        oldFile.delete()
        database = DiagnosticsDatabase(context)
        controller = DiagnosticsController(database, "https://diagnostics.example", Executor { pending.add(it) })
        adapter = ArrivalDiagnostics.Adapter(controller)
    }

    @After fun cleanup() { database.close(); oldFile.delete() }
    private fun drain() { pending.toList().forEach { it.run() }; pending.clear() }
    private fun enable() = controller.configure(1, "https://diagnostics.example", DiagnosticsController.DisclosureAction.CONTINUE_WITH)

    @Test fun `no file is created and disabled adapter records nothing`() {
        adapter.record(ArrivalDiagnostics.Event.BOOT)
        drain()
        assertEquals("", adapter.read())
        assertFalse(oldFile.exists())
    }

    @Test fun `old file remains byte identical while new codes live in sqlite`() {
        val original = "old historical capture\n".toByteArray()
        oldFile.writeBytes(original)
        enable()
        adapter.record(ArrivalDiagnostics.Event.FRESH_RETRY)
        adapter.outcome(DwellOutcome.STALE_FIX)
        drain()
        assertEquals("FRESH_RETRY\nOUTCOME_STALE_FIX\n", adapter.read())
        adapter.clear()
        drain()
        assertEquals("", adapter.read())
        assertArrayEquals(original, oldFile.readBytes())
        controller.setSharing(false)
        adapter.record(ArrivalDiagnostics.Event.BOOT)
        drain()
        assertEquals("", adapter.read())
        assertArrayEquals(original, oldFile.readBytes())
    }
}
