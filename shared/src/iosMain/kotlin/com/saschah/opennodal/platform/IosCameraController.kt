package com.saschah.opennodal.platform

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.UIKitView
import com.saschah.opennodal.math.Intrinsics
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.FloatVar
import kotlinx.cinterop.cValue
import platform.CoreMedia.CMVideoDimensions
import kotlinx.cinterop.get
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.useContents
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import platform.AVFoundation.AVCaptureConnection
import platform.AVFoundation.AVCaptureDevice
import platform.AVFoundation.AVCaptureDeviceInput
import platform.AVFoundation.AVCaptureDevicePositionBack
import platform.AVFoundation.AVCaptureDeviceTypeBuiltInWideAngleCamera
import platform.AVFoundation.AVCaptureExposureModeContinuousAutoExposure
import platform.AVFoundation.AVCaptureExposureModeCustom
import platform.AVFoundation.AVCaptureExposureModeLocked
import platform.AVFoundation.AVCaptureFocusModeAutoFocus
import platform.AVFoundation.AVCaptureFocusModeContinuousAutoFocus
import platform.AVFoundation.AVCaptureFocusModeLocked
import platform.AVFoundation.AVCaptureOutput
import platform.AVFoundation.AVCapturePhoto
import platform.AVFoundation.AVCapturePhotoCaptureDelegateProtocol
import platform.AVFoundation.AVCapturePhotoOutput
import platform.AVFoundation.AVCapturePhotoQualityPrioritizationSpeed
import platform.AVFoundation.AVCapturePhotoSettings
import platform.AVFoundation.AVCaptureSession
import platform.AVFoundation.AVCaptureSessionPresetPhoto
import platform.AVFoundation.AVCaptureVideoDataOutput
import platform.AVFoundation.AVCaptureVideoDataOutputSampleBufferDelegateProtocol
import platform.AVFoundation.AVCaptureVideoOrientationPortrait
import platform.AVFoundation.AVCaptureVideoPreviewLayer
import platform.AVFoundation.AVCaptureWhiteBalanceModeContinuousAutoWhiteBalance
import platform.AVFoundation.AVCaptureWhiteBalanceModeLocked
import platform.AVFoundation.AVLayerVideoGravityResizeAspect
import platform.AVFoundation.AVMediaTypeVideo
import platform.AVFoundation.AVVideoCodecKey
import platform.AVFoundation.AVVideoCodecTypeJPEG
import platform.AVFoundation.CMVideoDimensionsValue
import platform.AVFoundation.ISO
import platform.AVFoundation.adjustingExposure
import platform.AVFoundation.adjustingFocus
import platform.AVFoundation.adjustingWhiteBalance
import platform.AVFoundation.automaticallyAdjustsVideoHDREnabled
import platform.AVFoundation.defaultDeviceWithDeviceType
import platform.AVFoundation.exposureDuration
import platform.AVFoundation.exposureMode
import platform.AVFoundation.exposurePointOfInterest
import platform.AVFoundation.exposurePointOfInterestSupported
import platform.AVFoundation.fileDataRepresentation
import platform.AVFoundation.focusMode
import platform.AVFoundation.focusPointOfInterest
import platform.AVFoundation.focusPointOfInterestSupported
import platform.AVFoundation.globalToneMappingEnabled
import platform.AVFoundation.isExposureModeSupported
import platform.AVFoundation.isFocusModeSupported
import platform.AVFoundation.isWhiteBalanceModeSupported
import platform.AVFoundation.lensAperture
import platform.AVFoundation.lensPosition
import platform.AVFoundation.setExposureModeCustomWithDuration
import platform.AVFoundation.videoHDREnabled
import platform.AVFoundation.whiteBalanceMode
import platform.CoreFoundation.CFDataGetBytePtr
import platform.CoreFoundation.CFDataGetLength
import platform.CoreFoundation.CFDataRef
import platform.CoreGraphics.CGPointMake
import platform.CoreGraphics.CGRectMake
import platform.CoreMedia.CMGetAttachment
import platform.CoreMedia.CMSampleBufferGetImageBuffer
import platform.CoreMedia.CMSampleBufferGetPresentationTimeStamp
import platform.CoreMedia.CMSampleBufferRef
import platform.CoreMedia.CMTimeGetSeconds
import platform.CoreMedia.CMTimeMakeWithSeconds
import platform.CoreMedia.CMVideoFormatDescriptionGetDimensions
import platform.CoreMedia.kCMSampleBufferAttachmentKey_CameraIntrinsicMatrix
import platform.CoreVideo.CVPixelBufferGetHeight
import platform.CoreVideo.CVPixelBufferGetWidth
import platform.Foundation.NSError
import platform.Foundation.NSValue
import platform.Foundation.writeToFile
import platform.QuartzCore.CACurrentMediaTime
import platform.UIKit.UIView
import platform.darwin.DISPATCH_QUEUE_PRIORITY_DEFAULT
import platform.darwin.NSObject
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_global_queue
import platform.darwin.dispatch_get_main_queue
import platform.darwin.dispatch_queue_create
import kotlin.concurrent.Volatile
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlin.math.round
import kotlin.math.tan

/**
 * The back wide camera through AVFoundation.
 *
 * - Photos come from an AVCapturePhotoOutput at about 12 MP, with the least
 *   processing the phone offers (quality prioritization .speed: no Deep Fusion,
 *   no multi-frame fusion where it can be avoided) and one tone curve for every
 *   frame (global tone mapping) where the format supports it, so neighbouring
 *   frames match in brightness and the seams do not show.
 * - A video data output beside it delivers the camera's per-frame intrinsic
 *   matrix, which follows focus; its focal length, scaled to the photo, replaces
 *   the nominal one from the field of view (the same reason Android uses the
 *   capture result's calibration, not the static one). It also times the preview.
 * - [lockForSession] meters and focuses at the centre, waits for the camera to
 *   settle, then locks focus, white balance and exposure. Like Android's 60 fps
 *   preview, the locked exposure is at most 1/60 s; ISO rises to make up for it.
 * - Photo timestamps are host time, the clock CoreMotion and [Platform.nowNs] use.
 *
 * iOS reports neither the rolling-shutter readout nor focus in diopters, so
 * those stay null (the auto-shutter assumes a 20 ms readout); the lens position
 * (0 near .. 1 far, uncalibrated) goes into the frame's lens line for the log.
 */
@OptIn(ExperimentalForeignApi::class)
class IosCameraController : CameraController {
    override val isSimulated = false
    private val specState = MutableStateFlow<CameraSpec?>(null)
    override val spec: StateFlow<CameraSpec?> = specState

    private val session = AVCaptureSession()
    private val output = AVCapturePhotoOutput()
    private val video = AVCaptureVideoDataOutput()
    private val videoQueue = dispatch_queue_create("opennodal.camera.video", null)
    private val device: AVCaptureDevice? =
        AVCaptureDevice.defaultDeviceWithDeviceType(AVCaptureDeviceTypeBuiltInWideAngleCamera, AVMediaTypeVideo, AVCaptureDevicePositionBack)
    private var photoDelegate: NSObject? = null
    private var configured = false

    /** The spec from the field of view, in photo pixels; the live focal replaces its focal. */
    private var base: CameraSpec? = null
    private var photoW = 0
    private var photoH = 0
    private var notes = ""

    // Written on the video queue, read anywhere.
    @Volatile private var liveFocalPx: Double? = null
    @Volatile private var intervalNs = 0.0
    @Volatile private var latencyNs = 0.0
    @Volatile private var lastPtsNs = 0L
    private var shownNs by mutableStateOf<Long?>(null)
    override val previewTimeNs: Long? get() = shownNs
    @Volatile private var bufferDims = ""
    @Volatile private var matrixDelivered = false

    private val videoDelegate = object : NSObject(), AVCaptureVideoDataOutputSampleBufferDelegateProtocol {
        override fun captureOutput(output: AVCaptureOutput, didOutputSampleBuffer: CMSampleBufferRef?, fromConnection: AVCaptureConnection) {
            val buf = didOutputSampleBuffer ?: return
            val pts = (CMTimeGetSeconds(CMSampleBufferGetPresentationTimeStamp(buf)) * 1e9).toLong()
            val now = (CACurrentMediaTime() * 1e9).toLong()
            if (lastPtsNs > 0 && pts > lastPtsNs) {
                val dt = (pts - lastPtsNs).toDouble()
                intervalNs = if (intervalNs == 0.0) dt else intervalNs * 0.95 + dt * 0.05
                latencyNs = if (latencyNs == 0.0) (now - pts).toDouble() else latencyNs * 0.95 + (now - pts) * 0.05
            }
            lastPtsNs = pts
            // The preview layer shows the same frames, about when they arrive here. It does not say
            // which one is showing, so this can be a frame off; the newest orientation is several.
            val mid = pts + ((device?.let { CMTimeGetSeconds(it.exposureDuration) } ?: 0.0) * 1e9 / 2).toLong()
            dispatch_async(dispatch_get_main_queue()) { shownNs = mid }
            val image = CMSampleBufferGetImageBuffer(buf) ?: return
            val bw = CVPixelBufferGetWidth(image).toInt()
            val bh = CVPixelBufferGetHeight(image).toInt()
            bufferDims = "${bw}x$bh"
            val att = CMGetAttachment(buf, kCMSampleBufferAttachmentKey_CameraIntrinsicMatrix, null) ?: return
            val data: CFDataRef = att.reinterpret()
            if (CFDataGetLength(data) < 48) return
            // matrix_float3x3: three columns of simd_float3, 16 bytes each, in this buffer's pixels.
            val m: CPointer<FloatVar> = CFDataGetBytePtr(data)!!.reinterpret()
            val fx = m[0].toDouble()
            val fy = m[5].toDouble()
            if (fx <= 0 || fy <= 0) return
            matrixDelivered = true
            onLiveFocal((fx + fy) / 2 * maxOf(photoW, photoH) / maxOf(bw, bh))
        }
    }

    private fun onLiveFocal(f: Double) {
        val b = base ?: return
        val cur = specState.value ?: return
        // A focal far from the field of view's is a unit mix-up, not the lens: keep the nominal one.
        if (abs(f / b.intrinsics.focalPx - 1) > 0.15) {
            if (liveFocalPx == null) Platform.log("Camera", "intrinsic matrix focal $f px is far from the nominal ${b.intrinsics.focalPx}; not used")
            liveFocalPx = -1.0
            return
        }
        if (liveFocalPx == -1.0) return
        liveFocalPx = f
        if (cur.intrinsicsSource == LIVE && abs(cur.intrinsics.focalPx / f - 1) < 0.002) return
        if (cur.intrinsicsSource != LIVE) Platform.log("Camera", "live focal $f px (nominal ${b.intrinsics.focalPx})")
        specState.value = b.copy(intrinsics = b.intrinsics.copy(focalPx = f), intrinsicsSource = LIVE)
    }

    private fun configure() {
        if (configured) return
        configured = true
        val dev = device ?: return
        session.beginConfiguration()
        session.sessionPreset = AVCaptureSessionPresetPhoto
        val input = AVCaptureDeviceInput.deviceInputWithDevice(dev, null) as? AVCaptureDeviceInput
        if (input != null && session.canAddInput(input)) session.addInput(input)
        if (session.canAddOutput(output)) session.addOutput(output)
        output.connectionWithMediaType(AVMediaTypeVideo)?.let {
            if (it.isVideoOrientationSupported()) it.videoOrientation = AVCaptureVideoOrientationPortrait
        }
        output.maxPhotoQualityPrioritization = AVCapturePhotoQualityPrioritizationSpeed
        video.alwaysDiscardsLateVideoFrames = true
        video.setSampleBufferDelegate(videoDelegate, videoQueue)
        if (session.canAddOutput(video)) session.addOutput(video)
        val matrix = video.connectionWithMediaType(AVMediaTypeVideo)?.let {
            if (it.isCameraIntrinsicMatrixDeliverySupported()) { it.cameraIntrinsicMatrixDeliveryEnabled = true; true } else false
        } ?: false

        // About 12 MP: the largest photo size the format offers up to 13 MP (48 MP would quadruple
        // stitching time and memory for little gain at panorama scale).
        val sizes = dev.activeFormat.supportedMaxPhotoDimensions.mapNotNull { v ->
            (v as? NSValue)?.CMVideoDimensionsValue?.useContents { width.toInt() to height.toInt() }
        }
        val pick = sizes.filter { it.first.toLong() * it.second <= 13_000_000L }.maxByOrNull { it.first.toLong() * it.second }
            ?: sizes.minByOrNull { it.first.toLong() * it.second }
        if (pick != null) {
            output.maxPhotoDimensions = dimensions(pick.first, pick.second)
        }
        session.commitConfiguration()

        val (pw, ph) = output.maxPhotoDimensions.useContents { width.toInt() to height.toInt() }.takeIf { it.first > 0 }
            ?: CMVideoFormatDescriptionGetDimensions(dev.activeFormat.formatDescription).useContents { width.toInt() to height.toInt() }
        photoW = minOf(pw, ph)
        photoH = maxOf(pw, ph)

        if (dev.lockForConfiguration(null)) {
            if (dev.activeFormat.isGlobalToneMappingSupported()) dev.globalToneMappingEnabled = true
            if (dev.activeFormat.isVideoHDRSupported()) {
                dev.automaticallyAdjustsVideoHDREnabled = false
                dev.videoHDREnabled = false
            }
            dev.unlockForConfiguration()
        }

        // videoFieldOfView is across the sensor's long side.
        val fov = dev.activeFormat.videoFieldOfView.toDouble()
        val f = photoH / 2.0 / tan(fov * kotlin.math.PI / 360.0)
        val spec = CameraSpec(
            Intrinsics(photoW, photoH, f, photoW / 2.0 - 0.5, photoH / 2.0 - 0.5),
            intrinsicsSource = "video_field_of_view", timestampSource = "host",
        )
        base = spec
        specState.value = spec
        notes = "photo ${photoW}x$photoH of ${sizes.joinToString { "${it.first}x${it.second}" }}, quality speed" +
            ", global tone mapping " + (if (dev.activeFormat.isGlobalToneMappingSupported()) "on" else "unsupported") +
            ", intrinsic matrix " + (if (matrix) "requested" else "unsupported")
        Platform.log("Camera", "fov=$fov nominal f=$f; $notes")
        dispatch_async(dispatch_get_global_queue(DISPATCH_QUEUE_PRIORITY_DEFAULT.toLong(), 0u)) { session.startRunning() }
    }

    override fun diagnostics(): String? {
        val dev = device ?: return null
        val fps = if (intervalNs > 0) "preview %.1f fps".fmt(1e9 / intervalNs) else "preview not timed"
        val exp = CMTimeGetSeconds(dev.exposureDuration)
        return "$fps ($bufferDims), sensor to buffer %.0f ms, exposure %.2f ms ISO %.0f, lens position %.3f; %s; intrinsic matrix %s".fmt(
            latencyNs / 1e6, exp * 1e3, dev.ISO.toDouble(), dev.lensPosition.toDouble(), notes,
            if (matrixDelivered) "delivered" else "not delivered",
        )
    }

    @Composable
    override fun Preview(modifier: Modifier) {
        UIKitView(
            factory = {
                configure()
                val layer = AVCaptureVideoPreviewLayer(session = session)
                layer.videoGravity = AVLayerVideoGravityResizeAspect
                layer.connection?.let { if (it.isVideoOrientationSupported()) it.videoOrientation = AVCaptureVideoOrientationPortrait }
                PreviewView(layer)
            },
            modifier = modifier,
        )
    }

    override suspend fun lockForSession(adaptiveExposure: Boolean) {
        val dev = device ?: return
        val centre = CGPointMake(0.5, 0.5)
        if (dev.lockForConfiguration(null)) {
            if (dev.focusPointOfInterestSupported) dev.focusPointOfInterest = centre
            if (dev.isFocusModeSupported(AVCaptureFocusModeAutoFocus)) dev.focusMode = AVCaptureFocusModeAutoFocus
            if (dev.exposurePointOfInterestSupported) dev.exposurePointOfInterest = centre
            if (dev.isExposureModeSupported(AVCaptureExposureModeContinuousAutoExposure)) dev.exposureMode = AVCaptureExposureModeContinuousAutoExposure
            if (dev.isWhiteBalanceModeSupported(AVCaptureWhiteBalanceModeContinuousAutoWhiteBalance)) {
                dev.whiteBalanceMode = AVCaptureWhiteBalanceModeContinuousAutoWhiteBalance
            }
            dev.unlockForConfiguration()
        }
        // Give the camera time to start adjusting, then wait (at most 3 s) until it has settled.
        delay(300)
        var waited = 300
        while (waited < 3000 && (dev.adjustingFocus || dev.adjustingExposure || dev.adjustingWhiteBalance)) {
            delay(50)
            waited += 50
        }
        var exposureNote = "exposure auto"
        if (dev.lockForConfiguration(null)) {
            if (dev.isFocusModeSupported(AVCaptureFocusModeLocked)) dev.focusMode = AVCaptureFocusModeLocked
            if (dev.isWhiteBalanceModeSupported(AVCaptureWhiteBalanceModeLocked)) dev.whiteBalanceMode = AVCaptureWhiteBalanceModeLocked
            if (!adaptiveExposure) exposureNote = lockExposure(dev)
            dev.unlockForConfiguration()
        }
        Platform.log("Camera", "metered for $waited ms; locked focus (lens position %.3f)/AWB; %s".fmt(dev.lensPosition.toDouble(), exposureNote))
    }

    /** Locks exposure where auto exposure settled, trading a time over [MAX_EXPOSURE_S] for ISO. Call inside lockForConfiguration. */
    private fun lockExposure(dev: AVCaptureDevice): String {
        val t = CMTimeGetSeconds(dev.exposureDuration)
        val iso = dev.ISO.toDouble()
        val fmt = dev.activeFormat
        val minT = CMTimeGetSeconds(fmt.minExposureDuration)
        if (t <= MAX_EXPOSURE_S || !dev.isExposureModeSupported(AVCaptureExposureModeCustom)) {
            if (dev.isExposureModeSupported(AVCaptureExposureModeLocked)) dev.exposureMode = AVCaptureExposureModeLocked
            return "exposure locked at %.2f ms ISO %.0f".fmt(t * 1e3, iso)
        }
        val maxIso = fmt.maxISO.toDouble()
        val wantIso = iso * t / MAX_EXPOSURE_S
        val newIso = wantIso.coerceIn(fmt.minISO.toDouble(), maxIso)
        // Out of ISO: keep the light by leaving the time longer than the cap.
        val newT = (t * iso / newIso).coerceIn(maxOf(minT, 1e-5), t)
        dev.setExposureModeCustomWithDuration(CMTimeMakeWithSeconds(newT, 1_000_000_000), newIso.toFloat(), null)
        return "auto exposure %.2f ms ISO %.0f, locked at %.2f ms ISO %.0f".fmt(t * 1e3, iso, newT * 1e3, newIso)
    }

    override suspend fun unlockForSession() {
        val dev = device ?: return
        if (dev.lockForConfiguration(null)) {
            if (dev.isFocusModeSupported(AVCaptureFocusModeContinuousAutoFocus)) dev.focusMode = AVCaptureFocusModeContinuousAutoFocus
            if (dev.isExposureModeSupported(AVCaptureExposureModeContinuousAutoExposure)) dev.exposureMode = AVCaptureExposureModeContinuousAutoExposure
            if (dev.isWhiteBalanceModeSupported(AVCaptureWhiteBalanceModeContinuousAutoWhiteBalance)) {
                dev.whiteBalanceMode = AVCaptureWhiteBalanceModeContinuousAutoWhiteBalance
            }
            dev.unlockForConfiguration()
        }
        Platform.log("Camera", "unlocked focus/AE/AWB")
    }

    override suspend fun capture(path: String): CapturedFrame = suspendCancellableCoroutine { cont ->
        val settings = AVCapturePhotoSettings.photoSettingsWithFormat(mapOf<Any?, Any?>(AVVideoCodecKey to AVVideoCodecTypeJPEG))
        settings.photoQualityPrioritization = AVCapturePhotoQualityPrioritizationSpeed
        settings.maxPhotoDimensions = output.maxPhotoDimensions
        val focal = liveFocalPx?.takeIf { it > 0 }
        val lensPos = device?.lensPosition?.toDouble()
        val aperture = device?.lensAperture?.toDouble()
        val d = object : NSObject(), AVCapturePhotoCaptureDelegateProtocol {
            override fun captureOutput(output: AVCapturePhotoOutput, didFinishProcessingPhoto: AVCapturePhoto, error: NSError?) {
                val photo = didFinishProcessingPhoto
                val t = (CMTimeGetSeconds(photo.timestamp) * 1e9).toLong()
                val result = if (error != null) {
                    CapturedFrame(t, error = error.localizedDescription)
                } else {
                    val data = photo.fileDataRepresentation()
                    if (data == null || !data.writeToFile(path, true)) {
                        CapturedFrame(t, error = "could not write $path")
                    } else {
                        val (w, h) = photo.resolvedSettings.photoDimensions.useContents { width.toInt() to height.toInt() }
                        if (minOf(w, h) != photoW || maxOf(w, h) != photoH) {
                            Platform.log("Camera", "photo is ${w}x$h, not the ${photoW}x$photoH the intrinsics are for")
                        }
                        @Suppress("UNCHECKED_CAST")
                        val exif = photo.metadata["{Exif}"] as? Map<Any?, Any?>
                        val exposure = (exif?.get("ExposureTime") as? Number)?.toDouble()
                        val iso = ((exif?.get("ISOSpeedRatings") as? List<*>)?.firstOrNull() as? Number)?.toDouble()
                        CapturedFrame(
                            t + ((exposure ?: 0.0) * 0.5e9).toLong(), exposure, iso,
                            focalPx = focal,
                            lens = "lens position %.3f, f/%.2f, focal %s, photo %dx%d".fmt(
                                lensPos ?: -1.0, aperture ?: 0.0, focal?.let { "%.1f px (intrinsic matrix)".fmt(it) } ?: "nominal", w, h,
                            ),
                        )
                    }
                }
                photoDelegate = null
                if (cont.isActive) cont.resume(result)
            }
        }
        photoDelegate = d
        output.capturePhotoWithSettings(settings, d)
    }

    override fun release() {
        video.setSampleBufferDelegate(null, null)
        dispatch_async(dispatch_get_global_queue(DISPATCH_QUEUE_PRIORITY_DEFAULT.toLong(), 0u)) { session.stopRunning() }
    }

    private companion object {
        const val LIVE = "intrinsic_matrix"
        /** The longest locked exposure, as Android's 60 fps preview allows. */
        const val MAX_EXPOSURE_S = 1.0 / 60
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun dimensions(w: Int, h: Int) = cValue<CMVideoDimensions> { width = w; height = h }

/** printf-style formatting of numbers, which Kotlin/Native's String lacks. */
private fun String.fmt(vararg args: Any?): String {
    val out = StringBuilder()
    var i = 0
    var arg = 0
    while (i < length) {
        val c = this[i]
        if (c != '%') { out.append(c); i++; continue }
        var j = i + 1
        if (j < length && this[j] == '%') { out.append('%'); i = j + 1; continue }
        var decimals = -1
        if (j < length && this[j] == '.') {
            j++
            val start = j
            while (j < length && this[j].isDigit()) j++
            decimals = substring(start, j).toInt()
        }
        val kind = this[j]
        val v = args.getOrNull(arg++)
        out.append(
            when (kind) {
                'f' -> fixed((v as Number).toDouble(), if (decimals < 0) 6 else decimals)
                'd' -> (v as Number).toLong().toString()
                else -> v.toString()
            },
        )
        i = j + 1
    }
    return out.toString()
}

private fun fixed(x: Double, decimals: Int): String {
    if (x.isNaN() || x.isInfinite()) return x.toString()
    var scale = 1.0
    repeat(decimals) { scale *= 10 }
    val r = round(abs(x) * scale).toLong()
    val whole = r / scale.toLong()
    val frac = (r % scale.toLong()).toString().padStart(decimals, '0')
    return (if (x < 0 && r != 0L) "-" else "") + whole + if (decimals > 0) ".$frac" else ""
}

/** Keeps the preview layer the size of its view. */
@OptIn(ExperimentalForeignApi::class)
private class PreviewView(private val preview: AVCaptureVideoPreviewLayer) : UIView(frame = CGRectMake(0.0, 0.0, 0.0, 0.0)) {
    init {
        layer.addSublayer(preview)
    }

    override fun layoutSubviews() {
        super.layoutSubviews()
        preview.frame = bounds
    }
}
