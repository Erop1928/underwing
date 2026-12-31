package engineering.underwing

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import kotlin.math.*

val Night = Color(0xFF0B1220)
val CardColor = Color(0xFF16202F)
val Dim = Color(0xFFA9B6C6)
val Amber = Color(0xFFFFC45C)

fun kindColor(k: Kind): Int = when (k) {
    Kind.CITY -> 0xFFFFC45C
    Kind.PEAK -> 0xFFE9B08C
    Kind.VOLCANO -> 0xFFFF7F66
    Kind.LAKE, Kind.RIVER, Kind.SEA -> 0xFF7CC8F5
    Kind.ISLAND -> 0xFF8EE0B0
    Kind.AIRPORT -> 0xFFC3B5FF
    Kind.LANDMARK -> 0xFFF59BD0
    Kind.REGION -> 0xFFB9D8A6
    Kind.STATION -> 0xFFFFE04A
    Kind.BUILDING -> 0xFFC9D3E0
    Kind.TOWER -> 0xFFFF9E7A
    Kind.TEMPLE -> 0xFFF59BD0
    Kind.PARK -> 0xFF8EE0B0
}.toInt()

fun spaced(n: Long): String = String.format(Locale.US, "%,d", n).replace(',', ' ')
fun spaced(n: Double) = spaced(n.roundToLong())
fun duration(ms: Long): String {
    val m = max(0, ms / 60000)
    return if (m >= 60) "${m / 60} ч ${m % 60} мин" else "$m мин"
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(SystemBarStyle.dark(0), SystemBarStyle.dark(0))
        val colors = darkColorScheme(
            primary = Amber, onPrimary = Night, background = Night, surface = CardColor, surfaceContainerLow = CardColor,
            surfaceContainer = CardColor, surfaceContainerHigh = CardColor, secondaryContainer = Color(0xFF3A3220), onSecondaryContainer = Amber,
        )
        setContent {
            MaterialTheme(colors) {
                Surface(Modifier.fillMaxSize(), color = Night, contentColor = Color.White) {
                    val state by Flight.state.collectAsStateWithLifecycle()
                    LaunchedEffect(state.active) {
                        val keep = WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                        if (state.active) window.addFlags(keep) else window.clearFlags(keep)
                    }
                    if (state.active) FlightScreen(state) else vehicle.Home()
                }
            }
        }
    }
}

@Composable
fun Panel(modifier: Modifier = Modifier, onClick: (() -> Unit)? = null, content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier.clip(RoundedCornerShape(18.dp)).background(CardColor.copy(alpha = .93f))
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier).padding(16.dp),
        content = content,
    )
}

@Composable
fun Chip(text: String, onClick: () -> Unit) {
    Box(
        Modifier.height(44.dp).clip(CircleShape).background(CardColor.copy(alpha = .9f)).clickable(onClick = onClick).padding(horizontal = 16.dp),
        Alignment.Center,
    ) { Text(text, fontSize = 14.sp) }
}

/** Asks for the permissions, then starts the recording or the demonstration. */
@Composable
internal fun rememberStart(): (Route?, Boolean) -> Unit {
    val context = LocalContext.current
    val app = context.app
    var pending by remember { mutableStateOf<Pair<Route?, Boolean>?>(null) }
    var refused by remember { mutableStateOf(false) }
    var gpsOff by remember { mutableStateOf(false) }

    fun granted(p: String) = ContextCompat.checkSelfPermission(context, p) == PackageManager.PERMISSION_GRANTED
    fun go(r: Route?, demo: Boolean) {
        app.attitude.yawOffset = null
        Flight.start(context, r, demo)
    }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        pending?.let { (r, demo) -> if (granted(Manifest.permission.ACCESS_FINE_LOCATION)) go(r, demo) else refused = true }
        pending = null
    }
    fun start(r: Route?, demo: Boolean) {
        val lm = context.getSystemService(LocationManager::class.java)
        if (!demo && !lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) { gpsOff = true; return }
        val need = buildList {
            add(Manifest.permission.ACCESS_FINE_LOCATION)
            add(Manifest.permission.ACCESS_COARSE_LOCATION)
            add(Manifest.permission.CAMERA)
            if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
        }.filter { !granted(it) }
        // A refused camera or notification still allows flying with the map.
        if (need.isEmpty()) go(r, demo) else { pending = r to demo; ask.launch(need.toTypedArray()) }
    }
    if (refused) AlertDialog(
        { refused = false }, { TextButton({ refused = false }) { Text("Понятно") } }, title = { Text("Нужна геопозиция") },
        text = { Text(vehicle.whyLocation) },
    )
    if (gpsOff) AlertDialog(
        { gpsOff = false },
        { TextButton({ gpsOff = false; context.startActivity(Intent(android.provider.Settings.ACTION_LOCATION_SOURCE_SETTINGS)) }) { Text("Открыть настройки") } },
        title = { Text("Геолокация выключена") }, text = { Text(vehicle.gpsOffHint) },
    )
    return ::start
}

@Composable
internal fun FlightHome() {
    val app = LocalContext.current.app
    val routes by app.routes.list.collectAsStateWithLifecycle()
    var adding by remember { mutableStateOf(false) }
    val start = rememberStart()
    if (adding) {
        BackHandler { adding = false }
        AddRoute { adding = false }
        return
    }
    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = WindowInsets.safeDrawing.add(WindowInsets(16.dp, 16.dp, 16.dp, 24.dp)).asPaddingValues(),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        item {
            Text("Underwing", fontSize = 34.sp, fontWeight = FontWeight.Bold)
            Text("Узнайте, что под крылом", color = Dim, fontSize = 16.sp)
        }
        items(routes, key = { it.id }) { r -> RouteCard(r, { start(r, false) }, { start(r, true) }) }
        item {
            Button({ adding = true }, Modifier.fillMaxWidth().height(54.dp)) {
                Icon(Icons.Outlined.Add, null)
                Spacer(Modifier.width(8.dp))
                Text("Добавить маршрут", fontSize = 16.sp)
            }
            Spacer(Modifier.height(8.dp))
            OutlinedButton({ start(null, false) }, Modifier.fillMaxWidth().height(50.dp)) { Text("Лететь без маршрута") }
        }
        item { Recordings() }
        item {
            Text("Данные: GeoNames (CC BY 4.0), Natural Earth, OurAirports, Mapzen Terrain Tiles, Википедия (CC BY-SA 4.0)", color = Dim, fontSize = 12.sp)
        }
    }
}

@Composable
private fun RouteCard(r: Route, onStart: () -> Unit, onDemo: () -> Unit) {
    val app = LocalContext.current.app
    val downloads by app.routes.downloads.collectAsStateWithLifecycle()
    val d = downloads[r.id]
    var open by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf(false) }
    Panel(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("${r.from.city} → ${r.to.city}", fontSize = 21.sp, fontWeight = FontWeight.SemiBold)
                Text("${r.from.iata} – ${r.to.iata} · ${spaced(r.length / 1000)} км", color = Dim)
            }
            IconButton({ deleting = true }) { Icon(Icons.Outlined.Delete, "Удалить маршрут", tint = Dim) }
        }
        Spacer(Modifier.height(10.dp))
        when {
            d?.error != null -> {
                Text(d.error, color = Color(0xFFFF9E8A))
                TextButton({ app.routes.download(r) }) { Text("Повторить") }
            }
            d != null -> {
                LinearProgressIndicator({ d.done.toFloat() / max(1, d.total) }, Modifier.fillMaxWidth())
                Spacer(Modifier.height(6.dp))
                Text("${d.stage}: ${d.done} из ${d.total}", color = Dim, fontSize = 13.sp)
            }
            r.ready -> Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.CheckCircle, null, Modifier.size(18.dp), tint = Color(0xFF8EE0B0))
                Spacer(Modifier.width(6.dp))
                Text("Скачан, интернет в полёте не нужен", fontSize = 14.sp)
            }
            else -> TextButton({ app.routes.download(r) }) { Text("Скачать рельеф и описания") }
        }
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Button(onStart, Modifier.weight(1f).height(48.dp)) { Text("Начать полёт") }
            OutlinedButton(onDemo, Modifier.height(48.dp)) { Text("Демо") }
        }
        TextButton({ open = !open }) { Text(if (open) "Свернуть" else "Что увидим и с какой стороны") }
        if (open) {
            val list by produceState<List<Highlight>?>(null, r.id) { value = app.routes.highlights(r.from.pos, r.to.pos, 24) }
            val l = list
            if (l == null) CircularProgressIndicator(Modifier.size(24.dp)) else {
                l.forEach { HighlightRow(it, "${spaced(it.atKm)} км") }
                Text("Стороны посчитаны для кратчайшего пути. Реальный маршрут может пройти иначе.", color = Dim, fontSize = 12.sp)
            }
        }
    }
    if (deleting) AlertDialog(
        { deleting = false }, { TextButton({ deleting = false; app.routes.remove(r) }) { Text("Удалить") } },
        dismissButton = { TextButton({ deleting = false }) { Text("Отмена") } }, title = { Text("Удалить маршрут?") },
        text = { Text("Скачанные для него рельеф и описания тоже удалятся. Записи полётов останутся.") },
    )
}

@Composable
fun HighlightRow(h: Highlight, lead: String, onClick: (() -> Unit)? = null) {
    Row(
        Modifier.fillMaxWidth().then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier).padding(vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(9.dp).clip(CircleShape).background(Color(kindColor(h.place.kind))))
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(h.place.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(if (h.offKm < 8) "прямо под нами" else "${if (h.left) "слева" else "справа"}, ${h.offKm.roundToInt()} км в стороне", color = Dim, fontSize = 13.sp)
        }
        Text(lead, color = Dim, fontSize = 13.sp)
    }
}

@Composable
internal fun Recordings() {
    val context = LocalContext.current
    val files = remember { Logs.list(context) }
    if (files.isEmpty()) return
    Panel(Modifier.fillMaxWidth()) {
        Text(vehicle.logsTitle, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
        files.take(12).forEach { f ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(f.nameWithoutExtension.replace('_', ' '), Modifier.weight(1f))
                IconButton({
                    val gpx = Logs.gpx(context, f)
                    val csv = f.copyTo(File(gpx.parentFile, f.name), true)
                    val uris = ArrayList((listOf(gpx, csv) + Logs.photos(context, f)).map { FileProvider.getUriForFile(context, context.packageName + ".files", it) })
                    val send = Intent(Intent.ACTION_SEND_MULTIPLE).setType("application/octet-stream")
                        .putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    context.startActivity(Intent.createChooser(send, "Поделиться записью"))
                }) { Icon(Icons.Outlined.Share, "Поделиться записью") }
            }
        }
    }
}

@Composable
private fun AddRoute(close: () -> Unit) {
    val app = LocalContext.current.app
    var from by remember { mutableStateOf<Airport?>(null) }
    var to by remember { mutableStateOf<Airport?>(null) }
    Column(Modifier.fillMaxSize().safeDrawingPadding().padding(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(close) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, "Назад") }
            Text("Новый маршрут", fontSize = 24.sp, fontWeight = FontWeight.SemiBold)
        }
        Spacer(Modifier.height(12.dp))
        val a = from
        val b = to
        if (a == null) AirportSearch("Откуда: город или код") { from = it }
        else {
            Picked("Откуда", a) { from = null; to = null }
            Spacer(Modifier.height(10.dp))
            if (b == null) AirportSearch("Куда: город или код") { if (it.iata != a.iata) to = it }
            else {
                Picked("Куда", b) { to = null }
                Spacer(Modifier.height(20.dp))
                Text("Скачаются рельеф и описания мест вдоль маршрута. Лучше делать это по Wi-Fi.", color = Dim)
                Spacer(Modifier.height(12.dp))
                Button({ app.routes.add(a, b); close() }, Modifier.fillMaxWidth().height(54.dp)) { Text("Скачать маршрут", fontSize = 16.sp) }
            }
        }
    }
}

@Composable
private fun Picked(label: String, a: Airport, onChange: () -> Unit) = Panel(Modifier.fillMaxWidth(), onChange) {
    Text(label, color = Dim, fontSize = 13.sp)
    Text("${a.city} · ${a.iata}", fontSize = 19.sp, fontWeight = FontWeight.SemiBold)
    Text(a.name, color = Dim, fontSize = 14.sp)
}

@Composable
private fun AirportSearch(label: String, onPick: (Airport) -> Unit) {
    val app = LocalContext.current.app
    var q by remember(label) { mutableStateOf("") }
    // Off the UI thread: a slow search would swallow fast typing.
    val result by produceState("" to emptyList<Airport>(), q) { value = withContext(Dispatchers.Default) { q to app.airports.search(q) } }
    val found = result.second
    val ru = remember { Locale("ru") }
    OutlinedTextField(q, { q = it }, Modifier.fillMaxWidth(), label = { Text(label) }, singleLine = true)
    LazyColumn(Modifier.fillMaxSize()) {
        items(found, key = { it.iata }) { a ->
            Row(Modifier.fillMaxWidth().clickable { onPick(a) }.padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(a.iata, Modifier.width(56.dp), color = Amber, fontWeight = FontWeight.Bold)
                Column {
                    Text("${a.city}, ${Locale("", a.country).getDisplayCountry(ru)}")
                    Text(a.name, color = Dim, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        if (result.first.length > 1 && found.isEmpty()) item {
            Text("Ничего не нашлось. Попробуйте код аэропорта, например NRT.", Modifier.padding(top = 16.dp), color = Dim)
        }
    }
}
