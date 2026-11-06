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

    @Test
    fun learnsASteadyDriftAndRemovesIt() {
        val drift = YawDrift()
        val rate = 4.0 * DEG // per second
        assertNull(drift.rateRadPerS)
        // Frames every 3 s at different headings; the IMU drifts by rate * t.
        for (k in 0..4) {
            val t = k * 3_000_000_000L
            val truth = worldFromDevice(cameraForYawPitch(k * 36.0 * DEG, 0.0))
            val raw = (yaw(rate * t / 1e9) * truth).normalized()
            val measured = (yaw(((k % 2) - 0.5) * 0.02 * DEG) * truth).normalized() // registration noise
            drift.observe(t, raw, if (k == 0) raw else measured)
        }
        assertEquals(rate, drift.rateRadPerS!!, 0.02 * DEG)
        // Two seconds after the last frame, the corrected orientation is within a fraction of a degree.
        val t = 14_000_000_000L
        val truth = worldFromDevice(cameraForYawPitch(1.0, 0.3))
        val raw = (yaw(rate * t / 1e9) * truth).normalized()
        val err = Quaternion.angle(drift.correct(t, raw), truth)
        assertTrue(err < 0.2 * DEG, "residual ${err / DEG} deg")
    }

    @Test
    fun unwrapsPastHalfATurn() {
        val drift = YawDrift()
        val rate = 30.0 * DEG
        for (k in 0..5) {
            val t = k * 2_000_000_000L
            val truth = worldFromDevice(cameraForYawPitch(0.0, 0.0))
            val raw = (yaw(rate * t / 1e9) * truth).normalized()
            drift.observe(t, raw, truth)
        }
        // 30 deg/s * 10 s = 300 deg of drift, which only unwrapping can follow.
        assertTrue(abs(drift.yawError(10_000_000_000L) - 300 * DEG) < 0.01)
    }

    @Test
    fun withoutObservationsNothingChanges() {
        val drift = YawDrift()
        val q = worldFromDevice(cameraForYawPitch(0.4, 0.2))
        assertEquals(0.0, Quaternion.angle(drift.correct(5_000_000_000L, q), q), 1e-12)
    }
}
