package com.saschah.opensphere.platform

import android.Manifest
import android.app.ActivityManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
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
        Log.i("OpenSphere/$tag", message)
    }
}

actual fun createOrientationSource(): OrientationSource = AndroidOrientationSource(appContext)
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

actual fun shareImage(path: String) {
    val uri = FileProvider.getUriForFile(appContext, "com.saschah.opensphere.files", File(path))
    val send = Intent(Intent.ACTION_SEND).apply {
        type = "image/jpeg"
        putExtra(Intent.EXTRA_STREAM, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    appContext.startActivity(Intent.createChooser(send, "Share photo sphere").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
}

actual suspend fun saveToGallery(path: String, displayName: String): String? = withContext(Dispatchers.IO) {
    try {
        val resolver = appContext.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            if (Build.VERSION.SDK_INT >= 29) {
                put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/OpenSphere")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
        }
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return@withContext "Could not create the gallery entry"
        // Copied byte for byte, so the GPano XMP Google Photos looks for survives.
        resolver.openOutputStream(uri)?.use { out -> File(path).inputStream().use { it.copyTo(out) } }
        if (Build.VERSION.SDK_INT >= 29) {
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
        }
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
