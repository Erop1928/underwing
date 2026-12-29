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
}
