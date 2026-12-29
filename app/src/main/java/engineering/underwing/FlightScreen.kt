package engineering.underwing

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Map
import androidx.compose.material.icons.outlined.PhotoCamera
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.*

@Composable
fun FlightScreen(state: FlightState) {
    var tab by remember { mutableIntStateOf(1) }
    var place by remember { mutableStateOf<Place?>(null) }
    val tabs = listOf("Камера" to Icons.Outlined.PhotoCamera, "Карта" to Icons.Outlined.Map, vehicle.infoTab)
    Scaffold(containerColor = Night, contentColor = Color.White, bottomBar = {
        NavigationBar(containerColor = CardColor) {
            tabs.forEachIndexed { i, (t, icon) -> NavigationBarItem(tab == i, { tab = i }, { Icon(icon, null) }, label = { Text(t) }) }
        }
    }) { pad ->
        Column(Modifier.padding(pad)) {
            if (state.simulated) DemoBar()
            Box(Modifier.weight(1f)) {
                when (tab) {
                    0 -> ArScreen(state) { place = it }
                    1 -> MapScreen(state) { place = it }
                    else -> vehicle.Info(state) { place = it }
                }
            }
        }
    }
    place?.let { PlaceSheet(it, state.fix) { place = null } }
}

@Composable
private fun DemoBar() {
    var rate by remember { mutableDoubleStateOf(Flight.simRate) }
    Row(Modifier.fillMaxWidth().background(Color(0xFF3A3220)).padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(vehicle.demoTitle, Modifier.weight(1f), color = Amber, fontWeight = FontWeight.SemiBold)
        vehicle.demoRates.forEach { x ->
            TextButton({ rate = x; Flight.simRate = x }) { Text("×${x.toInt()}", color = if (rate == x) Amber else Dim) }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PlaceSheet(p: Place, fix: Fix?, close: () -> Unit) {
    val app = LocalContext.current.app
    val text by produceState<String?>(null, p) { value = app.routes.description(p) }
    val where by produceState("", p) { value = withContext(Dispatchers.Default) { app.world.whereIs(p.pos) } }
    ModalBottomSheet(close, containerColor = CardColor, contentColor = Color.White) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 22.dp).padding(bottom = 32.dp)) {
            Text(p.name, fontSize = 26.sp, fontWeight = FontWeight.Bold)
            if (p.localName.isNotEmpty()) Text(p.localName, color = Dim)
            Spacer(Modifier.height(6.dp))
            Text(listOf(p.kind.title, where).filter { it.isNotEmpty() }.joinToString(" · "), color = Color(kindColor(p.kind)))
            Spacer(Modifier.height(14.dp))
            if (p.population > 0) Line("Население", spaced(p.population.toLong()))
            if (p.height > 0 && p.kind != Kind.STATION) Line("Высота", "${p.height} м")
            if (p.elevation > 0 && !p.kind.built && p.kind != Kind.RIVER && p.kind != Kind.REGION) Line("Высота", "${spaced(p.elevation.toLong())} м")
            fix?.let { Line(vehicle.fromHere, "${vehicle.distance(distance(it.pos, p.pos))} на ${windRose(bearing(it.pos, p.pos))}") }
            vehicle.SheetExtras(p, close)
            text?.let {
                Spacer(Modifier.height(14.dp))
                Text(it, lineHeight = 22.sp)
                Spacer(Modifier.height(6.dp))
                Text("Из Википедии", color = Dim, fontSize = 12.sp)
            }
        }
    }
}

@Composable
internal fun Line(a: String, b: String) = Row(Modifier.fillMaxWidth().padding(vertical = 7.dp)) {
    Text(a, Modifier.weight(1f), color = Dim)
    Spacer(Modifier.width(12.dp))
    Text(b, Modifier.weight(1.2f), fontWeight = FontWeight.Medium, textAlign = TextAlign.End)
}

@Composable
internal fun RowScope.Big(label: String, value: String, unit: String, second: String) = Panel(Modifier.weight(1f)) {
    Text(label, color = Dim, fontSize = 13.sp)
    Row(verticalAlignment = Alignment.Bottom) {
        Text(value, fontSize = 32.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.width(5.dp))
        Text(unit, Modifier.padding(bottom = 5.dp), color = Dim)
    }
    Text(second, color = Dim, fontSize = 13.sp)
}

/** Next sunrise or sunset met on the way: (rising, milliseconds from now). */
private fun nextSun(s: FlightState): Pair<Boolean, Long>? {
    val f = s.fix ?: return null
    val total = s.timeLeft
    val up = sunAltitude(f.pos, f.time) > -.83
    for (m in 2..1440 step 2) {
        val dt = m * 60000L
        val p = if (s.route != null && total != null && total > 0) along(f.pos, s.route.to.pos, min(1.0, dt.toDouble() / total)) else f.pos
        if ((sunAltitude(p, f.time + dt) > -.83) != up) return !up to dt
    }
    return null
}

@Composable
internal fun InfoScreen(s: FlightState, onPlace: (Place) -> Unit) {
    val context = LocalContext.current
    val app = context.app
    val f = s.fix
    var stopping by remember { mutableStateOf(false) }
    val now by rememberUpdatedState(s)
    val where by produceState("") {
        while (true) {
            now.fix?.let { x -> value = withContext(Dispatchers.Default) { app.world.whereIs(x.pos) } }
            delay(3000)
        }
    }
    val town by produceState<Place?>(null) {
        while (true) {
            now.fix?.let { x -> value = withContext(Dispatchers.Default) { app.world.nearestTown(x.pos) } }
            delay(3000)
        }
    }
    val sun by produceState<Pair<Boolean, Long>?>(null) {
        while (true) { value = withContext(Dispatchers.Default) { nextSun(now) }; delay(5000) }
    }
    val ahead by produceState<List<Highlight>>(emptyList()) {
        while (true) {
            val x = now.fix
            val goal = x?.let { now.route?.to?.pos ?: it.track?.let { t -> destination(x.pos, t, 800e3) } }
            if (x != null && goal != null) {
                // Only the next stretch: the whole leg would be recounted for nothing.
                val left = distance(x.pos, goal)
                val end = if (left > 800e3) along(x.pos, goal, 800e3 / left) else goal
                value = if (left > 20e3) app.routes.highlights(x.pos, end, 12).take(7) else emptyList()
            }
            delay(8000)
        }
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        s.route?.let { r ->
            Panel(Modifier.fillMaxWidth()) {
                val pr = s.progress ?: 0.0
                Row {
                    Column(Modifier.weight(1f)) {
                        Text(r.from.iata, fontSize = 24.sp, fontWeight = FontWeight.Bold)
                        Text(r.from.city, color = Dim, fontSize = 13.sp)
                    }
                    Text("${(pr * 100).roundToInt()}%", fontSize = 28.sp, fontWeight = FontWeight.Bold, color = Amber)
                    Column(Modifier.weight(1f), horizontalAlignment = Alignment.End) {
                        Text(r.to.iata, fontSize = 24.sp, fontWeight = FontWeight.Bold)
                        Text(r.to.city, color = Dim, fontSize = 13.sp)
                    }
                }
                Spacer(Modifier.height(10.dp))
                LinearProgressIndicator({ pr.toFloat() }, Modifier.fillMaxWidth().height(8.dp).clip(CircleShape), trackColor = Color(0xFF2A3646), drawStopIndicator = {})
                Spacer(Modifier.height(10.dp))
                val left = s.timeLeft
                val local = SimpleDateFormat("HH:mm", Locale.US).apply { timeZone = TimeZone.getTimeZone(r.to.tz) }
                Line("От вылета", f?.let { "${spaced(distance(r.from.pos, it.pos) / 1000)} км" } ?: "—")
                Line("Осталось", s.remaining?.let { "${spaced(it / 1000)} км" } ?: "—")
                Line("До посадки", left?.let { "около ${duration(it)}" } ?: "—")
                Line("Прибытие по местному", if (left != null && f != null) local.format(Date(f.time + left)) else "—")
                Line("Сейчас в пункте прибытия", local.format(Date(f?.time ?: System.currentTimeMillis())))
            }
        }
        if (f == null) Panel(Modifier.fillMaxWidth()) {
            Text("Ищу спутники", fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
            Text("Поднесите телефон к иллюминатору. GPS работает и в авиарежиме, но первый поиск может занять несколько минут. Видно спутников: ${s.satsSeen}", color = Dim)
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Big("Скорость", spaced(f.speed * 3.6), "км/ч", "${spaced(f.speed * 1.943844)} узлов")
                Big("Высота", spaced(f.msl), "м", "${spaced(f.msl * 3.28084)} футов")
            }
            Panel(Modifier.fillMaxWidth()) {
                Line("Под нами", where.ifEmpty { "—" })
                Line("Ближе всего", town?.let { "${it.name}, ${spaced(distance(f.pos, it.pos) / 1000)} км" } ?: "населённых мест рядом нет")
                Line("Курс", f.track?.let { "${it.roundToInt()}° ${windRose(it)}" } ?: "—")
                Line("Вертикально", if (abs(f.climb) < .7) "ровный полёт" else String.format(Locale.US, "%+.1f м/с", f.climb))
                sun?.let { Line(if (it.first) "Рассвет" else "Закат", "через ${duration(it.second)}") }
                if (!s.simulated) Line("Спутники", "${s.satsUsed} из ${s.satsSeen}, ±${f.accuracy.roundToInt()} м")
            }
        }
        if (ahead.isNotEmpty() && f != null) Panel(Modifier.fillMaxWidth()) {
            Text("Скоро увидим", fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
            ahead.forEach { h ->
                val lead = if (f.speed > 40) "через " + duration((h.atKm * 1e6 / f.speed).toLong()) else "${spaced(h.atKm)} км"
                HighlightRow(h, lead) { onPlace(h.place) }
            }
        }
        OutlinedButton({ stopping = true }, Modifier.fillMaxWidth().height(50.dp)) { Text("Завершить полёт") }
    }
    if (stopping) AlertDialog(
        { stopping = false }, { TextButton({ stopping = false; Flight.stop(context) }) { Text("Завершить") } },
        dismissButton = { TextButton({ stopping = false }) { Text("Продолжить полёт") } }, title = { Text("Завершить полёт?") },
        text = { Text(if (s.simulated) "Демо остановится." else "Запись сохранится, ей можно будет поделиться с главного экрана.") },
    )
}
