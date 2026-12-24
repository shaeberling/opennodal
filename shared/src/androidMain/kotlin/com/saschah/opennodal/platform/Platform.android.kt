package com.saschah.opennodal.platform

import android.Manifest
import android.app.ActivityManager
import android.content.ClipData
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.hardware.Sensor
import android.hardware.SensorManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Build
import android.os.Environment
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.exifinterface.media.ExifInterface
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okio.Path
import okio.Path.Companion.toOkioPath
import java.io.File
import java.nio.ByteBuffer

actual object Platform {
    actual val name: String = "android"
    actual val make: String = Build.MANUFACTURER ?: "unknown"
    actual val model: String = Build.MODEL ?: "unknown"
    actual val isVirtualDevice: Boolean =
        Build.FINGERPRINT.startsWith("generic") || Build.FINGERPRINT.contains("emulator") ||
            Build.HARDWARE.contains("ranchu") || Build.HARDWARE.contains("goldfish") ||
            Build.PRODUCT.contains("sdk")

    actual fun appDataDir(): Path = appContext.filesDir.toOkioPath()

    actual fun cacheDir(): Path = appContext.cacheDir.toOkioPath()

    actual fun simScenePath(): String? {
        // os_sim_open wants a path, and assets are not files: copy it out once.
        val out = File(appContext.filesDir, "sim_scene_4k.jpg")
        if (out.exists() && out.length() > 0) return out.absolutePath
        return try {
            appContext.assets.open("sim_scene_4k.jpg").use { input ->
                out.outputStream().use { input.copyTo(it) }
            }
            out.absolutePath
        } catch (e: Exception) {
            null
        }
    }

    actual fun nowNs(): Long = SystemClock.elapsedRealtimeNanos()

    actual fun totalMemoryBytes(): Long {
        val am = appContext.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        return info.totalMem
    }

    actual fun log(tag: String, message: String) {
        Log.i("OpenNodal/$tag", message)
    }
}

actual fun createOrientationSource(): OrientationSource = AndroidOrientationSource(appContext)
actual fun createGravitySource(): GravitySource = AndroidGravitySource(appContext)
actual fun createCameraController(): CameraController = AndroidCameraController(appContext)

actual fun decodeImageFile(path: String, maxDim: Int): ImageBitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(path, bounds)
    if (bounds.outWidth <= 0) return null
    var sample = 1
    while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxDim) sample *= 2
    val bmp = BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
    val rotation = try {
        ExifInterface(path).rotationDegrees
    } catch (e: Exception) {
        0
    }
    val upright = if (rotation != 0) {
        Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, Matrix().apply { postRotate(rotation.toFloat()) }, true)
    } else bmp
    return upright.asImageBitmap()
}

actual fun rgbaToImageBitmap(rgba: ByteArray, width: Int, height: Int): ImageBitmap {
    // ARGB_8888 is stored R, G, B, A in memory, which is what the core writes.
    val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    bmp.copyPixelsFromBuffer(ByteBuffer.wrap(rgba, 0, width * height * 4))
    return bmp.asImageBitmap()
}

actual fun shareImage(path: String) = shareFile(path, "image/jpeg", "Share photo sphere")

actual fun shareFile(path: String, mimeType: String, title: String) {
    val file = File(path)
    val uri = FileProvider.getUriForFile(appContext, appContext.packageName + ".files", file)
    val send = Intent(Intent.ACTION_SEND).apply {
        type = mimeType
        putExtra(Intent.EXTRA_STREAM, uri)
        putExtra(Intent.EXTRA_SUBJECT, file.name)
        // The chooser passes the read grant on only for URIs in the ClipData.
        clipData = ClipData.newRawUri(file.name, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    appContext.startActivity(Intent.createChooser(send, title).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
}

actual val hasPanoramaViewer: Boolean = true

/**
 * Google Play services' Photo Sphere viewer first. It only opens through the
 * intent its panorama API builds, after reading the image's GPano metadata
 * (no viewer intent means it does not take the file for a photo sphere), and
 * the API grants it read access to our content URI. Play services 25.26 no
 * longer implements that API (API_UNAVAILABLE: "No bound-service is
 * registered for action ...panorama.service.START").
 *
 * Then Google Photos, from the photo library: it shows a library item with
 * GPano metadata as a photo sphere (the 360 badge opens its sphere viewer),
 * while the same file from our FileProvider opens flat. So the panorama is
 * saved to the library first (or the entry saved earlier is reused).
 */
actual suspend fun openInPanoramaViewer(path: String, displayName: String): String = withContext(Dispatchers.IO) {
    val ctx = appContext
    val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".files", File(path))
    val viewer: Intent? = try {
        val client = com.google.android.gms.common.api.GoogleApiClient.Builder(ctx)
            .addApi(com.google.android.gms.panorama.Panorama.API).build()
        try {
            val conn = client.blockingConnect(5, java.util.concurrent.TimeUnit.SECONDS)
            if (!conn.isSuccess) {
                Platform.log("Viewer", "panorama API not available: $conn")
                null
            } else {
                val r = com.google.android.gms.panorama.Panorama.PanoramaApi
                    .loadPanoramaInfoAndGrantAccess(client, uri).await(5, java.util.concurrent.TimeUnit.SECONDS)
                Platform.log("Viewer", "panorama API: ${r.status}; viewer intent ${r.viewerIntent}")
                if (r.status.isSuccess) r.viewerIntent else null
            }
        } finally {
            client.disconnect()
        }
    } catch (e: Exception) {
        Platform.log("Viewer", "panorama API failed: $e")
        null
    }
    withContext(Dispatchers.Main) {
        if (viewer != null) {
            try {
                ctx.startActivity(Intent(viewer).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                return@withContext "Opened in the Photo Sphere viewer"
            } catch (e: Exception) {
                Platform.log("Viewer", "panorama viewer did not start: $e")
            }
        }
        val entry = try {
            withContext(Dispatchers.IO) { galleryEntry(path, displayName) }
        } catch (e: Exception) {
            Platform.log("Viewer", "gallery entry failed: $e")
            null
        }
        if (entry != null) {
            try {
                ctx.startActivity(
                    Intent(Intent.ACTION_VIEW).setDataAndType(entry, "image/jpeg")
                        .setPackage("com.google.android.apps.photos").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
                return@withContext "Saved to the photo library and opened in Google Photos: tap the 360° badge"
            } catch (e: Exception) {
                Platform.log("Viewer", "Google Photos did not start: $e")
            }
        }
        val view = Intent(Intent.ACTION_VIEW).setDataAndType(entry ?: uri, "image/jpeg")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        view.clipData = ClipData.newRawUri("panorama", entry ?: uri)
        try {
            ctx.startActivity(Intent.createChooser(view, "View panorama").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            "Choose a viewer"
        } catch (e: Exception) {
            "No app can show it: $e"
        }
    }
}

actual fun downscaleJpeg(src: String, dst: String, maxDim: Int, quality: Int): Boolean = try {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(src, bounds)
    val w = bounds.outWidth
    val h = bounds.outHeight
    if (w <= 0 || h <= 0) {
        false
    } else {
        var sample = 1
        while (maxOf(w, h) / (sample * 2) >= maxDim) sample *= 2
        val bmp = BitmapFactory.decodeFile(src, BitmapFactory.Options().apply { inSampleSize = sample })
        if (bmp == null) {
            false
        } else {
            val exif = ExifInterface(src)
            val s = minOf(1.0, maxDim.toDouble() / maxOf(w, h))
            val m = Matrix().apply {
                postScale((w * s / bmp.width).toFloat(), (h * s / bmp.height).toFloat())
                // Upright, like the core sees the frame (OpenCV applies EXIF orientation):
                // rotate, then mirror, as ExifInterface reports them.
                if (exif.rotationDegrees != 0) postRotate(exif.rotationDegrees.toFloat())
                if (exif.isFlipped) postScale(-1f, 1f)
            }
            val out = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
            val ok = File(dst).outputStream().use { out.compress(Bitmap.CompressFormat.JPEG, quality, it) }
            if (out !== bmp) out.recycle()
            bmp.recycle()
            ok
        }
    }
} catch (e: Exception) {
    Platform.log("Export", "downscale $src failed: $e")
    false
}

actual fun platformDiagnostics(): Map<String, String> = linkedMapOf(
    "device.txt" to deviceReport(),
    "logcat.txt" to ownLogcat(),
)

private fun deviceReport(): String = buildString {
    appendLine("manufacturer=${Build.MANUFACTURER} brand=${Build.BRAND} model=${Build.MODEL} device=${Build.DEVICE}")
    appendLine("product=${Build.PRODUCT} hardware=${Build.HARDWARE} soc=${if (Build.VERSION.SDK_INT >= 31) Build.SOC_MODEL else "?"}")
    appendLine("android=${Build.VERSION.RELEASE} sdk=${Build.VERSION.SDK_INT} patch=${Build.VERSION.SECURITY_PATCH}")
    appendLine("fingerprint=${Build.FINGERPRINT}")
    appendLine("memory=${Platform.totalMemoryBytes()}")
    appendLine()
    appendLine("# Motion sensors (the defaults the app uses are marked *)")
    val sm = appContext.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    val defaults = listOf(
        Sensor.TYPE_GAME_ROTATION_VECTOR, Sensor.TYPE_ROTATION_VECTOR, Sensor.TYPE_GYROSCOPE,
        Sensor.TYPE_GYROSCOPE_UNCALIBRATED, Sensor.TYPE_ACCELEROMETER, Sensor.TYPE_MAGNETIC_FIELD,
    ).mapNotNull { sm.getDefaultSensor(it) }.toSet()
    for (x in sm.getSensorList(Sensor.TYPE_ALL)) {
        append(if (x in defaults) "* " else "  ")
        appendLine(
            "${x.stringType} \"${x.name}\" vendor=${x.vendor} v${x.version} resolution=${x.resolution} " +
                "range=${x.maximumRange} power=${x.power}mA delay=${x.minDelay}..${x.maxDelay}us " +
                "fifo=${x.fifoReservedEventCount}/${x.fifoMaxEventCount} wake=${x.isWakeUpSensor}",
        )
    }
    appendLine()
    appendLine("# Cameras")
    try {
        val cm = appContext.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        for (id in cm.cameraIdList) {
            val c = cm.getCameraCharacteristics(id)
            fun <T> v(key: CameraCharacteristics.Key<T>): String = when (val x = c.get(key)) {
                null -> "-"
                is FloatArray -> x.joinToString(",")
                is IntArray -> x.joinToString(",")
                else -> x.toString()
            }
            appendLine("camera $id facing=${v(CameraCharacteristics.LENS_FACING)} " +
                "focal=${v(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)}mm " +
                "sensor=${v(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)}mm " +
                "pixels=${v(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)} " +
                "active=${v(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)} " +
                "orientation=${v(CameraCharacteristics.SENSOR_ORIENTATION)} " +
                "intrinsics=${v(CameraCharacteristics.LENS_INTRINSIC_CALIBRATION)} " +
                "distortion=${if (Build.VERSION.SDK_INT >= 28) v(CameraCharacteristics.LENS_DISTORTION) else "-"} " +
                "timestamp=${v(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE)} " +
                "hw=${v(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)}")
        }
    } catch (e: Exception) {
        appendLine("unavailable: $e")
    }
}

/** This process's own lines from logcat (an app may read its own without READ_LOGS). */
private fun ownLogcat(): String = try {
    val p = ProcessBuilder("logcat", "-d", "-b", "main,crash", "-v", "threadtime", "--pid=${android.os.Process.myPid()}")
        .redirectErrorStream(true).start()
    val text = p.inputStream.bufferedReader().use { it.readText() }
    p.waitFor()
    if (text.length > 4_000_000) text.takeLast(4_000_000) else text
} catch (e: Exception) {
    "logcat unavailable: $e\n"
}

private const val GALLERY_DIR = "Pictures/OpenNodal"

/**
 * The panorama's photo-library entry: the one already saved under
 * [displayName] (rewritten if the file has changed since, e.g. a re-stitch),
 * or a new one. Copied byte for byte, so the GPano XMP survives.
 */
private fun galleryEntry(path: String, displayName: String): android.net.Uri {
    val resolver = appContext.contentResolver
    val file = File(path)
    val images = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
    if (Build.VERSION.SDK_INT >= 29) {
        resolver.query(
            images, arrayOf(MediaStore.Images.Media._ID, MediaStore.Images.Media.SIZE),
            "${MediaStore.Images.Media.DISPLAY_NAME}=? AND ${MediaStore.Images.Media.RELATIVE_PATH}=?",
            arrayOf(displayName, "$GALLERY_DIR/"), null,
        )?.use { c ->
            if (c.moveToFirst()) {
                val uri = android.content.ContentUris.withAppendedId(images, c.getLong(0))
                if (c.getLong(1) != file.length()) {
                    resolver.openOutputStream(uri, "wt")?.use { out -> file.inputStream().use { it.copyTo(out) } }
                }
                return uri
            }
        }
    }
    val values = ContentValues().apply {
        put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
        put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
        if (Build.VERSION.SDK_INT >= 29) {
            put(MediaStore.Images.Media.RELATIVE_PATH, GALLERY_DIR)
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
    }
    val uri = resolver.insert(images, values) ?: throw java.io.IOException("could not create the gallery entry")
    resolver.openOutputStream(uri)?.use { out -> file.inputStream().use { it.copyTo(out) } }
    if (Build.VERSION.SDK_INT >= 29) {
        values.clear()
        values.put(MediaStore.Images.Media.IS_PENDING, 0)
        resolver.update(uri, values, null, null)
    }
    return uri
}

actual suspend fun saveToGallery(path: String, displayName: String): String? = withContext(Dispatchers.IO) {
    try {
        galleryEntry(path, displayName)
        null
    } catch (e: Exception) {
        "Saving failed: ${e.message}"
    }
}

actual fun beginBackgroundWork(title: String): BackgroundWork = StitchService.begin(appContext, title)

@Composable
actual fun rememberCameraPermission(): PermissionState {
    var granted by remember {
        mutableStateOf(ContextCompat.checkSelfPermission(appContext, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
    }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted = it }
    return remember(granted) {
        object : PermissionState {
            override val granted = granted
            override fun request() = launcher.launch(Manifest.permission.CAMERA)
        }
    }
}

@Composable
actual fun StatusBarIcons(light: Boolean) {
    val view = androidx.compose.ui.platform.LocalView.current
    androidx.compose.runtime.SideEffect {
        val window = (view.context as? android.app.Activity)?.window ?: return@SideEffect
        androidx.core.view.WindowCompat.getInsetsController(window, view).isAppearanceLightStatusBars = !light
    }
}
