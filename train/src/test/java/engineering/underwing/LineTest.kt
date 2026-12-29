package engineering.underwing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataInputStream
import java.io.File
import java.util.zip.GZIPInputStream
import kotlin.math.atan2
import kotlin.math.tan

/** Runs on the real data of the app. */
class LineTest {
    private val assets = File("src/main/assets")
    private val rows = File(assets, "line.tsv").readLines().map { it.split('\t') }
    private val line = Line(rows.map { LatLon(it[0].toDouble(), it[1].toDouble()) }, FloatArray(rows.size) { rows[it][2].toFloat() }, BooleanArray(rows.size) { rows[it][3] == "1" })
    private val stops = File(assets, "airports.tsv").readLines().map { it.split('\t') }
    private fun stop(code: String) = stops.first { it[0] == code }.let { LatLon(it[6].toDouble(), it[7].toDouble()) }
    private val surface by lazy {
        DataInputStream(GZIPInputStream(File(assets, "surface.bin").inputStream()).buffered(1 shl 16)).use { d ->
            val n = d.readDouble(); val w = d.readDouble(); val a = d.readDouble(); val b = d.readDouble(); val r = d.readInt(); val c = d.readInt()
            Surface(n, w, a, b, r, c, ByteArray(r * c).also { d.readFully(it) })
        }
    }

    @Test fun stationsFollowEachOther() {
        assertEquals(39, stops.size)
        assertEquals(60.2e3, line.length, 1e3) // Mitaka to Chiba by the timetable
        val s = stops.map { line.snap(LatLon(it[6].toDouble(), it[7].toDouble())) }
        assertTrue(s.zipWithNext().all { (a, b) -> b.s - a.s > 400 })
        assertTrue(s.all { it.off < 3 })
    }

    @Test fun snapsAcrossTheTrack() {
        val s = 20e3
        val p = destination(line.at(s), line.bearingAt(s) + 90, 40.0)
        assertEquals(s, line.snap(p).s, 8.0)
        assertEquals(40.0, line.snap(p).off, 3.0)
    }

    @Test fun directionFollowsTheTrain() {
        val w = Direction(1)
        w.update(1000.0)
        assertFalse(w.update(960.0)) // GPS noise at a station
        assertTrue(w.update(840.0))
        assertEquals(-1, w.sign)
        assertFalse(w.update(500.0))
        assertTrue(w.sure)
    }

    /** Between Asakusabashi and Kameido the Skytree is seen most of the way, with towers hiding it now and then. */
    @Test fun skytreeShowsAboveTheRoofs() {
        val tree = LatLon(35.71006, 139.8107)
        val from = line.snap(stop("JB20")).s; val to = line.snap(stop("JB23")).s
        val seen = generateSequence(from) { it + 50 }.takeWhile { it < to }.map { s ->
            val p = line.at(s); val d = distance(p, tree); val eye = line.eyeAt(s)
            surface.skyline(p, eye, bearing(p, tree), d - 60) < (634 - eye) / d
        }.toList()
        val share = seen.count { it }.toDouble() / seen.size
        assertTrue("share $share", share > .5 && share < 1)
    }

    @Test fun lineOfSightMeetsTheTownBelowAndMissesTheSky() {
        val s = 24e3; val p = line.at(s); val eye = line.eyeAt(s)
        for (az in 0 until 360 step 30) {
            assertTrue(surface.hit(p, eye, az.toDouble(), -.1)!! < 300)
            assertNull(surface.hit(p, eye, az.toDouble(), tan(rad(80.0))))
        }
    }

    /** The label must sit where the camera would see the thing: the shared frame against plain trigonometry. */
    @Test fun nearThingsAreInPlace() {
        val s = 20e3; val p = line.at(s); val eye = line.eyeAt(s)
        val q = destination(p, 70.0, 120.0)
        val v = FloatArray(3)
        Enu(p.lat, p.lon, eye).to(q.lat, q.lon, eye + 30, v)
        assertEquals(70.0, deg(atan2(v[0], v[1]).toDouble()), .3)
        assertEquals(30.0, v[2].toDouble(), .1)
    }
}
