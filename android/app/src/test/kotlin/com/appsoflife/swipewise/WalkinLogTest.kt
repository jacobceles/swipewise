package com.appsoflife.swipewise

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WalkinLogTest {
    @After
    fun restore() {
        WalkinLog.enabled = BuildConfig.DEBUG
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
}
