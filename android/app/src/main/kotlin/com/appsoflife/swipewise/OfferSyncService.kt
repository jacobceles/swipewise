package com.appsoflife.swipewise

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat

/**
 * Lets a sync of bank offers go on when the person leaves the app or locks the
 * phone: without it, Android cuts the network and stops the bank's page. Runs
 * only while a sync they started reads or adds, never while it waits for them.
 */
class OfferSyncService : Service() {
    /** What the notification says. [cutOff] is for when the app is closed midway, null when nothing was begun. */
    data class Note(val title: String, val body: String, val done: Int, val total: Int, val cutOff: String?)

    private var cpu: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val note = note
        if (note == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            ServiceCompat.startForeground(this, NOTE_ID, progress(this, note), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            running = this
            stayAwake()
        } catch (e: Exception) {
            // The app left the screen just now, or used up Android's daily time. The sync pauses then.
            Log.w(TAG, "sync can't go on in the background: ${e.javaClass.simpleName}")
            stopSelf()
        }
        return START_NOT_STICKY
    }

    /** Each step of the sync asks again, so a sync that is stuck doesn't keep the phone awake. */
    @SuppressLint("WakelockTimeout")
    private fun stayAwake() {
        val lock = cpu ?: getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "swipewise:offers")
            .apply { setReferenceCounted(false) }
            .also { cpu = it }
        lock.acquire(AWAKE_MS)
    }

    override fun onTaskRemoved(rootIntent: Intent?) = cutOff(this)

    /** Android's daily limit. The sync waits for the network until the app is back. */
    override fun onTimeout(startId: Int, fgsType: Int) = cutOff(this)

    override fun onDestroy() {
        if (running === this) running = null
        cpu?.takeIf { it.isHeld }?.release()
    }

    companion object {
        private const val TAG = "SW.offers"
        private const val CHANNEL_ID = "swipewise_offers_sync"
        private const val NOTE_ID = 41003

        /** The same as "Adding offers is paused" (`offer_notifications.dart`), which the app clears. */
        private const val CUT_OFF_ID = 41001
        private const val AWAKE_MS = 5 * 60_000L

        private var note: Note? = null

        @SuppressLint("StaticFieldLeak") // Cleared in onDestroy.
        private var running: OfferSyncService? = null

        val isRunning get() = running != null

        /** Starts the service, or updates its notification. Android allows a start only while the app is on screen. */
        fun work(context: Context, now: Note) {
            note = now
            val service = running
            if (service != null) {
                service.stayAwake()
                post(service, NOTE_ID, progress(service, now))
                return
            }
            // Not startForegroundService: that crashes the app when the sync ends before the service is up.
            runCatching { context.startService(Intent(context, OfferSyncService::class.java)) }
        }

        fun rest(context: Context) {
            note = null
            // Not only when it is destroyed: [work] may ask for a new one before that.
            running = null
            context.stopService(Intent(context, OfferSyncService::class.java))
        }

        /** Nothing goes on from here: the app was closed, or Android took its screen or the service away. */
        fun cutOff(context: Context) {
            val left = note?.cutOff
            rest(context)
            if (left == null) return
            post(context, CUT_OFF_ID, base(context, "Adding offers is paused", left).setAutoCancel(true).build())
        }

        private fun progress(context: Context, note: Note): Notification =
            base(context, note.title, note.body)
                .setOngoing(true)
                .setProgress(note.total, note.done, note.total == 0)
                .build()

        private fun base(context: Context, title: String, body: String): NotificationCompat.Builder {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.getSystemService(NotificationManager::class.java).createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, "Bank offers sync", NotificationManager.IMPORTANCE_LOW).apply {
                        description = "Progress while your bank's offers are added."
                        setShowBadge(false)
                    },
                )
            }
            val open = PendingIntent.getActivity(
                context, 0,
                Intent(context, MainActivity::class.java)
                    .setAction(Intent.ACTION_MAIN)
                    .addCategory(Intent.CATEGORY_LAUNCHER)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            return NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(title)
                .setContentText(body)
                .setContentIntent(open)
                .setSilent(true)
        }

        @SuppressLint("MissingPermission") // Without it nothing shows, and the sync still goes on.
        private fun post(context: Context, id: Int, n: Notification) = NotificationManagerCompat.from(context).notify(id, n)
    }
}
