package com.saschah.opennodal.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.saschah.opennodal.math.DEG
import com.saschah.opennodal.math.Mat3
import com.saschah.opennodal.math.Vec3
import com.saschah.opennodal.math.cameraForYawPitch
import com.saschah.opennodal.platform.LaunchOptions
import com.saschah.opennodal.platform.Platform
import com.saschah.opennodal.platform.decodeImageFile
import com.saschah.opennodal.platform.hasPanoramaViewer
import com.saschah.opennodal.platform.openInPanoramaViewer
import com.saschah.opennodal.platform.saveToGallery
import com.saschah.opennodal.platform.shareImage
import com.saschah.opennodal.session.StitchReport
import com.saschah.opennodal.session.exists
import com.saschah.opennodal.stitch.StitchJobState
import com.saschah.opennodal.stitch.StitchJobs
import com.saschah.opennodal.stitch.StitchPhase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.tan

/** Cube-face order and direction maps, as docs/SESSION-FORMAT.md "Cube faces". */
private val FACE_NAMES = listOf("px", "nx", "py", "ny", "pz", "nz")

/** Continuous face pixel (x, y, 1) -> world direction, for a face of [n] pixels. */
private fun faceMatrix(face: Int, n: Int): Mat3 {
    val a = 2.0 / n
    val m = when (face) {
        0 -> doubleArrayOf(0.0, 0.0, 1.0, -a, 0.0, 1.0, 0.0, -a, 1.0)     // ( 1, -s, -t)
        1 -> doubleArrayOf(0.0, 0.0, -1.0, a, 0.0, -1.0, 0.0, -a, 1.0)    // (-1,  s, -t)
        2 -> doubleArrayOf(a, 0.0, -1.0, 0.0, 0.0, 1.0, 0.0, -a, 1.0)     // ( s,  1, -t)
        3 -> doubleArrayOf(-a, 0.0, 1.0, 0.0, 0.0, -1.0, 0.0, -a, 1.0)    // (-s, -1, -t)
        4 -> doubleArrayOf(a, 0.0, -1.0, 0.0, a, -1.0, 0.0, 0.0, 1.0)     // ( s,  t,  1)
        else -> doubleArrayOf(a, 0.0, -1.0, 0.0, -a, 1.0, 0.0, 0.0, -1.0) // ( s, -t, -1)
    }
    return Mat3(m)
}

private class Faces(val images: List<ImageBitmap>, val full: Boolean)

private const val REST_FOV = 75.0
private const val MIN_FOV = 25.0
private const val MAX_FOV = 110.0

@Composable
fun ViewerScreen(graph: AppGraph, nav: Navigator, screen: Screen.Viewer, launch: LaunchOptions) {
    val c = on
    val sessionId = screen.sessionId
    val info = remember(sessionId) { graph.store.load(sessionId) }
    val hasPhotos = remember(sessionId) { info?.hasPhotos == true }
    val settings by graph.settings.settings.collectAsState()
    val job by StitchJobs.flow.collectAsState()
    val st = job?.takeIf { it.sessionId == sessionId }
    val viewVersion = st?.viewVersion ?: 0
    val scope = rememberCoroutineScope()

    // Opened from Done: this visit stitches, once.
    LaunchedEffect(screen.stitchVisit) {
        val visit = screen.stitchVisit ?: return@LaunchedEffect
        val s = info ?: return@LaunchedEffect
        StitchJobs.startForVisit(visit, graph.core, graph.store, s, settings.outputWidth,
            previewOnly = launch.previewOnly, highQuality = settings.highQuality)
    }

    var faces by remember { mutableStateOf<Faces?>(null) }
    // The faces being replaced (the preview, by full resolution) fade out over the new ones.
    var outgoing by remember { mutableStateOf<Faces?>(null) }
    val handover = remember { Animatable(0f) }
    var stitchedWith by remember { mutableStateOf<String?>(null) }
    var report by remember { mutableStateOf<StitchReport?>(null) }
    LaunchedEffect(sessionId, viewVersion) {
        val s = info ?: return@LaunchedEffect
        val loaded = withContext(Dispatchers.Default) {
            graph.store.prepareViewDir(s)
            val full = s.viewDir / "full_"
            val prev = s.viewDir / "preview_"
            fun have(prefix: okio.Path) = FACE_NAMES.all { (prefix.parent!! / (prefix.name + it + ".jpg")).exists() }
            // A pano without faces (made before this viewer, or elsewhere): make them now.
            if (!have(full) && s.panoPath.exists()) graph.core.equirectToCube(s.panoPath.toString(), StitchJobs.FULL_FACE, full.toString())
            if (!have(full) && !have(prev) && s.previewPath.exists()) {
                graph.core.equirectToCube(s.previewPath.toString(), StitchJobs.PREVIEW_FACE, prev.toString())
            }
            val prefix = if (have(full)) full else if (have(prev)) prev else null
            prefix?.let { p ->
                val imgs = FACE_NAMES.mapNotNull { decodeImageFile((p.parent!! / (p.name + it + ".jpg")).toString(), 4096) }
                if (imgs.size == 6) Faces(imgs, p == full) else null
            }
        }
        if (loaded != null && (faces == null || loaded.full != faces?.full)) {
            val old = faces
            if (old != null) {
                outgoing = old
                handover.snapTo(1f)
            }
            faces = loaded
            if (old != null) {
                handover.animateTo(0f, tween(900, easing = FastOutSlowInEasing))
                outgoing = null
            }
        }
        stitchedWith = withContext(Dispatchers.Default) { graph.store.stitchedWith(s) }
        report = withContext(Dispatchers.Default) { graph.store.readText(s.reportPath)?.let { StitchReport.parse(it) } }
    }

    var status by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(status) {
        if (status != null) {
            delay(2600)
            status = null
        }
    }
    // The autopilot ends by saving the full-resolution result, so the gallery
    // path is exercised from the command line too.
    var autoSaved by remember { mutableStateOf(false) }
    LaunchedEffect(faces?.full) {
        val s = info ?: return@LaunchedEffect
        if (launch.autopilot && !autoSaved && faces?.full == true && s.panoPath.exists()) {
            autoSaved = true
            val err = saveToGallery(s.panoPath.toString(), "OpenNodal_${s.id}.jpg")
            status = err ?: "Saved to Photos"
            Platform.log("Viewer", "autopilot save: ${err ?: "ok"}")
        }
    }

    // Where the user has turned the view to.
    var yaw by remember { mutableStateOf(0.0) }
    var pitch by remember { mutableStateOf(0.0) }
    var fov by remember { mutableStateOf(REST_FOV) }
    // The entrance: from looking down at the ground, wide, the view swings up to the horizon.
    val intro = remember { Animatable(0f) }
    var touched by remember { mutableStateOf(false) }
    var chrome by remember { mutableStateOf(true) }
    var showInfo by remember { mutableStateOf(false) }
    var fling by remember { mutableStateOf<Job?>(null) }
    LaunchedEffect(faces != null) {
        if (faces != null && intro.value == 0f) intro.animateTo(1f, tween(1700, easing = FastOutSlowInEasing))
    }
    // Until touched, the sphere turns slowly by itself.
    LaunchedEffect(faces != null, touched) {
        if (faces == null || touched) return@LaunchedEffect
        var last = 0L
        while (isActive) {
            withFrameNanos { t ->
                if (last != 0L && intro.value >= 0.6f) yaw += (t - last) / 1e9 * 3.0 * DEG
                last = t
            }
        }
    }

    Box(
        Modifier.fillMaxSize()
            .sharedSphere("open-$sessionId", LocalScreenScope.current)
            .background(Color.Black),
    ) {
        val f = faces
        if (f != null) {
            Canvas(
                Modifier.fillMaxSize()
                    .pointerInput(Unit) {
                        detectTapGestures(
                            onTap = { chrome = !chrome },
                            onDoubleTap = {
                                touched = true
                                val target = if (fov > 55.0) 42.0 else REST_FOV
                                scope.launch {
                                    val from = fov
                                    val a = Animatable(0f)
                                    a.animateTo(1f, Motion.settled()) { fov = from + (target - from) * value }
                                }
                            },
                        )
                    }
                    .pointerInput(Unit) {
                        awaitEachGesture {
                            awaitFirstDown(requireUnconsumed = false)
                            touched = true
                            fling?.cancel()
                            val tracker = VelocityTracker()
                            var multi = false
                            do {
                                val event = awaitPointerEvent()
                                val zoom = event.calculateZoom()
                                val pan = event.calculatePan()
                                if (event.changes.size > 1) multi = true
                                fov = (fov / zoom).coerceIn(MIN_FOV, MAX_FOV)
                                val degPerPx = fov / size.width
                                yaw -= pan.x * degPerPx * DEG
                                pitch = (pitch + pan.y * degPerPx * DEG).coerceIn(-PI / 2, PI / 2)
                                event.changes.firstOrNull()?.let { tracker.addPosition(it.uptimeMillis, it.position) }
                                event.changes.forEach { if (it.positionChanged()) it.consume() }
                            } while (event.changes.any { it.pressed })
                            if (!multi) {
                                // Let go with speed and the sphere keeps turning, slowing like a globe.
                                val v = tracker.calculateVelocity()
                                var vx = v.x.toDouble()
                                var vy = v.y.toDouble()
                                val width = size.width
                                fling = scope.launch {
                                    var last = 0L
                                    while (isActive && (abs(vx) > 8 || abs(vy) > 8)) {
                                        withFrameNanos { t ->
                                            if (last != 0L) {
                                                val dt = (t - last) / 1e9
                                                val degPerPx = fov / width
                                                yaw -= vx * dt * degPerPx * DEG
                                                pitch = (pitch + vy * dt * degPerPx * DEG).coerceIn(-PI / 2, PI / 2)
                                                val k = exp(-dt * 3.2)
                                                vx *= k
                                                vy *= k
                                            }
                                            last = t
                                        }
                                    }
                                }
                            }
                        }
                    },
            ) {
                val i = intro.value.toDouble()
                val vYaw = yaw - (1 - i) * 70 * DEG
                val vPitch = (pitch - (1 - i) * 72 * DEG).coerceIn(-PI / 2, PI / 2)
                val vFov = (fov + (1 - i) * 40).coerceAtMost(118.0)
                drawCube(f.images, vYaw, vPitch, vFov)
                outgoing?.let { old -> drawCube(old.images, vYaw, vPitch, vFov, handover.value) }
            }
        } else {
            Developing(info != null, st, onStitch = {
                info?.let { StitchJobs.start(graph.core, graph.store, it, settings.outputWidth, highQuality = settings.highQuality) }
            })
        }

        // Top: back, what this is, details.
        AnimatedVisibility(
            chrome, Modifier.align(Alignment.TopCenter),
            enter = slideInVertically(Motion.bouncy()) { -it } + fadeIn(),
            exit = slideOutVertically(Motion.settled()) { -it } + fadeOut(),
        ) {
            Row(
                Modifier.fillMaxWidth().safeTop().padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                GlassIconButton(Glyph.Back, "Back") { nav.back() }
                Spacer(Modifier.weight(1f))
                val running = st?.running == true && faces != null
                GlassChip(Modifier.pressable { showInfo = true }) {
                    if (running) {
                        val p by animateFloatAsState(st?.overall() ?: 0f, Motion.settled(), label = "chipRing")
                        ProgressRing(p, Modifier.size(16.dp), width = 2f)
                        Text("FULL RES ${(p * 100).toInt()}%", style = Type.chip, color = c.text)
                    } else {
                        val t = remember(sessionId) { info?.let { localTimeOf(it.session.created, it.id) } }
                        Text(compactTime(t), style = Type.chip, color = c.text)
                        report?.output?.let { o -> if (o.width > 0) Text("${o.width}×${o.height}", style = Type.chip, color = c.muted) }
                    }
                    GlyphIcon(Glyph.Info, c.muted, Modifier.size(14.dp))
                }
            }
        }

        // The toast.
        Box(Modifier.fillMaxSize().safeTop().padding(top = 70.dp), contentAlignment = Alignment.TopCenter) {
            var last by remember { mutableStateOf("") }
            status?.let { last = it }
            AnimatedVisibility(
                status != null,
                enter = slideInVertically(Motion.bouncy()) { -it * 2 } + fadeIn(),
                exit = slideOutVertically(Motion.settled()) { -it * 2 } + fadeOut(),
            ) {
                GlassChip { Text(last, style = Type.chip, color = c.text) }
            }
        }

        // Bottom: photos, save, open elsewhere, share.
        val pano = info?.let { if (it.panoPath.exists()) it.panoPath else if (it.previewPath.exists()) it.previewPath else null }
        AnimatedVisibility(
            chrome && faces != null, Modifier.align(Alignment.BottomCenter),
            enter = slideInVertically(Motion.bouncy()) { it } + fadeIn(),
            exit = slideOutVertically(Motion.settled()) { it } + fadeOut(),
        ) {
            Row(
                Modifier.fillMaxWidth().padding(8.dp).safeBottom()
                    .glass(c, RoundedCornerShape(38.dp)).padding(10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (hasPhotos) ChipIconButton(Glyph.Grid, "Photos", size = 56.dp) { nav.push(Screen.Frames(sessionId)) }
                ChipIconButton(Glyph.Save, "Save to Photos", size = 56.dp, enabled = pano != null) {
                    val p = pano ?: return@ChipIconButton
                    scope.launch { status = saveToGallery(p.toString(), "OpenNodal_$sessionId.jpg") ?: "Saved to Photos" }
                }
                if (hasPanoramaViewer) {
                    ChipIconButton(Glyph.Globe, "Open in viewer", size = 56.dp, enabled = pano != null) {
                        val p = pano ?: return@ChipIconButton
                        scope.launch { status = openInPanoramaViewer(p.toString(), "OpenNodal_$sessionId.jpg") }
                    }
                }
                AccentButton("Share", Modifier.weight(1f), glyph = Glyph.Share, enabled = pano != null) {
                    pano?.let { shareImage(it.toString()) }
                }
            }
        }

        Scrim(showInfo) { showInfo = false }
        BottomCard(showInfo, onDismiss = { showInfo = false }, scrolls = true) {
            DetailsSheet((info?.session?.frames?.size ?: 0).toString() + if (hasPhotos) "" else ", deleted", report, stitchedWith, st?.running == true,
                onCancel = { StitchJobs.cancel() }, onClose = { showInfo = false })
        }
    }
}

/** While there is nothing to look at yet: the stitch counting up, or the way to start one. */
@Composable
private fun Developing(exists: Boolean, st: StitchJobState?, onStitch: () -> Unit) {
    Column(
        Modifier.fillMaxSize().padding(36.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        val state = when {
            !exists -> "missing"
            st?.running == true -> "running"
            st?.phase == StitchPhase.FAILED -> "failed"
            else -> "idle"
        }
        AnimatedContent(state, transitionSpec = { fadeIn(tween(300)) togetherWith fadeOut(tween(200)) }, label = "developing") { s ->
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(18.dp)) {
                when (s) {
                    "running" -> {
                        val p by animateFloatAsState(st?.overall() ?: 0f, Motion.settled(), label = "devRing")
                        // The ring closes as the sphere does: done, it is the logo.
                        CompositionLocalProvider(LocalOn provides DarkOn) { Logo(Modifier.size(156.dp)) { p } }
                        Text("${(p * 100).toInt()}%", style = Type.number, color = Color.White)
                        Label(st?.stage?.ifEmpty { "starting" } ?: "starting", color = Color.White.copy(alpha = 0.6f))
                    }
                    "failed" -> {
                        Text("The stitch failed", style = Type.button, color = Color.White)
                        Text(st?.error ?: "", style = Type.bodySmall, color = Color.White.copy(alpha = 0.6f), textAlign = TextAlign.Center)
                        AccentButton("Try again", glyph = Glyph.Retry, height = 50.dp, onClick = onStitch)
                    }
                    "missing" -> Text("This sphere is gone.", style = Type.body, color = Color.White)
                    else -> {
                        CompositionLocalProvider(LocalOn provides DarkOn) { Logo(Modifier.size(120.dp)) }
                        Text("Not stitched yet", style = Type.button, color = Color.White)
                        AccentButton("Stitch", glyph = Glyph.Sphere, height = 50.dp, onClick = onStitch)
                    }
                }
            }
        }
    }
}

@Composable
private fun DetailsSheet(photos: String, report: StitchReport?, stitchedWith: String?, running: Boolean, onCancel: () -> Unit, onClose: () -> Unit) {
    val c = on
    Column(
        Modifier.fillMaxWidth().padding(8.dp).safeBottom()
            .glass(c, RoundedCornerShape(32.dp), strong = true).padding(start = 18.dp, end = 18.dp, bottom = 18.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        SheetGrip()
        Row(verticalAlignment = Alignment.CenterVertically) {
            Label("Details", Modifier.weight(1f))
            GlyphIcon(Glyph.Close, c.muted, Modifier.size(18.dp).pressable(onClick = onClose), "Close")
        }
        Column(Modifier.height(240.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Detail("Photos", photos)
            report?.output?.let { if (it.width > 0) Detail("Size", "${it.width} × ${it.height}") }
            stitchedWith?.let { Detail("Stitched with", it.removePrefix("OpenNodal ") + if (report?.highQuality == true) ", high quality" else "") }
            report?.intrinsics?.focalPx?.let { Detail("Focal length", "${it.toInt()} px") }
            val flagged = report?.frames?.filter { it.flagged }.orEmpty()
            if (flagged.isNotEmpty()) Detail("Misaligned photos", flagged.joinToString { "${it.index + 1}" })
            if (report != null && report.timingsMs.isNotEmpty()) {
                Hairline(Modifier.fillMaxWidth())
                for ((k, v) in report.timingsMs) Detail(k, "${v.toInt()} ms")
            }
        }
        if (running) ChipButton("Stop stitching", glyph = Glyph.Close, onClick = onCancel)
    }
}

@Composable
private fun Detail(k: String, v: String) {
    val c = on
    Row(Modifier.fillMaxWidth()) {
        Text(k, style = Type.bodySmall, color = c.muted, modifier = Modifier.weight(1f))
        Text(v, style = Type.bodySmall.copy(fontFeatureSettings = "tnum"), color = c.text)
    }
}

private fun DrawScope.drawCube(faces: List<ImageBitmap>, yaw: Double, pitch: Double, hfovDeg: Double, alpha: Float = 1f) {
    val w = size.width.toDouble()
    val h = size.height.toDouble()
    val f = w / 2 / tan(hfovDeg * DEG / 2)
    val k = Mat3(doubleArrayOf(f, 0.0, w / 2, 0.0, f, h / 2, 0.0, 0.0, 1.0))
    val rT = cameraForYawPitch(yaw, pitch).transposed()
    val kr = k * rT
    val cells = 8
    for (face in 0 until 6) {
        val img = faces[face]
        val n = img.width
        val m = faceMatrix(face, n)
        val camFromFace = rT * m
        val hom = kr * m
        val step = n / cells
        for (j in 0 until cells) for (i in 0 until cells) {
            val x0 = i * step
            val y0 = j * step
            val x1 = if (i == cells - 1) n else x0 + step
            val y1 = if (j == cells - 1) n else y0 + step
            // Skip cells reaching behind the viewer; they are never on screen.
            val ok = listOf(x0 to y0, x1 to y0, x1 to y1, x0 to y1).all { (x, y) ->
                val c = camFromFace * Vec3(x.toDouble(), y.toDouble(), 1.0)
                c.z > 0.05 * c.norm
            }
            if (!ok) continue
            // One pixel of overlap hides the hairlines between cells.
            val sx = (x0 - 1).coerceAtLeast(0)
            val sy = (y0 - 1).coerceAtLeast(0)
            val ex = (x1 + 1).coerceAtMost(n)
            val ey = (y1 + 1).coerceAtMost(n)
            drawImageHomography(img, hom, IntOffset(sx, sy), IntSize(ex - sx, ey - sy), alpha)
        }
    }
}
