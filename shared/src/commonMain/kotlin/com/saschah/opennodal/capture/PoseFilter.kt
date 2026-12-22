package com.saschah.opennodal.capture

import com.saschah.opennodal.math.DEG
import com.saschah.opennodal.math.Mat3
import com.saschah.opennodal.math.Quaternion
import com.saschah.opennodal.math.Vec3
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * The phone's orientation from the calibrated gyroscope and the accelerometer:
 * an error-state Kalman filter over tilt, gyro bias and velocity.
 *
 * Why not the platform's fused "game" rotation vector: on Android that is
 * AOSP's software fusion, and measured on a Pixel it is unusable for this. It
 * integrates the *uncalibrated* gyro, so its yaw drifts at the raw bias
 * (0.06-0.13 deg/s there), and whenever any app has the magnetometer on, its
 * yaw slides towards magnetic north for seconds after it starts (46 deg on a
 * phone lying still).
 *
 * Why velocity is in the state: an accelerometer measures gravity plus the
 * hand. A filter that levels itself on the accelerometer directly (as this
 * app's used to) takes a sideways push for a tilt, and a push of 1 m/s² changes
 * the reading's length by only 0.05, so a check on the length does not catch it.
 * What does tell them apart is that a hand-held phone goes nowhere: a real push
 * is soon taken back, so the velocity it adds up to stays small, while a wrong
 * tilt leaks gravity into the horizontal and its velocity runs away. So the
 * accelerometer is integrated, and the "measurement" is that the velocity is
 * near zero. On motion simulated from four recorded captures this cut the tilt
 * error from 0.74 to 0.16 deg rms, and the worst moment from 7.0 to 0.8 deg.
 *
 * Gravity says nothing about yaw, so no measurement ever turns it: it is the
 * integrated gyro (less the estimated bias) and [YawDrift] corrects it from the
 * images. world_from_device, world Z up; the yaw origin is where the camera
 * pointed when the filter started.
 *
 * Not thread-safe: feed it from one thread (the sensor thread).
 */
class PoseFilter(private val initSamples: Int = 5) {
    /** The current orientation, once the accelerometer has given the first tilt. */
    var q: Quaternion? = null
        private set
    var lastGyroNs: Long = 0L
        private set
    /** Estimated gyro bias, rad/s, device axes. */
    var bias = Vec3.ZERO
        private set

    private var v = Vec3.ZERO
    private var start = Vec3.ZERO
    private var accCount = 0
    /** Gyro time, and rate² · time, integrated since the last accelerometer sample. */
    private var dtSum = 0.0
    private var rateSqSum = 0.0

    // Covariance of [rotation error (world), gyro bias (device), velocity (world)].
    // The error is a rotation: true = exp(error) · q. Its z (yaw) is not
    // observable and is kept out: row and column 2 stay zero.
    private val p = DoubleArray(N * N)
    private val f = DoubleArray(N * N)
    private val tmp = DoubleArray(N * N)
    private val gain = DoubleArray(N * 3)

    fun reset() {
        q = null
        lastGyroNs = 0L
        bias = Vec3.ZERO
        v = Vec3.ZERO
        start = Vec3.ZERO
        accCount = 0
        dtSum = 0.0
        rateSqSum = 0.0
    }

    /**
     * A calibrated gyro sample (rad/s, device axes). Returns the new
     * orientation, or null until the filter has started.
     */
    fun onGyro(tNs: Long, wx: Double, wy: Double, wz: Double): Quaternion? {
        val cur = q
        val last = lastGyroNs
        if (cur != null && last != 0L && tNs <= last) return cur
        lastGyroNs = tNs
        if (cur == null) return null
        val dtNs = tNs - last
        if (last == 0L || dtNs > MAX_GAP_NS) return cur
        val dt = dtNs / 1e9
        val w = Vec3(wx, wy, wz) - bias
        val rate = w.norm
        dtSum += dt
        rateSqSum += rate * rate * dt
        if (rate * dt < 1e-12) return cur
        return (cur * Quaternion.fromAxisAngle(w, rate * dt)).normalized().also { q = it }
    }

    /** An accelerometer sample (m/s², device axes; reads +g along "up" when still). */
    fun onAccel(x: Double, y: Double, z: Double) {
        val a = Vec3(x, y, z)
        val cur = q
        if (cur == null) {
            begin(a)
            return
        }
        val dt = dtSum
        val turn = rateSqSum
        dtSum = 0.0
        rateSqSum = 0.0
        if (dt <= 0.0) return

        // Predict: the velocity gains whatever is not gravity.
        v += (cur.rotate(a) - Vec3(0.0, 0.0, GRAVITY)) * dt
        predictCovariance(cur.toMatrix(), dt, turn)

        // Update: the velocity is near zero. The hand's velocity stays the same
        // for a while, so samples closer than VELOCITY_TIME_S are not independent.
        val r = VELOCITY_SIGMA * VELOCITY_SIGMA * maxOf(VELOCITY_TIME_S / dt, 1.0)
        updateGain(r)
        val inn = doubleArrayOf(-v.x, -v.y, -v.z)
        fun dx(i: Int) = gain[i * 3] * inn[0] + gain[i * 3 + 1] * inn[1] + gain[i * 3 + 2] * inn[2]
        val tilt = Vec3(dx(0), dx(1), 0.0)
        if (tilt.norm > 1e-12) q = (Quaternion.fromAxisAngle(tilt, tilt.norm) * cur).normalized()
        bias += Vec3(dx(3), dx(4), dx(5))
        v += Vec3(dx(6), dx(7), dx(8))
        updateCovariance()
    }

    /** Starts from the mean of the first few samples, held reasonably still. */
    private fun begin(a: Vec3) {
        val n = a.norm
        if (abs(n - GRAVITY) > 1.5) {
            accCount = 0
            start = Vec3.ZERO
            return
        }
        start += a * (1.0 / n)
        if (++accCount < initSamples) return
        q = initial(start.normalized())
        p.fill(0.0)
        for (i in 0 until 2) p[i * N + i] = sq(INITIAL_TILT_SIGMA)
        for (i in 3 until 6) p[i * N + i] = sq(BIAS_SIGMA)
        for (i in 6 until 9) p[i * N + i] = sq(INITIAL_VELOCITY_SIGMA)
    }

    /** P = F P Fᵀ + Q, [turn] being the integral of rate² since the last call. */
    private fun predictCovariance(r: Mat3, dt: Double, turn: Double) {
        f.fill(0.0)
        for (i in 0 until N) f[i * N + i] = 1.0
        // A bias error turns the estimate; a tilt error leaks gravity into the
        // velocity: true acceleration = estimated + error x g.
        for (i in 0 until 3) for (j in 0 until 3) f[i * N + 3 + j] = -r[i, j] * dt
        f[6 * N + 1] = GRAVITY * dt
        f[7 * N + 0] = -GRAVITY * dt
        for (i in 0 until N) for (j in 0 until N) {
            var s = 0.0
            for (k in 0 until N) s += f[i * N + k] * p[k * N + j]
            tmp[i * N + j] = s
        }
        for (i in 0 until N) for (j in 0 until N) {
            var s = 0.0
            for (k in 0 until N) s += tmp[i * N + k] * f[j * N + k]
            p[i * N + j] = s
        }
        val qTilt = sq(GYRO_NOISE) * dt + sq(GYRO_TURN_NOISE) * turn
        for (i in 0 until 2) p[i * N + i] += qTilt
        for (i in 3 until 6) p[i * N + i] += sq(BIAS_WALK) * dt
        for (i in 6 until 9) p[i * N + i] += sq(ACCEL_NOISE) * dt
        for (i in 0 until N) {
            p[2 * N + i] = 0.0
            p[i * N + 2] = 0.0
        }
    }

    /** K = P Hᵀ (H P Hᵀ + r I)⁻¹, H picking the velocity. */
    private fun updateGain(r: Double) {
        fun s(i: Int, j: Int) = p[(6 + i) * N + 6 + j] + if (i == j) r else 0.0
        val c00 = s(1, 1) * s(2, 2) - s(1, 2) * s(2, 1)
        val c01 = s(1, 2) * s(2, 0) - s(1, 0) * s(2, 2)
        val c02 = s(1, 0) * s(2, 1) - s(1, 1) * s(2, 0)
        val det = s(0, 0) * c00 + s(0, 1) * c01 + s(0, 2) * c02
        val inv = doubleArrayOf(
            c00, s(0, 2) * s(2, 1) - s(0, 1) * s(2, 2), s(0, 1) * s(1, 2) - s(0, 2) * s(1, 1),
            c01, s(0, 0) * s(2, 2) - s(0, 2) * s(2, 0), s(0, 2) * s(1, 0) - s(0, 0) * s(1, 2),
            c02, s(0, 1) * s(2, 0) - s(0, 0) * s(2, 1), s(0, 0) * s(1, 1) - s(0, 1) * s(1, 0),
        )
        for (i in 0 until N) for (j in 0 until 3) {
            var k = 0.0
            for (m in 0 until 3) k += p[i * N + 6 + m] * inv[m * 3 + j]
            gain[i * 3 + j] = k / det
        }
    }

    /** P = (I - K H) P, kept symmetric. */
    private fun updateCovariance() {
        for (i in 0 until N) for (j in 0 until N) {
            var s = p[i * N + j]
            for (m in 0 until 3) s -= gain[i * 3 + m] * p[(6 + m) * N + j]
            tmp[i * N + j] = s
        }
        for (i in 0 until N) for (j in 0 until N) p[i * N + j] = (tmp[i * N + j] + tmp[j * N + i]) / 2
    }

    companion object {
        const val GRAVITY = 9.80665
        const val MAX_GAP_NS = 50_000_000L

        private const val N = 9
        /** rad/√s: gyro white noise, with margin. */
        private const val GYRO_NOISE = 2e-4
        /** 1/√s: what turning adds (scale and axis calibration), as a random walk of this times the rate. */
        private const val GYRO_TURN_NOISE = 0.001
        /** rad/s: what the platform's calibration leaves of the bias, and how it wanders (per √s). */
        private const val BIAS_SIGMA = 0.02 * DEG
        private const val BIAS_WALK = 2e-6
        /** m/s per √s. */
        private const val ACCEL_NOISE = 0.015
        /** How fast a phone being aimed moves (m/s), and for how long it keeps going one way (s). */
        private const val VELOCITY_SIGMA = 0.25
        private const val VELOCITY_TIME_S = 0.5
        private const val INITIAL_TILT_SIGMA = 2 * DEG
        private const val INITIAL_VELOCITY_SIGMA = 0.2

        private fun sq(x: Double) = x * x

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
