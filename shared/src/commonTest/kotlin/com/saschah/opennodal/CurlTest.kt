package com.saschah.opennodal

import com.saschah.opennodal.ui.Curl
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The panorama that curls into a little planet: flat at one end, the planet at the other. */
class CurlTest {
    private val w = 1000f
    private val h = 476f
    private val r = 230f
    private fun curl(t: Float) = Curl(w, h, r, 1024, 512, t)

    @Test
    fun startsAsTheCard() {
        val c = curl(0f)
        for ((x, s) in listOf(0f to 0f, 1f to 0f, 0f to 1f, 1f to 1f, 0.5f to 0.5f)) {
            val p = c.place(x, s)
            assertEquals((x - 0.5f) * w, p.x, 2f)
            assertEquals((0.5f - s) * h, p.y, 2f)
        }
    }

    @Test
    fun endsAsThePlanet() {
        val c = curl(1f)
        // The middle of the panorama at the top, the right of it to the right, the ends meeting below.
        c.place(0.5f, 1f).let { assertEquals(0f, it.x, 0.5f); assertEquals(-r, it.y, 0.5f) }
        c.place(0.75f, 1f).let { assertEquals(r, it.x, 0.5f); assertEquals(0f, it.y, 0.5f) }
        val a = c.place(0f, 1f)
        val b = c.place(1f, 1f)
        assertTrue((a - b).getDistance() < 0.5f && abs(a.y - r) < 0.5f, "$a $b")
        // The ground is the centre.
        for (x in listOf(0f, 0.3f, 0.8f)) assertTrue(c.place(x, 0f).getDistance() < 0.5f)
    }

    @Test
    fun movesWithoutJumps() {
        var last = curl(0f)
        for (i in 1..200) {
            val c = curl(i / 200f)
            for (x in listOf(0f, 0.25f, 0.5f, 1f)) for (s in listOf(0f, 0.5f, 1f)) {
                val d = (c.place(x, s) - last.place(x, s)).getDistance()
                assertTrue(d < 40f, "step $i at $x, $s: $d px")
            }
            last = c
        }
    }
}
