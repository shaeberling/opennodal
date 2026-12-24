package com.saschah.opennodal.core

import kotlinx.cinterop.set

import kotlinx.cinterop.DoubleVar

import com.saschah.opennodal.core.native.os_default_stitch_options
import com.saschah.opennodal.core.native.os_equirect_to_cube
import com.saschah.opennodal.core.native.os_plan_targets_v
import com.saschah.opennodal.core.native.os_prepare_frame
import com.saschah.opennodal.core.native.os_measure_focal
import com.saschah.opennodal.core.native.os_register_pair_ex
import com.saschah.opennodal.core.native.os_registration
import com.saschah.opennodal.core.native.os_sim_capture_jpeg
import com.saschah.opennodal.core.native.os_sim_close
import com.saschah.opennodal.core.native.os_sim_open
import com.saschah.opennodal.core.native.os_sim_options
import com.saschah.opennodal.core.native.os_sim_render_rgba
import com.saschah.opennodal.core.native.os_stitch
import com.saschah.opennodal.core.native.os_stitch_options
import com.saschah.opennodal.core.native.os_target
import com.saschah.opennodal.core.native.os_version
import com.saschah.opennodal.math.Quaternion
import com.saschah.opennodal.platform.GrayFrame
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.StableRef
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.value
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.alloc
import kotlinx.cinterop.asStableRef
import kotlinx.cinterop.cstr
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.toCValues

@OptIn(ExperimentalForeignApi::class)
private class ProgressBox(val fn: (Double, String) -> Boolean)

@OptIn(ExperimentalForeignApi::class)
private object CinteropStitchCore : StitchCore {
    override val version: String by lazy { os_version()?.toKString() ?: "?" }

    override fun planTargets(hfovDeg: Double, vfovDeg: Double, overlap: Double, zenithShots: Int, nadirShots: Int, version: Int): List<PlanTarget> = memScoped {
        val n = os_plan_targets_v(version, hfovDeg, vfovDeg, overlap, zenithShots, nadirShots, null, 0)
        if (n <= 0) return@memScoped emptyList()
        val arr = allocArray<os_target>(n)
        os_plan_targets_v(version, hfovDeg, vfovDeg, overlap, zenithShots, nadirShots, arr, n)
        (0 until n).map { i ->
            val t = arr[i]
            PlanTarget(t.yaw_deg, t.pitch_deg, t.row, t.index_in_row)
        }
    }

    override fun stitch(
        sessionDir: String, outputPath: String, options: StitchOptions,
        progress: (Double, String) -> Boolean,
    ): StitchOutcome = memScoped {
        val o = alloc<os_stitch_options>()
        os_default_stitch_options(o.ptr)
        o.output_width = options.outputWidth
        o.preview = if (options.preview) 1 else 0
        o.recenter_yaw = if (options.recenterYaw) 1 else 0
        o.use_imu_prior = if (options.useImuPrior) 1 else 0
        o.seam_mode = options.seamMode
        o.photometric = if (options.photometric) 1 else 0
        o.blend_bands = options.blendBands
        o.pole_blend = if (options.poleBlend) 1 else 0
        o.fill_nadir = if (options.fillNadir) 1 else 0
        o.jpeg_quality = options.jpegQuality
        o.num_threads = options.numThreads
        o.max_registration_pixels = options.maxRegistrationPixels
        o.high_quality = if (options.highQuality) 1 else 0
        options.software?.let { o.software = it.cstr.ptr }
        options.debugDir?.let { o.debug_dir = it.cstr.ptr }
        val cap = 1 shl 20
        val report = allocArray<ByteVar>(cap)
        val box = StableRef.create(ProgressBox(progress))
        val cb = staticCFunction { user: kotlinx.cinterop.COpaquePointer?, fraction: Double, stage: CPointer<ByteVar>? ->
            val b = user!!.asStableRef<ProgressBox>().get()
            if (b.fn(fraction, stage?.toKString() ?: "")) 1 else 0
        }
        val code = try {
            os_stitch(sessionDir, outputPath, o.ptr, cb, box.asCPointer(), report, cap)
        } finally {
            box.dispose()
        }
        StitchOutcome(code, report.toKString())
    }

    override fun prepareFrame(framePath: String, width: Int, height: Int, numThreads: Int): Int = memScoped {
        val o = alloc<os_stitch_options>()
        os_default_stitch_options(o.ptr)
        o.num_threads = numThreads
        os_prepare_frame(framePath, width, height, o.ptr)
    }

    override fun registerPair(
        frameA: String, qA: Quaternion, frameB: String, qBPredicted: Quaternion,
        width: Int, height: Int, focalPx: Double, windowDeg: Double,
    ): Registration? = memScoped {
        val a = allocArray<DoubleVar>(4)
        val b = allocArray<DoubleVar>(4)
        val out = alloc<os_registration>()
        qA.toArray().forEachIndexed { i, v -> a[i] = v }
        qBPredicted.toArray().forEachIndexed { i, v -> b[i] = v }
        val n = os_register_pair_ex(frameA, a, frameB, b, width, height, focalPx, windowDeg, out.ptr)
        if (n < 0) return@memScoped null
        val q = if (n > 0) Quaternion(out.q_b[0], out.q_b[1], out.q_b[2], out.q_b[3]) else null
        Registration(q, n, matches = out.matches, parallaxDeg = out.parallax_deg, parallaxMatches = out.parallax_matches)
    }

    override fun measureFocal(a: GrayFrame, qA: Quaternion, b: GrayFrame, qB: Quaternion, focalPx: Double): Double? = memScoped {
        if (a.width != b.width || a.height != b.height) return@memScoped null
        val qa = allocArray<DoubleVar>(4)
        val qb = allocArray<DoubleVar>(4)
        val scale = alloc<DoubleVar>()
        qA.toArray().forEachIndexed { i, v -> qa[i] = v }
        qB.toArray().forEachIndexed { i, v -> qb[i] = v }
        val n = a.pixels.asUByteArray().usePinned { pa ->
            b.pixels.asUByteArray().usePinned { pb ->
                os_measure_focal(pa.addressOf(0), qa, pb.addressOf(0), qb, a.width, a.height, focalPx, scale.ptr)
            }
        }
        if (n > 0) scale.value else null
    }

    override fun openSim(scenePath: String, options: SimOptions): SimScene? = memScoped {
        val o = alloc<os_sim_options>()
        o.width = options.width
        o.height = options.height
        o.hfov_deg = options.hfovDeg
        o.vignetting = options.vignetting
        o.noise_sigma = options.noiseSigma
        o.jpeg_quality = options.jpegQuality
        val h = os_sim_open(scenePath, o.ptr) ?: return@memScoped null
        IosSimScene(h, options)
    }

    override fun equirectToCube(equirectPath: String, faceSize: Int, outPrefix: String) =
        os_equirect_to_cube(equirectPath, faceSize, outPrefix)
}

@OptIn(ExperimentalForeignApi::class)
private class IosSimScene(private var handle: CPointer<cnames.structs.os_sim>?, override val options: SimOptions) : SimScene {
    override fun renderRgba(q: Quaternion, exposure: Double, width: Int, height: Int, out: ByteArray): Int {
        val h = handle ?: return OS_ERR_ARGS
        if (out.size < width * height * 4) return OS_ERR_ARGS
        return out.usePinned { pinned ->
            os_sim_render_rgba(h, q.toArray().toCValues(), exposure, width, height, pinned.addressOf(0).reinterpret<UByteVar>())
        }
    }

    override fun captureJpeg(q: Quaternion, exposure: Double, path: String): Int {
        val h = handle ?: return OS_ERR_ARGS
        return os_sim_capture_jpeg(h, q.toArray().toCValues(), exposure, path)
    }

    override fun close() {
        handle?.let { os_sim_close(it) }
        handle = null
    }
}

actual fun platformStitchCore(): StitchCore = CinteropStitchCore
