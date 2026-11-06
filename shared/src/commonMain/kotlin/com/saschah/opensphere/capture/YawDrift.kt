package com.saschah.opensphere.capture

import com.saschah.opensphere.math.Quaternion
import com.saschah.opensphere.math.Vec3
import kotlin.math.PI
import kotlin.math.atan2

/**
 * The IMU's yaw drift, measured against the images as the capture goes on.
 *
 * A phone's fused orientation (GAME_ROTATION_VECTOR, CoreMotion) keeps tilt
 * honest with the accelerometer, but its yaw is integrated gyro: an
 * uncalibrated gyro bias turns into a steady yaw drift, degrees per second on a
 * bad day, which no other motion sensor can see. Each captured frame that the
 * core registers against an earlier one tells us the drift at that moment:
 * raw ≈ Rz(e) · vision. This keeps e(t) ≈ e0 + rate · (t − tRef), fitted to the
 * recent observations, and takes it out of the live orientation, so the targets
 * stay put on the scene and "holding still" means still.
 *
 * Thread-safe: observations come from the frame preparer, corrections from the
 * sensor thread; the fitted model is one immutable value swapped atomically.
 */
class YawDrift(private val window: Int = 6, private val maxRateRadPerS: Double = 0.35) {
    private data class Model(val tRefNs: Long, val e0: Double, val rate: Double, val observations: Int)
    private data class Obs(val tNs: Long, val e: Double)

    private val lock = SpinLock()
    private val obs = ArrayList<Obs>()

    // Swapped whole: readers take one reference and use it.
    @kotlin.concurrent.Volatile
    private var model = Model(0L, 0.0, 0.0, 0)

    /** Yaw error of the IMU at [tNs], radians (raw = Rz(e) · true). */
    fun yawError(tNs: Long): Double {
        val m = model
        return if (m.observations == 0) 0.0 else m.e0 + m.rate * ((tNs - m.tRefNs) / 1e9)
    }

    /** Drift rate in rad/s, once at least two frames have been registered. */
    val rateRadPerS: Double? get() = model.let { if (it.observations >= 2) it.rate else null }

    val observations: Int get() = model.observations

    /** The orientation with the drift taken out. */
    fun correct(tNs: Long, raw: Quaternion): Quaternion =
        (Quaternion.fromAxisAngle(Vec3(0.0, 0.0, 1.0), -yawError(tNs)) * raw).normalized()

    /**
     * A frame captured at [tNs] whose IMU said [raw] and whose images say [vision]
     * (both world_from_device). The very first frame of a capture is its own
     * reference: observe it with vision == raw.
     */
    fun observe(tNs: Long, raw: Quaternion, vision: Quaternion) = lock.withLock {
        val m = (raw * vision.conjugate()).toMatrix()
        var e = atan2(m[1, 0] - m[0, 1], m[0, 0] + m[1, 1])
        // Unwrap against the newest observation so the drift can exceed half a turn.
        obs.maxByOrNull { it.tNs }?.let { last -> e = last.e + wrapPi(e - last.e) }
        obs.add(Obs(tNs, e))
        obs.sortBy { it.tNs }
        while (obs.size > window) obs.removeAt(0)
        model = fit()
    }

    fun reset() = lock.withLock {
        obs.clear()
        model = Model(0L, 0.0, 0.0, 0)
    }

    private fun fit(): Model {
        val n = obs.size
        val last = obs.last()
        if (n == 1) return Model(last.tNs, last.e, 0.0, 1)
        // Least-squares line through the recent observations, anchored at the newest.
        val t0 = last.tNs
        var st = 0.0
        var se = 0.0
        for (o in obs) {
            st += (o.tNs - t0) / 1e9
            se += o.e
        }
        val mt = st / n
        val me = se / n
        var num = 0.0
        var den = 0.0
        for (o in obs) {
            val dt = (o.tNs - t0) / 1e9 - mt
            num += dt * (o.e - me)
            den += dt * dt
        }
        val rate = if (den > 1e-6) (num / den).coerceIn(-maxRateRadPerS, maxRateRadPerS) else 0.0
        // Pass through the newest observation: it is the freshest anchor.
        return Model(t0, last.e, rate, n)
    }

    private fun wrapPi(a: Double): Double {
        var x = a
        while (x > PI) x -= 2 * PI
        while (x < -PI) x += 2 * PI
        return x
    }
}
