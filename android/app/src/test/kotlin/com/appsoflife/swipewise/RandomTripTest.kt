package com.appsoflife.swipewise

import com.google.android.gms.location.GeofencingClient
import com.google.android.gms.tasks.Tasks
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.util.Random

/**
 * Trips nobody thought of: any mix of stores, driving, red lights, parking, walking and stays, under any
 * sky, with or without activity recognition. What must hold on every one of them. A failing trip is the
 * same each time: run its seed alone.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RandomTripTest {
    private val context get() = RuntimeEnvironment.getApplication()

    @Test fun `no alert comes while the car drives, or names a store that is far away`() {
        var alerts = 0
        for (seed in 1..TRIPS) {
            val trip = trip(seed)
            for ((s, store) in alerts(trip.run())) {
                alerts++
                assertTrue("seed $seed: alert for $store at $s s while driving", !trip.driving(s))
                assertTrue("seed $seed: $store was ${trip.metresFrom(store, s)} m away at $s s", trip.metresFrom(store, s) <= 150)
            }
        }
        assertTrue("only $alerts alerts on $TRIPS trips", alerts >= TRIPS)
    }

    @Test fun `nothing comes after signing out, and a changed clock does no harm`() {
        for (seed in 1..TRIPS / 2) {
            val plain = trip(seed).run()
            val at = alerts(plain).firstOrNull()?.first ?: continue
            assertEquals("seed $seed", emptyList<Any>(), alerts(trip(seed, at - 1, ::signOut).run()))
            AccountState.sync(context, "synthetic-user")
            val clock = trip(seed, at - 1) { NotificationHelper.wallClock = { 1_000_000L + android.os.SystemClock.elapsedRealtime() } }
            assertEquals("seed $seed", alerts(plain), alerts(clock.run()))
        }
    }

    private fun signOut() {
        val client = java.lang.reflect.Proxy.newProxyInstance(GeofencingClient::class.java.classLoader,
            arrayOf(GeofencingClient::class.java)) { _, _, _ -> Tasks.forResult<Void>(null) } as GeofencingClient
        GeofencePlugin().apply { initialize(context, client) }.onMethodCall(MethodCall("clearAccountState", null),
            object : MethodChannel.Result {
                override fun success(result: Any?) {}
                override fun error(code: String, message: String?, details: Any?) = error("$code $message")
                override fun notImplemented() = error("not implemented")
            })
        ShadowLooper.idleMainLooper()
    }

    /** When, and the store it names first. */
    private fun alerts(story: List<String>) = story.mapNotNull { line ->
        Regex("(\\d+)s BUZZ (?:maybe )?([^+]+).*").matchEntire(line)?.destructured?.let { (s, store) -> s.toInt() to store }
    }

    /** [what] happens at second [atS]. */
    private fun trip(seed: Int, atS: Int = -1, what: () -> Unit = {}): Trip {
        val r = Random(seed * 7919L)
        fun between(a: Double, b: Double) = a + r.nextDouble() * (b - a)
        fun <X> pick(vararg x: X) = x[r.nextInt(x.size)]
        val dense = pick(true, false, null)
        var at = between(-100.0, 100.0)
        val stores = (0..r.nextInt(12)).map { i ->
            at += if (dense == true) between(10.0, 90.0) else between(15.0, 350.0)
            Trip.Store("S$i", at, dense ?: r.nextBoolean())
        }
        val trip = Trip(context, stores, pick(*Trip.Activity.entries.toTypedArray()), pick(0, 0, 20, 45, 70), noise = seed.toLong())
        var m = stores.first().atM - between(150.0, 2500.0)
        trip.from(m).at(atS, what)
        val onFoot = r.nextInt(3) == 0
        fun move(to: Double, car: Boolean, sky: Trip.Sky = Trip.Sky.OPEN) {
            val seconds = maxOf(3, (Math.abs(to - m) / if (car) between(5.0, 17.0) else between(0.9, 1.7)).toInt())
            if (car) trip.drive(seconds, to, sky) else trip.walk(seconds, to, sky)
            m = to
        }
        repeat(1 + r.nextInt(4)) {
            val target = pick(*stores.toTypedArray()).atM
            if (r.nextBoolean()) { // A red light or a crossing on the way.
                move(pick(*stores.toTypedArray()).atM + between(-60.0, 60.0), !onFoot)
                trip.rest(10 + r.nextInt(100))
            }
            if (!onFoot) {
                move(target + between(-90.0, 90.0), true)
                trip.rest(pick(5, 15, 40, 120))
                if (r.nextInt(5) == 0) return@repeat // Never got out.
            }
            val indoors = pick(Trip.Sky.OPEN, Trip.Sky(18f), Trip.Sky(30f), Trip.Sky(45f), Trip.Sky(70f), Trip.Sky.NONE, Trip.Sky.LAST)
            move(target + between(-25.0, 25.0), false)
            move(target + between(-6.0, 6.0), false, indoors)
            trip.rest(pick(45, 120, 240, 600, 1500, 2700), indoors)
        }
        move(m + pick(-1.0, 1.0) * between(300.0, 1500.0), !onFoot)
        return trip
    }

    private companion object { const val TRIPS = 120 }
}
