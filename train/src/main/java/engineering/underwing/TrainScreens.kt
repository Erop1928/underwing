package engineering.underwing

import android.app.Activity
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.PixelCopy
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.SwapVert
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.*

private val Yellow = Color(0xFFFFD400)
/** A local train covers 60 km in about 97 minutes, stops included. */
private const val AVERAGE = 10.3

@Composable
private fun Code(code: String) = Box(Modifier.clip(RoundedCornerShape(6.dp)).background(Yellow).padding(horizontal = 7.dp, vertical = 2.dp)) {
    Text(code, color = Night, fontSize = 14.sp, fontWeight = FontWeight.Bold)
}

@Composable
fun TrainHome() {
    val context = LocalContext.current
    val app = context.app
    val prefs = remember { context.getSharedPreferences("train", 0) }
    var from by remember { mutableStateOf(prefs.getString("from", null) ?: "JB01") }
    var to by remember { mutableStateOf(prefs.getString("to", null) ?: "JB39") }
    var picking by remember { mutableIntStateOf(0) }
    val start = rememberStart()
    val data by produceState<Corridor?>(null) { value = withContext(Dispatchers.IO) { Train.corridor(app) } }
    fun save() = prefs.edit().putString("from", from).putString("to", to).apply()

    if (picking != 0) {
        BackHandler { picking = 0 }
        Stations(if (picking == 1) "Откуда" else "Куда", app.airports.all.filter { it.iata != if (picking == 1) to else from }) {
            if (picking == 1) from = it.iata else to = it.iata
            save(); picking = 0
        }
        return
    }
    val a = app.airports[from] ?: return
    val b = app.airports[to] ?: return
    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = WindowInsets.safeDrawing.add(WindowInsets(16.dp, 16.dp, 16.dp, 24.dp)).asPaddingValues(),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        item {
            Text("Underwing JB", fontSize = 34.sp, fontWeight = FontWeight.Bold)
            Text("Что видно из окна поезда Тюо–Собу", color = Dim, fontSize = 16.sp)
        }
        item {
            Panel(Modifier.fillMaxWidth()) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Place("Откуда", a) { picking = 1 }
                        Place("Куда", b) { picking = 2 }
                    }
                    IconButton({ val x = from; from = to; to = x; save() }) { Icon(Icons.Outlined.SwapVert, "Поменять местами", tint = Dim) }
                }
                Spacer(Modifier.height(12.dp))
                val route = remember(from, to) { Route(a, b, true) }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button({ start(route, false) }, Modifier.weight(1f).height(52.dp), data != null) { Text(if (data == null) "Загружаю карту" else "Начать поездку", fontSize = 16.sp) }
                    OutlinedButton({ start(route, true) }, Modifier.height(52.dp), data != null) { Text("Демо") }
                }
            }
        }
        item {
            Panel(Modifier.fillMaxWidth()) {
                Text("Как проверять", fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(6.dp))
                listOf(
                    "Сядьте у окна и нажмите «Начать поездку». Интернет не нужен.",
                    "На прямом участке откройте «Камеру», направьте телефон прямо в окно и выберите сторону.",
                    "Нажмите на подпись, затем «Сверить точность». Наведите прицел на сам объект и нажмите «Навёл».",
                    "Повторите через 5, 15 и 30 минут, не перенастраивая: так видно, насколько уплывает гироскоп.",
                    "Если что-то не так, нажмите «Снимок»: кадр с подписями попадёт в запись.",
                ).forEachIndexed { i, t ->
                    Row(Modifier.padding(vertical = 4.dp)) {
                        Text("${i + 1}", Modifier.width(22.dp), color = Yellow, fontWeight = FontWeight.Bold)
                        Text(t, fontSize = 14.sp, lineHeight = 20.sp)
                    }
                }
            }
        }
        item { Recordings() }
        item {
            Text(
                "Карта: © участники OpenStreetMap, лицензия ODbL 1.0 (openstreetmap.org/copyright). Рельеф: Geospatial Information Authority of Japan (国土地理院), " +
                    "Mapzen Terrain Tiles. Горы: GeoNames (CC BY 4.0). Названия и описания: Wikidata, Википедия (CC BY-SA 4.0). Высота части зданий оценена по этажам или типу.",
                color = Dim, fontSize = 12.sp,
            )
        }
    }
}

@Composable
private fun Place(label: String, a: Airport, onClick: () -> Unit) = Column(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 6.dp)) {
    Text(label, color = Dim, fontSize = 13.sp)
    Row(verticalAlignment = Alignment.CenterVertically) {
        Code(a.iata)
        Spacer(Modifier.width(10.dp))
        Text(a.city, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.width(8.dp))
        Text(a.name, color = Dim, fontSize = 14.sp)
    }
}

@Composable
private fun Stations(title: String, all: List<Airport>, onPick: (Airport) -> Unit) = LazyColumn(
    Modifier.fillMaxSize(), contentPadding = WindowInsets.safeDrawing.add(WindowInsets(16.dp, 16.dp, 16.dp, 24.dp)).asPaddingValues(),
) {
    item { Text(title, Modifier.padding(bottom = 8.dp), fontSize = 24.sp, fontWeight = FontWeight.SemiBold) }
    items(all, key = { it.iata }) { a ->
        Row(Modifier.fillMaxWidth().clickable { onPick(a) }.padding(vertical = 11.dp), verticalAlignment = Alignment.CenterVertically) {
            Code(a.iata)
            Spacer(Modifier.width(12.dp))
            Text(a.city, Modifier.weight(1f), fontSize = 17.sp)
            Text(a.name, color = Dim)
        }
    }
}

@Composable
fun RideScreen(s: FlightState, onPlace: (Place) -> Unit) {
    val context = LocalContext.current
    val app = context.app
    val ride by Train.ride
    val f = s.fix
    val r = ride
    var stopping by remember { mutableStateOf(false) }
    val c = remember { Train.corridor(app) }
    val latest by rememberUpdatedState(f)
    val where by produceState("") {
        while (true) {
            latest?.let { x -> value = withContext(Dispatchers.Default) { app.world.whereIs(x.pos) } }
            delay(3000)
        }
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (f == null || r == null) Panel(Modifier.fillMaxWidth()) {
            Text("Ищу спутники", fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
            Text("Поднесите телефон к окну. Видно спутников: ${s.satsSeen}", color = Dim)
        } else {
            val goal = s.route?.let { x -> c.stops.find { it.code == x.to.iata } }
            val begin = s.route?.let { x -> c.stops.find { it.code == x.from.iata } }
            val order = if (r.sign > 0) c.stops else c.stops.reversed()
            val standing = if (f.speed < 1.5) order.minByOrNull { abs(it.s - r.s) }?.takeIf { abs(it.s - r.s) < 150 } else null
            // The goal only bounds the list while the train really goes there.
            val towards = goal != null && (goal.s - r.s) * r.sign > -150
            val ahead = order.filter { st -> st != standing && (st.s - r.s) * r.sign > 0 && (!towards || (goal!!.s - st.s) * r.sign >= 0) }
            val next = ahead.firstOrNull()
            Panel(Modifier.fillMaxWidth()) {
                Text(if (standing != null) "Стоим" else if (next != null) "Следующая" else "Приехали", color = Dim, fontSize = 13.sp)
                (standing ?: next ?: goal)?.let { st ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Code(st.code)
                        Spacer(Modifier.width(10.dp))
                        Text(st.name, Modifier.weight(1f), fontSize = 26.sp, fontWeight = FontWeight.Bold)
                        Text(st.airport.name, color = Dim, fontSize = 18.sp)
                    }
                    if (standing == null) Text("через ${Train.distance(abs(st.s - r.s))}", color = Yellow, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                    else next?.let { Text("Дальше ${it.name}, ${Train.distance(abs(it.s - r.s))}", color = Dim) }
                }
                if (goal != null && begin != null && towards) {
                    val whole = abs(goal.s - begin.s)
                    val left = max(0.0, (goal.s - r.s) * r.sign)
                    Spacer(Modifier.height(12.dp))
                    LinearProgressIndicator({ (1 - left / max(1.0, whole)).toFloat().coerceIn(0f, 1f) }, Modifier.fillMaxWidth().height(8.dp).clip(CircleShape),
                        color = Yellow, trackColor = Color(0xFF2A3646), drawStopIndicator = {})
                    Spacer(Modifier.height(8.dp))
                    Line("До станции ${goal.name}", Train.distance(left))
                    Line("Осталось", "${ahead.size} ${stations(ahead.size)}, около ${duration((left / AVERAGE * 1000).toLong())}")
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Big("Скорость", "${(f.speed * 3.6).roundToInt()}", "км/ч", "курс ${f.track?.let { "${it.roundToInt()}° ${windRose(it)}" } ?: "—"}")
                Big("GPS", "±${f.accuracy.roundToInt()}", "м", if (s.simulated) "демо" else "спутников: ${s.satsUsed} из ${s.satsSeen}")
            }
            Panel(Modifier.fillMaxWidth()) {
                Line("Вокруг", where.ifEmpty { "—" })
                Line("От линии по GPS", if (r.onLine) "${r.off.roundToInt()} м" else "${Train.distance(r.off)}, не на линии JB")
                Line("Высота глаз по карте", "${f.alt.roundToInt()} м над морем")
                Line("Высота по GPS", "${r.raw.msl.roundToInt()} м над морем")
            }
            if (ahead.size > 1) Panel(Modifier.fillMaxWidth()) {
                Text("Дальше по линии", fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(4.dp))
                ahead.take(8).forEach { st ->
                    val place = remember(st.code) { c.places.find { it.kind == Kind.STATION && it.localName.endsWith(st.code) } }
                    Row(Modifier.fillMaxWidth().clickable(place != null) { place?.let(onPlace) }.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Code(st.code)
                        Spacer(Modifier.width(10.dp))
                        Text(st.name, Modifier.weight(1f))
                        Text(Train.distance(abs(st.s - r.s)), color = Dim)
                    }
                }
            }
        }
        OutlinedButton({ stopping = true }, Modifier.fillMaxWidth().height(50.dp)) { Text("Завершить поездку") }
    }
    if (stopping) AlertDialog(
        { stopping = false }, { TextButton({ stopping = false; Flight.stop(context) }) { Text("Завершить") } },
        dismissButton = { TextButton({ stopping = false }) { Text("Ехать дальше") } }, title = { Text("Завершить поездку?") },
        text = { Text(if (s.simulated) "Демо остановится." else "Запись сохранится, ей можно будет поделиться с главного экрана.") },
    )
}

private fun stations(n: Int) = when {
    n % 100 in 11..14 -> "станций"
    n % 10 == 1 -> "станция"
    n % 10 in 2..4 -> "станции"
    else -> "станций"
}

@Composable
fun CheckButton(p: Place, close: () -> Unit) {
    if (p.kind == Kind.RIVER || p.kind == Kind.PARK) return
    Spacer(Modifier.height(12.dp))
    Button({ Train.checking.value = p; close() }, Modifier.fillMaxWidth().height(50.dp)) { Text("Сверить точность") }
}

/** Camera direction minus the true one, in degrees; [down] is null when the top cannot be aimed at. */
private class Miss(val right: Double, val down: Double?, val metres: Double)

private fun measure(app: App, f: Fix, p: Place): Miss? {
    val m = FloatArray(9)
    if (!app.attitude.viewMatrix(m)) return null
    val now = f.posAt(SystemClock.elapsedRealtime())
    val v = FloatArray(3)
    Enu(now.lat, now.lon, f.alt).to(p.lat, p.lon, p.elevation.toDouble(), v)
    val d = hypot(v[0], v[1]).toDouble()
    val az = deg(atan2(-m[6], -m[7]).toDouble()); val el = deg(asin((-m[8]).coerceIn(-1f, 1f)).toDouble())
    val top = deg(atan2(v[2].toDouble(), d))
    return Miss(wrap180(az - deg(atan2(v[0], v[1]).toDouble())), if (top < STEEP && p.kind != Kind.STATION) el - top else null, d)
}

private fun degrees(x: Double) = String.format(Locale("ru"), "%.1f°", abs(x))

@Composable
fun CameraTools(box: BoxScope, state: FlightState): Boolean = with(box) {
    val context = LocalContext.current
    val app = context.app
    val ride by Train.ride
    var hidden by Train.showHidden
    var place by Train.checking
    var miss by remember(place) { mutableStateOf<Miss?>(null) }
    var shooting by remember { mutableStateOf(false) }
    val p = place
    val f = state.fix
    if (!shooting) Row(Modifier.align(Alignment.TopEnd).padding(top = 64.dp, end = 12.dp), Arrangement.spacedBy(8.dp)) {
        Chip("Снимок") { shooting = true }
        Chip(if (hidden) "Скрыть заслонённое" else "Показать заслонённое") { hidden = !hidden }
    }
    LaunchedEffect(shooting) {
        if (shooting) {
            delay(120) // The buttons leave the picture first.
            snapshot(context as Activity)
            shooting = false
        }
    }
    when {
        p != null && f != null -> Panel(Modifier.align(Alignment.BottomCenter).padding(12.dp).fillMaxWidth()) {
            val x = miss
            Text(p.name, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
            if (x == null) {
                Text(if (p.kind == Kind.STATION) "Наведите прицел на середину станции." else "Наведите прицел на самый верх настоящего объекта, а не на подпись.", color = Dim)
                Spacer(Modifier.height(12.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Button({
                        miss = measure(app, f, p)?.also {
                            Train.event(String.format(Locale.US, "check %s | az %+.2f | el %s | dist %.0f", p.name, it.right, it.down?.let { d -> "%+.2f".format(Locale.US, d) } ?: "-", it.metres))
                        }
                    }, Modifier.weight(1f).height(50.dp)) { Text("Навёл") }
                    OutlinedButton({ place = null }, Modifier.height(50.dp)) { Text("Отмена") }
                }
            } else {
                // The camera looks too far right by the app's reckoning, so the label is drawn too far left.
                val side = "подпись ${if (x.right > 0) "левее" else "правее"} на ${degrees(x.right)}"
                val high = x.down?.let { ", ${if (it > 0) "ниже" else "выше"} на ${degrees(it)}" } ?: ""
                Text(side.replaceFirstChar { it.uppercase() } + high, fontSize = 17.sp)
                Text("До объекта ${Train.distance(x.metres)}, вбок это ${(x.metres * tan(rad(abs(x.right).coerceAtMost(80.0)))).roundToInt()} м. Замер записан.", color = Dim, fontSize = 14.sp)
                Spacer(Modifier.height(12.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Button({ place = null }, Modifier.weight(1f).height(50.dp)) { Text("Готово") }
                    OutlinedButton({
                        app.attitude.yawOffset?.let { app.attitude.yawOffset = wrap180(it - x.right) }
                        x.down?.let { app.attitude.pitchOffset = (app.attitude.pitchOffset + rad(it)).coerceIn(-.35, .35) }
                        Train.event("corrected by ${p.name}")
                        place = null
                    }, Modifier.height(50.dp)) { Text("Исправить по нему") }
                }
            }
            true
        }
        ride?.tunnel == true -> Panel(Modifier.align(Alignment.BottomCenter).padding(12.dp).fillMaxWidth()) { Text("Едем в тоннеле, подписи вернутся после него.") }
        else -> return@with false
    }
    true
}

/** Saves the screen, picture and labels together, next to the log. */
private fun snapshot(a: Activity) {
    val name = (Flight.log?.nameWithoutExtension ?: "demo") + "_" + SimpleDateFormat("HHmmss", Locale.US).format(Date()) + ".jpg"
    val v = a.window.decorView
    val b = Bitmap.createBitmap(v.width, v.height, Bitmap.Config.ARGB_8888)
    PixelCopy.request(a.window, b, { res ->
        val ok = res == PixelCopy.SUCCESS && runCatching {
            File(Logs.dir(a).apply { mkdirs() }, name).outputStream().use { b.compress(Bitmap.CompressFormat.JPEG, 88, it) }
        }.isSuccess
        if (ok) Train.event("photo $name")
        Toast.makeText(a, if (ok) "Снимок сохранён в записи" else "Снимок не удался", Toast.LENGTH_SHORT).show()
    }, Handler(Looper.getMainLooper()))
}
