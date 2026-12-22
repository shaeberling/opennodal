package com.saschah.opennodal.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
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
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.backhandler.BackHandler
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.saschah.opennodal.capture.CaptureSession
import com.saschah.opennodal.capture.CaptureUiState
import com.saschah.opennodal.capture.GuideTarget
import com.saschah.opennodal.capture.LockedCamera
import com.saschah.opennodal.capture.ParallaxTip
import com.saschah.opennodal.capture.SimulatedRig
import com.saschah.opennodal.math.Intrinsics
import com.saschah.opennodal.math.opticalAxis
import com.saschah.opennodal.math.toDeg
import com.saschah.opennodal.math.yawPitchOf
import com.saschah.opennodal.platform.CameraController
import com.saschah.opennodal.platform.LaunchOptions
import com.saschah.opennodal.platform.OrientationSource
import com.saschah.opennodal.platform.Platform
import com.saschah.opennodal.platform.createCameraController
import com.saschah.opennodal.platform.createOrientationSource
import com.saschah.opennodal.platform.rememberCameraPermission
import com.saschah.opennodal.settings.Settings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.PI
import kotlin.math.hypot

@Composable
fun CaptureScreen(graph: AppGraph, nav: Navigator, launch: LaunchOptions) {
    val settings by graph.settings.settings.collectAsState()
    val simulated = launch.simulated ?: settings.simulatedCamera ?: Platform.isVirtualDevice
    if (simulated) {
        val rig = remember {
            SimulatedRig(graph.core, Platform.simScenePath()).apply {
                yawDriftRadPerS = launch.simDriftDegPerS * com.saschah.opennodal.math.DEG
            }
        }
        CaptureContent(graph, nav, launch, rig, rig, rig)
    } else {
        val permission = rememberCameraPermission()
        if (!permission.granted) {
            LaunchedEffect(Unit) { permission.request() }
            Blocked(
                "OpenNodal needs the camera to capture a sphere.",
                action = "Allow camera" to { permission.request() },
                onBack = { nav.back() },
            )
            return
        }
        val camera = remember { createCameraController() }
        val orientation = remember { createOrientationSource() }
        CaptureContent(graph, nav, launch, camera, orientation, null)
    }
}

/** What a session's plan is made from: change any before the first shot and the plan is made again. */
private data class PlanKey(val overlap: Double, val zenith: Int, val nadir: Int, val adaptive: Boolean)

private fun Settings.planKey() = PlanKey(overlap, zenithShots, nadirShots, adaptiveExposure)

@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
private fun CaptureContent(
    graph: AppGraph,
    nav: Navigator,
    launch: LaunchOptions,
    camera: CameraController,
    orientation: OrientationSource,
    rig: SimulatedRig?,
) {
    val c = on
    val settings by graph.settings.settings.collectAsState()
    var sessionKey by remember { mutableStateOf(settings.planKey()) }
    // Discarding asks the session's directory to go once the session has closed.
    var discard by remember { mutableStateOf(false) }
    val session = remember(sessionKey) {
        CaptureSession(graph.core, graph.store, camera, orientation, settings, null, null)
    }
    val spec by camera.spec.collectAsState()
    val ui by session.ui.collectAsState()
    val haptics = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    var showOnboarding by remember { mutableStateOf(!settings.onboardingSeen && !launch.autopilot) }
    var expanded by remember { mutableStateOf(false) }
    var confirmClose by remember { mutableStateOf(false) }
    val taken = ui.undoable
    val canChangePlan = taken == 0 && !ui.capturing

    // Before the first shot the plan follows the settings: a new session, the same camera.
    LaunchedEffect(settings.planKey(), canChangePlan) {
        if (canChangePlan && settings.planKey() != sessionKey) sessionKey = settings.planKey()
    }
    DisposableEffect(session) {
        onDispose {
            val id = session.info?.id
            val empty = session.info?.session?.frames.isNullOrEmpty()
            session.close()
            // A sphere is never continued: one with no photos, or thrown away, goes.
            if (id != null && (empty || discard)) graph.store.delete(id)
        }
    }
    DisposableEffect(Unit) {
        onDispose {
            rig?.stopAutopilot()
            camera.release()
        }
    }
    LaunchedEffect(spec, session) {
        val s = spec ?: return@LaunchedEffect
        withContext(Dispatchers.Default) { session.begin(s) }
        if (launch.autopilot && rig != null) {
            rig.startAutopilot({ session.unfilled() }, { session.ui.value.orientation }) {
                scope.launch {
                    val id = session.info?.id ?: return@launch
                    nav.replace(Screen.Viewer(id, Screen.nextVisit()))
                }
            }
        }
    }
    // A shot: a tick, and the frame blinks white.
    val flash = remember { Animatable(0f) }
    LaunchedEffect(session) {
        session.captured.collect {
            haptics.performHapticFeedback(HapticFeedbackType.Confirm)
            launch {
                flash.snapTo(0.32f)
                flash.animateTo(0f, tween(320, easing = FastOutSlowInEasing))
            }
        }
    }
    // Done waits for a photo in flight, so it is not lost.
    var finishing by remember { mutableStateOf(false) }
    LaunchedEffect(finishing, ui.capturing) {
        if (finishing && !ui.capturing) session.info?.id?.let { nav.replace(Screen.Viewer(it, Screen.nextVisit())) }
    }
    fun done() {
        rig?.stopAutopilot()
        session.finishUp()
        finishing = true
    }
    fun close() {
        if (taken == 0) nav.back() else confirmClose = true
    }
    BackHandler { if (confirmClose) confirmClose = false else close() }

    if (!orientation.available) {
        Blocked(
            "This device has no rotation sensor, so it cannot guide a capture. Turn on the simulated camera in Settings to try the app.",
            onBack = { nav.back() },
        )
        return
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        camera.Preview(Modifier.fillMaxSize())
        val k = spec?.intrinsics
        if (k != null) {
            CaptureOverlay(
                ui, session.targets, session.unfilled(), k,
                viewOrientation = { camera.previewTimeNs?.let { session.orientationAt(it) } },
                Modifier.fillMaxSize(),
            )
        }
        Box(Modifier.fillMaxSize().graphicsLayer { alpha = flash.value }.background(Color.White))

        // Top: close, and what the camera is locked to.
        Row(
            Modifier.fillMaxWidth().safeTop().padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            GlassIconButton(Glyph.Close, "Close") { close() }
            Spacer(Modifier.weight(1f))
            if (camera.isSimulated) {
                GlassChip { Text("SIM", style = Type.chip, color = c.accentInk) }
                Spacer(Modifier.width(8.dp))
            }
            AnimatedVisibility(
                ui.locked != null,
                enter = fadeIn() + expandHorizontally(Motion.bouncy(), expandFrom = Alignment.End),
                exit = fadeOut() + shrinkHorizontally(Motion.settled(), shrinkTowards = Alignment.End),
            ) {
                ui.locked?.let { LockedChip(it) }
            }
        }

        Column(Modifier.fillMaxSize().safeDrawingPadding()) {
            Spacer(Modifier.height(64.dp))
            AnimatedVisibility(
                ui.parallaxTip != null,
                enter = slideInVertically(Motion.bouncy()) { -it } + fadeIn(),
                exit = slideOutVertically(Motion.settled()) { -it } + fadeOut(),
            ) {
                ui.parallaxTip?.let { tip ->
                    ParallaxTipCard(tip, session.canRetake(tip), onRetake = { session.retake(tip) }, onDismiss = { session.dismissTip(tip) })
                }
            }
            Spacer(Modifier.weight(1f))
            // The hint, then the drawer.
            Box(Modifier.fillMaxWidth().height(44.dp), contentAlignment = Alignment.Center) {
                val hint = ui.message ?: hintFor(ui, session.totalTargets)
                AnimatedContent(
                    hint,
                    transitionSpec = {
                        (fadeIn(tween(180)) + scaleIn(Motion.bouncy(), initialScale = 0.85f)) togetherWith
                            (fadeOut(tween(120)) + scaleOut(tween(120), targetScale = 0.9f))
                    },
                    label = "hint",
                ) { h ->
                    if (h != null) {
                        GlassChip {
                            Text(h.uppercase(), style = Type.chip, color = if (h == ui.message) c.danger else c.text)
                        }
                    } else Spacer(Modifier.height(36.dp))
                }
            }
            CaptureDrawer(
                ui = ui,
                targets = session.targets,
                total = session.totalTargets,
                intrinsics = k,
                settings = settings,
                expanded = expanded,
                canChangePlan = canChangePlan,
                canFinish = (session.info?.session?.frames?.size ?: 0) >= 2,
                onExpand = { expanded = it },
                onUndo = { session.undoLast() },
                onDone = { done() },
                update = { f -> graph.settings.update(f) },
            )
        }

        Iris()

        Scrim(showOnboarding || confirmClose) { confirmClose = false }
        CenterCard(showOnboarding) {
            Onboarding {
                showOnboarding = false
                graph.settings.update { it.copy(onboardingSeen = true) }
            }
        }
        BottomCard(confirmClose) {
            StopSheet(
                shots = taken,
                canStitch = (session.info?.session?.frames?.size ?: 0) >= 2,
                onStitch = { confirmClose = false; done() },
                onDiscard = { confirmClose = false; discard = true; nav.back() },
                onKeep = { confirmClose = false },
            )
        }
    }
}

/** The camera opens like an iris, from where the New sphere button was. */
@Composable
private fun Iris() {
    val open = remember { Animatable(0f) }
    LaunchedEffect(Unit) { open.animateTo(1f, tween(620, easing = FastOutSlowInEasing)) }
    if (open.value >= 1f) return
    Canvas(Modifier.fillMaxSize()) {
        val center = Offset(size.width / 2, size.height - 70.dp.toPx())
        val far = hypot(size.width.toDouble(), size.height.toDouble()).toFloat()
        val r = far * open.value
        val path = Path().apply {
            fillType = PathFillType.EvenOdd
            addRect(androidx.compose.ui.geometry.Rect(0f, 0f, size.width, size.height))
            addOval(androidx.compose.ui.geometry.Rect(center, r))
        }
        drawPath(path, Color.Black)
        // A lime rim on the opening.
        if (r > 0f) drawCircle(Lime.copy(alpha = (1f - open.value) * 0.9f), r, center, style = Stroke(3.dp.toPx()))
    }
}

@Composable
private fun LockedChip(l: LockedCamera) {
    val c = on
    val parts = buildList {
        if (l.adaptiveExposure) add("AUTO EXP")
        else {
            l.exposureS?.let { add(formatExposure(it)) }
            l.iso?.let { add("ISO${kotlin.math.round(it).toInt()}") }
        }
        l.focusDiopters?.let { add(formatFocus(it)) }
        add("WB")
    }
    GlassChip {
        GlyphIcon(Glyph.Lock, c.text, Modifier.size(12.dp))
        Text(parts.joinToString("  "), style = Type.chip, color = c.text, maxLines = 1)
    }
}

private fun formatExposure(s: Double): String =
    if (s >= 0.3) "${kotlin.math.round(s * 10) / 10}S" else "1/${kotlin.math.round(1 / s).toInt()}"

private fun formatFocus(diopters: Double): String {
    if (diopters < 0.05) return "∞"
    val m = 1 / diopters
    return if (m < 1) "${kotlin.math.round(m * 100).toInt()}CM" else "${kotlin.math.round(m * 10) / 10}M"
}

private fun hintFor(ui: CaptureUiState, total: Int): String? {
    val g = ui.guide ?: return null
    if (g.nearest == null) return if (total > 0) "All $total taken · tap Done" else null
    if (ui.capturing) return null
    if (!g.rollOk) return "Turn the phone upright"
    if (!g.steady && g.errorRad < 6 * PI / 180) return "Hold still"
    g.countdownS?.let { return "Hold still" }
    return null
}

/**
 * The drawer: the settings as short tokens, the map of every target, Undo, the count and Done.
 * Pull it up (or tap the tokens) and the tokens become controls.
 */
@Composable
private fun CaptureDrawer(
    ui: CaptureUiState,
    targets: List<GuideTarget>,
    total: Int,
    intrinsics: Intrinsics?,
    settings: Settings,
    expanded: Boolean,
    canChangePlan: Boolean,
    canFinish: Boolean,
    onExpand: (Boolean) -> Unit,
    onUndo: () -> Unit,
    onDone: () -> Unit,
    update: ((Settings) -> Settings) -> Unit,
) {
    val c = on
    var drag by remember { mutableStateOf(0f) }
    val dragState = rememberDraggableState { d -> drag += d }
    // The drawer rises with the screen.
    val enter = remember { Animatable(0f) }
    LaunchedEffect(Unit) {
        delay(180)
        enter.animateTo(1f, Motion.bouncy())
    }
    Column(
        Modifier.fillMaxWidth().padding(8.dp).safeBottom()
            .graphicsLayer { translationY = (1f - enter.value) * 420f }
            .glass(c, RoundedCornerShape(36.dp), strong = expanded)
            .draggable(
                dragState, Orientation.Vertical,
                onDragStarted = { drag = 0f },
                onDragStopped = { v ->
                    if (drag < -24f || v < -600f) onExpand(true)
                    else if (drag > 24f || v > 600f) onExpand(false)
                },
            )
            .padding(start = 14.dp, end = 14.dp, top = 8.dp, bottom = 14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            Modifier.align(Alignment.CenterHorizontally).width(56.dp).height(16.dp).pressable { onExpand(!expanded) },
            contentAlignment = Alignment.Center,
        ) { Box(Modifier.width(36.dp).height(5.dp).clip(CircleShape).background(c.handle)) }

        AnimatedContent(
            expanded,
            transitionSpec = {
                (fadeIn(tween(220, delayMillis = 60)) + slideInVertically(Motion.bouncy()) { if (targetState) it / 6 else -it / 6 }) togetherWith
                    fadeOut(tween(120)) using SizeTransform(clip = false) { _, _ -> Motion.bouncy() }
            },
            label = "drawer",
        ) { open ->
            if (open) DrawerSettings(settings, canChangePlan, onCollapse = { onExpand(false) }, update = update)
            else Tokens(settings) { onExpand(true) }
        }

        PlanMap(ui, targets, intrinsics, Modifier.fillMaxWidth().height(if (expanded) 64.dp else 84.dp))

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

@Composable
private fun Tokens(settings: Settings, onClick: () -> Unit) {
    val c = on
    Row(
        Modifier.fillMaxWidth().pressable(onClick = onClick),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        val tokens = listOf(
            if (settings.outputWidth >= 16384) "16K" else "8K",
            if (settings.highQuality) "HQ" else "STD",
            if (settings.adaptiveExposure) "AE AUTO" else "AE LOCK",
            "DOWN ${settings.nadirShots}",
        )
        for (t in tokens) {
            Box(Modifier.height(26.dp).clip(CircleShape).background(c.chip).padding(horizontal = 9.dp), contentAlignment = Alignment.Center) {
                Text(t, style = Type.chip, color = c.text, maxLines = 1)
            }
        }
        Spacer(Modifier.weight(1f))
        GlyphIcon(Glyph.ChevronUp, c.text, Modifier.size(16.dp), "Capture settings")
    }
}

@Composable
private fun DrawerSettings(settings: Settings, canChangePlan: Boolean, onCollapse: () -> Unit, update: ((Settings) -> Settings) -> Unit) {
    val c = on
    // 16K needs roughly 4x the memory of 8K; only offer it where that is comfortable.
    val canDo16k = remember { Platform.totalMemoryBytes() >= 7L * 1024 * 1024 * 1024 }
    val atFirstShot = if (canChangePlan) null else "Set at the first shot"
    Column {
        Row(Modifier.fillMaxWidth().pressable(onClick = onCollapse), verticalAlignment = Alignment.CenterVertically) {
            Label("Capture settings", Modifier.weight(1f))
            GlyphIcon(Glyph.ChevronDown, c.muted, Modifier.size(16.dp))
        }
        Spacer(Modifier.height(4.dp))
        SettingLine("Size", if (canDo16k) null else "16K needs 8 GB of memory") {
            Segmented(listOf(8192, 16384), settings.outputWidth, { if (it == 8192) "8K" else "16K" },
                Modifier.width(segmentedWidth(2)), optionEnabled = { it == 8192 || canDo16k }) { v -> update { it.copy(outputWidth = v) } }
        }
        Hairline(Modifier.fillMaxWidth())
        SettingLine("Stitch", null) {
            Segmented(listOf(false, true), settings.highQuality, { if (it) "HIGH" else "STD" },
                Modifier.width(segmentedWidth(2, 56.dp))) { v -> update { it.copy(highQuality = v) } }
        }
        Hairline(Modifier.fillMaxWidth())
        SettingLine("Exposure", atFirstShot) {
            Segmented(listOf(false, true), settings.adaptiveExposure, { if (it) "AUTO" else "LOCK" },
                Modifier.width(segmentedWidth(2, 56.dp)), enabled = canChangePlan) { v -> update { it.copy(adaptiveExposure = v) } }
        }
        Hairline(Modifier.fillMaxWidth())
        SettingLine("Shots straight down", atFirstShot) {
            Segmented(listOf(0, 1, 2), settings.nadirShots, { it.toString() },
                Modifier.width(segmentedWidth(3, 40.dp)), enabled = canChangePlan) { v -> update { it.copy(nadirShots = v) } }
        }
        Hairline(Modifier.fillMaxWidth())
        SettingLine("Overlap", atFirstShot) {
            Segmented(listOf(0.25, 0.3, 0.4), settings.overlap, { "${(it * 100).toInt()}%" },
                Modifier.width(segmentedWidth(3, 48.dp)), enabled = canChangePlan) { v -> update { it.copy(overlap = v) } }
        }
    }
}

@Composable
fun SettingLine(title: String, note: String?, control: @Composable () -> Unit) {
    val c = on
    Row(Modifier.fillMaxWidth().height(if (note != null) 58.dp else 48.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = Type.body, color = c.text)
            if (note != null) Text(note, style = Type.bodySmall.copy(fontSize = Type.label.fontSize), color = c.muted)
        }
        control()
    }
}

/**
 * Every target where it is on the sphere (an equirectangular map: one at each pole, the most on
 * the horizon, as the plan made them), the camera's view as a frame, and the next target
 * breathing. A new shot pops its dot and sends out a ring.
 */
@Composable
private fun PlanMap(ui: CaptureUiState, targets: List<GuideTarget>, k: Intrinsics?, modifier: Modifier) {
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
    val nextIndex = ui.guide?.nearest?.index
    val q = ui.orientation
    Canvas(modifier) {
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

/**
 * Near and far things did not line up between two shots. Stays a while, then
 * goes; Retake while the shot is still the last one.
 */
@Composable
private fun ParallaxTipCard(tip: ParallaxTip, canRetake: Boolean, onRetake: () -> Unit, onDismiss: () -> Unit) {
    val c = on
    LaunchedEffect(tip) {
        delay(12_000)
        onDismiss()
    }
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp).glass(c, RoundedCornerShape(24.dp), strong = true).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text("Shots ${tip.other} and ${tip.frame} don't line up", style = Type.button, color = c.warn)
        Text(
            "Near things moved against far ones by ${kotlin.math.round(tip.degrees * 10) / 10}°: the phone moved " +
                "instead of turning. Keep the camera in one spot and turn the phone around it.",
            style = Type.bodySmall, color = c.text,
        )
        Row(Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
            ChipButton("OK", onClick = onDismiss)
            if (canRetake) AccentButton("Retake ${tip.frame}", height = 46.dp, onClick = onRetake)
        }
    }
}

@Composable
private fun Onboarding(onDone: () -> Unit) {
    val c = on
    Column(
        Modifier.padding(24.dp).glass(c, RoundedCornerShape(32.dp), strong = true).padding(22.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        SpinningGlobe(Modifier.size(64.dp).align(Alignment.CenterHorizontally))
        Text("Turn the phone around the camera", style = Type.button.copy(fontSize = Type.title.fontSize * 0.7f), color = c.text)
        Text(
            "Stand in one spot and turn the phone around its lens, not around yourself. Put the crosshair on each " +
                "dot and hold still: the photo takes itself. Tap Done whenever you have enough.",
            style = Type.bodySmall, color = c.muted,
        )
        AccentButton("Got it", Modifier.fillMaxWidth(), height = 50.dp, onClick = onDone)
    }
}

@Composable
private fun StopSheet(shots: Int, canStitch: Boolean, onStitch: () -> Unit, onDiscard: () -> Unit, onKeep: () -> Unit) {
    val c = on
    Column(
        Modifier.fillMaxWidth().padding(8.dp).safeBottom()
            .glass(c, RoundedCornerShape(32.dp), strong = true).padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text("Stop this sphere?", style = Type.button, color = c.text)
        Text(
            "$shots ${if (shots == 1) "photo" else "photos"} so far. " +
                if (canStitch) "Stitch what you have, or throw it away." else "One photo is not enough to stitch.",
            style = Type.bodySmall, color = c.muted,
        )
        if (canStitch) AccentButton("Stitch $shots photos", Modifier.fillMaxWidth(), height = 50.dp, onClick = onStitch)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ChipButton("Keep shooting", Modifier.weight(1f), onClick = onKeep)
            DangerChip("Discard", Modifier.weight(1f), onClick = onDiscard)
        }
    }
}

@Composable
private fun DangerChip(text: String, modifier: Modifier, onClick: () -> Unit) {
    val c = on
    Box(
        modifier.height(46.dp).clip(CircleShape).background(c.danger.copy(alpha = 0.14f)).pressable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { Text(text, style = Type.body, color = c.danger) }
}

/** A dimmed backdrop that closes what is over it. */
@Composable
fun Scrim(visible: Boolean, onDismiss: () -> Unit) {
    AnimatedVisibility(visible, enter = fadeIn(tween(200)), exit = fadeOut(tween(220))) {
        Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.38f)).pressable(onClick = onDismiss))
    }
}

@Composable
fun CenterCard(visible: Boolean, content: @Composable () -> Unit) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        AnimatedVisibility(
            visible,
            enter = fadeIn(tween(200)) + scaleIn(Motion.bouncy(), initialScale = 0.86f),
            exit = fadeOut(tween(160)) + scaleOut(tween(160), targetScale = 0.94f),
        ) { content() }
    }
}

@Composable
fun BottomCard(visible: Boolean, content: @Composable () -> Unit) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
        AnimatedVisibility(
            visible,
            enter = slideInVertically(Motion.bouncy()) { it } + fadeIn(),
            exit = slideOutVertically(Motion.settled()) { it } + fadeOut(),
        ) { content() }
    }
}

/** A screen that cannot go on: why, and the way out. */
@Composable
fun Blocked(text: String, action: Pair<String, () -> Unit>? = null, onBack: () -> Unit) {
    val c = on
    Column(
        Modifier.fillMaxSize().background(c.background).safeDrawingPadding().padding(28.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        SpinningGlobe(Modifier.size(96.dp))
        Text(text, style = Type.body, color = c.text, textAlign = TextAlign.Center)
        action?.let { (label, run) -> AccentButton(label, height = 50.dp, onClick = run) }
        ChipButton("Back", glyph = Glyph.Back, onClick = onBack)
    }
}
