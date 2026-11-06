package com.saschah.opensphere.session

import com.saschah.opensphere.capture.SpinLock
import com.saschah.opensphere.platform.Platform
import okio.FileSystem
import okio.Path
import okio.buffer
import okio.use
import kotlin.time.Clock

/**
 * `log.txt` in a session: what happened while it was captured and stitched,
 * so a session exported from a phone can be diagnosed without a debugger
 * attached. Every line also goes to the platform log.
 */
@OptIn(kotlin.time.ExperimentalTime::class)
class SessionLog(private val dir: Path, private val fs: FileSystem = FileSystem.SYSTEM) {
    fun log(tag: String, message: String) {
        Platform.log(tag, message)
        val line = "${Clock.System.now()} [$tag] $message\n"
        lock.withLock {
            try {
                fs.appendingSink(dir / FILE).buffer().use { it.writeUtf8(line) }
            } catch (e: Exception) {
                // The session may have been deleted under us; the platform log has the line.
            }
        }
    }

    companion object {
        const val FILE = "log.txt"
        private val lock = SpinLock()
    }
}
