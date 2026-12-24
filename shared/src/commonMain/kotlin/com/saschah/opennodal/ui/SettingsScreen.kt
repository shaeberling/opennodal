package com.saschah.opennodal.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.saschah.opennodal.APP_VERSION
import com.saschah.opennodal.platform.Platform
import kotlin.math.PI
import kotlin.math.atan
import kotlin.math.roundToInt
import kotlin.math.tan

@Composable
fun SettingsScreen(graph: AppGraph, nav: Navigator) {
    val c = on
    val s by graph.settings.settings.collectAsState()
    // 16K needs roughly 4x the memory of 8K; only offer it where that is comfortable.
    val canDo16k = remember { Platform.totalMemoryBytes() >= 7L * 1024 * 1024 * 1024 }
    Column(
        Modifier.fillMaxSize().background(c.background).safeDrawingPadding()
            .verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            GlassIconButton(Glyph.Back, "Back") { nav.back() }
            Spacer(Modifier.width(14.dp))
            Text("Settings", style = Type.title, color = c.text)
        }
        Group("Capture") {
            Setting(
                "Exposure",
                "Lock (recommended): exposure, white balance and focus are set at the first shot, so brightness and " +
                    "colour do not shift across the sphere. Auto lets exposure follow each shot: more of a high-contrast " +
                    "room, harder to even out.",
            ) {
                Segmented(listOf(false, true), s.adaptiveExposure, { if (it) "AUTO" else "LOCK" }, Modifier.width(segmentedWidth(2, 56.dp))) { v ->
                    graph.settings.update { it.copy(adaptiveExposure = v) }
                }
            }
            Setting("Overlap", "How much neighbouring shots overlap. More means more shots and safer stitching.") {
                Segmented(listOf(0.25, 0.3, 0.4), s.overlap, { "${(it * 100).toInt()}%" }, Modifier.width(segmentedWidth(3, 48.dp))) { v ->
                    graph.settings.update { it.copy(overlap = v) }
                }
            }
            Setting("Shots straight down", "Skip them for a partial sphere, or on a tripod.") {
                Segmented(listOf(0, 1, 2), s.nadirShots, { "$it" }, Modifier.width(segmentedWidth(3, 40.dp))) { v ->
                    graph.settings.update { it.copy(nadirShots = v) }
                }
            }
        }
        s.lensCheck?.let { l ->
            Group("Camera") {
                val measured = 2 * atan(tan(l.reportedDeg * PI / 360) / l.scale) * 180 / PI
                Setting(
                    "Field of view",
                    (if (l.scale == 1.0) "The camera reports ${l.reportedDeg.roundToInt()}° across, and its pictures agree."
                    else "The camera reports ${l.reportedDeg.roundToInt()}° across, but its pictures show ${measured.roundToInt()}°. OpenNodal uses that.") +
                        " Checking again takes a slow turn at the next capture.",
                ) { ChipButton("Check again") { graph.settings.update { it.copy(lensCheck = null) } } }
            }
        }
        Group("Stitching") {
            Setting("Size", if (canDo16k) "16K needs a phone with 8 GB of memory or more." else "This phone has too little memory for 16K.") {
                Segmented(listOf(8192, 16384), s.outputWidth, { if (it == 8192) "8K" else "16K" }, Modifier.width(segmentedWidth(2)),
                    optionEnabled = { it == 8192 || canDo16k }) { v -> graph.settings.update { it.copy(outputWidth = v) } }
            }
            Setting(
                "Quality",
                "High takes more care where the phone moved between shots: repeating patterns matched to the right " +
                    "repeat, corrections spread across each photo, straight edges straighter. The full stitch takes longer.",
            ) {
                Segmented(listOf(false, true), s.highQuality, { if (it) "HIGH" else "STD" }, Modifier.width(segmentedWidth(2, 56.dp))) { v ->
                    graph.settings.update { it.copy(highQuality = v) }
                }
            }
        }
        Group("Trying the app") {
            val auto = s.simulatedCamera == null
            val effective = s.simulatedCamera ?: Platform.isVirtualDevice
            Setting(
                "Simulated camera",
                "Captures inside a bundled panorama instead of using the camera: for emulators and trying the app." +
                    if (auto) " Automatic: ${if (effective) "on" else "off"} on this device." else "",
            ) {
                Segmented(listOf(false, true), effective, { if (it) "ON" else "OFF" }, Modifier.width(segmentedWidth(2, 52.dp))) { v ->
                    graph.settings.update { it.copy(simulatedCamera = v) }
                }
            }
        }
        Group("About") {
            Setting("Open-source licenses", "The software OpenNodal is built with.") { ChipButton("Show") { nav.push(Screen.Licenses) } }
        }
        Text("OpenNodal $APP_VERSION", style = Type.label, color = c.muted, modifier = Modifier.padding(start = 6.dp, bottom = 12.dp))
    }
}

@Composable
private fun Group(title: String, content: @Composable () -> Unit) {
    val c = on
    Column(Modifier.fillMaxWidth()) {
        Label(title, Modifier.padding(start = 6.dp, bottom = 8.dp))
        Column(
            Modifier.fillMaxWidth().glass(c, RoundedCornerShape(26.dp)).padding(horizontal = 16.dp, vertical = 6.dp),
        ) { content() }
    }
}

@Composable
private fun Setting(title: String, detail: String, control: @Composable () -> Unit) {
    val c = on
    Column(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(title, style = Type.body, color = c.text, modifier = Modifier.weight(1f))
            control()
        }
        Text(detail, style = Type.bodySmall, color = c.muted)
    }
}
