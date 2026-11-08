package com.saschah.opensphere.stitch

import com.saschah.opensphere.APP_VERSION
import com.saschah.opensphere.capture.FramePreparer
import com.saschah.opensphere.core.OS_ERR_CANCELLED
import com.saschah.opensphere.core.StitchCore
import com.saschah.opensphere.core.StitchOptions
import com.saschah.opensphere.core.errorName
import com.saschah.opensphere.platform.Platform
import com.saschah.opensphere.platform.beginBackgroundWork
import com.saschah.opensphere.session.SessionInfo
import com.saschah.opensphere.session.SessionLog
import com.saschah.opensphere.session.SessionStore
import com.saschah.opensphere.session.StitchReport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import okio.FileSystem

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
    /** The stitch-screen visit that last asked for a stitch (Screen.Stitch.visit). */
    private var lastVisit: Long? = null

    /**
     * Starts the stitch a visit to the stitch screen asks for, once per visit: the screen is
     * composed again whenever the user comes back to it (from the viewer, say), and that must not
     * stitch again. A visit that finds this session already stitching follows that stitch.
     */
    fun startForVisit(
        visit: Long, core: StitchCore, store: SessionStore, info: SessionInfo, fullWidth: Int, previewOnly: Boolean = false,
        highQuality: Boolean = false,
    ) {
        val starts = visitStarts(lastVisit, visit, state.value, info.id)
        lastVisit = visit
        if (starts) start(core, store, info, fullWidth, previewOnly, highQuality)
    }

    fun start(
        core: StitchCore, store: SessionStore, info: SessionInfo, fullWidth: Int, previewOnly: Boolean = false,
        highQuality: Boolean = false,
    ) {
        if (state.value?.running == true) return
        cancelRequested = false
        state.value = StitchJobState(info.id, StitchPhase.PREVIEW)
        job = scope.launch {
            val work = beginBackgroundWork("Stitching photo sphere")
            try {
                // The last frames may still be having their features cached.
                state.value = state.value?.copy(stage = "preparing frames")
                FramePreparer.awaitIdle()
                run(core, store, info, fullWidth, previewOnly, highQuality) { text, f -> work.update(text, f) }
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
        highQuality: Boolean, notify: (String, Double) -> Unit,
    ) {
        val software = "OpenSphere $APP_VERSION"
        store.prepareViewDir(info)
        val log = SessionLog(info.dir)
        log.log(
            "Stitch", "start: $software, ${info.session.frames.size} frames, full width $fullWidth" +
                (if (highQuality) ", high quality" else "") + if (previewOnly) ", preview only" else "",
        )
        val stages = StageLog(log)

        // 1. Preview.
        val preview = core.stitch(
            info.dir.toString(), info.previewPath.toString(),
            StitchOptions(outputWidth = PREVIEW_WIDTH, preview = true, software = software),
        ) { f, stage ->
            state.value = state.value?.copy(fraction = f, stage = stage)
            notify("Preview: $stage", f * 0.2)
            stages.stage("preview", stage)
            cancelRequested
        }
        val previewReport = StitchReport.parse(preview.reportJson)
        if (!preview.ok) {
            fail(info, preview.code, previewReport, preview.reportJson)
            return
        }
        stages.done("preview", preview.reportJson)
        store.writeText(info.reportPath, preview.reportJson)
        // Kept apart too: the full stitch overwrites report.json.
        store.writeText(info.dir / "report-preview.json", preview.reportJson)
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
            StitchOptions(outputWidth = fullWidth, preview = false, software = software, highQuality = highQuality),
        ) { f, stage ->
            state.value = state.value?.copy(fraction = f, stage = stage)
            notify("Full resolution: $stage", 0.2 + f * 0.8)
            stages.stage("full", stage)
            cancelRequested
        }
        val fullReport = StitchReport.parse(full.reportJson)
        if (!full.ok) {
            fail(info, full.code, fullReport ?: previewReport, full.reportJson)
            return
        }
        stages.done("full", full.reportJson)
        store.writeText(info.reportPath, full.reportJson)
        core.equirectToCube(info.panoPath.toString(), FULL_FACE, (info.viewDir / "full_").toString())
        state.value = state.value?.copy(
            phase = StitchPhase.DONE, fraction = 1.0, stage = "done", report = fullReport,
            viewVersion = (state.value?.viewVersion ?: 0) + 1,
        )
    }

    private fun fail(info: SessionInfo, code: Int, report: StitchReport?, raw: String) {
        SessionLog(info.dir).log("Stitch", "stitch failed (${errorName(code)}, $code): ${report?.error}")
        // The report of a failed stitch says why; report.json keeps the last good one.
        try {
            FileSystem.SYSTEM.write(info.dir / "report-failed.json") { writeUtf8(raw) }
        } catch (e: Exception) {
            Platform.log("Stitch", "could not keep the failed report: $e")
        }
        state.value = state.value?.copy(
            phase = if (code == OS_ERR_CANCELLED) StitchPhase.CANCELLED else StitchPhase.FAILED,
            error = report?.error ?: errorName(code),
            report = report ?: state.value?.report,
        )
    }
}

/** Whether a stitch-screen [visit] starts a stitch of [sessionId]; see [StitchJobs.startForVisit]. */
internal fun visitStarts(lastVisit: Long?, visit: Long, current: StitchJobState?, sessionId: String): Boolean =
    visit != lastVisit && !(current?.running == true && current.sessionId == sessionId)

/** Logs each stage of a stitch once, with how long the previous one took. */
private class StageLog(private val log: SessionLog) {
    private var current: String? = null
    private var since = Platform.nowNs()
    private var start = Platform.nowNs()

    fun stage(phase: String, stage: String) {
        if (stage == current) return
        val now = Platform.nowNs()
        current?.let { log.log("Stitch", "$phase: $it took ${(now - since) / 1_000_000} ms") }
        current = stage
        since = now
    }

    fun done(phase: String, reportJson: String) {
        stage(phase, "")
        current = null
        val now = Platform.nowNs()
        log.log("Stitch", "$phase: done in ${(now - start) / 1_000_000} ms total; report ${reportJson.length} bytes")
        start = now
        since = now
    }
}
