package com.saschah.opensphere

import android.os.Bundle
import android.view.WindowManager
import androidx.appcompat.app.AppCompatActivity
import com.saschah.opensphere.platform.LaunchOptions
import com.saschah.opensphere.platform.openSphereAppView

/**
 * The app. Everything it draws is the shared Compose UI; this is a window and
 * the launch options adb can pass:
 *
 *   adb shell am start -n com.saschah.opensphere/.MainActivity --ez autopilot true [--ef sim_drift 4]
 *   adb shell am start -n com.saschah.opensphere/.MainActivity --ez simulated false
 */
class MainActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val options = LaunchOptions(
            autopilot = intent.getBooleanExtra("autopilot", false),
            simulated = if (intent.hasExtra("simulated")) intent.getBooleanExtra("simulated", true) else null,
            previewOnly = intent.getBooleanExtra("preview_only", false),
            simDriftDegPerS = intent.getFloatExtra("sim_drift", 0f).toDouble(),
        )
        setContentView(openSphereAppView(this, options))
    }
}
