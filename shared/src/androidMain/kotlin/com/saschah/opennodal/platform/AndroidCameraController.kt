package com.saschah.opennodal.platform

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Size
import android.view.Display
import android.view.Surface
import androidx.annotation.RequiresApi
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.ResolutionInfo
import androidx.camera.core.SurfaceOrientedMeteringPointFactory
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.exifinterface.media.ExifInterface
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.common.util.concurrent.ListenableFuture
import com.saschah.opennodal.capture.FocusPoint
import com.saschah.opennodal.capture.focusPoints
import com.saschah.opennodal.math.Intrinsics
import java.io.File
import java.util.concurrent.Executors
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The back wide camera through CameraX, with Camera2 interop for what CameraX
 * does not expose: AE/AWB locks, video and optical stabilisation off, and the capture results
 * (sensor timestamp, exposure time, ISO) every frame is tagged with.
 *
 * Preview and still capture both use 4:3, so the viewfinder shows the same field
 * of view the frames have and the overlay's intrinsics fit both.
 */
@OptIn(ExperimentalCamera2Interop::class)
class AndroidCameraController(private val context: Context) : CameraController {
    override val isSimulated = false
    private val specState = MutableStateFlow<CameraSpec?>(null)
    override val spec: StateFlow<CameraSpec?> = specState

    private var provider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var imageCapture: ImageCapture? = null
    /** Where photos come from when the live stream is as large as they are; else [imageCapture]. */
    @Volatile private var ring: FrameRing? = null
    private var stillInfo: ResolutionInfo? = null
    private val executor = Executors.newSingleThreadExecutor()

    private data class FrameMeta(val exposureNs: Long?, val iso: Int?, val lens: LensState?, val skewNs: Long?)

    /**
     * The lens as one capture result reports it. The intrinsics follow focus
     * (and whatever the HAL's distortion correction does to the field of view):
     * on a Pixel 11 Pro XL the static LENS_INTRINSIC_CALIBRATION said 2857 px
     * while the frames were 3067 px at 1.5 m and 3249 px at 12 cm.
     */
    private data class LensState(
        val fx: Float,
        val focusDiopters: Float?,
        val crop: android.graphics.Rect?,
        val distortionCorrection: Int?,
        val distortion: FloatArray?,
    ) {
        override fun toString(): String =
            "fx=$fx (active array) focus=${focusDiopters?.let { "$it D" }} crop=${crop?.flattenToString()} " +
                "correction=${when (distortionCorrection) { 0 -> "off"; 1 -> "fast"; 2 -> "hq"; else -> distortionCorrection }} " +
                "distortion=${distortion?.joinToString(",")}"
    }

    /** Output buffer of the still stream (sensor orientation) and the static spec, set in computeSpec. */
    @Volatile private var stillBuffer: Size? = null
    @Volatile private var staticSpec: CameraSpec? = null
    @Volatile private var activeArray: android.graphics.Rect? = null
    private val results = object : LinkedHashMap<Long, FrameMeta>(256, 0.75f, false) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, FrameMeta>?) = size > 240
    }

    private val captureCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
            val ts = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
            val lens = if (Build.VERSION.SDK_INT >= 28) {
                result.get(CaptureResult.LENS_INTRINSIC_CALIBRATION)?.takeIf { it.size >= 2 && it[0] > 0 }?.let { k ->
                    LensState(
                        k[0], result.get(CaptureResult.LENS_FOCUS_DISTANCE), result.get(CaptureResult.SCALER_CROP_REGION),
                        result.get(CaptureResult.DISTORTION_CORRECTION_MODE), result.get(CaptureResult.LENS_DISTORTION),
                    )
                }
            } else null
            val meta = FrameMeta(
                result.get(CaptureResult.SENSOR_EXPOSURE_TIME), result.get(CaptureResult.SENSOR_SENSITIVITY), lens,
                result.get(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW),
            )
            synchronized(results) { results[ts] = meta }
            lens?.let { onLiveLens(it) }
            // How the preview runs: frame interval and how long a frame's metadata
            // arrives after its exposure started (timestamps are on the realtime clock).
            val now = android.os.SystemClock.elapsedRealtimeNanos()
            val prev = lastResultTs
            lastResultTs = ts
            if (prev > 0 && ts > prev && ts - prev < 200_000_000L) {
                intervalNs = if (intervalNs == 0.0) (ts - prev).toDouble() else intervalNs * 0.95 + (ts - prev) * 0.05
            }
            val lat = now - ts
            if (lat in 1..1_000_000_000L) latencyNs = if (latencyNs == 0.0) lat.toDouble() else latencyNs * 0.95 + lat * 0.05
            fpsRange = result.get(CaptureResult.CONTROL_AE_TARGET_FPS_RANGE)?.toString()
            lastExposureNs = meta.exposureNs
            lastSkewNs = meta.skewNs
            lastIso = meta.iso
            ois = result.get(CaptureResult.LENS_OPTICAL_STABILIZATION_MODE)
        }
    }

    @Volatile private var lastResultTs = 0L
    @Volatile private var intervalNs = 0.0
    @Volatile private var latencyNs = 0.0
    @Volatile private var fpsRange: String? = null
    @Volatile private var lastExposureNs: Long? = null
    @Volatile private var lastIso: Int? = null
    @Volatile private var ois: Int? = null
    @Volatile private var bound: String = "not bound"

    override fun diagnostics(): String? {
        if (intervalNs <= 0.0) return null
        return "preview %.1f fps (AE range %s), sensor to result %.0f ms, exposure %.1f ms ISO %s, optical stabilisation %s; %s; %s; %s".format(
            1e9 / intervalNs, fpsRange, latencyNs / 1e6, (lastExposureNs ?: 0L) / 1e6, lastIso, when (ois) { 0 -> "off"; 1 -> "ON"; else -> "unknown" }, bound,
            if (Build.VERSION.SDK_INT >= 29) synced?.diagnostics() else null, dynamicRange,
        )
    }

    private var synced by mutableStateOf<SyncedPreview?>(null)
    @Volatile private var lastSkewNs: Long? = null

    /** The frame's middle row, mid-exposure: rows expose one after the other over the readout. */
    override val previewTimeNs: Long?
        get() = synced?.frame?.let { it.sensorNs + ((lastExposureNs ?: 0L) + (lastSkewNs ?: 0L)) / 2 }

    private val displays = context.getSystemService(DisplayManager::class.java)
    private fun displayTurns(): Int = displays?.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: Surface.ROTATION_0

    /**
     * The activity asks for portrait, but Android 16 no longer heeds that on large screens (an
     * unfolded phone, a tablet). Surface.ROTATION_* counts the quarter turns clockwise the contents
     * are drawn with. A half turn changes no configuration, hence a display listener.
     */
    override var previewQuarterTurns by mutableIntStateOf(displayTurns())
        private set

    @Composable
    override fun Preview(modifier: Modifier) {
        DisposableEffect(Unit) {
            val listener = object : DisplayManager.DisplayListener {
                override fun onDisplayAdded(displayId: Int) {}
                override fun onDisplayRemoved(displayId: Int) {}
                override fun onDisplayChanged(displayId: Int) {
                    if (displayId == Display.DEFAULT_DISPLAY) previewQuarterTurns = displayTurns()
                }
            }
            displays?.registerDisplayListener(listener, Handler(Looper.getMainLooper()))
            previewQuarterTurns = displayTurns()
            onDispose { displays?.unregisterDisplayListener(listener) }
        }
        if (Build.VERSION.SDK_INT >= 29) SyncedPreviewContent(modifier) else PreviewViewContent(modifier)
    }

    @RequiresApi(29)
    @Composable
    private fun SyncedPreviewContent(modifier: Modifier) {
        val owner = LocalLifecycleOwner.current
        DisposableEffect(owner) {
            val s = SyncedPreview { Platform.log("Camera", "$it; ${diagnostics()}") }
            synced = s
            bind(s, owner)
            onDispose {
                unbind()
                synced = null
                s.close()
            }
        }
        Canvas(modifier) {
            val f = synced?.frame ?: return@Canvas
            // Fitted like ViewMapping, which the overlay is drawn with.
            val turns = previewQuarterTurns
            val sideways = turns % 2 != 0
            val scale = minOf(
                size.width / (if (sideways) f.bitmap.height else f.bitmap.width),
                size.height / (if (sideways) f.bitmap.width else f.bitmap.height),
            )
            val w = (f.bitmap.width * scale).roundToInt()
            val h = (f.bitmap.height * scale).roundToInt()
            rotate(-90f * turns) {
                drawImage(
                    f.bitmap.asImageBitmap(),
                    dstOffset = IntOffset(((size.width - w) / 2).roundToInt(), ((size.height - h) / 2).roundToInt()),
                    dstSize = IntSize(w, h),
                )
            }
        }
    }

    /** Before Android 10 a hardware buffer cannot be drawn as a bitmap: the stock view, not in step with the overlay. */
    @Composable
    private fun PreviewViewContent(modifier: Modifier) {
        val owner = LocalLifecycleOwner.current
        val view = remember {
            PreviewView(context).apply {
                scaleType = PreviewView.ScaleType.FIT_CENTER
                implementationMode = PreviewView.ImplementationMode.PERFORMANCE
            }
        }
        AndroidView(factory = { view }, modifier = modifier)
        DisposableEffect(owner) {
            bind(view.surfaceProvider, owner)
            onDispose { unbind() }
        }
    }

    @SuppressLint("RestrictedApi")
    private fun bind(view: Preview.SurfaceProvider, owner: LifecycleOwner) {
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            val p = try {
                future.get()
            } catch (e: Exception) {
                Platform.log("Camera", "no camera provider: $e")
                return@addListener
            }
            provider = p
            val selector = CameraSelector.DEFAULT_BACK_CAMERA
            if (!p.hasCamera(selector)) {
                Platform.log("Camera", "no back camera")
                return@addListener
            }
            // The preview as fast as the phone allows beside a full-size still
            // stream: at 60 fps a frame reaches the screen in about half the time,
            // so the image keeps up with the guide dots. A fixed range also keeps
            // a dim room from dropping the preview to 15 fps (locked exposure
            // then caps at 1/60 or 1/30 s). Fall back step by step.
            for ((fps, live) in listOf(60, 30, null).flatMap { listOf(it to true, it to false) }) {
                if (bindWith(p, owner, selector, view, fps, live)) {
                    computeSpec()
                    return@addListener
                }
            }
            Platform.log("Camera", "bind failed for every configuration")
        }, ContextCompat.getMainExecutor(context))
    }

    /*
     * Optical stabilisation is off, for the preview and the stills: it moves the lens against small
     * shakes, so the picture stays while the phone (and its gyro) really turns. Measured on a Pixel,
     * at 3-6 Hz the targets then moved 3-5 times as far as the scene under them, and every still is
     * shifted by an amount nothing reports (the phone offers no OIS data). The auto-shutter already
     * waits until the phone is still enough for the exposure without it.
     *
     * No zero-shutter-lag either. CameraX 1.6 only buffers frames whose AE and AWB state is
     * CONVERGED, and lockForSession makes both LOCKED: the buffer then keeps its three frames from
     * before the lock and hands them out as the next three photos, however long ago that was.
     */
    private fun bindWith(p: ProcessCameraProvider, owner: LifecycleOwner, selector: CameraSelector, view: Preview.SurfaceProvider, fps: Int?, live: Boolean): Boolean {
        val aspect = AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY
        val previewBuilder = Preview.Builder()
            .setResolutionSelector(ResolutionSelector.Builder().setAspectRatioStrategy(aspect).build())
            .setTargetRotation(Surface.ROTATION_0)
        if (fps != null) previewBuilder.setTargetFrameRate(android.util.Range(fps, fps))
        Camera2Interop.Extender(previewBuilder)
            .setCaptureRequestOption(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
            .setCaptureRequestOption(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF)
            .setSessionCaptureCallback(captureCallback)
        val preview = previewBuilder.build()
        preview.surfaceProvider = view
        val captureBuilder = ImageCapture.Builder()
            .setResolutionSelector(
                ResolutionSelector.Builder()
                    .setAspectRatioStrategy(aspect)
                    .setResolutionStrategy(ResolutionStrategy.HIGHEST_AVAILABLE_STRATEGY)
                    .build()
            )
            .setTargetRotation(Surface.ROTATION_0)
            .setJpegQuality(95)
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
        Camera2Interop.Extender(captureBuilder)
            .setCaptureRequestOption(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF)
            .setSessionCaptureCallback(captureCallback)
        val ic = captureBuilder.build()
        val analysis = if (live) liveStills(aspect) else null
        return try {
            unbind()
            camera = p.bindToLifecycle(owner, selector, preview, analysis ?: ic)
            if (analysis != null) {
                val size = analysis.resolutionInfo?.resolution
                if (size == null || size.width * size.height < MIN_LIVE_PIXELS) {
                    Platform.log("Camera", "live stream of only $size: photos are asked for one by one")
                    unbind()
                    return false
                }
                ring = FrameRing().also { analysis.setAnalyzer(ringExecutor, it) }
                imageCapture = null
            } else imageCapture = ic
            stillInfo = analysis?.resolutionInfo ?: ic.resolutionInfo
            bound = "bound at ${fps?.let { "$it fps" } ?: "the default frame rate"}, " +
                (if (analysis != null) "photos from the live stream" else "photos on request") + " ${stillInfo?.resolution}"
            Platform.log("Camera", bound)
            probeDynamicRange(p, selector)
            true
        } catch (e: Exception) {
            Platform.log("Camera", "bind at fps=$fps, live=$live failed: $e")
            false
        }
    }

    /** Every frame at full size. The queue is as deep as the ring needs; blocking, so none is thrown away before it. */
    private fun liveStills(aspect: AspectRatioStrategy): ImageAnalysis {
        val b = ImageAnalysis.Builder()
            .setResolutionSelector(
                ResolutionSelector.Builder()
                    .setAspectRatioStrategy(aspect)
                    .setResolutionStrategy(ResolutionStrategy.HIGHEST_AVAILABLE_STRATEGY)
                    .build()
            )
            .setTargetRotation(Surface.ROTATION_0)
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_BLOCK_PRODUCER)
            .setImageQueueDepth(FrameRing.DEPTH)
        return b.build()
    }

    private val ringExecutor = Executors.newSingleThreadExecutor()

    private fun unbind() {
        ring?.close()
        ring = null
        provider?.unbindAll()
    }

    /**
     * What this camera offers beyond a plain JPEG, for the log: RAW (DNG) and
     * Ultra HDR still formats, and the vendor's HDR / Night extensions (on
     * Pixels, Google's multi-frame processing for other apps).
     */
    private fun probeDynamicRange(p: ProcessCameraProvider, selector: CameraSelector) {
        val cam = camera ?: return
        val formats = try {
            ImageCapture.getImageCaptureCapabilities(cam.cameraInfo).supportedOutputFormats.map {
                when (it) {
                    ImageCapture.OUTPUT_FORMAT_JPEG -> "jpeg"
                    ImageCapture.OUTPUT_FORMAT_JPEG_ULTRA_HDR -> "ultra_hdr"
                    ImageCapture.OUTPUT_FORMAT_RAW -> "raw"
                    ImageCapture.OUTPUT_FORMAT_RAW_JPEG -> "raw+jpeg"
                    else -> "format$it"
                }
            }
        } catch (e: Exception) {
            listOf("unknown: $e")
        }
        val future = androidx.camera.extensions.ExtensionsManager.getInstanceAsync(context, p)
        future.addListener({
            val ext = try {
                val m = future.get()
                listOf(
                    androidx.camera.extensions.ExtensionMode.HDR to "hdr",
                    androidx.camera.extensions.ExtensionMode.NIGHT to "night",
                    androidx.camera.extensions.ExtensionMode.AUTO to "auto",
                ).filter { (mode, _) -> m.isExtensionAvailable(selector, mode) }.map { it.second }
            } catch (e: Exception) {
                listOf("unknown: $e")
            }
            dynamicRange = "still formats ${formats.joinToString("/")}, extensions ${ext.ifEmpty { listOf("none") }.joinToString("/")}"
            Platform.log("Camera", dynamicRange!!)
        }, ContextCompat.getMainExecutor(context))
    }

    @Volatile private var dynamicRange: String? = null

    private fun computeSpec() {
        val cam = camera ?: return
        val c2 = Camera2CameraInfo.from(cam.cameraInfo)
        val res = stillInfo
        val buffer: Size = res?.resolution ?: Size(4000, 3000)
        val rotation = res?.rotationDegrees ?: 90
        val (w, h) = if (rotation % 180 != 0) buffer.height to buffer.width else buffer.width to buffer.height
        val portraitW = minOf(w, h)
        val portraitH = maxOf(w, h)
        val outLong = portraitH.toDouble()

        val active = c2.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
        val physical = c2.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        val focalMm = c2.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()?.toDouble()
        val calib = if (Build.VERSION.SDK_INT >= 28) c2.getCameraCharacteristic(CameraCharacteristics.LENS_INTRINSIC_CALIBRATION) else null
        val tsSource = c2.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE)

        val activeLong = active?.let { maxOf(it.width(), it.height()).toDouble() }
        var source: String
        var f: Double? = null
        if (calib != null && calib.size >= 2 && calib[0] > 0 && activeLong != null) {
            f = calib[0] * outLong / activeLong
            source = "lens_intrinsic_calibration"
        } else {
            source = "focal_length"
        }
        if (f == null && focalMm != null && physical != null) {
            f = focalMm / maxOf(physical.width, physical.height) * outLong
        }
        if (f == null) {
            f = portraitW / 2.0 / kotlin.math.tan(Math.toRadians(54.0) / 2)
            source = "default_54deg"
        }
        val focal35 = if (focalMm != null && physical != null) {
            focalMm * 43.27 / sqrt((physical.width * physical.width + physical.height * physical.height).toDouble())
        } else null
        val k = Intrinsics(portraitW, portraitH, f, portraitW / 2.0 - 0.5, portraitH / 2.0 - 0.5)
        val ts = when (tsSource) {
            CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME -> "realtime"
            else -> "unknown"
        }
        Platform.log("Camera", "static spec ${portraitW}x$portraitH f=$f ($source) hfov=${Math.toDegrees(k.hfovRad)} ts=$ts")
        stillBuffer = buffer
        activeArray = active
        staticSpec = CameraSpec(k, focalMm, focal35, source, ts)
        // The preview's capture results carry the live focal length within a
        // frame or two; only without them does the static calibration stand.
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            if (specState.value == null) specState.value = staticSpec?.let { it.copy(intrinsics = it.intrinsics.copy(focalPx = it.intrinsics.focalPx * focalScale)) }
        }, 1500)
    }

    /** Focal length in still-frame pixels for a capture result's lens state. */
    private fun outputFocal(l: LensState): Double? {
        val out = stillBuffer ?: return null
        val crop = l.crop ?: activeArray ?: return null
        if (crop.width() <= 0 || crop.height() <= 0) return null
        // A stream shows the largest centred part of the crop region with its own aspect, scaled.
        val s = maxOf(out.width.toDouble() / crop.width(), out.height.toDouble() / crop.height())
        return l.fx * s * focalScale
    }

    private fun onLiveLens(l: LensState) {
        val base = staticSpec ?: return
        val f = outputFocal(l) ?: return
        val cur = specState.value
        if (cur != null && cur.intrinsicsSource == LIVE && abs(cur.intrinsics.focalPx / f - 1) < 0.002) return
        if (cur == null || cur.intrinsicsSource != LIVE) {
            Platform.log("Camera", "live focal $f px (static ${base.intrinsics.focalPx}); $l")
        }
        specState.value = base.copy(intrinsics = base.intrinsics.copy(focalPx = f), intrinsicsSource = LIVE)
    }

    /** Only with frames and motion on one clock can a frame's orientation be told. */
    override val lens: LensId?
        get() = staticSpec?.takeIf { it.timestampSource == "realtime" && synced != null }?.let {
            val k = it.intrinsics
            LensId("${it.focalMm} mm, ${k.focalPx.roundToInt()} px in ${k.width}x${k.height}", Build.VERSION.INCREMENTAL)
        }

    @Volatile private var scaleOfFocal = 1.0
    override var focalScale: Double
        get() = scaleOfFocal
        set(value) {
            val change = value / scaleOfFocal
            scaleOfFocal = value
            specState.value = specState.value?.let { it.copy(intrinsics = it.intrinsics.copy(focalPx = it.intrinsics.focalPx * change)) }
        }

    override suspend fun grayFrame(): GrayFrame? {
        val f = (if (Build.VERSION.SDK_INT >= 29) synced?.gray() else null) ?: return null
        return GrayFrame(f.tNs + ((lastExposureNs ?: 0L) + (lastSkewNs ?: 0L)) / 2, f.width, f.height, f.pixels)
    }

    override suspend fun lockForSession(adaptiveExposure: Boolean): String? {
        val cam = camera ?: return null
        // Meter on the centre (the user is at the horizon) and focus there too, unless it is bare. Keep the result.
        val points = grayFrame()?.let { focusPoints(it) }.orEmpty()
        val factory = SurfaceOrientedMeteringPointFactory(1f, 1f)
        val note = StringBuilder()
        for ((i, p) in points.ifEmpty { listOf(FocusPoint(0.5f, 0.5f, 0f)) }.withIndex()) {
            val (x, y) = onSensor(p.x, p.y, cam.cameraInfo.getSensorRotationDegrees(Surface.ROTATION_0))
            val action = FocusMeteringAction.Builder(factory.createPoint(0.5f, 0.5f), FocusMeteringAction.FLAG_AE or FocusMeteringAction.FLAG_AWB)
                .addPoint(factory.createPoint(x, y), FocusMeteringAction.FLAG_AF)
                .disableAutoCancel()
                .build()
            val sharp = withTimeoutOrNull(if (i == 0) 3000 else 1500) { cam.cameraControl.startFocusAndMetering(action).await()?.isFocusSuccessful }
            note.append(if (i == 0) "focus" else ", then").append(" at %.2f, %.2f of the picture (detail %.1f): ".format(p.x, p.y, p.detail))
                .append(when (sharp) { true -> "found"; false -> "not found"; null -> "no answer" })
            if (sharp == true) break
        }
        val opts = CaptureRequestOptions.Builder()
            .setCaptureRequestOption(CaptureRequest.CONTROL_AWB_LOCK, true)
            .setCaptureRequestOption(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
        if (!adaptiveExposure) opts.setCaptureRequestOption(CaptureRequest.CONTROL_AE_LOCK, true)
        withTimeoutOrNull(2000) { Camera2CameraControl.from(cam.cameraControl).setCaptureRequestOptions(opts.build()).await() }
        return "locked focus/AWB" + (if (adaptiveExposure) "" else "/AE") + "; $note"
    }

    /** A point of the upright picture on the sensor's, which is turned by [rotation] degrees clockwise to be upright. */
    private fun onSensor(x: Float, y: Float, rotation: Int): Pair<Float, Float> = when (rotation) {
        90 -> y to 1 - x
        180 -> 1 - x to 1 - y
        270 -> 1 - y to x
        else -> x to y
    }

    override suspend fun unlockForSession() {
        val cam = camera ?: return
        withTimeoutOrNull(2000) { cam.cameraControl.cancelFocusAndMetering().await() }
        val opts = CaptureRequestOptions.Builder()
            .setCaptureRequestOption(CaptureRequest.CONTROL_AE_LOCK, false)
            .setCaptureRequestOption(CaptureRequest.CONTROL_AWB_LOCK, false)
            .setCaptureRequestOption(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
        withTimeoutOrNull(2000) { Camera2CameraControl.from(cam.cameraControl).setCaptureRequestOptions(opts.build()).await() }
        Platform.log("Camera", "unlocked focus/AE/AWB")
    }

    /**
     * One photo, taken now. One exposed well before it was asked for shows where the phone pointed
     * then, not the target: it is dropped and taken again.
     */
    override suspend fun capture(path: String): CapturedFrame {
        repeat(MAX_TAKES) {
            val askedNs = android.os.SystemClock.elapsedRealtimeNanos()
            val frame = takeOne(path)
            // Only timestamps on the realtime clock can be compared with it.
            val early = askedNs - frame.tNs
            if (!frame.ok || staticSpec?.timestampSource != "realtime" || early <= MAX_EARLY_NS) return frame
            Platform.log("Camera", "the camera gave a photo from ${early / 1_000_000} ms before it was asked: dropped")
        }
        File(path).delete()
        return CapturedFrame(Platform.nowNs(), error = "the camera only gives old photos")
    }

    override suspend fun captureAt(path: String, atNs: Long, cost: (tNs: Long) -> Double): CapturedFrame {
        if (ring == null || staticSpec?.timestampSource != "realtime") return capture(path)
        return fromRing(path, atNs - RING_BACK_NS, atNs, cost)
    }

    /** The best frame exposed from [fromNs] on, once those up to [untilNs] are in. */
    private suspend fun fromRing(path: String, fromNs: Long, untilNs: Long, cost: (tNs: Long) -> Double): CapturedFrame =
        withContext(Dispatchers.IO) {
            val half = (lastExposureNs ?: 0L) / 2
            val still = ring?.take(fromNs, untilNs, 500) { cost(it + half) }
                ?: return@withContext CapturedFrame(Platform.nowNs(), error = "no camera frame")
            // The frame's own metadata comes separately, now and then after it.
            var meta: FrameMeta? = null
            for (i in 0 until 20) {
                meta = synchronized(results) { results[still.tsNs] }
                if (meta != null) break
                delay(10)
            }
            try {
                File(path).writeBytes(still.jpeg(95))
                writeExif(path, still.rotation, meta)
                described(still.tsNs, meta)
            } catch (e: Exception) {
                CapturedFrame(still.tsNs, error = e.toString())
            }
        }

    /** What the camera would have written into its own JPEG. */
    private fun writeExif(path: String, rotation: Int, meta: FrameMeta?) {
        val x = ExifInterface(path)
        x.setAttribute(
            ExifInterface.TAG_ORIENTATION,
            when (rotation) {
                90 -> ExifInterface.ORIENTATION_ROTATE_90
                180 -> ExifInterface.ORIENTATION_ROTATE_180
                270 -> ExifInterface.ORIENTATION_ROTATE_270
                else -> ExifInterface.ORIENTATION_NORMAL
            }.toString(),
        )
        x.setAttribute(ExifInterface.TAG_MAKE, Build.MANUFACTURER)
        x.setAttribute(ExifInterface.TAG_MODEL, Build.MODEL)
        x.setAttribute(
            ExifInterface.TAG_DATETIME_ORIGINAL,
            java.text.SimpleDateFormat("yyyy:MM:dd HH:mm:ss", java.util.Locale.US).format(java.util.Date()),
        )
        meta?.exposureNs?.let { x.setAttribute(ExifInterface.TAG_EXPOSURE_TIME, (it / 1e9).toString()) }
        meta?.iso?.let { x.setAttribute(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, it.toString()) }
        staticSpec?.focalMm?.let { x.setAttribute(ExifInterface.TAG_FOCAL_LENGTH, "${(it * 1000).roundToInt()}/1000") }
        x.saveAttributes()
    }

    private fun described(ts: Long, meta: FrameMeta?): CapturedFrame {
        val exp = meta?.exposureNs
        return CapturedFrame(
            ts + (exp ?: 0L) / 2, exp?.let { it / 1e9 }, meta?.iso?.toDouble(),
            focalPx = meta?.lens?.let { outputFocal(it) }, lens = meta?.lens?.toString(),
            readoutS = meta?.skewNs?.takeIf { it > 0 }?.let { it / 1e9 },
            focusDiopters = meta?.lens?.focusDiopters?.toDouble(),
        )
    }

    private suspend fun takeOne(path: String): CapturedFrame {
        if (ring != null) {
            val now = android.os.SystemClock.elapsedRealtimeNanos()
            val realtime = staticSpec?.timestampSource == "realtime"
            // The newest frame, or the first from now on if the clocks compare.
            return fromRing(path, if (realtime) now else 0L, if (realtime) now else 0L) { -it.toDouble() }
        }
        val ic = imageCapture ?: return CapturedFrame(Platform.nowNs(), error = "camera not ready")
        return suspendCancellableCoroutine { cont ->
            ic.takePicture(executor, object : ImageCapture.OnImageCapturedCallback() {
                override fun onCaptureSuccess(image: ImageProxy) {
                    val ts = image.imageInfo.timestamp
                    val frame = try {
                        val buf = image.planes[0].buffer
                        val bytes = ByteArray(buf.remaining())
                        buf.get(bytes)
                        File(path).writeBytes(bytes)
                        val meta = synchronized(results) {
                            results[ts] ?: results.entries.minByOrNull { abs(it.key - ts) }?.takeIf { abs(it.key - ts) < 20_000_000L }?.value
                        }
                        described(ts, meta)
                    } catch (e: Exception) {
                        CapturedFrame(ts, error = e.toString())
                    } finally {
                        image.close()
                    }
                    if (cont.isActive) cont.resume(frame)
                }

                override fun onError(exception: ImageCaptureException) {
                    if (cont.isActive) cont.resume(CapturedFrame(Platform.nowNs(), error = exception.message ?: "capture error"))
                }
            })
        }
    }

    private companion object {
        const val LIVE = "capture_result"
        /** A camera may expose a photo a few frames before the request reaches it, not more. */
        const val MAX_EARLY_NS = 300_000_000L
        const val MAX_TAKES = 5
        /** How long before the shutter fired a photo may have been exposed: by then the phone was already still. */
        const val RING_BACK_NS = 100_000_000L
        /** A live stream smaller than this is no match for the photos a camera takes on request. */
        const val MIN_LIVE_PIXELS = 7_500_000
    }

    override fun release() {
        try {
            unbind()
        } catch (e: Exception) {
        }
        executor.shutdown()
        ringExecutor.shutdown()
    }
}

private suspend fun <T> ListenableFuture<T>.await(): T? = suspendCancellableCoroutine { cont ->
    addListener({
        val v = try {
            get()
        } catch (e: Exception) {
            null
        }
        if (cont.isActive) cont.resume(v)
    }, Runnable::run)
}
