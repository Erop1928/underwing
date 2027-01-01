package engineering.underwing

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlin.math.*

/**
 * Where the camera looks. The magnetometer lies inside an aluminium cabin, so only gyroscope + accelerometer are used
 * (GAME_ROTATION_VECTOR): tilt is absolute, the heading has an unknown constant [yawOffset] found from the GPS track
 * and the window side, then corrected by dragging.
 *
 * A phone's gyroscope can fall silent until a reboot (seen on a real ride). Then the tilt comes from the accelerometer
 * alone, and the camera is taken to keep its angle to the direction of travel, see [course]. The compass is no way out:
 * in the train its field jumped between 25 and 171 microtesla.
 */
class Attitude(context: Context) : SensorEventListener {
    private val sm = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val sensor: Sensor? = sm.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
    private var users = 0
    private val weight: Sensor? = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    private val g = FloatArray(3)
    private var gyroAt = 0L
    private var weightAt = 0L
    private var retryAt = 0L
    private var turnedAt = 0L
    private var lastTrack: Double? = null

    val available get() = sensor != null || weight != null
    /** No gyroscope data: turning the phone sideways goes unnoticed. */
    var silent by mutableStateOf(false); private set
    @Volatile var quaternion = floatArrayOf(0f, 0f, 0f, 1f); private set
    @Volatile var yawOffset: Double? = null
    /** Radians; a positive one lifts the labels. */
    @Volatile var pitchOffset = 0.0

    fun start() {
        if (users++ > 0) return
        gyroAt = SystemClock.elapsedRealtime(); weightAt = 0; turnedAt = 0
        for (x in listOf(sensor, weight)) if (x != null) sm.registerListener(this, x, SensorManager.SENSOR_DELAY_GAME)
    }
    fun stop() { if (--users <= 0) { users = 0; sm.unregisterListener(this) } }

    override fun onSensorChanged(e: SensorEvent) {
        val v = e.values
        val now = SystemClock.elapsedRealtime()
        if (e.sensor.type == Sensor.TYPE_ACCELEROMETER) return weigh(v, now)
        gyroAt = now
        val w = if (v.size > 3) v[3] else sqrt(max(0f, 1 - v[0] * v[0] - v[1] * v[1] - v[2] * v[2]))
        val q = floatArrayOf(v[0], v[1], v[2], w)
        if (silent) { silent = false; swap(q) } else {
            val reset = if (turnedAt > 0) referenceShift(quaternion, q, (e.timestamp - turnedAt) / 1e6) else null
            if (reset != null) yawOffset = yawOffset?.let { wrap180(it + reset) }
            quaternion = q
        }
        turnedAt = e.timestamp
    }

    private fun weigh(v: FloatArray, now: Long) {
        val gap = now - weightAt
        // Sensors also pause together, as when the phone sleeps: that says nothing about the gyroscope.
        if (gap > 500) { gyroAt = now; v.copyInto(g, 0, 0, 3) }
        weightAt = now
        val k = min(1f, gap / 400f)
        for (i in 0..2) g[i] += (v[i] - g[i]) * k
        if (now - gyroAt < 1500) return
        val q = leveled(g[0], g[1], g[2]) ?: return
        if (!silent) { silent = true; retryAt = now; swap(q) } else quaternion = q
        if (sensor != null && now - retryAt > 15_000) {
            retryAt = now
            sm.unregisterListener(this, sensor); sm.registerListener(this, sensor, SensorManager.SENSOR_DELAY_GAME)
        }
    }

    /** Changes the source of the attitude, keeping the azimuth. */
    private fun swap(q: FloatArray) {
        val az = azimuth()
        quaternion = q
        if (az != null) yawOffset = wrap180(az - rawAzimuth())
    }

    /** The direction of travel. Without a gyroscope the camera turns with the vehicle. */
    fun course(track: Double?) {
        val turn = wrap180((track ?: return) - (lastTrack ?: track))
        lastTrack = track
        // A reversal is no turn: the window stays where it was.
        if (silent && abs(turn) < 90) yawOffset?.let { yawOffset = wrap180(it + turn) }
    }

    override fun onAccuracyChanged(s: Sensor?, a: Int) {}

    /** Camera azimuth in the sensor's own frame. Works in any grip; uses the screen's up edge when looking straight down. */
    private fun rawAzimuth(): Double {
        val r = FloatArray(9); SensorManager.getRotationMatrixFromVector(r, quaternion)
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

/**
 * The sensor may start its heading anew in the middle of a flight. That looks like a turn about the vertical alone,
 * too fast for a hand or after missed readings. Returns the degrees to add to the heading offset, null for a real movement.
 */
fun referenceShift(old: FloatArray, new: FloatArray, gapMs: Double): Double? {
    if (gapMs <= 0 || gapMs > 2000) return null // after a long sleep the phone may really have been turned
    // The turn between the readings in the world frame: new * inverse(old).
    val x = -new[3] * old[0] + new[0] * old[3] - new[1] * old[2] + new[2] * old[1]
    val y = -new[3] * old[1] + new[1] * old[3] - new[2] * old[0] + new[0] * old[2]
    val z = -new[3] * old[2] + new[2] * old[3] - new[0] * old[1] + new[1] * old[0]
    val w = new[3] * old[3] + new[0] * old[0] + new[1] * old[1] + new[2] * old[2]
    val twist = wrap180(2 * deg(atan2(z.toDouble(), w.toDouble())))
    val tilt = 2 * deg(asin(min(1.0, hypot(x.toDouble(), y.toDouble()))))
    if (abs(twist) < 15 || tilt > 4) return null
    return if (gapMs > 200 || abs(twist) / gapMs * 1000 > 500) twist else null
}

/**
 * The attitude (x, y, z, w) of a phone with this accelerometer reading whose camera has azimuth 0, or null in free fall.
 * Looking straight up or down, the screen's upper edge has azimuth 0.
 */
fun leveled(ax: Float, ay: Float, az: Float): FloatArray? {
    val n = sqrt(ax * ax + ay * ay + az * az)
    if (n < 3) return null
    val u = floatArrayOf(ax / n, ay / n, az / n)
    // The camera looks along -z; its horizontal part is the north axis.
    val steep = hypot(u[0], u[1]) <= .15f
    val f = if (steep) floatArrayOf(0f, 1f, 0f) else floatArrayOf(0f, 0f, -1f)
    val d = f[0] * u[0] + f[1] * u[1] + f[2] * u[2]
    for (i in 0..2) f[i] -= d * u[i]
    val l = sqrt(f[0] * f[0] + f[1] * f[1] + f[2] * f[2])
    for (i in 0..2) f[i] /= l
    val e = floatArrayOf(f[1] * u[2] - f[2] * u[1], f[2] * u[0] - f[0] * u[2], f[0] * u[1] - f[1] * u[0])
    // Rows e, f, u take the device's axes to east-north-up; the largest component is found first for precision.
    val m = arrayOf(e, f, u)
    val t = e[0] + f[1] + u[2]
    val q = FloatArray(4)
    if (t > 0) {
        val s = 2 * sqrt(1 + t)
        q[3] = s / 4; q[0] = (u[1] - f[2]) / s; q[1] = (e[2] - u[0]) / s; q[2] = (f[0] - e[1]) / s
    } else {
        val i = (0..2).maxBy { m[it][it] }; val j = (i + 1) % 3; val k = (i + 2) % 3
        val s = 2 * sqrt(max(1e-9f, 1 + m[i][i] - m[j][j] - m[k][k]))
        q[i] = s / 4; q[3] = (m[k][j] - m[j][k]) / s; q[j] = (m[j][i] + m[i][j]) / s; q[k] = (m[k][i] + m[i][k]) / s
    }
    return q
}
