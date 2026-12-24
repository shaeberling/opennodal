package com.saschah.opennodal.capture

import com.saschah.opennodal.platform.GrayFrame
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max

/** Where to focus, 0..1 across and down the upright picture. [detail]: how much there is to focus on, 0..40. */
data class FocusPoint(val x: Float, val y: Float, val detail: Float)

/**
 * Where the camera can focus in [picture]: the middle if anything is there, else the places with
 * detail, best first and at most two, the nearer to the middle the better. On a bare wall autofocus
 * finds nothing, may say it did, and leaves the lens at its default. Empty when all of it is bare.
 */
fun focusPoints(picture: GrayFrame): List<FocusPoint> {
    // A quarter of a megapixel at most: noise averages out, and what is left are real edges.
    val shrink = max(1, picture.width / 240)
    val w = picture.width / shrink
    val h = picture.height / shrink
    if (w < 40 || h < 40) return emptyList()
    val g = FloatArray(w * h)
    for (y in 0 until h) for (x in 0 until w) {
        var sum = 0
        for (dy in 0 until shrink) for (dx in 0 until shrink) {
            sum += picture.pixels[(y * shrink + dy) * picture.width + x * shrink + dx].toInt() and 0xff
        }
        g[y * w + x] = sum.toFloat() / (shrink * shrink)
    }
    val soft = FloatArray(w * h)
    for (y in 1 until h - 1) for (x in 1 until w - 1) {
        var sum = 0f
        for (dy in -1..1) for (dx in -1..1) sum += g[(y + dy) * w + x + dx]
        soft[y * w + x] = sum / 9
    }

    fun detail(cx: Float, cy: Float): Float {
        val x0 = max(3, ((cx - WINDOW / 2) * w).toInt())
        val x1 = minOf(w - 3, ((cx + WINDOW / 2) * w).toInt())
        val y0 = max(3, ((cy - WINDOW / 2) * h).toInt())
        val y1 = minOf(h - 3, ((cy + WINDOW / 2) * h).toInt())
        var sum = 0f
        var glare = 0
        for (y in y0 until y1) for (x in x0 until x1) {
            val i = y * w + x
            // The step across four pixels: large even while the picture is still out of focus.
            val e = max(abs(soft[i + 2] - soft[i - 2]), abs(soft[i + 2 * w] - soft[i - 2 * w]))
            sum += (e - NOISE).coerceIn(0f, 40f)
            if (g[i] >= 250) glare++
        }
        val n = (x1 - x0) * (y1 - y0)
        // A lamp or a window has an edge, but its glow misleads autofocus.
        return if (glare > 0.15f * n) 0f else sum / n
    }

    val middle = FocusPoint(0.5f, 0.5f, detail(0.5f, 0.5f))
    if (middle.detail >= ENOUGH) return listOf(middle)
    val found = ArrayList<Pair<Float, FocusPoint>>()
    for (r in 0 until 9) for (c in 0 until 7) {
        val x = WINDOW / 2 + (1 - WINDOW) * c / 6
        val y = WINDOW / 2 + (1 - WINDOW) * r / 8
        val d = detail(x, y)
        if (d >= ENOUGH) found += minOf(d, PLENTY) * (1 - hypot(x - 0.5f, y - 0.5f)) to FocusPoint(x, y, d)
    }
    val best = found.maxByOrNull { it.first }?.second ?: return emptyList()
    val other = found.filter { hypot(it.second.x - best.x, it.second.y - best.y) > 0.25f }.maxByOrNull { it.first }?.second
    return listOfNotNull(best, other)
}

/** The side of the area looked at, of the picture's. */
private const val WINDOW = 0.2f
/** Steps up to this are noise and shading (of 255). */
private const val NOISE = 8f
/** Recorded photos: bare walls stay under 0.5, a wall with a plain box on it reaches 2, furniture 5 to 20. */
private const val ENOUGH = 1.5f
private const val PLENTY = 12f
