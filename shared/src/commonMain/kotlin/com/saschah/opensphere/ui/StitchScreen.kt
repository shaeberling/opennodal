package com.saschah.opensphere.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.saschah.opensphere.platform.LaunchOptions
import com.saschah.opensphere.stitch.StitchJobs
import com.saschah.opensphere.stitch.StitchPhase

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun StitchScreen(graph: AppGraph, nav: Navigator, sessionId: String, visit: Long, launch: LaunchOptions) {
    val info = remember(sessionId) { graph.store.load(sessionId) }
    val settings by graph.settings.settings.collectAsState()
    val job by StitchJobs.flow.collectAsState()
    if (info == null) {
        Column(Modifier.fillMaxSize().safeDrawingPadding().padding(24.dp)) {
            Text("Session $sessionId is missing.")
            TextButton(onClick = { nav.home() }) { Text("Home") }
        }
        return
    }
    LaunchedEffect(visit) {
        StitchJobs.startForVisit(
            visit, graph.core, graph.store, info, settings.outputWidth, previewOnly = launch.previewOnly,
            highQuality = settings.highQuality,
        )
    }
    val st = job?.takeIf { it.sessionId == sessionId }
    // The autopilot goes on to the viewer by itself once there is something to view.
    LaunchedEffect(st?.phase) {
        if (launch.autopilot && st != null && (st.phase == StitchPhase.FULL || st.phase == StitchPhase.DONE) && st.viewVersion > 0) {
            if (st.phase == StitchPhase.DONE) nav.replace(Screen.Viewer(sessionId))
        }
    }
    Column(
        Modifier.fillMaxSize().safeDrawingPadding().padding(20.dp).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Stitching", style = MaterialTheme.typography.headlineSmall)
        Text("${info.session.frames.size} frames · output ${settings.outputWidth} × ${settings.outputWidth / 2}",
            style = MaterialTheme.typography.bodySmall)
        when (st?.phase) {
            null, StitchPhase.PREVIEW -> Progress("Preview", st?.fraction ?: 0.0, st?.stage ?: "starting")
            StitchPhase.FULL -> {
                Text("Preview ready.", color = MaterialTheme.colorScheme.secondary)
                Progress("Full resolution", st.fraction, st.stage)
            }
            StitchPhase.DONE -> Text("Done.", color = MaterialTheme.colorScheme.secondary)
            StitchPhase.FAILED -> Text("Stitching failed: ${st.error}", color = Color(0xFFFF8A80))
            StitchPhase.CANCELLED -> Text("Cancelled.")
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (st != null && st.viewVersion > 0) {
                Button(onClick = { nav.push(Screen.Viewer(sessionId)) }) { Text("View") }
            }
            OutlinedButton(onClick = { nav.push(Screen.Frames(sessionId)) }) { Text("Photos") }
            if (st?.running == true) {
                OutlinedButton(onClick = { StitchJobs.cancel() }) { Text("Cancel") }
            } else if (st?.phase == StitchPhase.FAILED || st?.phase == StitchPhase.CANCELLED) {
                OutlinedButton(onClick = { StitchJobs.start(graph.core, graph.store, info, settings.outputWidth) }) { Text("Retry") }
            }
            TextButton(onClick = { nav.home() }) { Text("Home") }
        }
        val report = st?.report
        if (report != null) {
            val flagged = report.frames.filter { it.flagged }
            report.software?.let {
                Text("Stitched with $it" + if (report.highQuality) ", high quality" else "", style = MaterialTheme.typography.bodySmall)
            }
            report.intrinsics?.focalPx?.let { Text("Recovered focal length: ${it.toInt()} px", style = MaterialTheme.typography.bodySmall) }
            if (report.timingsMs.isNotEmpty()) {
                Text("Timings: " + report.timingsMs.entries.joinToString { "${it.key} ${it.value.toInt()} ms" },
                    style = MaterialTheme.typography.bodySmall)
            }
            if (flagged.isNotEmpty()) {
                Text("${flagged.size} frame(s) look misaligned (parallax or blur):", style = MaterialTheme.typography.titleSmall)
                val targetsToRetake = flagged.mapNotNull { f -> info.session.frames.getOrNull(f.index)?.target }.distinct()
                for (f in flagged) {
                    val frame = info.session.frames.getOrNull(f.index)
                    Text("• frame ${f.index + 1}" + (frame?.target?.let { " (target $it)" } ?: "") +
                        (f.reason?.takeIf { it.isNotEmpty() }?.let { ": $it" } ?: ""), style = MaterialTheme.typography.bodySmall)
                }
                if (targetsToRetake.isNotEmpty() && st.running.not()) {
                    Button(onClick = { nav.replace(Screen.Capture(sessionId, targetsToRetake)) }) {
                        Text("Retake ${targetsToRetake.size} target(s)")
                    }
                }
            }
        }
    }
}

@Composable
private fun Progress(label: String, fraction: Double, stage: String) {
    Column(Modifier.fillMaxWidth()) {
        Text("$label — $stage ${(fraction * 100).toInt()} %", style = MaterialTheme.typography.bodyMedium)
        Spacer(Modifier.height(6.dp))
        LinearProgressIndicator(progress = { fraction.toFloat() }, modifier = Modifier.fillMaxWidth())
    }
}

@Suppress("unused")
private val center = Alignment.Center
