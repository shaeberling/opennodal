package com.saschah.opensphere.capture

import com.saschah.opensphere.core.PlanTarget
import com.saschah.opensphere.math.DEG
import com.saschah.opensphere.math.Intrinsics
import com.saschah.opensphere.math.Quaternion
import com.saschah.opensphere.math.Vec3
import com.saschah.opensphere.math.angleBetween
import com.saschah.opensphere.math.dirFromYawPitch
import com.saschah.opensphere.math.opticalAxis
import com.saschah.opensphere.math.portraitRoll
import com.saschah.opensphere.math.toRad
import com.saschah.opensphere.math.worldFromCamera
import kotlin.math.abs

/** A capture target and its world direction. */
data class GuideTarget(val index: Int, val plan: PlanTarget) {
    val dir: Vec3 = dirFromYawPitch(plan.yawDeg.toRad(), plan.pitchDeg.toRad())
}

/** Where things land on screen: the camera image is fitted (letterboxed) into the view. */
data class ViewMapping(val viewWidth: Float, val viewHeight: Float, val intrinsics: Intrinsics) {
    val scale: Float = minOf(viewWidth / intrinsics.width, viewHeight / intrinsics.height)
    val offsetX: Float = (viewWidth - intrinsics.width * scale) / 2
    val offsetY: Float = (viewHeight - intrinsics.height * scale) / 2

    /** World direction -> view coordinates, or null when behind the camera. */
    fun project(q: Quaternion, worldDir: Vec3): Pair<Float, Float>? {
        val c = worldFromCamera(q).transposed() * worldDir
        val p = intrinsics.project(c) ?: return null
        return (offsetX + ((p.first + 0.5) * scale).toFloat()) to (offsetY + ((p.second + 0.5) * scale).toFloat())
    }

    /** Direction to turn towards [worldDir], as a unit vector in view coordinates. */
    fun screenDirection(q: Quaternion, worldDir: Vec3): Pair<Float, Float> {
        val c = worldFromCamera(q).transposed() * worldDir
        val n = kotlin.math.sqrt(c.x * c.x + c.y * c.y)
        return if (n < 1e-9) 0f to 0f else (c.x / n).toFloat() to (c.y / n).toFloat()
    }
}

/** Thresholds of the plan's guidance loop. */
data class ShutterRules(
    /** How close to the target the countdown starts. */
    val maxErrorRad: Double = 2.0 * DEG,
    /** How far it may wander once the countdown runs, so a small wobble does not restart it. */
    val keepErrorRad: Double = 3.5 * DEG,
    val maxRateRadPerS: Double = 3.0 * DEG,
    /**
     * The countdown before a run's first shot: on target, still and level this
     * long, while the camera meters, focuses and balances what it then locks.
     */
    val holdNs: Long = 2_000_000_000L,
    val maxRollRad: Double = 5.0 * DEG,
    /** No roll check this close to the poles, where roll and yaw are the same thing. */
    val rollFreePitchRad: Double = 80.0 * DEG,
    /**
     * Once exposure, focus and white balance are locked, nothing needs to settle
     * but the hand: the hold is this long (enough to tell a stop from a swing
     * through the target) ...
     */
    val lockedHoldNs: Long = 350_000_000L,
    /** ... plus this many exposure times, so a long exposure waits for a steadier phone ... */
    val holdPerExposure: Double = 12.0,
    /** ... but never longer than this. */
    val maxLockedHoldNs: Long = 1_500_000_000L,
    /** Motion blur allowed during the exposure, in pixels of the full frame: sets how still the phone must be. */
    val blurPx: Double = 2.0,
    /** The stillness asked for never goes below this, so a long exposure still fires in a hand. */
    val minRateRadPerS: Double = 1.0 * DEG,
) {
    /** Before a run's first shot, and whenever the camera is not locked. */
    val firstPace: ShutterPace get() = ShutterPace(holdNs, maxRateRadPerS)

    /**
     * With exposure, focus and white balance locked at [exposureS] (null: not
     * known) and a focal length of [focalPx] full-frame pixels: a short hold, and
     * still enough that the exposure blurs by at most [blurPx].
     */
    fun lockedPace(exposureS: Double?, focalPx: Double): ShutterPace {
        val e = exposureS?.takeIf { it > 0 } ?: return ShutterPace(minOf(holdNs, maxLockedHoldNs), maxRateRadPerS)
        val hold = minOf(lockedHoldNs + (holdPerExposure * e * 1e9).toLong(), maxLockedHoldNs, holdNs)
        val rate = if (focalPx > 0) (blurPx / (e * focalPx)).coerceIn(minOf(minRateRadPerS, maxRateRadPerS), maxRateRadPerS)
        else maxRateRadPerS
        return ShutterPace(hold, rate)
    }
}

/** How long the camera must stay on target, and how still, before the shutter fires. */
data class ShutterPace(val holdNs: Long, val maxRateRadPerS: Double)

/** What the guidance shows and decides, recomputed on every orientation update. */
data class GuideState(
    val nearest: GuideTarget?,
    val errorRad: Double,
    val rateRadPerS: Double,
    val rollRad: Double,
    val rollOk: Boolean,
    val steady: Boolean,
    /** 0..1 of the hold time spent on target. */
    val holdProgress: Float,
    val fire: Boolean,
    /** Seconds left on the countdown while it runs; null when it is not running. */
    val countdownS: Double? = null,
    /** Within the start (or, once counting, the keep) distance of the target. */
    val onTarget: Boolean = false,
    /** The hold this shot needs: long before the first shot, short once the camera is locked. */
    val holdNs: Long = 0,
)

/**
 * The auto-shutter: fires when the camera has been on the nearest unfilled
 * target, still and level, for the hold time. Pure state machine; the caller
 * feeds it orientation updates and tells it when a capture is in flight, and
 * sets [pace] once the camera is locked (the first shot waits longer).
 */
class AutoShutter(private val rules: ShutterRules = ShutterRules()) {
    private var onTargetSinceNs: Long? = null
    private var onTargetIndex: Int = -1
    var busy: Boolean = false

    /** How long and how still: [ShutterRules.firstPace] until the caller says otherwise. */
    var pace: ShutterPace = rules.firstPace

    /**
     * Extra angular rate tolerated while the IMU's drift is still unknown: a
     * drifting yaw looks like slow rotation, and the first shots must still fire.
     */
    var rateAllowanceRadPerS: Double = 0.0

    fun reset() {
        onTargetSinceNs = null
        onTargetIndex = -1
    }

    fun update(tNs: Long, q: Quaternion, rateRadPerS: Double, unfilled: List<GuideTarget>): GuideState {
        val axis = opticalAxis(q)
        val nearest = unfilled.minByOrNull { angleBetween(axis, it.dir) }
        if (nearest == null) {
            reset()
            return GuideState(null, 0.0, rateRadPerS, 0.0, true, false, 0f, false)
        }
        val err = angleBetween(axis, nearest.dir)
        val roll = portraitRoll(q)
        val rollOk = abs(nearest.plan.pitchDeg.toRad()) > rules.rollFreePitchRad || abs(roll) <= rules.maxRollRad
        val steady = rateRadPerS < pace.maxRateRadPerS + rateAllowanceRadPerS
        val counting = onTargetSinceNs != null && nearest.index == onTargetIndex
        val onTarget = err < (if (counting) rules.keepErrorRad else rules.maxErrorRad)
        val ok = onTarget && steady && rollOk && !busy
        if (!ok || nearest.index != onTargetIndex) {
            onTargetSinceNs = if (ok) tNs else null
            onTargetIndex = if (ok) nearest.index else -1
        }
        val since = onTargetSinceNs
        val held = if (since == null) 0L else tNs - since
        val holdNs = pace.holdNs
        val fire = ok && since != null && held >= holdNs
        if (fire) reset()
        val progress = if (since == null) 0f else (held.toFloat() / holdNs).coerceIn(0f, 1f)
        val countdown = if (since == null || fire) null else ((holdNs - held) / 1e9).coerceAtLeast(0.0)
        return GuideState(nearest, err, rateRadPerS, roll, rollOk, steady, progress, fire, countdown, onTarget, holdNs)
    }
}
