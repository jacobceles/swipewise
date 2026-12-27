package com.appsoflife.swipewise

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.location.Location
import android.os.Build
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import org.junit.Test
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NotificationLifecycleTest {
    private fun meta(id: String) = MerchantMeta("m_$id", listOf(
        MerchantOption(id, id, "Dining", "Card", 3.0),
    ))

    @Test
    @Config(sdk = [24, 25, 34])
    fun `one current arrival replaces old advice and disable cleanup preserves other notifications`() {
        val context = RuntimeEnvironment.getApplication() as Context
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(NotificationChannel("other", "Other", NotificationManager.IMPORTANCE_DEFAULT))
        }
        nm.notify("other", 17, NotificationCompat.Builder(context, "other").setSmallIcon(android.R.drawable.ic_dialog_info).build())
        val helper = NotificationHelper(context)
        assertTrue(helper.postDwell(meta("A")))
        assertTrue(helper.postDwell(meta("B")))
        val arrivals = nm.activeNotifications.filter { it.tag == "swipewise.arrival" }
        assertEquals(1, arrivals.size)
        assertEquals("You're near B", arrivals.single().notification.extras.getString(Notification.EXTRA_TITLE))
        assertEquals(2, nm.activeNotifications.size)
        NotificationHelper.cancelDwell(context)
        assertEquals("other", nm.activeNotifications.single().tag)
    }

    @Test fun `an alert and its marked reply carry the app's own icon`() {
        val context = RuntimeEnvironment.getApplication() as Context
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val helper = NotificationHelper(context)
        fun icon() = nm.activeNotifications.single().notification.smallIcon.resId
        assertTrue(helper.postDwell(meta("A")))
        assertEquals(R.drawable.ic_notification, icon())
        helper.postMarked(false, 1L, AlertFeedback.Label.PASSING)
        assertEquals(R.drawable.ic_notification, icon())
    }

    @Test fun `expiry is anchored to original verification not a later post`() {
        val context = RuntimeEnvironment.getApplication() as Context
        SystemClock.sleep(1_000_000L)
        val helper = NotificationHelper(context)
        val verified = SystemClock.elapsedRealtime() - 5 * 60_000L
        assertTrue(helper.postDwell(meta("A"), verified))
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val notification = nm.activeNotifications.single().notification
        assertTrue(System.currentTimeMillis() - 5 * 60_000L - notification.`when` in 0L..1_000L)
        assertEquals(25 * 60_000L, notification.timeoutAfter)
        assertFalse(helper.postDwell(meta("old"), SystemClock.elapsedRealtime() - NotificationHelper.ARRIVAL_TTL_MS - 1))
        assertFalse("a sample from the future is not advice", helper.postDwell(meta("future"), SystemClock.elapsedRealtime() + 1))
        assertEquals(1, nm.activeNotifications.size)
    }

    @Test fun `a backward wall clock step neither drops nor stretches the advice`() {
        val context = RuntimeEnvironment.getApplication() as Context
        SystemClock.sleep(1_000_000L)
        val verified = SystemClock.elapsedRealtime() - 60_000L
        val stepped = System.currentTimeMillis() - 10 * 60_000L
        NotificationHelper.wallClock = { stepped }
        try {
            assertTrue(NotificationHelper(context).postDwell(meta("A"), verified))
        } finally {
            NotificationHelper.wallClock = System::currentTimeMillis
        }
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val notification = nm.activeNotifications.single().notification
        assertEquals(29 * 60_000L, notification.timeoutAfter)
        assertEquals("display time follows the wall clock", stepped - 60_000L, notification.`when`)
    }

    @Test fun `every arrival uses one content intent request code`() {
        val context = RuntimeEnvironment.getApplication() as Context
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val codes = listOf("A", "B").map { id ->
            assertTrue(NotificationHelper(context).postDwell(meta(id)))
            org.robolectric.Shadows.shadowOf(nm.activeNotifications.single().notification.contentIntent).requestCode
        }
        assertEquals(1, codes.toSet().size)
    }

    @Test fun `fallback advice does not claim a precise store or remembered presence`() {
        val context = RuntimeEnvironment.getApplication() as Context
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val helper = NotificationHelper(context)
        assertTrue(helper.postDwell(meta("A").copy(approximate = true)))
        assertEquals("You may be near A", nm.activeNotifications.single().notification.extras.getString(Notification.EXTRA_TITLE))
        val cluster = meta("A").copy(options = meta("A").options + meta("B").options,
            usualFirst = true, approximate = true)
        assertTrue(helper.postDwell(cluster))
        assertEquals("Nearby card advice", nm.activeNotifications.single().notification.extras.getString(Notification.EXTRA_TITLE))
        assertEquals(30 * 60_000L, nm.activeNotifications.single().notification.timeoutAfter)
    }

    @Test
    @Config(sdk = [24, 25, 34])
    fun `confirmed departure cancels advice but a noisy nearby exit does not`() {
        val context = RuntimeEnvironment.getApplication() as Context
        SystemClock.sleep(1_000_000L)
        NotificationHelper(context).postDwell(meta("A"))
        VisitLock.write(context, visitAt(40.0, -100.0, "A"))
        fun fix(lat: Double) = Location("test").apply {
            latitude = lat; longitude = -100.0; accuracy = 10f
            elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
        }
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        VisitLock.observeDeparture(context, fix(40.0001))
        assertEquals(1, nm.activeNotifications.size)
        VisitLock.observeDeparture(context, fix(40.01))
        assertTrue(nm.activeNotifications.isEmpty())
        assertTrue(VisitLock.read(context)!!.departed)
    }

    @Test fun `channel cleanup also removes old per merchant arrival IDs`() {
        val context = RuntimeEnvironment.getApplication() as Context
        NotificationHelper(context)
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(123, NotificationCompat.Builder(context, NotificationHelper.CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_map).build())
        NotificationHelper.cancelDwell(context)
        assertTrue(nm.activeNotifications.isEmpty())
    }
}
