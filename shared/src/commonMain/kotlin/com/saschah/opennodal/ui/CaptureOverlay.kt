package com.saschah.opennodal.ui

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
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
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

// The live view's drawing: the photos already taken, the targets, the crosshair, the level and the
// arrow to the next target. Lime is the signal, as everywhere; amber means "not yet".
private val Signal = Lime
private val Warn = Color(0xFFFFC66D)

@Composable
fun CaptureOverlay(
    ui: CaptureUiState,
    targets: List<GuideTarget>,
    unfilled: List<GuideTarget>,
    k: Intrinsics,
    /** The orientation the preview frame now on the screen was taken at (reads its time: call it while drawing). */
    viewOrientation: () -> Quaternion?,
    modifier: Modifier,
) {
    val textMeasurer = rememberTextMeasurer()
    Canvas(modifier) {
        val q = viewOrientation() ?: ui.orientation ?: return@Canvas
        val map = ViewMapping(size.width, size.height, k)
        drawPlacedFrames(ui, q, map)
        val unfilledSet = unfilled.map { it.index }.toSet()
        val nearest = ui.guide?.nearest
        // Targets.
        for (t in targets) {
            val p = map.project(q, t.dir) ?: continue
            val c = Offset(p.first, p.second)
            if (t.index !in unfilledSet) {
                drawCircle(Signal, radius = 5.dp.toPx(), center = c)
                continue
            }
            val isNext = t.index == nearest?.index
            drawCircle(Color.White.copy(alpha = if (isNext) 1f else 0.7f), radius = (if (isNext) 16 else 9).dp.toPx(),
                center = c, style = Stroke(width = 2.5.dp.toPx()))
            if (isNext) {
                val g = ui.guide
                val prog = g?.holdProgress ?: 0f
                if (prog > 0f) {
                    drawArc(Signal, -90f, 360f * prog, false,
                        topLeft = Offset(c.x - 22.dp.toPx(), c.y - 22.dp.toPx()), size = Size(44.dp.toPx(), 44.dp.toPx()),
                        style = Stroke(width = 4.dp.toPx(), cap = StrokeCap.Round))
                }
                // The countdown, in whole seconds left (only the long one before the first shot).
                g?.countdownS?.takeIf { g.holdNs >= 1_000_000_000L }?.let { left ->
                    val label = kotlin.math.ceil(left).toInt().coerceAtLeast(1).toString()
                    val layout = textMeasurer.measure(label, countdownStyle)
                    drawText(layout, topLeft = Offset(c.x - layout.size.width / 2f, c.y - layout.size.height / 2f))
                }
            }
        }
        // Crosshair on the optical axis.
        val axis = map.project(q, opticalAxis(q))
        val center = if (axis != null) Offset(axis.first, axis.second) else Offset(size.width / 2, size.height / 2)
        val onTarget = (ui.guide?.errorRad ?: 1.0) < 2 * PI / 180
        val cross = if (onTarget) Signal else Color.White
        val r = 12.dp.toPx()
        drawLine(cross, Offset(center.x - r, center.y), Offset(center.x + r, center.y), 2.dp.toPx())
        drawLine(cross, Offset(center.x, center.y - r), Offset(center.x, center.y + r), 2.dp.toPx())
        // The level, on the phone's own crosshair: which way, and how far, to turn it upright.
        // Not near the poles, where roll and yaw are the same thing and no roll is asked for.
        val g = ui.guide
        if (g != null && nearest != null && abs(nearest.plan.pitchDeg) <= 80.0) {
            drawRollGauge(center, g.rollRad, g.rollOk, textMeasurer)
        }
        // Arrow towards the next target when it is far off.
        if (nearest != null) {
            val p = map.project(q, nearest.dir)
            val far = p == null || p.first < 0 || p.second < 0 || p.first > size.width || p.second > size.height ||
                (ui.guide?.errorRad ?: 0.0) > 20 * PI / 180
            if (far) {
                val (dx, dy) = map.screenDirection(q, nearest.dir)
                drawArrow(center, dx, dy)
            }
        }
    }
}

private fun DrawScope.drawPlacedFrames(ui: CaptureUiState, q: Quaternion, map: ViewMapping) {
    val rCur = worldFromCamera(q).transposed()
    val view = viewFromCameraPixels(map.scale, map.offsetX, map.offsetY)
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
        drawImageHomography(thumb, h, alpha = 0.55f)
    }
}

private val countdownStyle = TextStyle(color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Bold)
private val gaugeStyle = TextStyle(color = Color(0xFFFFC66D), fontSize = 13.sp, fontWeight = FontWeight.Bold)

/**
 * A ring around the next target: a mark at 12 o'clock and an arc from it with
 * an arrowhead, showing which way to turn the phone about the lens and how far
 * (drawn 3x, so a few degrees are visible; the label says the real angle).
 * [rollRad] > 0 is the phone turned clockwise, as its user sees it.
 */
private fun DrawScope.drawRollGauge(c: Offset, rollRad: Double, ok: Boolean, measurer: TextMeasurer) {
    val r = 36.dp.toPx()
    val tl = Offset(c.x - r, c.y - r)
    val box = Size(2 * r, 2 * r)
    drawCircle(Color.White.copy(alpha = 0.25f), radius = r, center = c, style = Stroke(width = 2.dp.toPx()))
    drawLine(Color.White, Offset(c.x, c.y - r - 6.dp.toPx()), Offset(c.x, c.y - r + 6.dp.toPx()), 2.5.dp.toPx(), cap = StrokeCap.Round)
    val rollDeg = rollRad * 180 / PI
    if (abs(rollDeg) < 0.5) return
    val col = if (ok) Signal else Warn
    // Turning the phone counter-clockwise fixes a clockwise roll: a negative (CCW) sweep.
    val sweep = (-rollDeg * 3).coerceIn(-170.0, 170.0).toFloat()
    drawArc(col, -90f, sweep, false, topLeft = tl, size = box, style = Stroke(width = 4.dp.toPx(), cap = StrokeCap.Round))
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
    drawPath(path, col)
    val label = measurer.measure("${kotlin.math.round(abs(rollDeg)).toInt()}°", gaugeStyle)
    val lx = c.x + (r + 16.dp.toPx()) * cos(end) - label.size.width / 2f
    val ly = c.y + (r + 16.dp.toPx()) * sin(end) - label.size.height / 2f
    drawText(label, topLeft = Offset(lx, ly))
}

private fun DrawScope.drawArrow(from: Offset, dx: Float, dy: Float) {
    val len = 70.dp.toPx()
    val start = Offset(from.x + dx * 30.dp.toPx(), from.y + dy * 30.dp.toPx())
    val end = Offset(start.x + dx * len, start.y + dy * len)
    val col = Signal
    drawLine(col, start, end, 5.dp.toPx(), cap = StrokeCap.Round)
    val ang = atan2(dy, dx)
    val head = 18.dp.toPx()
    val path = Path().apply {
        moveTo(end.x + cos(ang) * head * 0.6f, end.y + sin(ang) * head * 0.6f)
        lineTo(end.x + cos(ang + 2.4f) * head, end.y + sin(ang + 2.4f) * head)
        lineTo(end.x + cos(ang - 2.4f) * head, end.y + sin(ang - 2.4f) * head)
        close()
    }
    drawPath(path, col)
}
