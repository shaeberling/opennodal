package com.saschah.opennodal.platform

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import com.saschah.opennodal.capture.OrientationSample
import com.saschah.opennodal.capture.PoseFilter
import com.saschah.opennodal.math.Quaternion
import com.saschah.opennodal.math.Vec3
import kotlin.math.atan2

/**
 * Orientation from our own Kalman filter over the calibrated gyroscope and the
 * accelerometer ([PoseFilter]), not GAME_ROTATION_VECTOR: on Pixels that is
 * AOSP's software fusion, whose yaw drifts at the raw gyro bias, or, as soon
 * as anything has the magnetometer on, slides towards the compass for seconds
 * after it starts (measured: 46 deg on a phone lying still).
 *
 * ROTATION_VECTOR (with the magnetometer) runs beside it only to learn where
 * north is: the yaw between the two frames gives north_heading_of_y_deg. It
 * cannot disturb our orientation, which never sees the magnetometer.
 *
 * Sensor timestamps are on the elapsedRealtimeNanos clock, the same one camera
 * frames use when SENSOR_INFO_TIMESTAMP_SOURCE is REALTIME.
 */
class AndroidOrientationSource(context: Context) : OrientationSource, SensorEventListener {
    private val sm = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val game: Sensor? = sm.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
    private val rv: Sensor? = sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
    private val gyro: Sensor? = sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
    private val gyroRaw: Sensor? = sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE_UNCALIBRATED)
    private val accel: Sensor? = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

    /** Raw sensor log for diagnosing drift (sensors.csv in the session). Sensor thread only. */
    @Volatile
    private var log: java.io.BufferedWriter? = null
    private var thread: HandlerThread? = null
    private var listener: ((OrientationSample) -> Unit)? = null
    private val fusion = PoseFilter()
    private var lastFused: Quaternion? = null
    private var lastFusedLogNs = 0L
    private var headings = ArrayList<Double>()

    override val available: Boolean get() = gyro != null && accel != null

    @Volatile
    override var northHeadingOfYDeg: Double? = null
        private set

    override fun start(listener: (OrientationSample) -> Unit) {
        this.listener = listener
        val t = HandlerThread("orientation").also { it.start() }
        thread = t
        val h = Handler(t.looper)
        fusion.reset()
        gyro?.let { sm.registerListener(this, it, GYRO_PERIOD_US, h) }
        accel?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME, h) }
        rv?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME, h) }
    }

    override fun logTo(path: String?) {
        val h = thread?.looper?.let { Handler(it) }
        val open = {
            log?.close()
            // A capture cancelled at once may already be deleted, its directory too.
            log = path?.let {
                runCatching {
                    java.io.File(it).bufferedWriter().also { w ->
                        w.write("sensor,t_ns,v0,v1,v2,v3,v4,v5,accuracy\n")
                    }
                }.getOrNull()
            }
            if (log != null) {
                // Extra streams only while logging, for comparison: the uncalibrated
                // gyro (with the HAL's bias estimate) and the platform's game vector.
                val hh = thread?.looper?.let { Handler(it) }
                for (s in listOfNotNull(gyroRaw, game)) sm.registerListener(this, s, SensorManager.SENSOR_DELAY_GAME, hh)
            }
        }
        if (h != null) h.post { open() } else open()
    }

    override fun stop() {
        log?.let { w -> runCatching { w.close() } }
        log = null
        sm.unregisterListener(this)
        thread?.quitSafely()
        thread = null
        listener = null
    }

    private fun quatOf(values: FloatArray): Quaternion {
        val q = FloatArray(4)
        // q = [w, x, y, z]; device -> world.
        SensorManager.getQuaternionFromVector(q, values)
        return Quaternion(q[0].toDouble(), q[1].toDouble(), q[2].toDouble(), q[3].toDouble()).normalized()
    }

    override fun onSensorChanged(event: SensorEvent) {
        log?.let { w ->
            val name = when (event.sensor.type) {
                Sensor.TYPE_GAME_ROTATION_VECTOR -> "game"
                Sensor.TYPE_ROTATION_VECTOR -> "rv"
                Sensor.TYPE_GYROSCOPE -> "gyro"
                Sensor.TYPE_GYROSCOPE_UNCALIBRATED -> "gyro_uncal"
                Sensor.TYPE_ACCELEROMETER -> "accel"
                else -> "other"
            }
            val sb = StringBuilder(96).append(name).append(',').append(event.timestamp)
            for (i in 0 until 6) sb.append(',').append(if (i < event.values.size) event.values[i] else "")
            sb.append(',').append(event.accuracy).append('\n')
            runCatching { w.write(sb.toString()) }
        }
        when (event.sensor.type) {
            Sensor.TYPE_GYROSCOPE -> {
                val v = event.values
                val q = fusion.onGyro(event.timestamp, v[0].toDouble(), v[1].toDouble(), v[2].toDouble()) ?: return
                lastFused = q
                log?.let { w ->
                    // Our orientation beside the raw streams, at most 100 Hz.
                    if (event.timestamp - lastFusedLogNs >= 9_000_000L) {
                        lastFusedLogNs = event.timestamp
                        runCatching { w.write("fused,${event.timestamp},${q.w},${q.x},${q.y},${q.z},,,${event.accuracy}\n") }
                    }
                }
                listener?.invoke(OrientationSample(event.timestamp, q))
            }
            Sensor.TYPE_ACCELEROMETER -> {
                val v = event.values
                fusion.onAccel(v[0].toDouble(), v[1].toDouble(), v[2].toDouble())
            }
            Sensor.TYPE_ROTATION_VECTOR -> {
                val g = lastFused ?: return
                val m = quatOf(event.values)
                // world_mag_from_world_ours applied to our +Y; magnetic world is X east, Y north.
                val d = m.rotate(g.conjugate().rotate(Vec3.Y))
                val heading = Math.toDegrees(atan2(d.x, d.y))
                headings.add(heading)
                if (headings.size > 30) headings.removeAt(0)
                northHeadingOfYDeg = circularMean(headings)
            }
        }
    }

    private fun circularMean(deg: List<Double>): Double {
        var s = 0.0
        var c = 0.0
        for (d in deg) {
            s += kotlin.math.sin(Math.toRadians(d))
            c += kotlin.math.cos(Math.toRadians(d))
        }
        val m = Math.toDegrees(atan2(s, c))
        return if (m < 0) m + 360 else m
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    private companion object {
        /** 200 Hz: plenty for integration, and the rate AOSP's own fusion asks for. */
        const val GYRO_PERIOD_US = 5_000
    }
}
