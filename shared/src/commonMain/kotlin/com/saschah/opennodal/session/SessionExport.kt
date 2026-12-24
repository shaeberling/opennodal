package com.saschah.opennodal.session

import com.saschah.opennodal.APP_VERSION
import com.saschah.opennodal.platform.Platform
import com.saschah.opennodal.platform.downscaleJpeg
import com.saschah.opennodal.platform.platformDiagnostics
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okio.FileSystem
import okio.Path
import kotlin.time.Clock

/**
 * A session as one ZIP, for handing a capture to someone who can diagnose it:
 * session.json, the reports, the alignment, log.txt, the raw sensor log, the
 * frames, plus export.json and what the platform knows about the device and
 * its sensors. Unzipped, it is a session directory the desktop CLI stitches.
 */
@OptIn(kotlin.time.ExperimentalTime::class)
object SessionExport {
    enum class Kind(val label: String, val suffix: String) {
        /** Frames re-encoded at [SMALL_FRAME_DIM] on their long side: the stitcher registers at ~1.2 MP anyway. */
        SMALL("Small", "small"),
        /** The frames as captured, and the full-resolution panorama. */
        FULL("Full resolution", "full"),
    }

    const val SMALL_FRAME_DIM = 1600
    private const val SMALL_QUALITY = 90

    /** Derived files that are rebuilt from the frames: not worth the bytes. */
    private fun skipped(rel: String, kind: Kind): Boolean =
        rel.endsWith(".feat") || rel.endsWith(".tmp") || rel.startsWith("view/") ||
            (kind == Kind.SMALL && rel == SessionInfo.PANO)

    private fun isFrame(rel: String) = rel.startsWith("frames/") && (rel.endsWith(".jpg") || rel.endsWith(".jpeg"))

    private fun files(info: SessionInfo, fs: FileSystem): List<Pair<String, Path>> {
        val root = info.dir
        return fs.listRecursively(root)
            .filter { fs.metadataOrNull(it)?.isRegularFile == true }
            .map { it.relativeTo(root).segments.joinToString("/") to it }
            .sortedWith(compareBy({ isFrame(it.first) }, { it.first }))
            .toList()
    }

    /** Roughly how many bytes each kind of export will take. */
    fun estimateBytes(info: SessionInfo, fs: FileSystem = FileSystem.SYSTEM): Map<Kind, Long> {
        val all = files(info, fs).map { (rel, p) -> rel to (fs.metadataOrNull(p)?.size ?: 0L) }
        val w = info.session.camera.imageWidth.toDouble()
        val h = info.session.camera.imageHeight.toDouble()
        val s = minOf(1.0, SMALL_FRAME_DIM / maxOf(w, h, 1.0))
        return Kind.entries.associateWith { kind ->
            all.filter { !skipped(it.first, kind) }.sumOf { (rel, size) ->
                // Fewer pixels compress a little worse; 1.3 per pixel ratio is about right for photos.
                if (kind == Kind.SMALL && isFrame(rel)) (size * s * s * 1.3).toLong().coerceAtMost(size) else size
            }
        }
    }

    /** Drops exports of session [id] still in [outDir]: they hold its photos too. */
    fun forget(id: String, outDir: Path, fs: FileSystem = FileSystem.SYSTEM) {
        for (p in fs.listOrNull(outDir).orEmpty()) if (p.name.startsWith("opennodal-$id-")) fs.delete(p)
    }

    /**
     * Writes `opennodal-<id>-<kind>.zip` into [outDir] and returns its path.
     * [progress] gets 0..1. Runs on the caller's thread: keep it off the main one.
     */
    fun export(
        info: SessionInfo, kind: Kind, outDir: Path, coreVersion: String,
        fs: FileSystem = FileSystem.SYSTEM, progress: (Double) -> Unit = {},
    ): Path {
        fs.createDirectories(outDir)
        // One export at a time is plenty; old ones only take space.
        fs.list(outDir).filter { it.name.startsWith("opennodal-") && it.name.endsWith(".zip") }.forEach { fs.delete(it) }
        val out = outDir / "opennodal-${info.id}-${kind.suffix}.zip"
        val scratch = outDir / "frame.tmp.jpg"
        val entries = files(info, fs).filter { !skipped(it.first, kind) }
        val total = entries.sumOf { fs.metadataOrNull(it.second)?.size ?: 0L }.coerceAtLeast(1L)
        var done = 0L
        var downscaled = 0
        val failed = ArrayList<String>()
        val prefix = info.id + "/"
        ZipWriter(fs, out).use { zip ->
            for ((rel, path) in entries) {
                val size = fs.metadataOrNull(path)?.size ?: 0L
                val mtime = fs.metadataOrNull(path)?.lastModifiedAtMillis
                if (kind == Kind.SMALL && isFrame(rel) &&
                    downscaleJpeg(path.toString(), scratch.toString(), SMALL_FRAME_DIM, SMALL_QUALITY)
                ) {
                    zip.addFile(prefix + rel, scratch, mtime)
                    downscaled++
                } else {
                    if (kind == Kind.SMALL && isFrame(rel)) failed += rel
                    zip.addFile(prefix + rel, path, mtime)
                }
                done += size
                progress(0.95 * done / total)
            }
            for ((name, text) in platformDiagnostics()) zip.addText(prefix + name, text)
            val meta = buildJsonObject {
                put("exported", Clock.System.now().toString())
                put("kind", kind.suffix)
                put("app_version", APP_VERSION)
                put("core_version", coreVersion)
                put("platform", Platform.name)
                put("make", Platform.make)
                put("model", Platform.model)
                put("virtual_device", Platform.isVirtualDevice)
                put("frames", info.session.frames.size)
                if (kind == Kind.SMALL) {
                    put("frames_downscaled", downscaled)
                    put("frame_max_dim", SMALL_FRAME_DIM)
                    put("frames_not_downscaled", JsonPrimitive(failed.joinToString(",")))
                }
            }
            zip.addText(prefix + "export.json", Json { prettyPrint = true }.encodeToString(JsonObject.serializer(), meta) + "\n")
        }
        if (fs.exists(scratch)) fs.delete(scratch)
        progress(1.0)
        return out
    }
}
