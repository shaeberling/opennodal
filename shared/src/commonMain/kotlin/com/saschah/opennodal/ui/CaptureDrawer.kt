package com.saschah.opennodal.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.saschah.opennodal.capture.CaptureUiState
import com.saschah.opennodal.capture.GuideTarget
import com.saschah.opennodal.math.Intrinsics
import com.saschah.opennodal.math.opticalAxis
import com.saschah.opennodal.math.toDeg
import com.saschah.opennodal.math.yawPitchOf
import com.saschah.opennodal.platform.Platform
import com.saschah.opennodal.settings.Settings
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

private val MAP_CLOSED = 84.dp
private val MAP_OPEN = 64.dp

/**
 * The drawer: the settings as short tokens, the map of every target, Undo, the count and Done.
 *
 * It is held by the finger: everything in it is a function of how far it is open ([DrawerState.p]).
 * As it opens, each token flies to its row and becomes the chosen segment of that row's control.
 */
@Composable
fun CaptureDrawer(
    /** What changes with a shot; [live] also carries the pose, and is only read while drawing. */
    ui: CaptureUiState,
    live: State<CaptureUiState>,
    targets: List<GuideTarget>,
    total: Int,
    intrinsics: Intrinsics?,
    settings: Settings,
    state: DrawerState,
    /** Where its top edge is on the screen, whenever that moves. */
    onTop: (Float) -> Unit,
    canChangePlan: Boolean,
    canFinish: Boolean,
    onUndo: () -> Unit,
    onDone: () -> Unit,
    update: ((Settings) -> Settings) -> Unit,
) {
    val c = on
    val haptics = LocalHapticFeedback.current
    // A tick as it takes its new place, not when it first appears.
    var was by remember { mutableStateOf(state.open) }
    LaunchedEffect(state.open) {
        if (state.open != was) haptics.performHapticFeedback(HapticFeedbackType.SegmentTick)
        was = state.open
    }
    // The drawer rises with the screen.
    val enter = remember { Animatable(0f) }
    LaunchedEffect(Unit) {
        delay(180)
        enter.animateTo(1f, Motion.bouncy())
    }
    Column(
        Modifier.fillMaxWidth().padding(8.dp).safeBottom()
            .graphicsLayer { translationY = (1f - enter.value) * 420f + (-state.p).coerceAtLeast(0f) * state.range }
            .onGloballyPositioned { onTop(it.positionInRoot().y) }
            .glass(c, RoundedCornerShape(36.dp)) { state.p }
            .verticalDrag(
                handle = 30.dp,
                onTap = state::toggle, onStart = state::grab, onDrag = state::drag, onEnd = state::release,
            )
            .padding(start = 14.dp, end = 14.dp, bottom = 14.dp),
    ) {
        Grip(state, Modifier.fillMaxWidth().height(28.dp))
        MorphingSettings(settings, state, canChangePlan, update)
        Spacer(Modifier.height(12.dp))
        PlanMap(
            ui, live, targets, intrinsics,
            Modifier.fillMaxWidth().layout { m, k ->
                val h = (MAP_CLOSED + (MAP_OPEN - MAP_CLOSED) * state.p.coerceIn(0f, 1f)).roundToPx()
                val placed = m.measure(k.copy(minHeight = h, maxHeight = h))
                layout(placed.width, h) { placed.place(0, 0) }
            },
        )
        Spacer(Modifier.height(12.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            ChipButton("Undo", glyph = Glyph.Undo, enabled = ui.undoable > 0 && !ui.capturing, onClick = onUndo)
            Spacer(Modifier.weight(1f))
            Row(verticalAlignment = Alignment.Bottom) {
                RollingNumber(ui.filled.size, Type.number, c.text)
                Text("/$total", style = Type.number, color = c.muted)
            }
            Spacer(Modifier.weight(1f))
            val complete = total > 0 && ui.filled.size >= total
            val pulse = rememberInfiniteTransition(label = "donePulse")
            val breathe by pulse.animateFloat(1f, 1.06f, infiniteRepeatable(tween(700), RepeatMode.Reverse), label = "breathe")
            AccentButton(
                "Done", Modifier.graphicsLayer { val s = if (complete) breathe else 1f; scaleX = s; scaleY = s },
                enabled = canFinish, height = 46.dp, onClick = onDone,
            )
        }
    }
}

/** The handle: it widens in the hand, and bends into an arrow down once the drawer is open. */
@Composable
private fun Grip(state: DrawerState, modifier: Modifier) {
    val c = on
    val hold by animateFloatAsState(if (state.held) 1f else 0f, Motion.snappy(), label = "grip")
    Canvas(
        modifier.semantics {
            contentDescription = "Capture settings"
            onClick(if (state.open) "Close" else "Open") { state.toggle(); true }
        },
    ) {
        val half = (18f + 5f * hold).dp.toPx()
        val bend = 3.5.dp.toPx() * state.p.coerceIn(0f, 1.2f) * (1f - 0.6f * hold)
        val m = Offset(size.width / 2, 13.dp.toPx())
        drawPath(
            Path().apply { moveTo(m.x - half, m.y - bend); lineTo(m.x, m.y + bend); lineTo(m.x + half, m.y - bend) },
            lerp(c.handle, c.text, hold * 0.7f), style = Stroke(5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
        )
    }
}

private fun part(x: Float, from: Float, to: Float) = ((x - from) / (to - from)).coerceIn(0f, 1f)
private fun ease(x: Float) = x * x * (3 - 2 * x)
private fun mix(a: Float, b: Float, t: Float) = a + (b - a) * t

/** One row: its control's [options] and which is [chosen]; [token] is what it says when the drawer is closed (null: nothing). */
private class Line(
    val title: String, val note: String?, val token: String?, val options: List<String>, val chosen: Int, val each: Dp,
    val enabled: Boolean = true, val optionOk: (Int) -> Boolean = { true }, val choose: (Int) -> Unit,
) {
    val height: Dp get() = if (note != null) 58.dp else 48.dp
}

@Composable
private fun MorphingSettings(settings: Settings, state: DrawerState, canChangePlan: Boolean, update: ((Settings) -> Settings) -> Unit) {
    val c = on
    // 16K needs roughly 4x the memory of 8K; only offer it where that is comfortable.
    val canDo16k = remember { Platform.totalMemoryBytes() >= 7L * 1024 * 1024 * 1024 }
    val atFirstShot = if (canChangePlan) null else "Set at the first shot"
    val sizes = listOf(8192, 16384)
    val overlaps = listOf(0.25, 0.3, 0.4)
    val big = settings.outputWidth >= 16384
    val lines = listOf(
        Line("Size", if (canDo16k) null else "16K needs 8 GB of memory", if (big) "16K" else "8K", listOf("8K", "16K"), if (big) 1 else 0, 52.dp,
            optionOk = { it == 0 || canDo16k }) { i -> update { it.copy(outputWidth = sizes[i]) } },
        Line("Stitch", null, if (settings.highQuality) "HQ" else "STD", listOf("STD", "HIGH"), if (settings.highQuality) 1 else 0, 56.dp) { i ->
            update { it.copy(highQuality = i == 1) }
        },
        Line("Exposure", atFirstShot, if (settings.adaptiveExposure) "AE AUTO" else "AE LOCK", listOf("LOCK", "AUTO"),
            if (settings.adaptiveExposure) 1 else 0, 56.dp, enabled = canChangePlan) { i -> update { it.copy(adaptiveExposure = i == 1) } },
        Line("Shots straight down", atFirstShot, "DOWN ${settings.nadirShots}", listOf("0", "1", "2"), settings.nadirShots.coerceIn(0, 2), 40.dp,
            enabled = canChangePlan) { i -> update { it.copy(nadirShots = i) } },
        Line("Overlap", atFirstShot, null, overlaps.map { "${(it * 100).toInt()}%" }, overlaps.indexOf(settings.overlap).coerceAtLeast(0), 48.dp,
            enabled = canChangePlan) { i -> update { it.copy(overlap = overlaps[i]) } },
    )
    val tokens = lines.filter { it.token != null }
    /**
     * A token first drops to its row, the last one ahead of the others, then slides out to its
     * control: spread down before across, they never meet.
     */
    fun drop(i: Int) = ease(part(state.p, 0.05f * (tokens.size - 1 - i), 0.5f + 0.05f * (tokens.size - 1 - i)))
    fun flight(i: Int) = ease(part(state.p, 0.22f + 0.03f * i, 0.86f + 0.03f * i))
    Layout(
        modifier = Modifier.fillMaxWidth().clipToBounds(),
        contents = listOf(
            {
                lines.forEachIndexed { i, l ->
                    Row(
                        Modifier.graphicsLayer {
                            val a = part(state.p, 0.28f + 0.07f * i, 0.68f + 0.07f * i)
                            alpha = a
                            translationY = (1 - a) * 18.dp.toPx()
                        }.drawBehind { if (i > 0) drawLine(c.hair, Offset.Zero, Offset(size.width, 0f), 1.dp.toPx()) },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(l.title, style = Type.body, color = c.text)
                            if (l.note != null) Text(l.note, style = Type.bodySmall.copy(fontSize = Type.label.fontSize), color = c.muted)
                        }
                        Segmented(l.options.indices.toList(), l.chosen, { l.options[it] }, 
                            // The control appears around the token as it arrives.
                            Modifier.graphicsLayer { alpha = if (l.token == null) 1f else part(state.p, 0.6f, 0.94f) }
                                .width(segmentedWidth(l.options.size, l.each)),
                            enabled = l.enabled, optionEnabled = l.optionOk, onSelect = l.choose)
                    }
                }
            },
            {
                tokens.forEachIndexed { i, l ->
                    Box(
                        // It lands on the control's own pill and dissolves into it.
                        Modifier.graphicsLayer { alpha = 1f - part(flight(i), 0.93f, 1f) }
                            .drawBehind {
                                val t = flight(i)
                                drawRoundRect(lerp(c.chip, c.segmentOn, t), cornerRadius = CornerRadius(mix(size.height / 2, 9.dp.toPx(), t)))
                            }
                            .padding(horizontal = 9.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        val end = l.options[l.chosen]
                        if (l.token == end) Text(end, style = Type.chip, color = c.text, maxLines = 1, softWrap = false)
                        else {
                            Text(l.token!!, Modifier.graphicsLayer { alpha = 1f - part(flight(i), 0.1f, 0.5f) }, style = Type.chip, color = c.text, maxLines = 1, softWrap = false)
                            Text(end, Modifier.graphicsLayer { alpha = part(flight(i), 0.4f, 0.8f) }, style = Type.chip, color = c.text, maxLines = 1, softWrap = false)
                        }
                    }
                }
            },
            {
                // The whole token strip opens the drawer.
                Box(Modifier.clickable(interactionSource = null, indication = null, onClickLabel = "Capture settings") { state.set(true) })
            },
        ),
    ) { (rows, chips, strip), k ->
        val w = k.maxWidth
        val closed = 26.dp.roundToPx()
        val heights = lines.map { it.height.roundToPx() }
        val opened = heights.sum()
        val p = state.p
        state.range = (opened - closed - (MAP_CLOSED - MAP_OPEN).roundToPx()).toFloat()
        val h = mix(closed.toFloat(), opened.toFloat(), p.coerceAtLeast(0f)).roundToInt()
        val rowsP = rows.mapIndexed { i, m -> m.measure(Constraints.fixed(w, heights[i])) }
        val gap = 6.dp.toPx()
        var x0 = 0f
        val flying = chips.mapIndexed { i, m ->
            val l = tokens[i]
            val row = lines.indexOf(l)
            val t = flight(i)
            val natural = m.maxIntrinsicWidth(closed).toFloat()
            val pad = 3.dp.toPx()
            val controlW = segmentedWidth(l.options.size, l.each).toPx()
            val x1 = w - controlW + pad + l.each.toPx() * l.chosen
            val y1 = heights.take(row).sum() + (heights[row] - 36.dp.toPx()) / 2 + pad
            val cw = mix(natural, l.each.toPx(), t).roundToInt()
            val ch = mix(closed.toFloat(), 30.dp.toPx(), t).roundToInt()
            val at = Offset(mix(x0, x1, t), mix(0f, y1, drop(i)))
            x0 += natural + gap
            m.measure(Constraints.fixed(cw, ch)) to at
        }
        val stripP = strip.first().measure(Constraints.fixed(w, closed))
        layout(w, h) {
            // Closed, the rows are not there at all: nothing to press, nothing to read out.
            if (p > 0.02f) {
                var y = 0
                rowsP.forEachIndexed { i, r -> r.place(0, y); y += heights[i] }
            }
            if (p < 0.99f || state.held) flying.forEach { (r, at) -> r.place(at.x.roundToInt(), at.y.roundToInt()) }
            if (p < 0.4f) stripP.place(0, 0)
        }
    }
}

/**
 * Every target where it is on the sphere (an equirectangular map: one at each pole, the most on
 * the horizon, as the plan made them), the camera's view as a frame, and the next target
 * breathing. A new shot pops its dot and sends out a ring. One left out between photos is amber.
 */
@Composable
private fun PlanMap(ui: CaptureUiState, live: State<CaptureUiState>, targets: List<GuideTarget>, k: Intrinsics?, modifier: Modifier) {
    val c = on
    val pops = remember(targets) { mutableStateMapOf<Int, Animatable<Float, AnimationVector1D>>() }
    val ripples = remember(targets) { mutableStateMapOf<Int, Animatable<Float, AnimationVector1D>>() }
    var known by remember(targets) { mutableStateOf<Set<Int>?>(null) }
    LaunchedEffect(ui.filled, targets) {
        val before = known
        known = ui.filled
        if (before == null) {
            // What was there already appears without fuss.
            for (i in ui.filled) pops[i] = Animatable(1f)
            return@LaunchedEffect
        }
        for (i in ui.filled - before) {
            val pop = Animatable(0f).also { pops[i] = it }
            val ripple = Animatable(0f).also { ripples[i] = it }
            launch { pop.animateTo(1f, androidx.compose.animation.core.spring(dampingRatio = 0.4f, stiffness = 500f)) }
            launch { ripple.animateTo(1f, tween(700, easing = FastOutSlowInEasing)) }
        }
        for (i in before - ui.filled) pops.remove(i)
    }
    val t = rememberInfiniteTransition(label = "next")
    val breathe by t.animateFloat(0f, 1f, infiniteRepeatable(tween(1100, easing = LinearEasing), RepeatMode.Reverse), label = "nextBreathe")
    Canvas(modifier) {
        // Read here, while drawing: they change with every motion sample.
        val nextIndex = live.value.guide?.nearest?.index
        val q = live.value.orientation
        val padX = 6.dp.toPx()
        val padY = 7.dp.toPx()
        val w = size.width - 2 * padX
        val h = size.height - 2 * padY
        fun x(yawDeg: Double) = (padX + (yawDeg + 180) / 360 * w).toFloat()
        fun y(pitchDeg: Double) = (padY + (90 - pitchDeg) / 180 * h).toFloat()
        drawLine(c.dotEmpty, Offset(padX, size.height / 2), Offset(size.width - padX, size.height / 2), 1.dp.toPx())
        val base = 3.4.dp.toPx()
        for (tg in targets) {
            val p = Offset(x(tg.plan.yawDeg), y(tg.plan.pitchDeg))
            val pop = pops[tg.index]?.value
            if (pop != null && tg.index in ui.filled) {
                ripples[tg.index]?.value?.takeIf { it in 0.001f..0.999f }?.let { r ->
                    drawCircle(c.accentInk.copy(alpha = 1f - r), base + 12.dp.toPx() * r, p, style = Stroke(1.5.dp.toPx()))
                }
                drawCircle(c.accentInk, base * pop, p)
            } else if (tg.index in ui.skipped) {
                drawCircle(c.warn, base + breathe * 1.8.dp.toPx(), p)
            } else if (tg.index == nextIndex) {
                drawCircle(c.text, base + breathe * 1.6.dp.toPx(), p, style = Stroke(1.5.dp.toPx()))
            } else {
                drawCircle(c.dotEmpty, 2.4.dp.toPx(), p)
            }
        }
        // Where the camera looks, as big as what it sees.
        if (q != null && k != null) {
            val (yaw, pitch) = yawPitchOf(opticalAxis(q))
            val fw = (k.hfovRad.toDeg() / 360 * w).toFloat()
            val fh = (k.vfovRad.toDeg() / 180 * h).toFloat()
            val cx = x(yaw.toDeg())
            val cy = y(pitch.toDeg())
            for (dx in listOf(-w, 0f, w)) {
                drawRoundRect(
                    c.text, Offset(cx + dx - fw / 2, cy - fh / 2), Size(fw, fh), CornerRadius(3.dp.toPx()),
                    style = Stroke(1.5.dp.toPx()),
                )
            }
        }
    }
}
