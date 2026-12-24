package com.saschah.opennodal.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.backhandler.BackHandler
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import com.saschah.opennodal.math.Quaternion
import com.saschah.opennodal.math.opticalAxis
import com.saschah.opennodal.math.toDeg
import com.saschah.opennodal.math.yawPitchOf
import com.saschah.opennodal.platform.Platform
import com.saschah.opennodal.platform.decodeImageFile
import com.saschah.opennodal.session.ReportFrame
import com.saschah.opennodal.session.SessionExport
import com.saschah.opennodal.session.SessionFrame
import com.saschah.opennodal.session.SessionInfo
import com.saschah.opennodal.session.SessionLog
import com.saschah.opennodal.session.StitchReport
import com.saschah.opennodal.session.exists
import com.saschah.opennodal.stitch.StitchJobs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

private val FLAG = Color(0xFFFF8A80)

/**
 * The session's photos as the camera took them: a grid, and one at a time full screen (swipe
 * between them, pinch or double-tap to zoom). The stitch report's flags are shown on both.
 */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
fun FramesScreen(graph: AppGraph, nav: Navigator, sessionId: String) {
    val info = remember(sessionId) { graph.store.load(sessionId) }
    if (info == null) {
        Column(Modifier.fillMaxSize().safeDrawingPadding().padding(24.dp)) {
            Text("Session $sessionId is missing.")
            TextButton(onClick = { nav.back() }) { Text("Back") }
        }
        return
    }
    val flags = remember(sessionId) {
        graph.store.readText(info.reportPath)?.let { StitchReport.parse(it) }?.frames
            ?.filter { it.flagged }?.associateBy { it.index } ?: emptyMap()
    }
    val frames = info.session.frames
    var open by remember { mutableStateOf<Int?>(null) }
    val scope = rememberCoroutineScope()
    val job by StitchJobs.flow.collectAsState()
    val stitching = job?.let { it.sessionId == sessionId && it.running } == true
    var confirm by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf(false) }
    // Null while there is no finished sphere: its photos are all there is of it.
    val frees by produceState<Long?>(null, sessionId, stitching) {
        value = withContext(Dispatchers.Default) { if (!stitching && graph.store.canDeletePhotos(info)) graph.store.photoBytes(info) else null }
    }

    Column(Modifier.fillMaxSize().background(on.background).safeDrawingPadding().padding(12.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            GlassIconButton(Glyph.Back, "Back") { nav.back() }
            androidx.compose.foundation.layout.Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text("${frames.size} photos", style = Type.title.copy(fontSize = Type.button.fontSize * 1.4f), color = on.text)
                val missing = remember(sessionId) { frames.count { !(info.dir / it.file).exists() } }
                val notes = listOfNotNull(
                    flags.size.takeIf { it > 0 }?.let { "$it look misaligned in the last stitch" },
                    missing.takeIf { it > 0 }?.let { "$it no longer on the phone" },
                )
                if (notes.isNotEmpty()) {
                    Text(notes.joinToString(" · "), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f))
                }
            }
            if (frees != null) GlassIconButton(Glyph.Trash, "Delete photos", ink = on.danger) { confirm = true }
        }
        LazyVerticalGrid(
            GridCells.Adaptive(104.dp), Modifier.fillMaxSize().padding(top = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            itemsIndexed(frames, key = { _, f -> f.file }) { i, f ->
                Thumb(info, f, "${i + 1}", flags[i] != null) { open = i }
            }
        }
    }

    open?.let { start ->
        BackHandler { open = null }
        FramePager(info, flags, start) { open = null }
    }

    BackHandler(confirm) { confirm = false }
    Scrim(confirm) { confirm = false }
    BottomCard(confirm, onDismiss = { confirm = false }) {
        DeletePhotosSheet(frames.size, frees ?: 0L, onKeep = { confirm = false }) {
            if (deleting) return@DeletePhotosSheet
            deleting = true
            scope.launch {
                withContext(Dispatchers.Default) {
                    if (graph.store.deletePhotos(info)) SessionLog(info.dir).log("Store", "photos deleted by the user, ${frees ?: 0} bytes")
                    SessionExport.forget(info.id, Platform.cacheDir() / "exports")
                }
                nav.back()
            }
        }
    }
}

@Composable
private fun DeletePhotosSheet(count: Int, bytes: Long, onKeep: () -> Unit, onDelete: () -> Unit) {
    val c = on
    Column(
        Modifier.fillMaxWidth().padding(8.dp).safeBottom()
            .glass(c, RoundedCornerShape(32.dp), strong = true).padding(start = 18.dp, end = 18.dp, bottom = 18.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        SheetGrip()
        Text(if (count == 1) "Delete the original photo?" else "Delete the $count original photos?", style = Type.button, color = c.text)
        Text(
            "Frees ${megabytes(bytes)}. Your finished sphere stays, but it can't be stitched again or exported for diagnosis. " +
                "This can't be undone.",
            style = Type.bodySmall, color = c.muted,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ChipButton("Keep", Modifier.weight(1f), onClick = onKeep)
            DangerChip("Delete", Modifier.weight(1f), onClick = onDelete)
        }
    }
}

@Composable
private fun Thumb(info: SessionInfo, frame: SessionFrame, label: String, flagged: Boolean, onClick: () -> Unit) {
    val path = info.dir / frame.file
    val present = remember(path) { path.exists() }
    val img by produceState<ImageBitmap?>(null, path) {
        if (present) value = withContext(Dispatchers.Default) { decodeImageFile(path.toString(), 256) }
    }
    val shape = RoundedCornerShape(12.dp)
    Box(
        Modifier.aspectRatio(0.75f).clip(shape).background(on.chip)
            .then(if (flagged) Modifier.border(2.dp, FLAG, shape) else Modifier)
            .clickable(onClick = onClick)
    ) {
        img?.let { Image(it, null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize()) }
        if (!present) {
            Text("gone", color = Color.White.copy(alpha = 0.5f), style = MaterialTheme.typography.labelSmall,
                modifier = Modifier.align(Alignment.Center))
        }
        Text(label, color = Color.White, style = MaterialTheme.typography.labelSmall,
            modifier = Modifier.align(Alignment.BottomStart).padding(4.dp)
                .background(Color(0x99000000), RoundedCornerShape(3.dp)).padding(horizontal = 4.dp))
    }
}

@Composable
private fun FramePager(info: SessionInfo, flags: Map<Int, ReportFrame>, start: Int, onClose: () -> Unit) {
    val frames = info.session.frames
    val pager = rememberPagerState(initialPage = start) { frames.size }
    // Zoom belongs to the page on screen; turning the page resets it.
    var zoom by remember { mutableStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    LaunchedEffect(pager.currentPage) {
        zoom = 1f
        offset = Offset.Zero
    }
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        HorizontalPager(pager, Modifier.fillMaxSize(), userScrollEnabled = zoom == 1f, key = { frames[it].file }) { page ->
            val path = info.dir / frames[page].file
            val present = remember(path) { path.exists() }
            val img by produceState<ImageBitmap?>(null, path) {
                if (present) value = withContext(Dispatchers.Default) { decodeImageFile(path.toString(), 2048) }
            }
            val current = page == pager.currentPage
            // Zoomed in, the page on screen gets the photo at full size (one at a time: ~50 MB).
            val zoomedIn = current && zoom > 1f
            val sharp by produceState<ImageBitmap?>(null, path, zoomedIn) {
                value = if (present && zoomedIn) withContext(Dispatchers.Default) { decodeImageFile(path.toString(), 8192) } else null
            }
            Box(
                Modifier.fillMaxSize()
                    .pointerInput(page) {
                        detectTapGestures(onDoubleTap = { p ->
                            if (zoom > 1f) {
                                zoom = 1f
                                offset = Offset.Zero
                            } else {
                                // Zoom about the tapped point: it stays where it is.
                                zoom = 3f
                                offset = clampPan((Offset(size.width / 2f, size.height / 2f) - p) * 2f, zoom, size.width, size.height)
                            }
                        })
                    }
                    .pointerInput(page) {
                        // Two fingers zoom; once zoomed one finger pans. A single finger at 1x is
                        // left to the pager, which turns the page.
                        awaitEachGesture {
                            awaitFirstDown(requireUnconsumed = false)
                            do {
                                val event = awaitPointerEvent()
                                if (event.changes.count { it.pressed } >= 2 || zoom > 1f) {
                                    zoom = (zoom * event.calculateZoom()).coerceIn(1f, 8f)
                                    offset = if (zoom == 1f) Offset.Zero
                                    else clampPan(offset + event.calculatePan(), zoom, size.width, size.height)
                                    event.changes.forEach { if (it.positionChanged()) it.consume() }
                                }
                            } while (event.changes.any { it.pressed })
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                val z = if (current) zoom else 1f
                val o = if (current) offset else Offset.Zero
                (sharp ?: img)?.let {
                    Image(it, null, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize().graphicsLayer {
                        scaleX = z
                        scaleY = z
                        translationX = o.x
                        translationY = o.y
                    })
                }
                if (!present) Text("This photo is no longer on the phone.", color = Color.White.copy(alpha = 0.7f))
            }
        }
        Column(Modifier.fillMaxSize().safeDrawingPadding().padding(12.dp)) {
            TextButton(onClick = onClose) { Text("Back", color = Color.White) }
            Spacer(Modifier.weight(1f))
            val i = pager.currentPage
            Column(
                Modifier.fillMaxWidth().background(Color(0x99000000), RoundedCornerShape(8.dp)).padding(10.dp)
            ) {
                Text(frameTitle(frames[i], i, frames.size), color = Color.White, style = MaterialTheme.typography.titleSmall)
                Text(frameDetails(frames[i]), color = Color.White.copy(alpha = 0.8f), style = MaterialTheme.typography.bodySmall)
                flags[i]?.let { f ->
                    Text("Misaligned in the last stitch" + (f.reason?.takeIf { it.isNotEmpty() }?.let { ": $it" } ?: ""),
                        color = FLAG, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

/** Keeps a zoomed image covering the screen: it can pan to its edges, not past them. */
private fun clampPan(o: Offset, zoom: Float, w: Int, h: Int): Offset {
    val mx = (zoom - 1f) * w / 2f
    val my = (zoom - 1f) * h / 2f
    return Offset(o.x.coerceIn(-mx, mx), o.y.coerceIn(-my, my))
}

internal fun frameTitle(f: SessionFrame, index: Int, count: Int): String =
    "Photo ${index + 1} of $count" + (f.target?.let { " · target $it" } ?: " · extra")

/** Where the photo looked and how it was exposed, as one line. */
internal fun frameDetails(f: SessionFrame): String {
    val parts = mutableListOf<String>()
    if (f.q.size == 4) {
        val (yaw, pitch) = yawPitchOf(opticalAxis(Quaternion(f.q[0], f.q[1], f.q[2], f.q[3])))
        val y = ((yaw.toDeg().roundToInt() % 360) + 360) % 360
        val p = pitch.toDeg().roundToInt()
        parts += "yaw $y°, pitch ${if (p > 0) "+" else ""}$p°"
    }
    f.exposureS?.takeIf { it > 0 }?.let { s ->
        parts += if (s < 0.5) "1/${(1 / s).roundToInt()} s" else "${(s * 10).roundToInt() / 10.0} s"
    }
    f.iso?.let { parts += "ISO ${it.roundToInt()}" }
    f.captured?.let { parts += it.replace('T', ' ').removeSuffix("Z") + " UTC" }
    return parts.joinToString(" · ")
}
