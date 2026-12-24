package com.saschah.opennodal.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.backhandler.BackHandler
import com.saschah.opennodal.core.StitchCore
import com.saschah.opennodal.core.platformStitchCore
import com.saschah.opennodal.platform.LaunchOptions
import com.saschah.opennodal.platform.Platform
import com.saschah.opennodal.platform.StatusBarIcons
import com.saschah.opennodal.session.SessionStore
import com.saschah.opennodal.settings.SettingsStore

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
    /** A new sphere. A sphere is never continued: Done stitches what it has. */
    data object Capture : Screen
    /**
     * [stitchVisit] is set when the viewer is opened to stitch (from Done): the visit's stitch
     * starts once, so coming back to the viewer from Photos does not stitch again.
     */
    data class Viewer(val sessionId: String, val stitchVisit: Long? = null) : Screen
    /** The session's own photos, as the camera took them. */
    data class Frames(val sessionId: String) : Screen
    data object Settings : Screen
    data object Licenses : Screen
    data class LicenseText(val name: String) : Screen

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

/** For shared-element transitions between screens: a gallery card grows into the viewer. */
@OptIn(ExperimentalSharedTransitionApi::class)
val LocalSharedScope = compositionLocalOf<SharedTransitionScope?> { null }
val LocalScreenScope = compositionLocalOf<AnimatedVisibilityScope?> { null }

/** The whole app, shared by Android and iOS. */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class, ExperimentalSharedTransitionApi::class)
@Composable
fun OpenNodalApp(launch: LaunchOptions = LaunchOptions()) {
    val graph = remember { AppGraph.instance }
    var stack by remember {
        mutableStateOf<List<Screen>>(if (launch.autopilot) listOf(Screen.Home, Screen.Capture) else listOf(Screen.Home))
    }
    val nav = remember { Navigator({ stack }, { stack = it }) }
    OnTheme {
        val c = on
        Box(Modifier.fillMaxSize().background(c.background)) {
            BackHandler(enabled = stack.size > 1) { nav.back() }
            // The camera and the viewer are dark in either theme.
            StatusBarIcons(light = c.dark || stack.last() is Screen.Capture || stack.last() is Screen.Viewer)
            SharedTransitionLayout {
                AnimatedContent(
                    targetState = stack,
                    contentKey = { it.last() },
                    transitionSpec = {
                        val forward = targetState.size >= initialState.size
                        val into = targetState.last()
                        val from = initialState.last()
                        when {
                            // The camera opens with its own iris; the sphere grows out of its card.
                            into is Screen.Capture || from is Screen.Capture ->
                                fadeIn(tween(220)) togetherWith fadeOut(tween(220))
                            forward ->
                                (fadeIn(tween(260, delayMillis = 40)) + scaleIn(Motion.settled(), initialScale = 0.94f)) togetherWith
                                    (fadeOut(tween(200)) + scaleOut(Motion.settled(), targetScale = 1.04f))
                            else ->
                                (fadeIn(tween(260, delayMillis = 40)) + scaleIn(Motion.settled(), initialScale = 1.04f)) togetherWith
                                    (fadeOut(tween(200)) + scaleOut(Motion.settled(), targetScale = 0.94f))
                        }
                    },
                    label = "screens",
                ) { st ->
                    CompositionLocalProvider(LocalSharedScope provides this@SharedTransitionLayout, LocalScreenScope provides this) {
                        when (val s = st.last()) {
                            Screen.Home -> HomeScreen(graph, nav)
                            Screen.Capture -> CaptureScreen(graph, nav, launch)
                            is Screen.Viewer -> ViewerScreen(graph, nav, s, launch)
                            is Screen.Frames -> FramesScreen(graph, nav, s.sessionId)
                            Screen.Settings -> SettingsScreen(graph, nav)
                            Screen.Licenses -> LicensesScreen(nav)
                            is Screen.LicenseText -> LicenseTextScreen(nav, s.name)
                        }
                    }
                }
            }
        }
    }
}
