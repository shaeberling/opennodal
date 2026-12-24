package com.saschah.opennodal.capture

import com.saschah.opennodal.core.StitchCore
import com.saschah.opennodal.math.DEG
import com.saschah.opennodal.math.Quaternion
import com.saschah.opennodal.math.angleBetween
import com.saschah.opennodal.math.opticalAxis
import com.saschah.opennodal.platform.CameraController
import com.saschah.opennodal.platform.GrayFrame
import com.saschah.opennodal.platform.OrientationSource
import com.saschah.opennodal.platform.Platform
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs

/**
 * Checks the focal length a camera reports against its own pictures while the
 * phone turns. Some phones report a wider view than they show; the targets then
 * run ahead of the scene, neighbouring photos hardly overlap, and the images'
 * disagreement with the gyro looks like yaw drift.
 *
 * Each picture is compared with earlier ones a known turn away ([measure]: the
 * factor on the reported focal length, null when a pair cannot tell). One pair
 * can be 10 % off, so it takes [enough] of them, and they have to agree.
 */
class FocalMeter(
    private val enough: Int = 8,
    private val tooMany: Int = 24,
    private val measure: (a: GrayFrame, qa: Quaternion, b: GrayFrame, qb: Quaternion) -> Double?,
) {
    private val kept = ArrayDeque<Pair<GrayFrame, Quaternion>>()
    private val scales = ArrayList<Double>()

    /** The factor on the reported focal length, once enough pairs agree. */
    var scale: Double? = null
        private set
    /** The pairs do not agree: this scene cannot tell. */
    val hopeless: Boolean get() = scale == null && scales.size >= tooMany
    /** How far along, 0 to 1. */
    val progress: Float get() = if (scale != null) 1f else (scales.size.toFloat() / enough).coerceAtMost(0.95f)

    fun offer(frame: GrayFrame, q: Quaternion) {
        if (scale != null) return
        fun turned(from: Quaternion) = angleBetween(opticalAxis(from), opticalAxis(q))
        if (kept.isNotEmpty() && turned(kept.last().second) < STEP_RAD) return
        val partners = kept.filter { turned(it.second) in MIN_TURN_RAD..MAX_TURN_RAD }
            .sortedBy { abs(turned(it.second) - BEST_TURN_RAD) }.take(2)
        for ((f, qf) in partners) measure(f, qf, frame, q)?.let { scales += it }
        kept.addLast(frame to q)
        while (kept.size > KEEP) kept.removeFirst()
        if (scales.size < enough) return
        val s = scales.sorted()
        val median = (s[(s.size - 1) / 2] + s[s.size / 2]) / 2
        if (s[s.size * 3 / 4] - s[s.size / 4] < MAX_SPREAD * median) scale = median
    }

    override fun toString() = "${scales.size} pairs: ${scales.sorted().joinToString(" ") { ((it * 1000).toInt() / 1000.0).toString() }}"

    companion object {
        private const val STEP_RAD = 4 * DEG
        private const val MIN_TURN_RAD = 9 * DEG
        private const val MAX_TURN_RAD = 24 * DEG
        private const val BEST_TURN_RAD = 16 * DEG
        private const val KEEP = 8
        private const val MAX_SPREAD = 0.1

        /**
         * What to use of a measured [scale]. By hand the lens also moves sideways as it turns,
         * which reads as a longer focal length: 2 to 8 % on captures from a phone that reports
         * its own well. So a small difference is no evidence against the camera, and only one
         * well beyond that replaces what it says.
         */
        fun correction(scale: Double): Double = if (abs(scale - 1) <= 0.15) 1.0 else scale
    }
}

/** What [measureFocal] is doing, for the hint. */
data class FocalProgress(val done: Float, val tooFast: Boolean)

/**
 * Runs a [FocalMeter] on the live preview until it knows the factor on the
 * reported focal length; null when it cannot tell within [timeoutMs] (nobody
 * turns, a blank wall). Has the motion sensors to itself: call it before a
 * session begins.
 */
suspend fun measureFocal(
    core: StitchCore,
    camera: CameraController,
    orientation: OrientationSource,
    timeoutMs: Long = 40_000,
    onProgress: (FocalProgress) -> Unit,
): Double? {
    val spec = camera.spec.value ?: return null
    val buffer = OrientationBuffer()
    val meter = FocalMeter { a, qa, b, qb ->
        core.measureFocal(a, qa, b, qb, spec.intrinsics.focalPx * a.height / spec.intrinsics.height)
    }
    orientation.start { buffer.add(it) }
    try {
        withTimeoutOrNull(timeoutMs) {
            while (meter.scale == null && !meter.hopeless) {
                val tooFast = (buffer.angularRate() ?: 0.0) > MAX_RATE_RAD_PER_S
                onProgress(FocalProgress(meter.progress, tooFast))
                val frame = if (tooFast) null else camera.grayFrame()
                if (frame != null) {
                    // The motion samples around the exposure may still be on their way.
                    var waits = 0
                    while ((buffer.latest()?.tNs ?: 0L) < frame.tNs && waits++ < 10) delay(5)
                    buffer.at(frame.tNs, maxExtrapolationNs = 5_000_000L)?.let { meter.offer(frame, it) }
                }
                delay(20)
            }
        }
    } finally {
        orientation.stop()
    }
    Platform.log("Lens", "focal length against the reported one: ${meter.scale ?: "could not tell"} ($meter)")
    return meter.scale
}

/** Faster than this the pictures blur and small timing errors count. */
private const val MAX_RATE_RAD_PER_S = 45 * DEG
