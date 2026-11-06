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
import com.saschah.opensphere.session.SessionPlan
import com.saschah.opensphere.session.SessionStore
import com.saschah.opensphere.settings.Settings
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
    val buffer = OrientationBuffer()
    private val shutter = AutoShutter()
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
        val filled = existingFrames.mapNotNull { it.target }.filter { it in activeTargets }.toSet()
        state.value = state.value.copy(filled = filled)
        scope.launch {
            val placed = existingFrames.mapIndexed { i, f -> placedFrame(i, f, spec) }
            state.value = state.value.copy(frames = placed + state.value.frames)
        }
        orientationSource.start(::onSample)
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
        val rate = buffer.angularRate() ?: 0.0
        val g = shutter.update(s.tNs, s.q, rate, unfilled())
        state.value = state.value.copy(guide = g, orientation = s.q)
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
        val q = buffer.latest()?.q ?: return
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
            val rel = SessionStore.frameName(n)
            val path = (current.dir / rel).toString()
            val shot = camera.capture(path)
            if (!shot.ok) {
                state.value = state.value.copy(message = "Capture failed: ${shot.error}")
                return
            }
            val q = buffer.at(shot.tNs, maxExtrapolationNs = 200_000_000L) ?: buffer.latest()?.q ?: return
            val frame = SessionFrame(
                file = rel, target = target, tNs = shot.tNs, q = q.toArray().toList(),
                exposureS = shot.exposureS, iso = shot.iso,
                captured = Clock.System.now().toString().substring(0, 19) + "Z",
            )
            sessionLock.withLock {
                val latest = info ?: return
                val s = latest.session.copy(
                    frames = latest.session.frames + frame,
                    northHeadingOfYDeg = latest.session.northHeadingOfYDeg ?: orientationSource.northHeadingOfYDeg,
                )
                store.save(latest.dir, s)
                info = latest.copy(session = s)
            }
            val spec = camera.spec.value
            val placed = if (spec != null) placedFrame(n - 1, frame, spec) else null
            state.value = state.value.copy(
                filled = state.value.filled + target,
                frames = if (placed != null) state.value.frames + placed else state.value.frames,
                message = null,
            )
            shots.tryEmit(target)
            info?.session?.camera?.let { FramePreparer.enqueue(core, path, it.imageWidth, it.imageHeight) }
        } catch (e: Exception) {
            Platform.log("Capture", "capture failed: $e")
            state.value = state.value.copy(message = "Capture failed: ${e.message}")
        } finally {
            shutter.busy = false
            state.value = state.value.copy(capturing = false)
        }
    }

    private fun placedFrame(index: Int, f: SessionFrame, spec: CameraSpec): PlacedFrame {
        val q = Quaternion(f.q[0], f.q[1], f.q[2], f.q[3])
        val path = info?.dir?.div(f.file)?.toString()
        val thumb = path?.let { decodeImageFile(it, 256) }
        return PlacedFrame(index, f.target, worldFromCamera(q), spec.intrinsics, thumb)
    }

    fun close() {
        orientationSource.stop()
        scope.cancel()
    }
}
