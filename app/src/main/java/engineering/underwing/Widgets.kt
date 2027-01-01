package engineering.underwing

import android.content.Context
import android.graphics.RectF
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale
import kotlin.math.*

/** Small readings over the camera picture. [on] is the choice before the user has made one. */
enum class Widget(val title: String, val on: Boolean) {
    SPEED("Скорость", true), HEIGHT("Высота", true), PROGRESS("Пройдено", true), LEFT("Осталось", true), NEXT("Следующая", true),
    SATELLITES("Спутники", true), ACCURACY("Точность GPS", true), COURSE("Курс", false), CAMERA("Камера", false), AGE("Возраст GPS", false),
}

/** What the widget says now; null when there is nothing to say. */
fun reading(w: Widget, s: FlightState, a: Attitude, now: Long): String? {
    val f = s.fix
    return when (w) {
        Widget.SPEED -> f?.let { "${(it.speed * 3.6).roundToInt()} км/ч" }
        Widget.HEIGHT -> f?.let { "${spaced(it.msl.roundToLong())} м" }
        Widget.PROGRESS -> s.progress?.let { "${(it * 100).roundToInt()} %" }
        Widget.LEFT -> s.remaining?.let { vehicle.distance(it) + (s.timeLeft?.let { t -> ", ${duration(t)}" } ?: "") }
        Widget.NEXT -> null
        Widget.SATELLITES -> if (s.simulated) "демо" else "${s.satsUsed} из ${s.satsSeen}"
        Widget.ACCURACY -> f?.let { "±${it.accuracy.roundToInt()} м" }
        Widget.COURSE -> f?.track?.let { "${it.roundToInt()}° ${windRose(it)}" }
        Widget.CAMERA -> a.azimuth()?.let { "${it.roundToInt()}° ${windRose(it)}" }
        Widget.AGE -> f?.let { String.format(Locale("ru"), "%.0f с", max(0L, now - it.receivedAt) / 1000.0) }
    }
}

@Composable
internal fun BoxScope.Widgets(state: FlightState, taken: MutableMap<Widget, RectF>) {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("widgets", Context.MODE_PRIVATE) }
    val shown = remember { mutableStateMapOf<Widget, Boolean>().apply { Widget.entries.forEach { put(it, prefs.getBoolean(it.name, it.on)) } } }
    var setting by remember { mutableStateOf(false) }
    val now by produceState(android.os.SystemClock.elapsedRealtime()) { while (true) { kotlinx.coroutines.delay(500); value = android.os.SystemClock.elapsedRealtime() } }

    Box(Modifier.align(Alignment.TopStart).padding(12.dp).size(44.dp).clip(CircleShape).background(CardColor.copy(alpha = .9f)).clickable { setting = true }, Alignment.Center) {
        Icon(Icons.Outlined.Tune, "Виджеты", Modifier.size(22.dp))
    }
    DisposableEffect(Unit) { onDispose { taken.clear() } }
    // No touch handlers here: the labels under the readings can still be dragged.
    Column(Modifier.align(Alignment.TopStart).padding(start = 12.dp, top = (vehicle.labelTop + 8).dp), Arrangement.spacedBy(5.dp)) {
        for (w in vehicle.widgets) if (shown[w] == true) vehicle.reading(w, state, context.app.attitude, now)?.let { text ->
            DisposableEffect(w) { onDispose { taken.remove(w) } }
            // The camera picture and this screen share the top left corner, so the parent's parent is the picture.
            Column(Modifier.onGloballyPositioned { c ->
                val box = c.parentLayoutCoordinates?.parentLayoutCoordinates ?: return@onGloballyPositioned
                val p = box.localPositionOf(c)
                taken[w] = RectF(p.x, p.y, p.x + c.size.width, p.y + c.size.height)
            }.clip(RoundedCornerShape(10.dp)).background(Night.copy(alpha = .62f)).padding(horizontal = 9.dp, vertical = 4.dp)) {
                Text(w.title, color = Dim, fontSize = 10.sp, lineHeight = 12.sp)
                Text(text, fontSize = 15.sp, lineHeight = 18.sp, fontWeight = FontWeight.SemiBold)
            }
        }
    }
    if (setting) AlertDialog(
        { setting = false }, { TextButton({ setting = false }) { Text("Готово") } }, title = { Text("Виджеты на камере") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                for (w in vehicle.widgets) {
                    fun flip() { val v = shown[w] != true; shown[w] = v; prefs.edit().putBoolean(w.name, v).apply() }
                    Row(Modifier.fillMaxWidth().clickable { flip() }, verticalAlignment = Alignment.CenterVertically) {
                        Text(w.title, Modifier.weight(1f))
                        Switch(shown[w] == true, { flip() })
                    }
                }
            }
        },
    )
}
