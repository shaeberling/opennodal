package com.saschah.opennodal

import com.saschah.opennodal.session.Session
import com.saschah.opennodal.session.SessionCamera
import com.saschah.opennodal.session.SessionDevice
import com.saschah.opennodal.session.SessionExport
import com.saschah.opennodal.session.SessionPlan
import com.saschah.opennodal.session.SessionStore
import okio.FileSystem
import okio.ForwardingFileSystem
import okio.IOException
import okio.Path
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SessionStoreTest {
    private val fs = FileSystem.SYSTEM
    private val root = FileSystem.SYSTEM_TEMPORARY_DIRECTORY / "opennodal-store-${Random.nextLong().toULong()}"
    private fun session(id: String) = Session(
        id = id, created = "2026-11-06T00:12:34Z", device = SessionDevice("android", "Google", "Pixel 9"), appVersion = "0.1.0",
        camera = SessionCamera(3000, 4000, 3105.2, intrinsicsSource = "lens_intrinsic_calibration"),
        plan = SessionPlan(54.0, 69.0, 0.3, 1, 1), exposureLock = true, frames = emptyList(),
    )

    @AfterTest
    fun tidy() = fs.deleteRecursively(root)

    @Test
    fun aDeletedSessionIsGoneAndTheOthersStay() {
        val store = SessionStore(root, fs)
        val gone = store.create(session("a"))
        store.create(session("b"))
        store.writeText(gone.dir / "frames" / "0001.jpg", "x")
        store.delete("a")
        assertFalse(fs.exists(gone.dir))
        assertEquals(listOf("b"), store.list().map { it.id })
        store.delete("a")
    }

    @Test
    fun aPhotoSavedWhileDeletingGoesToo() {
        var late = true
        val racing = object : ForwardingFileSystem(fs) {
            override fun delete(path: Path, mustExist: Boolean) {
                // The last files of a photo land just before its folder is to go.
                if (late && path.name == "frames") {
                    late = false
                    fs.write(path / "0002.jpg") { writeUtf8("x") }
                    throw IOException("not empty")
                }
                super.delete(path, mustExist)
            }
        }
        val store = SessionStore(root, racing)
        val gone = store.create(session("a"))
        store.delete("a")
        assertTrue(!late && !fs.exists(gone.dir))
    }

    @Test
    fun deletingThePhotosKeepsTheSphere() {
        val store = SessionStore(root, fs)
        val s = store.create(session("a"))
        val gone = listOf("frames/0001.jpg", "frames/0001.jpg.feat", "sensors.csv", "sensors-12.csv", "alignment.json")
        val kept = listOf("preview.jpg", "report.json", "log.txt", "view/full_px.jpg")
        store.ensureDir(s.viewDir)
        for (f in gone + kept) store.writeText(s.dir / f, "12345")
        // Without the finished panorama the photos are all there is.
        assertFalse(store.deletePhotos(s))
        assertTrue(s.hasPhotos && gone.all { fs.exists(s.dir / it) })

        store.writeText(s.panoPath, "pano")
        assertEquals(gone.size * 5L, store.photoBytes(s))
        assertTrue(store.deletePhotos(s))
        assertFalse(s.hasPhotos)
        assertTrue(gone.none { fs.exists(s.dir / it) } && (kept + "pano.jpg" + "session.json").all { fs.exists(s.dir / it) })
        assertEquals(listOf("a"), store.list().map { it.id })
        assertFalse(store.canDeletePhotos(s))
        assertEquals(0L, store.photoBytes(s))
    }

    @Test
    fun aDeletedSessionsExportsGoToo() {
        val out = root / "exports"
        fs.createDirectories(out)
        for (n in listOf("opennodal-a-small.zip", "opennodal-ab-full.zip")) fs.write(out / n) { writeUtf8("x") }
        SessionExport.forget("a", out, fs)
        SessionExport.forget("a", root / "none", fs)
        assertEquals(listOf("opennodal-ab-full.zip"), fs.list(out).map { it.name })
    }
}
