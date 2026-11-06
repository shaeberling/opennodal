package com.saschah.opensphere

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Matrix
import com.saschah.opensphere.math.Mat3
import com.saschah.opensphere.math.Vec3
import com.saschah.opensphere.ui.homographyMatrix
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertTrue

class PerspectiveTest {
    // The up cube face seen from the horizon: h22 is negative, and w = depth must stay positive.
    private val h = Mat3(doubleArrayOf(700.0 * 2 / 1024, 540.0 * 2 / 1024, -700.0 - 540.0, 0.0, 1200.0 * 2 / 1024, -700.0 - 1200.0, 0.0, 2.0 / 1024, -1.0))

    @Test
    fun keepsWPositiveWhereTheHomographyIsInFront() {
        val m = homographyMatrix(h)
        val x = 512.0
        val y = 1000.0 // near the face's front edge: depth t = 2y/1024 - 1 > 0
        val depth = (h * Vec3(x, y, 1.0)).z
        assertTrue(depth > 0)
        val v = m.values
        val w = v[Matrix.Perspective0] * x + v[Matrix.Perspective1] * y + v[Matrix.Perspective2]
        assertTrue(w > 0, "w = $w")
    }

    @Test
    fun mapsLikeTheHomography() {
        val m = homographyMatrix(h)
        val x = 300.0
        val y = 900.0
        val p = h * Vec3(x, y, 1.0)
        val mapped = m.map(Offset(x.toFloat(), y.toFloat()))
        assertTrue(abs(mapped.x - p.x / p.z) < 0.05 && abs(mapped.y - p.y / p.z) < 0.05, "$mapped vs ${p.x / p.z}, ${p.y / p.z}")
    }
}
