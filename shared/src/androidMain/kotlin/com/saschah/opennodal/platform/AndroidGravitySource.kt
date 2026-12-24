package com.saschah.opennodal.platform

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.display.DisplayManager
import android.view.Display
import android.view.Surface
import androidx.compose.ui.geometry.Offset

/** The system's own gravity estimate (the raw accelerometer where there is none). */
class AndroidGravitySource(context: Context) : GravitySource, SensorEventListener {
    private val sm = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val displays = context.getSystemService(DisplayManager::class.java)
    private val sensor = sm.getDefaultSensor(Sensor.TYPE_GRAVITY) ?: sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

    @Volatile
    override var up: Offset? = null
        private set

    // Display.rotation counts how far the contents are turned against the phone's own turn.
    override fun quarterTurns(): Int = displays?.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: Surface.ROTATION_0

    override fun start() {
        sensor?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
    }

    override fun stop() = sm.unregisterListener(this)

    override fun onSensorChanged(e: SensorEvent) {
        // At rest the sensor reads +g along whichever way is up.
        up = Offset(e.values[0], e.values[1]) / SensorManager.GRAVITY_EARTH
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
}
