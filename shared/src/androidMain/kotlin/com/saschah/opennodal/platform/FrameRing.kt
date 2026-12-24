package com.saschah.opennodal.platform

import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import java.io.ByteArrayOutputStream

/**
 * The last few full-size frames of the live stream, so a photo can be of the moment the shutter
 * fired. Asking the camera for one takes 100 to 300 ms, and by then a phone in a hand has moved on.
 *
 * It holds the camera's own buffers: with more than [KEEP] of its [DEPTH] taken the stream stalls.
 */
class FrameRing : ImageAnalysis.Analyzer {
    /** A frame out of the ring, its pixels copied: NV21, as the sensor lies. [tsNs]: when its first row started to expose. */
    class Still(val tsNs: Long, val width: Int, val height: Int, val rotation: Int, private val nv21: ByteArray) {
        fun jpeg(quality: Int): ByteArray = ByteArrayOutputStream(nv21.size / 4).also {
            YuvImage(nv21, ImageFormat.NV21, width, height, null).compressToJpeg(Rect(0, 0, width, height), quality, it)
        }.toByteArray()
    }

    private val frames = ArrayDeque<ImageProxy>()
    private var closed = false

    override fun analyze(image: ImageProxy) = synchronized(this) {
        if (closed) {
            image.close()
            return
        }
        frames.addLast(image)
        while (frames.size > KEEP) frames.removeFirst().close()
        (this as Object).notifyAll()
    }

    /**
     * Waits (at most [waitMs]) for the first frame from [untilNs] on, then copies out the frame since
     * [fromNs] with the lowest [cost] of its timestamp; null when there is none. Blocking.
     */
    fun take(fromNs: Long, untilNs: Long, waitMs: Long, cost: (Long) -> Double): Still? = synchronized(this) {
        val deadline = System.nanoTime() + waitMs * 1_000_000
        while (!closed && (frames.lastOrNull()?.imageInfo?.timestamp ?: 0L) < untilNs) {
            val left = (deadline - System.nanoTime()) / 1_000_000
            if (left <= 0) break
            (this as Object).wait(left)
        }
        frames.filter { it.imageInfo.timestamp >= fromNs }.minByOrNull { cost(it.imageInfo.timestamp) }?.let(::copy)
    }

    /** Before the camera is unbound: gives every buffer back. */
    fun close() = synchronized(this) {
        closed = true
        frames.forEach { it.close() }
        frames.clear()
    }

    private fun copy(image: ImageProxy): Still {
        val w = image.width
        val h = image.height
        val out = ByteArray(w * h * 3 / 2)
        val y = image.planes[0]
        val yb = y.buffer.duplicate()
        for (r in 0 until h) {
            yb.position(r * y.rowStride)
            yb.get(out, r * w, w)
        }
        val (u, v) = image.planes[1] to image.planes[2]
        val ub = u.buffer.duplicate()
        val vb = v.buffer.duplicate()
        val row = ByteArray(v.rowStride)
        val rowU = ByteArray(u.rowStride)
        var o = w * h
        for (r in 0 until h / 2) {
            vb.position(r * v.rowStride)
            vb.get(row, 0, minOf(v.rowStride, vb.remaining()))
            ub.position(r * u.rowStride)
            ub.get(rowU, 0, minOf(u.rowStride, ub.remaining()))
            for (c in 0 until w / 2) {
                out[o++] = row[c * v.pixelStride]
                out[o++] = rowU[c * u.pixelStride]
            }
        }
        return Still(image.imageInfo.timestamp, w, h, image.imageInfo.rotationDegrees, out)
    }

    companion object {
        const val KEEP = 6
        const val DEPTH = 9
    }
}
