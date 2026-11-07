package com.saschah.opensphere

import com.saschah.opensphere.capture.YawDrift
import com.saschah.opensphere.math.DEG
import com.saschah.opensphere.math.Quaternion
import com.saschah.opensphere.math.Vec3
import com.saschah.opensphere.math.cameraForYawPitch
import com.saschah.opensphere.math.worldFromDevice
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class YawDriftTest {
    private val z = Vec3(0.0, 0.0, 1.0)
    private fun yaw(a: Double) = Quaternion.fromAxisAngle(z, a)

    private fun frame(k: Int) = worldFromDevice(cameraForYawPitch(k * 36.0 * DEG, 0.0))

    /**
     * The Pixel capture of 2026-11-07: no real drift, but the second frame's
     * registration was 2.65 deg off (wrong focal length). A line fit made that
     * 1.2 deg/s and moved the targets 33 deg within 28 s.
     */
    @Test
    fun oneBadRegistrationDoesNotInventADrift() {
        val drift = YawDrift()
        val t0 = 0L
        drift.observe(t0, frame(0), frame(0))
        val t1 = 2_270_000_000L
        val truth = frame(1)
        drift.observe(t1, truth, (yaw(-2.65 * DEG) * truth).normalized())
        val later = 28_000_000_000L
        val e = abs(drift.yawError(later))
        assertTrue(e < 1.5 * DEG, "correction ${e / DEG} deg after 28 s")
        assertTrue(abs(drift.rateRadPerS ?: 0.0) < 0.05 * DEG)
    }

    @Test
    fun followsASlowRealDrift() {
        val drift = YawDrift()
        val rate = 0.1 * DEG // an uncalibrated gyro bias: 6 deg a minute
        var worst = 0.0
        for (k in 0..20) {
            val t = k * 3_000_000_000L
            val truth = frame(k)
            val raw = (yaw(rate * t / 1e9) * truth).normalized()
            // Before observing: how far off is the live correction at this frame?
            if (k > 5) worst = maxOf(worst, Quaternion.angle(drift.correct(t, raw), truth))
            val noise = ((k * 7919) % 11 - 5) / 5.0 * 0.5 * DEG // +-0.5 deg registration noise
            drift.observe(t, raw, if (k == 0) raw else (yaw(noise) * truth).normalized())
        }
        assertTrue(worst < 1.0 * DEG, "worst live error ${worst / DEG} deg")
        assertEquals(rate, drift.rateRadPerS!!, 0.05 * DEG)
    }

    @Test
    fun aSuddenOffsetIsTakenUpWithinTwoFrames() {
        // E.g. a gyro scale error after a big turn: the IMU is suddenly 6 deg off.
        val drift = YawDrift()
        drift.observe(0L, frame(0), frame(0))
        for (k in 1..3) {
            val t = k * 4_000_000_000L
            val truth = frame(k)
            drift.observe(t, (yaw(6 * DEG) * truth).normalized(), truth)
        }
        val e = drift.yawError(12_500_000_000L)
        assertEquals(6 * DEG, e, 1.5 * DEG)
    }

    @Test
    fun uncertaintyGrowsWithTimeSinceTheLastFrame() {
        val drift = YawDrift()
        assertNull(drift.sigmaRad(0L))
        drift.observe(0L, frame(0), frame(0))
        val s1 = drift.sigmaRad(1_000_000_000L)!!
        val s10 = drift.sigmaRad(10_000_000_000L)!!
        assertTrue(s10 > s1 && s1 > 0, "$s1 then $s10")
    }

    @Test
    fun withoutObservationsNothingChanges() {
        val drift = YawDrift()
        val q = worldFromDevice(cameraForYawPitch(0.4, 0.2))
        assertEquals(0.0, Quaternion.angle(drift.correct(5_000_000_000L, q), q), 1e-12)
    }
}
