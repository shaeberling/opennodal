package com.saschah.opennodal.ui

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.ImageShader
import com.saschah.opennodal.platform.decodeImageFile
import com.saschah.opennodal.platform.rgbaToImageBitmap
import com.saschah.opennodal.session.SessionInfo
import com.saschah.opennodal.session.exists
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.math.PI
import kotlin.math.atan
import kotlin.math.atan2
import kotlin.math.floor
import kotlin.math.sqrt

/** A sphere's two faces in the gallery: the panorama, and the same as a little planet. */
class SphereThumb(val pano: ImageBitmap, val planet: ImageBitmap) {
    /** The panorama as a paint, for drawing it bent ([drawCurl]). */
    val shader by lazy { ImageShader(pano) }
}

/**
 * Gallery thumbnails, made once per stitched result and kept in memory: decoding a preview and
 * projecting a planet takes tens of milliseconds, too slow to redo while scrolling or morphing.
 */
object Thumbnails {
    private const val PANO_WIDTH = 1024
    private const val PLANET_SIZE = 384
    private const val MAX = 40
    private val cache = LinkedHashMap<String, SphereThumb>()
    private val lock = Mutex()

    /** What the cache knows the result by: a new stitch gets a new key. */
    fun keyOf(info: SessionInfo, version: Int): String {
        val src = if (info.previewPath.exists()) "p" else if (info.panoPath.exists()) "f" else "-"
        return "${info.id}:$src:$version"
    }

    fun peek(key: String): SphereThumb? = cache[key]

    suspend fun load(info: SessionInfo, version: Int): SphereThumb? {
        val key = keyOf(info, version)
        lock.withLock { cache[key]?.let { return it } }
        val made = withContext(Dispatchers.Default) {
            val path = listOf(info.previewPath, info.panoPath).firstOrNull { it.exists() } ?: return@withContext null
            val pano = decodeImageFile(path.toString(), PANO_WIDTH) ?: return@withContext null
            SphereThumb(pano, littlePlanet(pano, PLANET_SIZE))
        } ?: return null
        lock.withLock {
            cache.keys.filter { it.startsWith(info.id + ":") }.forEach { cache.remove(it) }
            cache[key] = made
            while (cache.size > MAX) cache.remove(cache.keys.first())
        }
        return made
    }

    fun forget(id: String) {
        cache.keys.filter { it.startsWith("$id:") }.forEach { cache.remove(it) }
    }
}

/**
 * The stereographic "little planet": looking straight down, the ground in the middle, the
 * horizon a ring at half the radius and the sky around it, out to 37° above the horizon at the
 * rim. Outside the disc is transparent (premultiplied or not, zero is zero).
 */
fun littlePlanet(equirect: ImageBitmap, size: Int): ImageBitmap {
    val w = equirect.width
    val h = equirect.height
    val src = IntArray(w * h)
    equirect.readPixels(src, 0, 0, w, h)
    val out = ByteArray(size * size * 4)
    val half = size / 2.0
    // r = c * tan(phi / 2), phi measured from the nadir: the horizon (phi = 90°) at r = c.
    val c = PLANET_HORIZON
    for (y in 0 until size) {
        for (x in 0 until size) {
            val dx = (x + 0.5 - half) / half
            val dy = (y + 0.5 - half) / half
            val r = sqrt(dx * dx + dy * dy)
            val o = (y * size + x) * 4
            if (r > 1.0) continue
            val phi = 2 * atan(r / c)
            val pitch = phi - PI / 2
            // Yaw 0 (the middle of the panorama) at the top, turning clockwise, as it is seen from
            // above: the other way round everything would be mirrored.
            val yaw = atan2(dx, -dy)
            val u = ((yaw + PI) / (2 * PI)) * w - 0.5
            val v = ((PI / 2 - pitch) / PI) * h - 0.5
            val argb = bilinear(src, w, h, u, v)
            out[o] = (argb shr 16 and 0xFF).toByte()
            out[o + 1] = (argb shr 8 and 0xFF).toByte()
            out[o + 2] = (argb and 0xFF).toByte()
            // Opaque inside: the gallery clips the disc with an antialiased circle.
            out[o + 3] = 0xFF.toByte()
        }
    }
    return rgbaToImageBitmap(out, size, size)
}

private fun bilinear(src: IntArray, w: Int, h: Int, u: Double, v: Double): Int {
    val vv = v.coerceIn(0.0, h - 1.0)
    val x0f = floor(u)
    val y0 = floor(vv).toInt().coerceIn(0, h - 1)
    val y1 = (y0 + 1).coerceAtMost(h - 1)
    val fx = u - x0f
    val fy = vv - y0
    val x0 = ((x0f.toInt() % w) + w) % w
    val x1 = (x0 + 1) % w
    val a = src[y0 * w + x0]
    val b = src[y0 * w + x1]
    val cc = src[y1 * w + x0]
    val d = src[y1 * w + x1]
    fun ch(p: Int, s: Int) = (p shr s) and 0xFF
    fun mix(s: Int): Int {
        val top = ch(a, s) * (1 - fx) + ch(b, s) * fx
        val bot = ch(cc, s) * (1 - fx) + ch(d, s) * fx
        return (top * (1 - fy) + bot * fy).toInt().coerceIn(0, 255)
    }
    return (0xFF shl 24) or (mix(16) shl 16) or (mix(8) shl 8) or mix(0)
}
