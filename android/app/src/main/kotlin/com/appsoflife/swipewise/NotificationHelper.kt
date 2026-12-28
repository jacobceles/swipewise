package com.appsoflife.swipewise

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

class NotificationHelper(private val context: Context) {

    init {
        ensureChannel()
    }

    private fun ensureChannel() {
        // Channels arrived in API 26; below that NotificationCompat posts without one.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Card recommendations",
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = "Notifies you which card to use when you arrive at a store."
            }
            nm.createNotificationChannel(channel)
        }
        if (nm.getNotificationChannel(QUIET_CHANNEL_ID) == null) {
            // No sound, pop-up or status bar icon: the alert only sits in the shade.
            nm.createNotificationChannel(NotificationChannel(QUIET_CHANNEL_ID, "Quiet store alerts",
                NotificationManager.IMPORTANCE_MIN).apply {
                description = "A card recommendation waits here quietly until it's clear you've stopped at the store."
                setShowBadge(false)
            })
        }
    }

    /// False when the person turned the quiet notifications off, but not the alerts themselves.
    fun canPostQuiet(): Boolean = Build.VERSION.SDK_INT < Build.VERSION_CODES.O || NotificationManagerCompat.from(context)
        .getNotificationChannel(QUIET_CHANNEL_ID)?.importance != NotificationManager.IMPORTANCE_NONE

    /// True means submitted to Android, not proof of presentation or audibility.
    /// [sampleElapsedMillis] is when the advice was verified, on the monotonic clock:
    /// its age sets the lifetime, so a wall-clock step can't drop or stretch it.
    fun postDwell(
        meta: MerchantMeta,
        sampleElapsedMillis: Long = SystemClock.elapsedRealtime(),
        attemptToken: Long? = null,
        // Undo or a corrected list: update what is showing in place without sound or vibration.
        silent: Boolean = false,
        // Only in the shade, not on the lock screen or a watch, until Looks posts it again.
        quiet: Boolean = false,
    ): Boolean {
        val age = SystemClock.elapsedRealtime() - sampleElapsedMillis
        if (age !in 0 until ARRIVAL_TTL_MS) return false
        val nm = NotificationManagerCompat.from(context)
        if (!nm.areNotificationsEnabled()) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            nm.getNotificationChannel(CHANNEL_ID)?.importance == NotificationManager.IMPORTANCE_NONE
        ) {
            return false
        }
        val title: String
        val body: String
        if (meta.approximate) {
            title = if (meta.isCluster) "Nearby card advice" else "You may be near ${meta.primary.name}"
            body = if (meta.isCluster) formatClusterBody(meta.options.map { it.name }) else cardLine(meta.primary)
        } else if (meta.isCluster && meta.usualFirst) {
            // The user picked this store here before; the others stay one tap away.
            val opt = meta.primary
            title = "You're probably at ${opt.name}"
            body = "${cardLine(opt)} · or ${shortList(meta.options.drop(1).map { it.name }, 3)} — tap to switch"
        } else if (meta.isCluster) {
            val names = meta.options.map { it.name }
            title = "You may be at one of these"
            body = formatClusterBody(names)
        } else {
            val opt = meta.primary
            title = "You're near ${opt.name}"
            // Only here: at a store that isn't certain, its offer isn't either.
            body = cardLine(opt) + offerLine(opt)
        }

        val openIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            // Keep uncertainty when either a single-store or cluster tap opens.
            putExtra(EXTRA_OPTIONS_JSON, notificationPayload(meta))
        }
        val contentIntent = PendingIntent.getActivity(
            context,
            // One arrival at a time, so one request code; per-merchant codes piled up.
            CONTENT_REQUEST_CODE,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val builder = builder(quiet)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setWhen(wallClock() - age) // Display only.
            .setTimeoutAfter(ARRIVAL_TTL_MS - age)
            .setAutoCancel(true)
            .setContentIntent(contentIntent)
            .setOnlyAlertOnce(silent)
        // Feedback is diagnostics: only for a dwell attempt, and only while collection is on.
        if (attemptToken != null && AlertFeedback.collecting(context)) {
            fun mark(label: AlertFeedback.Label, title: String, requestCode: Int) {
                val intent = Intent(context, AlertFeedbackReceiver::class.java).apply {
                    action = AlertFeedback.ACTION_MARK
                    putExtra(AlertFeedback.EXTRA_TOKEN, attemptToken)
                    putExtra(AlertFeedback.EXTRA_EPOCH, GeofencePlugin.currentAccountEpoch(context))
                    putExtra(AlertFeedback.EXTRA_META, AlertFeedback.metaJson(meta))
                    putExtra(AlertFeedback.EXTRA_SAMPLE, sampleElapsedMillis)
                    putExtra(AlertFeedback.EXTRA_LABEL, label.name)
                }
                // Own request codes: one PendingIntent would overwrite the other's label.
                builder.addAction(0, title, PendingIntent.getBroadcast(
                    context, requestCode, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                ))
            }
            mark(AlertFeedback.Label.WRONG_STORE, if (meta.isCluster) "None of these" else "Wrong store", MARK_REQUEST_CODE)
            mark(AlertFeedback.Label.PASSING, "Just passing", PASSING_REQUEST_CODE)
        }
        val notification = builder.build()

        return try {
            // Only-alert-once silences an update, not a new post, so silent skips the cancel.
            if (!silent) cancelDwell(context)
            nm.notify(ARRIVAL_TAG, 0, notification)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val channel = nm.getNotificationChannel(if (quiet) QUIET_CHANNEL_ID else CHANNEL_ID)
                WalkinLog.w("notification submitted age_ms=$age importance=${channel?.importance} " +
                    "sound=${channel?.sound != null} vibration=${channel?.shouldVibrate()}")
            } else {
                WalkinLog.w("notification submitted age_ms=$age")
            }
            true
        } catch (e: SecurityException) {
            // POST_NOTIFICATIONS not granted on Android 13+.
            false
        }
    }

    private fun builder(quiet: Boolean) = NotificationCompat.Builder(context, if (quiet) QUIET_CHANNEL_ID else CHANNEL_ID)
        // Before Android 8 this is all there is; after it the channel says the same.
        .setPriority(if (quiet) NotificationCompat.PRIORITY_MIN else NotificationCompat.PRIORITY_HIGH)
        .setVisibility(if (quiet) NotificationCompat.VISIBILITY_SECRET else NotificationCompat.VISIBILITY_PRIVATE)
        .setSilent(quiet)
        .setLocalOnly(quiet)

    /** Replaces the alert after its feedback button; silent, and gone with its Undo after [AlertFeedback.UNDO_MS]. */
    internal fun postMarked(cluster: Boolean, attemptToken: Long, label: AlertFeedback.Label, quiet: Boolean = false) {
        val undo = Intent(context, AlertFeedbackReceiver::class.java).apply {
            action = AlertFeedback.ACTION_UNDO
            putExtra(AlertFeedback.EXTRA_TOKEN, attemptToken)
        }
        val notification = builder(quiet)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(when {
                label == AlertFeedback.Label.PASSING -> "Marked as just passing"
                cluster -> "Marked: none of these"
                else -> "Marked as wrong store"
            })
            .setContentText("Thanks — this helps fix store alerts.")
            .setOnlyAlertOnce(true)
            .setTimeoutAfter(AlertFeedback.UNDO_MS)
            .addAction(0, "Undo", PendingIntent.getBroadcast(
                context, UNDO_REQUEST_CODE, undo, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            ))
            .build()
        try {
            NotificationManagerCompat.from(context).notify(ARRIVAL_TAG, 0, notification)
        } catch (_: SecurityException) {
            // POST_NOTIFICATIONS revoked since the alert.
        }
    }

    private fun cardLine(opt: MerchantOption): String {
        if (opt.bestCardName.isNullOrEmpty()) return opt.noCardReason ?: "Open SwipeWise to see the best card here."
        // The cheapest card here, but not one that earns.
        if (opt.bestCost == 0.0) return "${opt.bestCardName} has no foreign fee here"
        opt.bestCost?.let { return "${opt.bestCardName} costs least here, about ${formatRate(it, null)} after fees" }
        val rate = opt.bestRate?.let { formatRate(it, opt.bestCurrency) }
        return if (rate != null) "Use ${opt.bestCardName} for $rate" else "Use ${opt.bestCardName}"
    }

    private fun offerLine(opt: MerchantOption): String =
        if (opt.offer == null || opt.offerEndsAt?.let { wallClock() >= it } == true ||
            !AlertOffers.has(context, opt.offerKey)) "" else "\nOffer: ${opt.offer}"

    private fun formatClusterBody(names: List<String>): String {
        if (names.size <= 2) return "${names.joinToString(" or ")} — tap to pick"
        if (names.size > 4) return "${shortList(names, 4)} — tap to pick"
        val front = names.dropLast(1).joinToString(", ")
        return "$front, or ${names.last()} — tap to pick"
    }

    /** Up to [max] names; past that, one fewer and a count, so "+N more" is never "+1 more". */
    private fun shortList(names: List<String>, max: Int): String =
        if (names.size <= max) names.joinToString(", ")
        else "${names.take(max - 1).joinToString(", ")} +${names.size - max + 1} more"

    private fun notificationPayload(meta: MerchantMeta): String {
        val arr = JSONArray()
        for (o in meta.options) arr.put(o.toJson())
        return JSONObject()
            .put("version", 1)
            .put("confidence", if (meta.approximate) "approximate" else "resolved")
            .put("options", arr)
            .toString()
    }

    companion object {
        const val CHANNEL_ID = "swipewise_dwell"
        const val QUIET_CHANNEL_ID = "swipewise_quiet"
        const val EXTRA_OPTIONS_JSON = "swipewise.options_json"
        const val ARRIVAL_TTL_MS = 30L * 60_000L
        private const val ARRIVAL_TAG = "swipewise.arrival"
        private const val CONTENT_REQUEST_CODE = 0
        private const val MARK_REQUEST_CODE = 1
        private const val UNDO_REQUEST_CODE = 2
        private const val PASSING_REQUEST_CODE = 3
        /** Wall clock for the displayed time only; tests step it. */
        internal var wallClock: () -> Long = System::currentTimeMillis

        /** The alert (or its Marked notice) is still in the shade: not opened, dismissed or expired. */
        fun isShowing(context: Context): Boolean =
            (context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                .activeNotifications.any { it.tag == ARRIVAL_TAG }

        fun cancelDwell(context: Context) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
                // No channel IDs before Android 8: cancel only our known arrival.
                nm.cancel(ARRIVAL_TAG, 0)
                return
            }
            // Channel IDs also identify older per-merchant-ID arrivals without
            // cancelling payment reminders or bank-link progress.
            nm.activeNotifications.filter { it.notification.channelId == CHANNEL_ID || it.notification.channelId == QUIET_CHANNEL_ID }
                .forEach { nm.cancel(it.tag, it.id) }
        }

        /// "5%" for cash back, "5x points" / "2x miles" for a programme. A
        /// points card used to read "5%" (2026-10-19). Locale.US so a French
        /// phone doesn't print "1,5%".
        fun formatRate(rate: Double, currency: String?): String {
            val whole = rate.toLong()
            val n = if (rate == whole.toDouble()) "$whole" else String.format(Locale.US, "%.1f", rate)
            return when (currency) {
                "POINTS" -> "${n}x points"
                "MILES" -> "${n}x miles"
                else -> "$n%"
            }
        }
    }
}
