package com.saschah.opensphere.capture

import com.saschah.opensphere.core.OS_OK
import com.saschah.opensphere.core.StitchCore
import com.saschah.opensphere.platform.Platform
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * os_prepare_frame for each frame as it is written: the core caches the frame's
 * registration features (<frame>.feat), so the preview stitch after the last
 * shot only has to match. One call at a time, in the order frames arrive.
 *
 * Process-wide rather than per capture screen, so leaving the screen does not
 * drop the last frames, and the stitch waits for the queue ([awaitIdle]) rather
 * than reading a cache file that is still being written.
 */
object FramePreparer {
    private data class Job(
        val core: StitchCore, val path: String, val width: Int, val height: Int,
        val then: (suspend () -> Unit)?,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val queue = Channel<Job>(Channel.UNLIMITED)
    private val pending = MutableStateFlow(0)

    init {
        scope.launch {
            for (job in queue) {
                try {
                    val rc = job.core.prepareFrame(job.path, job.width, job.height)
                    if (rc != OS_OK) Platform.log("Prepare", "os_prepare_frame ${job.path} -> $rc")
                    job.then?.invoke()
                } catch (e: Throwable) {
                    Platform.log("Prepare", "os_prepare_frame ${job.path} failed: $e")
                } finally {
                    pending.update { it - 1 }
                }
            }
        }
    }

    /** [then] runs on the preparer once the frame is prepared (in queue order). */
    fun enqueue(core: StitchCore, framePath: String, width: Int, height: Int, then: (suspend () -> Unit)? = null) {
        pending.update { it + 1 }
        queue.trySend(Job(core, framePath, width, height, then))
    }

    /** Waits until every queued frame is prepared (or [timeoutMs] passes). */
    suspend fun awaitIdle(timeoutMs: Long = 60_000) {
        withTimeoutOrNull(timeoutMs) { pending.first { it <= 0 } }
    }
}
