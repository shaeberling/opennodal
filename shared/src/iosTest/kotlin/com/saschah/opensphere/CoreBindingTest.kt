package com.saschah.opensphere

import com.saschah.opensphere.core.OS_OK
import com.saschah.opensphere.core.StitchOptions
import com.saschah.opensphere.core.platformStitchCore
import com.saschah.opensphere.session.StitchReport
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** The cinterop binding against the real core (the archive linked into the test binary). */
class CoreBindingTest {
    private val core = platformStitchCore()

    @Test
    fun versionIsReported() {
        assertTrue(core.version.isNotBlank())
    }

    @Test
    fun planHasTheDocumentedTwentySixShots() {
        val t = core.planTargets(54.0, 69.0, 0.3, 1, 1)
        assertEquals(30, t.size)
        // Sessions from before plan versions keep their 26 targets.
        assertEquals(26, core.planTargets(54.0, 69.0, 0.3, 1, 1, version = 1).size)
        assertEquals(90.0, t.first().pitchDeg)
        assertEquals(-90.0, t.last().pitchDeg)
        assertEquals(10, t.count { it.pitchDeg == 0.0 })
    }

    @Test
    fun stitchingAMissingSessionFailsWithAReport() {
        var calls = 0
        val out = core.stitch("/nonexistent/session", "/tmp/never.jpg", StitchOptions(preview = true)) { _, _ -> calls++; false }
        assertNotEquals(OS_OK, out.code)
        val report = StitchReport.parse(out.reportJson)
        assertTrue(report != null && !report.ok, out.reportJson)
    }
}
