package com.saschah.opensphere.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.saschah.opensphere.platform.Platform

@Composable
fun SettingsScreen(graph: AppGraph, nav: Navigator) {
    val s by graph.settings.settings.collectAsState()
    // 16K needs roughly 4x the memory of 8K; only offer it where that is comfortable.
    val canDo16k = Platform.totalMemoryBytes() >= 7L * 1024 * 1024 * 1024
    Column(
        Modifier.fillMaxSize().safeDrawingPadding().padding(20.dp).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { nav.back() }) { Text("Back") }
            Text("Settings", style = MaterialTheme.typography.headlineSmall)
        }
        SettingRow(
            "Unlock exposure",
            "Off (recommended): exposure, white balance and focus are locked at the first shot, so brightness and colour " +
                "do not shift across the sphere; undoing the first shot unlocks them again. On: exposure follows each shot. " +
                "That can keep more of a high-contrast room, but makes stitching and evening out brightness harder. " +
                "White balance and focus stay locked either way.",
        ) {
            Switch(s.adaptiveExposure, onCheckedChange = { v -> graph.settings.update { it.copy(adaptiveExposure = v) } })
        }
        SettingRow("Output resolution", if (canDo16k) "16K needs a phone with 8 GB of memory or more." else "This device has too little memory for 16K.") {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(s.outputWidth == 8192, onClick = { graph.settings.update { it.copy(outputWidth = 8192) } }, label = { Text("8K") })
                FilterChip(s.outputWidth == 16384, enabled = canDo16k,
                    onClick = { graph.settings.update { it.copy(outputWidth = 16384) } }, label = { Text("16K") })
            }
        }
        SettingRow(
            "High quality stitching",
            "Takes more care where the phone moved between shots (near things shifted against far ones): repeating " +
                "patterns are matched to the right repeat, each photo's correction is spread across the whole photo " +
                "instead of bent in at the seam, and what is left is corrected in a second pass. Straight edges stay " +
                "straighter. The full-resolution stitch takes longer; the preview is unchanged.",
        ) {
            Switch(s.highQuality, onCheckedChange = { v -> graph.settings.update { it.copy(highQuality = v) } })
        }
        val auto = s.simulatedCamera == null
        val effective = s.simulatedCamera ?: Platform.isVirtualDevice
        SettingRow("Simulated camera", "Captures inside a bundled panorama instead of using the camera — for emulators and trying the app." +
            if (auto) " (automatic: ${if (effective) "on" else "off"} on this device)" else "") {
            Switch(effective, onCheckedChange = { v -> graph.settings.update { it.copy(simulatedCamera = v) } })
        }
        SettingRow("Overlap", "How much neighbouring shots overlap. More overlap means more shots and safer stitching.") {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (o in listOf(0.25, 0.3, 0.4)) {
                    FilterChip(kotlin.math.abs(s.overlap - o) < 1e-6, onClick = { graph.settings.update { it.copy(overlap = o) } },
                        label = { Text("${(o * 100).toInt()} %") })
                }
            }
        }
        SettingRow("Nadir shots", "Shots straight down. Skip them for a partial sphere.") {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (n in 0..2) FilterChip(s.nadirShots == n, onClick = { graph.settings.update { it.copy(nadirShots = n) } }, label = { Text("$n") })
            }
        }
    }
}

@Composable
private fun SettingRow(title: String, detail: String, control: @Composable () -> Unit) {
    Column(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            control()
        }
        Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f))
    }
}
