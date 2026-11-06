package com.saschah.opensphere.platform

import androidx.compose.ui.window.ComposeUIViewController
import com.saschah.opensphere.ui.OpenSphereApp
import platform.Foundation.NSProcessInfo
import platform.UIKit.UIViewController

/**
 * The iOS host: one Compose view controller. Launch arguments mirror Android's
 * intent extras, so the simulator can be driven from the command line:
 *
 *   xcrun simctl launch booted com.saschah.opensphere --autopilot [--preview-only] [--simulated=false] [--sim-drift=4]
 */
fun MainViewController(): UIViewController {
    val args = NSProcessInfo.processInfo.arguments.map { it.toString() }
    val options = LaunchOptions(
        autopilot = "--autopilot" in args,
        simulated = when {
            "--simulated=false" in args -> false
            "--simulated=true" in args || "--simulated" in args -> true
            else -> null
        },
        previewOnly = "--preview-only" in args,
        simDriftDegPerS = args.firstOrNull { it.startsWith("--sim-drift=") }?.substringAfter('=')?.toDoubleOrNull() ?: 0.0,
    )
    return ComposeUIViewController { OpenSphereApp(options) }
}
