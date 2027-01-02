package com.appsoflife.swipewise

import com.appsoflife.swipewise.Trip.Activity
import com.appsoflife.swipewise.Trip.Sky
import com.appsoflife.swipewise.Trip.Store
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The baseline: what 1.0.63 does on ordinary trips to ordinary stores, to the second. The owner
 * tried it for a week (January 2027) and it is good: no change may make one of these alerts later,
 * vaguer or lost. Change a line only when the owner agreed to that line's change.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SuburbTripTest {
    private val context get() = RuntimeEnvironment.getApplication()

    private class Case(val name: String, val trip: (Activity) -> Trip, vararg val story: String,
        /** With activity recognition working: the same, or more. */
        val withActivity: List<String> = story.toList(), val searches: Int = 1)

    private fun near(vararg stores: Pair<String, Double>, enterLateS: Int = 0, legs: Trip.() -> Unit): (Activity) -> Trip =
        { Trip(context, stores.map { (id, m) -> Store(id, m) }, it, enterLateS).apply(legs) }

    /** Out of a drive at 14 m/s into the parking lot of the store at 0. */
    private fun Trip.parkAt(m: Double) = from(-3_000.0).drive(200, -200.0).drive(40, m)

    private val onFoot = 45
    private val cases = listOf(
        Case("walk in", near("A" to 0.0, enterLateS = onFoot) { from(-200.0).walk(140, -5.0).rest(600) }, "127s BUZZ A", searches = 0),
        Case("walk in, no fix indoors", near("A" to 0.0, enterLateS = onFoot) {
            from(-200.0).walk(120, -32.0).walk(20, -5.0, Sky.NONE).rest(600, Sky.NONE) }, "135s BUZZ maybe A", searches = 0),
        Case("walk in, an old fix indoors", near("A" to 0.0, enterLateS = onFoot) {
            from(-200.0).walk(120, -32.0).walk(20, -5.0, Sky.LAST).rest(600, Sky.LAST) }, "127s BUZZ A", searches = 0),
        Case("walk in, a rough fix indoors", near("A" to 0.0, enterLateS = onFoot) {
            from(-200.0).walk(120, -32.0).walk(20, -5.0, Sky(65f)).rest(600, Sky(65f)) }, "153s BUZZ maybe A", searches = 0),
        Case("walk past", near("A" to 0.0, enterLateS = onFoot) { from(-200.0).walk(300, 200.0) }, "130s BUZZ A", searches = 0),
        Case("park and walk in", near("A" to 0.0) { parkAt(-30.0).rest(20).walk(25, -5.0).rest(600) }, "244s quiet A", "264s BUZZ A"),
        Case("park and walk in, no fix indoors", near("A" to 0.0) {
            parkAt(-30.0).rest(5).walk(20, -5.0, Sky.NONE).rest(600, Sky.NONE) }, "244s quiet A", "254s BUZZ A"),
        Case("park and stay in the car", near("A" to 0.0) { parkAt(-30.0).rest(300) }, "244s quiet A", "304s BUZZ A"),
        Case("park outside the area", near("A" to 0.0, enterLateS = onFoot) {
            from(-3_000.0).drive(200, -200.0).drive(20, -130.0).rest(20).walk(100, -5.0).rest(300) }, "319s BUZZ A"),
        Case("drive-through", near("A" to 0.0) {
            from(-3_000.0).drive(200, -60.0).drive(30, -20.0).rest(90).drive(10, 0.0).rest(60).drive(60, 900.0) },
            "208s quiet A", "248s BUZZ A", "397s gone"),
        Case("red light", near("A" to 0.0) { from(-3_000.0).drive(200, -40.0).rest(35).drive(60, 900.0) },
            "206s quiet A", "244s gone", searches = 0),
        Case("drive past", near("A" to 0.0) { from(-3_000.0).drive(400, 3_000.0) }, searches = 0),
        Case("strip mall", near("A" to 0.0, "B" to 18.0, "C" to 60.0) { parkAt(-20.0).rest(20).walk(20, 0.0).rest(600) },
            "243s quiet A", "273s BUZZ A"),
        Case("strip mall, then the shop next door", near("A" to 0.0, "B" to 70.0) {
            parkAt(-20.0).rest(20).walk(20, 0.0).rest(600).walk(60, 70.0).rest(600) }, "243s quiet A", "273s BUZZ A",
            withActivity = listOf("243s quiet A", "273s BUZZ A", "1015s BUZZ B"), searches = 2),
        Case("out to the car and back in", near("A" to 0.0) {
            parkAt(-20.0).rest(20).walk(20, 0.0).rest(300).walk(100, -130.0).rest(60).walk(100, 0.0).rest(300) },
            "243s quiet A", "273s BUZZ A", searches = 2),
        Case("two stops", near("A" to 0.0, "B" to 900.0) {
            parkAt(-20.0).rest(20).walk(20, 0.0).rest(600).walk(20, -20.0).rest(20).drive(90, 880.0).rest(15).walk(15, 900.0).rest(300) },
            "243s quiet A", "273s BUZZ A", "933s gone", "1012s quiet B", "1032s BUZZ B", searches = 2),
    )

    private fun lines(activity: Activity, story: (Case) -> List<String>) = assertEquals(
        cases.joinToString("\n") { "${it.name}: ${story(it)}" },
        cases.joinToString("\n") { "${it.name}: ${it.trip(activity).run()}" })

    @Test fun `without activity recognition`() = lines(Activity.NONE) { it.story.toList() }

    private fun withActivity(case: Case) =
        case.withActivity + if (case.searches > 0) listOf("searches=${case.searches}") else emptyList()

    @Test fun `with activity recognition`() = lines(Activity.ON_TIME, ::withActivity)

    @Test fun `with a recogniser whose clock runs ahead it is the same`() = lines(Activity.AHEAD, ::withActivity)
}
