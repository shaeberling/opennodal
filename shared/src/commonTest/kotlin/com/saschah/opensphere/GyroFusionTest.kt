package com.saschah.opensphere

import com.saschah.opensphere.capture.GyroFusion
import com.saschah.opensphere.math.DEG
import com.saschah.opensphere.math.Quaternion
import com.saschah.opensphere.math.Vec3
import com.saschah.opensphere.math.angleBetween
import com.saschah.opensphere.math.opticalAxis
import kotlin.math.cos
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GyroFusionTest {
    private val g = GyroFusion.GRAVITY

    /** An upright phone, camera level: the accelerometer reads +g along device +Y. */
    private fun upright(): GyroFusion {
        val f = GyroFusion()
        var t = 0L
        repeat(5) {
            f.onAccel(t, 0.0, g, 0.0)
            t += 10_000_000L
        }
        f.onGyro(t, 0.0, 0.0, 0.0)
        return f
    }

    @Test
    fun startsLevelWithTheCameraAtYawZero() {
        val f = GyroFusion()
        assertNull(f.q)
        val q = upright().q
        assertNotNull(q)
        val axis = opticalAxis(q)
        assertTrue(angleBetween(axis, Vec3(0.0, 1.0, 0.0)) < 1e-9, "camera along world +Y: $axis")
    }

    @Test
    fun turningAboutTheVerticalChangesOnlyTheHeading() {
        val f = upright()
        var t = f.lastGyroNs
        val rate = 30 * DEG
        // 3 s at 30 deg/s to the left (counter-clockwise about up = device +Y), 200 Hz.
        repeat(600) {
            t += 5_000_000L
            f.onGyro(t, 0.0, rate, 0.0)
            f.onAccel(t, 0.0, g, 0.0)
        }
        val axis = opticalAxis(f.q!!)
        assertTrue(angleBetween(axis, Vec3(-1.0, 0.0, 0.0)) < 0.05 * DEG, "camera along world -X: $axis")
    }

    @Test
    fun gravityLevelsATiltedEstimateWithoutTurningIt() {
        val f = upright()
        // The phone is really pitched 10 deg up (rotated about device +X), which
        // the estimate does not know: the accelerometer says so.
        val p = 10 * DEG
        val ax = 0.0
        val ay = g * cos(p)
        val az = -g * sin(p)
        var t = f.lastGyroNs
        repeat(1000) { // 10 s at 100 Hz
            t += 10_000_000L
            f.onGyro(t, 0.0, 0.0, 0.0)
            f.onAccel(t, ax, ay, az)
        }
        val q = f.q!!
        val upMeasured = q.rotate(Vec3(ax, ay, az).normalized())
        assertTrue(angleBetween(upMeasured, Vec3(0.0, 0.0, 1.0)) < 0.05 * DEG, "level: $upMeasured")
        // The camera now points 10 deg up, still towards yaw 0.
        val axis = opticalAxis(q)
        assertEquals(0.0, axis.x, 1e-3)
        assertEquals(sin(p), axis.z, 1e-3)
    }

    @Test
    fun accelerationIsNotMistakenForTilt() {
        val f = upright()
        val before = f.q!!
        var t = f.lastGyroNs
        repeat(200) {
            t += 10_000_000L
            f.onGyro(t, 0.0, 0.0, 0.0)
            f.onAccel(t, 0.0, g, 5.0) // a shove forwards, not a tilt
        }
        assertTrue(Quaternion.angle(f.q!!, before) < 1e-9)
    }
}
