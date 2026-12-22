package com.saschah.opennodal.core

import com.saschah.opennodal.capture.SpinLock
import com.saschah.opennodal.math.Quaternion

/**
 * A scene that may be closed while it renders. A render cannot be interrupted,
 * and the screen that closes the scene does not wait for one, so the scene
 * itself goes when the last render is out of it. Renders after [close] fail.
 */
class GuardedSimScene(private val scene: SimScene) : SimScene {
    private val lock = SpinLock()
    private var rendering = 0
    private var closed = false

    override val options: SimOptions get() = scene.options

    override fun renderRgba(q: Quaternion, exposure: Double, width: Int, height: Int, out: ByteArray): Int =
        guarded { scene.renderRgba(q, exposure, width, height, out) }

    override fun captureJpeg(q: Quaternion, exposure: Double, path: String): Int =
        guarded { scene.captureJpeg(q, exposure, path) }

    override fun close() {
        val free = lock.withLock {
            val first = !closed
            closed = true
            first && rendering == 0
        }
        if (free) scene.close()
    }

    private inline fun guarded(render: () -> Int): Int {
        val open = lock.withLock {
            if (!closed) rendering++
            !closed
        }
        if (!open) return OS_ERR_ARGS
        try {
            return render()
        } finally {
            val free = lock.withLock {
                rendering--
                closed && rendering == 0
            }
            if (free) scene.close()
        }
    }
}
