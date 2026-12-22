package com.saschah.opennodal

import com.saschah.opennodal.capture.OrientationBuffer
import com.saschah.opennodal.capture.OrientationSample
import com.saschah.opennodal.capture.motionBlurPx
import com.saschah.opennodal.math.DEG
import com.saschah.opennodal.math.Quaternion
import com.saschah.opennodal.math.Vec3
import com.saschah.opennodal.math.cameraForYawPitch
import com.saschah.opennodal.math.worldFromDevice
import kotlin.math.PI
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class MotionBlurTest {
    private val f = 2885.0
    private val w = 2268
    private val upright = worldFromDevice(cameraForYawPitch(0.3, 0.1))
    private val mid = 500_000_000L

    /** 1 s at 200 Hz, turned about a device axis by [angle] of the time in seconds. */
    private fun turning(axis: Vec3, angle: (Double) -> Double) = OrientationBuffer().also { b ->
        for (i in 0..200) b.add(OrientationSample(i * 5_000_000L, upright * Quaternion.fromAxisAngle(axis, angle(i * 0.005))))
    }

    @Test
    fun aSteadyTurnBlursByRateTimesExposure() {
        // 3 deg/s for 1/60 s.
        val px = assertNotNull(motionBlurPx(turning(Vec3.Y) { 3 * DEG * it }, mid, 1 / 60.0, f, w))
        assertEquals(3 * DEG / 60 * f, px, 0.12)
    }

    @Test
    fun stillIsSharp() {
        assertEquals(0.0, assertNotNull(motionBlurPx(turning(Vec3.Y) { 0.0 }, mid, 1 / 30.0, f, w)), 1e-6)
    }

    @Test
    fun turningAboutTheLensBlursTheSides() {
        val px = assertNotNull(motionBlurPx(turning(Vec3.Z) { 10 * DEG * it }, mid, 1 / 60.0, f, w))
        assertEquals(10 * DEG / 60 * w / 4, px, 0.05)
    }

    @Test
    fun aShakeThatComesBackIsNotMissed() {
        // Out and back within the exposure: start and end agree, the middle does not.
        val px = assertNotNull(motionBlurPx(turning(Vec3.X) { 0.1 * DEG * sin(2 * PI * 10 * (it - 0.5) + PI / 2) }, mid, 0.1, f, w))
        assertEquals(0.2 * DEG * f, px, 0.6)
    }

    @Test
    fun unknownWithoutOrientations() {
        assertNull(motionBlurPx(OrientationBuffer(), mid, 1 / 60.0, f, w))
        assertNull(motionBlurPx(turning(Vec3.Y) { 0.0 }, 2_000_000_000L, 1 / 60.0, f, w))
    }
}
