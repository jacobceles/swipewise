package com.appsoflife.swipewise

import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowPowerManager

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OfferSyncServiceTest {
    private val context = RuntimeEnvironment.getApplication()
    private val notes = context.getSystemService(NotificationManager::class.java)
    private val adding = OfferSyncService.Note("Syncing Chase offers", "41 of 900 added", 41, 900, "Open SwipeWise. 41 of 900 added.")

    @After
    fun tearDown() = OfferSyncService.rest(context)

    private fun started(note: OfferSyncService.Note): ServiceController<OfferSyncService> {
        OfferSyncService.work(context, note)
        return Robolectric.buildService(OfferSyncService::class.java, Intent()).create().startCommand(0, 1)
    }

    private fun text(id: Int) = notes.activeNotifications.firstOrNull { it.id == id }?.notification?.extras?.getString(Notification.EXTRA_TEXT)

    @Test
    fun `runs with its progress, keeps the phone awake for a while only, and lets go`() {
        val service = started(adding)
        assertTrue(OfferSyncService.isRunning)
        assertEquals("41 of 900 added", shadowOf(service.get()).lastForegroundNotification.extras.getString(Notification.EXTRA_TEXT))
        val lock = ShadowPowerManager.getLatestWakeLock()
        assertTrue(lock.isHeld)

        OfferSyncService.work(context, adding.copy(body = "51 of 900 added", done = 51))
        assertEquals("51 of 900 added", text(41003))

        service.destroy()
        assertFalse(OfferSyncService.isRunning)
        assertFalse(lock.isHeld)
    }

    @Test
    fun `an app closed while adding says how to go on`() {
        val service = started(adding)
        service.get().onTaskRemoved(null)
        assertEquals("Open SwipeWise. 41 of 900 added.", text(41001))
    }

    @Test
    fun `Android's daily limit ends it and says how to go on`() {
        val service = started(adding)
        service.get().onTimeout(1, 0)
        assertFalse(OfferSyncService.isRunning)
        assertEquals("Open SwipeWise. 41 of 900 added.", text(41001))
    }

    @Test
    fun `an app closed while only reading says nothing`() {
        val service = started(adding.copy(cutOff = null))
        service.get().onTaskRemoved(null)
        assertNull(text(41001))
    }

    @Test
    fun `a sync that goes on right after a sign-in gets a new service`() {
        val first = started(adding)
        OfferSyncService.rest(context)
        val second = started(adding)
        first.destroy()
        assertTrue(OfferSyncService.isRunning)
        second.destroy()
        assertFalse(OfferSyncService.isRunning)
    }

    @Test
    fun `a sync that ended before the service was up starts nothing`() {
        OfferSyncService.work(context, adding)
        OfferSyncService.rest(context)
        val service = Robolectric.buildService(OfferSyncService::class.java, Intent()).create().startCommand(0, 1)
        assertFalse(OfferSyncService.isRunning)
        assertTrue(shadowOf(service.get()).isStoppedBySelf)
    }
}
