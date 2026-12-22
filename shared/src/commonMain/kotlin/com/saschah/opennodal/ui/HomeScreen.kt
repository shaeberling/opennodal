package com.saschah.opennodal.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.EnterExitState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.saschah.opennodal.session.SessionInfo
import com.saschah.opennodal.session.exists
import com.saschah.opennodal.stitch.StitchJobState
import com.saschah.opennodal.stitch.StitchJobs
import com.saschah.opennodal.stitch.StitchPhase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** How far a stitch has come, preview and full resolution together. */
fun StitchJobState.overall(): Float = when (phase) {
    StitchPhase.PREVIEW -> 0.25f * fraction.toFloat()
    StitchPhase.FULL -> 0.25f + 0.75f * fraction.toFloat()
    StitchPhase.DONE -> 1f
    else -> 0f
}

@Composable
fun HomeScreen(graph: AppGraph, nav: Navigator) {
    val c = on
    val settings by graph.settings.settings.collectAsState()
    val job by StitchJobs.flow.collectAsState()
    var refresh by remember { mutableIntStateOf(0) }
    val sessions by produceState<List<SessionInfo>?>(null, refresh, job?.phase, job?.sessionId) {
        value = withContext(Dispatchers.Default) {
            graph.store.list().filter { it.session.frames.isNotEmpty() }.sortedByDescending { it.id }
        }
    }
    var selected by remember { mutableStateOf<SessionInfo?>(null) }
    var exporting by remember { mutableStateOf<SessionInfo?>(null) }
    exporting?.let { s -> ExportDialog(graph, s) { exporting = null } }
    val planets = settings.galleryPlanets
    val top = WindowInsets.safeDrawing.asPaddingValues().calculateTopPadding()
    val bottom = WindowInsets.safeDrawing.asPaddingValues().calculateBottomPadding()
    val contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = top + 84.dp, bottom = bottom + 112.dp)
    // Each sphere comes in once, staggered; scrolling back does not replay it.
    val arrived = remember { mutableSetOf<String>() }

    Box(Modifier.fillMaxSize().background(c.background)) {
        val list = sessions
        when {
            list == null -> {}
            list.isEmpty() -> EmptyGallery(Modifier.align(Alignment.Center))
            else -> AnimatedContent(
                targetState = planets,
                transitionSpec = { fadeIn(tween(260, delayMillis = 60)) togetherWith fadeOut(tween(200)) },
                label = "galleryMode",
            ) { round ->
                val modeScope = this
                if (round) {
                    val grid = rememberLazyGridState()
                    LazyVerticalGrid(
                        GridCells.Fixed(2), state = grid, contentPadding = contentPadding,
                        horizontalArrangement = Arrangement.spacedBy(20.dp), verticalArrangement = Arrangement.spacedBy(22.dp),
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        itemsIndexed(list, key = { _, s -> s.id }) { i, s ->
                            Arrive(s.id, i, arrived, Modifier.animateItem()) {
                                PlanetCell(s, job, i % 2 == 0, gridScroll(grid), modeScope,
                                    onOpen = { nav.push(Screen.Viewer(s.id)) }, onMenu = { selected = s })
                            }
                        }
                    }
                } else {
                    val lazy = rememberLazyListState()
                    LazyColumn(
                        state = lazy, contentPadding = contentPadding, verticalArrangement = Arrangement.spacedBy(18.dp),
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        itemsIndexed(list, key = { _, s -> s.id }) { i, s ->
                            Arrive(s.id, i, arrived, Modifier.animateItem()) {
                                PanoCard(s, job, listScroll(lazy), modeScope,
                                    onOpen = { nav.push(Screen.Viewer(s.id)) }, onMenu = { selected = s })
                            }
                        }
                    }
                }
            }
        }

        // The header floats over the list, which fades out under it.
        Box(
            Modifier.fillMaxWidth().height(top + 92.dp)
                .background(Brush.verticalGradient(0f to c.background, 0.72f to c.background.copy(alpha = 0.92f), 1f to Color.Transparent)),
        )
        Row(
            Modifier.fillMaxWidth().safeTop().padding(start = 20.dp, end = 16.dp, top = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Logo(Modifier.size(34.dp))
            Spacer(Modifier.width(10.dp))
            Text("Spheres", style = Type.title, color = c.text)
            Spacer(Modifier.width(10.dp))
            RollingNumber(sessions?.size ?: 0, Type.numberSmall.copy(fontSize = 14.sp), c.muted, Modifier.padding(top = 8.dp))
            Spacer(Modifier.weight(1f))
            ModeToggle(planets) { v -> graph.settings.update { it.copy(galleryPlanets = v) } }
            Spacer(Modifier.width(10.dp))
            GlassIconButton(Glyph.Gear, "Settings") { nav.push(Screen.Settings) }
        }

        // New sphere: the one big thing to do.
        val enter = remember { Animatable(0f) }
        LaunchedEffect(Unit) { enter.animateTo(1f, Motion.bouncy()) }
        Box(
            Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                .background(Brush.verticalGradient(0f to Color.Transparent, 0.45f to c.background.copy(alpha = 0.85f), 1f to c.background))
                .safeBottom().padding(start = 16.dp, end = 16.dp, top = 28.dp, bottom = 18.dp),
        ) {
            AccentButton(
                "New sphere", Modifier.fillMaxWidth().graphicsLayer {
                    translationY = (1f - enter.value) * 140f
                    alpha = enter.value.coerceIn(0f, 1f)
                },
                glyph = Glyph.Sphere, height = 58.dp,
            ) { nav.push(Screen.Capture) }
        }

        SphereMenu(
            selected,
            onDismiss = { selected = null },
            onPhotos = { s -> selected = null; nav.push(Screen.Frames(s.id)) },
            onExport = { s -> selected = null; exporting = s },
            onDelete = { s ->
                selected = null
                graph.store.delete(s.id)
                Thumbnails.forget(s.id)
                refresh++
            },
            running = { s -> job?.let { it.sessionId == s.id && it.running } == true },
        )
    }
}

/** Scroll distance, roughly, for the scroll-linked motion: rows are about this tall. */
private fun listScroll(state: LazyListState): () -> Float = {
    state.firstVisibleItemIndex * 240f + state.firstVisibleItemScrollOffset
}

private fun gridScroll(state: LazyGridState): () -> Float = {
    (state.firstVisibleItemIndex / 2) * 220f + state.firstVisibleItemScrollOffset
}

/** A sphere arriving: it rises and settles, a beat after the one before it. */
@Composable
private fun Arrive(id: String, index: Int, arrived: MutableSet<String>, modifier: Modifier, content: @Composable () -> Unit) {
    val first = id !in arrived
    val progress = remember { Animatable(if (first) 0f else 1f) }
    LaunchedEffect(id) {
        if (first) {
            arrived += id
            delay(60L * index.coerceAtMost(8))
            progress.animateTo(1f, Motion.bouncy())
        }
    }
    Box(modifier.graphicsLayer {
        val p = progress.value
        alpha = p.coerceIn(0f, 1f)
        translationY = (1f - p) * 60f
        val s = 0.94f + 0.06f * p
        scaleX = s
        scaleY = s
    }) { content() }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Modifier.sphereGestures(onOpen: () -> Unit, onMenu: () -> Unit): Modifier {
    val haptics = LocalHapticFeedback.current
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed) 0.96f else 1f, Motion.snappy(), label = "cardPress")
    return this.graphicsLayer { scaleX = scale; scaleY = scale }
        .combinedClickable(interactionSource = source, indication = null, onLongClick = {
            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
            onMenu()
        }, onClick = onOpen)
}

@Composable
private fun rememberThumb(s: SessionInfo, job: StitchJobState?): SphereThumb? {
    val version = job?.takeIf { it.sessionId == s.id }?.viewVersion ?: 0
    val hasImage = s.previewPath.exists() || s.panoPath.exists()
    val key = Thumbnails.keyOf(s, version)
    val thumb by produceState(Thumbnails.peek(key), key, hasImage) {
        if (value == null && hasImage) value = Thumbnails.load(s, version)
    }
    return thumb
}

private fun progressOf(s: SessionInfo, job: StitchJobState?): Float? =
    job?.takeIf { it.sessionId == s.id && it.running }?.overall()

@Composable
private fun PanoCard(
    s: SessionInfo,
    job: StitchJobState?,
    scroll: () -> Float,
    modeScope: AnimatedVisibilityScope,
    onOpen: () -> Unit,
    onMenu: () -> Unit,
) {
    val c = on
    val thumb = rememberThumb(s, job)
    val progress = progressOf(s, job)
    val time = remember(s.id) { localTimeOf(s.session.created, s.id) }
    val shape = RoundedCornerShape(24.dp)
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(
            Modifier.fillMaxWidth().aspectRatio(2.1f)
                .sharedSphere("mode-${s.id}", modeScope)
                .sharedSphere("open-${s.id}", LocalScreenScope.current)
                .sphereGestures(onOpen, onMenu)
                .clip(shape).background(c.chip),
        ) {
            val img = thumb?.pano
            if (img != null) {
                // Panoramas turn as the gallery scrolls past them.
                ScrollPan(img, scroll)
            } else {
                Developing(Modifier.fillMaxSize())
            }
            if (progress != null) {
                val shown by animateFloatAsState(progress, Motion.settled(), label = "cardProgress")
                GlassChip(Modifier.align(Alignment.BottomStart).padding(10.dp)) {
                    Text("Stitching", style = Type.chip, color = c.text)
                    Box(Modifier.width(64.dp).height(4.dp).clip(CircleShape).background(c.track)) {
                        Box(Modifier.fillMaxHeight().fillMaxWidth(shown).clip(CircleShape).background(c.accentInk))
                    }
                    Text("${(shown * 100).toInt()}%", style = Type.numberSmall, color = c.text)
                }
            }
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(friendlyTime(time), style = Type.body.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold), color = c.text,
                modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(metaOf(s, progress != null), style = Type.bodySmall, color = c.muted, maxLines = 1)
        }
    }
}

/** The card's panorama, slid sideways by the scroll. */
@Composable
private fun ScrollPan(img: androidx.compose.ui.graphics.ImageBitmap, scroll: () -> Float) {
    val yaw by remember { derivedStateOf { scroll() * 0.35f } }
    PanoStrip(img, yaw, Modifier.fillMaxSize())
}

private fun metaOf(s: SessionInfo, stitching: Boolean): String {
    val shots = s.session.frames.size.let { if (it == 1) "1 shot" else "$it shots" }
    val state = when {
        stitching -> null
        s.panoPath.exists() || s.previewPath.exists() -> null
        else -> "not stitched"
    }
    val sim = if (s.session.device.simulated) "sim" else null
    return listOfNotNull(shots, state, sim).joinToString(" · ")
}

@Composable
private fun PlanetCell(
    s: SessionInfo,
    job: StitchJobState?,
    left: Boolean,
    scroll: () -> Float,
    modeScope: AnimatedVisibilityScope,
    onOpen: () -> Unit,
    onMenu: () -> Unit,
) {
    val c = on
    val thumb = rememberThumb(s, job)
    val progress = progressOf(s, job)
    val time = remember(s.id) { localTimeOf(s.session.created, s.id) }
    // Planets roll in as the mode changes, and turn like gears as you scroll: the two columns
    // in opposite directions.
    val roll by modeScope.transition.animateFloat(
        transitionSpec = { spring(dampingRatio = 0.7f, stiffness = 90f) }, label = "planetRoll",
    ) { if (it == EnterExitState.Visible) 0f else -160f }
    val gear by remember { derivedStateOf { scroll() * 0.25f * if (left) 1f else -1f } }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.fillMaxWidth().aspectRatio(1f)) {
            Box(
                Modifier.matchParentSize().padding(7.dp)
                    .sharedSphere("mode-${s.id}", modeScope)
                    .sharedSphere("open-${s.id}", LocalScreenScope.current)
                    .sphereGestures(onOpen, onMenu)
                    .clip(CircleShape).background(c.chip),
            ) {
                val img = thumb?.planet
                if (img != null) PlanetDisc(img, roll + gear, Modifier.fillMaxSize())
                else Developing(Modifier.fillMaxSize(), round = true)
            }
            if (progress != null) {
                val shown by animateFloatAsState(progress, Motion.settled(), label = "planetProgress")
                ProgressRing(shown, Modifier.matchParentSize())
            }
        }
        Column(Modifier.padding(horizontal = 4.dp)) {
            Text(compactTime(time), style = Type.chip, color = c.text, maxLines = 1)
            Text(
                (if (progress != null) "STITCHING ${(progress * 100).toInt()}%" else metaOf(s, false)).uppercase(),
                style = Type.label, color = if (progress != null) c.accentInk else c.muted, maxLines = 1,
            )
        }
    }
}

/** Flat panoramas or little planets: two glyphs on glass, the choice a pill that slides. */
@Composable
private fun ModeToggle(planets: Boolean, onChange: (Boolean) -> Unit) {
    val c = on
    val pos by animateFloatAsState(if (planets) 1f else 0f, Motion.bouncy(), label = "modePill")
    Box(Modifier.height(44.dp).width(92.dp).glass(c, CircleShape).padding(4.dp)) {
        Box(Modifier.width(42.dp).fillMaxHeight().offset(x = 42.dp * pos).clip(CircleShape)
            .background(if (c.dark) c.segmentOn else c.text.copy(alpha = 0.09f)))
        Row(Modifier.fillMaxSize()) {
            for ((i, g) in listOf(Glyph.Wide, Glyph.Planet).withIndex()) {
                val active = (i == 1) == planets
                val ink by androidx.compose.animation.animateColorAsState(if (active) c.text else c.muted, label = "modeInk")
                Box(
                    Modifier.width(42.dp).fillMaxHeight().clip(CircleShape).pressable { onChange(i == 1) },
                    contentAlignment = Alignment.Center,
                ) {
                    GlyphIcon(g, ink, Modifier.size(20.dp), if (i == 0) "Panoramas" else "Little planets")
                }
            }
        }
    }
}

@Composable
private fun EmptyGallery(modifier: Modifier) {
    val c = on
    Column(modifier.padding(40.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Logo(Modifier.size(148.dp))
        Spacer(Modifier.height(8.dp))
        Text("No spheres yet", style = Type.body.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold), color = c.text)
        Text(
            "Stand in one spot and turn the phone around its camera. The targets take the photos.",
            style = Type.bodySmall, color = c.muted, textAlign = androidx.compose.ui.text.style.TextAlign.Center,
        )
    }
}

/** Long-press a sphere: its photos, export, delete. Delete asks twice. */
@Composable
private fun SphereMenu(
    s: SessionInfo?,
    onDismiss: () -> Unit,
    onPhotos: (SessionInfo) -> Unit,
    onExport: (SessionInfo) -> Unit,
    onDelete: (SessionInfo) -> Unit,
    running: (SessionInfo) -> Boolean,
) {
    val c = on
    // Keep the last sphere while the sheet leaves.
    var shown by remember { mutableStateOf<SessionInfo?>(null) }
    if (s != null) shown = s
    AnimatedVisibility(s != null, enter = fadeIn(tween(180)), exit = fadeOut(tween(220))) {
        Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.32f)).pressable(onClick = onDismiss))
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        AnimatedVisibility(
            s != null,
            enter = slideInVertically(Motion.bouncy()) { it } + fadeIn(),
            exit = slideOutVertically(Motion.settled()) { it } + fadeOut(),
            modifier = Modifier.align(Alignment.BottomCenter),
        ) {
            val info = shown ?: return@AnimatedVisibility
            var confirm by remember(info.id) { mutableStateOf(false) }
            val busy = running(info)
            PullAway(onDismiss) { Column(
                Modifier.fillMaxWidth().padding(8.dp).safeBottom()
                    .glass(c, RoundedCornerShape(32.dp), strong = true).padding(start = 16.dp, end = 16.dp, bottom = 10.dp),
            ) {
                SheetGrip()
                Spacer(Modifier.height(8.dp))
                Text(friendlyTime(localTimeOf(info.session.created, info.id)), style = Type.button, color = c.text)
                Text(metaOf(info, busy), style = Type.bodySmall, color = c.muted)
                Spacer(Modifier.height(10.dp))
                MenuRow(Glyph.Grid, "Photos", c.text) { onPhotos(info) }
                Hairline(Modifier.fillMaxWidth())
                MenuRow(Glyph.Box, "Export for diagnosis", c.text, enabled = !busy) { onExport(info) }
                Hairline(Modifier.fillMaxWidth())
                AnimatedContent(confirm, label = "deleteConfirm") { asking ->
                    if (asking) MenuRow(Glyph.Trash, "Tap again to delete for good", c.danger, enabled = !busy) { onDelete(info) }
                    else MenuRow(Glyph.Trash, "Delete", c.danger, enabled = !busy) { confirm = true }
                }
            } }
        }
    }
}

@Composable
private fun MenuRow(glyph: Glyph, text: String, ink: Color, enabled: Boolean = true, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().height(54.dp).graphicsLayer { alpha = if (enabled) 1f else 0.4f }.pressable(enabled, onClick),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        GlyphIcon(glyph, ink, Modifier.size(20.dp))
        Text(text, style = Type.body, color = ink)
    }
}
