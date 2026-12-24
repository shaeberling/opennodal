package com.saschah.opennodal.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.saschah.opennodal.capture.CaptureUiState
import com.saschah.opennodal.capture.GuideTarget
import com.saschah.opennodal.capture.ViewMapping
import com.saschah.opennodal.math.Intrinsics
import com.saschah.opennodal.math.Quaternion
import com.saschah.opennodal.math.Vec3
import com.saschah.opennodal.math.opticalAxis
import com.saschah.opennodal.math.worldFromCamera
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

// The live view's drawing: the photos already taken, the targets, the crosshair, the level and the
// arrow to the next target. Lime is the signal, as everywhere; amber means "not yet",
// or a target left out between photos.
//
// It lies over whatever the camera sees, a lamp or a white wall included, so every mark is drawn
// over its own dark halo (the mark functions below): nothing here is drawn without one.
private val Signal = Lime
private val Warn = Color(0xFFFFC66D)

/** What moves on its own about the targets: which one is next, and shots just taken. */
private class TargetMotion {
    /** 0: one of many, 1: the next one. */
    val focus = mutableStateMapOf<Int, Animatable<Float, AnimationVector1D>>()
    /** 0..1 since its photo was taken. */
    val taken = mutableStateMapOf<Int, Animatable<Float, AnimationVector1D>>()
}

@Composable
fun CaptureOverlay(
    /** Everything, pose included: only read while drawing. */
    live: State<CaptureUiState>,
    /** What changes with a shot. */
    ui: CaptureUiState,
    targets: List<GuideTarget>,
    k: Intrinsics,
    /** The orientation the preview frame now on the screen was taken at (reads its time: call it while drawing). */
    viewOrientation: () -> Quaternion?,
    /** How far the preview is turned back in the view, see [ViewMapping]. */
    quarterTurns: () -> Int,
    /** The drawer's top edge: marks stop there, instead of showing through its glass. */
    bottom: () -> Float,
    modifier: Modifier,
) {
    val textMeasurer = rememberTextMeasurer()
    val motion = remember(targets) { TargetMotion() }
    val next by remember { derivedStateOf { live.value.guide?.nearest?.index } }
    LaunchedEffect(next, targets) {
        // The next target swells as the one before it settles back.
        for ((i, a) in motion.focus) if (i != next) launch { a.animateTo(0f, Motion.settled()) }
        next?.let { n -> launch { motion.focus.getOrPut(n) { Animatable(0f) }.animateTo(1f, Motion.bouncy()) } }
    }
    val before = remember(targets) { arrayOf<Set<Int>?>(null) }
    LaunchedEffect(ui.filled, targets) {
        val had = before[0]
        before[0] = ui.filled
        if (had == null) return@LaunchedEffect
        for (i in had - ui.filled) motion.taken.remove(i)
        for (i in ui.filled - had) {
            val a = Animatable(0f)
            motion.taken[i] = a
            launch { a.animateTo(1f, tween(750, easing = LinearOutSlowInEasing)) }
        }
    }
    val aligned by remember { derivedStateOf { (live.value.guide?.errorRad ?: 1.0) < 2 * PI / 180 } }
    val lock by animateFloatAsState(if (aligned) 1f else 0f, Motion.bouncy(), label = "lock")
    // One left out calls for attention: a ring keeps going out from it.
    val call = if (ui.skipped.isEmpty()) null
        else rememberInfiniteTransition(label = "skipped").animateFloat(0f, 1f, infiniteRepeatable(tween(1500, easing = LinearOutSlowInEasing)), label = "call")
    Canvas(modifier) {
        val now = live.value
        val q = viewOrientation() ?: now.orientation ?: return@Canvas
        val g = now.guide
        val nearest = g?.nearest
        val map = ViewMapping(size.width, size.height, k, quarterTurns())
        drawPlacedFrames(now, q, map) { target -> target?.let { motion.taken[it]?.value } ?: 1f }
        clipRect(bottom = bottom().coerceIn(1f, maxOf(1f, size.height))) {
            for (t in targets) {
                val p = map.project(q, t.dir) ?: continue
                val c = Offset(p.first, p.second)
                if (t.index in now.filled) {
                    // A shot lands: the ring it was bursts outwards and leaves a dot.
                    val a = motion.taken[t.index]?.value ?: 1f
                    if (a < 1f) markCircle(c, (16 + 40 * a).dp.toPx(), Signal, (4 * (1 - a) + 0.5f).dp.toPx(), alpha = 1 - a)
                    val pop = 1f + 1.4f * (1 - a) * (1 - a)
                    markDot(c, 5.dp.toPx() * pop, Signal)
                    continue
                }
                val f = motion.focus[t.index]?.value ?: 0f
                val isNext = t.index == nearest?.index
                // On target the ring draws in around the crosshair, as if it caught it.
                val skipped = t.index in now.skipped
                val radius = ((if (skipped) 13 else 9) + (if (skipped) 3 else 7) * f - 2.5f * f * lock).dp.toPx()
                if (skipped) call?.value?.let { a -> markCircle(c, radius + (26 * a).dp.toPx(), Warn, 2.dp.toPx(), alpha = 1 - a) }
                markCircle(c, radius, lerp(if (skipped) Warn else Color.White, Signal, f.coerceIn(0f, 1f) * lock.coerceIn(0f, 1f)),
                    (if (skipped) 4f else 2.5f).dp.toPx(), alpha = (0.8f + 0.2f * f).coerceIn(0f, 1f))
                if (isNext) {
                    val prog = g?.holdProgress ?: 0f
                    if (prog > 0f) markArc(c, 22.dp.toPx(), -90f, 360f * prog, Signal, 4.dp.toPx())
                    // The countdown, in whole seconds left (only the long one before the first shot).
                    g?.countdownS?.takeIf { g.holdNs >= 1_000_000_000L }?.let { left ->
                        val label = kotlin.math.ceil(left).toInt().coerceAtLeast(1).toString()
                        val layout = textMeasurer.measure(label, countdownStyle)
                        drawText(layout, topLeft = Offset(c.x - layout.size.width / 2f, c.y - 24.dp.toPx() - layout.size.height))
                    }
                }
            }
            // Crosshair on the optical axis; its arms draw in when it is on the target.
            val axis = map.project(q, opticalAxis(q))
            val center = if (axis != null) Offset(axis.first, axis.second) else Offset(size.width / 2, size.height / 2)
            val cross = lerp(Color.White, Signal, lock.coerceIn(0f, 1f))
            val r = (12 - 4 * lock).dp.toPx()
            marks { grow, tint ->
                val col = tint ?: cross
                val w = 2.dp.toPx() + grow
                drawLine(col, Offset(center.x - r, center.y), Offset(center.x + r, center.y), w, StrokeCap.Round)
                drawLine(col, Offset(center.x, center.y - r), Offset(center.x, center.y + r), w, StrokeCap.Round)
            }
            // The level, on the phone's own crosshair: which way, and how far, to turn it upright.
            // Not near the poles, where roll and yaw are the same thing and no roll is asked for.
            if (g != null && nearest != null && abs(nearest.plan.pitchDeg) <= 80.0) {
                drawRollGauge(center, g.rollRad, g.rollOk, textMeasurer)
            }
            // Arrow towards the next target when it is far off.
            if (nearest != null) {
                val p = map.project(q, nearest.dir)
                val far = p == null || p.first < 0 || p.second < 0 || p.first > size.width || p.second > size.height ||
                    (g?.errorRad ?: 0.0) > 20 * PI / 180
                if (far) {
                    val (dx, dy) = map.screenDirection(q, nearest.dir)
                    drawArrow(center, dx, dy, if (g?.skipped == true) Warn else Signal)
                }
            }
        }
    }
}

/**
 * Draws a mark three times: a wide faint shadow, a dark outline, then the mark. [draw] adds
 * `grow` to its stroke width and uses the tint where one is given.
 */
private inline fun DrawScope.marks(alpha: Float = 1f, draw: DrawScope.(grow: Float, tint: Color?) -> Unit) {
    draw(7.dp.toPx(), Color.Black.copy(alpha = 0.16f * alpha))
    draw(2.6.dp.toPx(), Color.Black.copy(alpha = 0.55f * alpha))
    draw(0f, null)
}

private fun DrawScope.markCircle(c: Offset, r: Float, color: Color, width: Float, alpha: Float = 1f) = marks(alpha) { grow, tint ->
    drawCircle(tint ?: color.copy(alpha = color.alpha * alpha), r, c, style = Stroke(width + grow))
}

private fun DrawScope.markDot(c: Offset, r: Float, color: Color) = marks { grow, tint -> drawCircle(tint ?: color, r + grow / 2, c) }

private fun DrawScope.markArc(c: Offset, r: Float, start: Float, sweep: Float, color: Color, width: Float) = marks { grow, tint ->
    drawArc(tint ?: color, start, sweep, false, Offset(c.x - r, c.y - r), Size(2 * r, 2 * r), style = Stroke(width + grow, cap = StrokeCap.Round))
}

private fun DrawScope.markLine(a: Offset, b: Offset, color: Color, width: Float) = marks { grow, tint ->
    drawLine(tint ?: color, a, b, width + grow, cap = StrokeCap.Round)
}

/** The photos taken, where they are on the sphere. [age]: 0..1 since a target's was taken; a new one develops into place. */
private fun DrawScope.drawPlacedFrames(ui: CaptureUiState, q: Quaternion, map: ViewMapping, age: (Int?) -> Float) {
    val rCur = worldFromCamera(q).transposed()
    val view = map.viewFromPixels()
    val kv = kMatrix(map.intrinsics)
    for (f in ui.frames) {
        val thumb = f.thumbnail ?: continue
        val rel = rCur * f.rWorldFromCamera
        // Every corner must be in front of the camera, or the homography folds.
        val kf = f.intrinsics
        val corners = listOf(Vec3(-0.5, -0.5, 1.0), Vec3(kf.width - 0.5, -0.5, 1.0),
            Vec3(kf.width - 0.5, kf.height - 0.5, 1.0), Vec3(-0.5, kf.height - 0.5, 1.0))
        val inFront = corners.all { c -> (rel * (kInverse(kf) * c)).let { it.z > 0.15 * it.norm } }
        if (!inFront) continue
        val h = view * kv * rel * kInverse(kf) * thumbToFrame(thumb.width, thumb.height, kf.width, kf.height)
        drawImageHomography(thumb, h, alpha = 0.55f + 0.45f * (1 - age(f.target)))
    }
}

private val TextHalo = Shadow(Color.Black.copy(alpha = 0.9f), Offset.Zero, 9f)
private val countdownStyle = TextStyle(color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Bold, shadow = TextHalo)
private val gaugeStyle = TextStyle(color = Color(0xFFFFC66D), fontSize = 13.sp, fontWeight = FontWeight.Bold, shadow = TextHalo)

/**
 * A ring around the next target: a mark at 12 o'clock and an arc from it with
 * an arrowhead, showing which way to turn the phone about the lens and how far
 * (drawn 3x, so a few degrees are visible; the label says the real angle).
 * [rollRad] > 0 is the phone turned clockwise, as its user sees it.
 */
private fun DrawScope.drawRollGauge(c: Offset, rollRad: Double, ok: Boolean, measurer: TextMeasurer) {
    val r = 36.dp.toPx()
    markCircle(c, r, Color.White, 2.dp.toPx(), alpha = 0.4f)
    markLine(Offset(c.x, c.y - r - 6.dp.toPx()), Offset(c.x, c.y - r + 6.dp.toPx()), Color.White, 2.5.dp.toPx())
    val rollDeg = rollRad * 180 / PI
    if (abs(rollDeg) < 0.5) return
    val col = if (ok) Signal else Warn
    // Turning the phone counter-clockwise fixes a clockwise roll: a negative (CCW) sweep.
    val sweep = (-rollDeg * 3).coerceIn(-170.0, 170.0).toFloat()
    markArc(c, r, -90f, sweep, col, 4.dp.toPx())
    if (ok) return
    // Arrowhead at the end, along the direction of turn.
    val end = (-90f + sweep) * (PI / 180).toFloat()
    val tip = Offset(c.x + r * cos(end), c.y + r * sin(end))
    val dir = if (sweep < 0) -1f else 1f
    val tx = -sin(end) * dir
    val ty = cos(end) * dir
    val head = 12.dp.toPx()
    val path = Path().apply {
        moveTo(tip.x + tx * head * 0.7f, tip.y + ty * head * 0.7f)
        lineTo(tip.x - tx * head * 0.5f + cos(end) * head * 0.6f, tip.y - ty * head * 0.5f + sin(end) * head * 0.6f)
        lineTo(tip.x - tx * head * 0.5f - cos(end) * head * 0.6f, tip.y - ty * head * 0.5f - sin(end) * head * 0.6f)
        close()
    }
    markPath(path, col)
    val label = measurer.measure("${kotlin.math.round(abs(rollDeg)).toInt()}°", gaugeStyle)
    val lx = c.x + (r + 16.dp.toPx()) * cos(end) - label.size.width / 2f
    val ly = c.y + (r + 16.dp.toPx()) * sin(end) - label.size.height / 2f
    drawText(label, topLeft = Offset(lx, ly))
}

private fun DrawScope.drawArrow(from: Offset, dx: Float, dy: Float, col: Color) {
    val len = 70.dp.toPx()
    val start = Offset(from.x + dx * 30.dp.toPx(), from.y + dy * 30.dp.toPx())
    val end = Offset(start.x + dx * len, start.y + dy * len)
    val ang = atan2(dy, dx)
    val head = 18.dp.toPx()
    val path = Path().apply {
        moveTo(end.x + cos(ang) * head * 0.6f, end.y + sin(ang) * head * 0.6f)
        lineTo(end.x + cos(ang + 2.4f) * head, end.y + sin(ang + 2.4f) * head)
        lineTo(end.x + cos(ang - 2.4f) * head, end.y + sin(ang - 2.4f) * head)
        close()
    }
    // One halo for the whole arrow.
    marks { grow, tint ->
        drawLine(tint ?: col, start, end, 5.dp.toPx() + grow, cap = StrokeCap.Round)
        drawPath(path, tint ?: col)
        if (tint != null) drawPath(path, tint, style = Stroke(grow, join = StrokeJoin.Round))
    }
}

private fun DrawScope.markPath(path: Path, color: Color) = marks { grow, tint ->
    drawPath(path, tint ?: color)
    if (tint != null) drawPath(path, tint, style = Stroke(grow, join = StrokeJoin.Round))
}
