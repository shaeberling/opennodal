package com.saschah.opensphere.capture

import com.saschah.opensphere.math.DEG
import com.saschah.opensphere.math.Quaternion
import com.saschah.opensphere.math.Vec3
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.sqrt

/**
 * The IMU's yaw error, measured against the images as the capture goes on.
 *
 * Tilt is kept honest by gravity, but yaw is integrated gyro: whatever bias or
 * scale error the gyro has turns into a yaw error that no other motion sensor
 * can see. Each captured frame that the core registers against an earlier one
 * measures it: raw ≈ Rz(e) · vision. This filters those measurements into
 * e(t) = e + rate · (t − t_last) and takes it out of the live orientation, so
 * the targets stay put on the scene.
 *
 * A Kalman filter on (e, rate) rather than a line fit: with a calibrated gyro
 * the true drift is a small fraction of a degree per second, while one
 * registration can be off by a degree or two. A line through two frames 2 s
 * apart once turned a 2.7° measurement error into a "drift" of 1.2°/s, which
 * moved the targets by 33° within half a minute. Here the rate has a prior of
 * [rateSigmaDegPerS] and only consistent measurements over time move it.
 *
 * Thread-safe: observations come from the frame preparer, corrections from the
 * sensor thread; the state is one immutable value swapped atomically.
 */
class YawDrift(
    /** Prior spread of the drift rate; a calibrated phone gyro is well under this. */
    private val rateSigmaDegPerS: Double = 0.05,
    /** How fast the offset itself may wander (gyro scale error while turning, etc.), deg/√s. */
    private val offsetWalkDegPerSqrtS: Double = 0.25,
    /** How fast the rate may change, deg/s per √s. */
    private val rateWalkDegPerS: Double = 0.005,
    /** Spread of one registration. */
    private val measurementSigmaDeg: Double = 0.8,
    /** The rate is never believed beyond this. */
    private val maxRateDegPerS: Double = 0.5,
) {
    private data class State(
        val tNs: Long,
        val e: Double,
        val rate: Double,
        val pee: Double,
        val per: Double,
        val prr: Double,
        val observations: Int,
    )

    private val lock = SpinLock()

    @kotlin.concurrent.Volatile
    private var state: State? = null

    /** Yaw error of the IMU at [tNs], radians (raw = Rz(e) · true). */
    fun yawError(tNs: Long): Double {
        val s = state ?: return 0.0
        return s.e + s.rate * ((tNs - s.tNs) / 1e9)
    }

    /** One standard deviation of [yawError] at [tNs], radians; null before the reference frame. */
    fun sigmaRad(tNs: Long): Double? {
        val s = state ?: return null
        return sqrt(predict(s, tNs).pee)
    }

    /** The filtered drift rate in rad/s, once at least two frames have been registered. */
    val rateRadPerS: Double? get() = state?.let { if (it.observations >= 2) it.rate else null }

    val observations: Int get() = state?.observations ?: 0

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
        val z = atan2(m[1, 0] - m[0, 1], m[0, 0] + m[1, 1])
        val s = state
        if (s == null) {
            // The reference: e is what it is, exactly; the rate is unknown within its prior.
            val sr = rateSigmaDegPerS * DEG
            state = State(tNs, z, 0.0, 0.0, 0.0, sr * sr, 1)
            return@withLock
        }
        val p = predict(s, tNs)
        // Unwrap the measurement against the prediction.
        val nu = wrapPi(z - p.e)
        val r = measurementSigmaDeg * DEG
        val sInn = p.pee + r * r
        val ke = p.pee / sInn
        val kr = p.per / sInn
        val maxRate = maxRateDegPerS * DEG
        state = State(
            tNs = p.tNs,
            e = p.e + ke * nu,
            rate = (p.rate + kr * nu).coerceIn(-maxRate, maxRate),
            pee = (1 - ke) * p.pee,
            per = (1 - ke) * p.per,
            prr = p.prr - kr * p.per,
            observations = p.observations + 1,
        )
    }

    fun reset() = lock.withLock { state = null }

    private fun predict(s: State, tNs: Long): State {
        val dt = (tNs - s.tNs) / 1e9
        if (dt <= 0) return s
        val qe = offsetWalkDegPerSqrtS * DEG
        val qr = rateWalkDegPerS * DEG
        // x' = F x with F = [[1, dt], [0, 1]]; P' = F P Fᵀ + Q.
        val pee = s.pee + 2 * dt * s.per + dt * dt * s.prr + qe * qe * dt
        val per = s.per + dt * s.prr
        val prr = s.prr + qr * qr * dt
        return State(tNs, s.e + s.rate * dt, s.rate, pee, per, prr, s.observations)
    }

    private fun wrapPi(a: Double): Double {
        var x = a
        while (x > PI) x -= 2 * PI
        while (x < -PI) x += 2 * PI
        return x
    }
}
