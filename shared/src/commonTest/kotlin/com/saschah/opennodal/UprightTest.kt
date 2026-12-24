package com.saschah.opennodal

import com.saschah.opennodal.ui.Upright
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class UprightTest {
    private val dt = 1 / 120f

    /** Holds the phone turned [deg] counter-clockwise, leaning back so that [inPlane] of gravity is in the screen. */
    private fun Upright.hold(deg: Float, seconds: Float = dt, inPlane: Float = 1f) {
        val a = deg * PI.toFloat() / 180
        repeat((seconds / dt).toInt().coerceAtLeast(1)) { step(inPlane * sin(a), inPlane * cos(a), dt) }
    }

    @Test
    fun startsUprightWithoutSwinging() {
        val u = Upright()
        u.hold(90f)
        assertEquals(90f, u.degrees, 0.01f)
    }

    @Test
    fun followsTheHandClosely() {
        val u = Upright()
        u.hold(0f)
        // Twice round at half a turn per second: never far behind, and no jump where the angle wraps.
        var deg = 0f
        var worst = 0f
        while (deg < 720f) {
            deg += 180f * dt
            u.hold(deg)
            worst = maxOf(worst, abs(u.degrees - deg))
        }
        assertTrue(worst < 10f, "behind by $worst")
        u.hold(deg, 0.5f)
        assertEquals(deg, u.degrees, 0.1f)
    }

    @Test
    fun restsWhenThePhoneLiesFlat() {
        val u = Upright()
        u.hold(30f, 0.5f)
        // Flat on a table, what is left of gravity in the screen points anywhere.
        for (deg in listOf(200f, 90f, 310f)) u.hold(deg, 0.5f, inPlane = 0.05f)
        assertEquals(30f, u.degrees, 0.5f)
        u.hold(-40f, 1f)
        assertEquals(-40f, u.degrees, 0.1f)
    }

    @Test
    fun isUprightAtOnceAfterAPause() {
        val u = Upright()
        u.hold(0f, 0.5f)
        u.step(-1f, 0f, 5f)
        assertEquals(-90f, u.degrees, 0.01f)
    }
}
