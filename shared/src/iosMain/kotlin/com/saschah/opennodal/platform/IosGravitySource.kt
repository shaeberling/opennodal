package com.saschah.opennodal.platform

import androidx.compose.ui.geometry.Offset
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.useContents
import platform.CoreMotion.CMMotionManager

/** CoreMotion's gravity, read when asked. */
@OptIn(ExperimentalForeignApi::class)
class IosGravitySource : GravitySource {
    private val motion = CMMotionManager()

    // CoreMotion's gravity points down.
    override val up: Offset? get() = motion.deviceMotion?.gravity?.useContents { Offset(-x.toFloat(), -y.toFloat()) }

    // The app is portrait only (Info.plist).
    override fun quarterTurns(): Int = 0

    override fun start() {
        if (!motion.deviceMotionAvailable) return
        motion.deviceMotionUpdateInterval = 1.0 / 60.0
        motion.startDeviceMotionUpdates()
    }

    override fun stop() = motion.stopDeviceMotionUpdates()
}
