package com.saschah.opensphere.math

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/*
 * The frame conventions of docs/SESSION-FORMAT.md, in Kotlin.
 *
 * World: Z up, X/Y horizontal (arbitrary yaw). Device: X right, Y up, Z out of
 * the screen. Camera (OpenCV): x right, y down, z forward = device (X, -Y, -Z).
 * Quaternions are world_from_device. Yaw = atan2(d.x, d.y), clockwise from +Y.
 */

const val DEG = PI / 180.0

fun Double.toRad() = this * DEG
fun Double.toDeg() = this / DEG

data class Vec3(val x: Double, val y: Double, val z: Double) {
    operator fun plus(o: Vec3) = Vec3(x + o.x, y + o.y, z + o.z)
    operator fun minus(o: Vec3) = Vec3(x - o.x, y - o.y, z - o.z)
    operator fun times(s: Double) = Vec3(x * s, y * s, z * s)
    operator fun unaryMinus() = Vec3(-x, -y, -z)
    infix fun dot(o: Vec3) = x * o.x + y * o.y + z * o.z
    infix fun cross(o: Vec3) = Vec3(y * o.z - z * o.y, z * o.x - x * o.z, x * o.y - y * o.x)
    val norm: Double get() = sqrt(x * x + y * y + z * z)
    fun normalized(): Vec3 {
        val n = norm
        return if (n < 1e-15) this else Vec3(x / n, y / n, z / n)
    }

    companion object {
        val X = Vec3(1.0, 0.0, 0.0)
        val Y = Vec3(0.0, 1.0, 0.0)
        val Z = Vec3(0.0, 0.0, 1.0)
        val ZERO = Vec3(0.0, 0.0, 0.0)
    }
}

fun angleBetween(a: Vec3, b: Vec3): Double = atan2((a cross b).norm, a dot b)

/** Row-major 3x3 matrix. */
class Mat3(val m: DoubleArray) {
    init {
        require(m.size == 9)
    }

    operator fun get(r: Int, c: Int) = m[r * 3 + c]
    operator fun times(v: Vec3) = Vec3(
        m[0] * v.x + m[1] * v.y + m[2] * v.z,
        m[3] * v.x + m[4] * v.y + m[5] * v.z,
        m[6] * v.x + m[7] * v.y + m[8] * v.z,
    )

    operator fun times(o: Mat3): Mat3 {
        val r = DoubleArray(9)
        for (i in 0 until 3) for (j in 0 until 3) {
            var s = 0.0
            for (k in 0 until 3) s += this[i, k] * o[k, j]
            r[i * 3 + j] = s
        }
        return Mat3(r)
    }

    fun transposed() = Mat3(doubleArrayOf(m[0], m[3], m[6], m[1], m[4], m[7], m[2], m[5], m[8]))
    fun col(c: Int) = Vec3(m[c], m[3 + c], m[6 + c])

    companion object {
        val IDENTITY = Mat3(doubleArrayOf(1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0))
        /** camera_from_device == device_from_camera for the back camera. */
        val DEVICE_CAMERA_FLIP = Mat3(doubleArrayOf(1.0, 0.0, 0.0, 0.0, -1.0, 0.0, 0.0, 0.0, -1.0))
        fun fromColumns(x: Vec3, y: Vec3, z: Vec3) = Mat3(doubleArrayOf(x.x, y.x, z.x, x.y, y.y, z.y, x.z, y.z, z.z))
    }
}

data class Quaternion(val w: Double, val x: Double, val y: Double, val z: Double) {
    operator fun times(o: Quaternion) = Quaternion(
        w * o.w - x * o.x - y * o.y - z * o.z,
        w * o.x + x * o.w + y * o.z - z * o.y,
        w * o.y - x * o.z + y * o.w + z * o.x,
        w * o.z + x * o.y - y * o.x + z * o.w,
    )

    fun conjugate() = Quaternion(w, -x, -y, -z)
    fun dot(o: Quaternion) = w * o.w + x * o.x + y * o.y + z * o.z
    val norm: Double get() = sqrt(w * w + x * x + y * y + z * z)
    fun normalized(): Quaternion {
        val n = norm
        return if (n < 1e-15) IDENTITY else Quaternion(w / n, x / n, y / n, z / n)
    }

    fun rotate(v: Vec3): Vec3 {
        val q = this
        val p = Quaternion(0.0, v.x, v.y, v.z)
        val r = q * p * q.conjugate()
        return Vec3(r.x, r.y, r.z)
    }

    fun toMatrix(): Mat3 {
        val q = normalized()
        val (w, x, y, z) = q
        return Mat3(
            doubleArrayOf(
                1 - 2 * (y * y + z * z), 2 * (x * y - w * z), 2 * (x * z + w * y),
                2 * (x * y + w * z), 1 - 2 * (x * x + z * z), 2 * (y * z - w * x),
                2 * (x * z - w * y), 2 * (y * z + w * x), 1 - 2 * (x * x + y * y),
            )
        )
    }

    fun toArray() = doubleArrayOf(w, x, y, z)

    companion object {
        val IDENTITY = Quaternion(1.0, 0.0, 0.0, 0.0)

        fun fromAxisAngle(axis: Vec3, angle: Double): Quaternion {
            val a = axis.normalized()
            val s = sin(angle / 2)
            return Quaternion(cos(angle / 2), a.x * s, a.y * s, a.z * s)
        }

        fun fromMatrix(r: Mat3): Quaternion {
            val tr = r[0, 0] + r[1, 1] + r[2, 2]
            val q = if (tr > 0) {
                val s = sqrt(tr + 1.0) * 2
                Quaternion(0.25 * s, (r[2, 1] - r[1, 2]) / s, (r[0, 2] - r[2, 0]) / s, (r[1, 0] - r[0, 1]) / s)
            } else if (r[0, 0] > r[1, 1] && r[0, 0] > r[2, 2]) {
                val s = sqrt(1.0 + r[0, 0] - r[1, 1] - r[2, 2]) * 2
                Quaternion((r[2, 1] - r[1, 2]) / s, 0.25 * s, (r[0, 1] + r[1, 0]) / s, (r[0, 2] + r[2, 0]) / s)
            } else if (r[1, 1] > r[2, 2]) {
                val s = sqrt(1.0 + r[1, 1] - r[0, 0] - r[2, 2]) * 2
                Quaternion((r[0, 2] - r[2, 0]) / s, (r[0, 1] + r[1, 0]) / s, 0.25 * s, (r[1, 2] + r[2, 1]) / s)
            } else {
                val s = sqrt(1.0 + r[2, 2] - r[0, 0] - r[1, 1]) * 2
                Quaternion((r[1, 0] - r[0, 1]) / s, (r[0, 2] + r[2, 0]) / s, (r[1, 2] + r[2, 1]) / s, 0.25 * s)
            }
            return q.normalized()
        }

        /** Spherical linear interpolation, taking the short way round. */
        fun slerp(a: Quaternion, b0: Quaternion, t: Double): Quaternion {
            var b = b0
            var d = a.dot(b)
            if (d < 0) {
                b = Quaternion(-b.w, -b.x, -b.y, -b.z)
                d = -d
            }
            if (d > 0.9995) {
                return Quaternion(
                    a.w + t * (b.w - a.w), a.x + t * (b.x - a.x),
                    a.y + t * (b.y - a.y), a.z + t * (b.z - a.z),
                ).normalized()
            }
            val th0 = acos(d.coerceIn(-1.0, 1.0))
            val th = th0 * t
            val s0 = cos(th) - d * sin(th) / sin(th0)
            val s1 = sin(th) / sin(th0)
            return Quaternion(
                s0 * a.w + s1 * b.w, s0 * a.x + s1 * b.x,
                s0 * a.y + s1 * b.y, s0 * a.z + s1 * b.z,
            ).normalized()
        }

        /** Rotation angle between two orientations, radians. */
        fun angle(a: Quaternion, b: Quaternion): Double {
            val d = abs(a.normalized().dot(b.normalized())).coerceAtMost(1.0)
            return 2 * acos(d)
        }
    }
}

fun dirFromYawPitch(yaw: Double, pitch: Double) =
    Vec3(cos(pitch) * sin(yaw), cos(pitch) * cos(yaw), sin(pitch))

/** (yaw, pitch) in radians. */
fun yawPitchOf(d: Vec3): Pair<Double, Double> {
    val n = d.normalized()
    return atan2(n.x, n.y) to asin(n.z.coerceIn(-1.0, 1.0))
}

/** world_from_camera of a portrait camera aimed at (yaw, pitch) with no roll (as core/src/geometry.h). */
fun cameraForYawPitch(yaw: Double, pitch: Double): Mat3 {
    val z = dirFromYawPitch(yaw, pitch)
    val y = Vec3(sin(pitch) * sin(yaw), sin(pitch) * cos(yaw), -cos(pitch))
    val x = y cross z
    return Mat3.fromColumns(x, y, z)
}

fun worldFromCamera(qWorldFromDevice: Quaternion): Mat3 = qWorldFromDevice.toMatrix() * Mat3.DEVICE_CAMERA_FLIP

fun worldFromDevice(rWorldFromCamera: Mat3): Quaternion = Quaternion.fromMatrix(rWorldFromCamera * Mat3.DEVICE_CAMERA_FLIP)

/** Optical axis of the back camera in the world, for a world_from_device orientation. */
fun opticalAxis(q: Quaternion): Vec3 = q.rotate(Vec3(0.0, 0.0, -1.0))

/**
 * Roll of the camera about its optical axis relative to "portrait, top of the
 * phone towards the zenith", radians. Undefined (0) when looking straight up/down.
 */
fun portraitRoll(q: Quaternion): Double {
    val r = worldFromCamera(q)
    val z = r.col(2)
    val yaw = atan2(z.x, z.y)
    val pitch = asin(z.z.coerceIn(-1.0, 1.0))
    val ref = cameraForYawPitch(yaw, pitch)
    // Angle from ref's x axis to the camera's x axis, about z.
    val x = r.col(0)
    val rx = ref.col(0)
    val ry = ref.col(1)
    return atan2(x dot ry, x dot rx)
}

/** Pinhole intrinsics of an upright portrait frame (no distortion). */
data class Intrinsics(val width: Int, val height: Int, val focalPx: Double, val cx: Double, val cy: Double) {
    /** Projects a camera-frame ray; null behind the camera. */
    fun project(c: Vec3): Pair<Double, Double>? {
        if (c.z <= 1e-6) return null
        return (cx + focalPx * c.x / c.z) to (cy + focalPx * c.y / c.z)
    }

    fun unproject(u: Double, v: Double) = Vec3((u - cx) / focalPx, (v - cy) / focalPx, 1.0).normalized()

    val hfovRad: Double get() = 2 * kotlin.math.atan(width / 2.0 / focalPx)
    val vfovRad: Double get() = 2 * kotlin.math.atan(height / 2.0 / focalPx)

    fun scaled(newWidth: Int, newHeight: Int): Intrinsics {
        val s = newWidth.toDouble() / width
        return Intrinsics(newWidth, newHeight, focalPx * s, (cx + 0.5) * s - 0.5, (cy + 0.5) * (newHeight.toDouble() / height) - 0.5)
    }

    companion object {
        fun fromHfov(width: Int, height: Int, hfovDeg: Double): Intrinsics {
            val f = width / 2.0 / kotlin.math.tan(hfovDeg.toRad() / 2)
            return Intrinsics(width, height, f, width / 2.0 - 0.5, height / 2.0 - 0.5)
        }
    }
}

fun wrapDegrees(d: Double): Double {
    var x = d % 360.0
    if (x >= 180.0) x -= 360.0
    if (x < -180.0) x += 360.0
    return x
}
