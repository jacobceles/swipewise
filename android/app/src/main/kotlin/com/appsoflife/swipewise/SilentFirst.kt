package com.appsoflife.swipewise

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import com.google.android.gms.tasks.CancellationTokenSource

/// Policy 16: soon after car speed a stop is often a red light or a parking space (2026-12-26:
/// 14 of 24 alerts were traffic stops), so the alert is posted without a sound and buzzes
/// [BUZZ_DELAY_MS] later, unless a fix shows the phone drove off. The visit keeps what is owed
/// ([VisitLock.Visit.buzzDueNanos]); an alarm that no longer matches it does nothing.
internal object SilentFirst {
    const val CAR_WINDOW_NANOS = 120_000L * 1_000_000L
    const val BUZZ_DELAY_MS = 25_000L
    /// The look before the buzz wants to know about now: an older slow fix hides a car pulling away.
    private const val LOOK_MAX_AGE_NANOS = 3_000L * 1_000_000L
    /// Reports only: an alarm this long after its time was late.
    private const val LATE_NANOS = 10_000L * 1_000_000L
    const val ACTION = "com.appsoflife.swipewise.ALERT_BUZZ"
    const val EXTRA_TOKEN = "token"
    private const val REQ_BUZZ = 3003

    /// Whether the new alert [meta] is to be posted silently; its buzz is then already armed.
    /// Without an exact alarm it may come minutes late or never, so the alert buzzes at once.
    fun arm(context: Context, meta: MerchantMeta, token: Long, nowNanos: Long): Boolean {
        val car = RecentMotionStore.latestCarSpeed(context)
        if (meta.approximate || meta.dense || car == 0L || nowNanos - car !in 0..CAR_WINDOW_NANOS) return false
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val armed = try {
            (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || am.canScheduleExactAlarms()).also {
                if (it) am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    SystemClock.elapsedRealtime() + BUZZ_DELAY_MS, pendingIntent(context, token))
            }
        } catch (_: Exception) {
            false
        }
        WalkinLog.w("silent first: car_speed_s=${(nowNanos - car) / 1_000_000_000L} " +
            if (armed) "-> silent, buzz armed" else "but no exact alarm -> loud")
        return armed
    }

    /// The alarm: one fresh look, then the buzz unless the phone drove off meanwhile.
    fun due(context: Context, token: Long, pending: BroadcastReceiver.PendingResult?) {
        val visit = owed(context, token)
        if (visit == null) {
            WalkinLog.w("buzz alarm: nothing owed")
            ArrivalObserver.buzzUnwanted(context, token)
            pending?.finish()
            return
        }
        val ending = if (SystemClock.elapsedRealtimeNanos() - visit.buzzDueNanos > LATE_NANOS)
            DiagnosticsReport.Buzz.BUZZED_LATE else DiagnosticsReport.Buzz.BUZZED
        val epoch = GeofencePlugin.currentAccountEpoch(context)
        val floor = maxOf(visit.postedElapsedNanos, SystemClock.elapsedRealtimeNanos() - LOOK_MAX_AGE_NANOS)
        Arrival.readSteps(context, "buzz") {
            val cts = CancellationTokenSource()
            FreshLocationAcquisition.acquire(context, { floor }, ArrivalPolicy.MAX_FIX_AGE_MS, cts.token) { result ->
                try {
                    val fix = result.fix
                    if (fix != null && GeofencePlugin.currentAccountEpoch(context) == epoch) {
                        VisitLock.observeDeparture(context, fix)
                        RecentMotionStore.observe(context, fix.observation())
                        ArrivalObserver.sawFix(context, fix.observation())
                    }
                    // The look took up to 8 s: the alert may be gone, marked, replaced or have buzzed.
                    val now = owed(context, token)
                    WalkinLog.w("buzz alarm: end=${result.end} speed=${fix?.takeIf { it.hasSpeed() }?.speed} " +
                        "acc=${fix?.accuracy} owed=${now != null}")
                    // At car speed, by this look or any fix since, but too rough to end the visit: still
                    // owed, for [backstop].
                    val driving = RecentMotionStore.latestCarSpeed(context) > floor
                    if (now == null) ArrivalObserver.buzzUnwanted(context, token)
                    else if (!driving) buzz(context, now, ending)
                } finally {
                    cts.cancel()
                    pending?.finish()
                }
            }
        }
    }

    /// A check still at the alert's stores after the alarm should have run: late or lost, buzz now.
    fun backstop(context: Context, token: Long) {
        val due = VisitLock.read(context)?.buzzDueNanos ?: return
        if (due == 0L || SystemClock.elapsedRealtimeNanos() < due) return
        val visit = owed(context, token) ?: return ArrivalObserver.buzzUnwanted(context, token)
        WalkinLog.w("buzz: backstop")
        buzz(context, visit, DiagnosticsReport.Buzz.BUZZED_LATE)
    }

    /// Whether alert [token] is still silent on purpose: an Undo must not bring it back louder.
    fun waiting(context: Context, token: Long): Boolean =
        VisitLock.read(context)?.let { it.attemptToken == token && it.buzzDueNanos > 0L } == true

    /// The visit whose alert [token] still waits for its buzz, on screen and not marked.
    internal fun owed(context: Context, token: Long): VisitLock.Visit? = VisitLock.read(context)?.takeIf {
        !it.departed && it.attemptToken == token && it.buzzDueNanos > 0L &&
            NotificationHelper.isShowing(context) && token !in AlertFeedback.labelledTokens(context)
    }

    /// The same alert again with its sound: same stores (less any muted since), time and lifetime.
    /// [ending]: what a report says when it posts.
    private fun buzz(context: Context, visit: VisitLock.Visit, ending: DiagnosticsReport.Buzz) {
        val shown = visit.shown ?: return
        val sample = visit.shownSampleMillis ?: return
        val token = visit.attemptToken ?: return
        val muted = GeofenceMetadataStore(context).readAll().flatMap { it.options }.filter { it.muted }.map { it.merchantId }.toSet()
        val options = shown.options.filter { it.merchantId !in muted }
        val meta = shown.copy(options = options).takeIf { options.firstOrNull() == shown.primary }
        // Before posting, so no second path can buzz again.
        VisitLock.write(context, visit.copy(shown = meta ?: shown, buzzDueNanos = 0L))
        val posted = meta != null && DwellCheckReceiver.notificationPoster.postDwell(context, meta, sample, token)
        WalkinLog.w("buzz: posted=$posted first_muted=${meta == null}")
        ArrivalObserver.buzz(context, token, if (posted) ending else DiagnosticsReport.Buzz.NOT_BUZZED)
    }

    private fun pendingIntent(context: Context, token: Long): PendingIntent = PendingIntent.getBroadcast(context, REQ_BUZZ,
        Intent(context, BuzzReceiver::class.java).setAction(ACTION).putExtra(EXTRA_TOKEN, token),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
}

class BuzzReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        WalkinLog.attach(context)
        SilentFirst.due(context, intent.getLongExtra(SilentFirst.EXTRA_TOKEN, 0L), goAsync())
    }
}
