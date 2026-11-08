package com.saschah.opensphere

import com.saschah.opensphere.session.Session
import com.saschah.opensphere.session.SessionCamera
import com.saschah.opensphere.session.SessionDevice
import com.saschah.opensphere.session.SessionFrame
import com.saschah.opensphere.session.SessionPlan
import com.saschah.opensphere.session.SessionStore
import com.saschah.opensphere.session.StitchReport
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okio.Path.Companion.toPath
import okio.fakefilesystem.FakeFileSystem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SessionJsonTest {
    private val session = Session(
        id = "20261106-001234",
        created = "2026-11-06T00:12:34Z",
        device = SessionDevice("android", "Google", "Pixel 9"),
        appVersion = "0.1.0",
        camera = SessionCamera(3000, 4000, 3105.2, intrinsicsSource = "lens_intrinsic_calibration"),
        plan = SessionPlan(54.0, 69.0, 0.3, 1, 1),
        exposureLock = true,
        frames = listOf(SessionFrame("frames/0001.jpg", target = 12, tNs = 1234567890123L, q = listOf(0.7071, 0.7071, 0.0, 0.0), exposureS = 0.008, iso = 50.0)),
    )

    @Test
    fun usesTheDocumentedFieldNames() {
        val obj = Json.parseToJsonElement(session.toJson()).jsonObject
        assertEquals("1", obj["version"]!!.jsonPrimitive.content)
        val cam = obj["camera"]!!.jsonObject
        assertEquals("3000", cam["image_width"]!!.jsonPrimitive.content)
        assertEquals("3105.2", cam["focal_px"]!!.jsonPrimitive.content)
        assertFalse("cx" in cam, "absent optional fields are left out")
        val f = obj["frames"]!!.jsonArray[0].jsonObject
        assertEquals("1234567890123", f["t_ns"]!!.jsonPrimitive.content)
        assertEquals(4, f["q"]!!.jsonArray.size)
        assertTrue("exposure_lock" in obj)
        assertFalse("north_heading_of_y_deg" in obj)
    }

    @Test
    fun roundTrips() {
        assertEquals(session, Session.fromJson(session.toJson()))
    }

    @Test
    fun readsTheDocExample() {
        val text = """{"version":1,"id":"x","device":{"platform":"ios"},"camera":{"image_width":3000,"image_height":4000,"focal_px":3100},
            "frames":[{"file":"frames/0001.jpg","q":[1,0,0,0]}],"something_new":true}"""
        val s = Session.fromJson(text)
        assertEquals(1, s.frames.size)
        assertEquals(3100.0, s.camera.focalPx)
    }

    @Test
    fun storeSavesAndLists() {
        val fs = FakeFileSystem()
        val store = SessionStore("/data/sessions".toPath(), fs)
        store.create(session)
        val list = store.list()
        assertEquals(1, list.size)
        assertEquals(session, list[0].session)
        assertTrue(fs.exists("/data/sessions/${session.id}/frames".toPath()))
    }

    @Test
    fun staleViewFacesAreDroppedOnce() {
        val fs = FakeFileSystem()
        val store = SessionStore("/data/sessions".toPath(), fs)
        val info = store.create(session)
        // Faces from a build before the view was versioned: no marker.
        fs.createDirectories(info.viewDir)
        fs.write(info.viewDir / "full_px.jpg") { writeUtf8("stretched") }
        store.prepareViewDir(info)
        assertFalse(fs.exists(info.viewDir / "full_px.jpg"))
        assertEquals(SessionStore.VIEW_VERSION, fs.read(info.viewDir / SessionStore.VIEW_VERSION_FILE) { readUtf8() })
        // Faces made by this build stay.
        fs.write(info.viewDir / "full_px.jpg") { writeUtf8("placed") }
        store.prepareViewDir(info)
        assertTrue(fs.exists(info.viewDir / "full_px.jpg"))
    }

    @Test
    fun aStitchSaysWhatMadeIt() {
        val fs = FakeFileSystem()
        val store = SessionStore("/data/sessions".toPath(), fs)
        val info = store.create(session)
        assertNull(store.stitchedWith(info))
        // A stitch from before report.json carried it: the panorama's XMP says.
        fs.write(info.panoPath) {
            writeUtf8("\u00ff\u00d8 <x:xmpmeta><GPano:StitchingSoftware>OpenSphere 0.1.0</GPano:StitchingSoftware></x:xmpmeta>")
        }
        assertEquals("OpenSphere 0.1.0", store.stitchedWith(info))
        store.writeText(info.reportPath, """{"ok":true,"software":"OpenSphere 0.1.3 (da2b32b)"}""")
        assertEquals("OpenSphere 0.1.3 (da2b32b)", store.stitchedWith(info))
        store.writeText(info.reportPath, """{"ok":true,"software":"OpenSphere 0.1.4 (aa2ee74)","high_quality":true}""")
        assertEquals("OpenSphere 0.1.4 (aa2ee74), high quality", store.stitchedWith(info))
    }

    @Test
    fun parsesAReport() {
        val r = assertNotNull(StitchReport.parse("""{"ok":true,"output":{"width":8192,"height":4096},"intrinsics":{"focal_px":3101.7},
            "frames":[{"index":0,"matches":812,"rms_deg":0.04,"flagged":false,"reason":""},{"index":1,"flagged":true,"reason":"parallax"}],
            "pairs":71,"timings_ms":{"register":2100}}"""))
        assertTrue(r.ok)
        assertEquals(1, r.frames.count { it.flagged })
        assertEquals(2100.0, r.timingsMs["register"])
    }
}
