package com.saschah.opensphere.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import com.saschah.opensphere.APP_VERSION
import com.saschah.opensphere.platform.decodeImageFile
import com.saschah.opensphere.session.SessionInfo
import com.saschah.opensphere.session.exists
import com.saschah.opensphere.stitch.StitchJobs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
fun HomeScreen(graph: AppGraph, nav: Navigator) {
    var sessions by remember { mutableStateOf<List<SessionInfo>>(emptyList()) }
    var refresh by remember { mutableStateOf(0) }
    LaunchedEffect(refresh) {
        sessions = withContext(Dispatchers.Default) { graph.store.list() }
    }
    Column(Modifier.fillMaxSize().safeDrawingPadding().padding(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("OpenSphere", style = MaterialTheme.typography.headlineMedium)
                Text("360° photo spheres, stitched on this phone", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f))
            }
            TextButton(onClick = { nav.push(Screen.Settings) }) { Text("Settings") }
        }
        Spacer(Modifier.height(16.dp))
        Button(onClick = { nav.push(Screen.Capture()) }, modifier = Modifier.fillMaxWidth().height(56.dp),
            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF81C784), contentColor = Color(0xFF0B3D17))) {
            Text("New photo sphere")
        }
        Spacer(Modifier.height(16.dp))
        if (sessions.isEmpty()) {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Text("No spheres yet. Stand in one spot and turn the phone around its camera.",
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f))
            }
        } else {
            LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                items(sessions, key = { it.id }) { s ->
                    SessionCard(graph, s, nav, onDelete = {
                        graph.store.delete(s.id)
                        refresh++
                    })
                }
            }
        }
        Text("OpenSphere $APP_VERSION", style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.4f), modifier = Modifier.padding(top = 8.dp))
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SessionCard(graph: AppGraph, s: SessionInfo, nav: Navigator, onDelete: () -> Unit) {
    var exporting by remember { mutableStateOf(false) }
    if (exporting) ExportDialog(graph, s) { exporting = false }
    val hasPano = s.panoPath.exists() || s.previewPath.exists()
    val thumb by produceState<ImageBitmap?>(null, s.id) {
        value = withContext(Dispatchers.Default) {
            val p = listOf(s.previewPath, s.panoPath).firstOrNull { it.exists() }?.toString()
                ?: s.session.frames.firstOrNull()?.let { (s.dir / it.file).toString() }
            p?.let { decodeImageFile(it, 512) }
        }
    }
    val running = StitchJobs.current?.let { it.sessionId == s.id && it.running } == true
    val stitchedWith by produceState<String?>(null, s.id, hasPano, running) {
        value = withContext(Dispatchers.Default) { graph.store.stitchedWith(s) }
    }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp)) {
            Box(
                Modifier.fillMaxWidth().aspectRatio(2f).clip(RoundedCornerShape(6.dp)).background(Color(0xFF222831))
                    .clickable(enabled = hasPano) { nav.push(Screen.Viewer(s.id)) }
            ) {
                thumb?.let { Image(it, null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize()) }
            }
            Spacer(Modifier.height(8.dp))
            Text(s.id, style = MaterialTheme.typography.titleSmall)
            val sim = if (s.session.device.simulated) " · simulated" else ""
            val state = when {
                running -> " · stitching"
                hasPano -> " · stitched" + (stitchedWith?.let { " with ${it.removePrefix("OpenSphere ")}" } ?: "")
                else -> ""
            }
            Text("${s.session.frames.size} frames$sim$state", style = MaterialTheme.typography.bodySmall)
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                TextButton(onClick = { nav.push(Screen.Viewer(s.id)) }, enabled = hasPano) { Text("View") }
                TextButton(onClick = { nav.push(Screen.Frames(s.id)) }, enabled = s.session.frames.isNotEmpty()) { Text("Photos") }
                TextButton(onClick = { nav.push(Screen.Capture(s.id)) }) { Text("Continue") }
                TextButton(onClick = { nav.push(Screen.Stitch(s.id)) }, enabled = s.session.frames.size >= 2) { Text("Stitch") }
                TextButton(onClick = { exporting = true }, enabled = !running) { Text("Export") }
                TextButton(onClick = onDelete, enabled = !running) { Text("Delete") }
            }
        }
    }
}
