package com.saschah.opensphere.platform

import com.saschah.opensphere.capture.OrientationSample
import com.saschah.opensphere.math.Quaternion
import com.saschah.opensphere.math.Vec3
import com.saschah.opensphere.math.angleBetween
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.useContents
import platform.CoreMotion.CMAttitudeReferenceFrameXArbitraryCorrectedZVertical
import platform.CoreMotion.CMAttitudeReferenceFrameXMagneticNorthZVertical
import platform.CoreMotion.CMDeviceMotion
import platform.CoreMotion.CMMotionManager
import platform.Foundation.NSOperationQueue
import kotlin.math.PI
import kotlin.math.atan2

/**
 * CoreMotion device motion in .xArbitraryCorrectedZVertical: gyro + accelerometer
 * with no magnetometer correction, Z up, yaw arbitrary — the session's world.
 *
 * Which way CMAttitude's quaternion points (reference->device or the inverse)
 * is checked at run time rather than assumed: whichever candidate maps world
 * down onto the measured gravity vector wins, and the choice is logged.
 *
 * A second manager in .xMagneticNorthZVertical (X = magnetic north, Y = west)
 * only measures where north is, for north_heading_of_y_deg.
 */
@OptIn(ExperimentalForeignApi::class)
class IosOrientationSource : OrientationSource {
    private val motion = CMMotionManager()
    private val compass = CMMotionManager()
    // Serial: both managers deliver here, and the votes, heading list and last
    // attitude below are shared between their callbacks without locks.
    private val queue = NSOperationQueue().apply { maxConcurrentOperationCount = 1 }
    private var votesDirect = 0
    private var votesInverse = 0
    private var decided: Boolean? = null   // true = use q as world_from_device
    private var lastArbitrary: Quaternion? = null
    private val headings = ArrayList<Double>()

    override val available: Boolean get() = motion.deviceMotionAvailable

    override var northHeadingOfYDeg: Double? = null
        private set

    private fun rawQuat(m: CMDeviceMotion): Quaternion =
        m.attitude.quaternion.useContents { Quaternion(w, x, y, z) }.normalized()

    private fun oriented(raw: Quaternion, gravity: Vec3?): Quaternion {
        decided?.let { return if (it) raw else raw.conjugate() }
        if (gravity != null && gravity.norm > 0.5) {
            val down = Vec3(0.0, 0.0, -1.0)
            val eDirect = angleBetween(raw.conjugate().rotate(down), gravity)
            val eInverse = angleBetween(raw.rotate(down), gravity)
            if (eDirect < eInverse) votesDirect++ else votesInverse++
            if (votesDirect + votesInverse >= 30) {
                decided = votesDirect >= votesInverse
                Platform.log("Motion", "CMAttitude quaternion is " + if (decided == true) "world_from_device" else "device_from_world (inverted)" +
                    " ($votesDirect vs $votesInverse)")
            }
            return if (votesDirect >= votesInverse) raw else raw.conjugate()
        }
        return raw
    }

    override fun start(listener: (OrientationSample) -> Unit) {
        if (!motion.deviceMotionAvailable) return
        motion.deviceMotionUpdateInterval = 1.0 / 100.0
        motion.startDeviceMotionUpdatesUsingReferenceFrame(CMAttitudeReferenceFrameXArbitraryCorrectedZVertical, queue) { m, _ ->
            if (m == null) return@startDeviceMotionUpdatesUsingReferenceFrame
            val g = m.gravity.useContents { Vec3(x, y, z) }
            val q = oriented(rawQuat(m), g)
            lastArbitrary = q
            listener(OrientationSample((m.timestamp * 1e9).toLong(), q))
        }
        if ((CMMotionManager.availableAttitudeReferenceFrames() and CMAttitudeReferenceFrameXMagneticNorthZVertical) != 0uL) {
            compass.deviceMotionUpdateInterval = 1.0 / 10.0
            compass.startDeviceMotionUpdatesUsingReferenceFrame(CMAttitudeReferenceFrameXMagneticNorthZVertical, queue) { m, _ ->
                if (m == null) return@startDeviceMotionUpdatesUsingReferenceFrame
                val arb = lastArbitrary ?: return@startDeviceMotionUpdatesUsingReferenceFrame
                val useDirect = decided ?: return@startDeviceMotionUpdatesUsingReferenceFrame
                val raw = rawQuat(m)
                val mag = if (useDirect) raw else raw.conjugate()
                // world_mag_from_world_arb applied to arbitrary +Y; magnetic X = north, Y = west.
                val d = mag.rotate(arb.conjugate().rotate(Vec3.Y))
                var h = atan2(-d.y, d.x) * 180 / PI
                if (h < 0) h += 360.0
                headings.add(h)
                if (headings.size > 20) headings.removeAt(0)
                var s = 0.0
                var c = 0.0
                for (x in headings) {
                    s += kotlin.math.sin(x * PI / 180)
                    c += kotlin.math.cos(x * PI / 180)
                }
                var mean = atan2(s, c) * 180 / PI
                if (mean < 0) mean += 360.0
                northHeadingOfYDeg = mean
            }
        }
    }

    override fun stop() {
        motion.stopDeviceMotionUpdates()
        compass.stopDeviceMotionUpdates()
    }
}
