package com.saschah.opensphere.capture

import com.saschah.opensphere.math.Mat3
import com.saschah.opensphere.math.Quaternion
import com.saschah.opensphere.math.Vec3
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.sqrt

/**
 * Orientation from the calibrated gyroscope and the accelerometer, nothing else.
 *
 * Why not the platform's fused "game" rotation vector: on Android that is
 * AOSP's software fusion, and measured on a Pixel it is unusable for this.
 * It integrates the *uncalibrated* gyro and, without a magnetometer, never
 * estimates its bias, so its yaw drifts at the raw bias (0.06-0.13 deg/s
 * there). Whenever any app has the magnetometer on, real compass readings
 * leak into it (handleMag has no mode check), so its yaw slides towards
 * magnetic north for seconds after it starts (46 deg on a phone lying still)
 * and wanders near metal. The calibrated gyro, bias removed by the sensor HAL,
 * turned 0.01 deg in 111 s on the same still phone.
 *
 * Yaw here is integrated gyro and nothing else. The accelerometer only keeps
 * the horizon level, through a slow rotation about a horizontal axis, applied
 * while the phone is close to unaccelerated. world_from_device, world Z up;
 * the yaw origin is where the camera pointed when the fusion started.
 *
 * Not thread-safe: feed it from one thread (the sensor thread).
 */
class GyroFusion(
    private val tiltTimeConstantS: Double = 1.5,
    private val initSamples: Int = 5,
) {
    /** The current orientation, once the accelerometer has given the first tilt. */
    var q: Quaternion? = null
        private set
    var lastGyroNs: Long = 0L
        private set
    /** Angular rate of the last gyro sample, rad/s. */
    var rateRadPerS: Double = 0.0
        private set

    private var lastAccelNs = 0L
    private var ax = 0.0
    private var ay = 0.0
    private var az = 0.0
    private var accCount = 0

    fun reset() {
        q = null
        lastGyroNs = 0L
        lastAccelNs = 0L
        ax = 0.0; ay = 0.0; az = 0.0
        accCount = 0
        rateRadPerS = 0.0
    }

    /**
     * A calibrated gyro sample (rad/s, device axes). Returns the new
     * orientation, or null until the fusion has started.
     */
    fun onGyro(tNs: Long, wx: Double, wy: Double, wz: Double): Quaternion? {
        rateRadPerS = sqrt(wx * wx + wy * wy + wz * wz)
        val cur = q
        val last = lastGyroNs
        lastGyroNs = tNs
        if (cur == null) return null
        val dtNs = tNs - last
        if (last == 0L || dtNs <= 0L || dtNs > MAX_GAP_NS) return cur
        val dt = dtNs / 1e9
        val angle = rateRadPerS * dt
        val next = if (angle < 1e-12) cur else {
            cur * Quaternion.fromAxisAngle(Vec3(wx / rateRadPerS, wy / rateRadPerS, wz / rateRadPerS), angle)
        }
        return next.normalized().also { q = it }
    }

    /** An accelerometer sample (m/s², device axes; reads +g along "up" when still). */
    fun onAccel(tNs: Long, x: Double, y: Double, z: Double) {
        val n = sqrt(x * x + y * y + z * z)
        val lastNs = lastAccelNs
        lastAccelNs = tNs
        if (n < 1.0) return
        val cur = q
        if (cur == null) {
            // Start from the mean of the first few samples, held reasonably still.
            if (abs(n - GRAVITY) > 1.5) {
                accCount = 0; ax = 0.0; ay = 0.0; az = 0.0
                return
            }
            ax += x / n; ay += y / n; az += z / n
            if (++accCount >= initSamples) q = initial(Vec3(ax, ay, az).normalized())
            return
        }
        // Only while nearly unaccelerated and not spinning fast: otherwise the
        // accelerometer measures the hand, not gravity.
        if (abs(n - GRAVITY) > 0.6 || rateRadPerS > 1.0) return
        val dtNs = tNs - lastNs
        if (lastNs == 0L || dtNs <= 0L || dtNs > MAX_GAP_NS) return
        val upWorld = cur.rotate(Vec3(x / n, y / n, z / n))
        // Rotate the estimate about the horizontal axis that takes the measured
        // up onto world +Z: tilt only, yaw untouched.
        val axis = upWorld cross Vec3(0.0, 0.0, 1.0)
        val s = axis.norm
        if (s < 1e-9) return
        val err = asin(s.coerceAtMost(1.0))
        val step = err * (dtNs / 1e9 / tiltTimeConstantS).coerceAtMost(1.0)
        q = (Quaternion.fromAxisAngle(axis * (1.0 / s), step) * cur).normalized()
    }

    companion object {
        const val GRAVITY = 9.80665
        const val MAX_GAP_NS = 50_000_000L

        /**
         * world_from_device for a device whose accelerometer reads [upDevice]
         * (unit, device axes), with yaw 0 where the camera (device -Z) points;
         * device +Y instead when the camera looks straight up or down.
         */
        fun initial(upDevice: Vec3): Quaternion {
            val up = upDevice.normalized()
            var fwd = Vec3(0.0, 0.0, -1.0)
            var h = fwd - up * (fwd dot up)
            if (h.norm < 0.2) {
                fwd = Vec3(0.0, 1.0, 0.0)
                h = fwd - up * (fwd dot up)
            }
            val yW = h.normalized()           // world +Y, in device axes
            val xW = (yW cross up).normalized() // world +X
            // Rows of world_from_device are the world axes in device coordinates.
            val r = Mat3(doubleArrayOf(xW.x, xW.y, xW.z, yW.x, yW.y, yW.z, up.x, up.y, up.z))
            return Quaternion.fromMatrix(r).normalized()
        }
    }
}
