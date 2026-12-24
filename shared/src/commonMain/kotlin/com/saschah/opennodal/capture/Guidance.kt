package com.saschah.opennodal.capture

import com.saschah.opennodal.core.PlanTarget
import com.saschah.opennodal.math.DEG
import com.saschah.opennodal.math.Intrinsics
import com.saschah.opennodal.math.Mat3
import com.saschah.opennodal.math.Quaternion
import com.saschah.opennodal.math.Vec3
import com.saschah.opennodal.math.angleBetween
import com.saschah.opennodal.math.cameraForYawPitch
import com.saschah.opennodal.math.dirFromYawPitch
import com.saschah.opennodal.math.opticalAxis
import com.saschah.opennodal.math.portraitRoll
import com.saschah.opennodal.math.toRad
import com.saschah.opennodal.math.worldFromCamera
import kotlin.math.abs
import kotlin.math.pow

/** A capture target and its world direction. */
data class GuideTarget(val index: Int, val plan: PlanTarget) {
    val dir: Vec3 = dirFromYawPitch(plan.yawDeg.toRad(), plan.pitchDeg.toRad())
}

/**
 * The targets left out in the middle of a capture: with photos on both sides in their row (at most
 * 120 degrees apart, so the open ends of an unfinished sphere never count), or the zenith with
 * the whole row below it taken. Only those whose view [frames] (world from camera, and the
 * intrinsics) do not cover anyway. The nadir is not asked for: the stitcher fills it.
 */
fun skippedTargets(targets: List<GuideTarget>, filled: Set<Int>, frames: List<Pair<Mat3, Intrinsics>>, k: Intrinsics): Set<Int> {
    if (filled.size < 2) return emptySet()
    val left = ArrayList<GuideTarget>()
    val (poles, rows) = targets.groupBy { it.plan.row }.values.partition { abs(it[0].plan.pitchDeg) > 89 }
    for (r in rows) {
        val row = r.sortedBy { it.plan.yawDeg }
        val n = row.size
        val missing = row.count { it.index !in filled }
        if (missing == 0 || missing == n) continue
        for (i in 0 until n) {
            // Runs of targets not taken, each from the photo before it.
            if (row[i].index !in filled) continue
            var len = 0
            while (row[(i + 1 + len) % n].index !in filled) len++
            if (len == 0) continue
            if ((len + 1) * 360.0 / n <= 120.0 || (missing == 1 && n >= 4)) for (j in 1..len) left += row[(i + j) % n]
        }
    }
    val zenith = poles.firstOrNull { it[0].plan.pitchDeg > 0 }
    val top = rows.maxByOrNull { it[0].plan.pitchDeg }
    if (zenith != null && top != null && zenith.none { it.index in filled } && top.all { it.index in filled }) left += zenith[0]
    if (left.isEmpty()) return emptySet()

    val views = frames.map { (r, i) -> r.transposed() to i }
    return left.filter { t ->
        val r = cameraForYawPitch(t.plan.yawDeg.toRad(), t.plan.pitchDeg.toRad())
        val grid = 24
        var bare = 0
        for (y in 0 until grid) for (x in 0 until grid) {
            val d = r * k.unproject((x + 0.5) * k.width / grid, (y + 0.5) * k.height / grid)
            val seen = views.any { (inv, i) ->
                i.project(inv * d)?.let { (u, v) -> u >= 0 && v >= 0 && u <= i.width - 1 && v <= i.height - 1 } == true
            }
            if (!seen) bare++
        }
        // The high row nearly closes over the zenith: a small hole, but in the middle of the sky.
        bare > if (t.plan.pitchDeg > 89) 1.0 else 0.02 * grid * grid
    }.map { it.index }.toSet()
}

/**
 * Where things land on screen: the camera image is fitted (letterboxed) into the view.
 *
 * The image, like the orientation, belongs to the phone held upright. Where the system turns the
 * screen's contents (large screens do, whatever the app asks for), the image is turned back by
 * [quarterTurns] counter-clockwise, so it stays put on the phone and on the world behind it.
 */
data class ViewMapping(val viewWidth: Float, val viewHeight: Float, val intrinsics: Intrinsics, val quarterTurns: Int = 0) {
    private val sideways = quarterTurns % 2 != 0
    val scale: Float =
        if (sideways) minOf(viewHeight / intrinsics.width, viewWidth / intrinsics.height)
        else minOf(viewWidth / intrinsics.width, viewHeight / intrinsics.height)

    /** A direction on the upright phone's screen, as the view shows it. */
    private fun turned(x: Float, y: Float): Pair<Float, Float> = when (quarterTurns.mod(4)) {
        1 -> y to -x
        2 -> -x to -y
        3 -> -y to x
        else -> x to y
    }

    /** View coordinates of a camera pixel (u, v), pixel centres at whole numbers. */
    fun fromPixel(u: Double, v: Double): Pair<Float, Float> {
        val (x, y) = turned(((u + 0.5 - intrinsics.width / 2.0) * scale).toFloat(), ((v + 0.5 - intrinsics.height / 2.0) * scale).toFloat())
        return viewWidth / 2 + x to viewHeight / 2 + y
    }

    /** [fromPixel] as a matrix. */
    fun viewFromPixels(): Mat3 {
        val (ox, oy) = fromPixel(0.0, 0.0)
        val (ux, uy) = turned(scale, 0f)
        val (vx, vy) = turned(0f, scale)
        return Mat3(doubleArrayOf(ux.toDouble(), vx.toDouble(), ox.toDouble(), uy.toDouble(), vy.toDouble(), oy.toDouble(), 0.0, 0.0, 1.0))
    }

    /** World direction -> view coordinates, or null when behind the camera. */
    fun project(q: Quaternion, worldDir: Vec3): Pair<Float, Float>? {
        val c = worldFromCamera(q).transposed() * worldDir
        val p = intrinsics.project(c) ?: return null
        return fromPixel(p.first, p.second)
    }

    /** Direction to turn towards [worldDir], as a unit vector in view coordinates. */
    fun screenDirection(q: Quaternion, worldDir: Vec3): Pair<Float, Float> {
        val c = worldFromCamera(q).transposed() * worldDir
        val n = kotlin.math.sqrt(c.x * c.x + c.y * c.y)
        return if (n < 1e-9) 0f to 0f else turned((c.x / n).toFloat(), (c.y / n).toFloat())
    }
}

/**
 * Thresholds of the plan's guidance loop.
 *
 * The countdown runs while the crosshair stays near the target and the phone
 * upright, and only leaving either starts the countdown over: how still the phone is decides when,
 * after the countdown, the shutter fires, never whether the countdown restarts.
 * The longer the phone waits on target past its countdown, the less stillness
 * it asks for, so staying on target always ends in a shot.
 */
data class ShutterRules(
    /** How close to the target the countdown starts. */
    val maxErrorRad: Double = 2.0 * DEG,
    /** How far it may wander once the countdown runs, so a small wobble does not restart it. */
    val keepErrorRad: Double = 3.5 * DEG,
    /** This close to a target, it is the one meant, even with another left out elsewhere. */
    val atTargetRad: Double = 6.0 * DEG,
    /** How still the phone must be before the camera is locked (exposure not known yet). */
    val maxRateRadPerS: Double = 3.0 * DEG,
    /**
     * The countdown before a run's first shot: on target this long, while the
     * camera meters, focuses and balances what it then locks.
     */
    val holdNs: Long = 2_000_000_000L,
    /** How upright (portrait) the phone must be for the countdown to start ... */
    val maxRollRad: Double = 5.0 * DEG,
    /** ... and how far it may tilt once the countdown runs. */
    val keepRollRad: Double = 7.0 * DEG,
    /** No roll check this close to the poles, where roll and yaw are the same thing. */
    val rollFreePitchRad: Double = 80.0 * DEG,
    /**
     * Once exposure, focus and white balance are locked, nothing needs to settle
     * but the hand: the hold is this long (enough to see the phone has stopped) ...
     */
    val lockedHoldNs: Long = 100_000_000L,
    /** ... plus this many exposure times, so a long exposure waits for a steadier phone ... */
    val holdPerExposure: Double = 12.0,
    /** ... but never longer than this. */
    val maxLockedHoldNs: Long = 1_500_000_000L,
    /** Motion blur allowed during the exposure, in pixels of the full frame. */
    val blurPx: Double = 2.0,
    /**
     * Rolling-shutter skew allowed, in full-frame pixels from the first row to
     * the last: the rows are read one after another, so a turning phone shears
     * the frame, and the stitcher models each frame as one rotation.
     */
    val skewPx: Double = 4.0,
    /** Readout time (first row to last) when the camera does not report one. */
    val defaultReadoutS: Double = 0.020,
    /** The stillness asked for never goes below this, so a long exposure still fires in a hand ... */
    val minRateRadPerS: Double = 1.0 * DEG,
    /** ... nor above this, however short the exposure and readout. */
    val maxLockedRateRadPerS: Double = 8.0 * DEG,
    /** Past the countdown, the rate allowed doubles every this long until the shutter fires. */
    val relaxNs: Long = 1_000_000_000L,
    /** A photo whose measured motion blur is over this (full-frame pixels) is taken again ... */
    val retakeBlurPx: Double = 3.0,
    /** ... at most this many times, keeping the sharpest ... */
    val maxRetakes: Int = 2,
    /** ... each time waiting at most this long for the phone to be still enough. */
    val retakeWaitNs: Long = 700_000_000L,
) {
    /** Before a run's first shot, and whenever the camera is not locked. */
    val firstPace: ShutterPace get() = ShutterPace(holdNs, maxRateRadPerS)

    /**
     * With exposure, focus and white balance locked at [exposureS] (null: not
     * known), a sensor readout of [readoutS] (null: not known) and a focal length
     * of [focalPx] full-frame pixels: a short hold, longer for a long exposure,
     * and still enough that the exposure blurs by at most [blurPx] and the
     * readout shears by at most [skewPx].
     */
    fun lockedPace(exposureS: Double?, focalPx: Double, readoutS: Double? = null): ShutterPace {
        val e = exposureS?.takeIf { it > 0 } ?: return ShutterPace(minOf(holdNs, maxLockedHoldNs), maxRateRadPerS)
        val hold = minOf(lockedHoldNs + (holdPerExposure * e * 1e9).toLong(), maxLockedHoldNs, holdNs)
        if (focalPx <= 0) return ShutterPace(hold, maxRateRadPerS)
        val readout = readoutS?.takeIf { it > 0 } ?: defaultReadoutS
        val blurRate = blurPx / (e * focalPx)
        val skewRate = skewPx / (readout * focalPx)
        val rate = minOf(blurRate, skewRate).coerceIn(minRateRadPerS, maxLockedRateRadPerS)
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
    /** Still enough to fire now (the allowance grows while the shot waits past its countdown). */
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
    /** The angular rate allowed right now. */
    val maxRateRadPerS: Double = 0.0,
    /** [nearest] is one that was left out between photos. */
    val skipped: Boolean = false,
)

/**
 * The auto-shutter: the countdown runs while the camera stays on the nearest
 * unfilled target, and once it is over the shutter fires at the first moment
 * the phone is still enough and level. Only leaving the target (or a capture
 * in flight) starts the countdown over. Pure state machine; the caller feeds
 * it orientation updates and tells it when a capture is in flight, and sets
 * [pace] once the camera is locked (the first shot waits longer).
 */
class AutoShutter(private val rules: ShutterRules = ShutterRules()) {
    private var onTargetSinceNs: Long? = null
    private var onTargetIndex: Int = -1
    /** When the countdown was over and the phone level: the stillness asked for relaxes from here. */
    private var readySinceNs: Long? = null
    var busy: Boolean = false
    /** The camera is ready: until then the countdown runs, and nothing fires. */
    var armed: Boolean = true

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
        readySinceNs = null
    }

    /** [skipped]: targets to lead to before any other. One the camera is already at still goes first. */
    fun update(
        tNs: Long, q: Quaternion, rateRadPerS: Double, unfilled: List<GuideTarget>, skipped: Set<Int> = emptySet(),
    ): GuideState {
        val axis = opticalAxis(q)
        val closest = unfilled.minByOrNull { angleBetween(axis, it.dir) }
        val nearest =
            if (closest == null || skipped.isEmpty() || angleBetween(axis, closest.dir) < rules.atTargetRad) closest
            else unfilled.filter { it.index in skipped }.minByOrNull { angleBetween(axis, it.dir) } ?: closest
        if (nearest == null) {
            reset()
            return GuideState(null, 0.0, rateRadPerS, 0.0, true, false, 0f, false)
        }
        val err = angleBetween(axis, nearest.dir)
        val roll = portraitRoll(q)
        val counting = onTargetSinceNs != null && nearest.index == onTargetIndex
        val rollOk = abs(nearest.plan.pitchDeg.toRad()) > rules.rollFreePitchRad ||
            abs(roll) <= (if (counting) rules.keepRollRad else rules.maxRollRad)
        val onTarget = err < (if (counting) rules.keepErrorRad else rules.maxErrorRad)
        val inZone = onTarget && rollOk && !busy
        if (!inZone || nearest.index != onTargetIndex) {
            onTargetSinceNs = if (inZone) tNs else null
            onTargetIndex = if (inZone) nearest.index else -1
            readySinceNs = null
        }
        val since = onTargetSinceNs
        val held = if (since == null) 0L else tNs - since
        val holdNs = pace.holdNs
        val done = since != null && held >= holdNs && armed
        // Waiting past the countdown: the rate allowed doubles every relaxNs.
        if (done) {
            if (readySinceNs == null) readySinceNs = tNs
        } else readySinceNs = null
        val waited = readySinceNs?.let { tNs - it } ?: 0L
        val relax = 2.0.pow(waited.toDouble() / rules.relaxNs)
        val limit = (pace.maxRateRadPerS + rateAllowanceRadPerS) * relax
        val steady = rateRadPerS < limit
        val fire = inZone && done && steady
        if (fire) reset()
        val progress = if (since == null) 0f else (held.toFloat() / holdNs).coerceIn(0f, 1f)
        val countdown = if (since == null || done) null else ((holdNs - held) / 1e9).coerceAtLeast(0.0)
        return GuideState(nearest, err, rateRadPerS, roll, rollOk, steady, progress, fire, countdown, onTarget, holdNs, limit, nearest.index in skipped)
    }
}
