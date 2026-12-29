package com.appsoflife.swipewise

import com.appsoflife.swipewise.Arrival.Evidence
import com.appsoflife.swipewise.Arrival.Proof
import com.appsoflife.swipewise.Arrival.State
import com.appsoflife.swipewise.Arrival.Verdict
import com.google.android.gms.location.ActivityTransition
import com.google.android.gms.location.DetectedActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The pure decision: state x evidence x time. Times are seconds; the alert, when there is one, is at 1000. */
class ArrivalTest {
    private val s = 1_000_000_000L
    private val posted = 1000

    private fun fix(at: Int, speed: Float?, accuracy: Float = 10f) = FixObservation(10.0, 20.0, accuracy, at * s, speed)
    private fun Evidence.fix(at: Int, speed: Float?, accuracy: Float = 10f, now: Int = 100_000) =
        saw(this@ArrivalTest.fix(at, speed, accuracy), now * s)
    private fun Evidence.steps(at: Int, count: Long, last: Int) = read(Steps.Reading.Count(count, last * s, at * s, 5L))
    private fun Evidence.noSteps() = read(Steps.Reading.None(Steps.Missing.TIMEOUT, 2_000L))
    private fun Evidence.enter(type: Int, at: Int) = saw(type, ActivityTransition.ACTIVITY_TRANSITION_ENTER, at * s)
    private fun Evidence.leftVehicle(at: Int) =
        saw(DetectedActivity.IN_VEHICLE, ActivityTransition.ACTIVITY_TRANSITION_EXIT, at * s)
    private fun Evidence.at(now: Int, quiet: Int? = null) = judge(now * s, quiet?.let { it * s })

    private val onWheels = Verdict(State.ON_WHEELS)
    private val paused = Verdict(State.PAUSED)
    private fun arrived(proof: Proof) = Verdict(State.ARRIVED, proof)

    // --- reports only ---

    @Test fun `activity recognition was silent when it saw none of the drive before`() {
        fun drive(vararg at: Int) = at.fold(Evidence()) { e, t -> e.fix(t, 12f) }
        val drive = drive(500, 560)
        val inVehicle = DetectedActivity.IN_VEHICLE
        assertEquals(true, drive.activitySilent(1000 * s))
        assertEquals(false, drive.enter(inVehicle, 530).activitySilent(1000 * s))
        val later = drive(2000, 2060)
        assertEquals("15 min of slow streets first", false, later.enter(inVehicle, 1100).activitySilent(2100 * s))
        assertEquals("an earlier drive's", true, later.enter(inVehicle, 1099).activitySilent(2100 * s))
        assertEquals("walking is not the drive", true, drive.enter(DetectedActivity.WALKING, 570).activitySilent(1000 * s))
        assertNull("no drive", Evidence().activitySilent(1000 * s))
        assertNull("too short to judge", drive(500, 559).activitySilent(1000 * s))
        assertNull("5 min apart are two drives", drive(100, 160, 461).activitySilent(1000 * s))
        assertEquals("a pause of 5 min is one", true, drive(100, 400).activitySilent(1000 * s))
        assertEquals("15 min ago", true, drive.activitySilent(1460 * s))
        assertNull("longer ago", drive.activitySilent(1461 * s))
        assertEquals("a fix that came late moves nothing", 500 * s, drive.fix(100, 12f).driveStart)
        val updated = Evidence(wheels = 500 * s, car = 500 * s, driveStart = Long.MAX_VALUE)
        assertNull("begun before an update", updated.fix(620, 12f).activitySilent(1000 * s))
        assertEquals("the next one", true, updated.fix(1000, 12f).fix(1060, 12f).activitySilent(1100 * s))
    }

    @Test fun `steps are readable or not only once they were tried`() {
        assertNull(Evidence().stepsReadable)
        assertEquals(false, Evidence().noSteps().stepsReadable)
        assertEquals(true, Evidence().steps(900, 100, 800).stepsReadable)
        assertEquals("the last try counts", false, Evidence().steps(900, 100, 800).noSteps().stepsReadable)
    }

    @Test fun `no wheels means on foot, whatever else is missing`() {
        assertEquals(arrived(Proof.NO_WHEELS), Evidence().at(1000))
        assertEquals(arrived(Proof.NO_WHEELS), Evidence().noSteps().at(1000))
        assertEquals(arrived(Proof.NO_WHEELS), Evidence().fix(990, 3.9f).at(1000))
        assertEquals("a drive 15 min ago", onWheels, Evidence().fix(100, 12f).at(1000))
        assertEquals("one longer ago", arrived(Proof.NO_WHEELS), Evidence().fix(99, 12f).at(1000))
    }

    @Test fun `only a sharp fix from the past at 4 mps is wheels`() {
        for ((name, e) in mapOf(
            "4 mps" to Evidence().fix(900, 4f), "25 m" to Evidence().fix(900, 12f, 25f),
        )) assertEquals(name, 900 * s, e.wheels)
        for ((name, e) in mapOf(
            "3.9 mps" to Evidence().fix(900, 3.9f), "25.1 m" to Evidence().fix(900, 12f, 25.1f),
            "no speed" to Evidence().fix(900, null), "the future" to Evidence().fix(900, 12f, now = 899),
        )) assertEquals(name, 0L, e.wheels)
        assertEquals("an older one that came late", 900 * s, Evidence().fix(900, 5f).fix(800, 12f).wheels)
    }

    @Test fun `slowing below 8 mps pauses, a car speed after it is on wheels again`() {
        val drive = Evidence().fix(900, 12f)
        assertEquals(onWheels, drive.at(950))
        assertEquals("wheels and slowed at once", paused, drive.fix(940, 6f).at(950))
        assertEquals(paused, drive.fix(940, 0f, 50f).at(950))
        assertEquals("too rough to name a store", onWheels, drive.fix(940, 0f, 51f).at(950))
        assertEquals("no speed says nothing", onWheels, drive.fix(940, null).at(950))
        assertEquals(onWheels, drive.fix(940, 6f).fix(945, 8f).at(950))
        assertEquals("a slow fix from before the drive", onWheels, drive.fix(890, 0f).at(950))
    }

    @Test fun `the newest activity counts by its own time, against fixes and against itself`() {
        val vehicle = DetectedActivity.IN_VEHICLE
        val walking = DetectedActivity.WALKING
        val drive = Evidence().fix(900, 12f)
        assertEquals(onWheels, Evidence().enter(vehicle, 900).at(950))
        assertEquals("a slower fix cancels it", paused, Evidence().enter(vehicle, 900).fix(910, 0f).at(950))
        assertEquals("it cancels a slower fix", onWheels, Evidence().fix(910, 0f).enter(vehicle, 920).at(950))
        assertEquals(arrived(Proof.ACTIVITY), drive.enter(walking, 901).at(950))
        assertEquals(arrived(Proof.ACTIVITY), drive.leftVehicle(901).at(950))
        assertEquals("walking to the car", onWheels, drive.enter(walking, 899).at(950))
        assertEquals("a wheels fix cancels walking", paused, drive.enter(walking, 901).fix(910, 5f).at(950))
        assertEquals("standing is not an arrival", paused, drive.enter(DetectedActivity.STILL, 901).at(950))
        assertEquals("an old one that came late", onWheels, drive.enter(DetectedActivity.STILL, 800).at(950))
    }

    @Test fun `ten steps since the wheels prove it, nine do not`() {
        val parked = Evidence().fix(900, 12f).fix(920, 0f).steps(930, count = 500, last = 300)
        assertEquals("none since: the baseline is exact", 0L, parked.walked)
        assertEquals(paused, parked.steps(940, 509, 940).at(950))
        assertEquals(arrived(Proof.STEPS), parked.steps(940, 510, 940).at(950))
        assertEquals("a wheels fix starts the count again", paused, parked.steps(940, 510, 940).fix(945, 5f).at(950))
    }

    /** A count from before the last wheels may hold steps from before the drive: no proof. */
    @Test fun `an uncertain baseline never proves walking`() {
        val before = Evidence().fix(700, 12f).steps(705, 500, 300)
        val walkedBetween = before.fix(900, 12f).fix(920, 0f).steps(930, 560, 930)
        assertEquals("counting starts at the first reading after the wheels", 0L, walkedBetween.walked)
        assertEquals(paused, walkedBetween.at(935))
        assertEquals(arrived(Proof.STEPS), walkedBetween.steps(940, 570, 940).at(945))
        assertNull("nothing read since", before.fix(900, 12f).walked)
        val late = Evidence().steps(905, 500, 300).fix(900, 12f)
        assertEquals("a wheels fix that came after a reading without steps since it", 500L, late.base!!.count)
        assertEquals("with a step in between it is the first reading after them", 500L,
            Evidence().steps(905, 500, 903).fix(900, 12f).base!!.count)
    }

    /** A look reads the steps, then takes up to 8 s for its fix: that reading is the wheels' own. */
    @Test fun `the reading just before a wheels fix is its baseline, so the walk in counts from the first step`() {
        val look = Evidence().fix(700, 12f).steps(890, 500, 885).fix(900, 5f)
        assertEquals("nothing walked yet", 0L, look.walked)
        val walkedIn = look.fix(960, 0f).steps(960, 510, 960)
        assertEquals(arrived(Proof.STEPS), walkedIn.at(960))
        assertEquals("no step since the wheels makes it exact", 0L, look.steps(910, 503, 899).walked)
        assertNull("longer before it may be before the drive", Evidence().steps(889, 500, 885).fix(900, 5f).base)
        assertNull("Android dates \"in vehicle\" itself, maybe while walking to the car",
            Evidence().steps(890, 500, 885).enter(DetectedActivity.IN_VEHICLE, 900).base)
    }

    @Test fun `a restarted counter drops what was counted before`() {
        val walked = Evidence().fix(900, 12f).steps(910, 500, 300).steps(920, 505, 920)
        assertEquals(5L, walked.walked)
        assertEquals(0L, walked.steps(930, 3, 930).walked)
    }

    @Test fun `missing steps are no evidence, they only shorten the waits`() {
        val parked = Evidence().fix(900, 12f).fix(995, 0f)
        assertEquals(paused, parked.noSteps().at(1000))
        assertEquals("wheels expire after 2 min", arrived(Proof.NO_WHEELS), parked.noSteps().at(1021))
        assertEquals(paused, parked.at(1021))
        val stood = Evidence().fix(990, 12f).fix(995, 0f)
        assertEquals(paused, stood.noSteps().at(1039, posted))
        assertEquals("the stay is 40 s", arrived(Proof.STAYED), stood.noSteps().at(1040, posted))
        assertEquals("readable again", paused, stood.noSteps().steps(1010, 500, 300).at(1040, posted))
    }

    @Test fun `straight from road speed to standing takes 60 s, rolled in 40 s`() {
        val braked = Evidence().fix(980, 12f).fix(985, 3f).fix(995, 1f).fix(999, 0f)
        assertEquals("10 s of rolling is braking", paused, braked.at(1059, posted))
        assertEquals(arrived(Proof.STAYED), braked.at(1060, posted))
        val rolled = Evidence().fix(970, 12f).fix(980, 3.5f).fix(995, 1.2f).fix(999, 0f)
        assertEquals(paused, rolled.at(1039, posted))
        assertEquals(arrived(Proof.STAYED), rolled.at(1040, posted))
        assertEquals("only a waiting alert asks", paused, rolled.at(1040))
        assertFalse("a car speed in between", Evidence().fix(980, 3f).fix(988, 9f).fix(995, 3f).rolledIn(posted * s))
        assertFalse("rolling over 2 min before", Evidence().fix(860, 3f).fix(879, 3f).rolledIn(posted * s))
        assertTrue("some of it after the alert", Evidence().fix(995, 3f).fix(1010, 2f).rolledIn(posted * s))
        assertFalse("too rough to measure", Evidence().fix(980, 3f, 26f).fix(996, 3f, 26f).rolledIn(posted * s))
    }

    @Test fun `moving on wheels again starts the stay again`() {
        val crawled = Evidence().fix(980, 12f).fix(999, 0f).fix(1040, 5f).fix(1045, 0f)
        assertEquals(paused, crawled.at(1099, posted))
        assertEquals(arrived(Proof.STAYED), crawled.at(1100, posted))
    }

    @Test fun `a stay is measured in time, so one late look decides at once`() {
        val stood = Evidence().fix(980, 12f).fix(999, 0f)
        assertEquals(arrived(Proof.STAYED), stood.at(1500, posted))
    }

    // --- The logged alerts behind the design, as speeds and seconds only ---

    private class Logged(val drove: Boolean, val fixes: List<Triple<Int, Float, Float>>) {
        val gone = fixes.firstOrNull { (at, speed, _) -> at > 0 && speed >= 8f }?.first
    }

    private val logged = javaClass.getResourceAsStream("/arrival_replay.txt")!!.bufferedReader().readLines()
        .filterNot { it.startsWith("#") }.map { line ->
            Logged(line.startsWith("drive "), line.split(' ').drop(1).map { fix ->
                fix.split(':').let { (at, speed, accuracy) -> Triple(at.toInt(), speed.toFloat(), accuracy.toFloat()) }
            })
        }

    /** Seconds from the alert to its buzz, null when it was withdrawn first. Steps never count: none were logged. */
    private fun buzz(alert: Logged, readable: Boolean): Int? {
        fun seen(until: Int) = alert.fixes.filter { it.first <= until }.fold(Evidence()) { e, (at, speed, accuracy) ->
            e.fix(posted + at, speed, accuracy)
        }.let { if (readable) it.steps(posted + until, 500, 1) else it.noSteps() }
        if (seen(0).at(posted).arrived) return 0
        for (after in 10..300 step 10) {
            if (alert.gone != null && alert.gone <= after) return null
            if (seen(after).at(posted + after, posted).arrived) return after
        }
        return null
    }

    @Test fun `replay - every real stop buzzes, most drive-offs never do`() {
        val (drives, stops) = logged.partition { it.drove }
        assertEquals(33 to 13, drives.size to stops.size)
        for ((readable, buzzing) in mapOf(true to 6, false to 12)) {
            assertEquals("readable=$readable drive-offs", buzzing, drives.count { buzz(it, readable) != null })
            assertEquals("readable=$readable real stops", 13, stops.count { buzz(it, readable) != null })
        }
        assertEquals("without a single step counted", mapOf(0 to 1, 40 to 3, 60 to 9),
            stops.groupingBy { buzz(it, true)!! }.eachCount())
        assertEquals("steps can't be read", mapOf(0 to 5, 40 to 8), stops.groupingBy { buzz(it, false)!! }.eachCount())
    }
}
