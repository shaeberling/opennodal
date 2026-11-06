package com.saschah.opensphere.stitch

import com.saschah.opensphere.VERSION_NAME
import com.saschah.opensphere.capture.FramePreparer
import com.saschah.opensphere.core.OS_ERR_CANCELLED
import com.saschah.opensphere.core.StitchCore
import com.saschah.opensphere.core.StitchOptions
import com.saschah.opensphere.core.errorName
import com.saschah.opensphere.platform.Platform
import com.saschah.opensphere.platform.beginBackgroundWork
import com.saschah.opensphere.session.SessionInfo
import com.saschah.opensphere.session.SessionStore
import com.saschah.opensphere.session.StitchReport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

enum class StitchPhase { PREVIEW, FULL, DONE, FAILED, CANCELLED }

data class StitchJobState(
    val sessionId: String,
    val phase: StitchPhase,
    val fraction: Double = 0.0,
    val stage: String = "",
    /** The latest report: the preview's until the full stitch finishes. */
    val report: StitchReport? = null,
    val error: String? = null,
    /** Bumped whenever new viewer faces are ready. */
    val viewVersion: Int = 0,
) {
    val running: Boolean get() = phase == StitchPhase.PREVIEW || phase == StitchPhase.FULL
}

/**
 * The one stitch that may run at a time: a fast preview, then full resolution,
 * each followed by the viewer's cube faces. Lives outside any screen so leaving
 * the stitch screen does not stop it; on Android a foreground service keeps the
 * process up, on iOS a background task asks for time.
 */
object StitchJobs {
    const val PREVIEW_WIDTH = 2048
    const val PREVIEW_FACE = 512
    const val FULL_FACE = 1024

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val state = MutableStateFlow<StitchJobState?>(null)
    val current: StitchJobState? get() = state.value
    val flow: StateFlow<StitchJobState?> = state
    private var job: Job? = null
    private var cancelRequested = false

    fun start(core: StitchCore, store: SessionStore, info: SessionInfo, fullWidth: Int, previewOnly: Boolean = false) {
        if (state.value?.running == true) return
        cancelRequested = false
        state.value = StitchJobState(info.id, StitchPhase.PREVIEW)
        job = scope.launch {
            val work = beginBackgroundWork("Stitching photo sphere")
            try {
                // The last frames may still be having their features cached.
                state.value = state.value?.copy(stage = "preparing frames")
                FramePreparer.awaitIdle()
                run(core, store, info, fullWidth, previewOnly) { text, f -> work.update(text, f) }
            } finally {
                work.end()
            }
        }
    }

    fun cancel() {
        cancelRequested = true
    }

    private fun run(
        core: StitchCore, store: SessionStore, info: SessionInfo, fullWidth: Int, previewOnly: Boolean,
        notify: (String, Double) -> Unit,
    ) {
        val software = "OpenSphere $VERSION_NAME"
        store.ensureDir(info.viewDir)

        // 1. Preview.
        val preview = core.stitch(
            info.dir.toString(), info.previewPath.toString(),
            StitchOptions(outputWidth = PREVIEW_WIDTH, preview = true, software = software),
        ) { f, stage ->
            state.value = state.value?.copy(fraction = f, stage = stage)
            notify("Preview: $stage", f * 0.2)
            cancelRequested
        }
        val previewReport = StitchReport.parse(preview.reportJson)
        if (!preview.ok) {
            fail(info, preview.code, previewReport, preview.reportJson)
            return
        }
        store.writeText(info.reportPath, preview.reportJson)
        core.equirectToCube(info.previewPath.toString(), PREVIEW_FACE, (info.viewDir / "preview_").toString())
        state.value = state.value?.copy(
            phase = if (previewOnly) StitchPhase.DONE else StitchPhase.FULL,
            fraction = 0.0, stage = "", report = previewReport,
            viewVersion = (state.value?.viewVersion ?: 0) + 1,
        )
        if (previewOnly) return

        // 2. Full resolution.
        val full = core.stitch(
            info.dir.toString(), info.panoPath.toString(),
            StitchOptions(outputWidth = fullWidth, preview = false, software = software),
        ) { f, stage ->
            state.value = state.value?.copy(fraction = f, stage = stage)
            notify("Full resolution: $stage", 0.2 + f * 0.8)
            cancelRequested
        }
        val fullReport = StitchReport.parse(full.reportJson)
        if (!full.ok) {
            fail(info, full.code, fullReport ?: previewReport, full.reportJson)
            return
        }
        store.writeText(info.reportPath, full.reportJson)
        core.equirectToCube(info.panoPath.toString(), FULL_FACE, (info.viewDir / "full_").toString())
        state.value = state.value?.copy(
            phase = StitchPhase.DONE, fraction = 1.0, stage = "done", report = fullReport,
            viewVersion = (state.value?.viewVersion ?: 0) + 1,
        )
    }

    private fun fail(info: SessionInfo, code: Int, report: StitchReport?, raw: String) {
        Platform.log("Stitch", "stitch failed ($code): $raw")
        state.value = state.value?.copy(
            phase = if (code == OS_ERR_CANCELLED) StitchPhase.CANCELLED else StitchPhase.FAILED,
            error = report?.error ?: errorName(code),
            report = report ?: state.value?.report,
        )
    }
}
