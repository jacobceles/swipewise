package com.appsoflife.swipewise

import android.content.Context
import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class WalkinLogLegacyTest {
    private val context = RuntimeEnvironment.getApplication() as Context
    private fun plant(): File = File(context.filesDir, "walkin.log").also { it.writeText("Costco") }

    @Test fun deleteLegacyFileRemovesItAndToleratesAbsence() {
        val f = plant()
        WalkinLog.deleteLegacyFile(context)
        assertFalse(f.exists())
        WalkinLog.deleteLegacyFile(context)
    }

    @Test fun clearAllAndCancelAllRemoveIt() {
        val f = plant()
        DwellAlarms.clearAll(context)
        assertFalse(f.exists())
        plant()
        DwellAlarms.cancelAll(context)
        assertFalse(f.exists())
    }
}
