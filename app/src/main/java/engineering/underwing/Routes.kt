package engineering.underwing

import android.content.Context
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.*

data class Route(val from: Airport, val to: Airport, val ready: Boolean) {
    val id get() = "${from.iata}-${to.iata}"
    val length by lazy { distance(from.pos, to.pos) }
    val path by lazy { vehicle.path(this) }
}

data class Download(val done: Int, val total: Int, val stage: String, val error: String? = null)

/** An object worth looking at along the route, and which window it is on. */
class Highlight(val place: Place, val atKm: Double, val offKm: Double, val left: Boolean, val weight: Double)

/** Drops the pronunciation bracket after the title and ends the text at a whole sentence. */
fun tidy(extract: String, limit: Int = 600): String {
    var t = extract.trim()
    val open = t.indexOf('(')
    if (open in 1..120) {
        var depth = 0
        for (i in open until t.length) {
            if (t[i] == '(') depth++ else if (t[i] == ')') depth--
            if (depth == 0) { t = t.substring(0, open).trimEnd() + t.substring(i + 1); break }
        }
    }
    t = t.replace("́", "").replace(Regex("\\s*\\n\\s*"), "\n").removeSuffix("...").removeSuffix("…").trim()
    // A sentence ends with a full stop after a real word, before a capital letter: "монг." or "т. д." do not count.
    val ends = Regex("""(?<=[\p{L}\d»)]{4})[.!?](?=\s+[\p{Lu}«\d]|\s*$)""").findAll(t).map { it.range.first + 1 }.toList()
    val cut = ends.lastOrNull { it <= limit } ?: ends.firstOrNull() ?: return if (t.length > limit) t.take(limit).substringBeforeLast(' ') + "…" else t
    return t.substring(0, cut)
}

class Routes(private val context: Context, private val world: World, private val airports: Airports, private val dem: Dem, private val demDir: File) {
    private val file = File(context.filesDir, "routes.json")
    private val wikiDir = File(context.filesDir, "wiki2").apply { mkdirs() }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val jobs = mutableMapOf<String, Job>()

    val list = MutableStateFlow(read())
    val downloads = MutableStateFlow<Map<String, Download>>(emptyMap())

    private fun read(): List<Route> = runCatching {
        val a = JSONArray(file.readText())
        (0 until a.length()).mapNotNull { i ->
            val o = a.getJSONObject(i)
            Route(airports[o.getString("from")] ?: return@mapNotNull null, airports[o.getString("to")] ?: return@mapNotNull null, o.optBoolean("ready"))
        }
    }.getOrDefault(emptyList())

    private fun save() {
        val a = JSONArray()
        list.value.forEach { a.put(JSONObject().put("from", it.from.iata).put("to", it.to.iata).put("ready", it.ready)) }
        file.writeText(a.toString())
    }

    fun find(id: String?) = list.value.find { it.id == id } ?: vehicle.route(context.app, id)

    fun add(from: Airport, to: Airport): Route {
        val r = Route(from, to, false)
        find(r.id)?.let { return it }
        list.update { it + r }; save(); download(r)
        return r
    }

    fun remove(r: Route) {
        jobs.remove(r.id)?.cancel()
        downloads.update { it - r.id }
        list.update { l -> l.filter { it.id != r.id } }; save()
        File(wikiDir, "${r.id}.json").delete()
        scope.launch {
            val keep = list.value.flatMap { demTiles(it) }.map { dem.file(it.first, it.second).name }.toSet()
            demDir.listFiles()?.forEach { if (it.name !in keep) it.delete() }
        }
    }

    /** Tiles within [halfWidth] metres of the great circle; real airways wander, so it is wide. */
    private fun demTiles(r: Route, halfWidth: Double = 350e3): Set<Pair<Int, Int>> = buildSet {
        for (p in r.path) {
            val dLat = deg(halfWidth / EARTH_R); val dLon = min(180.0, dLat / max(.05, cos(rad(p.lat))))
            val y0 = floor(mercY(min(85.0, p.lat + dLat)) * Dem.N).toInt(); val y1 = floor(mercY(max(-85.0, p.lat - dLat)) * Dem.N).toInt()
            val x0 = floor(mercX(p.lon - dLon) * Dem.N).toInt(); val x1 = floor(mercX(p.lon + dLon) * Dem.N).toInt()
            for (y in max(0, y0)..min(Dem.N - 1, y1)) for (x in x0..x1) {
                val c = LatLon(mercLat((y + .5) / Dem.N), mercLon((x + .5) / Dem.N))
                if (distance(c, p) < halfWidth + 100e3) add(Math.floorMod(x, Dem.N) to y)
            }
        }
    }

    fun download(r: Route) {
        if (jobs[r.id]?.isActive == true) return
        jobs[r.id] = scope.launch {
            try {
                val tiles = demTiles(r).filter { !dem.file(it.first, it.second).exists() }
                val places = corridor(r, 300e3).filter { it.wiki.isNotEmpty() && it.kind != Kind.AIRPORT }
                    .sortedByDescending { it.score }.map { it.wiki }.distinct().take(1000)
                    .let { l -> val had = runCatching { JSONObject(File(wikiDir, "${r.id}.json").readText()) }.getOrNull(); l.filter { had?.has(it) != true } }
                val batches = places.groupBy { it.substringBefore(':') }.flatMap { (l, v) -> v.chunked(20).map { l to it } }
                val total = tiles.size + batches.size; val done = AtomicInteger()
                fun tick(stage: String) = downloads.update { it + (r.id to Download(done.get(), total, stage)) }
                tick("Рельеф")
                val gate = Semaphore(8)
                coroutineScope {
                    tiles.forEach { (x, y) ->
                        launch {
                            gate.withPermit {
                                val f = dem.file(x, y); val tmp = File(f.path + ".tmp")
                                tmp.writeBytes(get(Dem.url(x, y))); tmp.renameTo(f)
                                done.incrementAndGet(); tick("Рельеф")
                            }
                        }
                    }
                }
                dem.invalidate()
                val store = File(wikiDir, "${r.id}.json")
                val texts = runCatching { JSONObject(store.readText()) }.getOrDefault(JSONObject())
                try {
                    for ((lang, titles) in batches) {
                        ensureActive()
                        val got = wiki(lang, titles.map { it.substringAfter(':') })
                        titles.forEach { texts.put(it, got[it.substringAfter(':')] ?: "") }
                        done.incrementAndGet(); tick("Описания")
                        delay(250)
                    }
                } finally { store.writeText(texts.toString()) }
                list.update { l -> l.map { if (it.id == r.id) it.copy(ready = true) else it } }; save()
                downloads.update { it - r.id }
            } catch (e: CancellationException) { throw e } catch (e: Exception) {
                Log.w("Underwing", "download ${r.id}", e)
                downloads.update { it + (r.id to Download(0, 1, "", "Загрузка прервалась. Проверьте интернет и нажмите «Повторить»: уже скачанное сохранено.")) }
            }
        }
    }

    private suspend fun get(url: String): ByteArray {
        var last: Exception? = null
        repeat(6) { n ->
            currentCoroutineContext().ensureActive()
            try {
                val c = URL(url).openConnection() as HttpURLConnection
                c.connectTimeout = 15000; c.readTimeout = 30000
                c.setRequestProperty("User-Agent", "OfflineMapApp/0.1 (Android)")
                try {
                    if (c.responseCode != 200) {
                        // Wikipedia asks to slow down with 429 and says for how long.
                        c.getHeaderField("Retry-After")?.toLongOrNull()?.let { delay(it.coerceIn(1, 60) * 1000) }
                        throw IOException("HTTP ${c.responseCode}")
                    }
                    return c.inputStream.use { it.readBytes() }
                } finally { c.disconnect() }
            } catch (e: IOException) { last = e; delay(1000L shl n) }
        }
        throw last!!
    }

    private suspend fun wiki(lang: String, titles: List<String>): Map<String, String> {
        val u = "https://$lang.wikipedia.org/w/api.php?action=query&prop=extracts&exintro=1&explaintext=1&exchars=900&exlimit=20" +
            "&redirects=1&format=json&formatversion=2&titles=" + URLEncoder.encode(titles.joinToString("|"), "UTF-8")
        val q = JSONObject(String(get(u), Charsets.UTF_8)).optJSONObject("query") ?: return emptyMap()
        val alias = HashMap<String, String>()
        for (k in listOf("normalized", "redirects")) q.optJSONArray(k)?.let { a ->
            for (i in 0 until a.length()) a.getJSONObject(i).let { alias[it.getString("from")] = it.getString("to") }
        }
        val pages = HashMap<String, String>()
        q.optJSONArray("pages")?.let { a ->
            for (i in 0 until a.length()) a.getJSONObject(i).let { p -> tidy(p.optString("extract")).takeIf { it.isNotEmpty() }?.let { pages[p.getString("title")] = it } }
        }
        return buildMap {
            for (t in titles) { var x = t; repeat(2) { x = alias[x] ?: x }; pages[x]?.let { put(t, it) } }
        }
    }

    private var wikiId = ""
    private var wikiTexts: JSONObject? = null

    suspend fun description(place: Place): String? = withContext(Dispatchers.IO) {
        if (place.wiki.isEmpty()) return@withContext null
        vehicle.description(context.app, place)?.let { return@withContext it }
        for (r in list.value) {
            if (r.id != wikiId) {
                val f = File(wikiDir, "${r.id}.json")
                val j = if (f.exists()) runCatching { JSONObject(f.readText()) }.getOrNull() else null
                if (j?.optString(place.wiki)?.isNotEmpty() == true) { wikiId = r.id; wikiTexts = j; return@withContext j.getString(place.wiki) }
            } else wikiTexts?.optString(place.wiki)?.takeIf { it.isNotEmpty() }?.let { return@withContext it }
        }
        null
    }

    private suspend fun corridor(r: Route, width: Double): List<Place> {
        val keys = r.path.flatMap { world.keysAround(it, width) }.toSet()
        return keys.flatMap { k -> world.load(k).places.filter { p -> r.path.any { distance(it, p.pos) < width } } }
    }

    /** How much more a kind is worth seeing than a city of the same score; null if it is not a sight. */
    private fun bonus(p: Place): Int? = when (p.kind) {
        Kind.CITY -> if (p.score >= 125) 0 else null
        Kind.PEAK, Kind.VOLCANO -> if (p.score >= 85) 45 else null
        Kind.LAKE -> if (p.score >= 60) 45 else null
        Kind.ISLAND, Kind.LANDMARK, Kind.RIVER -> if (p.score >= 75) 25 else null
        else -> null
    }

    /** The most notable things of a leg, in flight order. */
    suspend fun highlights(from: LatLon, to: LatLon, count: Int, reach: Double = 130e3): List<Highlight> = withContext(Dispatchers.Default) {
        val total = distance(from, to); val step = 50e3
        val path = greatCircle(from, to, step)
        val keys = path.flatMap { world.keysAround(it, reach) }.toSet()
        val seen = HashSet<String>()
        val found = ArrayList<Highlight>()
        for (k in keys) for (p in world.load(k).places) {
            val bonus = bonus(p) ?: continue
            val d13 = distance(from, p.pos) / EARTH_R; val a = rad(bearing(from, p.pos) - bearing(from, to))
            val off = asin(sin(d13) * sin(a)) * EARTH_R
            val at = atan2(sin(d13) * cos(a), cos(d13)) * EARTH_R
            if (at < 0 || at > total || abs(off) > reach) continue
            found += Highlight(p, at / 1000, abs(off) / 1000, off < 0, p.score + bonus - abs(off) / 1000 * .3)
        }
        // Spread the picks along the way instead of listing one metropolis.
        val bin = max(80.0, total / 1000 / count * 2); val perBin = HashMap<Pair<Int, Boolean>, Int>()
        found.sortedByDescending { it.weight }.filter { h ->
            // Two sights and one city per stretch.
            val city = h.place.kind == Kind.CITY; val b = (h.atKm / bin).toInt() to city; val n = perBin[b] ?: 0
            if (n >= (if (city) 1 else 2) || !seen.add(h.place.name)) false else { perBin[b] = n + 1; true }
        }.take(count).sortedBy { it.atKm }
    }
}
