package com.saschah.opensphere.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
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
import androidx.compose.ui.unit.sp
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.dp
import com.saschah.opensphere.capture.CaptureSession
import com.saschah.opensphere.capture.CaptureUiState
import com.saschah.opensphere.capture.GuideTarget
import com.saschah.opensphere.capture.LockedCamera
import com.saschah.opensphere.capture.ParallaxTip
import com.saschah.opensphere.capture.SimulatedRig
import com.saschah.opensphere.capture.ViewMapping
import com.saschah.opensphere.math.Intrinsics
import com.saschah.opensphere.math.Quaternion
import com.saschah.opensphere.math.Vec3
import com.saschah.opensphere.math.opticalAxis
import com.saschah.opensphere.math.toDeg
import com.saschah.opensphere.math.worldFromCamera
import com.saschah.opensphere.math.yawPitchOf
import com.saschah.opensphere.platform.CameraController
import com.saschah.opensphere.platform.LaunchOptions
import com.saschah.opensphere.platform.OrientationSource
import com.saschah.opensphere.platform.Platform
import com.saschah.opensphere.platform.createCameraController
import com.saschah.opensphere.platform.createOrientationSource
import com.saschah.opensphere.platform.rememberCameraPermission
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

@Composable
fun CaptureScreen(graph: AppGraph, nav: Navigator, screen: Screen.Capture, launch: LaunchOptions) {
    val settings by graph.settings.settings.collectAsState()
    val simulated = launch.simulated ?: settings.simulatedCamera ?: Platform.isVirtualDevice
    if (simulated) {
        val rig = remember {
            SimulatedRig(graph.core, Platform.simScenePath()).apply {
                yawDriftRadPerS = launch.simDriftDegPerS * com.saschah.opensphere.math.DEG
            }
        }
        CaptureContent(graph, nav, screen, launch, rig, rig, rig)
    } else {
        val permission = rememberCameraPermission()
        if (!permission.granted) {
            LaunchedEffect(Unit) { permission.request() }
            Column(Modifier.fillMaxSize().safeDrawingPadding().padding(24.dp), verticalArrangement = Arrangement.Center) {
                Text("OpenSphere needs the camera to capture a sphere.")
                Spacer(Modifier.height(12.dp))
                Button(onClick = { permission.request() }) { Text("Allow camera") }
                TextButton(onClick = { nav.back() }) { Text("Back") }
            }
            return
        }
        val camera = remember { createCameraController() }
        val orientation = remember { createOrientationSource() }
        CaptureContent(graph, nav, screen, launch, camera, orientation, null)
    }
}

@Composable
private fun CaptureContent(
    graph: AppGraph,
    nav: Navigator,
    screen: Screen.Capture,
    launch: LaunchOptions,
    camera: CameraController,
    orientation: OrientationSource,
    rig: SimulatedRig?,
) {
    val settings by graph.settings.settings.collectAsState()
    val session = remember {
        CaptureSession(
            graph.core, graph.store, camera, orientation, settings,
            screen.sessionId?.let { graph.store.load(it) }, screen.retakeTargets,
        )
    }
    val spec by camera.spec.collectAsState()
    val ui by session.ui.collectAsState()
    val haptics = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    var showOnboarding by remember { mutableStateOf(!settings.onboardingSeen && !launch.autopilot) }

    DisposableEffect(Unit) {
        onDispose {
            rig?.stopAutopilot()
            session.close()
            camera.release()
        }
    }
    LaunchedEffect(spec) {
        val s = spec ?: return@LaunchedEffect
        withContext(Dispatchers.Default) { session.begin(s) }
        if (launch.autopilot && rig != null) {
            rig.startAutopilot({ session.unfilled() }, { session.ui.value.orientation }) {
                scope.launch {
                    val id = session.info?.id ?: return@launch
                    nav.replace(Screen.Stitch(id))
                }
            }
        }
    }
    LaunchedEffect(session) {
        session.captured.collect { haptics.performHapticFeedback(HapticFeedbackType.Confirm) }
    }
    if (!orientation.available) {
        Column(Modifier.fillMaxSize().safeDrawingPadding().padding(24.dp), verticalArrangement = Arrangement.Center) {
            Text("This device has no rotation sensor, so it cannot guide a capture. Turn on the simulated camera in Settings to try the app.")
            TextButton(onClick = { nav.back() }) { Text("Back") }
        }
        return
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        camera.Preview(Modifier.fillMaxSize())
        val k = spec?.intrinsics
        if (k != null) {
            CaptureOverlay(ui, session.targets, session.unfilled(), k, Modifier.fillMaxSize())
        }
        Column(Modifier.fillMaxSize().safeDrawingPadding().padding(12.dp)) {
            Row(verticalAlignment = Alignment.Top) {
                Column {
                    TextButton(onClick = { nav.back() }) { Text("Close", color = Color.White) }
                    ui.locked?.let { LockedCameraBadge(it) }
                }
                Spacer(Modifier.weight(1f))
                val total = session.totalTargets
                val done = ui.filled.size
                Column(horizontalAlignment = Alignment.End) {
                    Text("$done / $total", color = Color.White, style = MaterialTheme.typography.titleLarge)
                    if (camera.isSimulated) Text("simulated camera", color = Color(0xFFFFC66D), style = MaterialTheme.typography.labelSmall)
                    MiniMap(ui, session.targets, Modifier.padding(top = 6.dp).width(140.dp).height(70.dp))
                }
            }
            Spacer(Modifier.weight(1f))
            ui.parallaxTip?.let { tip ->
                ParallaxTipCard(tip, session.canRetake(tip), onRetake = { session.retake(tip) }, onDismiss = { session.dismissTip(tip) })
                Spacer(Modifier.height(8.dp))
            }
            val hint = hintFor(ui)
            if (hint != null) {
                Text(hint, color = Color.White, modifier = Modifier.align(Alignment.CenterHorizontally)
                    .background(Color(0x99000000), RoundedCornerShape(8.dp)).padding(horizontal = 12.dp, vertical = 6.dp))
                Spacer(Modifier.height(8.dp))
            }
            ui.message?.let {
                Text(it, color = Color(0xFFFF8A80), modifier = Modifier.align(Alignment.CenterHorizontally))
                Spacer(Modifier.height(8.dp))
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally)) {
                androidx.compose.material3.OutlinedButton(
                    onClick = { session.undoLast() },
                    enabled = ui.undoable > 0 && !ui.capturing,
                ) { Text("Undo", color = if (ui.undoable > 0 && !ui.capturing) Color.White else Color.Gray) }
                androidx.compose.material3.OutlinedButton(
                    onClick = { session.captureNow() },
                    enabled = !ui.capturing && ui.guide?.nearest != null,
                ) { Text("Shoot", color = Color.White) }
                Button(
                    onClick = {
                        rig?.stopAutopilot()
                        session.info?.id?.let { nav.replace(Screen.Stitch(it)) }
                    },
                    enabled = (session.info?.session?.frames?.size ?: 0) >= 2 || ui.frames.size >= 2,
                ) { Text(if (ui.filled.size >= session.totalTargets && session.totalTargets > 0) "Stitch" else "Done") }
            }
        }
    }
    if (showOnboarding) {
        AlertDialog(
            onDismissRequest = {},
            confirmButton = {
                TextButton(onClick = {
                    showOnboarding = false
                    graph.settings.update { it.copy(onboardingSeen = true) }
                }) { Text("Got it") }
            },
            title = { Text("Turn the phone around the camera") },
            text = {
                Text("Stand in one spot and turn the phone around its lens, not around yourself. " +
                    "Aim the crosshair at each dot and hold still — the shutter fires on its own.")
            },
        )
    }
}

/** What the camera is locked to, once the run's first shot has locked it. */
@Composable
private fun LockedCameraBadge(l: LockedCamera) {
    val lines = buildList {
        if (l.adaptiveExposure) add("Exposure auto")
        else {
            l.exposureS?.let { add(formatExposure(it)) }
            l.iso?.let { add("ISO ${kotlin.math.round(it).toInt()}") }
        }
        l.focusDiopters?.let { add("Focus ${formatFocus(it)}") }
        add("WB locked")
    }
    Column(
        Modifier.padding(start = 8.dp, top = 2.dp).background(Color(0x99000000), RoundedCornerShape(8.dp))
            .padding(horizontal = 10.dp, vertical = 6.dp),
    ) {
        Text("LOCKED", color = Color(0xFF8BD9A6), style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold)
        for (line in lines) Text(line, color = Color.White, style = MaterialTheme.typography.labelMedium)
    }
}

private fun formatExposure(s: Double): String =
    if (s >= 0.3) "${kotlin.math.round(s * 10) / 10} s" else "1/${kotlin.math.round(1 / s).toInt()} s"

private fun formatFocus(diopters: Double): String {
    if (diopters < 0.05) return "∞"
    val m = 1 / diopters
    return if (m < 1) "${kotlin.math.round(m * 100).toInt()} cm" else "${kotlin.math.round(m * 10) / 10} m"
}

/**
 * Near and far things did not line up between two shots. Stays a while, then
 * goes; Retake while the shot is still the last one.
 */
@Composable
private fun ParallaxTipCard(tip: ParallaxTip, canRetake: Boolean, onRetake: () -> Unit, onDismiss: () -> Unit) {
    LaunchedEffect(tip) {
        delay(12_000)
        onDismiss()
    }
    Column(
        Modifier.fillMaxWidth().background(Color(0xE6202020), RoundedCornerShape(12.dp)).padding(14.dp),
    ) {
        Text(
            "Shots ${tip.other} and ${tip.frame} don't line up",
            color = Color(0xFFFFC66D), style = MaterialTheme.typography.titleSmall,
        )
        Spacer(Modifier.height(4.dp))
        Text(
            "Near things moved against far ones by ${kotlin.math.round(tip.degrees * 10) / 10}°: the phone moved " +
                "instead of turning. Keep the camera in one spot and turn the phone around it; step around it " +
                "rather than swinging it around you.",
            color = Color.White, style = MaterialTheme.typography.bodySmall,
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            TextButton(onClick = onDismiss) { Text("OK", color = Color.White) }
            if (canRetake) TextButton(onClick = onRetake) { Text("Retake shot ${tip.frame}", color = Color(0xFF8BD9A6)) }
        }
    }
}

private fun hintFor(ui: CaptureUiState): String? {
    val g = ui.guide ?: return null
    if (g.nearest == null) return "All targets captured — tap Stitch"
    if (ui.capturing) return null
    if (!g.rollOk) return "Turn the phone upright (follow the arrow)"
    if (!g.steady && g.errorRad < 6 * PI / 180) return "Hold still"
    g.countdownS?.let { return "Hold still…" }
    return null
}

@Composable
private fun CaptureOverlay(
    ui: CaptureUiState,
    targets: List<GuideTarget>,
    unfilled: List<GuideTarget>,
    k: Intrinsics,
    modifier: Modifier,
) {
    val q = ui.orientation ?: return
    val textMeasurer = rememberTextMeasurer()
    Canvas(modifier) {
        val map = ViewMapping(size.width, size.height, k)
        drawPlacedFrames(ui, q, map)
        val unfilledSet = unfilled.map { it.index }.toSet()
        val nearest = ui.guide?.nearest
        // Targets.
        for (t in targets) {
            val p = map.project(q, t.dir) ?: continue
            val c = Offset(p.first, p.second)
            if (t.index !in unfilledSet) {
                drawCircle(Color(0xFF8BD9A6), radius = 5.dp.toPx(), center = c)
                continue
            }
            val isNext = t.index == nearest?.index
            drawCircle(Color.White.copy(alpha = if (isNext) 1f else 0.7f), radius = (if (isNext) 16 else 9).dp.toPx(),
                center = c, style = Stroke(width = 2.5.dp.toPx()))
            if (isNext) {
                val g = ui.guide
                val prog = g?.holdProgress ?: 0f
                if (prog > 0f) {
                    drawArc(Color(0xFF8BD9A6), -90f, 360f * prog, false,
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
        val cross = if (onTarget) Color(0xFF8BD9A6) else Color.White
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
    val col = if (ok) Color(0xFF8BD9A6) else Color(0xFFFFC66D)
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
    val col = Color(0xFFFFC66D)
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

/** Coverage at a glance: an equirectangular map with every target and the current view. */
@Composable
private fun MiniMap(ui: CaptureUiState, targets: List<GuideTarget>, modifier: Modifier) {
    Canvas(modifier.background(Color(0x99000000), RoundedCornerShape(4.dp))) {
        fun toMap(yawDeg: Double, pitchDeg: Double) =
            Offset(((yawDeg + 180) / 360 * size.width).toFloat(), ((90 - pitchDeg) / 180 * size.height).toFloat())
        drawLine(Color(0x44FFFFFF), Offset(0f, size.height / 2), Offset(size.width, size.height / 2), 1f)
        for (t in targets) {
            val filled = t.index in ui.filled
            drawCircle(if (filled) Color(0xFF8BD9A6) else Color(0x88FFFFFF), radius = if (filled) 3.5f.dp.toPx() else 2.dp.toPx(),
                center = toMap(t.plan.yawDeg, t.plan.pitchDeg))
        }
        val q = ui.orientation ?: return@Canvas
        val (yaw, pitch) = yawPitchOf(opticalAxis(q))
        val c = toMap(yaw.toDeg(), pitch.toDeg())
        drawCircle(Color(0xFFFFC66D), radius = 4.dp.toPx(), center = c, style = Stroke(1.5.dp.toPx()))
    }
}

@Suppress("unused")
private fun absDeg(x: Double) = abs(x).toDeg()
