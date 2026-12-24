package com.saschah.opennodal.capture

import androidx.compose.ui.graphics.ImageBitmap
import com.saschah.opennodal.APP_VERSION
import com.saschah.opennodal.core.OS_PLAN_VERSION
import com.saschah.opennodal.core.PlanTarget
import com.saschah.opennodal.core.StitchCore
import com.saschah.opennodal.math.Intrinsics
import com.saschah.opennodal.math.Mat3
import com.saschah.opennodal.math.Quaternion
import com.saschah.opennodal.math.toDeg
import com.saschah.opennodal.math.worldFromCamera
import com.saschah.opennodal.platform.CameraController
import com.saschah.opennodal.platform.CameraSpec
import com.saschah.opennodal.platform.CapturedFrame
import com.saschah.opennodal.platform.OrientationSource
import com.saschah.opennodal.platform.Platform
import com.saschah.opennodal.platform.decodeImageFile
import com.saschah.opennodal.session.Session
import com.saschah.opennodal.session.SessionCamera
import com.saschah.opennodal.session.SessionDevice
import com.saschah.opennodal.session.SessionFrame
import com.saschah.opennodal.session.SessionInfo
import com.saschah.opennodal.session.SessionLog
import com.saschah.opennodal.session.SessionPlan
import com.saschah.opennodal.session.SessionStore
import com.saschah.opennodal.settings.Settings
import okio.Path.Companion.toPath
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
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

/**
 * Two shots whose near and far things did not line up: the lens moved between
 * them. Shown as a tip on how to hold the phone, with a retake while the frame
 * is still the last one.
 */
data class ParallaxTip(
    /** Session frame index of the newer shot (0-based). */
    val frameIndex: Int,
    /** The two shots, as numbered on screen (1-based). */
    val frame: Int,
    val other: Int,
    val degrees: Double,
    val tNs: Long,
)

/**
 * What the camera was locked to for this run, as the run's first frame reports
 * it: every later frame shares it. Exposure is not locked with adaptive exposure.
 */
data class LockedCamera(
    val exposureS: Double?,
    val iso: Double?,
    /** Diopters (1/m); 0 is infinity. */
    val focusDiopters: Double?,
    val adaptiveExposure: Boolean,
)

data class CaptureUiState(
    val guide: GuideState? = null,
    val orientation: Quaternion? = null,
    val filled: Set<Int> = emptySet(),
    val frames: List<PlacedFrame> = emptyList(),
    /** Targets left out with photos on both sides: they leave a hole in the sphere. */
    val skipped: Set<Int> = emptySet(),
    val capturing: Boolean = false,
    val message: String? = null,
    /** Frames this run took that Undo can still remove. */
    val undoable: Int = 0,
    val parallaxTip: ParallaxTip? = null,
    /** Null until the run's first frame locks the camera, and again once Undo unlocks it. */
    val locked: LockedCamera? = null,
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
    // A 2 s countdown before the first shot lets the camera meter and focus
    // before it locks; after that the hold follows the locked exposure. The
    // simulated camera renders sharp frames anyway and the autopilot should stay quick.
    private val rules = if (camera.isSimulated) ShutterRules(holdNs = 300_000_000L) else ShutterRules()
    private val shutter = AutoShutter(rules)
    /** Guards [vision] and [observations]: the frame preparer and Undo both touch them. */
    private val visionLock = SpinLock()
    /** What [drift] was told per frame index of this run (t, raw, vision), so Undo can replay the rest. */
    private val observations = HashMap<Int, Triple<Long, Quaternion, Quaternion>>()
    /** Frames the session had before this run: Undo stops there. */
    private var runStart = 0
    /** Highest frame file number used, so an undone number is never reused (its features may still be cached). */
    private var lastNumber = 0
    private val sessionLock = Mutex()
    /** The angular rate, and the rate allowed, when the auto-shutter last fired (rad/s), for the log. */
    @kotlin.concurrent.Volatile private var firedAt: Pair<Double, Double>? = null

    private val state = MutableStateFlow(CaptureUiState())
    val ui: StateFlow<CaptureUiState> = state
    private val shots = MutableSharedFlow<Int>(extraBufferCapacity = 8)
    /** Emits the target index of every frame taken, for a haptic tick. */
    val captured: SharedFlow<Int> = shots

    var info: SessionInfo? = existing
        private set
    private var closed = false
    var targets: List<GuideTarget> = emptyList()
        private set
    private var activeTargets: Set<Int> = emptySet()
    @kotlin.concurrent.Volatile private var locked = false
    /** The camera is being locked or unlocked. Only the sensor thread and [takeFrame] (with the shutter busy) start it. */
    @kotlin.concurrent.Volatile private var locking: Job? = null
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
        // A session keeps the plan it was captured with, so a retake's target
        // indices still name the same directions.
        val plan = info?.session?.plan
        val hfov = plan?.hfovDeg ?: k.hfovRad.toDeg()
        val vfov = plan?.vfovDeg ?: k.vfovRad.toDeg()
        val planned: List<PlanTarget> = if (plan != null) {
            core.planTargets(hfov, vfov, plan.overlap, plan.zenithShots, plan.nadirShots, plan.version)
        } else {
            core.planTargets(hfov, vfov, settings.overlap, settings.zenithShots, settings.nadirShots, OS_PLAN_VERSION)
        }
        targets = planned.mapIndexed { i, t -> GuideTarget(i, t) }
        activeTargets = retakeOnly ?: targets.map { it.index }.toSet()

        if (info == null) {
            info = store.create(newSession(spec, hfov, vfov))
        }
        val existingFrames = info!!.session.frames
        runStart = existingFrames.size
        lastNumber = existingFrames.mapNotNull { numberOf(it.file) }.maxOrNull() ?: existingFrames.size
        val filled = existingFrames.mapNotNull { it.target }.filter { it in activeTargets }.toSet()
        state.update { now -> now.copy(filled = filled) }
        scope.launch {
            val placed = existingFrames.mapIndexed { i, f -> placedFrame(i, f, spec) }
            state.update { now -> now.copy(frames = placed + now.frames) }
        }
        orientationSource.start(::onSample)
        // Raw sensor streams, for diagnosing drift on real devices. A continued
        // session keeps the earlier run's log beside the new one.
        info?.let { i ->
            val name = if (existingFrames.isEmpty()) "sensors.csv" else "sensors-${existingFrames.size + 1}.csv"
            orientationSource.logTo((i.dir / name).toString())
        }
        log(
            "Capture", "begin: app $APP_VERSION core ${core.version} on ${Platform.make} ${Platform.model}" +
                (if (camera.isSimulated) " (simulated camera)" else "") +
                "; frame ${k.width}x${k.height} f=${k.focalPx} c=(${k.cx}, ${k.cy}) from ${spec.intrinsicsSource}" +
                (if (camera.focalScale != 1.0) " times ${camera.focalScale}, measured on the preview" else "") +
                ", focal ${spec.focalMm} mm (35 mm: ${spec.focal35mm}), timestamps ${spec.timestampSource}" +
                "; plan v${info?.session?.plan?.version} hfov=$hfov vfov=$vfov overlap=${info?.session?.plan?.overlap} " +
                "zenith=${info?.session?.plan?.zenithShots} nadir=${info?.session?.plan?.nadirShots}: " +
                "${targets.size} targets, ${activeTargets.size} active" +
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
            appVersion = APP_VERSION,
            camera = SessionCamera(
                imageWidth = k.width, imageHeight = k.height, focalPx = k.focalPx,
                cx = k.cx, cy = k.cy, intrinsicsSource = if (camera.focalScale == 1.0) spec.intrinsicsSource else "measured",
                focalMm = spec.focalMm, focal35mm = spec.focal35mm, timestampSource = spec.timestampSource,
            ),
            plan = SessionPlan(hfov, vfov, settings.overlap, settings.zenithShots, settings.nadirShots, OS_PLAN_VERSION),
            exposureLock = !settings.adaptiveExposure,
            northHeadingOfYDeg = orientationSource.northHeadingOfYDeg,
        )
    }

    fun unfilled(): List<GuideTarget> {
        val f = state.value.filled
        return targets.filter { it.index in activeTargets && it.index !in f }
    }

    /** The targets left out inside what has been captured so far, see [skippedTargets]. */
    fun skipped(): Set<Int> {
        val now = state.value
        val k = camera.spec.value?.intrinsics ?: return emptySet()
        return skippedTargets(targets, now.filled, now.frames.map { it.rWorldFromCamera to it.intrinsics }, k).intersect(activeTargets)
    }

    /** What [CaptureUiState.skipped] was last worked out from. Sensor thread only. */
    private var skippedFor: Pair<Set<Int>, List<PlacedFrame>>? = null

    private fun updateSkipped() {
        val now = state.value
        if (skippedFor?.first === now.filled && skippedFor?.second === now.frames) return
        skippedFor = now.filled to now.frames
        val found = skipped()
        if (found == now.skipped) return
        state.update { it.copy(skipped = found) }
        if (found.isNotEmpty()) log("Capture", "left out between photos: target ${found.sorted().joinToString()}")
    }

    /** The guidance's orientation (yaw drift taken out) at [tNs], a moment of the last two seconds; else null. */
    fun orientationAt(tNs: Long): Quaternion? = corrected.at(tNs)

    private fun onSample(s: OrientationSample) {
        buffer.add(s)
        val qc = drift.correct(s.tNs, s.q)
        corrected.add(OrientationSample(s.tNs, qc))
        val rate = corrected.angularRate() ?: 0.0
        updateSkipped()
        val g = shutter.update(s.tNs, qc, rate, unfilled(), state.value.skipped)
        state.update { now -> now.copy(guide = g, orientation = qc) }
        lockAhead(g)
        if (g.fire && g.nearest != null) {
            shutter.busy = true
            firedAt = g.rateRadPerS to g.maxRateRadPerS
            val target = g.nearest.index
            scope.launch { takeFrame(target, s.tNs) }
        }
    }

    /**
     * Metering, focusing and locking take up to a second or more. Done after the shutter fired, the
     * first photo was of wherever the phone pointed by then; so the camera locks halfway through the
     * first countdown, and the shutter waits for it. Leaving the target without a photo unlocks it.
     */
    private fun lockAhead(g: GuideState) {
        shutter.armed = locked
        if (shutter.busy || g.fire || locking?.isActive == true) return
        if (!locked && g.holdProgress >= 0.5f) {
            locking = scope.launch {
                camera.lockForSession(settings.adaptiveExposure)?.let { log("Camera", it) }
                // Until the frames at hand are ones taken with the lock.
                delay(LOCK_SETTLE_MS)
                locked = true
            }
        } else if (locked && g.holdProgress == 0f && (info?.session?.frames?.size ?: 0) <= runStart) {
            locked = false
            locking = scope.launch { camera.unlockForSession() }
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
        val axis = com.saschah.opennodal.math.opticalAxis(q)
        val target = unfilled().minByOrNull { com.saschah.opennodal.math.angleBetween(axis, it.dir) } ?: return
        shutter.busy = true
        shutter.reset()
        firedAt = null
        scope.launch { takeFrame(target.index) }
    }

    /** [firedNs]: when the auto-shutter fired, the moment to have a photo of; null: now. */
    private suspend fun takeFrame(target: Int, firedNs: Long? = null) {
        state.update { now -> now.copy(capturing = true) }
        try {
            val current = info ?: return
            locking?.join()
            if (!locked) {
                camera.lockForSession(settings.adaptiveExposure)?.let { log("Camera", it) }
                delay(LOCK_SETTLE_MS)
                locked = true
            }
            val atNs = firedNs ?: Platform.nowNs()
            val n = current.session.frames.size + 1
            val number = maxOf(lastNumber, current.session.frames.size) + 1
            lastNumber = number
            val rel = SessionStore.frameName(number)
            val path = (current.dir / rel).toString()
            if (n == runStart + 1) camera.diagnostics()?.let { log("Camera", it) }
            val shot = captureSharp(path, target, n, atNs)
            if (!shot.ok) {
                log("Capture", "frame $n (target $target) failed: ${shot.error}")
                state.update { now -> now.copy(message = "Capture failed: ${shot.error}") }
                return
            }
            val interpolated = buffer.at(shot.tNs, maxExtrapolationNs = 200_000_000L)
            val q = interpolated ?: buffer.latest()?.q ?: return
            val qc = drift.correct(shot.tNs, q)
            val fired = firedAt.also { firedAt = null }
            val aim = targets.getOrNull(target)?.let { t ->
                com.saschah.opennodal.math.angleBetween(com.saschah.opennodal.math.opticalAxis(qc), t.dir)
            }
            log(
                "Capture", "frame $n -> target $target at t=${shot.tNs} exposure=${shot.exposureS} iso=${shot.iso} " +
                    "q=${q.toArray().joinToString(",") { it.toFloat().toString() }}" +
                    (if (interpolated == null) " (orientation NOT interpolated: latest sample)" else "") +
                    " yaw correction ${drift.yawError(shot.tNs).deg()} deg, off target ${aim?.deg()} deg" +
                    ", exposed ${(shot.tNs - atNs) / 1_000_000} ms after the shutter, saved after ${(Platform.nowNs() - atNs) / 1_000_000} ms" +
                    (shot.readoutS?.let { "; readout ${(it * 1e4).toInt() / 10.0} ms" } ?: "") +
                    (fired?.let { (rate, limit) ->
                        "; shutter at ${rate.deg(1)} deg/s (allowed ${limit.deg(1)})" +
                            (shot.exposureS?.let { e -> ", blur ~${kotlin.math.round(rate * e * (info?.session?.camera?.focalPx ?: 0.0) * 10) / 10} px" } ?: "")
                    } ?: "; manual shutter") +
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
                    cam0.copy(focalPx = focal, intrinsicsSource = if (camera.focalScale == 1.0) "capture_result" else "measured")
                } else cam0
                val s = latest.session.copy(
                    camera = cam,
                    frames = latest.session.frames + frame,
                    northHeadingOfYDeg = latest.session.northHeadingOfYDeg ?: orientationSource.northHeadingOfYDeg,
                )
                store.save(latest.dir, s)
                info = latest.copy(session = s)
            }
            pace(shot.exposureS, shot.readoutS)
            val spec = camera.spec.value
            // On the overlay the frame sits where the drift-corrected IMU puts it,
            // until the images say better (register()).
            val shown = frame.copy(q = qc.toArray().toList())
            val placed = if (spec != null) placedFrame(n - 1, shown, spec) else null
            state.update { now -> now.copy(
                filled = now.filled + target,
                frames = if (placed != null) now.frames + placed else now.frames,
                message = null,
                undoable = (info?.session?.frames?.size ?: 0) - runStart,
                locked = now.locked ?: LockedCamera(shot.exposureS, shot.iso, shot.focusDiopters, settings.adaptiveExposure),
            ) }
            shots.tryEmit(target)
            info?.session?.camera?.let { cam ->
                val index = n - 1
                FramePreparer.enqueue(core, path, cam.imageWidth, cam.imageHeight) {
                    register(index, path, shot.tNs, q, cam)
                }
            }
        } catch (e: Exception) {
            log("Capture", "capture failed: $e")
            state.update { now -> now.copy(message = "Capture failed: ${e.message}") }
        } finally {
            shutter.busy = false
            state.update { now -> now.copy(capturing = false) }
        }
    }

    /** How far the scene moved during [shot]'s exposure, in its pixels; null when not known (or simulated: always sharp). */
    private fun blurOf(shot: CapturedFrame): Double? {
        if (camera.isSimulated) return null
        val cam = info?.session?.camera ?: return null
        // The middle row's exposure: the rows are read one after another.
        val mid = shot.tNs + ((shot.readoutS ?: 0.0) * 1e9 / 2).toLong()
        return motionBlurPx(buffer, mid, shot.exposureS ?: return null, shot.focalPx ?: cam.focalPx, cam.imageWidth)
    }

    /**
     * Takes a photo to [path], and again if the phone turned too much while it
     * was exposed: the shutter fires when the phone is still, but the exposure
     * comes a moment later. Keeps the sharpest. It gives up when the phone
     * leaves the target, will not hold stiller than the photo it has, or the
     * capture is being finished, so there is always a photo.
     */
    private suspend fun captureSharp(path: String, target: Int, n: Int, atNs: Long): CapturedFrame {
        // The stillest of the frames up to the shutter; among equals, the nearest to it.
        var best = camera.captureAt(path, atNs) { t ->
            (buffer.rateAt(t) ?: 1.0) * 180 / kotlin.math.PI + kotlin.math.abs(t - atNs) / 100e6
        }
        if (!best.ok) return best
        var bestBlur = blurOf(best) ?: return best
        val first = bestBlur
        val again = "$path.again.jpg"
        var retakes = 0
        while (bestBlur > rules.retakeBlurPx && retakes < rules.maxRetakes) {
            state.update { now -> now.copy(message = "Blurred, hold still") }
            if (!waitForStill(best, bestBlur, target)) break
            retakes++
            val shot = camera.capture(again)
            val blur = if (shot.ok) blurOf(shot) else null
            if (blur != null && blur < bestBlur) {
                store.replaceFile(again.toPath(), path.toPath())
                best = shot
                bestBlur = blur
            } else {
                store.deleteFile(again.toPath())
            }
        }
        log(
            "Capture", "frame $n: motion blur ${tenths(first)} px" +
                if (first > rules.retakeBlurPx) ", taken again $retakes time(s): kept ${tenths(bestBlur)} px" else "",
        )
        return best
    }

    private fun tenths(v: Double) = kotlin.math.round(v * 10) / 10

    /** Waits until the phone is still enough for a better photo of [target] than one blurred by [blurPx]; false: not going to happen. */
    private suspend fun waitForStill(shot: CapturedFrame, blurPx: Double, target: Int): Boolean {
        val dir = targets.getOrNull(target)?.dir ?: return false
        val exposure = shot.exposureS ?: return false
        val focal = shot.focalPx ?: info?.session?.camera?.focalPx ?: return false
        val limit = rules.lockedPace(exposure, focal, shot.readoutS).maxRateRadPerS
        val until = Platform.nowNs() + rules.retakeWaitNs
        while (true) {
            if (finishing) return false
            val q = corrected.latest()?.q ?: return false
            val off = com.saschah.opennodal.math.angleBetween(com.saschah.opennodal.math.opticalAxis(q), dir)
            if (off > rules.keepErrorRad) return false
            val rate = corrected.angularRate() ?: return false
            if (rate < limit) return true
            // Out of time: once more only if it still promises to be clearly better.
            if (Platform.nowNs() > until) return rate * exposure * focal < blurPx / 2
            delay(10)
        }
    }

    /** Set once the user is done: a photo in flight is kept as it is rather than taken again. */
    @kotlin.concurrent.Volatile private var finishing = false

    fun finishUp() {
        finishing = true
    }

    /** Not done after all. */
    fun resume() {
        finishing = false
    }

    /**
     * The shutter's pace once the camera is locked: a short hold, and as still as
     * the exposure needs. With adaptive exposure the camera keeps metering, so
     * each shot still waits a second for it to settle.
     */
    private fun pace(exposureS: Double?, readoutS: Double?) {
        if (!locked) return
        val focal = info?.session?.camera?.focalPx ?: return
        val p = rules.lockedPace(exposureS, focal, readoutS).let {
            if (settings.adaptiveExposure) it.copy(holdNs = maxOf(it.holdNs, minOf(1_000_000_000L, rules.holdNs))) else it
        }
        if (p != shutter.pace) {
            shutter.pace = p
            log(
                "Capture", "shutter: hold ${p.holdNs / 1_000_000} ms, still below ${p.maxRateRadPerS.deg(1)} deg/s " +
                    "(exposure ${exposureS?.let { "1/" + kotlin.math.round(1 / it).toInt() } ?: "unknown"} s, readout " +
                    "${readoutS?.let { "${(it * 1e4).toInt() / 10.0} ms" } ?: "unknown, ${(rules.defaultReadoutS * 1000).toInt()} ms assumed"})",
            )
        }
    }

    /**
     * Measures the IMU's drift at a new frame: registers it against the nearest
     * frame this run has already placed by the images, and feeds the result to
     * [drift]. The first frame is the reference. Before that, checks it for
     * parallax against its nearest neighbour. Runs on the frame preparer.
     */
    private fun register(index: Int, path: String, tNs: Long, raw: Quaternion, cam: SessionCamera) {
        if (!stillThere(index, tNs)) {
            // Undone while it was being prepared: its feature cache is all that is left.
            store.deleteFile((path + ".feat").toPath())
            return
        }
        checkParallax(index, path, tNs, raw, cam)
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
        val axis = com.saschah.opennodal.math.opticalAxis(predicted)
        val sigmaDeg = (drift.sigmaRad(tNs) ?: 0.0) * 180 / kotlin.math.PI
        val near = visionLock.withLock { vision.toMap() }.entries
            .map { it to com.saschah.opennodal.math.angleBetween(axis, com.saschah.opennodal.math.opticalAxis(it.value)) }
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
            val pa = (dir / other.file).toString()
            var r = core.registerPair(pa, qj, path, predicted, cam.imageWidth, cam.imageHeight, cam.focalPx, windowDeg)
            if (r?.q == null) {
                // Once more with a wide search before giving up on this pair.
                val wide = (windowDeg * 2.5).coerceAtMost(30.0)
                if (wide > windowDeg) {
                    r = core.registerPair(pa, qj, path, predicted, cam.imageWidth, cam.imageHeight, cam.focalPx, wide)
                    usedWindow = wide
                }
            }
            val q = r?.q ?: continue
            if (!stillThere(index, tNs)) return
            // With parallax the rotation fits the near things or the far ones,
            // degrees apart: not a measurement of the gyro, and not a reference
            // for the frames after it. It still places the frame on the overlay.
            val trusted = r.parallaxDeg < DRIFT_MAX_PARALLAX_DEG
            if (trusted) {
                visionLock.withLock {
                    vision[index] = q
                    observations[index] = Triple(tNs, raw, q)
                }
                drift.observe(tNs, raw, q)
            }
            log(
                "Drift", "frame ${index + 1} vs ${j + 1}: ${r.inliers} inliers (window ${usedWindow.toFloat()} deg), " +
                    "predicted off by ${com.saschah.opennodal.math.angleBetween(axis, com.saschah.opennodal.math.opticalAxis(q)).deg()} deg; " +
                    (if (trusted) "" else "parallax ${r.parallaxDeg.toFloat()} deg: not used for the drift; ") +
                    "yaw error ${drift.yawError(tNs).deg()} deg ± ${drift.sigmaRad(tNs)?.deg()}, rate ${drift.rateRadPerS?.deg(3)} deg/s",
            )
            // Re-place it on the overlay where the images put it.
            val spec = camera.spec.value ?: return
            val fixed = frames.getOrNull(index)?.copy(q = q.toArray().toList()) ?: return
            val placed = placedFrame(index, fixed, spec)
            state.update { now -> now.copy(
                frames = now.frames.map { if (it.frameIndex == index) placed else it },
            ) }
            return
        }
        log("Drift", "frame ${index + 1}: no registration against ${near.map { it.first.key + 1 }} (${vision.size} placed)")
    }

    /**
     * Parallax between frame [index] and the nearest frame already taken: near
     * things that moved against far ones mean the lens moved, and no stitch can
     * line both up. Measured with the IMU's own orientations for both frames,
     * which turn alike between two shots seconds apart; above the threshold the
     * capture screen shows how to hold the phone, and offers a retake.
     */
    private fun checkParallax(index: Int, path: String, tNs: Long, raw: Quaternion, cam: SessionCamera) {
        val dir = info?.dir ?: return
        val frames = info?.session?.frames ?: return
        val axis = com.saschah.opennodal.math.opticalAxis(raw)
        val reach = 1.2 * 2 * kotlin.math.atan(cam.imageHeight / 2.0 / cam.focalPx)
        val near = frames.withIndex()
            .filter { it.index != index && it.value.q.size == 4 }
            .map { it to com.saschah.opennodal.math.angleBetween(axis, com.saschah.opennodal.math.opticalAxis(it.value.q.toQuaternion())) }
            .filter { it.second < reach }
            .sortedBy { it.second }
            .take(2)
        for ((other, _) in near) {
            val r = core.registerPair(
                (dir / other.value.file).toString(), other.value.q.toQuaternion(), path, raw,
                cam.imageWidth, cam.imageHeight, cam.focalPx, PARALLAX_WINDOW_DEG,
            ) ?: continue
            // Too few matches (sky, a blank wall) say nothing either way: try the next neighbour.
            if (r.matches < 20) continue
            if (!stillThere(index, tNs)) return
            val j = other.index
            val shown = r.parallaxDeg >= TIP_MIN_PARALLAX_DEG && r.parallaxMatches >= TIP_MIN_PARALLAX_MATCHES
            log(
                "Parallax", "frame ${index + 1} vs ${j + 1}: ${r.parallaxDeg.toFloat()} deg in ${r.parallaxMatches} of " +
                    "${r.matches} matches" + if (shown) ": tip shown" else "",
            )
            if (shown) {
                state.update { now -> now.copy(
                    parallaxTip = ParallaxTip(index, index + 1, j + 1, r.parallaxDeg, tNs),
                ) }
            }
            return
        }
    }

    /** The tip's frame can still be retaken: it is this run's last. */
    fun canRetake(tip: ParallaxTip): Boolean {
        val frames = info?.session?.frames ?: return false
        return tip.frameIndex == frames.size - 1 && frames.size > runStart && stillThere(tip.frameIndex, tip.tNs) &&
            !state.value.capturing
    }

    /** Removes the tip's frame so the shutter takes its target again. */
    fun retake(tip: ParallaxTip) {
        if (!canRetake(tip)) return
        log("Capture", "retake of frame ${tip.frame} after the parallax tip")
        dismissTip(tip)
        undoLast()
    }

    fun dismissTip(tip: ParallaxTip) {
        state.update { if (it.parallaxTip == tip) it.copy(parallaxTip = null) else it }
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
            state.update { now -> now.copy(
                filled = filled,
                frames = now.frames.filter { it.frameIndex != index },
                undoable = session.frames.size - runStart,
                message = null,
                parallaxTip = now.parallaxTip?.takeIf { it.frameIndex != index },
            ) }
            shutter.reset()
            log("Capture", "undo: frame ${index + 1} (target ${frame.target}, ${frame.file}) removed")
            if (session.frames.size <= runStart && locked) {
                camera.unlockForSession()
                locked = false
                shutter.pace = rules.firstPace
                state.update { now -> now.copy(locked = null) }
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

    private fun List<Double>.toQuaternion() = Quaternion(this[0], this[1], this[2], this[3])

    private companion object {
        /** From the lock until every frame at hand has it. */
        const val LOCK_SETTLE_MS = 200L
        /** A registration with more parallax than this does not measure the gyro. */
        const val DRIFT_MAX_PARALLAX_DEG = 1.0
        /** The parallax check's search window: both orientations come from the IMU, seconds apart. */
        const val PARALLAX_WINDOW_DEG = 8.0
        /**
         * The tip shows from this much parallax, in enough matches to be sure:
         * on recorded captures, pure rotations stay under 0.2 deg (synthetic) and
         * 1.3 deg (real, held with care); a capture swung about the body reaches 2 to 5.
         */
        const val TIP_MIN_PARALLAX_DEG = 1.5
        const val TIP_MIN_PARALLAX_MATCHES = 15
    }

    fun close() {
        if (closed) return
        closed = true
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
