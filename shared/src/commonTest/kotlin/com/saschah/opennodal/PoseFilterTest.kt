package com.saschah.opennodal

import com.saschah.opennodal.capture.PoseFilter
import com.saschah.opennodal.math.DEG
import com.saschah.opennodal.math.Quaternion
import com.saschah.opennodal.math.Vec3
import com.saschah.opennodal.math.angleBetween
import com.saschah.opennodal.math.opticalAxis
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PoseFilterTest {
    private val g = PoseFilter.GRAVITY

    /** An upright phone, camera level: the accelerometer reads +g along device +Y. */
    private fun upright(): PoseFilter {
        val f = PoseFilter()
        repeat(5) { f.onAccel(0.0, g, 0.0) }
        f.onGyro(50_000_000L, 0.0, 0.0, 0.0)
        return f
    }

    /**
     * Runs [seconds] of real motion at 200 Hz, accelerometer at 100 Hz: device
     * rate [w] and world acceleration [a] as functions of time. Returns the
     * worst tilt error in degrees and leaves the truth in [truth].
     */
    private var truth = Quaternion.IDENTITY
    private fun run(f: PoseFilter, seconds: Double, bias: Vec3 = Vec3.ZERO, w: (Double) -> Vec3, a: (Double) -> Vec3): Double {
        truth = f.q!!
        var t = f.lastGyroNs
        var worst = 0.0
        val dt = 0.005
        for (i in 1..(seconds / dt).toInt()) {
            val rate = w(i * dt)
            if (rate.norm > 0) truth = (truth * Quaternion.fromAxisAngle(rate, rate.norm * dt)).normalized()
            t += 5_000_000L
            f.onGyro(t, rate.x + bias.x, rate.y + bias.y, rate.z + bias.z)
            if (i % 2 == 0) {
                val s = truth.conjugate().rotate(a(i * dt) + Vec3(0.0, 0.0, g))
                f.onAccel(s.x, s.y, s.z)
            }
            worst = maxOf(worst, angleBetween(f.q!!.conjugate().rotate(Vec3.Z), truth.conjugate().rotate(Vec3.Z)) / DEG)
        }
        return worst
    }

    /** [upright], held still for the few seconds it takes to open the camera. */
    private fun settled() = upright().also { run(it, 3.0, w = { Vec3.ZERO }, a = { Vec3.ZERO }) }

    @Test
    fun startsLevelWithTheCameraAtYawZero() {
        assertNull(PoseFilter().q)
        val q = upright().q
        assertNotNull(q)
        val axis = opticalAxis(q)
        assertTrue(angleBetween(axis, Vec3(0.0, 1.0, 0.0)) < 1e-9, "camera along world +Y: $axis")
    }

    @Test
    fun turningAboutTheVerticalChangesOnlyTheHeading() {
        val f = upright()
        // 3 s at 30 deg/s to the left (counter-clockwise about up = device +Y).
        run(f, 3.0, w = { Vec3(0.0, 30 * DEG, 0.0) }, a = { Vec3.ZERO })
        val axis = opticalAxis(f.q!!)
        assertTrue(angleBetween(axis, Vec3(-1.0, 0.0, 0.0)) < 0.05 * DEG, "camera along world -X: $axis")
    }

    @Test
    fun gravityLevelsATiltedEstimateWithoutTurningIt() {
        val f = upright()
        // The phone is really pitched 10 deg up (rotated about device +X), which
        // the estimate does not know: the accelerometer says so.
        val p = 10 * DEG
        var t = f.lastGyroNs
        repeat(1500) { // 15 s at 100 Hz
            t += 10_000_000L
            f.onGyro(t, 0.0, 0.0, 0.0)
            f.onAccel(0.0, g * cos(p), -g * sin(p))
        }
        val axis = opticalAxis(f.q!!)
        // The camera now points 10 deg up, still towards yaw 0.
        assertEquals(0.0, axis.x, 1e-3)
        assertEquals(sin(p), axis.z, 3e-3)
    }

    /** The one the old filter failed: pushes too gentle to change the reading's length much. */
    @Test
    fun swingingThePhoneIsNotMistakenForTilt() {
        val f = settled()
        // To and fro once a second at up to 2 m/s² (1.3 deg off with the old filter).
        val worst = run(f, 10.0, w = { Vec3.ZERO }, a = { s -> Vec3(2 * cos(2 * PI * s), 0.0, 0.0) })
        assertTrue(worst < 0.3, "worst tilt error $worst deg")
    }

    @Test
    fun panningAtArmsLengthStaysLevel() {
        val f = settled()
        // Swung 120 deg each way in 1.5 s about the body, the phone 0.5 m out: turn, tangential
        // and centripetal acceleration together (9.3 deg off with the old filter).
        val amp = 60 * DEG
        val om = 2 * PI / 3
        val worst = run(
            f, 12.0,
            w = { s -> Vec3(0.0, amp * om * sin(om * s), 0.0) },
            a = { s ->
                val yaw = amp * (1 - cos(om * s))
                val rate = amp * om * sin(om * s)
                val acc = amp * om * om * cos(om * s)
                // Out along the camera: (-sin yaw, cos yaw).
                Vec3(0.5 * (-acc * cos(yaw) + rate * rate * sin(yaw)), 0.5 * (-acc * sin(yaw) - rate * rate * cos(yaw)), 0.0)
            },
        )
        assertTrue(worst < 1.2, "worst tilt error $worst deg")
        assertTrue(Quaternion.angle(f.q!!, truth) < 1.2 * DEG, "yaw kept: ${Quaternion.angle(f.q!!, truth) / DEG} deg")
    }

    /** A step to the side, which is not "going nowhere", may disturb the level a little, not much. */
    @Test
    fun aStepAsideDoesNotTipTheHorizon() {
        val f = settled()
        val worst = run(f, 6.0, w = { Vec3.ZERO }, a = { s ->
            // 0.8 m in 1.2 s, then still (3.9 deg off with the old filter).
            if (s < 1.2) Vec3(0.8 * 2 * PI / 1.44 * sin(2 * PI * s / 1.2), 0.0, 0.0) else Vec3.ZERO
        })
        assertTrue(worst < 1.3, "worst tilt error $worst deg")
    }

    @Test
    fun aGyroBiasIsLearned() {
        val f = upright()
        val b = 0.04 * DEG
        run(f, 90.0, bias = Vec3(b, 0.0, 0.0), w = { Vec3.ZERO }, a = { Vec3.ZERO })
        assertEquals(b, f.bias.x, 0.01 * DEG)
        assertTrue(Quaternion.angle(f.q!!, truth) < 0.1 * DEG)
    }

    @Test
    fun aGapOrAnOldSampleIsSkipped() {
        val f = upright()
        val before = f.q!!
        f.onGyro(f.lastGyroNs + 1_000_000_000L, 1.0, 0.0, 0.0)
        val t = f.lastGyroNs
        f.onGyro(t - 5_000_000L, 1.0, 0.0, 0.0)
        assertEquals(t, f.lastGyroNs)
        assertTrue(Quaternion.angle(f.q!!, before) < 1e-9)
    }
}
