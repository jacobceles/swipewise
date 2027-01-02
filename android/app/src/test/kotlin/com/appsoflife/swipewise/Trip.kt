package com.appsoflife.swipewise

import android.app.AlarmManager
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.location.Location
import android.os.SystemClock
import com.google.android.gms.location.ActivityTransition
import com.google.android.gms.location.ActivityTransitionEvent
import com.google.android.gms.location.DetectedActivity
import com.google.android.gms.location.Geofence
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowAlarmManager
import org.robolectric.shadows.ShadowLooper

/**
 * A phone on a whole trip along one line, second by second, through the real receivers, alarms and
 * notification; only the sensors are simulated. [run] tells what the person would notice, and when.
 * Synthetic stores, in metres north, each with its own 100 m area.
 */
internal class Trip(private val context: Context, private val stores: List<Store>, private val activity: Activity = Activity.ON_TIME,
    /** How long after it came in reach Android reports an area: at once in a car, often a minute on foot. */
    private val enterLateS: Int = 0,
    /** Fixes off by what their accuracy says, the same way for the same seed; null for none. */
    private val noise: Long? = null) {

    data class Store(val id: String, val atM: Double, val dense: Boolean = false)

    /** Activity recognition: dead, or reporting with a clock this far ahead of the phone's. */
    enum class Activity(val aheadMs: Long?) { NONE(null), ON_TIME(0), AHEAD(2_400) }

    enum class By { CAR, FOOT, REST }

    /** What the phone's location gives: [accuracyM], null for nothing; [stale]: only the last one before it. */
    data class Sky(val accuracyM: Float?, val stale: Boolean = false) {
        companion object {
            val OPEN = Sky(10f)
            val NONE = Sky(null)
            val LAST = Sky(null, stale = true)
        }
    }

    private data class Leg(val startS: Int, val endS: Int, val fromM: Double, val toM: Double, val by: By, val sky: Sky) {
        val speed get() = Math.abs(toM - fromM) / (endS - startS)
    }

    private val legs = mutableListOf<Leg>()
    private val moments = mutableListOf<Pair<Int, () -> Unit>>()
    private var startM = 0.0

    fun from(m: Double) = apply { startM = m }
    /** At the end of the trip so far. */
    fun then(what: () -> Unit) = apply { moments += (legs.lastOrNull()?.endS ?: 0) to what }
    /** At second [s]. */
    fun at(s: Int, what: () -> Unit) = apply { moments += s to what }
    fun drive(seconds: Int, toM: Double, sky: Sky = Sky.OPEN) = leg(seconds, toM, By.CAR, sky)
    fun walk(seconds: Int, toM: Double, sky: Sky = Sky.OPEN) = leg(seconds, toM, By.FOOT, sky)
    fun rest(seconds: Int, sky: Sky = Sky.OPEN) = leg(seconds, legs.lastOrNull()?.toM ?: startM, By.REST, sky)
    private fun leg(seconds: Int, toM: Double, by: By, sky: Sky) = apply {
        val last = legs.lastOrNull()
        legs += Leg(last?.endS ?: 0, (last?.endS ?: 0) + seconds, last?.toM ?: startM, toM, by, sky)
    }

    private val location = FakeLocationProvider()
    private val steps = FakeSteps(context)
    private val story = mutableListOf<String>()
    private var startMs = 0L
    private var searches = 0
    /** Alarms that woke the phone. */
    var alarms = 0
        private set
    private var lastOpen: Location? = null

    private fun nowS() = (SystemClock.elapsedRealtime() - startMs) / 1000.0
    private fun legAt(s: Double) = legs.firstOrNull { s < it.endS } ?: legs.last()
    private fun positionM(s: Double) = legAt(s).let { it.fromM + (it.toM - it.fromM) * ((s - it.startS) / (it.endS - it.startS)).coerceIn(0.0, 1.0) }

    /** For judging a story: how far [store] was at [s], and whether the car was moving. */
    fun metresFrom(store: String, s: Int) = Math.abs(stores.first { it.id == store }.atM - positionM(s.toDouble()))
    fun driving(s: Int) = legAt(s.toDouble()).by == By.CAR

    private fun measured(s: Double, accuracy: Float) = Location("synthetic").apply {
        latitude = north(positionM(s) + offM(s, accuracy))
        longitude = LNG
        this.accuracy = accuracy
        speed = legAt(s).speed.toFloat()
        elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
    }

    /** Its accuracy holds two fixes of three; where they are off to changes every 20 s or so. */
    private fun offM(s: Double, accuracy: Float) =
        if (noise == null) 0.0 else java.util.Random(noise * 31 + (s / 20).toLong()).apply { nextInt() }.nextGaussian() * accuracy / 1.5

    private fun fix(): Location? = nowS().let { s ->
        val sky = legAt(s).sky
        if (sky.accuracyM != null) measured(s, sky.accuracyM) else if (sky.stale) lastOpen else null
    }

    private val poster = object : NotificationPoster {
        override fun postDwell(context: Context, meta: MerchantMeta, sampleElapsedMillis: Long) = error("not a dwell attempt")
        override fun postDwell(context: Context, meta: MerchantMeta, sampleElapsedMillis: Long, attemptToken: Long, quiet: Boolean) =
            DefaultNotificationPoster.postDwell(context, meta, sampleElapsedMillis, attemptToken, quiet).also {
                say((if (quiet) "quiet " else "BUZZ ") + (if (meta.approximate) "maybe " else "") + meta.options.joinToString("+") { o -> o.merchantId })
            }
        override fun updateDwell(context: Context, meta: MerchantMeta, sampleElapsedMillis: Long, attemptToken: Long, quiet: Boolean) =
            DefaultNotificationPoster.updateDwell(context, meta, sampleElapsedMillis, attemptToken, quiet).also {
                if (it) say("now " + meta.options.joinToString("+") { o -> o.merchantId })
            }
    }

    private fun say(what: String) { story += "${Math.round(nowS())}s $what" }

    /** When the recogniser says what: a while after it began, the way a real one does. */
    private fun activityEvents(): Map<Int, List<Pair<Int, Int>>> {
        val enter = ActivityTransition.ACTIVITY_TRANSITION_ENTER
        val events = sortedMapOf<Int, MutableList<Pair<Int, Int>>>()
        fun at(s: Int, type: Int, transition: Int = enter) { events.getOrPut(s) { mutableListOf() } += type to transition }
        var inVehicle = false
        for (leg in legs) when {
            leg.by == By.CAR && !inVehicle && leg.endS - leg.startS > 30 -> { at(leg.startS + 30, DetectedActivity.IN_VEHICLE); inVehicle = true }
            leg.by == By.FOOT && leg.endS - leg.startS > 15 -> {
                if (inVehicle) at(leg.startS + 15, DetectedActivity.IN_VEHICLE, ActivityTransition.ACTIVITY_TRANSITION_EXIT)
                at(leg.startS + 15, DetectedActivity.WALKING)
                inVehicle = false
            }
            leg.by == By.REST && leg.endS - leg.startS > 45 -> at(leg.startS + 45, DetectedActivity.STILL)
        }
        return events
    }

    fun run(): List<String> {
        val originalPoster = DwellCheckReceiver.notificationPoster
        setUp()
        try {
            val events = if (activity == Activity.NONE) emptyMap() else activityEvents()
            val inside = mutableMapOf<String, Double>()
            val entered = mutableSetOf<String>()
            var shown = false
            var done = -1
            while (done < legs.last().endS) {
                // A check holds the one main thread for up to 10 s: what came meanwhile follows at once.
                val s = maxOf(done + 1, nowS().toInt())
                SystemClock.sleep(maxOf(0L, startMs + s * 1000L - SystemClock.elapsedRealtime()))
                steps.walked += (done + 1..s).count { legAt(it.toDouble()).let { leg -> leg.by == By.FOOT && leg.speed > 0 } } * 2L
                fix()?.let { if (legAt(nowS()).sky.accuracyM != null) lastOpen = it }
                (done + 1..s).flatMap { events[it].orEmpty().map { e -> it to e } }.groupBy({ it.first }, { it.second }).forEach { (_, e) -> report(e) }
                cross(inside, entered)
                moments.filter { it.first in done + 1..s }.forEach { it.second() }
                fireDue()
                val showing = NotificationHelper.isShowing(context)
                if (shown && !showing) say("gone")
                shown = showing
                done = s
            }
            return if (searches > 0) story + "searches=$searches" else story
        } finally {
            tearDown()
            DwellCheckReceiver.notificationPoster = originalPoster
        }
    }

    private fun report(events: List<Pair<Int, Int>>) {
        val now = SystemClock.elapsedRealtimeNanos()
        ActivityTransitionReceiver().handleTransitions(context, events.mapIndexed { i, (type, transition) ->
            ActivityTransitionEvent(type, transition, now + activity.aheadMs!! * 1_000_000L - events.size + i)
        }, now)
        ShadowLooper.idleMainLooper()
    }

    /** [inside]: areas the phone is in, since when; [entered]: those Android has reported. */
    private fun cross(inside: MutableMap<String, Double>, entered: MutableSet<String>) {
        val s = nowS()
        val near = stores.filter { Math.abs(it.atM - positionM(s)) <= 100.0 }.map { it.id }.toSet()
        inside.keys.retainAll(near)
        near.forEach { inside.putIfAbsent(it, s) }
        val left = (entered - near).sorted()
        val came = near.filter { it !in entered && s - inside.getValue(it) >= enterLateS }.sorted()
        if (left.isEmpty() && came.isEmpty()) return
        val source = if (legAt(s).sky.accuracyM != null) fix() else measured(s, 30f)
        if (left.isNotEmpty()) MerchantGeofenceReceiver().handleTransition(context, Geofence.GEOFENCE_TRANSITION_EXIT, left, source)
        if (came.isNotEmpty()) MerchantGeofenceReceiver().handleTransition(context, Geofence.GEOFENCE_TRANSITION_ENTER, came, source)
        Arrival.readSteps(context, "fence", alarm = false) {}
        ShadowLooper.idleMainLooper()
        entered -= left.toSet()
        entered += came
    }

    private val alarmManager get() = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager

    private fun fireDue() {
        while (true) {
            val due = shadowOf(alarmManager).scheduledAlarms.filter { it.triggerAtMs <= SystemClock.elapsedRealtime() && receiver(it) != null }
                .minByOrNull { it.triggerAtMs } ?: return
            val receiver = receiver(due)!!
            val intent = Intent(shadowOf(due.operation!!).savedIntent)
            alarmManager.cancel(due.operation!!)
            alarms++
            location.nextFix = fix()
            location.highAccuracyFix = { nowS().let { s -> legAt(s).sky.accuracyM?.let { measured(s, it) } } }
            receiver.onReceive(context, intent)
            location.settle()
        }
    }

    private fun receiver(alarm: ShadowAlarmManager.ScheduledAlarm): BroadcastReceiver? =
        when (shadowOf(alarm.operation ?: return null).savedIntent.component?.className) {
            DwellCheckReceiver::class.java.name -> DwellCheckReceiver()
            LookReceiver::class.java.name -> LookReceiver()
            else -> null
        }

    private val originalEnqueue = ReregisterScheduler.enqueueUniqueWork

    private fun setUp() {
        SystemClock.sleep(20 * 60_000L) // Nothing of an earlier trip is recent.
        BootIdentity.testBootCount = 1
        GeofencePlugin.accountEpoch = 1
        shadowOf(context as android.app.Application)
            .grantPermissions("android.permission.ACCESS_COARSE_LOCATION", "android.permission.ACCESS_FINE_LOCATION")
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        DwellAlarms.cancelAll(context)
        ActivityState.clear(context)
        AlertFeedback.clear(context)
        for (name in listOf("swipewise_recent_motion", "swipewise_reregister"))
            context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
        resetArrivalPersistence(context)
        (context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancelAll()
        val store = GeofenceMetadataStore(context)
        store.clear()
        stores.forEach {
            store.write(MerchantMeta(it.id, listOf(MerchantOption(it.id, "Synthetic ${it.id}", "Retail", "Synthetic Card", 3.0,
                lat = north(it.atM), lng = LNG)), north(it.atM), LNG, 100f, dense = it.dense))
        }
        store.writeBoundary(north(0.0), LNG, 5_000f)
        ReregisterScheduler.enqueueUniqueWork = { _, _, _, request ->
            if (!request.workSpec.input.getBoolean(ReregisterScheduler.SAVED_ONLY, false)) searches++
        }
        DwellCheckReceiver.notificationPoster = poster
        NotificationHelper.wallClock = { 1_000_000_000L + SystemClock.elapsedRealtime() }
        location.install()
        steps.install()
        startMs = SystemClock.elapsedRealtime()
    }

    private fun tearDown() {
        DwellAlarms.cancelAll(context)
        resetArrivalPersistence(context)
        location.uninstall()
        steps.uninstall()
        ReregisterScheduler.enqueueUniqueWork = originalEnqueue
        NotificationHelper.wallClock = System::currentTimeMillis
        ShadowAlarmManager.setCanScheduleExactAlarms(false)
        BootIdentity.testBootCount = null
    }

    private companion object {
        const val LNG = -74.0
        fun north(m: Double) = 40.0 + m / 111_195.0
    }
}
