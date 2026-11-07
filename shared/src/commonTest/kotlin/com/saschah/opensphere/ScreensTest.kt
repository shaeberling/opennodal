package com.saschah.opensphere

import com.saschah.opensphere.math.DEG
import com.saschah.opensphere.math.cameraForYawPitch
import com.saschah.opensphere.math.worldFromDevice
import com.saschah.opensphere.session.SessionFrame
import com.saschah.opensphere.stitch.StitchJobState
import com.saschah.opensphere.stitch.StitchPhase
import com.saschah.opensphere.stitch.visitStarts
import com.saschah.opensphere.ui.frameDetails
import com.saschah.opensphere.ui.frameTitle
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ScreensTest {
    @Test
    fun backFromTheViewerDoesNotStitchAgain() {
        val done = StitchJobState("s1", StitchPhase.DONE, viewVersion = 2)
        // The first visit stitches; the same visit composed again (back from the viewer) does not.
        assertTrue(visitStarts(lastVisit = null, visit = 1, current = null, sessionId = "s1"))
        assertFalse(visitStarts(lastVisit = 1, visit = 1, current = done, sessionId = "s1"))
        // Pressing Stitch again is a new visit and stitches again.
        assertTrue(visitStarts(lastVisit = 1, visit = 2, current = done, sessionId = "s1"))
        // A new visit while the session is still stitching follows that stitch.
        val running = StitchJobState("s1", StitchPhase.FULL)
        assertFalse(visitStarts(lastVisit = 1, visit = 2, current = running, sessionId = "s1"))
        assertTrue(visitStarts(lastVisit = 1, visit = 2, current = running.copy(sessionId = "s0"), sessionId = "s1"))
    }

    @Test
    fun framesDescribeWhereTheyLooked() {
        val q = worldFromDevice(cameraForYawPitch(-30 * DEG, 45 * DEG)).toArray().toList()
        val f = SessionFrame("frames/0003.jpg", target = 7, q = q, exposureS = 1 / 120.0, iso = 100.0,
            captured = "2026-11-06T22:04:11Z")
        assertEquals("Photo 3 of 26 · target 7", frameTitle(f, 2, 26))
        assertEquals("yaw 330°, pitch +45° · 1/120 s · ISO 100 · 2026-11-06 22:04:11 UTC", frameDetails(f))
        assertEquals("Photo 1 of 1 · extra", frameTitle(f.copy(target = null), 0, 1))
        assertEquals("yaw 330°, pitch +45°", frameDetails(f.copy(exposureS = null, iso = null, captured = null)))
    }
}
