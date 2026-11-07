package com.saschah.opensphere.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.backhandler.BackHandler
import androidx.compose.ui.graphics.Color
import com.saschah.opensphere.core.StitchCore
import com.saschah.opensphere.core.platformStitchCore
import com.saschah.opensphere.platform.LaunchOptions
import com.saschah.opensphere.platform.Platform
import com.saschah.opensphere.session.SessionStore
import com.saschah.opensphere.settings.SettingsStore

/** Everything the screens share, made once per process. */
class AppGraph(
    val core: StitchCore = platformStitchCore(),
    val store: SessionStore = SessionStore(Platform.appDataDir() / "sessions"),
    val settings: SettingsStore = SettingsStore(Platform.appDataDir() / "settings.json"),
) {
    companion object {
        val instance: AppGraph by lazy { AppGraph() }
    }
}

sealed interface Screen {
    data object Home : Screen
    data class Capture(val sessionId: String? = null, val retakeTargets: List<Int>? = null) : Screen
    /**
     * [visit] tells one trip to the stitch screen from another: the visit's stitch starts once, so
     * coming back from the viewer shows it rather than stitching again.
     */
    data class Stitch(val sessionId: String, val visit: Long = nextVisit()) : Screen
    data class Viewer(val sessionId: String) : Screen
    /** The session's own photos, as the camera took them. */
    data class Frames(val sessionId: String) : Screen
    data object Settings : Screen

    companion object {
        private var visits = 0L
        fun nextVisit(): Long = ++visits
    }
}

/** The navigation the screens get. */
class Navigator(private val get: () -> List<Screen>, private val set: (List<Screen>) -> Unit) {
    fun push(s: Screen) = set(get() + s)
    fun replace(s: Screen) = set(get().dropLast(1) + s)
    fun back() {
        val st = get()
        if (st.size > 1) set(st.dropLast(1))
    }
    fun home() = set(listOf(Screen.Home))
}

private val Scheme = darkColorScheme(
    primary = Color(0xFF7DB4FF),
    secondary = Color(0xFF8BD9A6),
    background = Color(0xFF0E1116),
    surface = Color(0xFF161A21),
)

/** The whole app, shared by Android and iOS. */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
fun OpenSphereApp(launch: LaunchOptions = LaunchOptions()) {
    val graph = remember { AppGraph.instance }
    var stack by remember {
        mutableStateOf<List<Screen>>(
            if (launch.autopilot) listOf(Screen.Home, Screen.Capture()) else listOf(Screen.Home)
        )
    }
    val nav = remember { Navigator({ stack }, { stack = it }) }
    @Suppress("UNUSED_VARIABLE") val dark = isSystemInDarkTheme()
    MaterialTheme(colorScheme = Scheme) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            BackHandler(enabled = stack.size > 1) { nav.back() }
            when (val s = stack.last()) {
                Screen.Home -> HomeScreen(graph, nav)
                is Screen.Capture -> CaptureScreen(graph, nav, s, launch)
                is Screen.Stitch -> StitchScreen(graph, nav, s.sessionId, s.visit, launch)
                is Screen.Viewer -> ViewerScreen(graph, nav, s.sessionId, autoSave = launch.autopilot)
                is Screen.Frames -> FramesScreen(graph, nav, s.sessionId)
                Screen.Settings -> SettingsScreen(graph, nav)
            }
        }
    }
}
