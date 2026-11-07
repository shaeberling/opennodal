package com.saschah.opensphere.capture

import androidx.compose.ui.graphics.ImageBitmap
import com.saschah.opensphere.VERSION_NAME
import com.saschah.opensphere.core.PlanTarget
import com.saschah.opensphere.core.StitchCore
import com.saschah.opensphere.math.Intrinsics
import com.saschah.opensphere.math.Mat3
import com.saschah.opensphere.math.Quaternion
import com.saschah.opensphere.math.toDeg
import com.saschah.opensphere.math.worldFromCamera
import com.saschah.opensphere.platform.CameraController
import com.saschah.opensphere.platform.CameraSpec
import com.saschah.opensphere.platform.OrientationSource
import com.saschah.opensphere.platform.Platform
import com.saschah.opensphere.platform.decodeImageFile
import com.saschah.opensphere.session.Session
import com.saschah.opensphere.session.SessionCamera
import com.saschah.opensphere.session.SessionDevice
import com.saschah.opensphere.session.SessionFrame
import com.saschah.opensphere.session.SessionInfo
import com.saschah.opensphere.session.SessionLog
import com.saschah.opensphere.session.SessionPlan
import com.saschah.opensphere.session.SessionStore
import com.saschah.opensphere.settings.Settings
import okio.Path.Companion.toPath
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

/** A frame already on the sphere, for the overlay. */
data class PlacedFrame(
    val frameIndex: Int,
    val target: Int?,
    val rWorldFromCamera: Mat3,
    val intrinsics: Intrinsics,
    val thumbnail: ImageBitmap?,
)

data class CaptureUiState(
    val guide: GuideState? = null,
    val orientation: Quaternion? = null,
    val filled: Set<Int> = emptySet(),
    val frames: List<PlacedFrame> = emptyList(),
    val capturing: Boolean = false,
    val message: String? = null,
    /** Frames this run took that Undo can still remove. */
    val undoable: Int = 0,
)

/**
 * One capture: the guidance loop, the auto-shutter and the session on disk.
 *
 * Orientation samples arrive on the sensor thread and go into [buffer]; every
 * sample also runs the shutter, and when it fires a frame is taken, tagged with
 * the orientation at its exposure midpoint, written, and appended to
 * session.json. Retake mode limits the targets to the ones asked for.
 */
@OptIn(ExperimentalTime::class)
class CaptureSession(
    private val core: StitchCore,
    private val store: SessionStore,
    private val camera: CameraController,
    private val orientationSource: OrientationSource,
    private val settings: Settings,
    existing: SessionInfo?,
    retakeTargets: List<Int>?,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    /** Raw IMU orientation: what frames are tagged with (the stitcher models the drift). */
    val buffer = OrientationBuffer()
    /** The same with the yaw drift taken out: what the guidance shows and the shutter judges. */
    private val corrected = OrientationBuffer(512)
    val drift = YawDrift()
    /** Frames of this run registered by the images: frame index -> world_from_device. */
    private val vision = HashMap<Int, Quaternion>()
    // A 2 s countdown before each shot keeps real photos sharp; the simulated
    // camera renders sharp frames anyway and the autopilot should stay quick.
    private val shutter = AutoShutter(if (camera.isSimulated) ShutterRules(holdNs = 300_000_000L) else ShutterRules())
    /** Guards [vision] and [observations]: the frame preparer and Undo both touch them. */
    private val visionLock = SpinLock()
    /** What [drift] was told per frame index of this run (t, raw, vision), so Undo can replay the rest. */
    private val observations = HashMap<Int, Triple<Long, Quaternion, Quaternion>>()
    /** Frames the session had before this run: Undo stops there. */
    private var runStart = 0
    /** Highest frame file number used, so an undone number is never reused (its features may still be cached). */
    private var lastNumber = 0
    private val sessionLock = Mutex()

    private val state = MutableStateFlow(CaptureUiState())
    val ui: StateFlow<CaptureUiState> = state
    private val shots = MutableSharedFlow<Int>(extraBufferCapacity = 8)
    /** Emits the target index of every frame taken, for a haptic tick. */
    val captured: SharedFlow<Int> = shots

    var info: SessionInfo? = existing
        private set
    var targets: List<GuideTarget> = emptyList()
        private set
    private var activeTargets: Set<Int> = emptySet()
    private var locked = false
    private var started = false
    private val retakeOnly: Set<Int>? = retakeTargets?.toSet()

    init {
        // Retake: drop the frames being replaced, so the stitcher sees only the new ones.
        if (existing != null && retakeTargets != null) {
            val keep = existing.session.frames.filter { it.target == null || it.target !in retakeTargets }
            val s = existing.session.copy(frames = keep)
            store.save(existing.dir, s)
            info = existing.copy(session = s)
        }
    }

    val totalTargets: Int get() = activeTargets.size

    /** To log.txt in the session (and the platform log). */
    private fun log(tag: String, message: String) {
        val dir = info?.dir
        if (dir != null) SessionLog(dir).log(tag, message) else Platform.log(tag, message)
    }

    private fun Double.deg(digits: Int = 2): String {
        val d = this * 180 / kotlin.math.PI
        var p = 1.0
        repeat(digits) { p *= 10 }
        return (kotlin.math.round(d * p) / p).toString()
    }

    /** Call once the camera reports its spec. */
    fun begin(spec: CameraSpec) {
        if (started) return
        started = true
        val k = spec.intrinsics
        val plan = info?.session?.plan
        val hfov = plan?.hfovDeg ?: k.hfovRad.toDeg()
        val vfov = plan?.vfovDeg ?: k.vfovRad.toDeg()
        val planned: List<PlanTarget> = core.planTargets(hfov, vfov, settings.overlap, settings.zenithShots, settings.nadirShots)
        targets = planned.mapIndexed { i, t -> GuideTarget(i, t) }
        activeTargets = retakeOnly ?: targets.map { it.index }.toSet()

        if (info == null) {
            info = store.create(newSession(spec, hfov, vfov))
        }
        val existingFrames = info!!.session.frames
        runStart = existingFrames.size
        lastNumber = existingFrames.mapNotNull { numberOf(it.file) }.maxOrNull() ?: existingFrames.size
        val filled = existingFrames.mapNotNull { it.target }.filter { it in activeTargets }.toSet()
        state.value = state.value.copy(filled = filled)
        scope.launch {
            val placed = existingFrames.mapIndexed { i, f -> placedFrame(i, f, spec) }
            state.value = state.value.copy(frames = placed + state.value.frames)
        }
        orientationSource.start(::onSample)
        // Raw sensor streams, for diagnosing drift on real devices. A continued
        // session keeps the earlier run's log beside the new one.
        info?.let { i ->
            val name = if (existingFrames.isEmpty()) "sensors.csv" else "sensors-${existingFrames.size + 1}.csv"
            orientationSource.logTo((i.dir / name).toString())
        }
        log(
            "Capture", "begin: app $VERSION_NAME core ${core.version} on ${Platform.make} ${Platform.model}" +
                (if (camera.isSimulated) " (simulated camera)" else "") +
                "; frame ${k.width}x${k.height} f=${k.focalPx} c=(${k.cx}, ${k.cy}) from ${spec.intrinsicsSource}" +
                ", focal ${spec.focalMm} mm (35 mm: ${spec.focal35mm}), timestamps ${spec.timestampSource}" +
                "; plan hfov=$hfov vfov=$vfov overlap=${settings.overlap} zenith=${settings.zenithShots} " +
                "nadir=${settings.nadirShots}: ${targets.size} targets, ${activeTargets.size} active" +
                "; ${existingFrames.size} frames already; exposure " +
                (if (settings.adaptiveExposure) "adaptive" else "locked") +
                "; motion sensors ${if (orientationSource.available) "available" else "MISSING"}",
        )
    }

    private fun newSession(spec: CameraSpec, hfov: Double, vfov: Double): Session {
        val now = Clock.System.now().toString()
        val id = now.substring(0, 19).replace("-", "").replace(":", "").replace("T", "-")
        val k = spec.intrinsics
        return Session(
            id = id,
            created = now.substring(0, 19) + "Z",
            device = SessionDevice(Platform.name, Platform.make, Platform.model, camera.isSimulated),
            appVersion = VERSION_NAME,
            camera = SessionCamera(
                imageWidth = k.width, imageHeight = k.height, focalPx = k.focalPx,
                cx = k.cx, cy = k.cy, intrinsicsSource = spec.intrinsicsSource,
                focalMm = spec.focalMm, focal35mm = spec.focal35mm, timestampSource = spec.timestampSource,
            ),
            plan = SessionPlan(hfov, vfov, settings.overlap, settings.zenithShots, settings.nadirShots),
            exposureLock = !settings.adaptiveExposure,
            northHeadingOfYDeg = orientationSource.northHeadingOfYDeg,
        )
    }

    fun unfilled(): List<GuideTarget> {
        val f = state.value.filled
        return targets.filter { it.index in activeTargets && it.index !in f }
    }

    private fun onSample(s: OrientationSample) {
        buffer.add(s)
        val qc = drift.correct(s.tNs, s.q)
        corrected.add(OrientationSample(s.tNs, qc))
        val rate = corrected.angularRate() ?: 0.0
        val g = shutter.update(s.tNs, qc, rate, unfilled())
        state.value = state.value.copy(guide = g, orientation = qc)
        if (g.fire && g.nearest != null) {
            shutter.busy = true
            val target = g.nearest.index
            scope.launch { takeFrame(target) }
        }
    }

    /**
     * The manual shutter: takes the nearest unfilled target now, however far off
     * it is. For when the auto-shutter cannot settle (a shaky hand, an emulator
     * whose sensors never move); the frame's real orientation is what is recorded.
     */
    fun captureNow() {
        if (shutter.busy) return
        val q = corrected.latest()?.q ?: return
        val axis = com.saschah.opensphere.math.opticalAxis(q)
        val target = unfilled().minByOrNull { com.saschah.opensphere.math.angleBetween(axis, it.dir) } ?: return
        shutter.busy = true
        shutter.reset()
        scope.launch { takeFrame(target.index) }
    }

    private suspend fun takeFrame(target: Int) {
        state.value = state.value.copy(capturing = true)
        try {
            val current = info ?: return
            if (!locked) {
                camera.lockForSession(settings.adaptiveExposure)
                locked = true
            }
            val n = current.session.frames.size + 1
            val number = maxOf(lastNumber, current.session.frames.size) + 1
            lastNumber = number
            val rel = SessionStore.frameName(number)
            val path = (current.dir / rel).toString()
            if (n == runStart + 1) camera.diagnostics()?.let { log("Camera", it) }
            val shot = camera.capture(path)
            if (!shot.ok) {
                log("Capture", "frame $n (target $target) failed: ${shot.error}")
                state.value = state.value.copy(message = "Capture failed: ${shot.error}")
                return
            }
            val interpolated = buffer.at(shot.tNs, maxExtrapolationNs = 200_000_000L)
            val q = interpolated ?: buffer.latest()?.q ?: return
            val qc = drift.correct(shot.tNs, q)
            val aim = targets.getOrNull(target)?.let { t ->
                com.saschah.opensphere.math.angleBetween(com.saschah.opensphere.math.opticalAxis(qc), t.dir)
            }
            log(
                "Capture", "frame $n -> target $target at t=${shot.tNs} exposure=${shot.exposureS} iso=${shot.iso} " +
                    "q=${q.toArray().joinToString(",") { it.toFloat().toString() }}" +
                    (if (interpolated == null) " (orientation NOT interpolated: latest sample)" else "") +
                    " yaw correction ${drift.yawError(shot.tNs).deg()} deg, off target ${aim?.deg()} deg" +
                    ", latency ${(Platform.nowNs() - shot.tNs) / 1_000_000} ms" +
                    (shot.lens?.let { "; lens $it" } ?: ""),
            )
            val frame = SessionFrame(
                file = rel, target = target, tNs = shot.tNs, q = q.toArray().toList(),
                exposureS = shot.exposureS, iso = shot.iso,
                captured = Clock.System.now().toString().substring(0, 19) + "Z",
            )
            sessionLock.withLock {
                val latest = info ?: return
                // The first frame's own focal length (focus is locked from here
                // on) is the session's: the static calibration can be 7 % off.
                val cam0 = latest.session.camera
                val focal = shot.focalPx
                val cam = if (latest.session.frames.isEmpty() && focal != null && kotlin.math.abs(focal / cam0.focalPx - 1) > 0.001) {
                    log("Capture", "session focal ${cam0.focalPx} -> $focal px (this frame's capture result)")
                    cam0.copy(focalPx = focal, intrinsicsSource = "capture_result")
                } else cam0
                val s = latest.session.copy(
                    camera = cam,
                    frames = latest.session.frames + frame,
                    northHeadingOfYDeg = latest.session.northHeadingOfYDeg ?: orientationSource.northHeadingOfYDeg,
                )
                store.save(latest.dir, s)
                info = latest.copy(session = s)
            }
            val spec = camera.spec.value
            // On the overlay the frame sits where the drift-corrected IMU puts it,
            // until the images say better (register()).
            val shown = frame.copy(q = qc.toArray().toList())
            val placed = if (spec != null) placedFrame(n - 1, shown, spec) else null
            state.value = state.value.copy(
                filled = state.value.filled + target,
                frames = if (placed != null) state.value.frames + placed else state.value.frames,
                message = null,
                undoable = (info?.session?.frames?.size ?: 0) - runStart,
            )
            shots.tryEmit(target)
            info?.session?.camera?.let { cam ->
                val index = n - 1
                FramePreparer.enqueue(core, path, cam.imageWidth, cam.imageHeight) {
                    register(index, path, shot.tNs, q, cam)
                }
            }
        } catch (e: Exception) {
            log("Capture", "capture failed: $e")
            state.value = state.value.copy(message = "Capture failed: ${e.message}")
        } finally {
            shutter.busy = false
            state.value = state.value.copy(capturing = false)
        }
    }

    /**
     * Measures the IMU's drift at a new frame: registers it against the nearest
     * frame this run has already placed by the images, and feeds the result to
     * [drift]. The first frame is the reference. Runs on the frame preparer.
     */
    private fun register(index: Int, path: String, tNs: Long, raw: Quaternion, cam: SessionCamera) {
        if (!stillThere(index, tNs)) {
            // Undone while it was being prepared: its feature cache is all that is left.
            store.deleteFile((path + ".feat").toPath())
            return
        }
        val first = visionLock.withLock {
            if (vision.isEmpty()) {
                vision[index] = raw
                observations[index] = Triple(tNs, raw, raw)
                true
            } else false
        }
        if (first) {
            drift.observe(tNs, raw, raw)
            log("Drift", "frame ${index + 1}: the reference for this run")
            return
        }
        val dir = info?.dir ?: return
        val frames = info?.session?.frames ?: return
        val predicted = drift.correct(tNs, raw)
        val axis = com.saschah.opensphere.math.opticalAxis(predicted)
        val sigmaDeg = (drift.sigmaRad(tNs) ?: 0.0) * 180 / kotlin.math.PI
        val near = visionLock.withLock { vision.toMap() }.entries
            .map { it to com.saschah.opensphere.math.angleBetween(axis, com.saschah.opensphere.math.opticalAxis(it.value)) }
            .filter { it.second < 1.2 * maxOf(cam.focalPx.let { f -> 2 * kotlin.math.atan(cam.imageHeight / 2.0 / f) }, 0.5) }
            .sortedBy { it.second }
            .take(3)
        for ((entry, sep) in near) {
            val (j, qj) = entry
            val other = frames.getOrNull(j) ?: continue
            // The prediction can be off by the drift model's uncertainty, plus a
            // few percent of the turn since frame j (gyro scale error).
            val sepDeg = sep * 180 / kotlin.math.PI
            val windowDeg = (4.0 + 3 * sigmaDeg + 0.06 * sepDeg).coerceIn(6.0, 30.0)
            var usedWindow = windowDeg
            val r = core.registerPair(
                (dir / other.file).toString(), qj, path, predicted,
                cam.imageWidth, cam.imageHeight, cam.focalPx, windowDeg,
            ) ?: run {
                // Once more with a wide search before giving up on this pair.
                usedWindow = (windowDeg * 2.5).coerceAtMost(30.0)
                if (usedWindow <= windowDeg) null
                else core.registerPair(
                    (dir / other.file).toString(), qj, path, predicted,
                    cam.imageWidth, cam.imageHeight, cam.focalPx, usedWindow,
                )
            } ?: continue
            if (!stillThere(index, tNs)) return
            visionLock.withLock {
                vision[index] = r.q
                observations[index] = Triple(tNs, raw, r.q)
            }
            drift.observe(tNs, raw, r.q)
            log(
                "Drift", "frame ${index + 1} vs ${j + 1}: ${r.inliers} inliers (window ${usedWindow.toFloat()} deg), " +
                    "predicted off by ${com.saschah.opensphere.math.angleBetween(axis, com.saschah.opensphere.math.opticalAxis(r.q)).deg()} deg; " +
                    "yaw error ${drift.yawError(tNs).deg()} deg ± ${drift.sigmaRad(tNs)?.deg()}, rate ${drift.rateRadPerS?.deg(3)} deg/s",
            )
            // Re-place it on the overlay where the images put it.
            val spec = camera.spec.value ?: return
            val fixed = frames.getOrNull(index)?.copy(q = r.q.toArray().toList()) ?: return
            val placed = placedFrame(index, fixed, spec)
            state.value = state.value.copy(
                frames = state.value.frames.map { if (it.frameIndex == index) placed else it },
            )
            return
        }
        log("Drift", "frame ${index + 1}: no registration against ${near.map { it.first.key + 1 }} (${vision.size} placed)")
    }

    /** Frame [index] is still the one taken at [tNs] (not undone, not replaced by a later shot). */
    private fun stillThere(index: Int, tNs: Long) = info?.session?.frames?.getOrNull(index)?.tNs == tNs

    private fun numberOf(file: String): Int? =
        file.substringAfterLast('/').substringBefore('.').toIntOrNull()

    /**
     * Removes the last frame this run took: from session.json, from disk, from
     * the overlay and from the drift estimate. Undoing the run's first frame
     * unlocks exposure, focus and white balance again, so the next shot meters
     * afresh.
     */
    fun undoLast() {
        if (shutter.busy || state.value.capturing) return
        scope.launch {
            val removed = sessionLock.withLock {
                val cur = info ?: return@withLock null
                val frames = cur.session.frames
                if (frames.size <= runStart) return@withLock null
                val last = frames.last()
                val s = cur.session.copy(frames = frames.dropLast(1))
                store.save(cur.dir, s)
                info = cur.copy(session = s)
                store.deleteFile(cur.dir / last.file)
                store.deleteFile(cur.dir / (last.file + ".feat"))
                Triple(frames.size - 1, last, s)
            } ?: return@launch
            val (index, frame, session) = removed
            // The drift filter cannot forget one observation: start over with the others.
            val rest = visionLock.withLock {
                vision.remove(index)
                observations.remove(index)
                observations.values.sortedBy { it.first }
            }
            drift.reset()
            for ((t, raw, vis) in rest) drift.observe(t, raw, vis)
            val filled = session.frames.mapNotNull { it.target }.filter { it in activeTargets }.toSet()
            state.value = state.value.copy(
                filled = filled,
                frames = state.value.frames.filter { it.frameIndex != index },
                undoable = session.frames.size - runStart,
                message = null,
            )
            shutter.reset()
            log("Capture", "undo: frame ${index + 1} (target ${frame.target}, ${frame.file}) removed")
            if (session.frames.size <= runStart && locked) {
                camera.unlockForSession()
                locked = false
                log("Capture", "no frames left in this run: exposure, focus and white balance unlocked")
            }
        }
    }

    private fun placedFrame(index: Int, f: SessionFrame, spec: CameraSpec): PlacedFrame {
        val q = Quaternion(f.q[0], f.q[1], f.q[2], f.q[3])
        val path = info?.dir?.div(f.file)?.toString()
        val thumb = path?.let { decodeImageFile(it, 256) }
        return PlacedFrame(index, f.target, worldFromCamera(q), spec.intrinsics, thumb)
    }

    fun close() {
        if (started) {
            log(
                "Capture", "end: ${info?.session?.frames?.size} frames, ${state.value.filled.size}/${activeTargets.size} " +
                    "targets, ${vision.size} placed by the images, drift ${drift.rateRadPerS?.deg(3)} deg/s " +
                    "after ${drift.observations} observations",
            )
        }
        orientationSource.stop()
        scope.cancel()
    }
}
