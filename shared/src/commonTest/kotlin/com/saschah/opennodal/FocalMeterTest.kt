package com.saschah.opennodal

import com.saschah.opennodal.capture.FocalMeter
import com.saschah.opennodal.math.DEG
import com.saschah.opennodal.math.Quaternion
import com.saschah.opennodal.math.Vec3
import com.saschah.opennodal.platform.GrayFrame
import com.saschah.opennodal.platform.LensId
import com.saschah.opennodal.settings.LensCheck
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FocalMeterTest {
    private fun frame(i: Int) = GrayFrame(i.toLong(), 1, 1, ByteArray(1))
    private fun upright(yawDeg: Double) =
        Quaternion.fromAxisAngle(Vec3(0.0, 0.0, 1.0), yawDeg * DEG) * Quaternion.fromAxisAngle(Vec3(1.0, 0.0, 0.0), 90 * DEG)

    /** Turns degree by degree, each pair reading the next of [readings]. */
    private fun turn(degrees: Int, readings: List<Double?>): FocalMeter {
        var n = 0
        val m = FocalMeter { _, _, _, _ -> readings[n++ % readings.size] }
        for (d in 0..degrees) m.offer(frame(d), upright(d.toDouble()))
        return m
    }

    @Test
    fun agreeingPairsGiveTheirMedianDespiteAnOutlier() {
        val m = turn(90, listOf(1.36, 1.38, null, 1.35, 1.7, 1.37, 1.37, 1.39))
        assertTrue(abs(assertNotNull(m.scale) - 1.37) < 0.02, "$m")
        assertEquals(1f, m.progress)
    }

    @Test
    fun aPhoneThatDoesNotTurnTellsNothing() {
        val m = FocalMeter { _, _, _, _ -> error("compared without a turn") }
        repeat(100) { m.offer(frame(it), upright(it % 3.0)) }
        assertNull(m.scale)
        assertEquals(0f, m.progress)
    }

    @Test
    fun disagreeingPairsAreNoAnswer() {
        val m = turn(180, listOf(0.7, 1.0, 1.3, 1.6))
        assertNull(m.scale)
        assertTrue(m.hopeless)
    }

    @Test
    fun onlyAClearDifferenceReplacesWhatTheCameraSays() {
        // Hand-held captures from a phone that reports its focal length well read 1.02 to 1.08.
        for (s in listOf(0.95, 1.0, 1.08, 1.14)) assertEquals(1.0, FocalMeter.correction(s))
        assertEquals(1.37, FocalMeter.correction(1.37))
        assertEquals(0.75, FocalMeter.correction(0.75))
    }

    @Test
    fun aCorrectionIsCheckedAgainAfterASystemUpdate() {
        val before = LensId("a", "1")
        val after = LensId("a", "2")
        val wrong = LensCheck("a", "1", 1.37, 58.0)
        assertTrue(wrong.fits(before))
        assertFalse(wrong.fits(after))
        assertTrue(wrong.copy(scale = 1.0).fits(after))
        assertFalse(wrong.fits(LensId("b", "1")))
    }
}
