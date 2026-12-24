package com.saschah.opennodal.capture

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import com.saschah.opennodal.core.GuardedSimScene
import com.saschah.opennodal.core.OS_OK
import com.saschah.opennodal.core.SimScene
import com.saschah.opennodal.core.StitchCore
import com.saschah.opennodal.core.SimOptions
import com.saschah.opennodal.math.DEG
import com.saschah.opennodal.math.Intrinsics
import com.saschah.opennodal.math.Quaternion
import com.saschah.opennodal.math.cameraForYawPitch
import com.saschah.opennodal.math.toRad
import com.saschah.opennodal.math.worldFromDevice
import com.saschah.opennodal.platform.CameraController
import com.saschah.opennodal.platform.CameraSpec
import com.saschah.opennodal.platform.CapturedFrame
import com.saschah.opennodal.platform.OrientationSource
import com.saschah.opennodal.platform.Platform
import com.saschah.opennodal.platform.rgbaToImageBitmap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.PI
import kotlin.math.cos
import kotlin.random.Random

/**
 * A camera and an IMU inside a panorama: the core renders what a phone held at
 * the current orientation would see (os_sim_*). Orientation comes from drag
 * gestures, or from the [autopilot], which flies to each target in turn so a
 * whole capture can run with nobody touching the screen.
 *
 * Both halves read the same orientation, so a frame and the pose it is tagged
 * with agree exactly — unlike a real phone, which is the point of a reference.
 */
class SimulatedRig(
    private val core: StitchCore,
    scenePath: String?,
    private val options: SimOptions = SimOptions(),
) : CameraController, OrientationSource {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val scene: SimScene? = scenePath?.let { core.openSim(it, options) }?.let(::GuardedSimScene)
    val sceneMissing: Boolean get() = scene == null

    // Yaw/pitch of the optical axis, radians; roll for jitter.
    private var yaw = 0.0
    private var pitch = 0.0
    private val orientation = MutableStateFlow(poseOf(0.0, 0.0, 0.0))
    private var lastSample: OrientationSample? = null
    private var listener: ((OrientationSample) -> Unit)? = null
    private var ticker: Job? = null
    private var autopilotJob: Job? = null

    /**
     * A steady yaw drift on the simulated "gyro" (rad/s): the orientation it
     * reports turns away from the truth the camera renders, as a phone with an
     * uncalibrated gyro bias does. Frames are rendered from the true pose.
     */
    var yawDriftRadPerS: Double = 0.0
    private val t0Ns = Platform.nowNs()
    private fun reported(q: Quaternion, tNs: Long): Quaternion =
        if (yawDriftRadPerS == 0.0) q
        else (Quaternion.fromAxisAngle(com.saschah.opennodal.math.Vec3(0.0, 0.0, 1.0), yawDriftRadPerS * (tNs - t0Ns) / 1e9) * q).normalized()

    override val isSimulated = true
    override val available = true
    override val northHeadingOfYDeg: Double? = 0.0

    private val specState = MutableStateFlow<CameraSpec?>(
        CameraSpec(
            intrinsics = Intrinsics.fromHfov(options.width, options.height, options.hfovDeg),
            intrinsicsSource = "simulated",
            timestampSource = "simulated",
        )
    )
    override val spec: StateFlow<CameraSpec?> = specState

    private fun poseOf(yaw: Double, pitch: Double, roll: Double): Quaternion {
        var r = cameraForYawPitch(yaw, pitch)
        if (roll != 0.0) {
            // Roll about the optical axis (camera z).
            val c = cos(roll)
            val s = kotlin.math.sin(roll)
            val rz = com.saschah.opennodal.math.Mat3(doubleArrayOf(c, -s, 0.0, s, c, 0.0, 0.0, 0.0, 1.0))
            r = r * rz
        }
        return worldFromDevice(r)
    }

    private fun setPose(yaw: Double, pitch: Double, roll: Double = 0.0) {
        this.yaw = yaw
        this.pitch = pitch.coerceIn(-PI / 2, PI / 2)
        orientation.value = poseOf(this.yaw, this.pitch, roll)
    }

    // --- OrientationSource -------------------------------------------------

    override fun start(listener: (OrientationSample) -> Unit) {
        this.listener = listener
        ticker?.cancel()
        ticker = scope.launch {
            while (isActive) {
                val t = Platform.nowNs()
                lastSample = OrientationSample(t, orientation.value)
                this@SimulatedRig.listener?.invoke(OrientationSample(t, reported(orientation.value, t)))
                delay(16)
            }
        }
    }

    override fun stop() {
        ticker?.cancel()
        ticker = null
        listener = null
    }

    // --- CameraController --------------------------------------------------

    @Composable
    override fun Preview(modifier: Modifier) {
        val q by orientation.collectAsState()
        var frame by remember { mutableStateOf<ImageBitmap?>(null) }
        val w = 360
        val h = 480
        val buffer = remember { ByteArray(w * h * 4) }
        LaunchedEffect(q) {
            val s = scene ?: return@LaunchedEffect
            val bmp = withContext(Dispatchers.Default) {
                if (s.renderRgba(q, 1.0, w, h, buffer) == OS_OK) rgbaToImageBitmap(buffer.copyOf(), w, h) else null
            }
            if (bmp != null) frame = bmp
        }
        Box(
            modifier.background(Color.Black).pointerInput(Unit) {
                detectDragGestures { change, drag ->
                    change.consume()
                    if (autopilotJob?.isActive == true) return@detectDragGestures
                    // Dragging the scene: the world follows the finger, the camera turns the other way.
                    val degPerPx = options.hfovDeg / size.width
                    setPose(yaw - drag.x * degPerPx * DEG, pitch + drag.y * degPerPx * DEG)
                }
            },
            contentAlignment = Alignment.Center,
        ) {
            val f = frame
            if (f != null) {
                Image(f, contentDescription = null, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize())
            } else if (scene == null) {
                Text("Simulated camera: no scene bundled (run scripts/fetch-testdata.sh)", color = Color.White)
            }
        }
    }

    override suspend fun lockForSession(adaptiveExposure: Boolean): String? = null

    override suspend fun capture(path: String): CapturedFrame = withContext(Dispatchers.Default) {
        val s = scene ?: return@withContext CapturedFrame(Platform.nowNs(), error = "no scene")
        val sample = lastSample ?: OrientationSample(Platform.nowNs(), orientation.value)
        val rc = s.captureJpeg(sample.q, 1.0, path)
        if (rc == OS_OK) CapturedFrame(sample.tNs, exposureS = 1.0 / 120, iso = 100.0)
        else CapturedFrame(sample.tNs, error = "os_sim_capture_jpeg returned $rc")
    }

    override fun release() {
        stop()
        autopilotJob?.cancel()
        scene?.close()
        scope.cancel()
    }

    // --- Autopilot ---------------------------------------------------------

    /**
     * Flies to the nearest unfilled target, holds still until it is captured,
     * and moves on; [onDone] when [unfilled] is empty. A little jitter keeps the
     * stitcher honest.
     */
    fun startAutopilot(
        unfilled: () -> List<GuideTarget>,
        displayed: () -> Quaternion? = { null },
        onDone: () -> Unit,
    ) {
        autopilotJob?.cancel()
        autopilotJob = scope.launch {
            val rnd = Random(42)
            delay(800)
            // Steer like a person: by where the app *shows* the camera pointing, which
            // differs from the truth by whatever IMU drift it has not taken out.
            fun offset(): Quaternion {
                val shown = displayed() ?: return Quaternion(1.0, 0.0, 0.0, 0.0)
                return (shown * orientation.value.conjugate()).normalized()
            }
            fun aimFor(dir: com.saschah.opennodal.math.Vec3): Pair<Double, Double> {
                val d = offset().conjugate().rotate(dir)
                return com.saschah.opennodal.math.yawPitchOf(d)
            }
            while (isActive) {
                val todo = unfilled()
                if (todo.isEmpty()) break
                val shownAxis = offset().rotate(com.saschah.opennodal.math.dirFromYawPitch(yaw, pitch))
                val next = todo.minBy { com.saschah.opennodal.math.angleBetween(shownAxis, it.dir) }
                val jy = (rnd.nextDouble() - 0.5) * 0.8 * DEG
                val jp = (rnd.nextDouble() - 0.5) * 0.8 * DEG
                val jr = (rnd.nextDouble() - 0.5) * 2.0 * DEG
                val (ty, tp) = aimFor(next.dir)
                flyTo(ty + jy, (tp + jp).coerceIn(-PI / 2, PI / 2), jr)
                // Hold still until the shutter takes it, nudging back onto the dot if it moves
                // (as the drift estimate settles); give up after a while and move on.
                var waited = 0
                while (isActive && unfilled().any { it.index == next.index } && waited < 6000) {
                    delay(50)
                    waited += 50
                    if (waited % 500 == 0) {
                        val (ay, ap) = aimFor(next.dir)
                        setPose(ay + jy, (ap + jp).coerceIn(-PI / 2, PI / 2), jr)
                    }
                }
            }
            onDone()
        }
    }

    fun stopAutopilot() {
        autopilotJob?.cancel()
    }

    private suspend fun flyTo(targetYaw: Double, targetPitch: Double, targetRoll: Double) {
        val y0 = yaw
        var dy = targetYaw - y0
        while (dy > PI) dy -= 2 * PI
        while (dy < -PI) dy += 2 * PI
        val p0 = pitch
        val steps = 30
        for (i in 1..steps) {
            val t = i.toDouble() / steps
            val e = t * t * (3 - 2 * t)
            setPose(y0 + dy * e, p0 + (targetPitch - p0) * e, targetRoll * e)
            delay(16)
        }
        setPose(y0 + dy, targetPitch, targetRoll)
    }
}
