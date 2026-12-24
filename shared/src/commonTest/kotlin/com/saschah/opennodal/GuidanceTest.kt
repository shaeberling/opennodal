package com.saschah.opennodal

import com.saschah.opennodal.capture.AutoShutter
import com.saschah.opennodal.capture.ShutterRules
import com.saschah.opennodal.capture.GuideTarget
import com.saschah.opennodal.capture.ViewMapping
import com.saschah.opennodal.capture.skippedTargets
import com.saschah.opennodal.core.PlanTarget
import com.saschah.opennodal.math.DEG
import com.saschah.opennodal.math.Intrinsics
import com.saschah.opennodal.math.Mat3
import com.saschah.opennodal.math.Quaternion
import com.saschah.opennodal.math.Vec3
import com.saschah.opennodal.math.cameraForYawPitch
import com.saschah.opennodal.math.dirFromYawPitch
import com.saschah.opennodal.math.portraitRoll
import com.saschah.opennodal.math.worldFromDevice
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GuidanceTest {
    private val k = Intrinsics.fromHfov(1500, 2000, 54.0)
    private fun pose(yawDeg: Double, pitchDeg: Double) = worldFromDevice(cameraForYawPitch(yawDeg * DEG, pitchDeg * DEG))
    private val targets = listOf(
        GuideTarget(0, PlanTarget(0.0, 0.0, 2, 0)),
        GuideTarget(1, PlanTarget(36.0, 0.0, 2, 1)),
        GuideTarget(2, PlanTarget(0.0, 90.0, 0, 0)),
    )

    @Test
    fun targetOnTheAxisProjectsToTheCentre() {
        val map = ViewMapping(1080f, 2340f, k)
        val p = assertNotNull(map.project(pose(36.0, 0.0), targets[1].dir))
        assertTrue(abs(p.first - 540f) < 0.5f && abs(p.second - 1170f) < 0.5f, "$p")
    }

    @Test
    fun targetToTheRightProjectsRightOfCentre() {
        val map = ViewMapping(1500f, 2000f, k)
        val p = assertNotNull(map.project(pose(0.0, 0.0), dirFromYawPitch(10 * DEG, 0.0)))
        assertTrue(p.first > 750f + 100f)
        assertTrue(abs(p.second - 1000f) < 0.5f)
        // Above the horizon is up on screen.
        val up = assertNotNull(map.project(pose(0.0, 0.0), dirFromYawPitch(0.0, 10 * DEG)))
        assertTrue(up.second < 1000f - 100f)
        assertNull(map.project(pose(0.0, 0.0), dirFromYawPitch(180 * DEG, 0.0)))
    }

    @Test
    fun screenDirectionPointsTheWayToTurn() {
        val map = ViewMapping(1500f, 2000f, k)
        val (dx, dy) = map.screenDirection(pose(0.0, 0.0), dirFromYawPitch(120 * DEG, 0.0))
        assertTrue(dx > 0.99f && abs(dy) < 0.01f)
    }

    @Test
    fun theMarksStayOnThePhoneWhenTheScreenTurns() {
        // The same phone, never moved, with its contents drawn turned: the same spot on the glass.
        val (w, h) = 1728f to 2364f
        val dir = dirFromYawPitch(8 * DEG, 15 * DEG)
        val q = pose(0.0, 0.0)
        val upright = assertNotNull(ViewMapping(w, h, k).project(q, dir))
        for (turns in 0..3) {
            val map = if (turns % 2 == 0) ViewMapping(w, h, k, turns) else ViewMapping(h, w, k, turns)
            val (x, y) = assertNotNull(map.project(q, dir))
            // Contents turned clockwise by `turns`: where the glass shows view point (x, y).
            val glass = when (turns) {
                1 -> w - y to x
                2 -> w - x to h - y
                3 -> y to h - x
                else -> x to y
            }
            assertTrue(abs(glass.first - upright.first) < 0.5f && abs(glass.second - upright.second) < 0.5f, "$turns: $glass, not $upright")
            // The photos already placed are drawn with the matrix: it must agree.
            val m = map.viewFromPixels() * Vec3(100.0, 200.0, 1.0)
            val p = map.fromPixel(100.0, 200.0)
            assertTrue(abs(m.x - p.first) < 0.01 && abs(m.y - p.second) < 0.01, "$turns: $m, not $p")
        }
        // A phone turned counter-clockwise (contents clockwise): the zenith is up on the screen again.
        val ccw = worldFromDevice(cameraForYawPitch(0.0, 0.0) * Mat3(doubleArrayOf(0.0, 1.0, 0.0, -1.0, 0.0, 0.0, 0.0, 0.0, 1.0)))
        assertTrue(portraitRoll(ccw) < 0, "counter-clockwise")
        val (dx, dy) = ViewMapping(h, w, k, 1).screenDirection(ccw, Vec3(0.0, 0.0, 1.0))
        assertTrue(abs(dx) < 0.01f && dy < -0.99f, "$dx, $dy")
    }

    @Test
    fun firesAfterATwoSecondCountdown() {
        val s = AutoShutter()
        val q = pose(0.5, 0.3)
        var t = 0L
        var firedAt = -1L
        repeat(250) {
            val g = s.update(t, q, rateRadPerS = 0.5 * DEG, unfilled = targets)
            assertEquals(0, g.nearest?.index)
            if (t == 1_000_000_000L) assertEquals(1.0, g.countdownS!!, 1e-9)
            if (g.fire) {
                assertEquals(-1L, firedAt, "fires once")
                firedAt = t
            }
            t += 10_000_000L
        }
        assertEquals(2_000_000_000L, firedAt)
    }

    @Test
    fun theFirstShotWaitsForTheCameraToBeLocked() {
        val s = AutoShutter()
        s.armed = false
        val target = listOf(GuideTarget(0, PlanTarget(0.0, 0.0, 0, 0)))
        // Long past the countdown, and still not without the lock.
        for (ms in 0..4000 step 10) assertFalse(s.update(ms * 1_000_000L, pose(0.0, 0.0), 0.0, target).fire, "at $ms ms")
        s.armed = true
        assertTrue(s.update(4_010_000_000L, pose(0.0, 0.0), 0.0, target).fire)
    }

    @Test
    fun aSmallWobbleDuringTheCountdownDoesNotRestartIt() {
        val s = AutoShutter()
        // Starts 0.5 deg off, then wanders to 3 deg off (start needs < 2, keeping < 3.5).
        assertFalse(s.update(0L, pose(0.5, 0.0), 0.0, targets).fire)
        assertTrue(s.update(1_000_000_000L, pose(3.0, 0.0), 0.0, targets).onTarget)
        assertTrue(s.update(2_000_000_000L, pose(3.0, 0.0), 0.0, targets).fire)
        // 4 deg off is too far: the countdown stops.
        assertFalse(s.update(3_000_000_000L, pose(0.5, 0.0), 0.0, targets).fire)
        assertNull(s.update(3_500_000_000L, pose(4.0, 0.0), 0.0, targets).countdownS)
    }

    @Test
    fun doesNotFireOffTarget() {
        val s = AutoShutter()
        var t = 0L
        repeat(300) {
            assertFalse(s.update(t, pose(3.0, 0.0), rateRadPerS = 0.0, unfilled = targets).fire)
            t += 10_000_000L
        }
    }

    @Test
    fun aJoltOnTargetDoesNotRestartTheCountdown() {
        val s = AutoShutter()
        val q = pose(0.0, 0.0)
        assertFalse(s.update(0L, q, 0.0, targets).fire)
        assertFalse(s.update(100_000_000L, q, 0.0, targets).fire)
        assertFalse(s.update(110_000_000L, q, 10 * DEG, targets).fire) // a jolt, still on target
        assertFalse(s.update(1_990_000_000L, q, 0.0, targets).fire)
        assertTrue(s.update(2_000_000_000L, q, 0.0, targets).fire)
    }

    @Test
    fun afterTheCountdownItWaitsForAStillMoment() {
        val s = AutoShutter()
        val q = pose(0.0, 0.0)
        assertFalse(s.update(0L, q, 0.0, targets).fire)
        // Countdown over, but shaking at 4 deg/s (3 allowed): no shot yet, and the ring stays full.
        val g = s.update(2_000_000_000L, q, 4 * DEG, targets)
        assertFalse(g.fire)
        assertFalse(g.steady)
        assertEquals(1f, g.holdProgress)
        assertNull(g.countdownS)
        // The first still moment fires.
        assertTrue(s.update(2_050_000_000L, q, 1 * DEG, targets).fire)
    }

    @Test
    fun stayingOnTargetAlwaysEndsInAShot() {
        val s = AutoShutter()
        val q = pose(0.0, 0.0)
        var t = 0L
        var firedAt = -1L
        // A shaky hand: 8 deg/s throughout, more than twice what is asked for.
        while (t < 6_000_000_000L && firedAt < 0) {
            if (s.update(t, q, 8 * DEG, targets).fire) firedAt = t
            t += 10_000_000L
        }
        // The allowance doubles every second past the 2 s countdown: 3 -> 6 -> 12 deg/s.
        assertTrue(firedAt in 3_400_000_000L..3_500_000_000L, "fired at $firedAt")
    }

    @Test
    fun rollMustBePortraitExceptNearThePoles() {
        val s = AutoShutter()
        val rolled = { yaw: Double, pitch: Double, rollDeg: Double ->
            val c = kotlin.math.cos(rollDeg * DEG)
            val sn = kotlin.math.sin(rollDeg * DEG)
            worldFromDevice(cameraForYawPitch(yaw * DEG, pitch * DEG) *
                com.saschah.opennodal.math.Mat3(doubleArrayOf(c, -sn, 0.0, sn, c, 0.0, 0.0, 0.0, 1.0)))
        }
        val g = s.update(0L, rolled(0.0, 0.0, 8.0), 0.0, targets)
        assertFalse(g.rollOk)
        val gz = s.update(0L, rolled(0.0, 90.0, 40.0), 0.0, listOf(targets[2]))
        assertTrue(gz.rollOk)
    }

    @Test
    fun onceLockedAShortExposureFiresQuickly() {
        val rules = ShutterRules()
        val s = AutoShutter(rules)
        // Daylight: 1/550 s at 2900 px, 10 ms readout. Nothing to settle but the hand;
        // the readout's skew (4 px), not the exposure's blur, sets how still.
        s.pace = rules.lockedPace(1 / 550.0, 2900.0, readoutS = 0.010)
        assertEquals(4.0 / (0.010 * 2900.0), s.pace.maxRateRadPerS, 1e-12)
        val q = pose(0.5, 0.3)
        var t = 0L
        var firedAt = -1L
        repeat(100) {
            val g = s.update(t, q, rateRadPerS = 0.5 * DEG, unfilled = targets)
            if (g.fire && firedAt < 0) firedAt = t
            t += 10_000_000L
        }
        assertTrue(firedAt in 100_000_000L..130_000_000L, "fired at $firedAt")
    }

    @Test
    fun aLongExposureWaitsLongerAndStiller() {
        val rules = ShutterRules()
        val short = rules.lockedPace(1 / 500.0, 2900.0)
        val long = rules.lockedPace(1 / 15.0, 2900.0)
        assertTrue(long.holdNs > short.holdNs)
        assertTrue(long.holdNs <= rules.maxLockedHoldNs)
        assertTrue(long.maxRateRadPerS < short.maxRateRadPerS)
        assertTrue(long.maxRateRadPerS >= rules.minRateRadPerS)
        // 1/60 s: 2 px of blur at 2900 px allows about 2.4 deg/s, and holds 0.3 s.
        assertEquals(2.37, rules.lockedPace(1 / 60.0, 2900.0).maxRateRadPerS / DEG, 0.05)
        assertEquals(300.0, rules.lockedPace(1 / 60.0, 2900.0).holdNs / 1e6, 1.0)
        // A fast exposure with an unknown readout: the assumed 20 ms readout sets about 4 deg/s.
        assertEquals(3.95, rules.lockedPace(1 / 2000.0, 2900.0).maxRateRadPerS / DEG, 0.05)
        // Fast exposure and readout: capped.
        assertEquals(rules.maxLockedRateRadPerS, rules.lockedPace(1 / 4000.0, 2900.0, readoutS = 0.002).maxRateRadPerS, 1e-12)
        // Unknown exposure: a middling hold, no shorter than the locked one.
        assertTrue(rules.lockedPace(null, 2900.0).holdNs >= rules.lockedHoldNs)
        // A short simulated hold stays short.
        assertEquals(300_000_000L, ShutterRules(holdNs = 300_000_000L).lockedPace(1 / 30.0, 2900.0).holdNs)
    }

    @Test
    fun aTiltedPhoneDoesNotStartTheCountdown() {
        val s = AutoShutter()
        var t = 0L
        // On target but tilted 10 deg for 3 s: no countdown.
        repeat(300) {
            val g = s.update(t, rolled(0.0, 0.0, 10.0), 0.0, targets)
            assertFalse(g.fire)
            assertNull(g.countdownS)
            assertEquals(0f, g.holdProgress)
            t += 10_000_000L
        }
        // Upright now: the full countdown starts from here.
        val start = t
        var firedAt = -1L
        repeat(300) {
            if (s.update(t, rolled(0.0, 0.0, 0.0), 0.0, targets).fire && firedAt < 0) firedAt = t
            t += 10_000_000L
        }
        assertEquals(start + 2_000_000_000L, firedAt)
    }

    @Test
    fun aSmallTiltDuringTheCountdownDoesNotRestartIt() {
        val s = AutoShutter()
        assertFalse(s.update(0L, rolled(0.0, 0.0, 3.0), 0.0, targets).fire)
        // 6 deg: too much to start, fine to keep.
        assertTrue(s.update(1_000_000_000L, rolled(0.0, 0.0, 6.0), 0.0, targets).rollOk)
        assertTrue(s.update(2_000_000_000L, rolled(0.0, 0.0, 6.0), 0.0, targets).fire)
        // 8 deg stops it.
        assertFalse(s.update(3_000_000_000L, rolled(0.0, 0.0, 0.0), 0.0, targets).fire)
        assertNull(s.update(3_500_000_000L, rolled(0.0, 0.0, 8.0), 0.0, targets).countdownS)
    }

    private val rolled = { yaw: Double, pitch: Double, rollDeg: Double ->
        val c = kotlin.math.cos(rollDeg * DEG)
        val sn = kotlin.math.sin(rollDeg * DEG)
        worldFromDevice(cameraForYawPitch(yaw * DEG, pitch * DEG) *
            com.saschah.opennodal.math.Mat3(doubleArrayOf(c, -sn, 0.0, sn, c, 0.0, 0.0, 0.0, 1.0)))
    }

    @Test
    fun busyBlocksTheShutter() {
        val s = AutoShutter()
        s.busy = true
        var t = 0L
        repeat(300) {
            assertFalse(s.update(t, pose(0.0, 0.0), 0.0, targets).fire)
            t += 10_000_000L
        }
    }

    @Suppress("unused")
    private val unusedVec = Vec3.ZERO
    @Suppress("unused")
    private val unusedQ = Quaternion.IDENTITY

    // Rows of 11 at the horizon and 30 degrees below it, 5 at 60 above and one at the zenith; photos 44 x 56 degrees.
    private val narrow = Intrinsics.fromHfov(1500, 2000, 43.8)
    private val plan = buildList {
        fun row(row: Int, pitch: Double, n: Int) { for (i in 0 until n) add(GuideTarget(size, PlanTarget(wrap(i * 360.0 / n), pitch, row, i))) }
        row(0, 90.0, 1)
        row(1, 60.0, 5)
        row(2, 0.0, 11)
        row(3, -30.0, 11)
    }
    private fun wrap(d: Double) = if (d >= 180) d - 360 else d
    private fun at(row: Int, i: Int) = plan.first { it.plan.row == row && it.plan.indexInRow == i }.index
    private fun skippedAfter(vararg taken: Int): Set<Int> = skippedTargets(
        plan, taken.toSet(), taken.map { t -> plan[t].plan.let { cameraForYawPitch(it.yawDeg * DEG, it.pitchDeg * DEG) } to narrow }, narrow,
    )

    @Test
    fun aTargetBetweenTwoPhotosIsMissed() {
        val horizon = intArrayOf(at(2, 10), at(2, 0), at(2, 1), at(2, 2))
        assertEquals(emptySet(), skippedAfter(*horizon))
        // Below: one on either side of the middle, also across the seam of the yaw.
        assertEquals(setOf(at(3, 0)), skippedAfter(*horizon, at(3, 1), at(3, 10)))
        assertEquals(setOf(at(3, 6)), skippedAfter(at(3, 5), at(3, 7)))
        assertEquals(emptySet(), skippedAfter(*horizon, at(3, 1), at(3, 10), at(3, 0)))
        // Two in a row are still a hole; three are where the user has not been.
        assertEquals(setOf(at(2, 1), at(2, 2)), skippedAfter(at(2, 0), at(2, 3)))
        assertEquals(emptySet(), skippedAfter(at(2, 0), at(2, 4)))
    }

    @Test
    fun theOpenEndsOfASphereAreNotMissed() {
        // Four of the five high ones: the last closes the ring. With three, the rest is just not done.
        assertEquals(setOf(at(1, 4)), skippedAfter(at(1, 0), at(1, 1), at(1, 2), at(1, 3)))
        assertEquals(emptySet(), skippedAfter(at(1, 0), at(1, 1), at(1, 2)))
        val high = IntArray(5) { at(1, it) }
        assertEquals(setOf(at(0, 0)), skippedAfter(*high))
        assertEquals(emptySet(), skippedAfter(*IntArray(11) { at(3, it) }), "the ground is filled in")
    }

    @Test
    fun aHolePhotographedByHandIsNotMissed() {
        val frames = listOf(0.0, 32.7, 65.5).map { cameraForYawPitch(it * DEG, 0.0) to narrow }
        assertEquals(emptySet(), skippedTargets(plan, setOf(at(2, 0), at(2, 2)), frames, narrow))
    }

    @Test
    fun leadsToTheMissedOneFirst() {
        val s = AutoShutter()
        val left = listOf(GuideTarget(0, PlanTarget(0.0, 0.0, 2, 0)), GuideTarget(1, PlanTarget(60.0, 0.0, 2, 2)))
        s.update(0L, pose(45.0, 0.0), 0.0, left, setOf(0)).let { assertEquals(0, it.nearest?.index); assertTrue(it.skipped) }
        assertEquals(1, s.update(1L, pose(45.0, 0.0), 0.0, left).nearest?.index)
        // Held on another target, that one is taken all the same.
        s.update(2L, pose(59.0, 0.0), 0.0, left, setOf(0)).let { assertEquals(1, it.nearest?.index); assertFalse(it.skipped); assertTrue(it.onTarget) }
    }
}
