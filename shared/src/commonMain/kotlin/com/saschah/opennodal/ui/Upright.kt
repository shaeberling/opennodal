package com.saschah.opennodal.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.FloatState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.saschah.opennodal.platform.createGravitySource
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.hypot

/**
 * Keeps something upright in the hand: a needle on a stiff spring towards "up", with just enough
 * give to feel like a thing with weight. Lying flat a phone has no up, so there the needle rests.
 */
class Upright {
    /** Clockwise turn, on the phone itself, that points up; continuous, so it can pass 360. */
    var degrees = 0f
        private set
    private var velocity = 0f
    private var started = false

    /** Up is ([x], [y]) along the phone's right and top edges, in units of gravity; [dt] in seconds. */
    fun step(x: Float, y: Float, dt: Float) {
        // Within about 7 degrees of flat nothing pulls; from about 20 on, all of it does.
        val s = ((hypot(x, y) - 0.12f) / 0.22f).coerceIn(0f, 1f)
        val pull = s * s * (3 - 2 * s)
        val target = atan2(x, y) * 180 / PI.toFloat()
        if (!started || dt > 0.25f) {
            // First seen, or back after a pause: already upright, not swinging into place.
            if (pull > 0) {
                degrees += shortest(target - degrees)
                started = true
            }
            velocity = 0f
            return
        }
        val n = ceil(dt / 0.004f).toInt().coerceAtLeast(1)
        val h = dt / n
        repeat(n) {
            velocity += (pull * STIFF * STIFF * shortest(target - degrees) - 2 * DAMPING * STIFF * velocity) * h
            degrees += velocity * h
        }
    }

    private fun shortest(d: Float) = d - 360f * kotlin.math.round(d / 360f)

    private companion object {
        /** Natural frequency (rad/s) and damping ratio: 45 ms behind the hand, 5 % past where it stops. */
        const val STIFF = 30f
        const val DAMPING = 0.68f
    }
}

/** Clockwise degrees that keep something on this screen upright however the phone is held. Read it while drawing. */
@Composable
fun rememberUpright(): FloatState {
    val gravity = remember { createGravitySource() }
    val angle = remember { mutableFloatStateOf(0f) }
    LifecycleResumeEffect(gravity) {
        gravity.start()
        onPauseOrDispose { gravity.stop() }
    }
    LaunchedEffect(gravity) {
        val needle = Upright()
        var last = 0L
        while (true) withFrameNanos { now ->
            val up = gravity.up
            if (up != null) {
                needle.step(up.x, up.y, if (last == 0L) 0f else (now - last) * 1e-9f)
                last = now
                // The system may have turned the screen's contents already.
                val a = needle.degrees - 90f * gravity.quarterTurns()
                if (abs(a - angle.floatValue) > 0.02f) angle.floatValue = a
            }
        }
    }
    return angle
}
