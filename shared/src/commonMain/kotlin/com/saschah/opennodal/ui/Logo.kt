package com.saschah.opennodal.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

// The logo: a sphere inside an open ring, lit by a dot on the ring: the next shot, which closes
// it. Units are those of docs/logo.svg (a ring of radius 364 about the centre).
private const val RING = 364f
private const val RING_WIDTH = 66f
private const val SPHERE = 236f
private const val DOT = 66f
/** Where the dot rests, and the half-gap the ring leaves around it (degrees, clockwise from 3 o'clock). */
private const val REST = -45f
private const val GAP = 26f

/**
 * The logo, alive: the dot goes round once, drawing the ring behind it and carrying the light
 * around the sphere; then the light breathes. With [progress] the ring is that far round and the dot leads it, so something
 * that finishes ends as the logo. It stays upright however the phone is turned.
 */
@Composable
fun Logo(modifier: Modifier = Modifier, progress: (() -> Float)? = null) {
    val c = on
    val intro = remember { Animatable(if (progress == null) 0f else 1f) }
    LaunchedEffect(Unit) { intro.animateTo(1f, tween(1300, delayMillis = 120, easing = FastOutSlowInEasing)) }
    val t = rememberInfiniteTransition(label = "logo")
    val glow by t.animateFloat(0f, 1f, infiniteRepeatable(tween(3_200, easing = LinearEasing)), label = "glow")
    val upright by rememberUpright()
    Canvas(modifier) {
        rotate(upright) { drawLogo(
            progress = (progress?.invoke() ?: intro.value).coerceIn(0f, 1f),
            glow = 0.7f + 0.3f * sin(glow * 2 * PI.toFloat()),
            ring = if (c.dark) Lime else c.text, dot = if (c.dark) Color.White else Color(0xFFA6D518),
        ) }
    }
}

fun DrawScope.drawLogo(progress: Float = 1f, glow: Float = 1f, ring: Color = Lime, dot: Color = Color.White) {
    val u = size.minDimension / (2 * (RING + RING_WIDTH / 2 + 6))
    val o = center
    val dotDeg = REST + 360f * progress
    val dotAt = Offset(o.x + RING * u * cos(dotDeg * PI.toFloat() / 180), o.y + RING * u * sin(dotDeg * PI.toFloat() / 180))

    // The sphere, lit from the dot: the light goes round with it.
    val r = SPHERE * u
    val toDot = Offset(cos(dotDeg * PI.toFloat() / 180), sin(dotDeg * PI.toFloat() / 180))
    val lit = o + toDot * (r * 0.52f)
    drawCircle(
        Brush.radialGradient(
            0f to Color(0xFFF6FFD2), 0.18f + 0.17f * glow to Lime, 0.75f to Color(0xFF35B27E), 1f to Color(0xFF0E5A52),
            center = lit, radius = r * 1.4f,
        ),
        r, o,
    )

    // The ring, open around the dot: its start draws back as the dot comes round to it.
    val box = Offset(o.x - RING * u, o.y - RING * u)
    val full = Size(2 * RING * u, 2 * RING * u)
    val stroke = Stroke(RING_WIDTH * u, cap = StrokeCap.Round)
    if (progress < 1f) drawArc(ring.copy(alpha = 0.13f * (1f - progress)), 0f, 360f, false, box, full, style = stroke)
    val room = GAP * ((progress - 0.8f) / 0.2f).coerceIn(0f, 1f)
    val sweep = 360f * progress - GAP - room
    if (sweep > 0) drawArc(ring, REST + room, sweep, false, box, full, style = stroke)
    val halo = DOT * u * 2.4f
    drawCircle(Brush.radialGradient(listOf(dot.copy(alpha = 0.5f * glow), Color.Transparent), dotAt, halo), halo, dotAt)
    drawCircle(dot, DOT * u, dotAt)
}
