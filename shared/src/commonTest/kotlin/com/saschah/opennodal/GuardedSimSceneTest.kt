package com.saschah.opennodal

import com.saschah.opennodal.core.GuardedSimScene
import com.saschah.opennodal.core.OS_ERR_ARGS
import com.saschah.opennodal.core.OS_OK
import com.saschah.opennodal.core.SimOptions
import com.saschah.opennodal.core.SimScene
import com.saschah.opennodal.math.Quaternion
import kotlin.test.Test
import kotlin.test.assertEquals

class GuardedSimSceneTest {
    private val q = Quaternion(1.0, 0.0, 0.0, 0.0)

    private class Fake : SimScene {
        var closes = 0
        var during: () -> Unit = {}
        override val options = SimOptions()
        override fun renderRgba(q: Quaternion, exposure: Double, width: Int, height: Int, out: ByteArray): Int {
            during()
            return OS_OK
        }
        override fun captureJpeg(q: Quaternion, exposure: Double, path: String): Int {
            during()
            return OS_OK
        }
        override fun close() { closes++ }
    }

    @Test
    fun closingDuringARenderWaitsForIt() {
        val fake = Fake()
        val scene = GuardedSimScene(fake)
        // A photo is being taken, with a preview render inside it, when the screen goes.
        fake.during = {
            fake.during = {
                scene.close()
                assertEquals(0, fake.closes)
            }
            assertEquals(OS_OK, scene.renderRgba(q, 1.0, 1, 1, ByteArray(4)))
            assertEquals(0, fake.closes, "the photo is still rendering")
        }
        assertEquals(OS_OK, scene.captureJpeg(q, 1.0, "x"))
        assertEquals(1, fake.closes)
    }

    @Test
    fun aClosedSceneRendersNothingAndClosesOnce() {
        val fake = Fake()
        val scene = GuardedSimScene(fake)
        scene.close()
        scene.close()
        fake.during = { error("rendered after close") }
        assertEquals(OS_ERR_ARGS, scene.captureJpeg(q, 1.0, "x"))
        assertEquals(1, fake.closes)
    }
}
