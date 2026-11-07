package com.saschah.opensphere.platform

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.UIKitView
import com.saschah.opensphere.math.Intrinsics
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.useContents
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import platform.AVFoundation.AVCaptureDevice
import platform.AVFoundation.AVCaptureDeviceInput
import platform.AVFoundation.AVCaptureDevicePositionBack
import platform.AVFoundation.AVCaptureDeviceTypeBuiltInWideAngleCamera
import platform.AVFoundation.AVCaptureExposureModeContinuousAutoExposure
import platform.AVFoundation.AVCaptureExposureModeLocked
import platform.AVFoundation.AVCaptureFocusModeAutoFocus
import platform.AVFoundation.AVCaptureFocusModeContinuousAutoFocus
import platform.AVFoundation.AVCaptureFocusModeLocked
import platform.AVFoundation.AVCapturePhoto
import platform.AVFoundation.AVCapturePhotoCaptureDelegateProtocol
import platform.AVFoundation.AVCapturePhotoOutput
import platform.AVFoundation.AVCapturePhotoSettings
import platform.AVFoundation.AVCaptureSession
import platform.AVFoundation.AVCaptureSessionPresetPhoto
import platform.AVFoundation.AVCaptureVideoOrientationPortrait
import platform.AVFoundation.AVCaptureVideoPreviewLayer
import platform.AVFoundation.AVCaptureWhiteBalanceModeContinuousAutoWhiteBalance
import platform.AVFoundation.AVCaptureWhiteBalanceModeLocked
import platform.AVFoundation.AVLayerVideoGravityResizeAspect
import platform.AVFoundation.AVMediaTypeVideo
import platform.AVFoundation.AVVideoCodecKey
import platform.AVFoundation.AVVideoCodecTypeJPEG
import platform.AVFoundation.fileDataRepresentation
import platform.AVFoundation.defaultDeviceWithDeviceType
import platform.AVFoundation.focusMode
import platform.AVFoundation.isFocusModeSupported
import platform.AVFoundation.exposureMode
import platform.AVFoundation.isExposureModeSupported
import platform.AVFoundation.whiteBalanceMode
import platform.AVFoundation.isWhiteBalanceModeSupported
import platform.Foundation.writeToFile
import platform.CoreGraphics.CGRectMake
import platform.CoreMedia.CMTimeGetSeconds
import platform.CoreMedia.CMVideoFormatDescriptionGetDimensions
import platform.Foundation.NSError
import platform.UIKit.UIView
import platform.darwin.NSObject
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_global_queue
import platform.darwin.DISPATCH_QUEUE_PRIORITY_DEFAULT
import kotlin.coroutines.resume
import kotlin.math.tan

/**
 * The back wide camera through AVFoundation: an AVCapturePhotoOutput, with
 * focus, white balance and (unless adaptive) exposure locked for the session.
 * Photo timestamps are host time, the clock CoreMotion uses.
 *
 * Not exercised by the simulator, which has no camera; see AGENTS.md.
 */
@OptIn(ExperimentalForeignApi::class)
class IosCameraController : CameraController {
    override val isSimulated = false
    private val specState = MutableStateFlow<CameraSpec?>(null)
    override val spec: StateFlow<CameraSpec?> = specState

    private val session = AVCaptureSession()
    private val output = AVCapturePhotoOutput()
    private val device: AVCaptureDevice? =
        AVCaptureDevice.defaultDeviceWithDeviceType(AVCaptureDeviceTypeBuiltInWideAngleCamera, AVMediaTypeVideo, AVCaptureDevicePositionBack)
    private var delegate: NSObject? = null
    private var configured = false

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
        session.commitConfiguration()

        val fov = dev.activeFormat.videoFieldOfView.toDouble()
        val dims = CMVideoFormatDescriptionGetDimensions(dev.activeFormat.formatDescription)
        val (dw, dh) = dims.useContents { width.toInt() to height.toInt() }
        val w = minOf(dw, dh)
        val h = maxOf(dw, dh)
        // videoFieldOfView is across the sensor's long side.
        val f = h / 2.0 / tan(fov * kotlin.math.PI / 360.0)
        specState.value = CameraSpec(
            Intrinsics(w, h, f, w / 2.0 - 0.5, h / 2.0 - 0.5),
            intrinsicsSource = "video_field_of_view", timestampSource = "host",
        )
        Platform.log("Camera", "format ${w}x$h fov=$fov f=$f")
        dispatch_async(dispatch_get_global_queue(DISPATCH_QUEUE_PRIORITY_DEFAULT.toLong(), 0u)) { session.startRunning() }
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
        if (dev.lockForConfiguration(null)) {
            if (dev.isFocusModeSupported(AVCaptureFocusModeAutoFocus)) dev.focusMode = AVCaptureFocusModeAutoFocus
            if (dev.isExposureModeSupported(AVCaptureExposureModeContinuousAutoExposure)) dev.exposureMode = AVCaptureExposureModeContinuousAutoExposure
            dev.unlockForConfiguration()
        }
        delay(700)
        if (dev.lockForConfiguration(null)) {
            if (dev.isFocusModeSupported(AVCaptureFocusModeLocked)) dev.focusMode = AVCaptureFocusModeLocked
            if (dev.isWhiteBalanceModeSupported(AVCaptureWhiteBalanceModeLocked)) dev.whiteBalanceMode = AVCaptureWhiteBalanceModeLocked
            if (!adaptiveExposure && dev.isExposureModeSupported(AVCaptureExposureModeLocked)) dev.exposureMode = AVCaptureExposureModeLocked
            dev.unlockForConfiguration()
        }
        Platform.log("Camera", "locked")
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
        Platform.log("Camera", "unlocked")
    }

    override suspend fun capture(path: String): CapturedFrame = suspendCancellableCoroutine { cont ->
        val settings = AVCapturePhotoSettings.photoSettingsWithFormat(mapOf<Any?, Any?>(AVVideoCodecKey to AVVideoCodecTypeJPEG))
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
                        @Suppress("UNCHECKED_CAST")
                        val exif = photo.metadata["{Exif}"] as? Map<Any?, Any?>
                        val exposure = (exif?.get("ExposureTime") as? Number)?.toDouble()
                        val iso = ((exif?.get("ISOSpeedRatings") as? List<*>)?.firstOrNull() as? Number)?.toDouble()
                        CapturedFrame(t + ((exposure ?: 0.0) * 0.5e9).toLong(), exposure, iso)
                    }
                }
                delegate = null
                if (cont.isActive) cont.resume(result)
            }
        }
        delegate = d
        output.capturePhotoWithSettings(settings, d)
    }

    override fun release() {
        dispatch_async(dispatch_get_global_queue(DISPATCH_QUEUE_PRIORITY_DEFAULT.toLong(), 0u)) { session.stopRunning() }
    }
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
