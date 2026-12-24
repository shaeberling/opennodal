package com.saschah.opennodal.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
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
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.backhandler.BackHandler
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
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
import com.saschah.opennodal.capture.FocalMeter
import com.saschah.opennodal.capture.FocalProgress
import com.saschah.opennodal.capture.measureFocal
import com.saschah.opennodal.settings.LensCheck
import com.saschah.opennodal.capture.CaptureUiState
import com.saschah.opennodal.capture.LockedCamera
import com.saschah.opennodal.capture.ParallaxTip
import com.saschah.opennodal.capture.SimulatedRig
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
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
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
    val session = remember(sessionKey) {
        CaptureSession(graph.core, graph.store, camera, orientation, settings, null, null)
    }
    val spec by camera.spec.collectAsState()
    // The state changes with every motion sample, 200 times a second. What moves with the phone
    // reads [live] while drawing; the screen itself is only composed again when a shot changes it.
    val live = session.ui.collectAsState()
    val ui by remember(session) { session.ui.map { it.still() }.distinctUntilChanged() }.collectAsState(session.ui.value.still())
    val hint by remember(session) {
        session.ui.map { s -> (s.message ?: hintFor(s, session.totalTargets)) to (s.message != null) }.distinctUntilChanged()
    }.collectAsState(null to false)
    val haptics = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    var showOnboarding by remember { mutableStateOf(!settings.onboardingSeen && !launch.autopilot) }
    val drawer = rememberDrawerState()
    var drawerTop by remember { mutableFloatStateOf(Float.MAX_VALUE) }
    var confirmClose by remember { mutableStateOf(false) }
    var discarded by remember { mutableStateOf(false) }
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
            // A sphere is never continued: one with no photos goes. Of a discarded one, what a photo in flight still wrote.
            if (id != null && (empty || discarded)) graph.store.delete(id)
        }
    }
    DisposableEffect(Unit) {
        onDispose {
            rig?.stopAutopilot()
            camera.release()
        }
    }
    // The first time with this camera, its field of view is checked before the targets, which
    // depend on it, are placed.
    var lensReady by remember { mutableStateOf(false) }
    // The session whose targets are there: they are no state, and nothing else may recompose the screen for them.
    var begun by remember { mutableStateOf<CaptureSession?>(null) }
    var measuring by remember { mutableStateOf<FocalProgress?>(null) }
    LaunchedEffect(spec != null, showOnboarding) {
        if (lensReady || showOnboarding) return@LaunchedEffect
        val reported = spec?.intrinsics ?: return@LaunchedEffect
        val lens = camera.lens
        if (lens != null && orientation.available && !launch.autopilot) {
            var check = settings.lensCheck?.takeIf { it.fits(lens) }
            if (check == null) {
                measuring = FocalProgress(0f, false)
                val scale = withContext(Dispatchers.Default) { measureFocal(graph.core, camera, orientation) { measuring = it } }
                measuring = null
                if (scale != null) {
                    check = LensCheck(lens.key, lens.build, FocalMeter.correction(scale), reported.hfovRad * 180 / PI)
                    graph.settings.update { it.copy(lensCheck = check) }
                }
            }
            check?.let { camera.focalScale = it.scale }
        }
        lensReady = true
    }
    LaunchedEffect(spec, session, lensReady) {
        if (!lensReady) return@LaunchedEffect
        // Not [spec]: that may still be the one from before the check.
        val s = camera.spec.value ?: return@LaunchedEffect
        withContext(Dispatchers.Default) { session.begin(s) }
        begun = session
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
    // Done with a hole in the sphere asks first; also only once a photo in flight has landed.
    var asked by remember { mutableStateOf(false) }
    var holes by remember { mutableStateOf(0) }
    LaunchedEffect(asked, ui.capturing) {
        if (!asked || ui.capturing) return@LaunchedEffect
        asked = false
        val left = session.skipped().size
        if (left == 0) finishing = true
        else {
            session.resume()
            holes = left
        }
    }
    LaunchedEffect(ui.skipped) { if (ui.skipped.isEmpty()) holes = 0 }
    fun done() {
        rig?.stopAutopilot()
        session.finishUp()
        asked = true
    }
    // Gone before the gallery lists what there is: this screen itself only goes once it has faded out.
    fun discard() {
        discarded = true
        rig?.stopAutopilot()
        session.close()
        session.info?.id?.let { graph.store.delete(it) }
        nav.back()
    }
    fun close() {
        // With no photo yet; one still in flight goes too.
        if (taken == 0) discard() else confirmClose = true
    }
    BackHandler {
        when {
            holes > 0 -> holes = 0
            confirmClose -> confirmClose = false
            drawer.open -> drawer.set(false)
            else -> close()
        }
    }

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
                live, ui, if (begun === session) session.targets else emptyList(), k,
                viewOrientation = { camera.previewTimeNs?.let { session.orientationAt(it) } },
                quarterTurns = { camera.previewQuarterTurns },
                bottom = { drawerTop },
                Modifier.fillMaxSize(),
            )
        }
        Box(Modifier.fillMaxSize().graphicsLayer { alpha = flash.value }.background(Color.White))
        // With the drawer open, a tap beside it closes it.
        if (drawer.open) {
            Box(Modifier.fillMaxSize().clickable(interactionSource = null, indication = null, onClickLabel = "Close settings") { drawer.set(false) })
        }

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
                AnimatedContent(
                    measuring?.let { measuringHint(it) } ?: hint,
                    transitionSpec = {
                        // Unclipped: the size grows from the last hint's, and would cut this one off.
                        (fadeIn(tween(180)) + scaleIn(Motion.bouncy(), initialScale = 0.85f)) togetherWith
                            (fadeOut(tween(120)) + scaleOut(tween(120), targetScale = 0.9f)) using
                            SizeTransform(clip = false)
                    },
                    contentAlignment = Alignment.Center,
                    label = "hint",
                ) { (h, alarm) ->
                    if (h != null) {
                        GlassChip {
                            Text(h.uppercase(), style = Type.chip, color = if (alarm) c.danger else c.text)
                        }
                    } else Spacer(Modifier.height(36.dp))
                }
            }
            CaptureDrawer(
                ui = ui,
                targets = if (begun === session) session.targets else emptyList(),
                total = if (begun === session) session.totalTargets else 0,
                intrinsics = k,
                settings = settings,
                live = live,
                state = drawer,
                onTop = { drawerTop = it },
                canChangePlan = canChangePlan,
                canFinish = (session.info?.session?.frames?.size ?: 0) >= 2,
                onUndo = { session.undoLast() },
                onDone = { done() },
                update = { f -> graph.settings.update(f) },
            )
        }

        Iris()

        Scrim(showOnboarding || confirmClose || holes > 0) { confirmClose = false; holes = 0 }
        CenterCard(showOnboarding) {
            Onboarding {
                showOnboarding = false
                graph.settings.update { it.copy(onboardingSeen = true) }
            }
        }
        BottomCard(confirmClose, onDismiss = { confirmClose = false }) {
            StopSheet(
                shots = taken,
                canStitch = (session.info?.session?.frames?.size ?: 0) >= 2,
                onStitch = { confirmClose = false; done() },
                onDiscard = { confirmClose = false; discard() },
                onKeep = { confirmClose = false },
            )
        }
        BottomCard(holes > 0, onDismiss = { holes = 0 }) {
            // Its words stay while it slides away.
            val n = remember { holes }
            HoleSheet(n, onTake = { holes = 0 }, onFinish = { holes = 0; session.finishUp(); finishing = true })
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

/** Without what moves with the phone. */
private fun CaptureUiState.still() = copy(guide = null, orientation = null)

private fun measuringHint(p: FocalProgress): Pair<String?, Boolean> =
    if (p.tooFast) "Turn slower" to false
    else (if (p.done == 0f) "Turn slowly in a circle" else "Checking the lens · ${(p.done * 10).toInt() * 10}%") to false

private fun hintFor(ui: CaptureUiState, total: Int): String? {
    val g = ui.guide ?: return null
    if (g.nearest == null) return if (total > 0) "All $total taken · tap Done" else null
    if (ui.capturing) return null
    if (!g.rollOk) return "Turn the phone upright"
    if (!g.steady && g.errorRad < 6 * PI / 180) return "Hold still"
    g.countdownS?.let { return "Hold still" }
    if (g.skipped && g.errorRad > 6 * PI / 180) return "You skipped one · follow the arrow"
    return null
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
        Logo(Modifier.size(76.dp).align(Alignment.CenterHorizontally))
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
            .glass(c, RoundedCornerShape(32.dp), strong = true).padding(start = 18.dp, end = 18.dp, bottom = 18.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        SheetGrip()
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

/** Done, but a target between photos was left out. */
@Composable
private fun HoleSheet(count: Int, onTake: () -> Unit, onFinish: () -> Unit) {
    val c = on
    val one = count == 1
    Column(
        Modifier.fillMaxWidth().padding(8.dp).safeBottom()
            .glass(c, RoundedCornerShape(32.dp), strong = true).padding(start = 18.dp, end = 18.dp, bottom = 18.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        SheetGrip()
        Text(if (one) "1 photo missing" else "$count photos missing", style = Type.button, color = c.warn)
        Text(
            (if (one) "It was left out between two others and leaves" else "They were left out between others and leave") +
                " a hole in your sphere. Follow the arrow to take ${if (one) "it" else "them"}.",
            style = Type.bodySmall, color = c.text,
        )
        AccentButton(if (one) "Take it" else "Take them", Modifier.fillMaxWidth(), height = 50.dp, onClick = onTake)
        ChipButton("Finish anyway", Modifier.fillMaxWidth(), onClick = onFinish)
    }
}

@Composable
internal fun DangerChip(text: String, modifier: Modifier, onClick: () -> Unit) {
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
fun BottomCard(visible: Boolean, onDismiss: () -> Unit, scrolls: Boolean = false, content: @Composable () -> Unit) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
        AnimatedVisibility(
            visible,
            enter = slideInVertically(Motion.bouncy()) { it } + fadeIn(),
            exit = slideOutVertically(Motion.settled()) { it } + fadeOut(),
        ) { PullAway(onDismiss, everywhere = !scrolls, content) }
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
        Logo(Modifier.size(104.dp))
        Text(text, style = Type.body, color = c.text, textAlign = TextAlign.Center)
        action?.let { (label, run) -> AccentButton(label, height = 50.dp, onClick = run) }
        ChipButton("Back", glyph = Glyph.Back, onClick = onBack)
    }
}
