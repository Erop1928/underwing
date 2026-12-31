package engineering.underwing

import android.graphics.*
import android.os.SystemClock
import android.util.LruCache
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlin.math.*

private const val UNIT = 65536.0
private val COLS = World.COLS

/** Drawing paths of a tile, in 1/65536 of the world from its south-west corner. */
private class TilePaths(t: GeoTile) {
    val x0 = mercX(t.west)
    val y0 = mercY(t.south)
    val land = Path()
    val lakes = Path()
    val coast = Path()
    val rivers = Path()
    val borders = Path()
    val regions = Path()
    val parks = Path()
    val rails = Path()
    val roads = Path()
    val buildings = Path()

    init {
        land.fillType = Path.FillType.EVEN_ODD
        lakes.fillType = Path.FillType.EVEN_ODD
        parks.fillType = Path.FillType.EVEN_ODD
        buildings.fillType = Path.FillType.EVEN_ODD
        for (s in t.shapes) {
            fun x(i: Int) = ((mercX(s.xy[2 * i + 1]) - x0) * UNIT).toFloat()
            fun y(i: Int) = ((mercY(s.xy[2 * i]) - y0) * UNIT).toFloat()
            val fill = when (s.type) { ShapeType.LAND -> land; ShapeType.LAKE -> lakes; ShapeType.PARK -> parks; ShapeType.BUILDING -> buildings; else -> null }
            if (fill != null) {
                fill.moveTo(x(0), y(0))
                for (i in 1 until s.size) fill.lineTo(x(i), y(i))
                fill.close()
            }
            val stroke = when (s.type) {
                ShapeType.LAND, ShapeType.LAKE -> coast
                ShapeType.RIVER -> rivers
                ShapeType.BORDER -> borders
                ShapeType.RAIL -> rails
                ShapeType.ROAD -> roads
                ShapeType.COUNTRY, ShapeType.PARK, ShapeType.BUILDING -> continue
                ShapeType.ADMIN1 -> regions
            }
            stroke.moveTo(x(0), y(0))
            for (i in 1 until s.size) if (s.isCut(i)) stroke.moveTo(x(i), y(i)) else stroke.lineTo(x(i), y(i))
            if (s.type.closed && !s.isCut(0)) stroke.lineTo(x(0), y(0))
        }
    }
}

private class MapHit(val rect: RectF, val place: Place)
private class Loaded(val tiles: List<GeoTile>, val paths: List<TilePaths>)

@Composable
fun MapScreen(state: FlightState, onPlace: (Place) -> Unit) {
    val context = LocalContext.current
    val app = context.app
    val dp = context.resources.displayMetrics.density
    val start = state.fix?.pos ?: state.route?.let { along(it.from.pos, it.to.pos, .5) } ?: LatLon(50.0, 60.0)
    var cx by remember { mutableDoubleStateOf(mercX(start.lon)) }
    var cy by remember { mutableDoubleStateOf(mercY(start.lat)) }
    var zoom by remember { mutableDoubleStateOf(vehicle.mapStart) }
    var follow by remember { mutableStateOf(true) }
    var size by remember { mutableStateOf(IntSize(1, 1)) }
    var loaded by remember { mutableStateOf(Loaded(emptyList(), emptyList())) }
    var shadeTick by remember { mutableIntStateOf(0) }
    var clock by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    val pathCache = remember { LruCache<Int, TilePaths>(vehicle.tileCache) }
    val hits = remember { ArrayList<MapHit>() }
    val painter = remember { MapPainter(dp) }
    val world = 256.0 * dp * 2.0.pow(zoom)

    LaunchedEffect(Unit) { while (isActive) { clock = SystemClock.elapsedRealtime(); delay(100) } }
    LaunchedEffect(clock, follow) {
        if (follow) state.fix?.posAt(clock)?.let { cx = mercX(it.lon); cy = mercY(it.lat) }
    }
    DisposableEffect(Unit) { app.attitude.start(); onDispose { app.attitude.stop() } }

    val hw = size.width / 2 / world
    val hh = size.height / 2 / world

    // Database tiles under the screen; reload only when that set changes.
    val col0 = floor((cx - hw) * COLS).toInt()
    val col1 = min(floor((cx + hw) * COLS).toInt(), col0 + COLS - 1)
    fun row(y: Double) = floor((mercLat(y.coerceIn(0.0, 1.0)) + 90) / World.T).toInt().coerceIn(0, World.ROWS - 1)
    val row0 = row(cy + hh)
    val row1 = row(cy - hh)
    LaunchedEffect(col0, col1, row0, row1) {
        val keys = (row0..row1).flatMap { y -> (col0..col1).map { app.world.key(y, it) } }.distinct()
        val t = keys.map { app.world.load(it) }
        val p = withContext(Dispatchers.Default) {
            t.map { g ->
                val k = app.world.key(g.iy, g.ix)
                pathCache.get(k) ?: TilePaths(g).also { pathCache.put(k, it) }
            }
        }
        loaded = Loaded(t, p)
    }

    // Relief tiles, only when few enough of them cover the screen.
    val n = Dem.N
    val sx0 = floor((cx - hw) * n).toInt()
    val sx1 = floor((cx + hw) * n).toInt()
    val sy0 = max(0, floor((cy - hh) * n).toInt())
    val sy1 = min(n - 1, floor((cy + hh) * n).toInt())
    val shades = remember(sx0, sx1, sy0, sy1) {
        if (!vehicle.relief || (sx1 - sx0 + 1) * (sy1 - sy0 + 1) > 60) emptyList() else (sy0..sy1).flatMap { b -> (sx0..sx1).map { a -> a to b } }
    }
    LaunchedEffect(shades) {
        withContext(Dispatchers.Default) {
            for ((x, y) in shades) {
                if (!isActive) break
                val k = Math.floorMod(x, n)
                if (app.dem.peekShade(k, y) == null && app.dem.shade(k, y) != null) shadeTick++
            }
        }
    }

    Box(Modifier.fillMaxSize().clipToBounds().onSizeChanged { size = it }) {
        Canvas(
            Modifier.fillMaxSize()
                .pointerInput(Unit) { detectTapGestures { o -> hits.firstOrNull { it.rect.contains(o.x, o.y) }?.let { onPlace(it.place) } } }
                .pointerInput(Unit) {
                    detectTransformGestures { c, pan, z, _ ->
                        val w0 = 256.0 * dp * 2.0.pow(zoom)
                        val nz = (zoom + ln(z.toDouble()) / ln(2.0)).coerceIn(vehicle.mapZoom)
                        val w1 = 256.0 * dp * 2.0.pow(nz)
                        // Pinching keeps following the aircraft, dragging lets it go.
                        if (z == 1f && pan.getDistance() > 0) follow = false
                        if (!follow) {
                            val px = c.x - size.width / 2
                            val py = c.y - size.height / 2
                            cx = ((cx - pan.x / w0 + px / w0 - px / w1) % 1 + 1) % 1
                            cy = (cy - pan.y / w0 + py / w0 - py / w1).coerceIn(.02, .98)
                        }
                        zoom = nz
                    }
                },
        ) {
            shadeTick
            hits.clear()
            drawIntoCanvas { c ->
                painter.draw(c.nativeCanvas, this.size.width, this.size.height, cx, cy, zoom, world, loaded, shades, app.dem, state, clock, app.attitude.azimuth(), hits)
            }
        }
        Row(Modifier.align(Alignment.TopEnd).padding(12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            state.route?.let { r ->
                Chip("Весь маршрут") {
                    follow = false
                    val xs = r.path.map { wrap180(it.lon - r.from.pos.lon) / 360 }
                    val ys = r.path.map { mercY(it.lat) }
                    cx = ((mercX(r.from.pos.lon) + (xs.min() + xs.max()) / 2) % 1 + 1) % 1
                    cy = (ys.min() + ys.max()) / 2
                    val need = max((xs.max() - xs.min()) / size.width, (ys.max() - ys.min()) / size.height) * 1.3
                    zoom = (ln(1 / (need * 256 * dp)) / ln(2.0)).coerceIn(vehicle.mapZoom.start, vehicle.routeZoom)
                }
            }
            if (!follow && state.fix != null) Chip(vehicle.toVehicle) { follow = true; if (zoom < vehicle.mapStart - 1.6) zoom = vehicle.mapStart }
        }
        if (state.fix == null) Panel(Modifier.align(Alignment.BottomCenter).padding(12.dp)) {
            Text(vehicle.waitGpsShort)
        }
    }
}

private class MapPainter(private val dp: Float) {
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeJoin = Paint.Join.ROUND }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG)
    private val medium = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    private val italic = Typeface.create("sans-serif", Typeface.ITALIC)
    private val bmp = Paint(Paint.FILTER_BITMAP_FLAG)
    private val dst = RectF()

    fun draw(
        c: Canvas, w: Float, h: Float, cx: Double, cy: Double, zoom: Double, world: Double, l: Loaded,
        shades: List<Pair<Int, Int>>, dem: Dem, state: FlightState, clock: Long, azimuth: Double?, hits: MutableList<MapHit>,
    ) {
        // The copy of the world nearest to the centre, so the date line is not special.
        fun sx(x: Double) = (w / 2 + (((x - cx) % 1 + 1.5) % 1 - .5) * world).toFloat()
        fun sy(y: Double) = (h / 2 + (y - cy) * world).toFloat()
        val k = (world / UNIT).toFloat()
        val half = .5 / COLS
        fun each(paint: Paint, width: Float, pick: (TilePaths) -> Path) {
            paint.strokeWidth = width * dp / k
            for (t in l.paths) {
                c.save()
                c.translate(sx(t.x0 + half) - (half * world).toFloat(), sy(t.y0))
                c.scale(k, k)
                c.drawPath(pick(t), paint)
                c.restore()
            }
        }

        c.drawColor(0xFF10283C.toInt())
        fill.color = 0xFF27403A.toInt()
        each(fill, 0f) { it.land }
        val n = Dem.N
        val ts = (world / n).toFloat()
        for ((x, y) in shades) dem.peekShade(Math.floorMod(x, n), y)?.let { b ->
            val left = sx((x + .5) / n) - ts / 2
            val top = sy(y.toDouble() / n)
            dst.set(left, top, left + ts, top + ts)
            c.drawBitmap(b, null, dst, bmp)
        }
        fill.color = 0xFF2F5A41.toInt()
        each(fill, 0f) { it.parks }
        fill.color = 0xFF17405E.toInt()
        each(fill, 0f) { it.lakes }
        line.color = 0xFF4A5A60.toInt()
        each(line, 1.6f) { it.roads }
        line.color = 0xFF7D8D98.toInt()
        each(line, 1f) { it.rails }
        fill.color = 0xFF5C6B74.toInt()
        each(fill, 0f) { it.buildings }
        line.color = 0xFF3F88B8.toInt()
        each(line, if (zoom > 6) 1.4f else .7f) { it.rivers }
        if (zoom > 5) { line.color = 0x40FFFFFF; each(line, .7f) { it.regions } }
        line.color = 0xFF5E93A8.toInt()
        each(line, .8f) { it.coast }
        line.color = 0xB3FF9E8A.toInt()
        each(line, 1.1f) { it.borders }

        fun track(p: List<LatLon>, color: Int, width: Float, dash: Boolean) {
            line.color = color
            line.strokeWidth = width * dp
            line.pathEffect = if (dash) DashPathEffect(floatArrayOf(8 * dp, 6 * dp), 0f) else null
            val path = Path()
            var px = 0f
            p.forEachIndexed { i, q ->
                val x = sx(mercX(q.lon))
                val y = sy(mercY(q.lat))
                if (i == 0 || abs(x - px) > world / 2) path.moveTo(x, y) else path.lineTo(x, y)
                px = x
            }
            c.drawPath(path, line)
            line.pathEffect = null
        }
        val pos = state.fix?.posAt(clock)
        state.route?.let { track(it.path, 0x99FFC45C.toInt(), 2f, true) }
        if (state.trail.isNotEmpty() && pos != null) track(state.trail + pos, 0xFFFFC45C.toInt(), 3f, false)

        labels(c, w, h, zoom, l, ::sx, ::sy, hits)

        if (pos != null) {
            val x = sx(mercX(pos.lon))
            val y = sy(mercY(pos.lat))
            if (azimuth != null) {
                val r = 110 * dp
                fill.shader = RadialGradient(x, y, r, 0x80FFFFFF.toInt(), 0x00FFFFFF, Shader.TileMode.CLAMP)
                c.drawArc(x - r, y - r, x + r, y + r, (azimuth - 90 - 25).toFloat(), 50f, true, fill)
                fill.shader = null
            }
            c.save()
            c.translate(x, y)
            c.rotate((state.fix.track ?: 0.0).toFloat())
            c.scale(dp * 1.9f, dp * 1.9f)
            fill.color = 0xFF0B1220.toInt()
            c.drawPath(vehicle.marker ?: PLANE, fill)
            c.scale(.8f, .8f)
            fill.color = 0xFFFFC45C.toInt()
            c.drawPath(vehicle.marker ?: PLANE, fill)
            c.restore()
        }
    }

    private fun labels(c: Canvas, w: Float, h: Float, zoom: Double, l: Loaded, sx: (Double) -> Float, sy: (Double) -> Float, hits: MutableList<MapHit>) {
        val min = (205 - (zoom - 3) * 27).coerceIn(30.0, 210.0)
        val found = ArrayList<Triple<Place, Float, Float>>()
        for (t in l.tiles) for (p in t.places) {
            if (p.score < min) break // places are sorted by score
            if (p.kind == Kind.AIRPORT && zoom < 6.5) continue
            val x = sx(mercX(p.lon))
            val y = sy(mercY(p.lat))
            if (x > 0 && x < w && y > 0 && y < h) found += Triple(p, x, y)
        }
        found.sortByDescending { it.first.score }
        val placed = ArrayList<RectF>()
        val names = HashSet<String>()
        for ((p, x, y) in found) {
            if (placed.size >= 55) break
            if (p.kind != Kind.CITY && p.name in names) continue
            val area = p.kind == Kind.REGION || p.kind == Kind.SEA || p.kind == Kind.RIVER
            text.typeface = if (area || p.kind == Kind.LAKE) italic else medium
            text.textSize = (if (p.score > 160) 15 else if (p.score > 100) 13 else 12) * dp
            val tw = text.measureText(p.name)
            val r = if (area) RectF(x - tw / 2, y - 9 * dp, x + tw / 2, y + 9 * dp) else RectF(x - 5 * dp, y - 9 * dp, x + 9 * dp + tw, y + 9 * dp)
            if (placed.any { RectF.intersects(it, r) }) continue
            placed += r
            names += p.name
            val color = kindColor(p.kind)
            if (!area) { fill.color = color; c.drawCircle(x, y, 3 * dp, fill) }
            val tx = if (area) r.left else x + 7 * dp
            val ty = y + text.textSize * .35f
            text.style = Paint.Style.STROKE
            text.strokeWidth = 3 * dp
            text.color = 0xCC0B1220.toInt()
            c.drawText(p.name, tx, ty, text)
            text.style = Paint.Style.FILL
            text.color = if (p.kind == Kind.CITY) -1 else color
            c.drawText(p.name, tx, ty, text)
            hits += MapHit(RectF(r).apply { inset(-8 * dp, -10 * dp) }, p)
        }
    }

    private companion object {
        /** Aircraft silhouette pointing north, about 20 units long. */
        val PLANE = Path().apply {
            val half = floatArrayOf(0f, -10f, 1.5f, -7.5f, 1.5f, -2.5f, 9.5f, 2.5f, 9.5f, 4.8f, 1.5f, 2.4f, 1.4f, 6.8f, 3.8f, 8.6f, 3.8f, 10f, 0f, 9f)
            moveTo(half[0], half[1])
            for (i in 1 until half.size / 2) lineTo(half[2 * i], half[2 * i + 1])
            for (i in half.size / 2 - 1 downTo 0) lineTo(-half[2 * i], half[2 * i + 1])
            close()
        }
    }
}
