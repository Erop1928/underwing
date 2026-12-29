package engineering.underwing

import kotlin.math.*

const val EARTH_R = 6371008.8
private const val A = 6378137.0
private const val E2 = 6.69437999014e-3

data class LatLon(val lat: Double, val lon: Double)

fun rad(d: Double) = d * PI / 180
fun deg(r: Double) = r * 180 / PI

/** Angle difference folded into -180..180. */
fun wrap180(d: Double): Double = ((d + 180) % 360 + 360) % 360 - 180
fun wrap360(d: Double): Double = (d % 360 + 360) % 360

/** Great-circle distance in metres. */
fun distance(a: LatLon, b: LatLon): Double {
    val p1 = rad(a.lat); val p2 = rad(b.lat)
    val h = sin((p2 - p1) / 2).pow(2) + cos(p1) * cos(p2) * sin(rad(b.lon - a.lon) / 2).pow(2)
    return 2 * EARTH_R * asin(min(1.0, sqrt(h)))
}

fun bearing(a: LatLon, b: LatLon): Double {
    val p1 = rad(a.lat); val p2 = rad(b.lat); val dl = rad(b.lon - a.lon)
    return wrap360(deg(atan2(sin(dl) * cos(p2), cos(p1) * sin(p2) - sin(p1) * cos(p2) * cos(dl))))
}

fun destination(a: LatLon, bearingDeg: Double, metres: Double): LatLon {
    val d = metres / EARTH_R; val t = rad(bearingDeg); val p = rad(a.lat)
    val q = asin(sin(p) * cos(d) + cos(p) * sin(d) * cos(t))
    val l = rad(a.lon) + atan2(sin(t) * sin(d) * cos(p), cos(d) - sin(p) * sin(q))
    return LatLon(deg(q), wrap180(deg(l)))
}

/** Point at fraction [f] of the great circle from [a] to [b]. */
fun along(a: LatLon, b: LatLon, f: Double): LatLon = destination(a, bearing(a, b), distance(a, b) * f)

fun greatCircle(a: LatLon, b: LatLon, stepM: Double): List<LatLon> {
    val n = max(1, ceil(distance(a, b) / stepM).toInt())
    return (0..n).map { along(a, b, it.toDouble() / n) }
}

/** East-north-up frame at the aircraft, on the WGS84 ellipsoid. */
class Enu(lat: Double, lon: Double, alt: Double) {
    private val sp = sin(rad(lat)); private val cp = cos(rad(lat))
    private val sl = sin(rad(lon)); private val cl = cos(rad(lon))
    private val o = ecef(lat, lon, alt)

    private fun ecef(lat: Double, lon: Double, h: Double): DoubleArray {
        val s = sin(rad(lat)); val c = cos(rad(lat)); val n = A / sqrt(1 - E2 * s * s)
        return doubleArrayOf((n + h) * c * cos(rad(lon)), (n + h) * c * sin(rad(lon)), (n * (1 - E2) + h) * s)
    }

    /** Writes east, north, up in metres; up includes the usual atmospheric refraction. */
    fun to(lat: Double, lon: Double, h: Double, out: FloatArray, i: Int = 0) {
        val p = ecef(lat, lon, h)
        val x = p[0] - o[0]; val y = p[1] - o[1]; val z = p[2] - o[2]
        val e = -sl * x + cl * y
        val n = -sp * cl * x - sp * sl * y + cp * z
        val u = cp * cl * x + cp * sl * y + sp * z
        out[i] = e.toFloat(); out[i + 1] = n.toFloat()
        out[i + 2] = (u + 0.13 * (e * e + n * n) / (2 * EARTH_R)).toFloat()
    }
}

/** Farthest distance at which something [h2] metres high is above the horizon seen from [h1]. */
fun horizon(h1: Double, h2: Double = 0.0) = 3860.0 * (sqrt(max(0.0, h1)) + sqrt(max(0.0, h2)))

// Web Mercator with the world as the 0..1 square.
fun mercX(lon: Double) = (lon + 180) / 360
fun mercY(lat: Double): Double {
    val s = sin(rad(lat.coerceIn(-85.05, 85.05)))
    return 0.5 - ln((1 + s) / (1 - s)) / (4 * PI)
}
fun mercLat(y: Double) = deg(atan(sinh(PI * (1 - 2 * y))))
fun mercLon(x: Double) = wrap180(x * 360 - 180)

/** Height of the Sun above the horizon in degrees (accurate to a fraction of a degree). */
fun sunAltitude(p: LatLon, timeMs: Long): Double {
    val d = timeMs / 86400000.0 + 2440587.5 - 2451545.0
    val g = rad(357.529 + 0.98560028 * d)
    val l = rad(280.459 + 0.98564736 * d + 1.915 * sin(g) + 0.020 * sin(2 * g))
    val e = rad(23.439 - 0.00000036 * d)
    val dec = asin(sin(e) * sin(l))
    val ra = deg(atan2(cos(e) * sin(l), cos(l)))
    val gmst = 280.46061837 + 360.98564736629 * d
    val ha = rad(wrap180(gmst + p.lon - ra))
    return deg(asin(sin(rad(p.lat)) * sin(dec) + cos(rad(p.lat)) * cos(dec) * cos(ha)))
}

private val WINDS = listOf("С", "ССВ", "СВ", "ВСВ", "В", "ВЮВ", "ЮВ", "ЮЮВ", "Ю", "ЮЮЗ", "ЮЗ", "ЗЮЗ", "З", "ЗСЗ", "СЗ", "ССЗ")
fun windRose(b: Double) = WINDS[(wrap360(b) / 22.5).roundToInt() % 16]
