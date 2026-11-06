package com.saschah.opensphere.ui

import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Matrix
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import com.saschah.opensphere.math.Intrinsics
import com.saschah.opensphere.math.Mat3
import com.saschah.opensphere.math.Vec3

/*
 * Drawing images through a homography. Compose's 4x4 Matrix carries the
 * perspective row, and both Android's Canvas and Skia honour it, so a captured
 * frame can be painted onto the viewfinder (or a cube face onto the viewer)
 * exactly, with no GL.
 *
 * Coordinates are continuous: pixel i of an image spans [i, i + 1].
 */

/**
 * A 3x3 homography (row-major) as a Compose matrix acting on (x, y).
 *
 * Scaled by a positive number only: the renderer clips where w < 0, and the
 * callers build H so that w is the camera-space depth, positive for whatever is
 * drawn. Dividing by h22 (which can be negative, e.g. for the up cube face)
 * would flip that and the whole face would vanish.
 */
fun homographyMatrix(h: Mat3): Matrix {
    val n = kotlin.math.sqrt(h[2, 0] * h[2, 0] + h[2, 1] * h[2, 1] + h[2, 2] * h[2, 2]).let { if (it < 1e-12) 1.0 else it }
    val m = Matrix()
    val v = m.values
    v.fill(0f)
    v[Matrix.ScaleX] = (h[0, 0] / n).toFloat()
    v[Matrix.SkewY] = (h[1, 0] / n).toFloat()
    v[Matrix.Perspective0] = (h[2, 0] / n).toFloat()
    v[Matrix.SkewX] = (h[0, 1] / n).toFloat()
    v[Matrix.ScaleY] = (h[1, 1] / n).toFloat()
    v[Matrix.Perspective1] = (h[2, 1] / n).toFloat()
    v[Matrix.TranslateX] = (h[0, 2] / n).toFloat()
    v[Matrix.TranslateY] = (h[1, 2] / n).toFloat()
    v[Matrix.ScaleZ] = 1f
    v[Matrix.Perspective2] = (h[2, 2] / n).toFloat()
    return m
}

/** Draws [src] (a sub-rectangle of [image], in its pixels) through [h], which maps image pixels to the canvas. */
fun DrawScope.drawImageHomography(
    image: ImageBitmap,
    h: Mat3,
    srcOffset: IntOffset = IntOffset.Zero,
    srcSize: IntSize = IntSize(image.width, image.height),
    alpha: Float = 1f,
) {
    drawIntoCanvas { canvas ->
        canvas.save()
        canvas.concat(homographyMatrix(h))
        val paint = Paint().apply {
            this.alpha = alpha
            filterQuality = FilterQuality.Low
            isAntiAlias = false
        }
        canvas.drawImageRect(image, srcOffset, srcSize, srcOffset, srcSize, paint)
        canvas.restore()
    }
}

/** [view] = A * (camera pixel, centre convention) with the fit-centre mapping of the viewfinder. */
fun viewFromCameraPixels(scale: Float, offsetX: Float, offsetY: Float): Mat3 = Mat3(
    doubleArrayOf(
        scale.toDouble(), 0.0, offsetX + 0.5 * scale,
        0.0, scale.toDouble(), offsetY + 0.5 * scale,
        0.0, 0.0, 1.0,
    )
)

fun kMatrix(k: Intrinsics) = Mat3(doubleArrayOf(k.focalPx, 0.0, k.cx, 0.0, k.focalPx, k.cy, 0.0, 0.0, 1.0))

fun kInverse(k: Intrinsics) = Mat3(
    doubleArrayOf(1 / k.focalPx, 0.0, -k.cx / k.focalPx, 0.0, 1 / k.focalPx, -k.cy / k.focalPx, 0.0, 0.0, 1.0)
)

/** Maps continuous thumbnail coordinates to centre-convention pixels of the full frame. */
fun thumbToFrame(thumbW: Int, thumbH: Int, frameW: Int, frameH: Int): Mat3 {
    val sx = frameW.toDouble() / thumbW
    val sy = frameH.toDouble() / thumbH
    return Mat3(doubleArrayOf(sx, 0.0, -0.5, 0.0, sy, -0.5, 0.0, 0.0, 1.0))
}

fun Mat3.applyTo(x: Double, y: Double): Vec3 = this * Vec3(x, y, 1.0)
