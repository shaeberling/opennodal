package com.saschah.opennodal.platform

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asComposeImageBitmap
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.useContents
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.toKString
import platform.posix.uname
import platform.posix.utsname
import kotlinx.coroutines.suspendCancellableCoroutine
import okio.Path
import okio.Path.Companion.toPath
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.ImageInfo
import platform.AVFoundation.AVAuthorizationStatusAuthorized
import platform.AVFoundation.AVCaptureDevice
import platform.AVFoundation.AVMediaTypeVideo
import platform.AVFoundation.authorizationStatusForMediaType
import platform.AVFoundation.requestAccessForMediaType
import platform.CoreGraphics.CGBitmapContextCreate
import platform.CoreGraphics.CGColorSpaceCreateDeviceRGB
import platform.CoreGraphics.CGColorSpaceRelease
import platform.CoreGraphics.CGContextRelease
import platform.CoreGraphics.CGContextScaleCTM
import platform.CoreGraphics.CGContextTranslateCTM
import platform.CoreGraphics.CGImageAlphaInfo
import platform.CoreGraphics.CGRectMake
import platform.Foundation.NSCachesDirectory
import platform.Foundation.NSDocumentDirectory
import platform.Foundation.writeToFile
import platform.Foundation.NSBundle
import platform.Foundation.NSFileManager
import platform.Foundation.NSLog
import platform.Foundation.NSProcessInfo
import platform.Foundation.NSSearchPathForDirectoriesInDomains
import platform.Foundation.NSURL
import platform.Foundation.NSUserDomainMask
import platform.Photos.PHAccessLevelAddOnly
import platform.Photos.PHAssetCreationRequest
import platform.Photos.PHAssetResourceTypePhoto
import platform.Photos.PHAuthorizationStatusAuthorized
import platform.Photos.PHAuthorizationStatusLimited
import platform.Photos.PHPhotoLibrary
import platform.QuartzCore.CACurrentMediaTime
import platform.UIKit.UIActivityViewController
import platform.UIKit.UIApplication
import platform.UIKit.UIDevice
import platform.UIKit.UIGraphicsPopContext
import platform.UIKit.UIGraphicsPushContext
import platform.UIKit.UIImage
import platform.UIKit.UIImageJPEGRepresentation
import platform.UIKit.UIGraphicsImageRenderer
import platform.UIKit.UIGraphicsImageRendererFormat
import platform.CoreGraphics.CGSizeMake
import platform.CoreMotion.CMMotionManager
import platform.UIKit.UIWindow
import platform.UIKit.UIWindowScene
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue
import kotlin.coroutines.resume

@OptIn(ExperimentalForeignApi::class)
actual object Platform {
    actual val name: String = "ios"
    actual val make: String = "Apple"
    /** The hardware identifier ("iPhone18,1"); the simulator reports the one it imitates. */
    actual val model: String = NSProcessInfo.processInfo.environment["SIMULATOR_MODEL_IDENTIFIER"]?.toString()
        ?: memScoped {
            val u = alloc<utsname>()
            uname(u.ptr)
            u.machine.toKString()
        }
    actual val isVirtualDevice: Boolean = NSProcessInfo.processInfo.environment["SIMULATOR_DEVICE_NAME"] != null

    actual fun appDataDir(): Path {
        val dirs = NSSearchPathForDirectoriesInDomains(NSDocumentDirectory, NSUserDomainMask, true)
        val docs = dirs.first().toString()
        NSFileManager.defaultManager.createDirectoryAtPath(docs, true, null, null)
        return docs.toPath()
    }

    actual fun cacheDir(): Path {
        val dirs = NSSearchPathForDirectoriesInDomains(NSCachesDirectory, NSUserDomainMask, true)
        val caches = dirs.first().toString()
        NSFileManager.defaultManager.createDirectoryAtPath(caches, true, null, null)
        return caches.toPath()
    }

    actual fun simScenePath(): String? = NSBundle.mainBundle.pathForResource("sim_scene_4k", "jpg")

    /** Host time: what CoreMotion and AVFoundation stamp their samples with. */
    actual fun nowNs(): Long = (CACurrentMediaTime() * 1e9).toLong()

    actual fun totalMemoryBytes(): Long = NSProcessInfo.processInfo.physicalMemory.toLong()

    actual fun log(tag: String, message: String) {
        // The message is the format itself, with '%' escaped. A Kotlin String
        // passed through NSLog's C varargs is not bridged to an NSString, and
        // NSLog("%@", s) dereferences garbage: it crashed the app (SIGSEGV in
        // objc_opt_respondsToSelector under _NSDescriptionWithStringProxyFunc).
        NSLog("OpenNodal/$tag: $message".replace("%", "%%"))
    }
}

actual fun createOrientationSource(): OrientationSource = IosOrientationSource()
actual fun createGravitySource(): GravitySource = IosGravitySource()
actual fun createCameraController(): CameraController = IosCameraController()

@OptIn(ExperimentalForeignApi::class)
actual fun decodeImageFile(path: String, maxDim: Int): ImageBitmap? {
    // UIImage applies the EXIF orientation when it draws, which is the point.
    val image = UIImage.imageWithContentsOfFile(path) ?: return null
    val (iw, ih) = image.size.useContents { width to height }
    if (iw <= 0 || ih <= 0) return null
    val s = minOf(1.0, maxDim / maxOf(iw, ih))
    val w = maxOf(1, (iw * s).toInt())
    val h = maxOf(1, (ih * s).toInt())
    val bytes = ByteArray(w * h * 4)
    val cs = CGColorSpaceCreateDeviceRGB()
    bytes.usePinned { pin ->
        val ctx = CGBitmapContextCreate(pin.addressOf(0), w.toULong(), h.toULong(), 8u, (w * 4).toULong(), cs,
            CGImageAlphaInfo.kCGImageAlphaPremultipliedLast.value)
        if (ctx != null) {
            // UIKit draws top-down; a bitmap context is bottom-up.
            CGContextTranslateCTM(ctx, 0.0, h.toDouble())
            CGContextScaleCTM(ctx, 1.0, -1.0)
            UIGraphicsPushContext(ctx)
            image.drawInRect(CGRectMake(0.0, 0.0, w.toDouble(), h.toDouble()))
            UIGraphicsPopContext()
            CGContextRelease(ctx)
        }
    }
    CGColorSpaceRelease(cs)
    return skiaBitmap(bytes, w, h, ColorAlphaType.PREMUL)
}

private fun skiaBitmap(bytes: ByteArray, w: Int, h: Int, alpha: ColorAlphaType): ImageBitmap {
    val bmp = Bitmap()
    bmp.allocPixels(ImageInfo(w, h, ColorType.RGBA_8888, alpha))
    bmp.installPixels(bytes)
    // Compose draws a Skia bitmap by wrapping it in an Image on every draw call. A mutable
    // bitmap is copied each time and uploaded to the GPU again (the viewer's 6 x 64 cells
    // made that hundreds of 4 MB copies a frame: a frame rate of a few fps, then a memory
    // kill). An immutable one is shared and its texture cached. Nothing writes these again.
    bmp.setImmutable()
    return bmp.asComposeImageBitmap()
}

actual fun rgbaToImageBitmap(rgba: ByteArray, width: Int, height: Int): ImageBitmap =
    skiaBitmap(rgba, width, height, ColorAlphaType.UNPREMUL)

private fun topViewController() = UIApplication.sharedApplication.connectedScenes
    .mapNotNull { it as? UIWindowScene }
    .flatMap { scene -> scene.windows.mapNotNull { it as? UIWindow } }
    .firstOrNull { it.isKeyWindow() }?.rootViewController

actual fun shareImage(path: String) = shareFile(path, "image/jpeg", "Share photo sphere")

actual fun shareFile(path: String, mimeType: String, title: String) {
    val url = NSURL.fileURLWithPath(path)
    val vc = UIActivityViewController(activityItems = listOf(url), applicationActivities = null)
    topViewController()?.presentViewController(vc, animated = true, completion = null)
}

@OptIn(ExperimentalForeignApi::class)
actual fun downscaleJpeg(src: String, dst: String, maxDim: Int, quality: Int): Boolean {
    // UIImage's size and drawing both apply the EXIF orientation: the output is upright.
    val image = UIImage.imageWithContentsOfFile(src) ?: return false
    val (iw, ih) = image.size.useContents { width to height }
    if (iw <= 0 || ih <= 0) return false
    val s = minOf(1.0, maxDim / maxOf(iw, ih))
    val w = maxOf(1.0, kotlin.math.round(iw * s))
    val h = maxOf(1.0, kotlin.math.round(ih * s))
    val format = UIGraphicsImageRendererFormat.preferredFormat().apply {
        scale = 1.0
        opaque = true
    }
    val small = UIGraphicsImageRenderer(CGSizeMake(w, h), format).imageWithActions { _ ->
        image.drawInRect(CGRectMake(0.0, 0.0, w, h))
    }
    val data = UIImageJPEGRepresentation(small, quality / 100.0) ?: return false
    return data.writeToFile(dst, atomically = true)
}

actual fun platformDiagnostics(): Map<String, String> {
    val d = UIDevice.currentDevice
    val m = CMMotionManager()
    val frames = CMMotionManager.availableAttitudeReferenceFrames()
    return mapOf(
        "device.txt" to buildString {
            appendLine("model=${Platform.model} kind=${d.model} system=${d.systemName} ${d.systemVersion}")
            appendLine("memory=${Platform.totalMemoryBytes()} simulator=${Platform.isVirtualDevice}")
            appendLine("deviceMotion=${m.deviceMotionAvailable} gyro=${m.gyroAvailable} accelerometer=${m.accelerometerAvailable} magnetometer=${m.magnetometerAvailable}")
            appendLine("attitudeReferenceFrames=0x${frames.toString(16)}")
        },
    )
}

actual val hasPanoramaViewer: Boolean = false

actual suspend fun openInPanoramaViewer(path: String, displayName: String): String = "No photo-sphere viewer on this platform"

actual suspend fun saveToGallery(path: String, displayName: String): String? {
    val ok = suspendCancellableCoroutine<Boolean> { cont ->
        PHPhotoLibrary.requestAuthorizationForAccessLevel(PHAccessLevelAddOnly) { status ->
            cont.resume(status == PHAuthorizationStatusAuthorized || status == PHAuthorizationStatusLimited)
        }
    }
    if (!ok) return "No permission to add to the photo library"
    return suspendCancellableCoroutine { cont ->
        PHPhotoLibrary.sharedPhotoLibrary().performChanges({
            // The file itself, so its GPano XMP reaches the library unchanged.
            PHAssetCreationRequest.creationRequestForAsset()
                .addResourceWithType(PHAssetResourceTypePhoto, NSURL.fileURLWithPath(path), null)
        }) { success, error ->
            cont.resume(if (success) null else "Saving failed: ${error?.localizedDescription}")
        }
    }
}

actual fun beginBackgroundWork(title: String): BackgroundWork {
    val app = UIApplication.sharedApplication
    var id = 0uL
    id = app.beginBackgroundTaskWithName(title) {
        app.endBackgroundTask(id)
    }
    return object : BackgroundWork {
        override fun update(text: String, fraction: Double) {}
        override fun end() {
            app.endBackgroundTask(id)
        }
    }
}

@Composable
actual fun rememberCameraPermission(): PermissionState {
    var granted by remember {
        mutableStateOf(AVCaptureDevice.authorizationStatusForMediaType(AVMediaTypeVideo) == AVAuthorizationStatusAuthorized)
    }
    return remember(granted) {
        object : PermissionState {
            override val granted = granted
            override fun request() {
                AVCaptureDevice.requestAccessForMediaType(AVMediaTypeVideo) { ok ->
                    dispatch_async(dispatch_get_main_queue()) { granted = ok }
                }
            }
        }
    }
}

/** iOS picks them from the light or dark theme itself. */
@Composable
actual fun StatusBarIcons(light: Boolean) {}
