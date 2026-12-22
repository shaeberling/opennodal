package com.saschah.opennodal.ui

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln

/** Past its end a thing still follows the finger, less and less. */
private const val GIVE = 0.16f
private fun stretch(over: Float) = GIVE * (1 - exp(-over * 2.4f))
private fun unstretch(s: Float) = -ln(1 - (s / GIVE).coerceAtMost(0.98f)) / 2.4f

/**
 * Something between closed (0) and open (1) that the finger holds: [p] follows it exactly, gives
 * a little past either end, and on release carries on with the finger's speed to where it was
 * heading. Can be caught again at any moment. Read [p] while measuring or drawing, not composing.
 */
@Stable
class DrawerState(private val scope: CoroutineScope) {
    var p by mutableFloatStateOf(0f)
        private set
    /** Where it is, or is going. */
    var open by mutableStateOf(false)
        private set
    var held by mutableStateOf(false)
        private set
    /** Pixels between closed and open; the layout sets it. */
    var range = 1f
    private var raw = 0f
    private var job: Job? = null

    fun grab() {
        job?.cancel()
        held = true
        raw = when {
            p > 1f -> 1f + unstretch(p - 1f)
            p < 0f -> -unstretch(-p)
            else -> p
        }
    }

    fun drag(dy: Float) {
        raw -= dy / range
        p = when {
            raw > 1f -> 1f + stretch(raw - 1f)
            raw < 0f -> -stretch(-raw)
            else -> raw
        }
    }

    /** [vy] in pixels per second, down positive. */
    fun release(vy: Float) {
        held = false
        val v = -vy / range
        settle(if (abs(v) > 1.1f) v > 0 else p > 0.5f, v)
    }

    fun set(open: Boolean) {
        held = false
        settle(open, 0f)
    }

    fun toggle() = set(!open)

    private fun settle(to: Boolean, v: Float) {
        open = to
        job?.cancel()
        job = scope.launch {
            animate(p, if (to) 1f else 0f, v.coerceIn(-14f, 14f), spring(dampingRatio = 0.76f, stiffness = 340f, visibilityThreshold = 0.0005f)) { x, _ -> p = x }
        }
    }
}

@Composable
fun rememberDrawerState(): DrawerState {
    val scope = rememberCoroutineScope()
    return remember { DrawerState(scope) }
}

/**
 * Vertical drags of something that moves with the finger. The top [handle] answers at once, with no
 * distance to cross first, and to a tap; the rest ([everywhere]) after a small one, so what is on it can still
 * be pressed. Positions are taken in the window: in its own, moving coordinates the thing would
 * run after itself.
 */
fun Modifier.verticalDrag(
    handle: Dp,
    everywhere: Boolean = true,
    onTap: () -> Unit = {},
    onStart: () -> Unit,
    onDrag: (dy: Float) -> Unit,
    onEnd: (velocityY: Float) -> Unit,
): Modifier = composed {
    val tap by rememberUpdatedState(onTap)
    val start by rememberUpdatedState(onStart)
    val drag by rememberUpdatedState(onDrag)
    val end by rememberUpdatedState(onEnd)
    val coords = remember { arrayOfNulls<LayoutCoordinates>(1) }
    onPlaced { coords[0] = it }.pointerInput(everywhere) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            fun root(p: androidx.compose.ui.geometry.Offset) = coords[0]?.takeIf { it.isAttached }?.localToRoot(p) ?: p
            val onHandle = down.position.y < handle.toPx()
            if (!onHandle && !everywhere) return@awaitEachGesture
            val tracker = VelocityTracker()
            val first = root(down.position)
            tracker.addPosition(down.uptimeMillis, first)
            var last = first
            var dragging = false
            var far = 0f
            // The finger has the handle from the first moment: it stops where it is.
            if (onHandle) {
                start()
                dragging = true
                down.consume()
            }
            val slop = if (onHandle) 0f else viewConfiguration.touchSlop * 0.6f
            while (true) {
                val ch = awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull { it.id == down.id } ?: break
                if (!ch.pressed) {
                    if (dragging) {
                        ch.consume()
                        if (onHandle && far < viewConfiguration.touchSlop * 0.6f && ch.uptimeMillis - down.uptimeMillis < 350) tap()
                        else end(tracker.calculateVelocity().y)
                    }
                    return@awaitEachGesture
                }
                val at = root(ch.position)
                tracker.addPosition(ch.uptimeMillis, at)
                val total = at - first
                far = maxOf(far, abs(total.y))
                if (!dragging && abs(total.y) > slop) {
                    // Sideways first: not ours.
                    if (abs(total.x) > abs(total.y)) return@awaitEachGesture
                    start()
                    dragging = true
                    last = at
                }
                if (dragging) {
                    drag(at.y - last.y)
                    ch.consume()
                }
                last = at
            }
            if (dragging) end(0f)
        }
    }
}

/** A sheet from the bottom that can be pulled away. Its top is the handle; the rest too, unless it scrolls. */
@Composable
fun PullAway(onDismiss: () -> Unit, everywhere: Boolean = true, content: @Composable () -> Unit) {
    val scope = rememberCoroutineScope()
    var y by remember { mutableFloatStateOf(0f) }
    var job by remember { mutableStateOf<Job?>(null) }
    var h by remember { mutableFloatStateOf(1f) }
    fun back(v: Float) {
        job = scope.launch { animate(y, 0f, v, spring(0.72f, Spring.StiffnessMediumLow)) { x, _ -> y = x } }
    }
    Box(
        Modifier.graphicsLayer {
            h = size.height
            // Up, it only gives a little.
            translationY = if (y >= 0) y else -stretch(-y / size.height) * size.height
        }.verticalDrag(
            handle = 28.dp, everywhere = everywhere, onTap = { back(0f) },
            onStart = { job?.cancel() }, onDrag = { y += it },
            onEnd = { v -> if (v > 1400f || (y > h * 0.35f && v > -300f)) onDismiss() else back(v) },
        ),
    ) { content() }
}
