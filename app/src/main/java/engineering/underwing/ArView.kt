package engineering.underwing

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlin.math.*

/** [hidden] things are behind something and are drawn faintly. */
internal class ArItem(val place: Place, val e: Float, val n: Float, val u: Float, val km: Double, val rank: Double, val hidden: Boolean = false)
internal class ArLine(val type: ShapeType, val v: FloatArray)

/** Everything around the aircraft in metres from [origin]. */
internal class ArScene(val origin: Enu, val items: List<ArItem>, val lines: List<ArLine>, val horizon: FloatArray)

private class Hit(val rect: RectF, val place: Place)
private class Dot(val x: Float, val y: Float, val box: RectF, val place: Place, val sub: String, val alpha: Int)
internal class Target(val km: Double, val where: String)

private const val REACH = 330e3

internal suspend fun buildScene(app: App, f: Fix, contours: Boolean): ArScene = withContext(Dispatchers.Default) {
    val enu = Enu(f.pos.lat, f.pos.lon, f.msl) // above sea level, like the places and the terrain
    val v = FloatArray(3)
    val tiles = app.world.around(f.pos, REACH)
    val items = ArrayList<ArItem>()
    for (t in tiles) for (p in t.places) {
        val km = distance(f.pos, p.pos) / 1000
        if (km > REACH / 1000) continue
        val fade = when (p.kind) {
            Kind.PEAK, Kind.VOLCANO -> .2
            Kind.REGION, Kind.SEA -> .28
            Kind.LANDMARK, Kind.AIRPORT -> .6
            else -> .36
        }
        val nature = p.kind == Kind.PEAK || p.kind == Kind.VOLCANO || p.kind == Kind.LAKE || p.kind == Kind.ISLAND
        val rank = p.score - km * fade + if (nature) 20 else 0
        val h = max(0, p.elevation).toDouble()
        if (rank < 8 || km * 1000 > horizon(f.msl, h)) continue
        enu.to(p.lat, p.lon, h, v)
        items += ArItem(p, v[0], v[1], v[2], km, rank)
    }
    items.sortByDescending { it.rank }
    val lines = ArrayList<ArLine>()
    if (contours) {
        val dLat = deg(180e3 / EARTH_R)
        val dLon = dLat / max(.05, cos(rad(f.pos.lat)))
        for (t in tiles) for (s in t.shapes) {
            if (s.type == ShapeType.ADMIN1 || s.type == ShapeType.COUNTRY) continue
            val buf = ArrayList<Float>()
            fun flush() {
                if (buf.size >= 6) lines += ArLine(s.type, buf.toFloatArray())
                buf.clear()
            }
            val n = s.size
            val ring = s.type.closed
            for (k in 0..(if (ring) n else n - 1)) {
                val i = k % n
                val la = s.xy[2 * i]
                val lo = s.xy[2 * i + 1]
                if (abs(la - f.pos.lat) > dLat || abs(wrap180(lo - f.pos.lon)) > dLon) { flush(); continue }
                if (k > 0 && s.isCut(i)) flush()
                val h = if (s.type == ShapeType.LAND) 0.0 else app.dem.height(LatLon(la, lo))
                enu.to(la, lo, h, v)
                buf += v[0]; buf += v[1]; buf += v[2]
            }
            flush()
        }
    }
    val hz = FloatArray(121 * 3)
    val r = horizon(f.msl)
    for (i in 0..120) {
        val p = destination(f.pos, i * 3.0, r)
        enu.to(p.lat, p.lon, 0.0, hz, i * 3)
    }
    ArScene(enu, items.take(600), lines, hz)
}

/** First point where the line of sight meets the ground. */
internal suspend fun groundAt(app: App, f: Fix, view: FloatArray): Target? = withContext(Dispatchers.Default) {
    val e = -view[6].toDouble()
    val n = -view[7].toDouble()
    val u = -view[8].toDouble()
    val az = deg(atan2(e, n))
    val slope = u / max(1e-6, hypot(e, n))
    val end = horizon(f.msl, 5000.0)
    var d = 0.0
    while (d < end) {
        val h = f.msl + d * slope + d * d * .87 / (2 * EARTH_R)
        if (h > 9000 && slope > 0) return@withContext null
        val p = destination(f.pos, az, d)
        if (h <= app.dem.height(p)) return@withContext Target(hypot(d, f.msl - h) / 1000, app.world.whereIs(p))
        // Looking almost straight down the ground is a few metres away sideways, so the step follows the slope.
        d += min(max(5.0, h * .1 / max(.02, abs(slope))), d * .02 + 500)
    }
    null
}

/** Focal length in units of the longer frame side. */
private fun focalRatio(c: Context): Float = runCatching {
    val m = c.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    val ch = m.cameraIdList.map { m.getCameraCharacteristics(it) }
        .first { it[CameraCharacteristics.LENS_FACING] == CameraCharacteristics.LENS_FACING_BACK }
    val size = ch[CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE]!!
    ch[CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS]!![0] / max(size.width, size.height)
}.getOrNull()?.takeIf { it in .3f..3f } ?: .75f

@OptIn(ExperimentalCamera2Interop::class)
@Composable
private fun CameraPreview(zoom: Float, onZoomLimits: (Float, Float) -> Unit) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val view = remember { PreviewView(context).apply { implementationMode = PreviewView.ImplementationMode.COMPATIBLE } }
    var camera by remember { mutableStateOf<Camera?>(null) }
    DisposableEffect(owner) {
        val future = ProcessCameraProvider.getInstance(context)
        var disposed = false
        future.addListener({
            if (!disposed) runCatching {
                val b = Preview.Builder()
                // Focus at infinity: otherwise the lens hunts for scratches and reflections on the window.
                Camera2Interop.Extender(b)
                    .setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                    .setCaptureRequestOption(CaptureRequest.LENS_FOCUS_DISTANCE, 0f)
                val p = b.build().also { it.surfaceProvider = view.surfaceProvider }
                val provider = future.get()
                provider.unbindAll()
                camera = provider.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, p).also { c ->
                    c.cameraInfo.zoomState.value?.let { onZoomLimits(max(1f, it.minZoomRatio), min(10f, it.maxZoomRatio)) }
                }
            }
        }, ContextCompat.getMainExecutor(context))
        onDispose {
            disposed = true
            runCatching { if (future.isDone) future.get().unbindAll() }
        }
    }
    LaunchedEffect(zoom, camera) { camera?.cameraControl?.setZoomRatio(zoom) }
    AndroidView({ view }, Modifier.fillMaxSize())
}

@Composable
fun ArScreen(state: FlightState, onPlace: (Place) -> Unit) {
    val context = LocalContext.current
    val app = context.app
    val attitude = app.attitude
    val hasCamera = remember { ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED }
    val focal = remember { focalRatio(context) }
    var zoom by remember { mutableFloatStateOf(1f) }
    var zoomRange by remember { mutableStateOf(1f..1f) }
    var calibrated by remember { mutableStateOf(attitude.yawOffset != null) }
    var contours by remember { mutableStateOf(true) }
    var scene by remember { mutableStateOf<ArScene?>(null) }
    var target by remember { mutableStateOf<Target?>(null) }
    var focus by remember { mutableStateOf<ArItem?>(null) }
    var tick by remember { mutableLongStateOf(0L) }
    var focalPx by remember { mutableFloatStateOf(1000f) }
    val hits = remember { ArrayList<Hit>() }
    val taken = remember { HashMap<Widget, RectF>() } // places of the widgets, in the picture's pixels
    val painter = remember { ArPainter(context.resources.displayMetrics.density) }

    DisposableEffect(Unit) { attitude.start(); onDispose { attitude.stop() } }
    LaunchedEffect(contours) {
        while (isActive) {
            Flight.state.value.fix?.let { scene = vehicle.scene(app, it, contours) }
            delay(1200)
        }
    }
    LaunchedEffect(Unit) {
        val m = FloatArray(9)
        while (isActive) {
            val f = Flight.state.value.fix
            target = if (f != null && attitude.viewMatrix(m)) vehicle.lookAt(app, f, m) else null
            delay(400)
        }
    }
    LaunchedEffect(Unit) { while (isActive) withFrameNanos { tick = it } }

    Box(Modifier.fillMaxSize()) {
        if (hasCamera) CameraPreview(zoom) { a, b -> zoomRange = a..max(a, b) }
        Canvas(
            Modifier.fillMaxSize().clipToBounds()
                .pointerInput(Unit) { detectTapGestures { o -> hits.firstOrNull { it.rect.contains(o.x, o.y) }?.let { onPlace(it.place) } } }
                .pointerInput(Unit) {
                    detectTransformGestures { _, pan, z, _ ->
                        if (z != 1f) zoom = (zoom * z).coerceIn(zoomRange)
                        attitude.yawOffset?.let { y ->
                            attitude.yawOffset = wrap180(y - deg(atan((pan.x / focalPx).toDouble())))
                            attitude.pitchOffset = (attitude.pitchOffset - atan((pan.y / focalPx).toDouble())).coerceIn(-.35, .35)
                        }
                    }
                },
        ) {
            tick
            // The 4:3 frame fills the view, so its long side is whichever of the two covers the screen.
            focalPx = focal * max(size.height, size.width * 4 / 3) * zoom
            hits.clear()
            val s = scene
            val f = state.fix
            if (s != null && f != null && calibrated) drawIntoCanvas {
                focus = painter.draw(it.nativeCanvas, size.width, size.height, focalPx, s, f, attitude, hits, taken.values)
            }
        }

        if (!calibrated) {
            Calibration(state.fix) { side -> state.fix?.track?.let { attitude.calibrate(it + side); calibrated = true } }
        } else {
            // The widget settings button sits at the left; on a narrow screen the chips wrap instead of covering it.
            FlowRow(Modifier.align(Alignment.TopEnd).padding(start = 64.dp, top = 12.dp, end = 12.dp), Arrangement.spacedBy(8.dp, Alignment.End), Arrangement.spacedBy(8.dp)) {
                Chip(if (contours) "Скрыть контуры" else "Показать контуры") { contours = !contours }
                Chip("Настроить заново") { attitude.yawOffset = null; calibrated = false }
            }
            val t = target
            val p = focus
            val covered = vehicle.CameraExtras(this, state)
            Widgets(state, taken)
            if (!covered && (t != null || p != null)) Panel(Modifier.align(Alignment.BottomCenter).padding(12.dp).fillMaxWidth(), p?.let { { onPlace(it.place) } }) {
                Text(p?.place?.name ?: t!!.where, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                val km = p?.km ?: t!!.km
                Text(listOfNotNull(p?.place?.kind?.title, vehicle.distance(km * 1000)).joinToString(" · "), color = Dim, fontSize = 14.sp)
            }
        }
        var read by remember { mutableStateOf(false) }
        if (attitude.available && attitude.silent && calibrated && !read) Panel(Modifier.align(Alignment.BottomCenter).padding(12.dp, 0.dp, 12.dp, 104.dp).fillMaxWidth(), { read = true }) {
            Text("Гироскоп телефона молчит: повороты вбок не видны. Держите телефон прямо к окну, а подписи подвиньте пальцем. Обычно помогает перезагрузка телефона.", fontSize = 14.sp)
            Text("Нажмите, чтобы скрыть", color = Dim, fontSize = 13.sp)
        }
        if (!attitude.available) Panel(Modifier.align(Alignment.Center).padding(24.dp)) {
            Text("В этом телефоне нет гироскопа, подписи через камеру работать не будут. Пользуйтесь картой.")
        }
    }
}

@Composable
private fun BoxScope.Calibration(fix: Fix?, onSide: (Double) -> Unit) {
    Panel(Modifier.align(Alignment.Center).padding(20.dp)) {
        Text("Где ваше окно?", fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(8.dp))
        if (fix?.track == null) {
            Text(
                if (fix == null) vehicle.waitGps else vehicle.noTrack, color = Dim,
            )
        } else {
            Text(vehicle.aim, color = Dim)
            Spacer(Modifier.height(16.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button({ onSide(-90.0) }, Modifier.weight(1f).height(52.dp)) { Text("Слева") }
                Button({ onSide(90.0) }, Modifier.weight(1f).height(52.dp)) { Text("Справа") }
            }
            Spacer(Modifier.height(12.dp))
            Text(vehicle.dragHint, color = Dim, fontSize = 13.sp)
        }
    }
}

private class ArPainter(private val dp: Float) {
    private val m = FloatArray(9)
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = -1; textSize = 14 * dp; typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL) }
    private val small = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFC9D3E0.toInt(); textSize = 11 * dp }
    private val box = Paint(Paint.ANTI_ALIAS_FLAG)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val placed = ArrayList<RectF>()
    private val names = HashSet<String>()
    private val dots = ArrayList<Dot>()
    private val me = FloatArray(3)
    private val out = FloatArray(3)

    /** To camera axes: right, up, depth. */
    private fun view(e: Float, n: Float, u: Float) {
        val x = e - me[0]
        val y = n - me[1]
        val z = u - me[2]
        out[0] = m[0] * x + m[1] * y + m[2] * z
        out[1] = m[3] * x + m[4] * y + m[5] * z
        out[2] = -(m[6] * x + m[7] * y + m[8] * z)
    }

    private fun polyline(c: android.graphics.Canvas, v: FloatArray, w: Float, h: Float, f: Float) {
        var px = 0f
        var py = 0f
        var ok = false
        for (i in 0 until v.size / 3) {
            view(v[3 * i], v[3 * i + 1], v[3 * i + 2])
            if (out[2] > vehicle.nearLine) {
                val x = w / 2 + f * out[0] / out[2]
                val y = h / 2 - f * out[1] / out[2]
                val near = abs(x - w / 2) < 3 * w && abs(y - h / 2) < 3 * h
                if (ok && near) c.drawLine(px, py, x, y, line)
                px = x; py = y; ok = near
            } else ok = false
        }
    }

    /** Returns the object nearest to the centre of the frame. */
    fun draw(c: android.graphics.Canvas, w: Float, h: Float, f: Float, s: ArScene, fix: Fix, a: Attitude, hits: MutableList<Hit>, taken: Collection<RectF>): ArItem? {
        if (!a.viewMatrix(m)) return null
        val now = fix.posAt(SystemClock.elapsedRealtime())
        s.origin.to(now.lat, now.lon, fix.msl, me)
        line.strokeWidth = 1.5f * dp
        for (l in s.lines) {
            line.color = when (l.type) {
                ShapeType.LAND -> 0xCCFFE2A8.toInt()
                ShapeType.BORDER -> 0x99FF8A7A.toInt()
                ShapeType.BUILDING -> 0xB3FFC45C.toInt()
                else -> 0xB36EC6FF.toInt()
            }
            polyline(c, l.v, w, h, f)
        }
        line.color = 0x80FFFFFF.toInt()
        line.strokeWidth = dp
        polyline(c, s.horizon, w, h, f)

        placed.clear()
        placed += taken
        names.clear()
        dots.clear()
        var best: ArItem? = null
        var bestD = 70 * dp
        for (it in s.items) {
            if (dots.size >= 14) break
            view(it.e, it.n, it.u)
            if (out[2] < vehicle.nearPlace) continue
            val x = w / 2 + f * out[0] / out[2]
            val y = h / 2 - f * out[1] / out[2]
            if (x < 0 || x > w || y < 0 || y > h) continue
            val p = it.place
            if (p.kind != Kind.CITY && p.name in names) continue
            // One label per spot: a crowd of suburbs would hide the ground.
            if (dots.any { d -> hypot(d.x - x, d.y - y) < 34 * dp }) continue
            val summit = p.kind == Kind.PEAK || p.kind == Kind.VOLCANO
            val sub = vehicle.distance(it.km * 1000) + if (summit) " · ${p.elevation} м" else ""
            val tw = max(text.measureText(p.name), small.measureText(sub)) + 18 * dp
            val th = 36 * dp
            val left = (x - tw / 2).coerceIn(4 * dp, max(4 * dp, w - tw - 4 * dp))
            var r: RectF? = null
            for (step in 1..5) {
                val top = y - step * (th + 4 * dp) - 8 * dp
                val q = RectF(left, top, left + tw, top + th)
                if (top > vehicle.labelTop * dp && placed.none { o -> RectF.intersects(o, q) }) { r = q; break }
            }
            if (r == null && vehicle.labelsBelow) RectF(left, y + 12 * dp, left + tw, y + 12 * dp + th).let { q ->
                if (q.top > vehicle.labelTop * dp && placed.none { o -> RectF.intersects(o, q) }) r = q
            }
            if (r == null) continue
            placed += r
            names += p.name
            dots += Dot(x, y, r, p, sub, if (it.hidden) 150 else 255)
            hits += Hit(r, p)
            val d = hypot(x - w / 2, y - h / 2)
            if (d < bestD) { bestD = d; best = it }
        }
        // Leader lines go under all the plates.
        line.strokeWidth = 1.2f * dp
        for (d in dots) {
            line.color = kindColor(d.place.kind)
            line.alpha = d.alpha
            box.color = line.color
            c.drawLine(d.x, d.y, d.x.coerceIn(d.box.left + 8 * dp, d.box.right - 8 * dp), if (d.box.top > d.y) d.box.top else d.box.bottom, line)
            c.drawCircle(d.x, d.y, 4 * dp, box)
        }
        for (d in dots) {
            box.color = 0xE60B1220.toInt()
            box.alpha = min(0xE6, d.alpha)
            text.alpha = d.alpha
            c.drawRoundRect(d.box, 8 * dp, 8 * dp, box)
            c.drawText(d.place.name, d.box.left + 9 * dp, d.box.top + 16 * dp, text)
            small.color = kindColor(d.place.kind)
            small.alpha = d.alpha
            c.drawText(d.sub, d.box.left + 9 * dp, d.box.top + 30 * dp, small)
        }
        line.color = -1
        line.strokeWidth = 1.5f * dp
        c.drawCircle(w / 2, h / 2, 14 * dp, line)
        box.color = -1
        c.drawCircle(w / 2, h / 2, 2 * dp, box)
        return best
    }
}
