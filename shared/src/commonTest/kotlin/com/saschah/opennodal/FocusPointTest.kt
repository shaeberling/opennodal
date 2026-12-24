package com.saschah.opennodal

import com.saschah.opennodal.capture.FocusPoint
import com.saschah.opennodal.capture.focusPoints
import com.saschah.opennodal.platform.GrayFrame
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class FocusPointTest {
    private val w = 480
    private val h = 640

    /** A wall lit from one side, with sensor noise; [draw] puts something on it (null: the wall). */
    private fun wall(draw: (x: Int, y: Int) -> Int? = { _, _ -> null }): GrayFrame {
        val r = Random(7)
        return GrayFrame(0, w, h, ByteArray(w * h) { i ->
            val x = i % w
            val y = i / w
            ((draw(x, y) ?: (120 + 60 * x / w)) + r.nextInt(-8, 9)).coerceIn(0, 255).toByte()
        })
    }

    private fun stripes(x: Int, y: Int) = if ((x / 12 + y / 20) % 2 == 0) 40 else 200
    private fun FocusPoint.near(px: Float, py: Float) = kotlin.math.abs(x - px) < 0.15f && kotlin.math.abs(y - py) < 0.15f

    @Test
    fun aBareWallHasNowhereToFocus() = assertEquals(emptyList(), focusPoints(wall()))

    @Test
    fun theMiddleWinsWhenAnythingIsThere() {
        val f = focusPoints(wall { x, y -> if (y > 480 || (x in 220..260 && y in 300..340)) stripes(x, y) else null })
        assertEquals(1, f.size)
        assertTrue(f[0].x == 0.5f && f[0].y == 0.5f, "$f")
    }

    @Test
    fun aBareMiddleGivesWayToWhatIsThere() {
        // A screen at the bottom left, a small picture at the top right.
        val f = focusPoints(wall { x, y -> if ((x < 200 && y > 480) || (x in 380..440 && y in 60..140)) stripes(x, y) else null })
        assertEquals(2, f.size, "$f")
        assertTrue(f[0].y > 0.7f && f[0].x < 0.5f, "$f")
        assertTrue(f[1].near(0.85f, 0.16f), "$f")
    }

    @Test
    fun aLampIsNoPlaceToFocus() {
        val f = focusPoints(wall { x, y -> if (x in 200..280 && y in 60..160) 255 else if (x > 380 && y > 540) stripes(x, y) else null })
        assertTrue(f.isNotEmpty() && f[0].near(0.9f, 0.9f), "$f")
    }
}
