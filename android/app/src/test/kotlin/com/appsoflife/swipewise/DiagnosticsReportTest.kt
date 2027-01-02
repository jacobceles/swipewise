package com.appsoflife.swipewise

import com.appsoflife.swipewise.DiagnosticsReport.Availability as A
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DiagnosticsReportTest {
    private fun fixture(name: String) = requireNotNull(
        javaClass.getResourceAsStream("/diagnostics_protocol/v2/$name"),
    ).bufferedReader().use { JSONObject(it.readText()) }

    private fun canonical(value: Any): String = when (value) {
        is JSONObject -> value.keys().asSequence().toList().sorted().joinToString(",", "{", "}") {
            JSONObject.quote(it) + ":" + canonical(value.get(it))
        }
        is JSONArray -> (0 until value.length()).joinToString(",", "[", "]") { canonical(value.get(it)) }
        is String -> JSONObject.quote(value)
        else -> value.toString()
    }

    @Test fun `typed feedback projection matches frozen fixture`() {
        val cap = DiagnosticsReport.Capabilities(
            A.UNKNOWN, A.UNKNOWN, DiagnosticsReport.LocationPermission.FOREGROUND_COARSE, A.UNKNOWN,
            A.DISABLED, A.UNKNOWN, A.UNKNOWN, A.UNKNOWN,
        )
        val health = DiagnosticsReport.Health(
            DiagnosticsController.Discovery.UNKNOWN, DiagnosticsController.Registration.UNKNOWN,
            DiagnosticsController.Cache.UNKNOWN, 0, 0, 0, false,
        )
        val content = DiagnosticsReport.Content(
            2, 39, 3, DiagnosticsReport.Manufacturer.ONEPLUS, 35, cap, health, emptyList(),
            DiagnosticsReport.Feedback(DiagnosticsReport.FeedbackLabel.MISSED, arrivalOffset = DiagnosticsReport.Offset.M5_15),
        )
        val bytes = DiagnosticsReport.serialize(
            "00000000-0000-4000-8000-000000000014",
            "BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBA", content,
        )
        assertEquals(canonical(fixture("valid-feedback-only.json")), canonical(JSONObject(String(bytes, Charsets.UTF_8))))
    }

    @Test fun `typed health check projection matches frozen fixture`() {
        val cap = DiagnosticsReport.Capabilities(
            A.ENABLED, A.ENABLED, DiagnosticsReport.LocationPermission.BACKGROUND_PRECISE, A.ENABLED,
            A.DISABLED, A.DISABLED, A.DISABLED, A.DISABLED,
        )
        val check = DiagnosticsReport.HealthCheck(45, DiagnosticsReport.Manufacturer.SAMSUNG, 35, cap,
            DiagnosticsReport.StoreAreas.REGISTERED)
        val bytes = check.serialize("00000000-0000-4000-8000-000000000021")
        assertEquals(canonical(fixture("valid-health-check.json")), canonical(JSONObject(String(bytes, Charsets.UTF_8))))
        for (state in DiagnosticsReport.StoreAreas.entries) {
            val wire = JSONObject(String(check.copy(storeAreas = state).serialize("00000000-0000-4000-8000-000000000021")))
            assertEquals(state.name.lowercase(), wire.getJSONObject("content").getString("storeAreas"))
        }
        assertThrows(IllegalArgumentException::class.java) { check.serialize("not-a-uuid") }
        assertThrows(IllegalArgumentException::class.java) { check.copy(androidApi = 22) }
    }

    @Test fun `typed attempt projects only allowlisted fields and validates semantics`() {
        val cap = DiagnosticsReport.Capabilities(
            A.ENABLED, A.ENABLED, DiagnosticsReport.LocationPermission.BACKGROUND_PRECISE,
            A.ENABLED, A.ENABLED, A.DISABLED, A.DISABLED, A.UNKNOWN,
        )
        val attempt = DiagnosticsReport.Attempt(
            "00000000-0000-4000-8000-000000000002", 120, DiagnosticsReport.Context.BASELINE, 30,
            DiagnosticsReport.VerificationMode.BALANCED, DiagnosticsReport.EntryQuality.COMPATIBLE,
            cap, DiagnosticsReport.Outcome.NOTIFICATION_SUBMITTED, DiagnosticsReport.Notification.SUBMITTED,
            false, listOf(DiagnosticsReport.Event(DiagnosticsReport.Stage.ENTER, 0)),
        )
        val json = attempt.json()
        assertEquals(11, json.length())
        assertFalse(json.has("operationalToken"))
        assertThrows(IllegalArgumentException::class.java) { attempt.copy(startedOffsetSeconds = 61) }
        assertThrows(IllegalArgumentException::class.java) { attempt.copy(startedOffsetSeconds = 172_860) }
        assertEquals(120, DiagnosticsReport.startedOffsetSeconds(1_000_000, 1_000_000 - 179_999))
        assertEquals(0, DiagnosticsReport.startedOffsetSeconds(1_000_000, 1_000_001))
        assertEquals(172_800, DiagnosticsReport.startedOffsetSeconds(Long.MAX_VALUE / 2, 0))
        assertThrows(IllegalArgumentException::class.java) {
            attempt.copy(events = listOf(
                DiagnosticsReport.Event(DiagnosticsReport.Stage.ALARM, 2),
                DiagnosticsReport.Event(DiagnosticsReport.Stage.ENTER, 1),
            ))
        }
        assertThrows(IllegalArgumentException::class.java) { attempt.copy(events = List(21) { attempt.events[0] }) }
        val health = DiagnosticsReport.Health(DiagnosticsController.Discovery.UNKNOWN,
            DiagnosticsController.Registration.UNKNOWN, DiagnosticsController.Cache.UNKNOWN, 1, 0, 0, false)
        assertThrows(IllegalArgumentException::class.java) {
            DiagnosticsReport.Content(1, 1, 1, DiagnosticsReport.Manufacturer.UNKNOWN, 34, cap,
                health, listOf(attempt.copy(incomplete = true)))
        }
        DiagnosticsReport.Content(1, 1, 1, DiagnosticsReport.Manufacturer.UNKNOWN, 34, cap,
            health.copy(incomplete = true), listOf(attempt.copy(incomplete = true)))
    }

    @Test fun `typed attempt report matches frozen fixture`() {
        val header = DiagnosticsReport.Capabilities(
            A.ENABLED, A.ENABLED, DiagnosticsReport.LocationPermission.BACKGROUND_PRECISE, A.ENABLED,
            A.ENABLED, A.DISABLED, A.DISABLED, A.UNKNOWN,
        )
        val attemptCap = header.copy(activityPermission = A.UNKNOWN, exactAlarm = A.DISABLED,
            batterySaver = A.ENABLED, backgroundRestricted = A.UNKNOWN, ignoresBatteryOptimizations = A.DISABLED)
        val attemptId = "00000000-0000-4000-8000-000000000012"
        val laterId = "00000000-0000-4000-8000-000000000013"
        val events = listOf(
            DiagnosticsReport.Event(DiagnosticsReport.Stage.ENTER, 0, fixAge = DiagnosticsReport.FixAge.S15_60, fixAccuracy = DiagnosticsReport.FixAccuracy.M0_25,
                enterLag = DiagnosticsReport.EnterLag.S15_30),
            DiagnosticsReport.Event(DiagnosticsReport.Stage.ARM, 0, scheduledDelayMs = 30000, outcome = DiagnosticsReport.Outcome.ARMED),
            DiagnosticsReport.Event(DiagnosticsReport.Stage.ALARM, 31000, scheduledDelayMs = 30000),
            DiagnosticsReport.Event(DiagnosticsReport.Stage.ACQUISITION_START, 31000),
            DiagnosticsReport.Event(DiagnosticsReport.Stage.ACQUISITION_RESULT, 32000, acquisitionMs = 1000,
                fixAge = DiagnosticsReport.FixAge.MISSING, fixAccuracy = DiagnosticsReport.FixAccuracy.MISSING,
                acquisitionCompletion = DiagnosticsReport.AcquisitionCompletion.NULL),
            DiagnosticsReport.Event(DiagnosticsReport.Stage.FALLBACK, 32000, outcome = DiagnosticsReport.Outcome.APPROXIMATE),
            DiagnosticsReport.Event(DiagnosticsReport.Stage.NOTIFICATION_SUBMISSION, 32000, outcome = DiagnosticsReport.Outcome.NOTIFICATION_SUBMITTED),
        )
        val attempt = DiagnosticsReport.Attempt(
            attemptId, 7200, DiagnosticsReport.Context.BASELINE, 30, DiagnosticsReport.VerificationMode.BALANCED,
            DiagnosticsReport.EntryQuality.COMPATIBLE, attemptCap, DiagnosticsReport.Outcome.NOTIFICATION_SUBMITTED,
            DiagnosticsReport.Notification.SUBMITTED, false, events,
        )
        val later = attempt.copy(
            attemptId = laterId, startedOffsetSeconds = 0, outcome = DiagnosticsReport.Outcome.REJECTED_MOTION,
            notification = DiagnosticsReport.Notification.NOT_ATTEMPTED,
            events = listOf(
                DiagnosticsReport.Event(DiagnosticsReport.Stage.ENTER, 0, fixAge = DiagnosticsReport.FixAge.S0_15, fixAccuracy = DiagnosticsReport.FixAccuracy.M25_50),
                DiagnosticsReport.Event(DiagnosticsReport.Stage.DECISION, 30000, outcome = DiagnosticsReport.Outcome.REJECTED_MOTION),
            ),
        )
        val health = DiagnosticsReport.Health(DiagnosticsController.Discovery.CACHE_ONLY,
            DiagnosticsController.Registration.REGISTERED, DiagnosticsController.Cache.HIT, 2, 0, 0, false)
        val content = DiagnosticsReport.Content(
            1, 39, 1, DiagnosticsReport.Manufacturer.GOOGLE, 34, header, health, listOf(attempt, later),
            DiagnosticsReport.Feedback(DiagnosticsReport.FeedbackLabel.MISSED, laterId, DiagnosticsReport.Offset.M1_5),
        )
        val bytes = DiagnosticsReport.serialize("00000000-0000-4000-8000-000000000011",
            "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA", content)
        assertEquals(canonical(fixture("valid-report.json")), canonical(JSONObject(String(bytes, Charsets.UTF_8))))
    }

    @Test fun `typed arrival policy 3 details match frozen fixture`() {
        val cap = DiagnosticsReport.Capabilities(
            A.ENABLED, A.ENABLED, DiagnosticsReport.LocationPermission.BACKGROUND_PRECISE, A.ENABLED,
            A.ENABLED, A.DISABLED, A.DISABLED, A.ENABLED,
        )
        val decision = DiagnosticsReport.Stage.DECISION
        val dense = DiagnosticsReport.Attempt(
            "00000000-0000-4000-8000-000000000022", 600, DiagnosticsReport.Context.DENSE, 60,
            DiagnosticsReport.VerificationMode.FRESH_REQUIRED, DiagnosticsReport.EntryQuality.COMPATIBLE, cap,
            DiagnosticsReport.Outcome.NOTIFICATION_SUBMITTED, DiagnosticsReport.Notification.SUBMITTED, false, listOf(
                DiagnosticsReport.Event(DiagnosticsReport.Stage.ENTER, 0, fixAge = DiagnosticsReport.FixAge.S0_15,
                    fixAccuracy = DiagnosticsReport.FixAccuracy.M0_25, enterLag = DiagnosticsReport.EnterLag.S0_15),
                DiagnosticsReport.Event(DiagnosticsReport.Stage.ARM, 0, scheduledDelayMs = 60000, outcome = DiagnosticsReport.Outcome.ARMED),
                DiagnosticsReport.Event(decision, 62000, DiagnosticsReport.Check.INITIAL,
                    outcome = DiagnosticsReport.Outcome.RECHECK_SCHEDULED,
                    motionReject = DiagnosticsReport.MotionRejectReason.STABILITY_FAILED,
                    nearestStore = DiagnosticsReport.NearestStore.M15_35),
                DiagnosticsReport.Event(DiagnosticsReport.Stage.NOTIFICATION_SUBMISSION, 93000, DiagnosticsReport.Check.RECHECK,
                    outcome = DiagnosticsReport.Outcome.NOTIFICATION_SUBMITTED),
                DiagnosticsReport.Event(decision, 93000, DiagnosticsReport.Check.RECHECK,
                    outcome = DiagnosticsReport.Outcome.VERIFIED, stopProof = DiagnosticsReport.StopProof.TWO_SAMPLE,
                    candidateCount = DiagnosticsReport.CandidateCount.TWO_TO_FOUR, candidatesTruncated = true,
                    nearestStore = DiagnosticsReport.NearestStore.M0_15),
            ),
        )
        val walkedOn = dense.copy(
            attemptId = "00000000-0000-4000-8000-000000000023", startedOffsetSeconds = 0,
            context = DiagnosticsReport.Context.BASELINE, effectiveDwellSeconds = 15,
            verificationMode = DiagnosticsReport.VerificationMode.BALANCED,
            outcome = DiagnosticsReport.Outcome.REJECTED_MOTION, notification = DiagnosticsReport.Notification.NOT_ATTEMPTED,
            events = listOf(
                DiagnosticsReport.Event(DiagnosticsReport.Stage.ENTER, 0, fixAge = DiagnosticsReport.FixAge.S0_15,
                    fixAccuracy = DiagnosticsReport.FixAccuracy.M0_25),
                DiagnosticsReport.Event(decision, 16000, DiagnosticsReport.Check.INITIAL,
                    outcome = DiagnosticsReport.Outcome.REJECTED_MOTION, motionReject = DiagnosticsReport.MotionRejectReason.SPEED,
                    nearestStore = DiagnosticsReport.NearestStore.OVER60),
            ),
        )
        val health = DiagnosticsReport.Health(DiagnosticsController.Discovery.AVAILABLE,
            DiagnosticsController.Registration.REGISTERED, DiagnosticsController.Cache.MISS, 2, 0, 0, false,
            DiagnosticsReport.RegistrationHealth(DiagnosticsReport.RegistrationTrigger.BOUNDARY,
                DiagnosticsReport.RegistrationOutcome.OK_SEARCH, DiagnosticsReport.Coverage.M150_300,
                DiagnosticsReport.RegistrationFix.LAST_KNOWN_UNDER_60S))
        val content = DiagnosticsReport.Content(2, 47, 3, DiagnosticsReport.Manufacturer.SAMSUNG, 35, cap, health,
            listOf(dense, walkedOn))
        val bytes = DiagnosticsReport.serialize("00000000-0000-4000-8000-000000000021",
            "CCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCA", content)
        assertEquals(canonical(fixture("valid-report-details.json")), canonical(JSONObject(String(bytes, Charsets.UTF_8))))
        // Stored rows round-trip every detail.
        val stored = DiagnosticsReport.attemptFromStored(dense.json(), dense.attemptId, dense.startedOffsetSeconds)
        assertEquals(dense, stored)
        assertEquals(health.registrationHealth,
            DiagnosticsReport.RegistrationHealth.fromStored(health.registrationHealth!!.json().toString()))
    }

    @Test fun `typed arrival policy 4 details match frozen fixture`() {
        val cap = DiagnosticsReport.Capabilities(
            A.ENABLED, A.ENABLED, DiagnosticsReport.LocationPermission.BACKGROUND_PRECISE, A.ENABLED,
            A.ENABLED, A.DISABLED, A.DISABLED, A.ENABLED,
        )
        val decision = DiagnosticsReport.Stage.DECISION
        val one = DiagnosticsReport.CandidateCount.ONE
        val m0 = DiagnosticsReport.NearestStore.M0_15
        val still = DiagnosticsReport.ActivityKind.STILL
        val slow = DiagnosticsReport.FixSpeed.MPS0_0_5
        val twoSample = DiagnosticsReport.StopProof.TWO_SAMPLE
        val dense = DiagnosticsReport.Attempt(
            "00000000-0000-4000-8000-000000000032", 900, DiagnosticsReport.Context.DENSE, 60,
            DiagnosticsReport.VerificationMode.FRESH_REQUIRED, DiagnosticsReport.EntryQuality.COMPATIBLE, cap,
            DiagnosticsReport.Outcome.SUPPRESSED_SAME_VISIT, DiagnosticsReport.Notification.NOT_ATTEMPTED, false, listOf(
                DiagnosticsReport.Event(DiagnosticsReport.Stage.ENTER, 0, fixAge = DiagnosticsReport.FixAge.S0_15,
                    fixAccuracy = DiagnosticsReport.FixAccuracy.M0_25, enterLag = DiagnosticsReport.EnterLag.S0_15),
                DiagnosticsReport.Event(DiagnosticsReport.Stage.ARM, 0, scheduledDelayMs = 60000, outcome = DiagnosticsReport.Outcome.ARMED),
                DiagnosticsReport.Event(decision, 62000, DiagnosticsReport.Check.INITIAL,
                    outcome = DiagnosticsReport.Outcome.RECHECK_SCHEDULED,
                    motionReject = DiagnosticsReport.MotionRejectReason.STABILITY_FAILED,
                    nearestStore = DiagnosticsReport.NearestStore.M15_35, activity = DiagnosticsReport.ActivityKind.WALKING,
                    activityAge = DiagnosticsReport.ActivityAge.M1_5, fixSpeed = DiagnosticsReport.FixSpeed.MPS0_5_2),
                DiagnosticsReport.Event(decision, 93000, DiagnosticsReport.Check.RECHECK,
                    outcome = DiagnosticsReport.Outcome.SUPPRESSED_SAME_VISIT, stopProof = twoSample, candidateCount = one,
                    candidatesTruncated = false, nearestStore = m0, activity = still,
                    activityAge = DiagnosticsReport.ActivityAge.S0_60, fixSpeed = slow,
                    sameVisitRule = DiagnosticsReport.SameVisitRule.FIRST_CANDIDATE_ARMED,
                    displacement = DiagnosticsReport.Displacement.M0_10),
            ),
        )
        val nextDoor = dense.copy(
            attemptId = "00000000-0000-4000-8000-000000000033", startedOffsetSeconds = 600,
            context = DiagnosticsReport.Context.BASELINE, effectiveDwellSeconds = 30,
            verificationMode = DiagnosticsReport.VerificationMode.BALANCED,
            events = listOf(
                DiagnosticsReport.Event(DiagnosticsReport.Stage.NEXT_DOOR, 0),
                DiagnosticsReport.Event(DiagnosticsReport.Stage.ARM, 0, scheduledDelayMs = 30000, outcome = DiagnosticsReport.Outcome.ARMED),
                DiagnosticsReport.Event(decision, 31000, DiagnosticsReport.Check.NEXT_DOOR,
                    outcome = DiagnosticsReport.Outcome.RECHECK_SCHEDULED, stopProof = DiagnosticsReport.StopProof.LIVE_DWELL,
                    candidateCount = one, candidatesTruncated = false, nearestStore = m0,
                    activity = DiagnosticsReport.ActivityKind.UNKNOWN, activityAge = DiagnosticsReport.ActivityAge.UNKNOWN,
                    fixSpeed = DiagnosticsReport.FixSpeed.MISSING, sameVisitRule = DiagnosticsReport.SameVisitRule.RECHECK_CANDIDATE,
                    displacement = DiagnosticsReport.Displacement.M35_75),
                DiagnosticsReport.Event(decision, 92000, DiagnosticsReport.Check.RECHECK,
                    outcome = DiagnosticsReport.Outcome.SUPPRESSED_SAME_VISIT, stopProof = twoSample, candidateCount = one,
                    candidatesTruncated = false, nearestStore = m0, activity = still,
                    activityAge = DiagnosticsReport.ActivityAge.M30_120, fixSpeed = slow,
                    sameVisitRule = DiagnosticsReport.SameVisitRule.UNSTABLE_CANDIDATE,
                    displacement = DiagnosticsReport.Displacement.M10_20),
            ),
        )
        val initial = DiagnosticsReport.Check.INITIAL
        val fallback = dense.copy(
            attemptId = "00000000-0000-4000-8000-000000000034", startedOffsetSeconds = 0,
            context = DiagnosticsReport.Context.BASELINE, effectiveDwellSeconds = 15,
            verificationMode = DiagnosticsReport.VerificationMode.BALANCED,
            outcome = DiagnosticsReport.Outcome.APPROXIMATE, notification = DiagnosticsReport.Notification.SUBMITTED,
            events = listOf(
                DiagnosticsReport.Event(DiagnosticsReport.Stage.ENTER, 0, fixAge = DiagnosticsReport.FixAge.S0_15,
                    fixAccuracy = DiagnosticsReport.FixAccuracy.M0_25, enterLag = DiagnosticsReport.EnterLag.S15_30),
                DiagnosticsReport.Event(DiagnosticsReport.Stage.ARM, 0, scheduledDelayMs = 15000, outcome = DiagnosticsReport.Outcome.ARMED),
                DiagnosticsReport.Event(DiagnosticsReport.Stage.ACQUISITION_RESULT, 24000, initial, acquisitionMs = 8000,
                    fixAge = DiagnosticsReport.FixAge.OVER120, fixAccuracy = DiagnosticsReport.FixAccuracy.M0_25,
                    acquisitionCompletion = DiagnosticsReport.AcquisitionCompletion.TIMEOUT),
                DiagnosticsReport.Event(DiagnosticsReport.Stage.FALLBACK, 24000, initial),
                DiagnosticsReport.Event(DiagnosticsReport.Stage.NOTIFICATION_SUBMISSION, 24000, initial,
                    outcome = DiagnosticsReport.Outcome.NOTIFICATION_SUBMITTED),
                DiagnosticsReport.Event(decision, 24000, initial, outcome = DiagnosticsReport.Outcome.APPROXIMATE,
                    candidateCount = DiagnosticsReport.CandidateCount.TWO_TO_FOUR, candidatesTruncated = false,
                    nearestStore = DiagnosticsReport.NearestStore.M35_60, activity = DiagnosticsReport.ActivityKind.IN_VEHICLE,
                    activityAge = DiagnosticsReport.ActivityAge.OVER120M, fixSpeed = DiagnosticsReport.FixSpeed.OVER2),
            ),
        )
        val health = DiagnosticsReport.Health(DiagnosticsController.Discovery.AVAILABLE,
            DiagnosticsController.Registration.REGISTERED, DiagnosticsController.Cache.MISS, 3, 0, 0, false,
            DiagnosticsReport.RegistrationHealth(DiagnosticsReport.RegistrationTrigger.VEHICLE_EXIT,
                DiagnosticsReport.RegistrationOutcome.OK_SEARCH, DiagnosticsReport.Coverage.M75_150,
                DiagnosticsReport.RegistrationFix.FRESH, DiagnosticsReport.Refinement.R4,
                DiagnosticsReport.CoverageLimiter.PLACES_CAP, DiagnosticsReport.FenceCount.C31_49),
            DiagnosticsReport.RegistrationSummary(ok = 2, partial = 0, deferredDriving = 4, failed = 0,
                boundaryExits = 9, vehicleExits = 16))
        val content = DiagnosticsReport.Content(2, 48, 4, DiagnosticsReport.Manufacturer.SAMSUNG, 35, cap, health,
            listOf(dense, nextDoor, fallback))
        val bytes = DiagnosticsReport.serialize("00000000-0000-4000-8000-000000000031",
            "DDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDA", content)
        assertEquals(canonical(fixture("valid-report-policy4.json")), canonical(JSONObject(String(bytes, Charsets.UTF_8))))
        // Stored rows round-trip every detail.
        for (attempt in listOf(dense, nextDoor, fallback)) {
            assertEquals(attempt, DiagnosticsReport.attemptFromStored(attempt.json(), attempt.attemptId, attempt.startedOffsetSeconds))
        }
        assertEquals(health.registrationHealth,
            DiagnosticsReport.RegistrationHealth.fromStored(health.registrationHealth!!.json().toString()))
    }

    @Test fun `what showed the arrival serializes and reads back, and only where it can be true`() {
        val fixture = fixture("valid-report-policy18.json").getJSONObject("content").getJSONArray("attempts").getJSONObject(0)
        val id = fixture.getString("attemptId")
        val attempt = DiagnosticsReport.attemptFromStored(fixture, id, 2400)
        assertEquals(listOf(DiagnosticsReport.ArrivalProof.ON_FOOT, true, false, true),
            listOf(attempt.arrivalProof, attempt.stepsReadable, attempt.activitySilent, attempt.rolledIn))
        assertEquals(canonical(fixture), canonical(attempt.json()))
        assertEquals(listOf("no_wheels", "on_foot", "stayed"),
            DiagnosticsReport.ArrivalProof.entries.map { attempt.copy(arrivalProof = it).json().getString("arrivalProof") })
        val none = attempt.copy(arrivalProof = null, stepsReadable = null, activitySilent = null, rolledIn = null)
        for (key in listOf("arrivalProof", "stepsReadable", "activitySilent", "rolledIn")) assertFalse(key, none.json().has(key))
        assertEquals(none, DiagnosticsReport.attemptFromStored(none.json(), id, 2400))
        for (buzz in listOf(DiagnosticsReport.Buzz.WITHDRAWN, DiagnosticsReport.Buzz.NOT_BUZZED, DiagnosticsReport.Buzz.PENDING, null))
            assertThrows(IllegalArgumentException::class.java) { attempt.copy(buzz = buzz) }
        val unposted = none.copy(notification = DiagnosticsReport.Notification.NOT_ATTEMPTED, healed = null, stay = null,
            departure = null, buzz = null)
        assertThrows(IllegalArgumentException::class.java) { unposted.copy(arrivalProof = DiagnosticsReport.ArrivalProof.STAYED) }
        assertThrows(IllegalArgumentException::class.java) { unposted.copy(stepsReadable = false) }
        assertThrows(IllegalArgumentException::class.java) { unposted.copy(activitySilent = false) }
    }

    @Test fun `a return and Battery Saver's location mode serialize and read back`() {
        val fixture = fixture("valid-report-policy19.json").getJSONObject("content").getJSONArray("attempts").getJSONObject(0)
        val id = fixture.getString("attemptId")
        val attempt = DiagnosticsReport.attemptFromStored(fixture, id, 2400)
        assertEquals(1, attempt.returnRound)
        assertEquals(DiagnosticsReport.LocationPowerSave.UNCHANGED, attempt.capabilities.locationPowerSave)
        assertEquals(canonical(fixture), canonical(attempt.json()))
        for (bad in listOf(0, 3)) assertThrows(IllegalArgumentException::class.java) { attempt.copy(returnRound = bad) }
        // Since policy 19 an ordinary store is come back to as well.
        val ordinary = attempt.copy(context = DiagnosticsReport.Context.BASELINE, returnRound = 2)
        assertEquals(ordinary, DiagnosticsReport.attemptFromStored(ordinary.json(), id, 2400))
        // As stored by 1.0.63.
        val older = attempt.copy(returnRound = null, capabilities = attempt.capabilities.copy(locationPowerSave = null))
        assertFalse(older.json().has("returnRound") || older.json().getJSONObject("capabilities").has("locationPowerSave"))
        assertEquals(older, DiagnosticsReport.attemptFromStored(older.json(), id, 2400))
    }

    @Test fun `every buzz ending serializes and reads back, an unknown one or an unposted alert's does not`() {
        val fixture = fixture("valid-report-policy16.json").getJSONObject("content").getJSONArray("attempts").getJSONObject(0)
        val id = fixture.getString("attemptId")
        val attempt = DiagnosticsReport.attemptFromStored(fixture, id, 2400)
        assertEquals(DiagnosticsReport.Buzz.BUZZED, attempt.buzz)
        assertEquals(canonical(fixture), canonical(attempt.json()))
        assertEquals(listOf("buzzed", "buzzed_late", "withdrawn", "not_buzzed", "pending"),
            DiagnosticsReport.Buzz.entries.map { attempt.copy(buzz = it).json().getString("buzz") })
        for (buzz in DiagnosticsReport.Buzz.entries + null) {
            val one = attempt.copy(buzz = buzz)
            assertEquals(one, DiagnosticsReport.attemptFromStored(one.json(), id, 2400))
        }
        assertFalse(attempt.copy(buzz = null).json().has("buzz"))
        assertThrows(IllegalArgumentException::class.java) {
            DiagnosticsReport.attemptFromStored(JSONObject(fixture.toString()).put("buzz", "lost"), id, 2400)
        }
        assertThrows(IllegalArgumentException::class.java) {
            attempt.copy(notification = DiagnosticsReport.Notification.NOT_ATTEMPTED, healed = null, stay = null, departure = null)
        }
    }

    @Test fun `arrival policy 4 buckets follow their boundaries`() {
        val minute = 60_000L
        assertEquals(listOf(DiagnosticsReport.ActivityAge.S0_60, DiagnosticsReport.ActivityAge.S0_60, DiagnosticsReport.ActivityAge.M1_5,
            DiagnosticsReport.ActivityAge.M1_5, DiagnosticsReport.ActivityAge.M5_30, DiagnosticsReport.ActivityAge.M5_30,
            DiagnosticsReport.ActivityAge.M30_120, DiagnosticsReport.ActivityAge.M30_120, DiagnosticsReport.ActivityAge.OVER120M),
            listOf(0L, minute, minute + 1, 5 * minute, 5 * minute + 1, 30 * minute, 30 * minute + 1, 120 * minute, 120 * minute + 1)
                .map { DiagnosticsReport.ActivityAge.of(it * 1_000_000L) })
        assertEquals(listOf(DiagnosticsReport.FixSpeed.MISSING, DiagnosticsReport.FixSpeed.MPS0_0_5, DiagnosticsReport.FixSpeed.MPS0_0_5,
            DiagnosticsReport.FixSpeed.MPS0_5_1, DiagnosticsReport.FixSpeed.MPS1_2, DiagnosticsReport.FixSpeed.MPS2_5),
            listOf(null, 0f, 0.5f, 0.51f, 2f, 2.01f).map { DiagnosticsReport.FixSpeed.of(it) })
        assertEquals("A non-finite or negative speed is no speed", List(4) { DiagnosticsReport.FixSpeed.MISSING },
            listOf(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, -1f).map { DiagnosticsReport.FixSpeed.of(it) })
        val prior = FixObservation(40.0, -74.0, 10f, 1_000L)
        assertEquals(DiagnosticsReport.Displacement.M0_10, ArrivalObserver.displacement(prior, prior.copy(elapsedRealtimeNanos = 2_000L)))
        assertEquals("An invalid current fix measures nothing", null,
            ArrivalObserver.displacement(prior, prior.copy(elapsedRealtimeNanos = 2_000L, accuracyM = 0f)))
        assertEquals(listOf(DiagnosticsReport.Displacement.M0_10, DiagnosticsReport.Displacement.M0_10, DiagnosticsReport.Displacement.M10_20,
            DiagnosticsReport.Displacement.M10_20, DiagnosticsReport.Displacement.M20_35, DiagnosticsReport.Displacement.M20_35,
            DiagnosticsReport.Displacement.M35_75, DiagnosticsReport.Displacement.M35_75, DiagnosticsReport.Displacement.OVER75),
            listOf(0.0, 10.0, 10.01, 20.0, 20.01, 35.0, 35.01, 75.0, 75.01).map { DiagnosticsReport.Displacement.of(it) })
        assertEquals(listOf("none", "c1_2", "c1_2", "c3_5", "c3_5", "c6_15", "c6_15", "over15"),
            listOf(0, 1, 2, 3, 5, 6, 15, 16).map {
                DiagnosticsReport.RegistrationSummary(it, 0, 0, 0, 0, 0).json().getString("ok")
            })
        // Every visit rule has a wire name; a first candidate is named apart from the same visit.
        assertEquals(HoldRule.entries.map { it.name } + listOf("RECHECK_CANDIDATE", "FIRST_CANDIDATE_ARMED"),
            DiagnosticsReport.SameVisitRule.entries.map { it.name }.filterNot {
                it in setOf("STALE_CONFIRMATION", "SPENT_CANDIDATE", "OTHER_CANDIDATE_PENDING") })
    }

    @Test fun `arrival policy 7 accuracy buckets serialize and stored over50 rows still read`() {
        fun enter(accuracy: DiagnosticsReport.FixAccuracy) =
            DiagnosticsReport.Event(DiagnosticsReport.Stage.ENTER, 0, fixAccuracy = accuracy).json(0)
        assertEquals(listOf("m50_75", "m75_150", "over150"),
            listOf(DiagnosticsReport.FixAccuracy.M50_75, DiagnosticsReport.FixAccuracy.M75_150, DiagnosticsReport.FixAccuracy.OVER150)
                .map { enter(it).getString("fixAccuracyBucket") })
        // A row queued by 1.0.37 carries over50; it must still read after the update.
        val cap = DiagnosticsReport.Capabilities(A.ENABLED, A.ENABLED, DiagnosticsReport.LocationPermission.BACKGROUND_PRECISE,
            A.ENABLED, A.ENABLED, A.DISABLED, A.DISABLED, A.ENABLED)
        val attemptId = "00000000-0000-4000-8000-000000000041"
        val stored = DiagnosticsReport.Attempt(attemptId, 0, DiagnosticsReport.Context.BASELINE, 15,
            DiagnosticsReport.VerificationMode.BALANCED, DiagnosticsReport.EntryQuality.COARSE, cap,
            DiagnosticsReport.Outcome.REJECTED_COARSE, DiagnosticsReport.Notification.NOT_ATTEMPTED, false,
            listOf(DiagnosticsReport.Event(DiagnosticsReport.Stage.ENTER, 0, fixAccuracy = DiagnosticsReport.FixAccuracy.M0_25))).json()
        stored.getJSONArray("events").getJSONObject(0).put("fixAccuracyBucket", "over50")
        val attempt = DiagnosticsReport.attemptFromStored(stored, attemptId, 0)
        assertEquals("over50", attempt.events[0].json(0).getString("fixAccuracyBucket"))
    }

    @Test fun `arrival policy 8 speed buckets split walking pace and stored mps0_5_2 rows still read`() {
        val speeds = listOf(0.72f, 1.37f, 0.5f, 1.0f, 2.0f, 2.1f, null)
        assertEquals(listOf(DiagnosticsReport.FixSpeed.MPS0_5_1, DiagnosticsReport.FixSpeed.MPS1_2, DiagnosticsReport.FixSpeed.MPS0_0_5,
            DiagnosticsReport.FixSpeed.MPS0_5_1, DiagnosticsReport.FixSpeed.MPS1_2, DiagnosticsReport.FixSpeed.MPS2_5,
            DiagnosticsReport.FixSpeed.MISSING), speeds.map { DiagnosticsReport.FixSpeed.of(it) })
        assertFalse("mps0_5_2 is read-only", (0..300).any {
            DiagnosticsReport.FixSpeed.of(it / 100f) == DiagnosticsReport.FixSpeed.MPS0_5_2
        })
        // A row queued by 1.0.38 carries mps0_5_2; it must still read after the update.
        val cap = DiagnosticsReport.Capabilities(A.ENABLED, A.ENABLED, DiagnosticsReport.LocationPermission.BACKGROUND_PRECISE,
            A.ENABLED, A.ENABLED, A.DISABLED, A.DISABLED, A.ENABLED)
        val attemptId = "00000000-0000-4000-8000-000000000042"
        val stored = DiagnosticsReport.Attempt(attemptId, 0, DiagnosticsReport.Context.BASELINE, 15,
            DiagnosticsReport.VerificationMode.BALANCED, DiagnosticsReport.EntryQuality.COMPATIBLE, cap,
            DiagnosticsReport.Outcome.REJECTED_MOTION, DiagnosticsReport.Notification.NOT_ATTEMPTED, false,
            listOf(DiagnosticsReport.Event(DiagnosticsReport.Stage.DECISION, 0, fixSpeed = DiagnosticsReport.FixSpeed.MISSING))).json()
        stored.getJSONArray("events").getJSONObject(0).put("fixSpeedBucket", "mps0_5_2")
        val attempt = DiagnosticsReport.attemptFromStored(stored, attemptId, 0)
        assertEquals("mps0_5_2", attempt.events[0].json(0).getString("fixSpeedBucket"))
    }

    @Test fun `fix timing after ENTER buckets follow their boundaries`() {
        val receipt = 100_000_000_000L
        val second = 1_000_000_000L
        assertEquals(listOf(DiagnosticsReport.FixPostEnter.UNKNOWN, DiagnosticsReport.FixPostEnter.UNKNOWN,
            DiagnosticsReport.FixPostEnter.UNKNOWN, DiagnosticsReport.FixPostEnter.PRE_ENTER, DiagnosticsReport.FixPostEnter.PRE_ENTER,
            DiagnosticsReport.FixPostEnter.S0_5, DiagnosticsReport.FixPostEnter.S0_5, DiagnosticsReport.FixPostEnter.S5_15,
            DiagnosticsReport.FixPostEnter.S5_15, DiagnosticsReport.FixPostEnter.S15_60, DiagnosticsReport.FixPostEnter.S15_60,
            DiagnosticsReport.FixPostEnter.OVER60),
            listOf(null, 0L, -1L, receipt - 1, receipt, receipt + 1, receipt + 5 * second, receipt + 5 * second + 1,
                receipt + 15 * second, receipt + 15 * second + 1, receipt + 60 * second, receipt + 60 * second + 1)
                .map { DiagnosticsReport.FixPostEnter.of(it, receipt) })
        assertEquals(DiagnosticsReport.FixPostEnter.UNKNOWN, DiagnosticsReport.FixPostEnter.of(receipt, 0L))
    }

    @Test fun `arrival policy 8 details serialize only when set and stored rows round-trip them`() {
        val cap = DiagnosticsReport.Capabilities(A.ENABLED, A.ENABLED, DiagnosticsReport.LocationPermission.BACKGROUND_PRECISE,
            A.ENABLED, A.ENABLED, A.DISABLED, A.DISABLED, A.ENABLED)
        val attempt = DiagnosticsReport.Attempt("00000000-0000-4000-8000-000000000043", 0, DiagnosticsReport.Context.BASELINE, 15,
            DiagnosticsReport.VerificationMode.BALANCED, DiagnosticsReport.EntryQuality.COARSE, cap,
            DiagnosticsReport.Outcome.APPROXIMATE, DiagnosticsReport.Notification.SUBMITTED, false, listOf(
                DiagnosticsReport.Event(DiagnosticsReport.Stage.ENTER, 0, enterLag = DiagnosticsReport.EnterLag.S0_15,
                    entrySpeed = DiagnosticsReport.FixSpeed.MPS1_2),
                DiagnosticsReport.Event(DiagnosticsReport.Stage.ACQUISITION_RESULT, 23000, DiagnosticsReport.Check.INITIAL,
                    fixPostEnter = DiagnosticsReport.FixPostEnter.S0_5),
                DiagnosticsReport.Event(DiagnosticsReport.Stage.FALLBACK, 61000, DiagnosticsReport.Check.RECHECK,
                    supportSpeed = DiagnosticsReport.FixSpeed.MISSING, supportPostEnter = DiagnosticsReport.FixPostEnter.S0_5),
            ), contextSource = ContextSource.STORED)
        val json = attempt.json()
        assertEquals("stored", json.getString("contextSource"))
        val events = json.getJSONArray("events")
        assertEquals("mps1_2", events.getJSONObject(0).getString("entrySpeedBucket"))
        assertEquals("s0_5", events.getJSONObject(1).getString("fixPostEnterBucket"))
        assertEquals("missing", events.getJSONObject(2).getString("supportSpeedBucket"))
        assertEquals("s0_5", events.getJSONObject(2).getString("supportPostEnterBucket"))
        assertEquals(attempt, DiagnosticsReport.attemptFromStored(json, attempt.attemptId, 0))
        val bare = attempt.copy(contextSource = null, events = listOf(DiagnosticsReport.Event(DiagnosticsReport.Stage.ENTER, 0)))
        assertFalse(bare.json().has("contextSource"))
        assertEquals(setOf("seq", "stage", "elapsedMs"), bare.json().getJSONArray("events").getJSONObject(0).keys().asSequence().toSet())
        assertEquals(bare, DiagnosticsReport.attemptFromStored(bare.json(), bare.attemptId, 0))
    }

    @Test fun `distance and candidate buckets follow their boundaries`() {
        assertEquals(listOf(DiagnosticsReport.NearestStore.M0_15, DiagnosticsReport.NearestStore.M0_15, DiagnosticsReport.NearestStore.M15_25, DiagnosticsReport.NearestStore.M25_35, DiagnosticsReport.NearestStore.M35_60, DiagnosticsReport.NearestStore.M35_60, DiagnosticsReport.NearestStore.OVER60),
            listOf(0.0, 15.0, 15.01, 35.0, 35.01, 60.0, 60.01).map { DiagnosticsReport.NearestStore.of(it) })
        assertEquals(DiagnosticsReport.CandidateCount.ONE, DiagnosticsReport.CandidateCount.of(1))
        assertEquals(DiagnosticsReport.CandidateCount.TWO_TO_FOUR, DiagnosticsReport.CandidateCount.of(2))
        assertEquals(DiagnosticsReport.CandidateCount.TWO_TO_FOUR, DiagnosticsReport.CandidateCount.of(4))
        assertEquals(DiagnosticsReport.CandidateCount.FIVE_TO_EIGHT, DiagnosticsReport.CandidateCount.of(5))
        assertEquals(DiagnosticsReport.CandidateCount.FIVE_TO_EIGHT, DiagnosticsReport.CandidateCount.of(8))
        assertEquals(null, DiagnosticsReport.CandidateCount.of(9))
        assertEquals(null, DiagnosticsReport.CandidateCount.of(0))
    }
}
