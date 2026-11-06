package com.saschah.opensphere

import com.saschah.opensphere.capture.OrientationBuffer
import com.saschah.opensphere.capture.OrientationSample
import com.saschah.opensphere.math.Quaternion
import com.saschah.opensphere.math.Vec3
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OrientationBufferTest {
    private fun rotZ(rad: Double) = Quaternion.fromAxisAngle(Vec3.Z, rad)

    @Test
    fun slerpsBetweenSamples() {
        val b = OrientationBuffer()
        b.add(OrientationSample(1_000_000_000L, rotZ(0.0)))
        b.add(OrientationSample(1_010_000_000L, rotZ(0.2)))
        val mid = assertNotNull(b.at(1_005_000_000L))
        assertTrue(abs(Quaternion.angle(mid, rotZ(0.1))) < 1e-9)
        val quarter = assertNotNull(b.at(1_002_500_000L))
        assertTrue(abs(Quaternion.angle(quarter, rotZ(0.05))) < 1e-9)
    }

    @Test
    fun extrapolatesOnlyALittle() {
        val b = OrientationBuffer()
        b.add(OrientationSample(100L, rotZ(0.0)))
        b.add(OrientationSample(200L, rotZ(0.1)))
        assertNotNull(b.at(200L + 10_000_000L))
        assertNull(b.at(200L + 100_000_000L))
        assertNull(b.at(100L - 100_000_000L))
    }

    @Test
    fun ringBufferKeepsTheNewest() {
        val b = OrientationBuffer(capacity = 8)
        for (i in 0 until 20) b.add(OrientationSample(i * 10_000_000L, rotZ(i * 0.01)))
        assertEquals(8, b.count)
        assertEquals(190_000_000L, b.latest()!!.tNs)
        val q = assertNotNull(b.at(185_000_000L))
        assertTrue(Quaternion.angle(q, rotZ(0.185)) < 1e-9)
    }

    @Test
    fun ignoresOutOfOrderSamples() {
        val b = OrientationBuffer()
        b.add(OrientationSample(200L, rotZ(0.0)))
        b.add(OrientationSample(100L, rotZ(1.0)))
        assertEquals(1, b.count)
    }

    @Test
    fun angularRate() {
        val b = OrientationBuffer()
        // 10 deg/s about Z, sampled at 100 Hz.
        val rate = 10.0 * kotlin.math.PI / 180
        for (i in 0..30) b.add(OrientationSample(i * 10_000_000L, rotZ(rate * i * 0.01)))
        val r = assertNotNull(b.angularRate())
        assertTrue(abs(r - rate) < 1e-6, "rate $r")
    }
}
