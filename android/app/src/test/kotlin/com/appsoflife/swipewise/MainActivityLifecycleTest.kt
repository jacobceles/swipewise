package com.appsoflife.swipewise

import android.app.Activity
import android.os.Bundle
import io.flutter.embedding.android.FlutterActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import org.robolectric.shadows.ShadowActivity

/** Flutter's engine can't start under Robolectric; only MainActivity's own lifecycle code runs. */
@Implements(FlutterActivity::class)
class ShadowEngineFreeFlutterActivity : ShadowActivity() {
    @RealObject private lateinit var real: FlutterActivity

    private fun superCalled() {
        Activity::class.java.getDeclaredField("mCalled").apply { isAccessible = true }.setBoolean(real, true)
    }

    @Implementation protected fun onCreate(savedInstanceState: Bundle?) = superCalled()
    @Implementation override fun onDestroy() = superCalled()
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [ShadowEngineFreeFlutterActivity::class],
    instrumentedPackages = ["io.flutter.embedding.android"])
class MainActivityLifecycleTest {
    /// onCreate counts the instance first; its later WorkManager scheduling can't run
    /// here (unit tests carry no Android resources), so that throw is expected.
    private fun created(): ActivityController<MainActivity> =
        Robolectric.buildActivity(MainActivity::class.java).also { runCatching { it.create() } }

    @Test fun `a recreated activity created before the old one is destroyed keeps the UI alive`() {
        MainActivity.uiAlive.set(0)
        val old = created()
        val recreated = created()
        assertEquals(2, MainActivity.uiAlive.get())
        old.destroy()
        assertTrue("The new instance is still alive", MainActivity.uiAlive.get() > 0)
        recreated.destroy()
        assertEquals(0, MainActivity.uiAlive.get())
    }
}
