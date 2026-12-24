package com.saschah.opennodal.platform

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import com.saschah.opennodal.capture.OrientationSample
import com.saschah.opennodal.math.Intrinsics
import kotlinx.coroutines.flow.StateFlow
import okio.Path

/** How the app was launched; adb / simctl can set these. */
data class LaunchOptions(
    /** Fly the simulated camera through every target and stitch, without input. */
    val autopilot: Boolean = false,
    /** Force the simulated camera on or off; null = the setting / automatic. */
    val simulated: Boolean? = null,
    /** Autopilot: stop after the preview stitch. */
    val previewOnly: Boolean = false,
    /** Simulated camera: give its "gyro" a steady yaw drift (deg/s), like an uncalibrated phone. */
    val simDriftDegPerS: Double = 0.0,
)

/** Things only the platform can answer. */
expect object Platform {
    /** "android" or "ios". */
    val name: String
    val make: String
    val model: String
    /** Emulator / simulator: no real motion, maybe no camera. */
    val isVirtualDevice: Boolean
    /** Where sessions and settings live. */
    fun appDataDir(): Path
    /** Scratch space the system may clear; shareable (exports go here). */
    fun cacheDir(): Path
    /** A file path to the bundled simulated-camera scene, or null when it was not packaged. */
    fun simScenePath(): String?
    /** The clock camera frames and motion samples share (Android elapsedRealtimeNanos, iOS host time). */
    fun nowNs(): Long
    /** Physical memory, to decide whether 16K output is offered. */
    fun totalMemoryBytes(): Long
    fun log(tag: String, message: String)
}

/** Orientation from the motion sensors (gyro + accelerometer only). */
interface OrientationSource {
    val available: Boolean
    fun start(listener: (OrientationSample) -> Unit)
    fun stop()
    /** Compass heading of world +Y in degrees, once known; null without a magnetometer. */
    val northHeadingOfYDeg: Double?
    /** Records the raw sensor streams to [path] (CSV) until stopped or called with null. */
    fun logTo(path: String?) {}
}

/** Which way is up, cheaply, for things drawn upright whichever way the phone is held. */
interface GravitySource {
    /** Up along the phone's right (x) and top (y) edges, in units of gravity; null until known. */
    val up: Offset?
    /** Quarter turns clockwise by which the system has turned the screen's contents on the phone. */
    fun quarterTurns(): Int
    fun start()
    fun stop()
}

/** What a camera captures, for session.json. */
data class CameraSpec(
    /** Intrinsics of the saved, upright portrait frame. */
    val intrinsics: Intrinsics,
    val focalMm: Double? = null,
    val focal35mm: Double? = null,
    val intrinsicsSource: String,
    val timestampSource: String,
)

/** A small upright preview picture, 8-bit gray, row by row. [tNs]: mid-exposure of its middle row, on the [Platform.nowNs] clock. */
class GrayFrame(val tNs: Long, val width: Int, val height: Int, val pixels: ByteArray)

/** Which lens, reporting what ([key]), under which system software ([build]). */
data class LensId(val key: String, val build: String)

data class CapturedFrame(
    /** Exposure midpoint, on the [Platform.nowNs] clock. */
    val tNs: Long,
    val exposureS: Double? = null,
    val iso: Double? = null,
    val error: String? = null,
    /** Focal length of this frame in its own pixels, from the camera's per-frame calibration (follows focus). */
    val focalPx: Double? = null,
    /** The lens state the camera reported for this frame, for the log. */
    val lens: String? = null,
    /** Rolling-shutter readout, first row to last, in seconds (null: not reported). */
    val readoutS: Double? = null,
    /** Where the lens was focused, in diopters (1/m; 0 is infinity; null: not reported). */
    val focusDiopters: Double? = null,
) {
    val ok: Boolean get() = error == null
}

interface CameraController {
    val isSimulated: Boolean
    /** Null until the camera is open. */
    val spec: StateFlow<CameraSpec?>
    @Composable
    fun Preview(modifier: Modifier)
    /** The lens in use, once open; null when its field of view cannot be checked here ([grayFrame]). */
    val lens: LensId? get() = null
    /** Factor on every focal length the camera reports, for a phone that reports it wrong. [spec] and the photos follow it. */
    var focalScale: Double
        get() = 1.0
        set(_) {}
    /** The next preview frame, small and gray; null if there is none. */
    suspend fun grayFrame(): GrayFrame? = null
    /** Meter where the camera points, then lock focus, white balance and (unless adaptive) exposure. Returns what it focused on, for the log. */
    suspend fun lockForSession(adaptiveExposure: Boolean): String?
    /** Back to continuous focus, exposure and white balance (the first frame was undone). */
    suspend fun unlockForSession() {}
    /**
     * The middle of the exposure of the preview frame now on the screen, on the
     * [Platform.nowNs] clock; null when the preview shows the present (or the
     * platform cannot tell). Compose state, set together with the frame: what is
     * drawn over the preview must use the orientation of this time, not the newest.
     */
    val previewTimeNs: Long? get() = null
    /**
     * Quarter turns counter-clockwise the preview is drawn with, to undo the system turning the
     * screen's contents: what is drawn over it must turn the same way. Compose state.
     */
    val previewQuarterTurns: Int get() = 0
    /** One line on how the preview runs (frame rate, latency), for the session log; null if unknown. */
    fun diagnostics(): String? = null
    /** Takes one frame and writes it to [path] as JPEG. */
    suspend fun capture(path: String): CapturedFrame
    /**
     * A photo of the moment [atNs] rather than of now, where the camera keeps its last frames: of
     * those up to then, the one with the lowest [cost] of its mid-exposure time.
     */
    suspend fun captureAt(path: String, atNs: Long, cost: (tNs: Long) -> Double): CapturedFrame = capture(path)
    fun release()
}

expect fun createOrientationSource(): OrientationSource
expect fun createGravitySource(): GravitySource
expect fun createCameraController(): CameraController

/** Decodes a JPEG, upright (EXIF orientation applied), at most [maxDim] on its long side. */
expect fun decodeImageFile(path: String, maxDim: Int): ImageBitmap?
/** Wraps RGBA8888 pixels. */
expect fun rgbaToImageBitmap(rgba: ByteArray, width: Int, height: Int): ImageBitmap

expect fun shareImage(path: String)
/** Opens the share sheet for any file. */
expect fun shareFile(path: String, mimeType: String, title: String)

/** Re-encodes a JPEG upright (EXIF orientation applied), at most [maxDim] on its long side; false if it could not. */
expect fun downscaleJpeg(src: String, dst: String, maxDim: Int, quality: Int): Boolean

/**
 * Extra files for a session export, name -> contents: what the platform knows
 * about the device and its motion sensors, and this process's own log.
 */
expect fun platformDiagnostics(): Map<String, String>
/** Adds the file to the gallery / photo library; returns null on success or an error message. */
expect suspend fun saveToGallery(path: String, displayName: String): String?

/** Whether [openInPanoramaViewer] has a system photo-sphere viewer to go to. */
expect val hasPanoramaViewer: Boolean

/**
 * Opens a panorama in the platform's photo-sphere viewer (on Android this saves
 * it to the photo library as [displayName] first); returns what happened.
 */
expect suspend fun openInPanoramaViewer(path: String, displayName: String): String

/** Keeps the app working while a long job runs (Android foreground service, iOS background task). */
expect fun beginBackgroundWork(title: String): BackgroundWork

interface BackgroundWork {
    fun update(text: String, fraction: Double)
    fun end()
}

/** The status bar's icons: light ones over a dark screen, dark ones over a light one. */
@Composable
expect fun StatusBarIcons(light: Boolean)

/** Runtime camera permission. */
interface PermissionState {
    val granted: Boolean
    fun request()
}

@Composable
expect fun rememberCameraPermission(): PermissionState
