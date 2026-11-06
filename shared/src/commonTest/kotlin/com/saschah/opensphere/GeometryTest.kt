package com.saschah.opensphere

import com.saschah.opensphere.math.DEG
import com.saschah.opensphere.math.Quaternion
import com.saschah.opensphere.math.Vec3
import com.saschah.opensphere.math.angleBetween
import com.saschah.opensphere.math.cameraForYawPitch
import com.saschah.opensphere.math.dirFromYawPitch
import com.saschah.opensphere.math.opticalAxis
import com.saschah.opensphere.math.portraitRoll
import com.saschah.opensphere.math.worldFromCamera
import com.saschah.opensphere.math.worldFromDevice
import com.saschah.opensphere.math.yawPitchOf
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertTrue

class GeometryTest {
    private fun near(a: Double, b: Double, eps: Double = 1e-9) = assertTrue(abs(a - b) < eps, "$a != $b")

    @Test
    fun yawIsClockwiseFromY() {
        val (yaw, pitch) = yawPitchOf(Vec3.X)
        near(yaw, 90 * DEG)
        near(pitch, 0.0)
        near(dirFromYawPitch(0.0, 90 * DEG).z, 1.0)
    }

    @Test
    fun targetPoseLooksAtTarget() {
        for (yaw in listOf(-170.0, -45.0, 0.0, 36.0, 144.0)) for (pitch in listOf(-90.0, -45.0, 0.0, 45.0, 89.0)) {
            val q = worldFromDevice(cameraForYawPitch(yaw * DEG, pitch * DEG))
            val axis = opticalAxis(q)
            near(angleBetween(axis, dirFromYawPitch(yaw * DEG, pitch * DEG)), 0.0, 1e-7)
            if (abs(pitch) < 80) near(portraitRoll(q), 0.0, 1e-7)
        }
    }

    @Test
    fun uprightPhoneAtHorizonHasDeviceUpAlongZ() {
        val q = worldFromDevice(cameraForYawPitch(0.0, 0.0))
        // Device +Y (top of the phone) points to the zenith, the screen faces the user (-Y).
        near(angleBetween(q.rotate(Vec3.Y), Vec3.Z), 0.0, 1e-9)
        near(angleBetween(q.rotate(Vec3.Z), Vec3(0.0, -1.0, 0.0)), 0.0, 1e-9)
    }

    @Test
    fun rollIsMeasuredAboutTheOpticalAxis() {
        val r = cameraForYawPitch(20 * DEG, 10 * DEG)
        val c = kotlin.math.cos(4 * DEG)
        val s = kotlin.math.sin(4 * DEG)
        val rolled = r * com.saschah.opensphere.math.Mat3(doubleArrayOf(c, -s, 0.0, s, c, 0.0, 0.0, 0.0, 1.0))
        near(abs(portraitRoll(worldFromDevice(rolled))), 4 * DEG, 1e-7)
    }

    @Test
    fun matrixQuaternionRoundTrip() {
        val q = Quaternion.fromAxisAngle(Vec3(1.0, 2.0, 3.0), 1.1)
        val back = Quaternion.fromMatrix(q.toMatrix())
        near(Quaternion.angle(q, back), 0.0, 1e-6)
        val r = worldFromCamera(q)
        near(Quaternion.angle(worldFromDevice(r), q), 0.0, 1e-6)
    }
}
