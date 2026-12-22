package com.saschah.opennodal.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import com.saschah.opennodal.session.SessionInfo
import com.saschah.opennodal.stitch.StitchJobState

/** Where each sphere's picture is on the screen, in one of the two layouts. */
class Covers {
    val at = HashMap<String, Rect>()
}

/** Reports a picture's place to [covers] while it is there. */
@Composable
fun Modifier.cover(id: String, covers: Covers): Modifier {
    DisposableEffect(id, covers) { onDispose { covers.at.remove(id) } }
    return onGloballyPositioned { covers.at[id] = Rect(it.positionInRoot(), it.size.toSize()) }
}

/** One sphere's way from its card to its disc, or back. */
private class Flight(val key: String, val order: Int, val card: Rect, val disc: Rect)

private fun part(x: Float, from: Float, to: Float) = ((x - from) / (to - from)).coerceIn(0f, 1f)

/**
 * The spheres, as flat panoramas in a column or as little planets in a grid.
 *
 * Between the two each panorama curls up into its planet, one a beat after the other, and the
 * captions give way to the other layout's. Only one layout is there at rest. For a switch the
 * other is laid out unseen, scrolled to the same spheres, so where everything goes is known; then
 * only the pictures move, drawn here by one number that can turn round at any time.
 */
@Composable
fun Gallery(
    list: List<SessionInfo>,
    job: StitchJobState?,
    planets: Boolean,
    padding: PaddingValues,
    arrived: MutableSet<String>,
    onOpen: (SessionInfo) -> Unit,
    onMenu: (SessionInfo) -> Unit,
) {
    val c = on
    val column = rememberLazyListState()
    val grid = rememberLazyGridState()
    val cards = remember { Covers() }
    val discs = remember { Covers() }
    /** 0: panoramas, 1: planets. */
    val morph = remember { Animatable(if (planets) 1f else 0f) }
    /** The layout that is there, until a switch is over. */
    var settled by remember { mutableStateOf(planets) }
    var flights by remember { mutableStateOf<List<Flight>?>(null) }
    val density = LocalDensity.current

    LaunchedEffect(planets) {
        if (flights == null) {
            if (settled == planets) return@LaunchedEffect
            arrived += list.map { it.id }
            // The same spheres at the top; this waits for the new layout to be there.
            if (planets) {
                val first = column.firstVisibleItemIndex + if (column.firstVisibleItemScrollOffset > (cards.at.values.firstOrNull()?.height ?: 0f) / 2) 1 else 0
                grid.scrollToItem(first)
            } else column.scrollToItem(grid.firstVisibleItemIndex)
            repeat(2) { withFrameNanos { } }
            val gapCard = with(density) { CARD_GAP.toPx() }
            val gapRow = with(density) { ROW_GAP.toPx() }
            val gapCol = with(density) { COL_GAP.toPx() }
            val cardStep = (column.layoutInfo.visibleItemsInfo.firstOrNull()?.size ?: 0) + gapCard
            val cell = grid.layoutInfo.visibleItemsInfo.firstOrNull()?.size
            val rowStep = (cell?.height ?: 0) + gapRow
            val colStep = (cell?.width ?: 0) + gapCol
            val index = list.withIndex().associate { (i, s) -> s.id to i }
            val cardRef = cards.at.entries.firstOrNull { it.key in index }
            val discRef = discs.at.entries.firstOrNull { it.key in index }
            if (cardRef != null && discRef != null) {
                // Where one is not laid out, off the screen, it is where the spacing puts it.
                val ci = index.getValue(cardRef.key)
                val di = index.getValue(discRef.key)
                val seen = cards.at.keys + discs.at.keys
                flights = list.withIndex().filter { it.value.id in seen }.mapIndexed { n, (i, s) ->
                    Flight(
                        Thumbnails.keyOf(s, job?.takeIf { it.sessionId == s.id }?.viewVersion ?: 0), n,
                        cards.at[s.id] ?: cardRef.value.translate(Offset(0f, (i - ci) * cardStep)),
                        discs.at[s.id] ?: discRef.value.translate(Offset((i % 2 - di % 2) * colStep, (i / 2 - di / 2) * rowStep)),
                    )
                }
            }
        }
        // Drawn at rest once or twice first: the first frame of a mesh is the slow one, and this one looks the same.
        repeat(2) { withFrameNanos { } }
        morph.animateTo(if (planets) 1f else 0f, tween(740, easing = LinearEasing))
        settled = planets
        flights = null
    }

    fun coverAlpha(round: Boolean) = if (flights == null && round == settled) 1f else 0f
    fun captionAlpha(round: Boolean) = when {
        flights == null -> if (round == settled) 1f else 0f
        round -> part(morph.value, 0.84f, 1f)
        else -> 1f - part(morph.value, 0f, 0.16f)
    }
    val still = flights == null && settled == planets
    Box(Modifier.fillMaxSize()) {
        if (!settled || !planets || flights != null) {
            LazyColumn(
                state = column, contentPadding = padding, verticalArrangement = Arrangement.spacedBy(CARD_GAP),
                userScrollEnabled = still, modifier = Modifier.fillMaxSize(),
            ) {
                itemsIndexed(list, key = { _, s -> s.id }) { i, s ->
                    Arrive(s.id, i, arrived, Modifier.animateItem()) {
                        PanoCard(s, job, cards, shared = !settled, { coverAlpha(false) }, { captionAlpha(false) }, { onOpen(s) }, { onMenu(s) })
                    }
                }
            }
        }
        if (settled || planets || flights != null) {
            LazyVerticalGrid(
                GridCells.Fixed(2), state = grid, contentPadding = padding,
                horizontalArrangement = Arrangement.spacedBy(COL_GAP), verticalArrangement = Arrangement.spacedBy(ROW_GAP),
                userScrollEnabled = still, modifier = Modifier.fillMaxSize(),
            ) {
                itemsIndexed(list, key = { _, s -> s.id }) { i, s ->
                    Arrive(s.id, i, arrived, Modifier.animateItem()) {
                        PlanetCell(s, job, discs, shared = settled, { coverAlpha(true) }, { captionAlpha(true) }, { onOpen(s) }, { onMenu(s) })
                    }
                }
            }
        }
        val moving = flights
        if (moving != null) {
            Canvas(Modifier.fillMaxSize()) {
                val screen = Rect(Offset.Zero, size)
                // From the last to the first, so what is nearer the top lies over what follows it.
                for (f in moving.asReversed()) {
                    val beat = 0.045f * f.order.coerceAtMost(6)
                    val t = FastOutSlowInEasing.transform(part(morph.value, beat, beat + 0.73f))
                    val middle = f.card.center + (f.disc.center - f.card.center) * t
                    val reach = Rect(middle - Offset(f.card.width, f.card.width), Size(2 * f.card.width, 2 * f.card.width))
                    if (reach.overlaps(screen)) drawCurl(Thumbnails.peek(f.key), f.card, f.disc, t, CARD_CORNER.toPx(), c.track)
                }
            }
        }
    }
}

val CARD_CORNER = 24.dp
private val CARD_GAP = 18.dp
private val ROW_GAP = 22.dp
private val COL_GAP = 20.dp
