package com.appsoflife.swipewise

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.content.edit
import com.google.android.gms.tasks.CancellationTokenSource
import org.json.JSONArray
import org.json.JSONObject

/// Looks again, by alarm, while something waits for the answer [Arrival] can't give yet. Three things
/// can wait, each on its own, with one alarm for the earliest:
///
/// **Stores to register** after leaving the fenced area on wheels: a look every [intervalMs]. The
/// first below car speed registers the saved stores around it, which is free. Where they don't cover
/// the place, the next look comes [AGAIN_MS] later and may search: the phone is still slow or
/// standing, was proven on foot, or lost the sky (went indoors), and then around the slow fix.
///
/// **A quiet alert to buzz** ([VisitLock.Visit.quiet]): every [TICK_MS] the steps, every second time
/// and always before deciding also a fix. It buzzes when the phone has arrived; [VisitLock] withdraws
/// it when it drove off. Alarms can be late or lost, so every ENTER, check and activity asks as well.
///
/// **An area to come back to**: its checks are over before someone still crossing the parking lot is at the
/// store, or someone in a dense area has sat down or has a fix, and no second ENTER comes while they stay. So
/// a dense area's checks run again for the newest such area, [returnMs] after it was entered or as soon as the
/// phone is still. Someone walking on keeps entering areas, which keeps putting it off.
///
/// Not tracking: only the newest slow fix is kept, on the phone, until the stores are registered.
internal object Looks {
    private const val INTERVAL_MS = 60_000L
    /// Battery Saver allows an app 72 alarms an hour, and holds the next one back until an hour after
    /// the 72nd last. A look a minute would leave 12 for the checks and ticks (about 9) of the
    /// arrival that ends a long drive; every 2 min leaves 42.
    private const val SAVER_INTERVAL_MS = 120_000L
    const val AGAIN_MS = 20_000L
    /// Looks in a row that did not measure a car speed. One that did starts the count again.
    const val MAX_SLOW_LOOKS = 10
    /// No drive is followed longer than this; the fallback alarm still owes the stores.
    const val MAX_DRIVE_MS = 2 * 60 * 60_000L
    const val TICK_MS = 10_000L
    /// Someone circling the parking lot gets no more fixes after this, only the other events' buzz,
    /// and one last tick when the alert expires, to say in a report that it never came.
    const val MAX_TICKING_MS = 5 * 60_000L
    /// The look before a buzz wants to know about now: an older slow fix hides a car pulling away.
    private const val BUZZ_FIX_AGE_NANOS = 3_000L * 1_000_000L
    /// Reports only: a buzz this long after its time was late.
    private const val LATE_NANOS = 10_000L * 1_000_000L
    private const val SLACK_MS = 1_000L
    /// After this the person has sat down or stands at a counter; past the last, the alert is of no more use.
    private val DENSE_RETURN_MS = longArrayOf(2 * 60_000L, 5 * 60_000L)
    /// After this the person has crossed the parking lot.
    private val ORDINARY_RETURN_MS = longArrayOf(60_000L, 150_000L)
    private const val MAX_RETURN_NANOS = 10 * 60_000L * 1_000_000L

    private const val PREFS = "swipewise_looks"
    private const val KEY_TOKEN = "search_token"
    private const val KEY_START = "search_start"
    private const val KEY_AT = "search_at"
    private const val KEY_COUNT = "search_count"
    private const val KEY_SLOW = "search_slow"
    private const val KEY_SEEN = "search_seen"
    private const val KEY_BUZZ = "buzz_token"
    private const val KEY_TICK = "buzz_at"
    private const val KEY_FIX = "buzz_fix"
    private const val KEY_AWAY = "buzz_away"
    private const val KEY_RETURN = "return"
    private const val REQ_LOOK = 3004

    private data class Search(val token: Long, val startMs: Long, val atMs: Long, val count: Int, val slow: FixObservation?,
        val seenNanos: Long)

    /// The fenced area was left on wheels or just after: [exit] is the first look when it is fresh and
    /// slow. Looks count from when it was taken: a late one may be of a car that has parked since.
    fun start(context: Context, exit: FixObservation?) {
        val now = SystemClock.elapsedRealtime()
        val interval = intervalMs(context)
        val takenMs = exit?.takeIf { !ArrivalPolicy.isInvalidFix(it) }?.let { it.elapsedRealtimeNanos / 1_000_000L } ?: now
        save(context) {
            clearSearch()
            putLong(KEY_TOKEN, java.util.Random().nextLong()).putLong(KEY_START, now).putInt(KEY_COUNT, 0)
            putLong(KEY_AT, (takenMs + interval).coerceIn(now, now + interval))
        }
        if (exit != null && (exit.speedMps ?: Float.MAX_VALUE) < ArrivalPolicy.CAR_SPEED_MPS &&
            ArrivalPolicy.isFresh(exit, SystemClock.elapsedRealtimeNanos())) seen(context, exit)
        arm(context)
    }

    fun startIfIdle(context: Context) {
        if (search(context) == null) start(context, null)
    }

    /// Where a registration that runs now belongs: the slow fix that asked for it.
    fun place(context: Context): FixObservation? = search(context)?.slow?.takeIf {
        SystemClock.elapsedRealtimeNanos() - it.elapsedRealtimeNanos in 0..ArrivalPolicy.MAX_IN_FENCE_FIX_AGE_NANOS
    }

    /// The stores are registered.
    fun stopSearch(context: Context) {
        save(context) { clearSearch() }
        arm(context)
    }

    /// Sign-out, or store alerts turned off.
    fun clear(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val token = if (prefs.contains(KEY_BUZZ)) prefs.getLong(KEY_BUZZ, 0L) else null
        prefs.edit(commit = true) { clear() }
        arm(context)
        token?.let { ArrivalObserver.buzzUnwanted(context, it) }
    }

    fun look(context: Context, finish: () -> Unit) {
        val now = SystemClock.elapsedRealtime()
        val nowNanos = SystemClock.elapsedRealtimeNanos()
        val search = search(context)?.takeIf { now >= it.atMs - SLACK_MS }
        if (search != null && now - search.startMs >= MAX_DRIVE_MS) stopSearch(context)
        val searching = search != null && now - search.startMs < MAX_DRIVE_MS
        val ticking = tickAt(context)?.let { now >= it - SLACK_MS } == true && stillQuiet(context)
        val returning = owed(context)?.takeIf { now >= it.atMs - SLACK_MS }
        // The next ones already, in case the process dies during this one.
        save(context) {
            if (searching) putLong(KEY_AT, now + intervalMs(context))
            if (ticking) VisitLock.read(context)?.let {
                val over = nowNanos - it.postedElapsedNanos >= MAX_TICKING_MS * 1_000_000L
                putLong(KEY_TICK, if (over) expiresMs(it) else nextTick(context, it, now))
            }
            if (returning != null) putString(KEY_RETURN, returning.copy(atMs = now + INTERVAL_MS).json().toString())
        }
        arm(context)
        if (!searching && !ticking && returning == null) return finish()
        val epoch = GeofencePlugin.currentAccountEpoch(context)
        Arrival.readSteps(context, if (ticking) "buzz" else "probe") {
            if (returning != null && GeofencePlugin.currentAccountEpoch(context) == epoch) comeBack(context)
            // On foot needs no fix; staying does: the car may be pulling away right now.
            val decides = ticking && waiting(context)?.let { Arrival.evidence(context).judge(nowNanos, it.postedElapsedNanos) }
                ?.also { if (it.onFoot) buzzIfArrived(context, sinceNanos = nowNanos) }?.arrived == true
            val sinceFixMs = now - (prefs(context)?.getLong(KEY_FIX, 0L) ?: 0L)
            val wantsFix = waiting(context) != null && (decides || sinceFixMs >= 2 * TICK_MS - SLACK_MS)
            if (!searching && !(ticking && wantsFix)) return@readSteps finish()
            if (ticking) save(context) { putLong(KEY_FIX, now) }
            val floor = maxOf(if (searching) search.seenNanos else 0L, if (waiting(context) != null) nowNanos - BUZZ_FIX_AGE_NANOS else 0L)
            val cts = CancellationTokenSource()
            FreshLocationAcquisition.acquire(context, { floor }, ArrivalPolicy.MAX_FIX_AGE_MS, cts.token) { result ->
                try {
                    if (GeofencePlugin.currentAccountEpoch(context) == epoch) {
                        looked(context, search.takeIf { searching }, result)
                        buzzIfArrived(context, result.fix?.observation(), looked = true, sinceNanos = nowNanos)
                        arm(context)
                    }
                } finally {
                    cts.cancel()
                    finish()
                }
            }
        }
    }

    private fun looked(context: Context, search: Search?, result: AcquisitionResult) {
        result.fix?.let { fix ->
            VisitLock.observeDeparture(context, fix)
            RecentMotionStore.observe(context, fix.observation())
            ArrivalObserver.sawFix(context, fix.observation())
            ArrivalObserver.observeUnalertedStay(context, fix.observation())
        }
        // The look took up to 10 s: a registration, a new drive or a sign-out may have ended this one.
        if (search == null || search(context)?.token != search.token) return
        if (result.end == AcquisitionEnd.SECURITY) stopSearch(context)
        // Only a fix the acquisition accepted (fresh, sharp, newer than the last) says where the
        // phone is now: on a timeout it reports its latest, which may be the last one again.
        else seen(context, if (result.accepted) result.fix?.observation() else null)
    }

    /// One look at the search: register, search or look again.
    private fun seen(context: Context, fix: FixObservation?) {
        val search = search(context) ?: return
        val now = SystemClock.elapsedRealtime()
        val speed = fix?.speedMps
        val verdict = Arrival.judge(context, "look")
        if (speed != null && speed >= ArrivalPolicy.CAR_SPEED_MPS) {
            WalkinLog.w("look ${search.count + 1}: speed=$speed -> still driving")
            PendingReregister.resetBackoff(context) // A failed search says nothing about where this drive ends.
            return save(context) {
                putInt(KEY_COUNT, 0).putLong(KEY_AT, now + intervalMs(context)).putLong(KEY_SEEN, fix.elapsedRealtimeNanos).remove(KEY_SLOW)
            }
        }
        val again = search.slow != null
        save(context) {
            putInt(KEY_COUNT, search.count + 1)
            putLong(KEY_AT, now + if (speed != null && !again) AGAIN_MS else intervalMs(context))
            if (speed != null) putLong(KEY_SEEN, fix.elapsedRealtimeNanos).putString(KEY_SLOW, fix.json().toString())
        }
        val asked = (speed != null || again || verdict.arrived) &&
            ReregisterScheduler.run(context, DiagnosticsReport.RegistrationTrigger.FALLBACK, maySearch = again || verdict.arrived)
        WalkinLog.w("look ${search.count + 1}: speed=$speed acc=${fix?.accuracyM} again=$again -> ${if (asked) "register" else "wait"}")
        if (search.count + 1 >= MAX_SLOW_LOOKS) stopSearch(context)
    }

    // --- The quiet alert ---

    /// Whether an alert may wait quietly here. Without exact alarms its buzz could come minutes late,
    /// and where the person blocked the quiet notifications it would not even show: then it buzzes at once.
    fun canWait(context: Context): Boolean = canBeExact(context) && NotificationHelper(context).canPostQuiet()

    /// The visit's alert was posted quietly.
    fun startBuzz(context: Context) {
        val visit = VisitLock.read(context)?.takeIf { it.quiet } ?: return
        val now = SystemClock.elapsedRealtime()
        save(context) {
            clearBuzz()
            putLong(KEY_BUZZ, visit.attemptToken ?: 0L).putLong(KEY_TICK, nextTick(context, visit, now)).putLong(KEY_FIX, now)
        }
        if (!arm(context)) buzz(context, visit, DiagnosticsReport.Buzz.BUZZED)
    }

    /// Whether [token]'s alert is still quiet on purpose: marking it or an Undo must not make it louder.
    fun isQuiet(context: Context, token: Long): Boolean = VisitLock.read(context)?.let { it.attemptToken == token && it.quiet } == true

    /// The visit whose alert still waits for its buzz, on screen and not marked.
    fun waiting(context: Context): VisitLock.Visit? = VisitLock.read(context)?.takeIf {
        !it.departed && it.quiet && NotificationHelper.isShowing(context) && it.attemptToken !in AlertFeedback.labelledTokens(context)
    }

    /// Buzzes the quiet alert when the phone has arrived. [fix] is one just seen; [looked]: for this
    /// alert, so without one nothing says any more that the phone is elsewhere. [sinceNanos]: when
    /// this was asked.
    fun buzzIfArrived(context: Context, fix: FixObservation? = null, looked: Boolean = false,
        sinceNanos: Long = SystemClock.elapsedRealtimeNanos()) {
        val visit = waiting(context) ?: return
        // Slow but out of the store's area is no stay there: only walking still counts.
        val seen = fix?.takeIf { ArrivalPolicy.isFresh(it, SystemClock.elapsedRealtimeNanos()) }
        if (seen != null || looked) save(context) { putBoolean(KEY_AWAY, seen != null && VisitLock.leftFence(context, visit, seen)) }
        val verdict = Arrival.judge(context, "buzz", visit.postedElapsedNanos)
        if (!verdict.arrived) return
        if (!verdict.onFoot && prefs(context)?.getBoolean(KEY_AWAY, false) == true) return
        val evidence = Arrival.evidence(context)
        val late = sinceNanos - evidence.stayedAt(visit.postedElapsedNanos) > LATE_NANOS
        buzz(context, visit, if (late) DiagnosticsReport.Buzz.BUZZED_LATE else DiagnosticsReport.Buzz.BUZZED,
            verdict.proof, evidence.rolledIn(visit.postedElapsedNanos))
    }

    /// The same alert again with its sound: same stores (less any muted since), time and lifetime.
    /// [ending], [proof] and [rolledIn]: what a report says when it posts.
    private fun buzz(context: Context, visit: VisitLock.Visit, ending: DiagnosticsReport.Buzz, proof: Arrival.Proof? = null,
        rolledIn: Boolean? = null) {
        val shown = visit.shown ?: return
        val sample = visit.shownSampleMillis ?: return
        val token = visit.attemptToken ?: return
        val muted = GeofenceMetadataStore(context).readAll().flatMap { it.options }.filter { it.muted }.map { it.merchantId }.toSet()
        val options = shown.options.filter { it.merchantId !in muted }
        val meta = shown.copy(options = options).takeIf { options.firstOrNull() == shown.primary }
        // Before posting, so no second path can buzz again.
        VisitLock.write(context, visit.copy(shown = meta ?: shown, quiet = false))
        save(context) { clearBuzz() }
        arm(context)
        val posted = meta != null && DwellCheckReceiver.notificationPoster.postDwell(context, meta, sample, token)
        WalkinLog.w("buzz: posted=$posted first_muted=${meta == null}")
        if (posted) ArrivalObserver.buzz(context, token, ending, proof, rolledIn)
        else ArrivalObserver.buzz(context, token, DiagnosticsReport.Buzz.NOT_BUZZED)
    }

    /// False once the alert was withdrawn, opened, dismissed, replaced or timed out; then its ticks end.
    private fun stillQuiet(context: Context): Boolean {
        val token = prefs(context)?.getLong(KEY_BUZZ, 0L) ?: return false
        val visit = VisitLock.read(context)
        if (visit != null && !visit.departed && visit.quiet && visit.attemptToken == token &&
            NotificationHelper.isShowing(context) && SystemClock.elapsedRealtime() < expiresMs(visit)) return true
        WalkinLog.w("buzz: nothing owed")
        save(context) { clearBuzz() }
        ArrivalObserver.buzzUnwanted(context, token)
        return false
    }

    /// In [TICK_MS], or when staying will have proved the arrival if that is sooner.
    private fun nextTick(context: Context, visit: VisitLock.Visit, nowMs: Long): Long {
        val stayedMs = Arrival.evidence(context).stayedAt(visit.postedElapsedNanos) / 1_000_000L + 1
        return if (stayedMs > nowMs + SLACK_MS) minOf(nowMs + TICK_MS, stayedMs) else nowMs + TICK_MS
    }

    private fun tickAt(context: Context): Long? = prefs(context)?.takeIf { it.contains(KEY_TICK) }?.getLong(KEY_TICK, 0L)

    private fun expiresMs(visit: VisitLock.Visit): Long = (visit.shownSampleMillis ?: 0L) + NotificationHelper.ARRIVAL_TTL_MS

    // --- An area to come back to ---

    /// [areas] left without an answer, [rounds] returns so far, the next at [atMs].
    private data class Owed(val areas: List<Area>, val rounds: Int, val atMs: Long) {
        val newest: Area get() = areas.maxBy { it.enteredNanos }

        fun json() = JSONObject().put("rounds", rounds).put("at", atMs).put("areas", JSONArray(areas.map {
            JSONObject().put("id", it.fenceId).put("generation", it.generation).put("entered", it.enteredNanos)
        }))
    }

    private data class Area(val fenceId: String, val generation: Long, val enteredNanos: Long)

    private fun returnMs(context: Context, area: Area) =
        if (GeofenceMetadataStore(context).read(area.fenceId)?.dense == true) DENSE_RETURN_MS else ORDINARY_RETURN_MS

    private fun owed(context: Context): Owed? = prefs(context)?.getString(KEY_RETURN, null)?.let { JSONObject(it) }?.let { o ->
        val areas = o.getJSONArray("areas")
        Owed((0 until areas.length()).map(areas::getJSONObject).map { Area(it.getString("id"), it.getLong("generation"), it.getLong("entered")) },
            o.getInt("rounds"), o.getLong("at"))
    }

    private fun owe(context: Context, owed: Owed?) {
        save(context) { if (owed == null) remove(KEY_RETURN) else putString(KEY_RETURN, owed.json().toString()) }
        arm(context)
    }

    /// The checks of an arrival ended without showing a stop at a store or its absence. An area
    /// entered after the others is a new place, with its own returns. A return owes nothing itself:
    /// the next one was set before it ran.
    fun unproven(context: Context, attempt: DwellAttempt) {
        if (attempt.returnRound > 0 || Arrival.onWheels(context)) return
        val before = owed(context)
        val area = Area(attempt.geofenceId, attempt.metadataGeneration, attempt.entryNanos)
        val later = before == null || area.enteredNanos > before.newest.enteredNanos
        returnLater(context, before?.areas.orEmpty().filter { it.fenceId != area.fenceId } + area, if (later) 0 else before!!.rounds)
    }

    private fun returnLater(context: Context, areas: List<Area>, rounds: Int) {
        val newest = areas.maxByOrNull { it.enteredNanos }
        val afterMs = newest?.let { returnMs(context, it).getOrNull(rounds) }
        owe(context, if (afterMs == null) null else Owed(areas, rounds,
            maxOf(SystemClock.elapsedRealtime(), newest.enteredNanos / 1_000_000L + afterMs)))
    }

    /// Runs a dense arrival's checks, for the newest area still there: one proof, one visit,
    /// one alert, whichever area's check finds the store. Someone still in the car, perhaps at a
    /// red light, is left for the next return. That one is set first: a check can be lost with its
    /// alarm or its process, and nothing would end it.
    private fun comeBack(context: Context) {
        val owed = owed(context) ?: return
        val store = GeofenceMetadataStore(context)
        val now = SystemClock.elapsedRealtimeNanos()
        val areas = owed.areas.filter { store.generation(it.fenceId) == it.generation && now - it.enteredNanos <= MAX_RETURN_NANOS }
        val arrival = Arrival.judge(context, "return")
        if (areas.isEmpty() || arrival.state == Arrival.State.ON_WHEELS) return owe(context, null)
        val area = areas.maxBy { it.enteredNanos }
        if (DwellAlarms.isArmed(context, area.fenceId)) return // Its checks are running: in a minute, if still owed then.
        val round = owed.rounds + 1
        returnLater(context, areas, round)
        if (!arrival.arrived) return
        WalkinLog.w("dwell return ${area.fenceId}: round=$round entered_s=${(now - area.enteredNanos) / 1_000_000_000L}")
        DwellAlarms.arm(context, area.fenceId, ArrivalPolicy.DENSE_MIN_DWELL_SECONDS, enteredNanos = area.enteredNanos, returnRound = round)
    }

    /// Activity recognition says still since [atNanos].
    fun still(context: Context, atNanos: Long) {
        val owed = owed(context) ?: return
        if (atNanos > owed.newest.enteredNanos && Arrival.judge(context, "still").arrived) comeBack(context)
    }

    /// A check showed the phone stopped at a store.
    fun stopped(context: Context) { if (owed(context) != null) owe(context, null) }

    /// [fenceId] needs no return: a reliable EXIT, or a return that had its answer there, at [atNanos].
    fun leftArea(context: Context, fenceId: String, atNanos: Long) {
        val owed = owed(context) ?: return
        val areas = owed.areas.filterNot { it.fenceId == fenceId && it.enteredNanos < atNanos }
        if (areas.size == owed.areas.size) return
        returnLater(context, areas, owed.rounds)
    }

    // --- This boot's and account's state, and its one alarm. Main looper only. ---

    /// An app with unrestricted battery use has no such limit.
    private fun intervalMs(context: Context): Long = (context.getSystemService(Context.POWER_SERVICE) as PowerManager).let {
        if (it.isPowerSaveMode && !it.isIgnoringBatteryOptimizations(context.packageName)) SAVER_INTERVAL_MS else INTERVAL_MS
    }

    private fun prefs(context: Context): SharedPreferences? = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).takeIf {
        val boot = BootIdentity.getBootCount(context)
        boot != BootIdentity.UNKNOWN_BOOT_COUNT && it.getInt("boot", BootIdentity.UNKNOWN_BOOT_COUNT) == boot &&
            it.getLong("epoch", Long.MIN_VALUE) == GeofencePlugin.currentAccountEpoch(context)
    }

    private fun save(context: Context, change: SharedPreferences.Editor.() -> Unit) {
        val boot = BootIdentity.getBootCount(context)
        if (boot == BootIdentity.UNKNOWN_BOOT_COUNT) return // The fallback alarm still owes the stores.
        val current = prefs(context) != null
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit(commit = true) {
            if (!current) clear()
            putInt("boot", boot).putLong("epoch", GeofencePlugin.currentAccountEpoch(context))
            change()
        }
    }

    private fun SharedPreferences.Editor.clearSearch() {
        for (key in listOf(KEY_TOKEN, KEY_START, KEY_AT, KEY_COUNT, KEY_SLOW, KEY_SEEN)) remove(key)
    }

    private fun SharedPreferences.Editor.clearBuzz() {
        for (key in listOf(KEY_BUZZ, KEY_TICK, KEY_FIX, KEY_AWAY)) remove(key)
    }

    private fun search(context: Context): Search? = prefs(context)?.takeIf { it.contains(KEY_TOKEN) }?.let { p ->
        Search(p.getLong(KEY_TOKEN, 0L), p.getLong(KEY_START, 0L), p.getLong(KEY_AT, 0L), p.getInt(KEY_COUNT, 0),
            p.getString(KEY_SLOW, null)?.let { observationFromJson(JSONObject(it)) }, p.getLong(KEY_SEEN, 0L))
    }

    private fun canBeExact(context: Context): Boolean = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
        (context.getSystemService(Context.ALARM_SERVICE) as AlarmManager).canScheduleExactAlarms()

    /// The one alarm, for whatever comes first. False when it could not be set exactly.
    private fun arm(context: Context): Boolean {
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val pi = PendingIntent.getBroadcast(context, REQ_LOOK, Intent(context, LookReceiver::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val at = listOfNotNull(search(context)?.atMs, tickAt(context), owed(context)?.atMs).minOrNull() ?: return true.also { am.cancel(pi) }
        try {
            if (canBeExact(context)) {
                am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi)
                return true
            }
        } catch (_: SecurityException) {
            // Taken away since the question.
        }
        am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi)
        return false
    }
}

class LookReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        WalkinLog.attach(context)
        WalkinState.migrate(context)
        val pending: PendingResult? = goAsync()
        Looks.look(context) { pending?.finish() }
    }
}
