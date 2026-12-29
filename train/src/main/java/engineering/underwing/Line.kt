package engineering.underwing

import kotlin.math.*

/** Nearest point of the line: [s] metres from Mitaka, [off] metres aside. */
class Snap(val s: Double, val off: Double)

/** The JB track from Mitaka to Chiba. [eye] is the height of a passenger's eyes above sea level at every point. */
class Line(val pts: List<LatLon>, private val eye: FloatArray, private val tunnel: BooleanArray) {
    private val cum = DoubleArray(pts.size).also { for (i in 1 until pts.size) it[i] = it[i - 1] + distance(pts[i - 1], pts[i]) }
    val length get() = cum.last()

    private fun seg(s: Double): Int {
        val i = cum.binarySearch(s.coerceIn(0.0, length))
        return (if (i >= 0) i else -i - 2).coerceIn(0, pts.size - 2)
    }
    private inline fun <R> on(s: Double, f: (Int, Double) -> R): R {
        val i = seg(s)
        return f(i, ((s.coerceIn(0.0, length) - cum[i]) / max(1e-6, cum[i + 1] - cum[i])).coerceIn(0.0, 1.0))
    }

    fun at(s: Double) = on(s) { i, f -> LatLon(pts[i].lat + (pts[i + 1].lat - pts[i].lat) * f, pts[i].lon + (pts[i + 1].lon - pts[i].lon) * f) }
    fun eyeAt(s: Double): Double = on(s) { i, f -> eye[i] + (eye[i + 1] - eye[i]) * f }
    fun tunnelAt(s: Double): Boolean = tunnel[seg(s)]

    /** Direction towards Chiba, over the length of a carriage or so. */
    fun bearingAt(s: Double) = bearing(at(max(0.0, s - 12)), at(min(length, s + 12)))

    fun snap(p: LatLon): Snap {
        val kx = rad(1.0) * EARTH_R * cos(rad(p.lat)); val ky = rad(1.0) * EARTH_R
        var best = Snap(0.0, Double.MAX_VALUE)
        for (i in 0 until pts.size - 1) {
            val ax = (pts[i].lon - p.lon) * kx; val ay = (pts[i].lat - p.lat) * ky
            val bx = (pts[i + 1].lon - p.lon) * kx; val by = (pts[i + 1].lat - p.lat) * ky
            val dx = bx - ax; val dy = by - ay
            val t = (-(ax * dx + ay * dy) / max(1e-9, dx * dx + dy * dy)).coerceIn(0.0, 1.0)
            val off = hypot(ax + dx * t, ay + dy * t)
            if (off < best.off) best = Snap(cum[i] + (cum[i + 1] - cum[i]) * t, off)
        }
        return best
    }
}

/** Which way the train goes: taken from the chosen trip, corrected by the movement itself. */
class Direction(start: Int) {
    var sign = start; private set
    /** The movement has confirmed or corrected the sign. */
    var sure = false; private set
    private var anchor: Double? = null

    /** True when the sign has just been reversed. */
    fun update(s: Double): Boolean {
        val a = anchor ?: run { anchor = s; return false }
        val gone = (s - a) * sign
        if (gone > 0) { anchor = s; if (gone > 20) moved += gone; if (moved > 150) sure = true; return false }
        if (gone > -150) return false
        sign = -sign; sure = true; anchor = s
        return true
    }
    private var moved = 0.0
}

/** Tops of ground and buildings above sea level on a 10 m grid, whole metres up to 255. */
class Surface(private val north: Double, private val west: Double, private val dLat: Double, private val dLon: Double,
              private val rows: Int, private val cols: Int, private val h: ByteArray) {
    fun at(lat: Double, lon: Double): Int {
        val r = ((north - lat) / dLat).toInt(); val c = ((lon - west) / dLon).toInt()
        return if (r < 0 || c < 0 || r >= rows || c >= cols) 0 else h[r * cols + c].toInt() and 255
    }

    private inline fun walk(p: LatLon, azimuth: Double, from: Double, to: Double, f: (Double, Int) -> Boolean) {
        val e = sin(rad(azimuth)) / (rad(1.0) * EARTH_R * cos(rad(p.lat))); val n = cos(rad(azimuth)) / (rad(1.0) * EARTH_R)
        var d = from
        while (d < to) {
            if (f(d, at(p.lat + n * d, p.lon + e * d))) return
            d += max(7.0, d * .004)
        }
    }

    /** Tangent of the highest thing between [from] and [to] metres from the eye. */
    fun skyline(p: LatLon, eye: Double, azimuth: Double, to: Double, from: Double = 18.0): Double {
        var best = -10.0
        walk(p, azimuth, from, min(to, 9000.0)) { d, h -> best = max(best, (h - eye) / d); false }
        return best
    }

    /** Distance along the line of sight to the first roof, wall or ground. */
    fun hit(p: LatLon, eye: Double, azimuth: Double, slope: Double): Double? {
        var res: Double? = null
        walk(p, azimuth, 18.0, 9000.0) { d, h -> if (h > 0 && eye + d * slope <= h) { res = d; true } else false }
        return res
    }
}
