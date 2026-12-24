package com.saschah.opennodal.platform

import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.graphics.PixelFormat
import android.graphics.SurfaceTexture
import android.hardware.HardwareBuffer
import android.media.Image
import android.media.ImageReader
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.view.Surface
import androidx.annotation.RequiresApi
import androidx.camera.core.Preview
import androidx.camera.core.SurfaceRequest
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/**
 * The camera preview as images the app draws itself, each with its sensor
 * timestamp.
 *
 * A PreviewView puts camera frames on the screen on its own schedule, and
 * nothing says which frame is showing: by then it is some 50-100 ms old, so an
 * overlay drawn with the newest orientation runs ahead of the picture whenever
 * the phone turns (measured on a Pixel: up to 5 deg in a fast pan). Here the
 * frame and its time arrive together, as one value; the picture and everything
 * drawn on it read the same one, so they cannot disagree.
 *
 * Camera -> SurfaceTexture -> one GL draw (upright, RGBA) -> ImageReader ->
 * hardware Bitmap, without copying through the CPU.
 */
@RequiresApi(29)
class SyncedPreview(private val log: (String) -> Unit) : Preview.SurfaceProvider {
    /** A frame on the screen: upright, and when its first row started to expose. */
    class Frame(val bitmap: Bitmap, val sensorNs: Long, internal val image: Image)

    /** The frame to draw. Written on the main thread only. */
    var frame by mutableStateOf<Frame?>(null)
        private set

    private val main = Handler(Looper.getMainLooper())
    private val thread = HandlerThread("preview-gl").also { it.start() }
    private val gl = Handler(thread.looper)
    private val glExecutor = Executor { gl.post(it) }
    /** The newest frame not yet handed to the UI. */
    private val pending = AtomicReference<Frame?>(null)
    /** Frames the UI had lately: the renderer may still be reading them. Main thread. */
    private val shown = ArrayDeque<Frame>()
    private var closed = false

    // How it runs, for the log. Main thread.
    private var count = 0
    private var firstNs = 0L
    private var ageNs = 0.0

    /** One line: frames per second handed to the UI, and how old a frame is by then. */
    fun diagnostics(): String {
        val s = ((frame?.sensorNs ?: 0L) - firstNs) / 1e9
        return "in-step preview %.1f fps, %.0f ms old when drawn".format(if (s > 0) (count - 1) / s else 0.0, ageNs / 1e6)
    }

    /** Who waits for the next frame as a small gray picture. */
    private val wanted = AtomicReference<((GrayFrame) -> Unit)?>(null)

    /** The next frame, 640 px tall and gray, with its sensor timestamp; null when none comes. */
    suspend fun gray(): GrayFrame? = withTimeoutOrNull(500) {
        suspendCancellableCoroutine { c -> wanted.set { if (c.isActive) c.resume(it) } }
    }

    // GL thread only.
    private var pipe: Pipe? = null

    override fun onSurfaceRequested(request: SurfaceRequest) {
        gl.post {
            pipe?.release()
            pipe = null
            val p = try {
                Pipe(request.resolution.width, request.resolution.height)
            } catch (e: Exception) {
                log("preview: $e")
                request.willNotProvideSurface()
                return@post
            }
            pipe = p
            request.provideSurface(p.surface, glExecutor) {
                if (pipe === p) pipe = null
                p.release()
            }
        }
    }

    /** Call on the main thread, after the camera is unbound. */
    fun close() {
        closed = true
        frame = null
        pending.getAndSet(null)?.image?.close()
        // The last frame may still be on its way to the screen.
        main.postDelayed({
            shown.forEach { it.image.close() }
            shown.clear()
            // The camera gives its surface back (which frees the pipe) before this.
            gl.postDelayed({
                pipe?.release()
                pipe = null
                thread.quitSafely()
            }, 1000)
        }, 200)
    }

    private val deliver = Runnable {
        val f = pending.getAndSet(null) ?: return@Runnable
        if (closed) {
            f.image.close()
            return@Runnable
        }
        frame = f
        if (count++ == 0) firstNs = f.sensorNs
        val age = (android.os.SystemClock.elapsedRealtimeNanos() - f.sensorNs).toDouble()
        ageNs = if (count == 1) age else ageNs * 0.95 + age * 0.05
        if (count == 300) log(diagnostics())
        shown.addLast(f)
        while (shown.size > KEEP) shown.removeFirst().image.close()
    }

    /** One camera surface and what turns its buffers into bitmaps. [w] x [h] is the buffer, sensor-up. */
    private inner class Pipe(w: Int, h: Int) {
        private val outW = minOf(w, h)
        private val outH = maxOf(w, h)
        private val display: EGLDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        private val context: EGLContext
        private val eglSurface: EGLSurface
        private val reader: ImageReader
        private val program: Int
        private val texture: Int
        private val surfaceTexture: SurfaceTexture
        val surface: Surface
        private val matrix = FloatArray(16)
        private var released = false

        init {
            check(EGL14.eglInitialize(display, IntArray(2), 0, IntArray(2), 1)) { "eglInitialize" }
            val configs = arrayOfNulls<EGLConfig>(1)
            val count = IntArray(1)
            EGL14.eglChooseConfig(
                display,
                intArrayOf(
                    EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                    EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT, EGL14.EGL_NONE,
                ),
                0, configs, 0, 1, count, 0,
            )
            check(count[0] > 0) { "no EGL config" }
            context = EGL14.eglCreateContext(
                display, configs[0], EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0,
            )
            // KEEP on the screen, one more while they change over, one pending, and the two
            // acquireLatestImage holds at once. One short and frames are dropped.
            reader = ImageReader.newInstance(
                outW, outH, PixelFormat.RGBA_8888, KEEP + 4,
                HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE or HardwareBuffer.USAGE_GPU_COLOR_OUTPUT,
            )
            eglSurface = EGL14.eglCreateWindowSurface(display, configs[0], reader.surface, intArrayOf(EGL14.EGL_NONE), 0)
            check(EGL14.eglMakeCurrent(display, eglSurface, eglSurface, context)) { "eglMakeCurrent" }
            program = buildProgram()
            val t = IntArray(1)
            GLES20.glGenTextures(1, t, 0)
            texture = t[0]
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            surfaceTexture = SurfaceTexture(texture)
            surfaceTexture.setDefaultBufferSize(w, h)
            surfaceTexture.setOnFrameAvailableListener({ draw() }, gl)
            surface = Surface(surfaceTexture)
        }

        private fun draw() {
            if (released) return
            EGL14.eglMakeCurrent(display, eglSurface, eglSurface, context)
            surfaceTexture.updateTexImage()
            surfaceTexture.getTransformMatrix(matrix)
            val ts = surfaceTexture.timestamp
            GLES20.glViewport(0, 0, outW, outH)
            GLES20.glUseProgram(program)
            GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(program, "uTex"), 1, false, matrix, 0)
            val pos = GLES20.glGetAttribLocation(program, "aPos")
            GLES20.glEnableVertexAttribArray(pos)
            GLES20.glVertexAttribPointer(pos, 2, GLES20.GL_FLOAT, false, 0, QUAD)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            wanted.getAndSet(null)?.let { give -> readGray(ts)?.let(give) }
            EGLExt.eglPresentationTimeANDROID(display, eglSurface, ts)
            // The bitmap carries no fence, so the drawing has to be done before it is shown.
            GLES20.glFinish()
            EGL14.eglSwapBuffers(display, eglSurface)
            val image = try {
                reader.acquireLatestImage()
            } catch (e: IllegalStateException) {
                null // the UI holds every buffer: skip this frame
            } ?: return
            val bitmap = image.hardwareBuffer?.use { Bitmap.wrapHardwareBuffer(it, ColorSpace.get(ColorSpace.Named.SRGB)) }
            if (bitmap == null) {
                image.close()
                return
            }
            // The image's own timestamp, not ts: whatever frame this is, it is the one the bitmap shows.
            val replaced = pending.getAndSet(Frame(bitmap, image.timestamp, image))
            if (replaced != null) replaced.image.close() else main.post(deliver)
        }

        /** Draws the frame once more at twice the size wanted, and averages that down: sampling it directly would alias. */
        private fun readGray(ts: Long): GrayFrame? {
            val h = GRAY_HEIGHT
            val w = (h.toLong() * outW / outH).toInt()
            val ids = IntArray(2)
            GLES20.glGenFramebuffers(1, ids, 0)
            GLES20.glGenTextures(1, ids, 1)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, ids[1])
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, 2 * w, 2 * h, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, ids[0])
            GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, ids[1], 0)
            val ok = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER) == GLES20.GL_FRAMEBUFFER_COMPLETE
            val rgba = ByteArray(4 * w * h * 4)
            if (ok) {
                GLES20.glViewport(0, 0, 2 * w, 2 * h)
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                GLES20.glReadPixels(0, 0, 2 * w, 2 * h, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, ByteBuffer.wrap(rgba))
            }
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
            GLES20.glDeleteFramebuffers(1, ids, 0)
            GLES20.glDeleteTextures(1, ids, 1)
            if (!ok) return null
            val out = ByteArray(w * h)
            val stride = 2 * w * 4
            for (y in 0 until h) for (x in 0 until w) {
                // GL's rows run bottom up.
                val p = (2 * (h - 1 - y)) * stride + 8 * x
                var sum = 0
                for (k in 0..3) {
                    val i = p + (k and 1) * 4 + (k shr 1) * stride
                    sum += (rgba[i].toInt() and 255) + 2 * (rgba[i + 1].toInt() and 255) + (rgba[i + 2].toInt() and 255)
                }
                out[y * w + x] = (sum / 16).toByte()
            }
            return GrayFrame(ts, w, h, out)
        }

        fun release() {
            if (released) return
            released = true
            surfaceTexture.setOnFrameAvailableListener(null)
            surface.release()
            surfaceTexture.release()
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            EGL14.eglDestroySurface(display, eglSurface)
            EGL14.eglDestroyContext(display, context)
            // Frames of this reader may still be on the screen: closing it now would free their buffers.
            main.postDelayed({ reader.close() }, 500)
        }
    }

    private companion object {
        /** Frames kept alive for the renderer, the one showing included. */
        const val KEEP = 3
        const val GRAY_HEIGHT = 640

        val QUAD = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
            position(0)
        }

        const val VERTEX = """
            attribute vec2 aPos;
            uniform mat4 uTex;
            varying vec2 vTex;
            void main() {
                gl_Position = vec4(aPos, 0.0, 1.0);
                vTex = (uTex * vec4(aPos * 0.5 + 0.5, 0.0, 1.0)).xy;
            }
        """

        const val FRAGMENT = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            uniform samplerExternalOES sCamera;
            varying vec2 vTex;
            void main() { gl_FragColor = vec4(texture2D(sCamera, vTex).rgb, 1.0); }
        """

        fun buildProgram(): Int {
            val program = GLES20.glCreateProgram()
            for ((type, src) in listOf(GLES20.GL_VERTEX_SHADER to VERTEX, GLES20.GL_FRAGMENT_SHADER to FRAGMENT)) {
                val s = GLES20.glCreateShader(type)
                GLES20.glShaderSource(s, src.trimIndent())
                GLES20.glCompileShader(s)
                val ok = IntArray(1)
                GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0)
                check(ok[0] != 0) { "shader: ${GLES20.glGetShaderInfoLog(s)}" }
                GLES20.glAttachShader(program, s)
            }
            GLES20.glLinkProgram(program)
            return program
        }
    }
}
