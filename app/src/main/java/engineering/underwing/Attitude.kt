package engineering.underwing

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlin.math.*

/**
 * Where the camera looks. The magnetometer lies inside an aluminium cabin, so only gyroscope + accelerometer are used
 * (GAME_ROTATION_VECTOR): tilt is absolute, the heading has an unknown constant [yawOffset] found from the GPS track
 * and the window side, then corrected by dragging.
 */
class Attitude(context: Context) : SensorEventListener {
    private val sm = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val sensor: Sensor? = sm.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
    private var users = 0
    private val r = FloatArray(9)

    val available get() = sensor != null
    @Volatile var quaternion = floatArrayOf(0f, 0f, 0f, 1f); private set
    @Volatile var yawOffset: Double? = null
    /** Radians; a positive one lifts the labels. */
    @Volatile var pitchOffset = 0.0

    fun start() { if (users++ == 0 && sensor != null) sm.registerListener(this, sensor, SensorManager.SENSOR_DELAY_GAME) }
    fun stop() { if (--users <= 0) { users = 0; sm.unregisterListener(this) } }

    override fun onSensorChanged(e: SensorEvent) {
        val v = e.values
        val w = if (v.size > 3) v[3] else sqrt(max(0f, 1 - v[0] * v[0] - v[1] * v[1] - v[2] * v[2]))
        quaternion = floatArrayOf(v[0], v[1], v[2], w)
    }
    override fun onAccuracyChanged(s: Sensor?, a: Int) {}

    /** Camera azimuth in the sensor's own frame. Works in any grip; uses the screen's up edge when looking straight down. */
    private fun rawAzimuth(): Double {
        SensorManager.getRotationMatrixFromVector(r, quaternion)
        val fx = -r[2].toDouble(); val fy = -r[5].toDouble()
        return if (hypot(fx, fy) > .15) deg(atan2(fx, fy)) else deg(atan2(r[1].toDouble(), r[4].toDouble()))
    }

    fun azimuth(): Double? = yawOffset?.let { wrap360(rawAzimuth() + it) }

    fun calibrate(trueAzimuth: Double) { yawOffset = wrap180(trueAzimuth - rawAzimuth()); pitchOffset = 0.0 }

    /** Row-major matrix taking true east-north-up vectors to device axes (x right, y up, z to the viewer). */
    fun viewMatrix(out: FloatArray): Boolean {
        val yaw = rad(yawOffset ?: return false)
        val q = quaternion
        val m = FloatArray(9); SensorManager.getRotationMatrixFromVector(m, q)
        val c = cos(yaw).toFloat(); val s = sin(yaw).toFloat()
        // true azimuth = raw + yaw, so rotate the vector back by yaw, then apply the transposed attitude.
        for (i in 0..2) {
            val a = m[i]; val b = m[3 + i]; val u = m[6 + i]
            out[3 * i] = a * c + b * s; out[3 * i + 1] = -a * s + b * c; out[3 * i + 2] = u
        }
        if (pitchOffset != 0.0) {
            val pc = cos(pitchOffset).toFloat(); val ps = sin(pitchOffset).toFloat()
            for (k in 0..2) { val y = out[3 + k]; val z = out[6 + k]; out[3 + k] = y * pc - z * ps; out[6 + k] = y * ps + z * pc }
        }
        return true
    }
}
