package engineering.underwing

import android.graphics.Path
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Speed
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.vector.ImageVector
import kotlinx.coroutines.delay
import java.util.Locale
import kotlin.math.*

/**
 * What differs between the things one looks out of. The defaults are the aircraft; another app module built on the same
 * sources brings its own `vehicle` in place of Plane.kt (see train/).
 */
open class Vehicle {
    // Database.
    open val tile = 5.0
    open val tileCache = 60
    /** How far to look for the name of the water below. */
    open val seaReach = 600e3
    open val openSea = "Открытое море"

    // Words.
    open val waitGps = "Жду сигнал GPS. Поднесите телефон к иллюминатору: первый поиск спутников может занять несколько минут."
    open val waitGpsShort = "Жду сигнал GPS. Поднесите телефон к иллюминатору."
    open val noTrack = "Направление станет известно, когда самолёт поедет."
    open val aim = "Направьте камеру прямо в иллюминатор, под прямым углом к борту, и выберите сторону по ходу полёта."
    open val dragHint = "Если подписи сдвинуты, перетащите их пальцем на место. Удобно совмещать контуры берега и линию горизонта."
    open val toVehicle = "К самолёту"
    open val fromHere = "От самолёта"
    open val demoTitle = "Демо-полёт"
    open val logTitle = "Запись полёта"
    open val logText = "Идёт запись полёта"
    open val freeTitle = "Свободный полёт"
    open val logsTitle = "Записи полётов"
    open val whyLocation = "Без точной геопозиции приложение не узнает, где летит самолёт. Разрешите её в настройках приложения."
    open val gpsOffHint = "Включите её: GPS работает и в авиарежиме."
    open val infoTab: Pair<String, ImageVector> = "Полёт" to Icons.Outlined.Speed
    open fun distance(metres: Double) = "${(metres / 1000).roundToInt()} км"

    // Movement.
    /** Below this speed, in m/s, the position is not carried forward between fixes. */
    open val carrySpeed = 5.0
    open val trailStep = 1000.0
    open val demoRates = listOf(1.0, 10.0, 60.0)
    open val icon = R.drawable.ic_plane
    /** Corrects a fix before it is shown; the log keeps the original. */
    open fun refine(app: App, f: Fix) = f
    open fun onStart(app: App, route: Route?) {}
    open fun onStop(app: App) {}
    /** More log columns, each with a leading comma. */
    open val logHeader = ""
    open fun logExtra(app: App, shown: Fix) = ""
    open fun path(r: Route) = greatCircle(r.from.pos, r.to.pos, 50e3)
    open fun route(app: App, id: String?): Route? = null
    open fun description(app: App, p: Place): String? = null

    /** A demonstration flight along the great circle, starting in cruise climb. */
    open suspend fun demo(app: App, r: Route, push: (Fix) -> Unit) {
        var d = min(r.length * .03, 60e3)
        var t = System.currentTimeMillis()
        while (true) {
            val rate = Flight.simRate
            val f = (d / r.length).coerceIn(0.0, 1.0)
            val p = along(r.from.pos, r.to.pos, f)
            val edge = min(d, r.length - d)
            val alt = min(10900.0, 300 + edge / 200e3 * 10600)
            val v = min(240.0, 90 + edge / 200e3 * 150)
            val climb = if (edge >= 200e3) 0.0 else 10600 / 200e3 * v * if (d < r.length / 2) 1 else -1
            val track = if (f < .999) bearing(p, r.to.pos) else Flight.state.value.fix?.track
            push(Fix(p, alt, alt, if (f < 1) v else 0.0, track, climb, t, 5f, android.os.SystemClock.elapsedRealtime(), rate))
            delay(1000)
            d += v * rate
            t += (1000 * rate).toLong()
        }
    }

    // Camera.
    /** Nearest places and lines drawn, in metres. */
    open val nearPlace = 200f
    open val nearLine = 100f
    /** Labels of tall things at the top of the frame may hang under them. */
    open val labelsBelow = false
    /** Room for the buttons above the labels, in dp. */
    open val labelTop = 64f
    internal open suspend fun scene(app: App, f: Fix, contours: Boolean): ArScene = buildScene(app, f, contours)
    internal open suspend fun lookAt(app: App, f: Fix, view: FloatArray): Target? = groundAt(app, f, view)

    /** Widgets offered over the camera picture; a flight has no next stop. */
    open val widgets: List<Widget> = Widget.entries - Widget.NEXT

    /** Text of a widget over the camera picture, null to leave it out. */
    open fun reading(w: Widget, s: FlightState, a: Attitude, now: Long): String? = engineering.underwing.reading(w, s, a, now)

    // Map.
    open val mapZoom = 2.0..11.0
    open val mapStart = 6.6
    open val routeZoom = 9.0
    open val relief = true
    /** Marker pointing north, about 20 units long; null draws the aircraft. */
    open val marker: Path? = null

    // Screens.
    @Composable open fun Home() = FlightHome()
    @Composable open fun Info(state: FlightState, onPlace: (Place) -> Unit) = InfoScreen(state, onPlace)
    /** Over the camera picture, once the labels are set up. True if it takes the place of the usual bottom panel. */
    @Composable internal open fun CameraExtras(box: BoxScope, state: FlightState): Boolean = false
    @Composable open fun SheetExtras(place: Place, close: () -> Unit) {}
}
