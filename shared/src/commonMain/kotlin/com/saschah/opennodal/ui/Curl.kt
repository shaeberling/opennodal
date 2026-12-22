package com.saschah.opennodal.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageShader
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.VertexMode
import androidx.compose.ui.graphics.Vertices
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import kotlin.math.PI
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.tan

/** The horizon lies at this fraction of a little planet's radius; the rim is what is left of the sky. */
const val PLANET_HORIZON = 0.5

/** Where on the panorama (0 at the top) the planet's rim is. */
private val RIM_V = (1 - 2 * atan(1 / PLANET_HORIZON) / PI).toFloat()

/**
 * A panorama on its way to being a little planet: the strip bends down at both ends, its lower
 * edge drawing in, until the ends meet and the ground closes to a point. That is what a little
 * planet is, so nothing is faked: [t] = 0 is the card's picture, 1 the planet's, and between them
 * every point moves on a smooth path.
 *
 * All in pixels, for a card of [w] x [h] and a planet of radius [r]; about the middle of the shape.
 */
class Curl(private val w: Float, private val h: Float, private val r: Float, imageW: Int, imageH: Int, private val t: Float) {
    private val angle = 2 * PI.toFloat() * max(t, 0.001f)
    private val inner = w * (1 - t) / angle
    private val height = mix(h, r, t)

    // What the flat card shows of the picture: its middle, filling the card.
    private val scale = max(w / imageW, h / imageH)
    private val u0 = (1 - mix(w / (imageW * scale), 1f, t)) / 2
    private val flatV = (1 - h / (imageH * scale)) / 2
    private val top = mix(flatV, RIM_V, t)
    private val bottom = mix(1 - flatV, 1f, t)

    /** Moves the middle of the shape's bounds to the origin. */
    private val shift = run {
        val outer = inner + height
        val end = cos(PI.toFloat() * t)
        val lowest = -min(inner * end, outer * end)
        (outer - lowest) / 2
    }

    /**
     * Bending alone, the shape would swell half way. It narrows steadily from the card to the
     * planet instead, a little ahead of its journey, so it is out of its neighbours' way.
     */
    private val fit = run {
        val wide = 2 * (inner + height) * if (t < 0.5f) sin(angle / 2) else 1f
        val lead = 1 - (1 - t) * (1 - t)
        mix(w, 2 * r, lead) / wide
    }

    /** Across ([x], 0..1) and up ([s], 0 the ground, 1 the sky) to a place on the canvas. */
    fun place(x: Float, s: Float): Offset {
        val v = mix(bottom, top, s)
        // From the nadir, as littlePlanet() projects it.
        val polar = r * (PLANET_HORIZON * tan((1 - v) * PI / 2)).toFloat()
        val rho = inner + mix(s * h, polar, t)
        val phi = (x - 0.5f) * angle
        return Offset(rho * sin(phi), shift - rho * cos(phi)) * fit
    }

    /** The same point in the picture, in fractions of it. */
    fun source(x: Float, s: Float) = Offset(mix(u0, 1 - u0, x), mix(bottom, top, s))

    /** The outline, with the card's rounded corners ([corner] pixels) while it has any. */
    fun outline(corner: Float): Path {
        val rx = corner / w
        val ry = corner / h
        val p = Path()
        var first = true
        fun to(x: Float, s: Float) {
            val o = place(x.coerceIn(0f, 1f), s.coerceIn(0f, 1f))
            if (first) p.moveTo(o.x, o.y) else p.lineTo(o.x, o.y)
            first = false
        }
        fun corner(cx: Float, cs: Float, from: Float) {
            for (i in 0..6) {
                val a = (from + i / 6f * 90) * PI.toFloat() / 180
                to(cx + rx * cos(a), cs + ry * sin(a))
            }
        }
        for (i in 0..EDGE) to(mix(rx, 1 - rx, i / EDGE.toFloat()), 0f)
        corner(1 - rx, ry, -90f)
        corner(1 - rx, 1 - ry, 0f)
        for (i in 0..EDGE) to(mix(1 - rx, rx, i / EDGE.toFloat()), 1f)
        corner(rx, 1 - ry, 90f)
        corner(rx, ry, 180f)
        p.close()
        return p
    }

    companion object {
        private const val EDGE = 48
        private fun mix(a: Float, b: Float, t: Float) = a + (b - a) * t
    }
}

private const val COLS = 36
private const val ROWS = 10
private val GRID: List<Int> = buildList {
    for (j in 0 until ROWS) for (i in 0 until COLS) {
        val a = j * (COLS + 1) + i
        val b = a + COLS + 1
        add(a); add(a + 1); add(b)
        add(a + 1); add(b + 1); add(b)
    }
}
private val WHITE: List<Color> = List((COLS + 1) * (ROWS + 1)) { Color.White }

/** A sphere between its [card] (t = 0) and its [disc] (t = 1). Android before 10 draws no meshes: there the ground colour stands in. */
fun DrawScope.drawCurl(thumb: SphereThumb?, card: Rect, disc: Rect, t: Float, corner: Float, ground: Color) {
    fun mix(a: Float, b: Float) = a + (b - a) * t
    val at = Offset(mix(card.center.x, disc.center.x), mix(card.center.y, disc.center.y))
    val r = disc.width / 2
    val img = thumb?.pano
    val curl = Curl(card.width, card.height, r, img?.width ?: 1024, img?.height ?: 512, t)
    drawContext.transform.translate(at.x, at.y)
    // The corners go as the bend sets in.
    clipPath(curl.outline(corner * (1 - t / 0.4f).coerceIn(0f, 1f))) {
        drawRect(ground, Offset(-size.width * 2, -size.height * 2), size * 4f)
        if (img != null) drawIntoCanvas { canvas ->
            val n = (COLS + 1) * (ROWS + 1)
            val place = ArrayList<Offset>(n)
            val source = ArrayList<Offset>(n)
            for (j in 0..ROWS) for (i in 0..COLS) {
                val x = i / COLS.toFloat()
                val s = j / ROWS.toFloat()
                place += curl.place(x, s)
                source += curl.source(x, s).let { Offset(it.x * img.width, it.y * img.height) }
            }
            val paint = Paint().apply {
                shader = thumb.shader
                filterQuality = FilterQuality.Low
            }
            canvas.drawVertices(Vertices(VertexMode.Triangles, place, source, WHITE, GRID), BlendMode.Modulate, paint)
        }
    }
    // The last of it hands over to the planet itself, which has no seam.
    val done = ((t - 0.86f) / 0.14f).coerceIn(0f, 1f)
    if (done > 0f && thumb != null) {
        val d = (2 * r).roundToInt()
        clipPath(Path().apply { addOval(Rect(Offset.Zero, r)) }) {
            drawImage(thumb.planet, IntOffset.Zero, IntSize(thumb.planet.width, thumb.planet.height),
                IntOffset(-r.roundToInt(), -r.roundToInt()), IntSize(d, d), alpha = done)
        }
    }
    drawContext.transform.translate(-at.x, -at.y)
}
