package engineering.underwing

import android.content.Context
import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.FileNotFoundException
import kotlin.math.*

enum class Kind(val title: String) {
    CITY("Населённый пункт"), PEAK("Гора"), VOLCANO("Вулкан"), LAKE("Озеро"), ISLAND("Остров"),
    AIRPORT("Аэропорт"), LANDMARK("Достопримечательность"), REGION("Местность"), SEA("Море, залив"), RIVER("Река"),
    STATION("Станция"), BUILDING("Здание"), TOWER("Башня"), TEMPLE("Храм"), PARK("Парк");

    /** Has a height and a radius of its own, kept where the others have the population. */
    val built get() = this >= STATION
}

class Place(
    val kind: Kind, val score: Int, val lat: Double, val lon: Double, val elevation: Int,
    val population: Int, val name: String, val localName: String, val wiki: String,
    /** Metres, for [Kind.built]; the top is at [elevation]. */
    val height: Int = 0, val radius: Int = 0,
) { val pos get() = LatLon(lat, lon) }

enum class ShapeType {
    LAND, LAKE, RIVER, COUNTRY, ADMIN1, BORDER, PARK, RAIL, ROAD, BUILDING;

    /** Rings; the others are open lines. */
    val closed get() = this != RIVER && this != BORDER && this != RAIL && this != ROAD
}

/** Coordinates are lat, lon pairs. [hole] rings continue the polygon started by the previous shape. */
class Shape(val type: ShapeType, val hole: Boolean, val name: String, val xy: DoubleArray, private val edge: BooleanArray) {
    val size get() = xy.size / 2
    /** True if the segment ending at vertex [i] only exists because the tile was cut there. */
    fun isCut(i: Int): Boolean = edge[i]
}

class GeoTile(val iy: Int, val ix: Int, val places: List<Place>, val shapes: List<Shape>) {
    val south get() = iy * World.T - 90
    val west get() = ix * World.T - 180

    /** Name of the country or region polygon containing the point. */
    fun nameAt(type: ShapeType, p: LatLon): String? {
        var inside = false; var name = ""
        for (s in shapes) {
            if (s.type != type) continue
            if (!s.hole) { if (inside) return name; inside = false; name = s.name }
            var j = s.size - 1
            for (i in 0 until s.size) {
                val yi = s.xy[2 * i]; val yj = s.xy[2 * j]
                if ((yi > p.lat) != (yj > p.lat) &&
                    p.lon < (s.xy[2 * j + 1] - s.xy[2 * i + 1]) * (p.lat - yi) / (yj - yi) + s.xy[2 * i + 1]) inside = !inside
                j = i
            }
        }
        return if (inside) name else null
    }
}

/** The bundled world database, see tools/build_data.py for the format. */
class World(private val context: Context) {
    companion object {
        val T = vehicle.tile
        val COLS = (360 / T).roundToInt()
        val ROWS = (180 / T).roundToInt()
    }

    private val cache = LruCache<Int, GeoTile>(vehicle.tileCache)

    fun key(iy: Int, ix: Int) = iy * COLS + Math.floorMod(ix, COLS)
    fun peek(key: Int): GeoTile? = cache.get(key)

    suspend fun load(key: Int): GeoTile = cache.get(key) ?: withContext(Dispatchers.IO) {
        read(key / COLS, key % COLS).also { cache.put(key, it) }
    }

    internal fun read(iy: Int, ix: Int): GeoTile {
        val bytes = try {
            context.assets.open("geo/${iy}_$ix.bin").use { it.readBytes() }
        } catch (e: FileNotFoundException) { return GeoTile(iy, ix, emptyList(), emptyList()) }
        val s = iy * T - 90; val w = ix * T - 180; val q = T / 65535
        val d = DataInputStream(ByteArrayInputStream(bytes)); val kinds = Kind.entries; val types = ShapeType.entries
        fun str(): String { val b = ByteArray(d.readUnsignedShort()); d.readFully(b); return String(b, Charsets.UTF_8) }
        val places = List(d.readInt()) {
            val k = kinds[d.readUnsignedByte()]; val score = d.readUnsignedByte()
            val la = s + d.readUnsignedShort() * q; val lo = w + d.readUnsignedShort() * q
            val elevation = d.readShort().toInt(); val n = d.readInt()
            if (k.built) Place(k, score, la, lo, elevation, 0, str(), str(), str(), n and 0xffff, n ushr 16)
            else Place(k, score, la, lo, elevation, n, str(), str(), str())
        }
        val shapes = List(d.readInt()) {
            val t = d.readUnsignedByte(); val type = types[t and 0x7f]; val name = str(); val n = d.readUnsignedShort()
            val ry = IntArray(n); val rx = IntArray(n)
            for (i in 0 until n) { ry[i] = d.readUnsignedShort(); rx[i] = d.readUnsignedShort() }
            val polygon = type.closed
            val cut = BooleanArray(n) { i ->
                val j = if (i == 0) n - 1 else i - 1
                polygon && ((ry[i] == ry[j] && (ry[i] == 0 || ry[i] == 65535)) || (rx[i] == rx[j] && (rx[i] == 0 || rx[i] == 65535)))
            }
            Shape(type, t and 0x80 != 0, name, DoubleArray(2 * n) { if (it % 2 == 0) s + ry[it / 2] * q else w + rx[it / 2] * q }, cut)
        }
        return GeoTile(iy, ix, places, shapes)
    }

    fun keyAt(p: LatLon) = key(floor((p.lat + 90) / T).toInt().coerceIn(0, ROWS - 1), floor((p.lon + 180) / T).toInt())

    /** Tiles that may contain anything within [radius] metres of [p]. */
    fun keysAround(p: LatLon, radius: Double): Set<Int> {
        val dLat = deg(radius / EARTH_R)
        val y0 = floor((p.lat - dLat + 90) / T).toInt().coerceIn(0, ROWS - 1)
        val y1 = floor((p.lat + dLat + 90) / T).toInt().coerceIn(0, ROWS - 1)
        val c = cos(rad(min(89.0, abs(p.lat) + dLat)))
        val dLon = min(180.0, dLat / max(0.01, c))
        val x0 = floor((p.lon - dLon + 180) / T).toInt(); val x1 = floor((p.lon + dLon + 180) / T).toInt()
        return buildSet { for (y in y0..y1) for (x in x0..min(x1, x0 + COLS - 1)) add(key(y, x)) }
    }

    suspend fun around(p: LatLon, radius: Double): List<GeoTile> = keysAround(p, radius).map { load(it) }

    suspend fun whereIs(p: LatLon): String {
        val t = load(keyAt(p))
        return listOfNotNull(t.nameAt(ShapeType.COUNTRY, p), t.nameAt(ShapeType.ADMIN1, p)).filter { it.isNotBlank() }
            .distinct().joinToString(", ").ifEmpty { seaNear(p) }
    }

    private suspend fun seaNear(p: LatLon): String =
        around(p, vehicle.seaReach).flatMap { it.places }.filter { it.kind == Kind.SEA && it.score > 110 }
            .minByOrNull { distance(it.pos, p) }?.name ?: vehicle.openSea

    suspend fun nearestTown(p: LatLon, minPopulation: Int = 0): Place? =
        around(p, 150e3).flatMap { it.places }.filter { it.kind == Kind.CITY && it.population >= minPopulation }
            .minByOrNull { distance(it.pos, p) }
}

class Airport(
    val iata: String, val icao: String, val name: String, val city: String, val cityEn: String,
    val country: String, val pos: LatLon, val elevation: Int, val tz: String, val size: Int,
)

class Airports(context: Context) {
    val all: List<Airport> = context.assets.open("airports.tsv").bufferedReader().useLines { ls ->
        ls.map { l ->
            val c = l.split('\t')
            Airport(c[0], c[1], c[2], c[3], c[4], c[5], LatLon(c[6].toDouble(), c[7].toDouble()), c[8].toInt(), c[9], c[10].toInt())
        }.toList()
    }
    private val byIata = all.associateBy { it.iata }
    operator fun get(iata: String) = byIata[iata]

    private class Keys(val a: Airport) {
        val iata = a.iata.lowercase(); val icao = a.icao.lowercase(); val name = a.name.lowercase()
        val city = a.city.lowercase().replace('ё', 'е'); val cityEn = a.cityEn.lowercase()
    }
    private val keys by lazy { all.map { Keys(it) } }

    fun search(text: String): List<Airport> {
        val q = text.trim().lowercase().replace('ё', 'е')
        if (q.isEmpty()) return emptyList()
        fun rank(k: Keys) = when {
            k.iata == q || k.icao == q -> 0
            k.city.startsWith(q) || k.cityEn.startsWith(q) -> 1
            k.name.contains(q) || k.city.contains(q) -> 2
            else -> 9
        }
        return keys.map { it.a to rank(it) }.filter { it.second < 9 }.sortedBy { it.second * 10 - it.first.size * 3 }.take(30).map { it.first }
    }
}
