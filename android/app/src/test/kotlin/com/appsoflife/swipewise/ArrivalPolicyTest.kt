package com.appsoflife.swipewise

import com.google.android.gms.location.ActivityTransition
import com.google.android.gms.location.DetectedActivity
import org.junit.Assert.assertEquals
import org.junit.Test

class ArrivalPolicyTest {

    private val fence = FenceGeometry(lat = 40.5014, lng = -74.8549, radiusM = 100f)
    private val baseNanos = 1_000_000_000_000L

    private fun fix(
        lat: Double = 40.5014,
        lng: Double = -74.8549,
        acc: Float = 15f,
        elapsedNanos: Long = baseNanos,
        speedMps: Float? = null,
        hasAccuracy: Boolean = true,
    ) = FixObservation(
        lat = lat,
        lng = lng,
        accuracyM = acc,
        elapsedRealtimeNanos = elapsedNanos,
        speedMps = speedMps,
        hasAccuracy = hasAccuracy,
    )

    private fun activity(
        type: Int = DetectedActivity.STILL,
        transition: Int = ActivityTransition.ACTIVITY_TRANSITION_ENTER,
        elapsedNanos: Long = baseNanos,
    ) = ActivityObservation(
        type = type,
        transitionType = transition,
        elapsedRealtimeNanos = elapsedNanos,
    )

    @Test
    fun `exit is reliable only when the whole accuracy circle is outside the fence`() {
        val now = baseNanos
        // ~130 m from the centre, 100 m fence: the accuracy circle must clear the edge.
        assertEquals(true, ArrivalPolicy.reliableExit(fix(lat = 40.50257, acc = 10f), fence, now))
        assertEquals(false, ArrivalPolicy.reliableExit(fix(lat = 40.50257, acc = 45f), fence, now))
        assertEquals(false, ArrivalPolicy.reliableExit(fix(acc = 10f), fence, now))
        assertEquals(false, ArrivalPolicy.reliableExit(fix(lat = 40.50257, acc = 10f), fence, now + 60_000_000_000L))
        assertEquals(false, ArrivalPolicy.reliableExit(null, fence, now))
    }

    @Test
    fun `missing metadata geometry fails closed with NO_META`() {
        val decision = ArrivalPolicy.evaluate(
            currentFix = fix(),
            priorFix = null,
            fence = null,
            activity = null,
            isRecheck = false,
            nowElapsedNanos = baseNanos,
        )
        assertEquals(ArrivalVerdict.REJECT, decision.verdict)
        assertEquals(DwellOutcome.NO_META, decision.outcome)
    }

    @Test
    fun `invalid fix parameters fail closed with INVALID_FIX`() {
        // Missing accuracy
        val noAcc = fix(hasAccuracy = false)
        assertEquals(ArrivalVerdict.REJECT, ArrivalPolicy.evaluate(noAcc, null, fence, null, false, false, baseNanos).verdict)
        assertEquals(DwellOutcome.INVALID_FIX, ArrivalPolicy.evaluate(noAcc, null, fence, null, false, false, baseNanos).outcome)

        // NaN coordinates
        val nanCoord = fix(lat = Double.NaN)
        assertEquals(ArrivalVerdict.REJECT, ArrivalPolicy.evaluate(nanCoord, null, fence, null, false, false, baseNanos).verdict)
        assertEquals(DwellOutcome.INVALID_FIX, ArrivalPolicy.evaluate(nanCoord, null, fence, null, false, false, baseNanos).outcome)

        // Negative accuracy
        val negAcc = fix(acc = -5f)
        assertEquals(ArrivalVerdict.REJECT, ArrivalPolicy.evaluate(negAcc, null, fence, null, false, false, baseNanos).verdict)

        // Negative speed
        val negSpeed = fix(speedMps = -1.5f)
        assertEquals(ArrivalVerdict.REJECT, ArrivalPolicy.evaluate(negSpeed, null, fence, null, false, false, baseNanos).verdict)

        // Zero or negative elapsed nanos
        val zeroElapsed = fix(elapsedNanos = 0L)
        assertEquals(ArrivalVerdict.REJECT, ArrivalPolicy.evaluate(zeroElapsed, null, fence, null, false, false, baseNanos).verdict)
    }

    @Test
    fun `stale fix uses uncertain fence advice instead of stale coordinates`() {
        val staleAgeNanos = 125_000L * 1_000_000L
        val decision = ArrivalPolicy.evaluate(
            currentFix = fix(elapsedNanos = baseNanos - staleAgeNanos),
            priorFix = null,
            fence = fence,
            activity = null,
            isRecheck = false,
            nowElapsedNanos = baseNanos,
        )
        assertEquals(ArrivalVerdict.FALLBACK, decision.verdict)
        assertEquals(DwellOutcome.STALE_FIX, decision.outcome)
    }

    @Test
    fun `in-fence fix older than 15s but within 120s proceeds with normal evaluation`() {
        val ageNanos = 30_000L * 1_000_000L
        val decision = ArrivalPolicy.evaluate(
            currentFix = fix(elapsedNanos = baseNanos - ageNanos),
            priorFix = null,
            fence = fence,
            activity = null,
            isRecheck = false,
            nowElapsedNanos = baseNanos,
        )
        assertEquals(ArrivalVerdict.VERIFIED, decision.verdict)
        assertEquals(DwellOutcome.POSTED, decision.outcome)
    }

    @Test
    fun `out-of-fence fix older than 15s cannot be masked by fallback`() {
        val ageNanos = 20_000L * 1_000_000L
        val outsideLat = 40.5050
        val decision = ArrivalPolicy.evaluate(
            currentFix = fix(lat = outsideLat, elapsedNanos = baseNanos - ageNanos),
            priorFix = null,
            fence = fence,
            activity = null,
            isRecheck = false,
            nowElapsedNanos = baseNanos,
        )
        assertEquals(ArrivalVerdict.REJECT, decision.verdict)
        assertEquals(DwellOutcome.OUTSIDE_FENCE, decision.outcome)
    }

    @Test
    fun `future fix fails closed with STALE_FIX`() {
        val futureNanos = baseNanos + 2_000_000_000L // 2 seconds ahead
        val decision = ArrivalPolicy.evaluate(
            currentFix = fix(elapsedNanos = futureNanos),
            priorFix = null,
            fence = fence,
            activity = null,
            isRecheck = false,
            nowElapsedNanos = baseNanos,
        )
        assertEquals(ArrivalVerdict.REJECT, decision.verdict)
        assertEquals(DwellOutcome.STALE_FIX, decision.outcome)
    }

    @Test
    fun `coarse fix on initial check rechecks once`() {
        val decision = ArrivalPolicy.evaluate(
            currentFix = fix(acc = 55f),
            priorFix = null,
            fence = fence,
            activity = null,
            isRecheck = false,
            nowElapsedNanos = baseNanos,
        )
        assertEquals(ArrivalVerdict.RECHECK, decision.verdict)
        assertEquals(DwellOutcome.COARSE_RECHECK, decision.outcome)
    }

    @Test
    fun `coarse fix on recheck restores uncertain fence advice`() {
        val decision = ArrivalPolicy.evaluate(
            currentFix = fix(acc = 55f),
            priorFix = fix(acc = 60f, elapsedNanos = baseNanos - 60_000_000_000L),
            fence = fence,
            activity = null,
            isRecheck = true,
            nowElapsedNanos = baseNanos,
        )
        assertEquals(ArrivalVerdict.FALLBACK, decision.verdict)
        assertEquals(DwellOutcome.COARSE_RECHECK, decision.outcome)
    }

    @Test
    fun `usable 45m in-fence fix does not require STILL or perfect stability`() {
        // Two 45m accuracy fixes at identical coordinates (ceiling is 50m, but stability needs <= 25m each)
        val prior = fix(lat = 40.5014, lng = -74.8549, acc = 45f, elapsedNanos = baseNanos - 60_000_000_000L)
        val current = fix(lat = 40.5014, lng = -74.8549, acc = 45f, elapsedNanos = baseNanos)

        val decision = ArrivalPolicy.evaluate(
            currentFix = current,
            priorFix = prior,
            fence = fence,
            activity = null,
            isRecheck = true,
            nowElapsedNanos = baseNanos,
        )
        assertEquals(ArrivalVerdict.VERIFIED, decision.verdict)
        assertEquals(DwellOutcome.POSTED, decision.outcome)
    }

    @Test
    fun `precise stationary pair proves independent stability without AR`() {
        // Two sharp fixes (12m and 14m <= 25m) with 5m displacement over 60s
        val prior = fix(lat = 40.50140, lng = -74.85490, acc = 12f, elapsedNanos = baseNanos - 60_000_000_000L)
        val current = fix(lat = 40.50143, lng = -74.85492, acc = 14f, elapsedNanos = baseNanos, speedMps = 0.1f)

        val decision = ArrivalPolicy.evaluate(
            currentFix = current,
            priorFix = prior,
            fence = fence,
            activity = null,
            isRecheck = false,
            nowElapsedNanos = baseNanos,
        )
        assertEquals(ArrivalVerdict.VERIFIED, decision.verdict)
        assertEquals(DwellOutcome.POSTED, decision.outcome)
    }

    @Test
    fun `live dwell does not require a perfect uncertainty-rate pair`() {
        // (0 + 20 + 20)/10 = 4.0 m/s: the old uncertainty-rate rule is gone (1.0.33)
        val prior = fix(lat = 40.50140, lng = -74.85490, acc = 20f, elapsedNanos = baseNanos - 10_000_000_000L)
        val current = fix(lat = 40.50140, lng = -74.85490, acc = 20f, elapsedNanos = baseNanos)

        val decision = ArrivalPolicy.evaluate(
            currentFix = current,
            priorFix = prior,
            fence = fence,
            activity = null,
            isRecheck = true,
            nowElapsedNanos = baseNanos,
        )
        assertEquals(ArrivalVerdict.VERIFIED, decision.verdict)
        assertEquals(DwellOutcome.POSTED, decision.outcome)
    }

    @Test
    fun `invalid fence geometry fails closed with NO_META`() {
        val nanFence = FenceGeometry(lat = Double.NaN, lng = -74.8549, radiusM = 100f)
        assertEquals(ArrivalVerdict.REJECT, ArrivalPolicy.evaluate(fix(), null, nanFence, null, false, false, baseNanos).verdict)
        assertEquals(DwellOutcome.NO_META, ArrivalPolicy.evaluate(fix(), null, nanFence, null, false, false, baseNanos).outcome)

        val negRadius = FenceGeometry(lat = 40.5014, lng = -74.8549, radiusM = -50f)
        assertEquals(ArrivalVerdict.REJECT, ArrivalPolicy.evaluate(fix(), null, negRadius, null, false, false, baseNanos).verdict)
    }

    @Test
    fun `invalid prior fix is ignored for stability proof`() {
        val invalidPrior = fix(acc = -10f, elapsedNanos = baseNanos - 60_000_000_000L)
        val current = fix(acc = 12f, elapsedNanos = baseNanos)

        val decision = ArrivalPolicy.evaluate(
            currentFix = current,
            priorFix = invalidPrior,
            fence = fence,
            activity = null,
            isRecheck = true,
            nowElapsedNanos = baseNanos,
        )
        // The current usable fix and live dwell suffice; invalid prior data is ignored.
        assertEquals(ArrivalVerdict.VERIFIED, decision.verdict)
    }

    @Test
    fun `old baseline does not block a new usable in-fence fix after dwell`() {
        // Prior fix 15 minutes ago (900s > 150s max baseline)
        val prior = fix(lat = 40.50140, lng = -74.85490, acc = 10f, elapsedNanos = baseNanos - 900_000_000_000L)
        val current = fix(lat = 40.50140, lng = -74.85490, acc = 10f, elapsedNanos = baseNanos)

        val decision = ArrivalPolicy.evaluate(
            currentFix = current,
            priorFix = prior,
            fence = fence,
            activity = null,
            isRecheck = true,
            nowElapsedNanos = baseNanos,
        )
        assertEquals(ArrivalVerdict.VERIFIED, decision.verdict)
    }

    @Test
    fun `restored brisk-walk cutoff does not reject 1 point 4 mps on second look`() {
        // Stable coordinates across 60s, but sensor speed is 1.4 m/s (walking pace)
        val prior = fix(lat = 40.50140, lng = -74.85490, acc = 10f, elapsedNanos = baseNanos - 60_000_000_000L)
        val current = fix(lat = 40.50140, lng = -74.85490, acc = 10f, elapsedNanos = baseNanos, speedMps = 1.4f)

        val decision = ArrivalPolicy.evaluate(
            currentFix = current,
            priorFix = prior,
            fence = fence,
            activity = null,
            isRecheck = true,
            nowElapsedNanos = baseNanos,
        )
        assertEquals(ArrivalVerdict.VERIFIED, decision.verdict)
        assertEquals(DwellOutcome.POSTED, decision.outcome)
    }

    @Test
    fun `fix outside fence containment rejects with OUTSIDE_FENCE`() {
        val outsideLat = 40.5045
        val decision = ArrivalPolicy.evaluate(
            currentFix = fix(lat = outsideLat, acc = 15f),
            priorFix = null,
            fence = fence,
            activity = null,
            isRecheck = false,
            nowElapsedNanos = baseNanos,
        )
        assertEquals(ArrivalVerdict.REJECT, decision.verdict)
        assertEquals(DwellOutcome.OUTSIDE_FENCE, decision.outcome)
    }

    @Test
    fun `high speed on fix is moving and rejected on recheck`() {
        val movingFix = fix(speedMps = 2.5f)
        val initial = ArrivalPolicy.evaluate(
            currentFix = movingFix,
            priorFix = null,
            fence = fence,
            activity = null,
            isRecheck = false,
            nowElapsedNanos = baseNanos,
        )
        assertEquals(ArrivalVerdict.RECHECK, initial.verdict)
        assertEquals(DwellOutcome.MOVING_RECHECK, initial.outcome)

        // A recheck at an ordinary store accepts up to SLOW_RECHECK_MPS; faster is rejected.
        val recheck = ArrivalPolicy.evaluate(
            currentFix = fix(speedMps = 3.5f),
            priorFix = fix(elapsedNanos = baseNanos - 60_000_000_000L),
            fence = fence,
            activity = null,
            isRecheck = true,
            nowElapsedNanos = baseNanos,
        )
        assertEquals(ArrivalVerdict.REJECT, recheck.verdict)
        assertEquals(DwellOutcome.MOVING_RECHECK, recheck.outcome)
    }

    @Test
    fun `walking alone does not globally veto sparse arrivals`() {
        val walkingAR = activity(type = DetectedActivity.WALKING, elapsedNanos = baseNanos - 10_000_000_000L)
        val initial = ArrivalPolicy.evaluate(
            currentFix = fix(),
            priorFix = null,
            fence = fence,
            activity = walkingAR,
            isRecheck = false,
            nowElapsedNanos = baseNanos,
        )
        assertEquals(ArrivalVerdict.VERIFIED, initial.verdict)
        assertEquals(DwellOutcome.POSTED, initial.outcome)

        val recheck = ArrivalPolicy.evaluate(
            currentFix = fix(),
            priorFix = fix(elapsedNanos = baseNanos - 60_000_000_000L),
            fence = fence,
            activity = walkingAR,
            isRecheck = true,
            nowElapsedNanos = baseNanos,
        )
        assertEquals(ArrivalVerdict.VERIFIED, recheck.verdict)
        assertEquals(DwellOutcome.POSTED, recheck.outcome)
    }

    @Test
    fun `reused in-fence fix during walking recheck verifies when inside the store`() {
        // Old York Cellars regression (2026-11-08): user walked from car (walking AR 64s old),
        // entered building; indoors GPS locked out so FLP returned the last in-fence fix on recheck.
        // Missing a brand-new satellite lock indoors must not veto an in-fence dwell.
        val walkingAR = activity(type = DetectedActivity.WALKING, elapsedNanos = baseNanos - 64_000_000_000L)
        val cachedTimestamp = baseNanos - 30_000_000_000L
        val prior = fix(elapsedNanos = cachedTimestamp)
        val cachedCurrent = fix(elapsedNanos = cachedTimestamp)

        val recheck = ArrivalPolicy.evaluate(
            currentFix = cachedCurrent,
            priorFix = prior,
            fence = fence,
            activity = walkingAR,
            isRecheck = true,
            nowElapsedNanos = baseNanos,
        )
        assertEquals(ArrivalVerdict.VERIFIED, recheck.verdict)
        assertEquals(DwellOutcome.POSTED, recheck.outcome)
        assertEquals("verified_stop", recheck.reason)
    }

    @Test
    fun `usable five second old fix does not need an independent second sample`() {
        val sameTimestamp = baseNanos - 5_000_000_000L
        val prior = fix(elapsedNanos = sameTimestamp)
        val current = fix(elapsedNanos = sameTimestamp)

        val recheck = ArrivalPolicy.evaluate(
            currentFix = current,
            priorFix = prior,
            fence = fence,
            activity = null,
            isRecheck = true,
            nowElapsedNanos = baseNanos,
        )
        assertEquals(ArrivalVerdict.VERIFIED, recheck.verdict)
        assertEquals(DwellOutcome.POSTED, recheck.outcome)
    }

    @Test
    fun `valid arrival with fresh STILL AR is verified`() {
        val stillAR = activity(type = DetectedActivity.STILL, elapsedNanos = baseNanos - 30_000_000_000L)
        val decision = ArrivalPolicy.evaluate(
            currentFix = fix(acc = 15f),
            priorFix = null,
            fence = fence,
            activity = stillAR,
            isRecheck = false,
            nowElapsedNanos = baseNanos,
        )
        assertEquals(ArrivalVerdict.VERIFIED, decision.verdict)
        assertEquals(DwellOutcome.POSTED, decision.outcome)
    }

    @Test
    fun `stale driving AR does not hold back a slow fix at an ordinary store or next door`() {
        val staleDriveAR = activity(
            type = DetectedActivity.IN_VEHICLE,
            elapsedNanos = baseNanos - 40L * 60L * 1_000_000_000L,
        )
        val prior = fix(lat = 40.50140, lng = -74.85490, acc = 12f, elapsedNanos = baseNanos - 60_000_000_000L)
        val current = fix(lat = 40.50143, lng = -74.85492, acc = 14f, elapsedNanos = baseNanos, speedMps = 0.0f)
        for (nextDoor in listOf(false, true)) {
            assertEquals("nextDoor=$nextDoor", ArrivalVerdict.VERIFIED,
                ArrivalPolicy.evaluate(current, null, fence, staleDriveAR, false, nextDoor, baseNanos).verdict)
            // The first check's speed and position no longer matter on the recheck (2026-12-21).
            for (p in listOf(prior.copy(speedMps = 1.5f), prior.copy(lat = 40.50100, speedMps = 0f))) {
                assertEquals("nextDoor=$nextDoor", ArrivalVerdict.VERIFIED,
                    ArrivalPolicy.evaluate(current, p, fence, staleDriveAR, true, nextDoor, baseNanos).verdict)
            }
        }
    }

    @Test
    fun `stable pair tolerates 20 m at 0 point 67 mps with 25 m fixes and no more`() {
        val prior = fix(acc = 25f, elapsedNanos = baseNanos - 30_000_000_000L)
        fun stable(northM: Double, acc: Float = 25f, priorFix: FixObservation = prior) =
            ArrivalPolicy.independentlyStable(priorFix, fix(lat = 40.5014 + northM / 111_195.0, acc = acc))
        assertEquals(true, stable(19.9))
        assertEquals(false, stable(20.5))
        assertEquals(false, stable(5.0, acc = 26f))
        // 19.9 m over 29.6 s is above 0.67 m/s.
        assertEquals(false, stable(19.9, priorFix = prior.copy(elapsedRealtimeNanos = baseNanos - 29_600_000_000L)))
    }

    @Test
    fun `next-door check verifies arrival even if outside original firing fence`() {
        val stillAR = activity(type = DetectedActivity.STILL, elapsedNanos = baseNanos - 30_000_000_000L)
        val decision = ArrivalPolicy.evaluate(
            currentFix = fix(lat = 40.5030, acc = 15f),
            priorFix = null,
            fence = fence,
            activity = stillAR,
            isRecheck = false,
            isNextDoor = true,
            nowElapsedNanos = baseNanos,
        )
        assertEquals(ArrivalVerdict.VERIFIED, decision.verdict)
        assertEquals(DwellOutcome.POSTED, decision.outcome)
    }

    @Test
    fun `motion recheck is a typed decision field not a reason string`() {
        val moving = ArrivalPolicy.evaluate(fix(speedMps = 3f), null, fence, null, false, false, baseNanos)
        assertEquals(ArrivalVerdict.RECHECK, moving.verdict)
        assertEquals(true, moving.motionRecheck)
        val movingNextDoor = ArrivalPolicy.evaluate(fix(speedMps = 2.5f), null, fence, null, false, true, baseNanos)
        assertEquals(ArrivalVerdict.RECHECK, movingNextDoor.verdict)
        assertEquals(true, movingNextDoor.motionRecheck)
        val coarse = ArrivalPolicy.evaluate(fix(acc = 80f), null, fence, null, false, false, baseNanos)
        assertEquals(ArrivalVerdict.RECHECK, coarse.verdict)
        assertEquals(false, coarse.motionRecheck)
    }

    /**
     * Pins current behaviour (docs/nearby.md "Fix age"); changing it is an owner decision. Next
     * door takes 15 s from 2026-12-21 (owner): its sample must be newer than the one that named it.
     */
    @Test
    fun `fix age rule sparse accepts in fence fixes up to 120 s, dense and next door only 15 s`() {
        fun age(seconds: Long, dense: Boolean = false, nextDoor: Boolean = false, recheck: Boolean = false) =
            ArrivalPolicy.evaluate(fix(elapsedNanos = baseNanos - seconds * 1_000_000_000L), null, fence, null,
                recheck, nextDoor, baseNanos, dense)
        assertEquals(ArrivalVerdict.VERIFIED, age(15).verdict)
        assertEquals(ArrivalVerdict.VERIFIED, age(120).verdict)
        assertEquals(ArrivalVerdict.VERIFIED, age(15, nextDoor = true).verdict)
        assertEquals(ArrivalVerdict.REJECT, age(16, nextDoor = true).verdict)
        assertEquals(ArrivalVerdict.FALLBACK, age(121).verdict)
        assertEquals(ArrivalVerdict.REJECT, age(121, nextDoor = true).verdict)
        assertEquals(ArrivalVerdict.RECHECK, age(16, dense = true).verdict)
        assertEquals(ArrivalVerdict.REJECT, age(16, dense = true, recheck = true).verdict)
    }

    /**
     * With the 15 s sparse wait, a cached fix taken at (or just before) ENTER is at most 15 s
     * old at the first check: fresh by age, but not a sample taken after the user was seen
     * entering. Freshness is the fix's timestamp against ENTER, not its age or the request.
     */
    @Test
    fun `a fix fresh by age that does not postdate ENTER cannot verify a sparse arrival`() {
        val entry = baseNanos - 14_000_000_000L
        fun at(fixNanos: Long, nextDoor: Boolean = false) = ArrivalPolicy.evaluate(fix(elapsedNanos = fixNanos), null,
            fence, null, isRecheck = false, isNextDoor = nextDoor, nowElapsedNanos = baseNanos, entryReceiptNanos = entry)
        assertEquals(ArrivalVerdict.FALLBACK, at(entry).verdict)
        assertEquals(DwellOutcome.STALE_FIX, at(entry).outcome)
        assertEquals(ArrivalVerdict.FALLBACK, at(entry - 1_000_000_000L).verdict)
        assertEquals(ArrivalVerdict.VERIFIED, at(entry + 1L).verdict)
        // Next-door checks run during a visit; ENTER is not their reference.
        assertEquals(ArrivalVerdict.VERIFIED, at(entry, nextDoor = true).verdict)
    }

    @Test
    fun `every motion and verified reason carries its diagnostics rule`() {
        val now = baseNanos
        val s = 1_000_000_000L
        val away = fix(lat = 40.5023, elapsedNanos = now - 20 * s) // ~100 m in 20 s
        val still = fix(elapsedNanos = now - 30 * s)
        fun act(type: Int, agoSeconds: Long) = activity(type = type, elapsedNanos = now - agoSeconds * s)
        fun eval(
            current: FixObservation = fix(),
            prior: FixObservation? = null,
            activity: ActivityObservation? = null,
            recheck: Boolean = false,
            dense: Boolean = false,
            motion: Long = 0L,
            nextDoor: Boolean = false,
            onWheels: Boolean = false,
        ) = ArrivalPolicy.evaluate(current, prior, fence, activity, recheck, nextDoor, now, dense = dense,
            latestMotionNanos = motion, onWheels = onWheels)
        val cases = listOf(
            Triple("stale_moving_fix", eval(current = fix(elapsedNanos = now - 20 * s, speedMps = 5f)), DiagnosticsReport.MotionRejectReason.SPEED),
            // Ordinary stores (policy 12): only the fix's own speed or motion seen after it.
            Triple("moving_recheck", eval(current = fix(speedMps = 3f)), DiagnosticsReport.MotionRejectReason.SPEED),
            Triple("moving_recheck", eval(current = fix(elapsedNanos = now - 5 * s), motion = now - 2 * s),
                DiagnosticsReport.MotionRejectReason.RECENT_MOTION),
            Triple("moving_rejected", eval(current = fix(speedMps = 3.5f), recheck = true), DiagnosticsReport.MotionRejectReason.SPEED),
            // Sparse next door (2026-12-21): the ordinary rules at walking pace, on a fresh fix.
            Triple("moving_recheck", eval(current = fix(speedMps = 2.5f), nextDoor = true), DiagnosticsReport.MotionRejectReason.SPEED),
            Triple("moving_rejected", eval(current = fix(speedMps = 2.5f), recheck = true, nextDoor = true),
                DiagnosticsReport.MotionRejectReason.SPEED),
            Triple("stale_fix_while_driving", eval(current = fix(elapsedNanos = now - 20 * s),
                onWheels = true, nextDoor = true), DiagnosticsReport.MotionRejectReason.AR_DRIVING),
            Triple("dense_stop_unconfirmed", eval(current = fix(speedMps = 3f), dense = true), DiagnosticsReport.MotionRejectReason.SPEED),
            Triple("dense_stop_unconfirmed", eval(prior = away, dense = true), DiagnosticsReport.MotionRejectReason.DISPLACEMENT),
            Triple("dense_stop_unconfirmed", eval(activity = act(DetectedActivity.IN_VEHICLE, 60), dense = true),
                DiagnosticsReport.MotionRejectReason.AR_DRIVING),
            Triple("dense_stop_unconfirmed", eval(activity = act(DetectedActivity.WALKING, 10), dense = true),
                DiagnosticsReport.MotionRejectReason.AR_WALKING),
            Triple("dense_stop_unconfirmed", eval(dense = true, motion = now - 5 * s), DiagnosticsReport.MotionRejectReason.RECENT_MOTION),
            Triple("dense_stop_unconfirmed", eval(dense = true), DiagnosticsReport.MotionRejectReason.STABILITY_FAILED),
        )
        for ((reason, decision, rule) in cases) {
            assertEquals(reason, reason, decision.reason)
            assertEquals(reason, DwellOutcome.MOVING_RECHECK, decision.outcome)
            assertEquals(reason, rule, decision.motionReject)
            assertEquals(reason, null, decision.stopProof)
        }
        val verified = listOf(
            Triple("verified_dense_stop", eval(activity = act(DetectedActivity.STILL, 5), dense = true), DiagnosticsReport.StopProof.STILL_ONLY),
            Triple("verified_dense_stop", eval(prior = still, dense = true), DiagnosticsReport.StopProof.TWO_SAMPLE),
            Triple("verified_stop", eval(prior = away, recheck = true, motion = now - 60 * s, nextDoor = true),
                DiagnosticsReport.StopProof.SLOW_RECHECK),
            Triple("verified_stop", eval(prior = still, nextDoor = true), DiagnosticsReport.StopProof.TWO_SAMPLE),
            Triple("verified_stop", eval(nextDoor = true), DiagnosticsReport.StopProof.LIVE_DWELL),
            Triple("verified_stop", eval(prior = still), DiagnosticsReport.StopProof.TWO_SAMPLE),
            Triple("verified_stop", eval(current = fix(speedMps = 2.5f), recheck = true), DiagnosticsReport.StopProof.SLOW_RECHECK),
            Triple("verified_stop", eval(), DiagnosticsReport.StopProof.LIVE_DWELL),
        )
        for ((reason, decision, proof) in verified) {
            assertEquals(reason, reason, decision.reason)
            assertEquals(reason, ArrivalVerdict.VERIFIED, decision.verdict)
            assertEquals(reason, proof, decision.stopProof)
            assertEquals(reason, null, decision.motionReject)
        }
        val coarse = eval(current = fix(acc = 60f))
        assertEquals(DwellOutcome.COARSE_RECHECK, coarse.outcome)
        assertEquals(null, coarse.motionReject)
        assertEquals(null, coarse.stopProof)
    }

    @Test
    fun `stale moving fix after ENTER earns one motion recheck, never more`() {
        val now = baseNanos
        val s = 1_000_000_000L
        val entry = now - 30 * s
        fun eval(ageSeconds: Long, recheck: Boolean = false) = ArrivalPolicy.evaluate(
            fix(elapsedNanos = now - ageSeconds * s, speedMps = 4f), null, fence, null, recheck,
            nowElapsedNanos = now, entryReceiptNanos = entry)

        val initial = eval(20)
        assertEquals("stale_moving_fix", initial.reason)
        assertEquals(ArrivalVerdict.RECHECK, initial.verdict)
        assertEquals(true, initial.motionRecheck)
        assertEquals(DiagnosticsReport.MotionRejectReason.SPEED, initial.motionReject)
        // Taken before the ENTER: nothing shows the user arrived.
        assertEquals(ArrivalVerdict.REJECT, eval(40).verdict)
        assertEquals("stale_moving_fix", eval(40).reason)
        // Older than any in-fence fix may be.
        val ancient = ArrivalPolicy.evaluate(fix(elapsedNanos = now - 130 * s, speedMps = 4f), null, fence, null,
            false, nowElapsedNanos = now, entryReceiptNanos = now - 140 * s)
        assertEquals(ArrivalVerdict.REJECT, ancient.verdict)
        assertEquals(false, ancient.motionRecheck)
        // The recheck itself never arms another.
        assertEquals(ArrivalVerdict.REJECT, eval(20, recheck = true).verdict)
        assertEquals(false, eval(20, recheck = true).motionRecheck)
    }

    // --- Dense arrivals (policy 15) ---

    private val s = 1_000_000_000L

    /** A dense look [agoS] after its fix, whose first sample came [intervalS] before that fix. */
    private fun dense(intervalS: Double, agoS: Long = 0, northM: Double = 0.0, speed: Float? = null, priorAcc: Float = 15f,
        acc: Float = 15f, activity: ActivityObservation? = null, motionAgoS: Long? = null, recheck: Boolean = false,
        nextDoor: Boolean = false, mayRecheckAgain: Boolean = !recheck, enterAgoS: Long = 200): ArrivalDecision {
        val sample = baseNanos - agoS * s
        return ArrivalPolicy.evaluate(fix(lat = 40.5014 + northM / 111_195.0, elapsedNanos = sample, speedMps = speed, acc = acc),
            fix(elapsedNanos = sample - (intervalS * s).toLong(), acc = priorAcc), fence, activity, recheck, nextDoor, baseNanos,
            dense = true, latestMotionNanos = motionAgoS?.let { baseNanos - it * s } ?: 0L,
            entryReceiptNanos = baseNanos - enterAgoS * s, mayRecheckAgain = mayRecheckAgain)
    }

    @Test
    fun `a dense arrival's pair is 25 s apart, sharp, near and slow`() {
        assertEquals(ArrivalVerdict.VERIFIED, dense(25.0).verdict)
        assertEquals(DiagnosticsReport.StopProof.TWO_SAMPLE, dense(25.0).stopProof)
        assertEquals("24.9 s", ArrivalVerdict.RECHECK, dense(24.9).verdict)
        assertEquals("20 m", ArrivalVerdict.VERIFIED, dense(35.0, northM = 19.9).verdict)
        assertEquals("over 20 m", ArrivalVerdict.RECHECK, dense(35.0, northM = 20.1).verdict)
        assertEquals("0.7 m/s without a speed", ArrivalVerdict.RECHECK, dense(25.0, northM = 17.5).verdict)
        assertEquals("0.5 m/s", ArrivalVerdict.VERIFIED, dense(25.0, speed = 0.5f).verdict)
        assertEquals("0.6 m/s", ArrivalVerdict.RECHECK, dense(25.0, speed = 0.6f).verdict)
        assertEquals("rough second", ArrivalVerdict.RECHECK, dense(25.0, acc = 25.1f).verdict)
        assertEquals("rough first", ArrivalVerdict.RECHECK, dense(25.0, priorAcc = 25.1f).verdict)
        assertEquals("motion after the first", ArrivalVerdict.RECHECK, dense(25.0, motionAgoS = 20).verdict)
        // Next door keeps its 10 s pair.
        assertEquals(ArrivalVerdict.VERIFIED, dense(10.0, nextDoor = true).verdict)
    }

    @Test
    fun `an older fix verifies a dense arrival only as the second of its pair`() {
        assertEquals(ArrivalVerdict.VERIFIED, dense(25.0, agoS = 120).verdict)
        assertEquals("over 120 s", ArrivalVerdict.RECHECK, dense(25.0, agoS = 121).verdict)
        assertEquals("no pair", ArrivalVerdict.RECHECK, dense(24.0, agoS = 16).verdict)
        assertEquals("reported as stale", DwellOutcome.STALE_FIX, dense(24.0, agoS = 16).outcome)
        assertEquals("STILL alone", ArrivalVerdict.RECHECK, dense(24.0, agoS = 16, activity = activity()).verdict)
        assertEquals("next door", ArrivalVerdict.REJECT, dense(30.0, agoS = 16, nextDoor = true, recheck = true).verdict)
        assertEquals("before the ENTER", ArrivalVerdict.RECHECK, dense(25.0, agoS = 60, enterAgoS = 60).verdict)
        for (type in listOf(DetectedActivity.IN_VEHICLE, DetectedActivity.WALKING)) assertEquals("type=$type", ArrivalVerdict.RECHECK,
            dense(25.0, agoS = 60, activity = activity(type, elapsedNanos = baseNanos - 70 * s)).verdict)
    }

    @Test
    fun `STILL alone proves a dense arrival from 25 s after the ENTER and its fix`() {
        fun still(enterAgoS: Long, entryFixAgoS: Long = enterAgoS, nextDoor: Boolean = false) = ArrivalPolicy.evaluate(
            fix(acc = 40f), null, fence, activity(), false, nextDoor, baseNanos, dense = true,
            entryReceiptNanos = baseNanos - enterAgoS * s, entryFixNanos = baseNanos - entryFixAgoS * s).verdict
        assertEquals(ArrivalVerdict.VERIFIED, still(25))
        assertEquals(ArrivalVerdict.RECHECK, still(24))
        assertEquals("a late ENTER", ArrivalVerdict.RECHECK, still(10, entryFixAgoS = 60))
        assertEquals("next door unchanged", ArrivalVerdict.VERIFIED, still(10, nextDoor = true))
    }

    @Test
    fun `a dense arrival's recheck looks again while it may`() {
        for (agoS in listOf(0L, 16L)) { // unconfirmed, stale
            assertEquals(ArrivalVerdict.RECHECK, dense(10.0, agoS, recheck = true, mayRecheckAgain = true).verdict)
            assertEquals(ArrivalVerdict.REJECT, dense(10.0, agoS, recheck = true, mayRecheckAgain = false).verdict)
        }
    }

    @Test
    fun `a dense pair keeps its first sample until the phone moves`() {
        val first = fix(elapsedNanos = baseNanos)
        fun keeps(first: FixObservation? = this.fix(), northM: Double = 0.0, speed: Float? = null, acc: Float = 15f, motion: Long = 0L) =
            ArrivalPolicy.keepsFirstSample(first, fix(lat = 40.5014 + northM / 111_195.0, elapsedNanos = baseNanos + 10 * s,
                speedMps = speed, acc = acc), motion)
        assertEquals(true, keeps(first, northM = 19.9, speed = 0.5f))
        assertEquals("moved", false, keeps(first, northM = 20.1))
        assertEquals("moving", false, keeps(first, speed = 0.6f))
        assertEquals("too rough to compare", true, keeps(first, northM = 60.0, speed = 1.3f, acc = 25.1f))
        assertEquals("rough itself", false, keeps(first.copy(accuracyM = 25.1f)))
        assertEquals("motion since", false, keeps(first, motion = baseNanos))
        assertEquals("none", false, keeps(null))
    }
}
