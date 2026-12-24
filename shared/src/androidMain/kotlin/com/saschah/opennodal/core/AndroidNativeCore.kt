package com.saschah.opennodal.core

import com.saschah.opennodal.math.Quaternion
import com.saschah.opennodal.platform.GrayFrame

/** Called from native code during os_stitch (see app/src/main/cpp/jni.cpp). */
interface ProgressSink {
    fun onProgress(fraction: Double, stage: String): Boolean
    fun onReport(json: String)
}

/**
 * The JNI surface. The library is built by the app module from core/ plus
 * app/src/main/cpp/jni.cpp; the function names there follow this class.
 */
object AndroidNativeCore {
    init {
        System.loadLibrary("opennodal_jni")
    }

    @JvmStatic external fun version(): String
    @JvmStatic external fun planTargets(hfov: Double, vfov: Double, overlap: Double, zenith: Int, nadir: Int, version: Int): DoubleArray
    @JvmStatic external fun stitch(
        sessionDir: String, outputPath: String, opts: IntArray,
        software: String?, debugDir: String?, sink: ProgressSink?,
    ): Int
    @JvmStatic external fun prepareFrame(path: String, width: Int, height: Int, numThreads: Int): Int
    @JvmStatic external fun registerPair(
        frameA: String, qA: DoubleArray, frameB: String, qB: DoubleArray,
        width: Int, height: Int, focalPx: Double, windowDeg: Double,
    ): DoubleArray
    @JvmStatic external fun measureFocal(
        a: ByteArray, qA: DoubleArray, b: ByteArray, qB: DoubleArray, width: Int, height: Int, focalPx: Double,
    ): Double
    @JvmStatic external fun simOpen(path: String, width: Int, height: Int, hfov: Double, vignetting: Double, noise: Double, quality: Int): Long
    @JvmStatic external fun simClose(handle: Long)
    @JvmStatic external fun simRenderRgba(handle: Long, q: DoubleArray, exposure: Double, width: Int, height: Int, out: ByteArray): Int
    @JvmStatic external fun simCaptureJpeg(handle: Long, q: DoubleArray, exposure: Double, path: String): Int
    @JvmStatic external fun equirectToCube(path: String, faceSize: Int, prefix: String): Int
}

private object JniStitchCore : StitchCore {
    override val version: String by lazy { AndroidNativeCore.version() }

    override fun planTargets(hfovDeg: Double, vfovDeg: Double, overlap: Double, zenithShots: Int, nadirShots: Int, version: Int): List<PlanTarget> {
        val flat = AndroidNativeCore.planTargets(hfovDeg, vfovDeg, overlap, zenithShots, nadirShots, version)
        return (0 until flat.size / 4).map { i ->
            PlanTarget(flat[4 * i], flat[4 * i + 1], flat[4 * i + 2].toInt(), flat[4 * i + 3].toInt())
        }
    }

    override fun stitch(
        sessionDir: String, outputPath: String, options: StitchOptions,
        progress: (Double, String) -> Boolean,
    ): StitchOutcome {
        var report = ""
        val sink = object : ProgressSink {
            override fun onProgress(fraction: Double, stage: String) = progress(fraction, stage)
            override fun onReport(json: String) {
                report = json
            }
        }
        val code = AndroidNativeCore.stitch(sessionDir, outputPath, options.toIntArray(), options.software, options.debugDir, sink)
        return StitchOutcome(code, report)
    }

    override fun prepareFrame(framePath: String, width: Int, height: Int, numThreads: Int) =
        AndroidNativeCore.prepareFrame(framePath, width, height, numThreads)

    override fun registerPair(
        frameA: String, qA: Quaternion, frameB: String, qBPredicted: Quaternion,
        width: Int, height: Int, focalPx: Double, windowDeg: Double,
    ): Registration? {
        val r = AndroidNativeCore.registerPair(frameA, qA.toArray(), frameB, qBPredicted.toArray(), width, height, focalPx, windowDeg)
        val n = r[0].toInt()
        if (n < 0) return null
        val q = if (n > 0) Quaternion(r[1], r[2], r[3], r[4]) else null
        return Registration(q, n, matches = r[7].toInt(), parallaxDeg = r[5], parallaxMatches = r[6].toInt())
    }

    override fun measureFocal(a: GrayFrame, qA: Quaternion, b: GrayFrame, qB: Quaternion, focalPx: Double): Double? {
        if (a.width != b.width || a.height != b.height) return null
        return AndroidNativeCore.measureFocal(a.pixels, qA.toArray(), b.pixels, qB.toArray(), a.width, a.height, focalPx).takeIf { it > 0 }
    }

    override fun openSim(scenePath: String, options: SimOptions): SimScene? {
        val h = AndroidNativeCore.simOpen(
            scenePath, options.width, options.height, options.hfovDeg,
            options.vignetting, options.noiseSigma, options.jpegQuality,
        )
        if (h == 0L) return null
        return object : SimScene {
            private var handle = h
            override val options = options
            override fun renderRgba(q: Quaternion, exposure: Double, width: Int, height: Int, out: ByteArray) =
                if (handle == 0L) OS_ERR_ARGS else AndroidNativeCore.simRenderRgba(handle, q.toArray(), exposure, width, height, out)

            override fun captureJpeg(q: Quaternion, exposure: Double, path: String) =
                if (handle == 0L) OS_ERR_ARGS else AndroidNativeCore.simCaptureJpeg(handle, q.toArray(), exposure, path)

            override fun close() {
                if (handle != 0L) AndroidNativeCore.simClose(handle)
                handle = 0L
            }
        }
    }

    override fun equirectToCube(equirectPath: String, faceSize: Int, outPrefix: String) =
        AndroidNativeCore.equirectToCube(equirectPath, faceSize, outPrefix)
}

actual fun platformStitchCore(): StitchCore = JniStitchCore
