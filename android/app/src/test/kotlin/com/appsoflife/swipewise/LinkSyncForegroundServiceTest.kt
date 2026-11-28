package com.appsoflife.swipewise

import android.content.Context
import org.robolectric.RuntimeEnvironment
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class LinkSyncForegroundServiceTest {
    @Test fun stopWhenNotRunningDoesNotThrow() {
        val context = RuntimeEnvironment.getApplication() as Context
        LinkSyncForegroundService.stop(context)
    }
}
