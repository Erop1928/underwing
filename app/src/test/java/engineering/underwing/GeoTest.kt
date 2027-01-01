package engineering.underwing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import kotlin.math.pow

class GeoTest {
    private val nrt = LatLon(35.7647, 140.3864)
    private val icn = LatLon(37.4691, 126.4505)

    @Test fun distances() {
        assertEquals(1260e3, distance(nrt, icn), 15e3)
        val p = destination(nrt, 300.0, 500e3)
        assertEquals(500e3, distance(nrt, p), 1.0)
        assertEquals(300.0, bearing(nrt, p), 1e-6)
    }

    @Test fun acrossTheDateLine() {
        val a = LatLon(60.0, 179.5)
        val p = destination(a, 90.0, 100e3)
        assertTrue(p.lon < -178)
        assertEquals(100e3, distance(a, p), 1.0)
    }

    @Test fun groundDropsWithDistance() {
        val a = LatLon(35.0, 139.0)
        val p = destination(a, 90.0, 200e3)
        val v = FloatArray(3)
        Enu(a.lat, a.lon, 10000.0).to(p.lat, p.lon, 0.0, v)
        assertEquals(200e3, v[0].toDouble(), 1200.0)
        assertEquals(-10000 - 200e3.pow(2) * .87 / (2 * EARTH_R), v[2].toDouble(), 60.0)
    }

    @Test fun mercatorRoundTrip() {
        assertEquals(55.5, mercLat(mercY(55.5)), 1e-9)
        assertEquals(-120.0, mercLon(mercX(-120.0)), 1e-9)
    }

    /** Moscow, 6 January: the Sun sets at about 16:15 local time. */
    @Test fun sunsetInMoscow() {
        val noon = Instant.parse("2027-01-06T09:00:00Z").toEpochMilli()
        val set = (0 until 600).first { sunAltitude(LatLon(55.75, 37.62), noon + it * 60000L) < -.83 }
        assertEquals(255.0, set.toDouble(), 8.0)
    }

    @Test fun descriptionsAreWholeSentences() {
        assertEquals(
            "Чжанцзякоу — городской округ в провинции Хэбэй. Население около 4 млн человек.",
            tidy("Чжанцзяко́у (кит. трад. 張家口, монг. (Калган)) — городской округ в провинции Хэбэй. Население около 4 млн человек. Город стоит на..."),
        )
    }

    /** Without a gyroscope: the tilt is kept, the camera has azimuth 0, the axes stay perpendicular. */
    @Test fun attitudeFromTheAccelerometer() {
        for (a in listOf(floatArrayOf(-1.04f, 7.67f, 5.9f), floatArrayOf(0f, 9.8f, 0f), floatArrayOf(9.8f, .1f, -1f), floatArrayOf(-9f, 0f, 3f), floatArrayOf(.1f, .2f, 9.8f), floatArrayOf(1f, -9f, 2f), floatArrayOf(0f, .5f, -9.8f))) {
            val (x, y, z, w) = leveled(a[0], a[1], a[2])!!
            val n = kotlin.math.sqrt(a[0] * a[0] + a[1] * a[1] + a[2] * a[2])
            assertEquals(1f, x * x + y * y + z * z + w * w, 1e-4f)
            // The third row of the matrix is the vertical in the device's axes.
            assertEquals(a[0] / n, 2 * (x * z - y * w), 1e-3f)
            assertEquals(a[1] / n, 2 * (y * z + x * w), 1e-3f)
            assertEquals(a[2] / n, 1 - 2 * (x * x + y * y), 1e-3f)
            val flat = kotlin.math.hypot(a[0], a[1]) / n <= .15f
            val east = if (flat) 2 * (x * y - z * w) else -2 * (x * z + y * w)
            val north = if (flat) 1 - 2 * (x * x + z * z) else -2 * (y * z - x * w)
            assertEquals(0f, east, 1e-3f)
            assertTrue(north > 0)
        }
        assertEquals(null, leveled(0f, .1f, 0f))
    }

    /** Two readings around a reset seen in the emulator; the camera did not move, its azimuth jumped by 89 degrees. */
    @Test fun sensorResetIsNotATurn() {
        val a = floatArrayOf(.4847f, -.4731f, -.5138f, .5266f)
        val b = floatArrayOf(.6774f, -.0045f, -.0047f, .7356f)
        fun raw(q: FloatArray) = deg(kotlin.math.atan2(-2.0 * (q[0] * q[2] + q[1] * q[3]), -2.0 * (q[1] * q[2] - q[0] * q[3])))
        val shift = referenceShift(a, b, 300.0)!!
        assertEquals(0.0, wrap180(raw(b) + shift - raw(a)), .5)
        assertTrue(kotlin.math.abs(shift) > 80)
        assertEquals(null, referenceShift(a, b, 5000.0)) // after a long sleep
        // A quick but possible turn of the hand, 6 degrees in 20 ms, and a tilt.
        fun turn(deg: Double, axis: Int) = FloatArray(4).also { it[axis] = kotlin.math.sin(rad(deg / 2)).toFloat(); it[3] = kotlin.math.cos(rad(deg / 2)).toFloat() }
        val still = floatArrayOf(0f, 0f, 0f, 1f)
        assertEquals(null, referenceShift(still, turn(6.0, 2), 20.0))
        assertEquals(null, referenceShift(still, turn(40.0, 2), 150.0))
        assertEquals(null, referenceShift(still, turn(60.0, 0), 20.0))
    }
}
