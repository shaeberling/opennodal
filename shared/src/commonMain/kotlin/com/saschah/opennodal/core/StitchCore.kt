package com.saschah.opennodal.core

import com.saschah.opennodal.math.Quaternion
import com.saschah.opennodal.platform.GrayFrame

/** One capture target from the core's planner (os_plan_targets). */
data class PlanTarget(val yawDeg: Double, val pitchDeg: Double, val row: Int, val indexInRow: Int)

/** os_stitch_options, Kotlin-side. Defaults match os_default_stitch_options. */
data class StitchOptions(
    val outputWidth: Int = 8192,
    val preview: Boolean = false,
    val recenterYaw: Boolean = true,
    val useImuPrior: Boolean = true,
    val seamMode: Int = 0,
    val photometric: Boolean = true,
    val blendBands: Int = 0,
    val poleBlend: Boolean = true,
    val fillNadir: Boolean = true,
    val jpegQuality: Int = 92,
    val numThreads: Int = 0,
    val maxRegistrationPixels: Int = 1_200_000,
    val software: String? = null,
    val debugDir: String? = null,
    /** os_stitch_options.high_quality: more care with parallax, slower (ignored for previews). */
    val highQuality: Boolean = false,
) {
    fun toIntArray() = intArrayOf(
        outputWidth, if (preview) 1 else 0, if (recenterYaw) 1 else 0, if (useImuPrior) 1 else 0,
        seamMode, if (photometric) 1 else 0, blendBands, if (poleBlend) 1 else 0, if (fillNadir) 1 else 0,
        jpegQuality, numThreads, maxRegistrationPixels, if (highQuality) 1 else 0,
    )
}

data class StitchOutcome(val code: Int, val reportJson: String) {
    val ok: Boolean get() = code == OS_OK
}

/** os_sim_options. */
data class SimOptions(
    val width: Int = 1500,
    val height: Int = 2000,
    val hfovDeg: Double = 54.0,
    val vignetting: Double = -0.25,
    val noiseSigma: Double = 1.5,
    val jpegQuality: Int = 92,
)

/** An open simulated scene (os_sim*). */
interface SimScene {
    val options: SimOptions
    fun renderRgba(q: Quaternion, exposure: Double, width: Int, height: Int, out: ByteArray): Int
    fun captureJpeg(q: Quaternion, exposure: Double, path: String): Int
    fun close()
}

/**
 * The C core, as the shared code sees it. Android implements it over JNI
 * (AndroidNativeCore), iOS over cinterop; tests use a fake.
 */
/**
 * Frame b measured against frame a: its orientation (world_from_device) when the
 * images register it ([q] null when they do not), and the parallax between the
 * two shots, measured either way (os_register_pair_ex).
 */
data class Registration(
    val q: Quaternion?,
    val inliers: Int,
    val matches: Int = 0,
    /** How far near things moved against far ones between the shots, degrees; 0 when none was seen. */
    val parallaxDeg: Double = 0.0,
    /** Matches showing that parallax. */
    val parallaxMatches: Int = 0,
)

interface StitchCore {
    val version: String
    /** The capture plan; [version] is the session's plan version (os_plan_targets_v). */
    fun planTargets(
        hfovDeg: Double, vfovDeg: Double, overlap: Double, zenithShots: Int, nadirShots: Int,
        version: Int = OS_PLAN_VERSION,
    ): List<PlanTarget>

    /**
     * Blocking; call off the main thread. [progress] returns true to cancel.
     */
    fun stitch(
        sessionDir: String,
        outputPath: String,
        options: StitchOptions,
        progress: (fraction: Double, stage: String) -> Boolean,
    ): StitchOutcome

    /**
     * Detects and caches one frame's registration features (<frame>.feat) while
     * the capture goes on, so the preview stitch after the last shot is quick.
     * [width]/[height] are the session's upright frame size; [numThreads] caps
     * the threads it may use so the capture loop keeps its cores. Blocking;
     * call off the main thread, one at a time.
     */
    fun prepareFrame(framePath: String, width: Int, height: Int, numThreads: Int = 2): Int

    /**
     * os_register_pair_ex: frame b's orientation as the images see it, given frame a's
     * ([qA], trusted) and a prediction for b, and the parallax between them. Its q
     * is null when the two could not be registered; null only on an error.
     */
    fun registerPair(
        frameA: String, qA: Quaternion, frameB: String, qBPredicted: Quaternion,
        width: Int, height: Int, focalPx: Double, windowDeg: Double,
    ): Registration?

    /**
     * os_measure_focal: the factor on [focalPx] (the reported focal length, in the pictures'
     * pixels) that fits how two pictures differ to how the phone turned between them; null
     * when they cannot tell. Blocking; call off the main thread.
     */
    fun measureFocal(a: GrayFrame, qA: Quaternion, b: GrayFrame, qB: Quaternion, focalPx: Double): Double?

    fun openSim(scenePath: String, options: SimOptions): SimScene?
    fun equirectToCube(equirectPath: String, faceSize: Int, outPrefix: String): Int
}

/** OS_PLAN_VERSION: the plan new sessions record. */
const val OS_PLAN_VERSION = 2

const val OS_OK = 0
const val OS_ERR_ARGS = -1
const val OS_ERR_IO = -2
const val OS_ERR_SESSION = -3
const val OS_ERR_CANCELLED = -4
const val OS_ERR_INTERNAL = -5
const val OS_ERR_TOO_FEW_FRAMES = -6

fun errorName(code: Int) = when (code) {
    OS_OK -> "ok"
    OS_ERR_ARGS -> "bad arguments"
    OS_ERR_IO -> "file error"
    OS_ERR_SESSION -> "unreadable session"
    OS_ERR_CANCELLED -> "cancelled"
    OS_ERR_INTERNAL -> "internal error"
    OS_ERR_TOO_FEW_FRAMES -> "too few frames"
    else -> "error $code"
}

/** The platform's core. */
expect fun platformStitchCore(): StitchCore
