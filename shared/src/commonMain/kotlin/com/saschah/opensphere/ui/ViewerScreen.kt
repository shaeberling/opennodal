package com.saschah.opensphere.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.saschah.opensphere.math.DEG
import com.saschah.opensphere.math.Mat3
import com.saschah.opensphere.math.Vec3
import com.saschah.opensphere.math.cameraForYawPitch
import com.saschah.opensphere.platform.decodeImageFile
import com.saschah.opensphere.platform.hasPanoramaViewer
import com.saschah.opensphere.platform.openInPanoramaViewer
import com.saschah.opensphere.platform.saveToGallery
import com.saschah.opensphere.platform.shareImage
import com.saschah.opensphere.session.exists
import com.saschah.opensphere.stitch.StitchJobs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.PI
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

@Composable
fun ViewerScreen(graph: AppGraph, nav: Navigator, sessionId: String, autoSave: Boolean = false) {
    val info = remember(sessionId) { graph.store.load(sessionId) }
    val job by StitchJobs.flow.collectAsState()
    val viewVersion = job?.takeIf { it.sessionId == sessionId }?.viewVersion ?: 0
    var faces by remember { mutableStateOf<List<ImageBitmap>?>(null) }
    var label by remember { mutableStateOf("") }
    var stitchedWith by remember { mutableStateOf<String?>(null) }
    var status by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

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
                if (imgs.size == 6) (if (p == full) "full resolution" else "preview") to imgs else null
            }
        }
        if (loaded != null) {
            label = loaded.first
            faces = loaded.second
        }
        stitchedWith = withContext(Dispatchers.Default) { graph.store.stitchedWith(s) }
    }

    // The autopilot ends by saving the full-resolution result, so the gallery
    // path is exercised from the command line too.
    var autoSaved by remember { mutableStateOf(false) }
    LaunchedEffect(label) {
        val s = info ?: return@LaunchedEffect
        if (autoSave && !autoSaved && label == "full resolution" && s.panoPath.exists()) {
            autoSaved = true
            val err = saveToGallery(s.panoPath.toString(), "OpenSphere_${s.id}.jpg")
            status = err ?: "Saved to the photo library"
            com.saschah.opensphere.platform.Platform.log("Viewer", "autopilot save: ${err ?: "ok"}")
        }
    }

    var yaw by remember { mutableStateOf(0.0) }
    var pitch by remember { mutableStateOf(0.0) }
    var hfov by remember { mutableStateOf(75.0) }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        val f = faces
        if (f == null) {
            Text(if (info == null) "Session missing" else "No stitched sphere yet", color = Color.White,
                modifier = Modifier.align(Alignment.Center))
        } else {
            Canvas(
                Modifier.fillMaxSize().pointerInput(Unit) {
                    detectTransformGestures { _, pan, zoom, _ ->
                        hfov = (hfov / zoom).coerceIn(25.0, 110.0)
                        val degPerPx = hfov / size.width
                        yaw -= pan.x * degPerPx * DEG
                        pitch = (pitch + pan.y * degPerPx * DEG).coerceIn(-PI / 2, PI / 2)
                    }
                }
            ) {
                drawCube(f, yaw, pitch, hfov)
            }
        }
        Column(Modifier.fillMaxSize().safeDrawingPadding().padding(12.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { nav.back() }) { Text("Back", color = Color.White) }
                if (info != null && info.session.frames.isNotEmpty()) {
                    TextButton(onClick = { nav.push(Screen.Frames(sessionId)) }) { Text("Photos", color = Color.White) }
                }
                Spacer(Modifier.weight(1f))
                if (label.isNotEmpty()) {
                    Text(listOfNotNull(label, stitchedWith?.removePrefix("OpenSphere ")).joinToString(" · "),
                        color = Color.White.copy(alpha = 0.7f), style = MaterialTheme.typography.labelSmall)
                }
            }
            Spacer(Modifier.weight(1f))
            status?.let {
                Text(it, color = Color.White, modifier = Modifier.align(Alignment.CenterHorizontally)
                    .background(Color(0x99000000), RoundedCornerShape(8.dp)).padding(8.dp))
            }
            val pano = info?.let { if (it.panoPath.exists()) it.panoPath else if (it.previewPath.exists()) it.previewPath else null }
            if (pano != null) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = androidx.compose.foundation.layout.Arrangement.Center) {
                    TextButton(onClick = { shareImage(pano.toString()) }) { Text("Share", color = Color.White) }
                    TextButton(onClick = {
                        scope.launch {
                            val err = saveToGallery(pano.toString(), "OpenSphere_${info.id}.jpg")
                            status = err ?: "Saved to the photo library"
                        }
                    }) { Text("Save to gallery", color = Color.White) }
                    if (hasPanoramaViewer) {
                        TextButton(onClick = {
                            scope.launch { status = openInPanoramaViewer(pano.toString(), "OpenSphere_${info.id}.jpg") }
                        }) { Text("Open in viewer", color = Color.White) }
                    }
                }
            }
        }
    }
}

private fun DrawScope.drawCube(faces: List<ImageBitmap>, yaw: Double, pitch: Double, hfovDeg: Double) {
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
            drawImageHomography(img, hom, IntOffset(sx, sy), IntSize(ex - sx, ey - sy))
        }
    }
}
