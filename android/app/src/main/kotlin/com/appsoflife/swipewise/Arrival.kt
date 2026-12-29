package com.appsoflife.swipewise

import android.content.BroadcastReceiver
import android.content.Context
import android.os.SystemClock
import com.google.android.gms.location.ActivityTransition
import com.google.android.gms.location.DetectedActivity
import org.json.JSONArray
import org.json.JSONObject

/// Has the phone arrived? One question decides registering, showing, buzzing and withdrawing:
/// **since the phone last moved on wheels, what is the newest evidence?**
///
/// | State | Evidence | Register stores | Alert |
/// |---|---|---|---|
/// | [State.ON_WHEELS] | nothing slower since a car speed or "in vehicle" | a look every 60 s | withdrawn at 8 m/s |
/// | [State.PAUSED] | slowed below 8 m/s, nothing proves arrival | from the saved list | quiet |
/// | [State.ARRIVED] | any one [Proof] | saved list, else a paid search | buzzes |
///
/// Every reading counts by its own event time, however late it came. A sensor that is dead, missing
/// or not allowed adds nothing: it is never read as "still", "not driving" or "no steps".
internal object Arrival {
    /// On wheels: a sharp fix at least this fast. Slower than a car, faster than walking or jogging.
    const val WHEELS_MPS = 4f
    /// The one accuracy a measured speed needs, to call wheels or withdraw an alert. Of 947 logged
    /// fixes at wheels speed one was rougher than this, and nothing around it showed a drive.
    const val SHARP_M = 25f
    private const val ROLLING_MPS = 1f
    private const val SECOND = 1_000_000_000L
    /// Wheels longer ago than this say nothing about now: the person came on foot.
    const val WHEELS_NANOS = 15 * 60 * SECOND
    /// Where steps can't be read, their proof can't end the wait, so wheels expire sooner.
    const val WHEELS_WITHOUT_STEPS_NANOS = 2 * 60 * SECOND
    /// Four is a fidget.
    const val WALKED_STEPS = 10L
    /// Still there this long after the quiet alert: a car that rolled in, and one that went from
    /// road speed straight to standing (30 of 33 red lights had gone after 70 s).
    const val STAY_ROLLED_NANOS = 40 * SECOND
    const val STAY_NANOS = 60 * SECOND
    /// Rolled in: speeds of a parking lot, not of braking for a light, for this long.
    private const val ROLL_NANOS = 15 * SECOND
    private const val ROLL_LOOKBACK_NANOS = 120 * SECOND
    /// A look or check reads the steps and then looks for its fix: this far apart they are one look.
    private const val ONE_LOOK_NANOS = (Steps.LIMIT_MS + ArrivalPolicy.FIX_BUDGET_MS) * 1_000_000L

    /// Reports only: car speeds further apart are two drives, a shorter drive is not judged, and
    /// "in vehicle" may come this long before the first car speed: slow streets, or no fix until
    /// the boundary.
    private const val DRIVE_GAP_NANOS = 5 * 60 * SECOND
    private const val DRIVE_NANOS = 60 * SECOND
    private const val DRIVE_LEAD_NANOS = 15 * 60 * SECOND
    /// The start of a drive that an older build saw: it can't be judged.
    private const val UNKNOWN_START = Long.MAX_VALUE

    enum class State { ON_WHEELS, PAUSED, ARRIVED }

    enum class Proof { NO_WHEELS, STEPS, ACTIVITY, STAYED }

    data class Verdict(val state: State, val proof: Proof? = null) {
        val arrived get() = state == State.ARRIVED
        val onFoot get() = proof == Proof.STEPS || proof == Proof.ACTIVITY
    }

    /// The step counter said [count] at [atNanos], the last step taken at [stepNanos].
    data class Counted(val count: Long, val atNanos: Long, val stepNanos: Long)

    /// Everything known, as event times in elapsed nanos (0: never seen). Pure.
    data class Evidence(
        /// The newest sharp fix at wheels speed, or "in vehicle".
        val wheels: Long = 0L,
        /// The newest sharp fix at car speed.
        val car: Long = 0L,
        /// The newest fix below car speed, or "still".
        val slowed: Long = 0L,
        /// Fixes at the speeds of a parking lot, oldest first.
        val rolling: List<Long> = emptyList(),
        /// The newest "walking" or "left the vehicle".
        val onFoot: Long = 0L,
        /// The count to measure walking from: at the last wheels, of the look that saw them, or the
        /// first reading after them. Never an older one: steps in between may be from before the drive.
        val base: Counted? = null,
        val last: Counted? = null,
        /// Whether the last try to read steps got an answer.
        val readable: Boolean = true,
        /// Reports only ([activitySilent]): the first sharp fix at car speed of the drive [car] belongs to.
        val driveStart: Long = 0L,
        /// Reports only: the newest "in vehicle".
        val vehicle: Long = 0L,
    ) {
        /// Steps certainly taken since the last wheels; null when not known.
        val walked: Long? get() = if (base == null || last == null) null else last.count - base.count

        fun saw(fix: FixObservation, nowNanos: Long): Evidence {
            val speed = fix.speedMps ?: return this
            val at = fix.elapsedRealtimeNanos
            if (ArrivalPolicy.isInvalidFix(fix) || at > nowNanos || fix.accuracyM > ArrivalPolicy.MAX_ACCURACY_M) return this
            val slower = if (speed < ArrivalPolicy.CAR_SPEED_MPS) copy(slowed = maxOf(slowed, at)) else this
            if (fix.accuracyM > SHARP_M) return slower
            val moved = if (speed >= WHEELS_MPS) slower.onWheels(at, at - ONE_LOOK_NANOS) else slower
            return when {
                speed >= ArrivalPolicy.CAR_SPEED_MPS -> moved.drove(at)
                speed >= ROLLING_MPS -> (rolling + at).distinct().sorted().let { all ->
                    moved.copy(rolling = all.filter { all.last() - it <= 2 * ROLL_LOOKBACK_NANOS })
                }
                else -> moved
            }
        }

        fun saw(activityType: Int, transitionType: Int, atNanos: Long): Evidence {
            val entered = transitionType == ActivityTransition.ACTIVITY_TRANSITION_ENTER
            return when {
                activityType == DetectedActivity.IN_VEHICLE && entered -> onWheels(atNanos).copy(vehicle = maxOf(vehicle, atNanos))
                activityType == DetectedActivity.IN_VEHICLE || activityType == DetectedActivity.WALKING && entered ->
                    copy(onFoot = maxOf(onFoot, atNanos))
                activityType == DetectedActivity.STILL && entered -> copy(slowed = maxOf(slowed, atNanos))
                else -> this
            }
        }

        /// [baseFrom]: the last reading is the baseline when it is no older.
        private fun onWheels(at: Long, baseFrom: Long = at): Evidence =
            if (at <= wheels) this else copy(wheels = at, base = last?.takeIf { it.atNanos >= baseFrom })

        private fun drove(at: Long): Evidence =
            if (at <= car) this else copy(car = at, driveStart = if (car == 0L || at - car > DRIVE_GAP_NANOS) at else driveStart)

        fun read(reading: Steps.Reading): Evidence {
            if (reading !is Steps.Reading.Count) return copy(readable = false)
            val now = Counted(reading.count, reading.atNanos, reading.stepNanos)
            val known = base.takeUnless { last != null && now.count < last.count } // The counter started over.
            return copy(last = now, readable = true, base = when {
                wheels == 0L -> null
                noStepSince(now, wheels) -> now.copy(atNanos = wheels)
                else -> known ?: now
            })
        }

        private fun noStepSince(known: Counted, nanos: Long) = known.stepNanos in 1..nanos

        /// [quietNanos]: when the alert that waits for its buzz was posted.
        fun judge(nowNanos: Long, quietNanos: Long? = null): Verdict = when {
            wheels == 0L || nowNanos - wheels > (if (readable) WHEELS_NANOS else WHEELS_WITHOUT_STEPS_NANOS) ->
                Verdict(State.ARRIVED, Proof.NO_WHEELS)
            (walked ?: 0L) >= WALKED_STEPS -> Verdict(State.ARRIVED, Proof.STEPS)
            onFoot > wheels -> Verdict(State.ARRIVED, Proof.ACTIVITY)
            quietNanos != null && nowNanos >= stayedAt(quietNanos) -> Verdict(State.ARRIVED, Proof.STAYED)
            slowed >= wheels -> Verdict(State.PAUSED)
            else -> Verdict(State.ON_WHEELS)
        }

        /// When staying proves the arrival. Elapsed time, not looks: a late alarm does not add up.
        /// Moving on wheels again starts the stay again.
        fun stayedAt(quietNanos: Long): Long =
            maxOf(quietNanos, wheels) + if (rolledIn(quietNanos) || !readable) STAY_ROLLED_NANOS else STAY_NANOS

        fun rolledIn(quietNanos: Long): Boolean {
            val rolled = rolling.filter { it > maxOf(car, quietNanos - ROLL_LOOKBACK_NANOS) }
            return rolled.size > 1 && rolled.last() - rolled.first() >= ROLL_NANOS
        }

        // Reports only: no decision reads these.

        /// Whether this phone's steps can be read; null when that was not tried since the boot.
        val stepsReadable: Boolean? get() = if (last == null && readable) null else readable

        /// Whether activity recognition missed the drive before [nowNanos]; null without one.
        fun activitySilent(nowNanos: Long): Boolean? =
            if (car - driveStart < DRIVE_NANOS || nowNanos - car > WHEELS_NANOS) null
            else vehicle == 0L || vehicle < driveStart - DRIVE_LEAD_NANOS
    }

    // --- The store: this boot's and account's evidence. Main looper only. ---

    private const val PREFS = "swipewise_arrival"

    fun evidence(context: Context): Evidence {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val boot = BootIdentity.getBootCount(context)
        if (boot == BootIdentity.UNKNOWN_BOOT_COUNT || p.getInt("boot", BootIdentity.UNKNOWN_BOOT_COUNT) != boot ||
            p.getLong("epoch", Long.MIN_VALUE) != GeofencePlugin.currentAccountEpoch(context)) return Evidence()
        return try { fromJson(JSONObject(p.getString("evidence", null) ?: return Evidence())) } catch (_: Exception) { Evidence() }
    }

    private fun update(context: Context, change: (Evidence) -> Evidence) {
        val boot = BootIdentity.getBootCount(context)
        if (boot == BootIdentity.UNKNOWN_BOOT_COUNT) return
        val before = evidence(context)
        val after = change(before)
        if (after == before) return
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putInt("boot", boot)
            .putLong("epoch", GeofencePlugin.currentAccountEpoch(context)).putString("evidence", json(after).toString()).commit()
    }

    fun sawFix(context: Context, fix: FixObservation, nowNanos: Long) = update(context) { it.saw(fix, nowNanos) }

    fun sawActivity(context: Context, type: Int, transition: Int, atNanos: Long) =
        update(context) { it.saw(type, transition, atNanos) }

    /// A drive seen by 1.0.59, whose evidence lived elsewhere.
    fun sawCarBeforeUpdate(context: Context, atNanos: Long) =
        update(context) { it.copy(wheels = maxOf(it.wheels, atNanos), car = maxOf(it.car, atNanos), driveStart = UNKNOWN_START) }

    /// Reads the step counter into the evidence, then [done], at most [Steps.LIMIT_MS] later.
    /// Alarm receivers call it first: Android lets a background app read sensors only for a few
    /// seconds. [alarm]: whether it is one. Android promises that to alarms only, so another
    /// event's failed reading says nothing about whether this phone can read steps.
    fun readSteps(context: Context, receiver: String, alarm: Boolean = true, done: () -> Unit) {
        val epoch = GeofencePlugin.currentAccountEpoch(context)
        val processMs = StepLog.processAgeMs()
        Steps.read(context) { reading ->
            // Signed out meanwhile: the count is the old account's.
            if (GeofencePlugin.currentAccountEpoch(context) == epoch) {
                val before = evidence(context)
                if (alarm || reading is Steps.Reading.Count) update(context) { it.read(reading) }
                StepLog.write(context, receiver, reading, before, evidence(context), processMs)
            }
            done()
        }
    }

    /// The last thing a fence event does: the walk in from the car counts from here, not from the
    /// check or look 10 to 60 s later.
    fun readStepsLast(context: Context, event: String, receiver: BroadcastReceiver) {
        val pending: BroadcastReceiver.PendingResult? = receiver.goAsync()
        readSteps(context, event, alarm = false) { pending?.finish() }
    }

    fun onWheels(context: Context): Boolean =
        evidence(context).judge(SystemClock.elapsedRealtimeNanos()).state == State.ON_WHEELS

    /// The state now, with one debug line saying what [asked] and why.
    fun judge(context: Context, asked: String, quietNanos: Long? = null): Verdict {
        val now = SystemClock.elapsedRealtimeNanos()
        val e = evidence(context)
        return e.judge(now, quietNanos).also { v ->
            if (!WalkinLog.isActive) return@also
            fun age(nanos: Long) = if (nanos == 0L) null else (now - nanos) / SECOND
            WalkinLog.w("arrival at=$asked state=${v.state} proof=${v.proof} wheels_s=${age(e.wheels)} car_s=${age(e.car)} " +
                "slowed_s=${age(e.slowed)} on_foot_s=${age(e.onFoot)} walked=${e.walked} readable=${e.readable}" +
                (quietNanos?.let { " quiet_s=${age(it)} rolled=${e.rolledIn(it)} stay_left_s=${(e.stayedAt(it) - now) / SECOND}" } ?: ""))
        }
    }

    private fun json(e: Evidence) = JSONObject().put("wheels", e.wheels).put("car", e.car).put("slowed", e.slowed)
        .put("rolling", JSONArray(e.rolling)).put("onFoot", e.onFoot).put("readable", e.readable)
        .putOpt("base", e.base?.let(::json)).putOpt("last", e.last?.let(::json))
        .put("driveStart", e.driveStart).put("vehicle", e.vehicle)

    private fun json(c: Counted) = JSONObject().put("count", c.count).put("at", c.atNanos).put("step", c.stepNanos)

    private fun counted(o: JSONObject?) = o?.let { Counted(it.getLong("count"), it.getLong("at"), it.getLong("step")) }

    private fun fromJson(o: JSONObject) = Evidence(o.getLong("wheels"), o.getLong("car"), o.getLong("slowed"),
        o.getJSONArray("rolling").let { a -> (0 until a.length()).map(a::getLong) }, o.getLong("onFoot"),
        counted(o.optJSONObject("base")), counted(o.optJSONObject("last")), o.getBoolean("readable"),
        // Not kept by 1.0.62.
        o.optLong("driveStart", UNKNOWN_START), o.optLong("vehicle"))
}
