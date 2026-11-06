package com.saschah.opensphere.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.saschah.opensphere.platform.Platform
import com.saschah.opensphere.platform.shareFile
import com.saschah.opensphere.session.SessionExport
import com.saschah.opensphere.session.SessionInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Packs a session into one .zip and opens the share sheet: the way to get a
 * capture off the phone for diagnosis without a cable.
 */
@Composable
fun ExportDialog(graph: AppGraph, s: SessionInfo, onDismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    var progress by remember { mutableStateOf<Double?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    val sizes by produceState<Map<SessionExport.Kind, Long>?>(null, s.id) {
        value = withContext(Dispatchers.Default) { runCatching { SessionExport.estimateBytes(s) }.getOrNull() }
    }

    fun start(kind: SessionExport.Kind) {
        error = null
        progress = 0.0
        scope.launch {
            val result = withContext(Dispatchers.Default) {
                runCatching {
                    SessionExport.export(s, kind, Platform.cacheDir() / "exports", graph.core.version) { f ->
                        progress = f
                    }
                }
            }
            result.onSuccess { zip ->
                progress = null
                shareFile(zip.toString(), "application/zip", "Send capture ${s.id}")
                onDismiss()
            }.onFailure { e ->
                Platform.log("Export", "export failed: $e")
                progress = null
                error = "Export failed: ${e.message ?: e.toString()}"
            }
        }
    }

    AlertDialog(
        onDismissRequest = { if (progress == null) onDismiss() },
        title = { Text("Export ${s.id}") },
        text = {
            Column {
                Text(
                    "One .zip with the photos, the motion-sensor and app logs, the stitch reports and the " +
                        "phone's camera and sensor details, for diagnosing this capture. Share it from the next screen.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Spacer(Modifier.height(16.dp))
                val p = progress
                if (p != null) {
                    Text("Packing…", style = MaterialTheme.typography.bodySmall)
                    Spacer(Modifier.height(8.dp))
                    LinearProgressIndicator(progress = { p.toFloat() }, modifier = Modifier.fillMaxWidth())
                } else {
                    for (kind in SessionExport.Kind.entries) {
                        val size = sizes?.get(kind)?.let { " · about ${megabytes(it)}" } ?: ""
                        val what = when (kind) {
                            SessionExport.Kind.SMALL -> "photos at ${SessionExport.SMALL_FRAME_DIM} px"
                            SessionExport.Kind.FULL -> "photos as taken, and the panorama"
                        }
                        OutlinedButton(onClick = { start(kind) }, modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                            Column(Modifier.fillMaxWidth()) {
                                Text(kind.label, style = MaterialTheme.typography.titleSmall)
                                Text(what + size, style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
                error?.let {
                    Spacer(Modifier.height(8.dp))
                    Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = progress == null) { Text("Cancel") }
        },
    )
}

private fun megabytes(bytes: Long): String {
    val mb = bytes / 1_000_000.0
    return if (mb < 10) "${(mb * 10).toInt() / 10.0} MB" else "${mb.toInt()} MB"
}
