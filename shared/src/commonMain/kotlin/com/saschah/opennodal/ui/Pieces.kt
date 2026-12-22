package com.saschah.opennodal.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.material3.Text
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.time.Clock
import kotlin.time.Instant

/** A sphere's capture time, in the phone's time zone. */
fun localTimeOf(created: String?, id: String): LocalDateTime? {
    val iso = created ?: runCatching {
        // Ids are the UTC start time: 20261219-094100.
        "${id.substring(0, 4)}-${id.substring(4, 6)}-${id.substring(6, 8)}T${id.substring(9, 11)}:${id.substring(11, 13)}:${id.substring(13, 15)}Z"
    }.getOrNull() ?: return null
    val instant = runCatching { Instant.parse(iso) }.getOrNull() ?: return null
    return instant.toLocalDateTime(TimeZone.currentSystemDefault())
}

private val MONTHS = listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")

private fun two(n: Int) = n.toString().padStart(2, '0')

/** "Today, 09:41", "Yesterday, 17:05", "Dec 17, 16:20". */
fun friendlyTime(t: LocalDateTime?): String {
    if (t == null) return "Sphere"
    val today = Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault()).date
    val time = "${two(t.hour)}:${two(t.minute)}"
    val day = when (t.date) {
        today -> "Today"
        kotlinx.datetime.LocalDate.fromEpochDays(today.toEpochDays() - 1) -> "Yesterday"
        else -> "${MONTHS[t.month.ordinal]} ${t.day}" + if (t.year != today.year) " ${t.year}" else ""
    }
    return "$day, $time"
}

/** "DEC 19 09:41": the instrument voice. */
fun compactTime(t: LocalDateTime?): String =
    if (t == null) "—" else "${MONTHS[t.month.ordinal].uppercase()} ${t.day} ${two(t.hour)}:${two(t.minute)}"

/**
 * A panorama in a card, turning: the strip is drawn twice side by side so it wraps, and [yawPx]
 * slides it, so the gallery's panoramas pan as you scroll past them.
 */
@Composable
fun PanoStrip(image: ImageBitmap, yawPx: Float, modifier: Modifier = Modifier, alpha: Float = 1f) {
    Canvas(modifier) {
        // Scale the panorama to the card's height (a little over, so its width wraps in view).
        val scale = size.height / image.height * 1.15f
        val w = image.width * scale
        val h = image.height * scale
        val top = (size.height - h) / 2
        var x = -(((yawPx % w) + w) % w)
        while (x < size.width) {
            drawImage(
                image, IntOffset.Zero, IntSize(image.width, image.height),
                IntOffset(x.roundToInt(), top.roundToInt()), IntSize(w.roundToInt() + 1, h.roundToInt()), alpha = alpha,
            )
            x += w
        }
    }
}

/** A little planet, turned by [rotation] degrees. */
@Composable
fun PlanetDisc(image: ImageBitmap, rotation: Float, modifier: Modifier = Modifier) {
    Canvas(modifier) {
        rotate(rotation) {
            drawImage(image, IntOffset.Zero, IntSize(image.width, image.height), IntOffset.Zero,
                IntSize(size.width.roundToInt(), size.height.roundToInt()))
        }
    }
}

/**
 * Something still being made: a soft light sweeping across, so a sphere that is stitching
 * looks alive rather than missing.
 */
@Composable
fun Developing(modifier: Modifier = Modifier, round: Boolean = false) {
    val c = on
    val t = rememberInfiniteTransition(label = "developing")
    val x by t.animateFloat(-1f, 2f, infiniteRepeatable(tween(1600, easing = LinearEasing)), label = "sweep")
    Canvas(modifier) {
        val brush = Brush.linearGradient(
            0f to Color.Transparent, 0.5f to c.text.copy(alpha = 0.10f), 1f to Color.Transparent,
            start = Offset(size.width * (x - 0.5f), 0f), end = Offset(size.width * (x + 0.5f), size.height),
        )
        if (round) drawCircle(c.chip) else drawRect(c.chip)
        if (round) drawCircle(brush) else drawRect(brush)
    }
}

/** A progress ring with a bright head that breathes while it waits. */
@Composable
fun ProgressRing(fraction: Float, modifier: Modifier = Modifier, width: Float = 3f, color: Color = on.accentInk, track: Color = on.track) {
    val t = rememberInfiniteTransition(label = "ring")
    val breathe by t.animateFloat(0.55f, 1f, infiniteRepeatable(tween(900), RepeatMode.Reverse), label = "breathe")
    Canvas(modifier) {
        val sw = width.dp.toPx()
        val inset = sw / 2
        val box = Size(size.width - sw, size.height - sw)
        drawArc(track, 0f, 360f, false, Offset(inset, inset), box, style = Stroke(sw))
        val sweep = 360f * fraction.coerceIn(0f, 1f)
        drawArc(color, -90f, sweep, false, Offset(inset, inset), box, style = Stroke(sw, cap = StrokeCap.Round))
        // The head.
        val a = (-90f + sweep) * PI.toFloat() / 180f
        val r = box.width / 2
        drawCircle(color.copy(alpha = breathe), sw * 1.1f, Offset(size.width / 2 + r * cos(a), size.height / 2 + r * sin(a)))
    }
}

/** A number that rolls to its next value: up when it grows, down when it shrinks. */
@Composable
fun RollingNumber(value: Int, style: TextStyle, color: Color, modifier: Modifier = Modifier) {
    AnimatedContent(
        targetState = value,
        transitionSpec = {
            val up = targetState > initialState
            (slideInVertically(Motion.bouncy()) { h -> if (up) h else -h } + fadeIn(tween(160))) togetherWith
                (slideOutVertically(Motion.settled()) { h -> if (up) -h else h } + fadeOut(tween(120))) using
                SizeTransform(clip = true)
        },
        label = "rolling",
        modifier = modifier,
    ) { v -> Text(v.toString(), style = style, color = color) }
}

/** A wireframe globe turning slowly: the empty gallery's illustration. */
@Composable
fun SpinningGlobe(modifier: Modifier = Modifier) {
    val c = on
    val t = rememberInfiniteTransition(label = "globe")
    val spin by t.animateFloat(0f, 1f, infiniteRepeatable(tween(9000, easing = LinearEasing)), label = "spin")
    Canvas(modifier) {
        val r = size.minDimension / 2 * 0.92f
        val cx = size.width / 2
        val cy = size.height / 2
        val sw = 1.4.dp.toPx()
        drawCircle(c.muted, r, Offset(cx, cy), style = Stroke(sw))
        // Parallels.
        for (k in -2..2) {
            if (k == 0) continue
            val lat = k * 30f * PI.toFloat() / 180f
            val y = cy - r * sin(lat)
            val rr = r * cos(lat)
            drawOval(c.muted.copy(alpha = 0.55f), Offset(cx - rr, y - rr * 0.12f), Size(2 * rr, rr * 0.24f), style = Stroke(sw))
        }
        drawLine(c.accentInk, Offset(cx - r, cy), Offset(cx + r, cy), sw * 1.4f)
        // Meridians, turning.
        for (k in 0 until 6) {
            val phase = (spin + k / 6f) % 1f
            val w = r * cos(phase * PI.toFloat())
            val front = sin(phase * PI.toFloat()) > 0
            drawOval(c.muted.copy(alpha = if (front) 0.8f else 0.25f), Offset(cx - kotlin.math.abs(w), cy - r), Size(2 * kotlin.math.abs(w), 2 * r), style = Stroke(sw))
        }
    }
}

/** Shared bounds when the scopes are there, nothing otherwise (previews, tests). */
@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
fun Modifier.sharedSphere(key: String, scope: AnimatedVisibilityScope?): Modifier {
    val shared = LocalSharedScope.current ?: return this
    if (scope == null) return this
    return with(shared) {
        this@sharedSphere.sharedBounds(
            rememberSharedContentState(key), scope,
            boundsTransform = { _, _ -> Motion.settled() },
        )
    }
}
