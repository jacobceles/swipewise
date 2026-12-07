package com.appsoflife.swipewise

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject

/**
 * One tap on a store alert says it named the wrong place. The label waits [UNDO_MS] in
 * these local prefs, keyed by the alert's attempt token, so Undo can delete it; only then
 * may a report carry it ([DiagnosticsController] commits it). The entry keeps the alert's
 * advice so Undo can show it again; store names never reach a report. Diagnostics only:
 * nothing here touches mutes, picks, cooldowns, VisitLock or the dwell attempt.
 */
object AlertFeedback {
    private const val PREFS = "swipewise_alert_feedback"
    const val UNDO_MS = 10_000L
    const val EXTRA_TOKEN = "token"
    internal const val EXTRA_EPOCH = "epoch"
    internal const val EXTRA_META = "meta"
    internal const val EXTRA_SAMPLE = "sample"
    internal const val ACTION_MARK = "com.appsoflife.swipewise.ALERT_FEEDBACK_MARK"
    internal const val ACTION_UNDO = "com.appsoflife.swipewise.ALERT_FEEDBACK_UNDO"

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Effective collection now; false when diagnostics cannot tell. */
    fun collecting(context: Context): Boolean = try {
        DiagnosticsController.get(context).collecting()
    } catch (_: Exception) {
        false
    }

    internal fun metaJson(meta: MerchantMeta): String = JSONObject()
        .put("geofence_id", meta.geofenceId)
        .put("options", JSONArray().apply { meta.options.forEach { put(it.toJson()) } })
        .put("approximate", meta.approximate)
        .put("usual_first", meta.usualFirst)
        .toString()

    private fun metaFrom(raw: String): MerchantMeta {
        val o = JSONObject(raw)
        val options = o.getJSONArray("options")
        return MerchantMeta(
            geofenceId = o.getString("geofence_id"),
            options = (0 until options.length()).map { options.getJSONObject(it).toMerchantOption() },
            approximate = o.getBoolean("approximate"),
            usualFirst = o.getBoolean("usual_first"),
        )
    }

    fun mark(context: Context, intent: Intent) {
        val token = intent.getLongExtra(EXTRA_TOKEN, 0L)
        val epoch = intent.getLongExtra(EXTRA_EPOCH, -1L)
        val raw = intent.getStringExtra(EXTRA_META) ?: return
        if (epoch != GeofencePlugin.currentAccountEpoch(context) || !collecting(context)) {
            NotificationHelper.cancelDwell(context)
            return
        }
        // A second press keeps the first: one label, and its Undo window is not extended.
        if (prefs(context).contains(token.toString())) return
        val meta = try { metaFrom(raw) } catch (_: Exception) { NotificationHelper.cancelDwell(context); return }
        NotificationHelper(context).postMarked(meta.isCluster, token)
        // After the Marked notice, so its 10 s timeout ends before the label is due.
        prefs(context).edit().putString(token.toString(), JSONObject()
            .put("epoch", epoch)
            .put("pressed_at", SystemClock.elapsedRealtime())
            .put("boot", BootIdentity.getBootCount(context))
            .put("sample", intent.getLongExtra(EXTRA_SAMPLE, 0L))
            .put("meta", raw)
            .toString()).commit()
    }

    /** Within the window: forget the label and show the alert again as it was. */
    fun undo(context: Context, token: Long) {
        val raw = prefs(context).getString(token.toString(), null)
        prefs(context).edit().remove(token.toString()).commit()
        // Gone when the alert can't come back (expired, notifications off, or a damaged entry).
        val shown = raw != null && try {
            val entry = JSONObject(raw)
            entry.getLong("epoch") == GeofencePlugin.currentAccountEpoch(context) &&
                NotificationHelper(context).postDwell(metaFrom(entry.getString("meta")), entry.getLong("sample"), token, silent = true)
        } catch (_: Exception) {
            false
        }
        if (!shown) NotificationHelper.cancelDwell(context)
    }

    /**
     * The token of a label past its Undo window, for the next report. A label from an
     * earlier boot is past it (uptime restarted). Labels from another account epoch, and
     * damaged entries, are dropped here so they never block a report.
     */
    internal fun due(context: Context, elapsed: Long, boot: Int): Long? {
        val epoch = GeofencePlugin.currentAccountEpoch(context)
        var found: Long? = null
        for ((key, value) in prefs(context).all) {
            try {
                val entry = JSONObject(value as String)
                if (entry.getLong("epoch") != epoch) prefs(context).edit().remove(key).commit()
                else if (found == null &&
                    (entry.getInt("boot") != boot || elapsed - entry.getLong("pressed_at") !in 0 until UNDO_MS)) {
                    found = key.toLong()
                }
            } catch (_: Exception) {
                prefs(context).edit().remove(key).commit()
            }
        }
        return found
    }

    internal fun remove(context: Context, token: Long) {
        prefs(context).edit().remove(token.toString()).commit()
    }

    fun clear(context: Context) {
        prefs(context).edit().clear().commit()
    }
}

/** The alert's feedback button and the Marked notice's Undo. Never opens the app. */
class AlertFeedbackReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            AlertFeedback.ACTION_MARK -> AlertFeedback.mark(context, intent)
            AlertFeedback.ACTION_UNDO -> AlertFeedback.undo(context, intent.getLongExtra(AlertFeedback.EXTRA_TOKEN, 0L))
        }
    }
}
