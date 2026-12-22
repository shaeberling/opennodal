package com.saschah.opennodal.capture

import com.saschah.opennodal.math.Mat3
import com.saschah.opennodal.math.Vec3
import com.saschah.opennodal.math.worldFromCamera
import kotlin.math.hypot

/**
 * How far the scene moved across a photo while it was exposed, in its own
 * pixels, from the orientations recorded meanwhile: the widest spread, over the
 * exposure, of where the centre of the picture and a point halfway to its side
 * looked. Null when the orientations do not cover the exposure.
 *
 * Only turning counts. Moving the phone sideways blurs near things too, but no
 * sensor measures that well enough, and at a few millimetres it is far less.
 */
fun motionBlurPx(orientations: OrientationBuffer, midNs: Long, exposureS: Double, focalPx: Double, widthPx: Int): Double? {
    if (exposureS <= 0 || focalPx <= 0) return null
    val halfNs = exposureS * 1e9 / 2
    val rs: List<Mat3> = (0..STEPS).map { i ->
        val t = midNs + (halfNs * (2.0 * i / STEPS - 1)).toLong()
        worldFromCamera(orientations.at(t, maxExtrapolationNs = 6_000_000L) ?: return null)
    }
    val mid = rs[STEPS / 2]
    // The middle catches turning up, down and sideways; the point beside it, turning about the lens.
    return listOf(0.0, widthPx / 4.0).maxOf { x ->
        val dir = mid * Vec3(x / focalPx, 0.0, 1.0)
        val seen = rs.map { r -> (r.transposed() * dir).let { focalPx * it.x / it.z to focalPx * it.y / it.z } }
        var widest = 0.0
        for (i in seen.indices) for (j in 0 until i) {
            widest = maxOf(widest, hypot(seen[i].first - seen[j].first, seen[i].second - seen[j].second))
        }
        widest
    }
}

private const val STEPS = 8
