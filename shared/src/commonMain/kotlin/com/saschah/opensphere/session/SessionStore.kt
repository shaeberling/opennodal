package com.saschah.opensphere.session

import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath

/** A session directory and what is in it. */
data class SessionInfo(
    val id: String,
    val dir: Path,
    val session: Session,
) {
    val panoPath: Path get() = dir / PANO
    val previewPath: Path get() = dir / PREVIEW
    val reportPath: Path get() = dir / REPORT
    val viewDir: Path get() = dir / "view"

    companion object {
        const val PANO = "pano.jpg"
        const val PREVIEW = "preview.jpg"
        const val REPORT = "report.json"
    }
}

/**
 * Sessions on disk: `<root>/<id>/session.json` + `frames/`, per
 * docs/SESSION-FORMAT.md. Writes are atomic (temp file, then move), so a crash
 * mid-capture leaves the previous, valid session.json.
 */
class SessionStore(val root: Path, private val fs: FileSystem = FileSystem.SYSTEM) {

    init {
        fs.createDirectories(root)
    }

    fun list(): List<SessionInfo> {
        if (!fs.exists(root)) return emptyList()
        return fs.list(root)
            .filter { fs.metadataOrNull(it)?.isDirectory == true }
            .mapNotNull { load(it.name) }
            .sortedByDescending { it.id }
    }

    fun load(id: String): SessionInfo? {
        val dir = root / id
        val file = dir / "session.json"
        if (!fs.exists(file)) return null
        return try {
            val text = fs.read(file) { readUtf8() }
            SessionInfo(id, dir, Session.fromJson(text))
        } catch (e: Exception) {
            null
        }
    }

    fun create(session: Session): SessionInfo {
        val dir = root / session.id
        fs.createDirectories(dir / "frames")
        save(dir, session)
        return SessionInfo(session.id, dir, session)
    }

    fun save(dir: Path, session: Session) {
        val tmp = dir / "session.json.tmp"
        fs.write(tmp) { writeUtf8(session.toJson()) }
        fs.atomicMove(tmp, dir / "session.json")
    }

    fun delete(id: String) {
        fs.deleteRecursively(root / id)
    }

    fun exists(path: Path) = fs.exists(path)

    fun readText(path: Path): String? = if (fs.exists(path)) fs.read(path) { readUtf8() } else null

    fun writeText(path: Path, text: String) {
        fs.write(path) { writeUtf8(text) }
    }

    fun deleteFile(path: Path) {
        if (fs.exists(path)) fs.delete(path)
    }

    fun ensureDir(path: Path) = fs.createDirectories(path)

    /**
     * Creates `view/` and drops cube faces made by an older conversion, so the
     * viewer makes them again. Bump [VIEW_VERSION] when the faces change.
     */
    fun prepareViewDir(info: SessionInfo) {
        val dir = info.viewDir
        fs.createDirectories(dir)
        val marker = dir / VIEW_VERSION_FILE
        val current = try {
            if (fs.exists(marker)) fs.read(marker) { readUtf8() }.trim() else null
        } catch (e: Exception) {
            null
        }
        if (current == VIEW_VERSION) return
        fs.list(dir).filter { it != marker }.forEach { fs.deleteRecursively(it) }
        fs.write(marker) { writeUtf8(VIEW_VERSION) }
    }

    companion object {
        fun frameName(n: Int) = "frames/" + n.toString().padStart(4, '0') + ".jpg"
        fun pathOf(s: String) = s.toPath()

        /** 2: a partial sphere is placed by its GPano crop, not stretched over the whole sphere. */
        const val VIEW_VERSION = "2"
        const val VIEW_VERSION_FILE = "version"
    }
}
