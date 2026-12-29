package engineering.underwing

import android.content.Context
import android.graphics.Path
import android.graphics.RectF
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.SystemClock
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Train
import androidx.compose.runtime.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.DataInputStream
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.zip.GZIPInputStream
import kotlin.math.*

val vehicle: Vehicle = Train

class Stop(val airport: Airport, val s: Double) {
    val code get() = airport.iata
    val name get() = airport.city
}

/** The state of the trip beyond the shared [Fix]. [raw] is what GPS said, [s] the place on the line. */
class Ride(val raw: Fix, val s: Double, val off: Double, val onLine: Boolean, val sign: Int, val tunnel: Boolean)

/** Data of the corridor, see tools/train/build.py. */
class Corridor(app: App) {
    val line: Line
    val stops: List<Stop>
    val surface: Surface
    val places: List<Place>
    private val roofs: Map<Int, List<Shape>>
    private val texts: JSONObject

    init {
        val pts = ArrayList<LatLon>(); val eye = ArrayList<Float>(); val dark = ArrayList<Boolean>()
        app.assets.open("line.tsv").bufferedReader().forEachLine {
            val c = it.split('\t')
            pts += LatLon(c[0].toDouble(), c[1].toDouble()); eye += c[2].toFloat(); dark += c[3] == "1"
        }
        line = Line(pts, eye.toFloatArray(), dark.toBooleanArray())
        stops = app.airports.all.map { Stop(it, line.snap(it.pos).s) }.sortedBy { it.s }
        surface = DataInputStream(GZIPInputStream(app.assets.open("surface.bin")).buffered(1 shl 16)).use { d ->
            val n = d.readDouble(); val w = d.readDouble(); val a = d.readDouble(); val b = d.readDouble()
            val r = d.readInt(); val c = d.readInt()
            Surface(n, w, a, b, r, c, ByteArray(r * c).also { d.readFully(it) })
        }
        val tiles = app.assets.list("geo")!!.map { f ->
            val (y, x) = f.removeSuffix(".bin").split('_').map { it.toInt() }
            app.world.read(y, x)
        }
        places = tiles.flatMap { it.places }
        roofs = tiles.flatMap { it.shapes }.filter { it.type == ShapeType.BUILDING }.groupBy { it.name.hashCode() }
        // The shared terrain reader wants files.
        val dem = File(app.filesDir, "dem").apply { mkdirs() }
        app.assets.list("dem")?.forEach { n ->
            val f = File(dem, n)
            if (!f.exists()) app.assets.open("dem/$n").use { i -> f.outputStream().use { i.copyTo(it) } }
        }
        app.dem.invalidate()
        texts = JSONObject(app.assets.open("wiki.json").bufferedReader().readText())
    }

    fun roof(p: Place): List<Shape> = roofs[(p.name + "|" + p.elevation).hashCode()] ?: emptyList()
    fun text(p: Place): String? = texts.optString(p.wiki).takeIf { it.isNotEmpty() }
}

/** Sensors that only go to the log, to see afterwards how far the magnetic compass is off in the carriage. */
private class Extra(context: Context) : SensorEventListener {
    private val sm = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val types = listOf(Sensor.TYPE_ROTATION_VECTOR to 4, Sensor.TYPE_MAGNETIC_FIELD to 3, Sensor.TYPE_ACCELEROMETER to 3,
        Sensor.TYPE_GYROSCOPE to 3, Sensor.TYPE_PRESSURE to 1)
    private val last = HashMap<Int, FloatArray>()

    fun start() = types.forEach { (t, _) -> sm.getDefaultSensor(t)?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_UI) } }
    fun stop() = sm.unregisterListener(this)
    override fun onSensorChanged(e: SensorEvent) { last[e.sensor.type] = e.values.clone() }
    override fun onAccuracyChanged(s: Sensor?, a: Int) {}
    fun csv() = types.joinToString("") { (t, n) ->
        val v = last[t]
        (0 until n).joinToString("") { i -> "," + (v?.getOrNull(i)?.let { String.format(Locale.US, "%.4f", it) } ?: "") }
    }
}

/** A top higher than this many degrees is out of the frame; the label then points at the wall. */
const val STEEP = 24.0

object Train : Vehicle() {
    override val tile = .05
    override val tileCache = 700
    override val seaReach = 8e3
    override val openSea = ""

    override val waitGps = "Жду сигнал GPS. Поднесите телефон к окну: в городе первый поиск спутников может занять пару минут."
    override val waitGpsShort = "Жду сигнал GPS. Поднесите телефон к окну."
    override val noTrack = "Направление станет известно, когда поезд поедет."
    override val aim = "Направьте камеру прямо в окно, под прямым углом к стеклу, и выберите сторону по ходу поезда."
    override val dragHint = "Лучше делать это на прямом участке. Если подписи сдвинуты, перетащите их пальцем на место."
    override val toVehicle = "К поезду"
    override val fromHere = "От поезда"
    override val demoTitle = "Демо-поездка"
    override val logTitle = "Запись поездки"
    override val logText = "Идёт запись поездки"
    override val freeTitle = "Поездка"
    override val logsTitle = "Записи поездок"
    override val whyLocation = "Без точной геопозиции приложение не узнает, где едет поезд. Разрешите её в настройках приложения."
    override val gpsOffHint = "Включите её: приложению нужен GPS."
    override val infoTab = "Поездка" to Icons.Outlined.Train
    override fun distance(metres: Double) = when {
        metres < 995 -> "${(metres / 10).roundToInt() * 10} м"
        metres < 9950 -> String.format(Locale("ru"), "%.1f км", metres / 1000)
        else -> "${(metres / 1000).roundToInt()} км"
    }

    override val carrySpeed = .7
    override val trailStep = 40.0
    override val demoRates = listOf(1.0, 5.0, 20.0)
    override val nearPlace = 12f
    override val nearLine = 8f
    override val labelsBelow = true
    override val labelTop = 116f
    override val mapZoom = 9.5..17.0
    override val mapStart = 14.2
    override val routeZoom = 13.0
    override val relief = false
    override val marker = Path().apply {
        addRoundRect(RectF(-4.6f, -9f, 4.6f, 9f), 3f, 3f, Path.Direction.CW)
        moveTo(0f, -15f); lineTo(4f, -10.5f); lineTo(-4f, -10.5f); close()
    }

    @Volatile private var data: Corridor? = null
    /** Reads the assets on the first call: not for the UI thread. */
    @Synchronized fun corridor(app: App): Corridor = data ?: Corridor(app).also { data = it }

    val ride = mutableStateOf<Ride?>(null)
    /** Things behind buildings are shown faintly instead of being left out. */
    val showHidden = mutableStateOf(false)
    /** The place whose label is being checked against the real thing. */
    val checking = mutableStateOf<Place?>(null)

    private var way = Direction(1)
    private var extra: Extra? = null
    private val events = ConcurrentLinkedQueue<String>()
    fun event(text: String) { events += text.replace(',', ' ').replace('\n', ' ') }

    override fun path(r: Route): List<LatLon> {
        val c = data ?: return super.path(r)
        val a = c.line.snap(r.from.pos).s; val b = c.line.snap(r.to.pos).s
        val n = max(1, (abs(b - a) / 40).toInt())
        return (0..n).map { c.line.at(a + (b - a) * it / n) }
    }

    override fun route(app: App, id: String?): Route? {
        val (a, b) = id?.split('-')?.takeIf { it.size == 2 } ?: return null
        return Route(app.airports[a] ?: return null, app.airports[b] ?: return null, true)
    }

    override fun description(app: App, p: Place) = corridor(app).text(p)?.let { tidy(it) }

    override fun onStart(app: App, route: Route?) {
        val c = corridor(app)
        way = Direction(if (route != null && c.line.snap(route.from.pos).s > c.line.snap(route.to.pos).s) -1 else 1)
        turned = false; Flight.simRate = 1.0; ride.value = null; checking.value = null; events.clear()
        // From the very start, in the demonstration too: the heading wanders by tens of degrees in the first seconds after
        // the sensor is switched on, and begins anew after every pause.
        app.attitude.start()
        extra = Extra(app).also { it.start() }
    }

    override fun onStop(app: App) {
        app.attitude.stop()
        extra?.stop(); extra = null
    }

    /**
     * GPS between buildings wanders by tens of metres, which is a lot when the thing looked at is 100 m away: near the
     * line the fix is moved onto it, and the direction and the height come from the line too.
     */
    override fun refine(app: App, f: Fix): Fix {
        val c = corridor(app)
        val n = c.line.snap(f.pos)
        val on = n.off < 60 + min(90f, f.accuracy)
        if (on && f.accuracy < 60 && way.update(n.s)) {
            // Set up before the train moved, with the wrong idea of where it would go.
            if (!turned) app.attitude.yawOffset?.let { app.attitude.yawOffset = wrap180(it + 180) }
            event("direction ${way.sign}")
        }
        turned = way.sure
        ride.value = Ride(f, n.s, n.off, on, way.sign, on && c.line.tunnelAt(n.s))
        val eye = c.line.eyeAt(n.s)
        if (!on) return f.copy(alt = eye, msl = eye, receivedAt = f.measuredAt)
        val track = wrap360(c.line.bearingAt(n.s) + if (way.sign > 0) 0 else 180)
        return f.copy(pos = c.line.at(n.s), alt = eye, msl = eye, track = track, receivedAt = f.measuredAt)
    }
    private var turned = false

    override val logHeader = ",line_s,line_off,line_lat,line_lon,line_track,eye_msl,direction," +
        "mag_qx,mag_qy,mag_qz,mag_qw,mx,my,mz,ax,ay,az,gx,gy,gz,hpa,event"

    override fun logExtra(app: App, shown: Fix): String {
        val r = ride.value
        val e = generateSequence { events.poll() }.joinToString("; ")
        return String.format(Locale.US, ",%.1f,%.1f,%.6f,%.6f,%.1f,%.1f,%d", r?.s ?: 0.0, r?.off ?: 0.0, shown.pos.lat, shown.pos.lon,
            shown.track ?: Double.NaN, shown.alt, r?.sign ?: 0) + (extra?.csv() ?: "") + "," + e
    }

    /** A local train: 0.7 m/s² up and down, 80 km/h between stations, 20 seconds at each. */
    override suspend fun demo(app: App, r: Route, push: (Fix) -> Unit) {
        val c = corridor(app)
        val a = c.line.snap(r.from.pos).s; val b = c.line.snap(r.to.pos).s
        val sign = if (b >= a) 1 else -1
        val stops = c.stops.map { it.s }.filter { it in min(a, b) - 1..max(a, b) + 1 }.let { if (sign > 0) it else it.reversed() }
        var s = a; var v = 0.0; var next = 1; var wait = 8.0
        var t = System.currentTimeMillis()
        while (true) {
            val rate = Flight.simRate
            val p = c.line.at(s)
            val moving = v > 3
            push(Fix(p, c.line.eyeAt(s) + 36.7, c.line.eyeAt(s), v, if (moving) wrap360(c.line.bearingAt(s) + if (sign > 0) 0 else 180) else null,
                0.0, t, 5f, SystemClock.elapsedRealtime(), rate))
            delay(1000)
            var left = rate
            while (left > 0) {
                val dt = min(.25, left)
                left -= dt
                if (wait > 0) { wait -= dt; continue }
                val goal = stops.getOrNull(next) ?: continue
                val gap = (goal - s) * sign
                v = min(min(v + .7 * dt, 22.0), sqrt(2 * .7 * max(0.0, gap)) + .05)
                s += sign * min(gap, v * dt)
                if (gap < 1) { s = goal; v = 0.0; wait = 20.0; next++ }
            }
            t += (1000 * rate).toLong()
        }
    }

    /**
     * What can be seen from the window: every candidate is checked against the roofs in between. Heights of many buildings
     * are only guessed, so a thing has to be clearly behind to count as hidden.
     */
    override suspend fun scene(app: App, f: Fix, contours: Boolean): ArScene = withContext(Dispatchers.Default) {
        val c = corridor(app)
        val enu = Enu(f.pos.lat, f.pos.lon, f.alt)
        val v = FloatArray(3)
        val withHidden = showHidden.value
        val tunnel = ride.value?.tunnel == true
        val items = ArrayList<ArItem>()
        val lines = ArrayList<ArLine>()
        if (!tunnel) for (p in c.places) {
            val d = distance(f.pos, p.pos)
            if (d < 15) continue
            val peak = p.kind == Kind.PEAK || p.kind == Kind.VOLCANO
            val high = p.kind == Kind.BUILDING || p.kind == Kind.TOWER
            val reach = when {
                peak -> 180e3
                high -> max(500.0, p.height * 110.0)
                p.kind == Kind.STATION -> if (p.localName.contains("JB")) 1500.0 else 700.0
                p.kind == Kind.PARK -> 900.0 + p.radius
                p.kind == Kind.RIVER -> 1500.0
                else -> 900.0
            }
            if (d > reach) continue
            var rank = p.score.toDouble() - if (peak) d / 1000 * .2 else 12 * ln(max(60.0, d) / 400)
            if (high) rank += min(25.0, deg(atan(p.height / d)) * 1.5)
            if (rank < 8) continue
            val az = bearing(f.pos, p.pos)
            val top = (p.elevation - f.alt - d * d * .87 / (2 * EARTH_R)) / d
            val sky = c.surface.skyline(f.pos, f.alt, az, d - max(12, p.radius))
            var hidden = sky > top + (if (p.kind == Kind.STATION && d < 700) .15 else if (peak) .0 else .012)
            if (peak && !hidden) hidden = ridge(app, f, az, d) > top + .0008
            if (hidden && !withHidden) continue
            // The top of a near tower is out of the frame: point at the wall instead.
            val h = if (high) min(p.elevation.toDouble(), f.alt + d * tan(rad(STEEP))) else p.elevation.toDouble()
            enu.to(p.lat, p.lon, h, v)
            items += ArItem(p, v[0], v[1], v[2], d / 1000, rank - if (hidden) 60 else 0, hidden)
            if (contours && high && !hidden && d < 3000) for (s in c.roof(p)) lines += roofLines(enu, s, p)
        }
        items.sortByDescending { it.rank }
        if (contours && !tunnel) for (t in app.world.around(f.pos, 1500.0)) for (s in t.shapes) if (s.type == ShapeType.LAKE || s.type == ShapeType.LAND) {
            val h = if (s.type == ShapeType.LAND) 0.0 else c.surface.at(s.xy[0], s.xy[1]).toDouble().coerceAtMost(f.alt - 4)
            val buf = ArrayList<Float>()
            fun flush() { if (buf.size >= 6) lines += ArLine(s.type, buf.toFloatArray()); buf.clear() }
            for (k in 0..s.size) {
                val i = k % s.size
                val q = LatLon(s.xy[2 * i], s.xy[2 * i + 1])
                val d = distance(f.pos, q)
                if (k > 0 && s.isCut(i)) flush()
                if (d > 1500 || c.surface.skyline(f.pos, f.alt, bearing(f.pos, q), d - 15) > (h - f.alt) / d + .02) { flush(); continue }
                enu.to(q.lat, q.lon, h, v)
                buf += v[0]; buf += v[1]; buf += v[2]
            }
            flush()
        }
        val hz = FloatArray(121 * 3)
        for (i in 0..120) { val p = destination(f.pos, i * 3.0, 15e3); enu.to(p.lat, p.lon, 0.0, hz, i * 3) }
        ArScene(enu, items.take(300), lines, hz)
    }

    private fun roofLines(enu: Enu, s: Shape, p: Place): List<ArLine> {
        val n = s.size
        fun ring(h: Double) = FloatArray((n + 1) * 3).also { o -> for (k in 0..n) enu.to(s.xy[2 * (k % n)], s.xy[2 * (k % n) + 1], h, o, 3 * k) }
        val top = ring(p.elevation.toDouble()); val low = ring((p.elevation - p.height).toDouble())
        val out = arrayListOf(ArLine(ShapeType.BUILDING, top))
        if (n <= 12) for (k in 0 until n) out += ArLine(ShapeType.BUILDING, FloatArray(6) { if (it < 3) top[3 * k + it] else low[3 * k + it - 3] })
        return out
    }

    /** Tangent of the highest terrain on the way to a far summit. */
    private fun ridge(app: App, f: Fix, az: Double, dist: Double): Double {
        var best = -1.0; var d = 9000.0
        while (d < dist - 5000) {
            best = max(best, (app.dem.height(destination(f.pos, az, d)) - f.alt - d * d * .87 / (2 * EARTH_R)) / d)
            d += 450
        }
        return best
    }

    override suspend fun lookAt(app: App, f: Fix, view: FloatArray): Target? = withContext(Dispatchers.Default) {
        if (ride.value?.tunnel == true) return@withContext null
        val e = -view[6].toDouble(); val n = -view[7].toDouble(); val u = -view[8].toDouble()
        val az = deg(atan2(e, n))
        val d = corridor(app).surface.hit(f.pos, f.alt, az, u / max(1e-6, hypot(e, n))) ?: return@withContext null
        Target(d / 1000, app.world.whereIs(destination(f.pos, az, d)))
    }

    @Composable override fun Home() = TrainHome()
    @Composable override fun Info(state: FlightState, onPlace: (Place) -> Unit) = RideScreen(state, onPlace)
    @Composable override fun CameraExtras(box: BoxScope, state: FlightState) = CameraTools(box, state)
    @Composable override fun SheetExtras(place: Place, close: () -> Unit) = CheckButton(place, close)
}
