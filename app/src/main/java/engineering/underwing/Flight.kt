package engineering.underwing

import android.annotation.SuppressLint
import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.location.*
import android.os.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import java.io.File
import java.text.SimpleDateFormat
import java.util.*
import kotlin.math.*

/** [alt] is above the ellipsoid as GPS gives it, [msl] above sea level. Speed in m/s. */
data class Fix(
    val pos: LatLon, val alt: Double, val msl: Double, val speed: Double, val track: Double?, val climb: Double,
    val time: Long, val accuracy: Float, val receivedAt: Long, val rate: Double = 1.0, val measuredAt: Long = receivedAt,
) {
    /** Position now, carried forward from the last fix; stops guessing after a few seconds without GPS. */
    fun posAt(now: Long): LatLon {
        val dt = ((now - receivedAt) / 1000.0).coerceIn(0.0, 5.0) * rate
        return if (track == null || speed < vehicle.carrySpeed) pos else destination(pos, track, speed * dt)
    }
}

data class FlightState(
    val active: Boolean = false, val route: Route? = null, val simulated: Boolean = false, val fix: Fix? = null,
    val satsUsed: Int = 0, val satsSeen: Int = 0, val flown: Double = 0.0, val startedAt: Long = 0,
    val trail: List<LatLon> = emptyList(),
) {
    val remaining get() = route?.let { r -> fix?.let { distance(it.pos, r.to.pos) } }

    /** Share of the way by distance to both ends: detours do not push it past the truth. */
    val progress: Double? get() {
        val r = route ?: return null; val f = fix ?: return null; val rem = remaining ?: return null
        val gone = distance(r.from.pos, f.pos)
        return if (gone + rem < 1) 0.0 else gone / (gone + rem)
    }

    /** Milliseconds to landing: cruise at the current speed plus the slower approach. */
    val timeLeft: Long? get() {
        val f = fix ?: return null; val rem = remaining ?: return null
        if (f.speed < 40) return null
        val slow = min(rem, 90e3)
        val v = if (f.speed < 190 && rem > 200e3) 225.0 else f.speed
        return ((rem - slow) / v * 1000 + slow / min(v, 125.0) * 1000).toLong()
    }
}

object Flight {
    val state = MutableStateFlow(FlightState())

    fun start(c: Context, route: Route?, simulate: Boolean) {
        val i = Intent(c, FlightService::class.java).putExtra("route", route?.id).putExtra("sim", simulate)
        c.startForegroundService(i)
    }
    fun stop(c: Context) { c.startService(Intent(c, FlightService::class.java).setAction("stop")) }
    @Volatile var simRate = 10.0
    /** The log being written, if any. */
    @Volatile var log: File? = null
}

/** Keeps GPS and the flight log running with the screen off. */
class FlightService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val lm by lazy { getSystemService(LOCATION_SERVICE) as LocationManager }
    private var log: java.io.Writer? = null
    private var geoid: Double? = null
    private var lastLogged = 0L
    private var running = false
    private var sensing = false

    override fun onBind(i: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "stop") { finish(); return START_NOT_STICKY }
        val prefs = getSharedPreferences("flight", MODE_PRIVATE)
        // A null intent means the system restarted the service in the middle of a flight.
        val id = if (intent != null) intent.getStringExtra("route") else prefs.getString("route", null)
        val sim = intent?.getBooleanExtra("sim", false) ?: false
        halt()
        prefs.edit().putString("route", id).apply()
        val route = app.routes.find(id)
        foreground(route)
        Flight.state.value = FlightState(true, route, sim, startedAt = System.currentTimeMillis())
        running = true
        // For the whole flight: the heading reference starts anew each time the sensor is switched on, and the log needs it on every tab.
        app.attitude.start()
        sensing = true
        vehicle.onStart(app, route)
        if (sim && route != null) scope.launch { vehicle.demo(app, route, ::push) } else listen(route)
        return if (sim) START_NOT_STICKY else START_STICKY
    }

    private fun foreground(route: Route?) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("flight", vehicle.logTitle, NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, FlightService::class.java).setAction("stop"), PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(this, "flight").setSmallIcon(vehicle.icon).setContentIntent(open).setOngoing(true)
            .setContentTitle(route?.let { "${it.from.city} → ${it.to.city}" } ?: vehicle.freeTitle).setContentText(vehicle.logText)
            .addAction(Notification.Action.Builder(null, "Завершить", stop).build()).build()
        if (Build.VERSION.SDK_INT >= 29) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION) else startForeground(1, n)
    }

    private val onLocation = object : LocationListener {
        private var prevAlt: Location? = null
        private var climb = 0.0
        override fun onLocationChanged(l: Location) {
            prevAlt?.let { p ->
                val dt = (l.elapsedRealtimeNanos - p.elapsedRealtimeNanos) / 1e9
                if (dt in 0.2..10.0 && l.hasAltitude()) climb += ((l.altitude - p.altitude) / dt - climb) * min(1.0, dt / 8) else climb = 0.0
            }
            if (l.hasAltitude()) prevAlt = Location(l)
            val msl = if (Build.VERSION.SDK_INT >= 34 && l.hasMslAltitude()) l.mslAltitudeMeters else l.altitude - (geoid ?: 0.0)
            // Not every receiver reports speed and course; then they come from the previous fix.
            val pos = LatLon(l.latitude, l.longitude); val last = Flight.state.value.fix
            val moved = last?.let { distance(it.pos, pos) } ?: 0.0
            val gap = last?.let { (l.time - it.time) / 1000.0 } ?: 0.0
            val speed = if (l.hasSpeed()) l.speed.toDouble() else if (gap in 0.5..30.0) moved / gap else last?.speed ?: 0.0
            val byMotion = if (last != null && speed > 10 && moved > 30 && gap < 30) bearing(last.pos, pos) else null
            val told = if (l.hasBearing() && speed > 3) l.bearing.toDouble() else null
            val track = when {
                // Trust the receiver unless it plainly contradicts the movement.
                told != null && (byMotion == null || abs(wrap180(told - byMotion)) < 20) -> told
                byMotion != null -> byMotion
                else -> last?.track
            }
            push(Fix(pos, l.altitude, msl, speed, track, climb, l.time, l.accuracy, SystemClock.elapsedRealtime(), measuredAt = l.elapsedRealtimeNanos / 1_000_000))
        }
        @Deprecated("Deprecated in Java") override fun onStatusChanged(p: String?, s: Int, e: Bundle?) {}
        override fun onProviderEnabled(p: String) {}
        override fun onProviderDisabled(p: String) {}
    }
    private val onGnss = object : GnssStatus.Callback() {
        override fun onSatelliteStatusChanged(s: GnssStatus) {
            Flight.state.update { st -> st.copy(satsSeen = s.satelliteCount, satsUsed = (0 until s.satelliteCount).count { s.usedInFix(it) }) }
        }
    }
    // The receiver itself reports the geoid height in GGA sentences.
    private val onNmea = OnNmeaMessageListener { m, _ ->
        if (m.length > 6 && m.startsWith("GGA", 3)) m.split(',').getOrNull(11)?.toDoubleOrNull()?.let { geoid = it }
    }

    @SuppressLint("MissingPermission")
    private fun listen(route: Route?) {
        val dir = File(getExternalFilesDir(null) ?: filesDir, "flights").apply { mkdirs() }
        val name = SimpleDateFormat("yyyy-MM-dd_HHmm", Locale.US).format(Date()) + "_" + (route?.id ?: "free")
        val file = File(dir, "$name.csv")
        Flight.log = file
        log = file.bufferedWriter().also { it.write("time_ms,lat,lon,alt_ellipsoid,alt_msl,speed_ms,track,accuracy,sats_used,qx,qy,qz,qw,yaw_offset,pitch_offset,gyro${vehicle.logHeader}\n") }
        val h = Handler(Looper.getMainLooper())
        try {
            lm.registerGnssStatusCallback(onGnss, h); lm.addNmeaListener(onNmea, h)
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000, 0f, onLocation, Looper.getMainLooper())
        } catch (e: SecurityException) { finish() } catch (e: IllegalArgumentException) { finish() }
    }

    private fun push(f: Fix) {
        val shown = vehicle.refine(app, f)
        app.attitude.course(shown.track)
        Flight.state.update { s ->
            val prev = s.trail.lastOrNull()
            val step = prev?.let { distance(it, shown.pos) } ?: 0.0
            val add = prev == null || step > vehicle.trailStep
            s.copy(fix = shown, flown = if (add) s.flown + step else s.flown, trail = if (add) s.trail + shown.pos else s.trail)
        }
        val w = log ?: return
        val q = app.attitude.quaternion
        runCatching {
            w.write(String.format(Locale.US, "%d,%.6f,%.6f,%.1f,%.1f,%.1f,%s,%.0f,%d,%.4f,%.4f,%.4f,%.4f,%.1f,%.2f,%d", f.time, f.pos.lat, f.pos.lon, f.alt, f.msl,
                f.speed, f.track?.let { "%.1f".format(Locale.US, it) } ?: "", f.accuracy, Flight.state.value.satsUsed, q[0], q[1], q[2], q[3], app.attitude.yawOffset ?: Double.NaN, deg(app.attitude.pitchOffset), if (app.attitude.silent) 0 else 1))
            w.write(vehicle.logExtra(app, shown)); w.write("\n")
            if (f.receivedAt - lastLogged > 10_000) { w.flush(); lastLogged = f.receivedAt }
        }
    }

    private fun halt() {
        scope.coroutineContext.cancelChildren()
        lm.removeUpdates(onLocation); lm.unregisterGnssStatusCallback(onGnss); lm.removeNmeaListener(onNmea)
        runCatching { log?.close() }; log = null; Flight.log = null
        if (running) vehicle.onStop(app)
        if (sensing) app.attitude.stop()
        sensing = false
        running = false
    }

    private fun finish() {
        halt()
        Flight.state.value = FlightState()
        stopForeground(STOP_FOREGROUND_REMOVE); stopSelf()
    }

    override fun onDestroy() { if (running) halt(); scope.cancel(); super.onDestroy() }
}

/** Finished recordings and their conversion to GPX. */
object Logs {
    fun dir(c: Context) = File(c.getExternalFilesDir(null) ?: c.filesDir, "flights")
    fun list(c: Context): List<File> = dir(c).listFiles { f -> f.extension == "csv" && f.length() > 300 }?.sortedByDescending { it.name } ?: emptyList()

    /** Pictures saved during the recording, copied to where they can be shared from. */
    fun photos(c: Context, csv: File): List<File> {
        val out = File(c.cacheDir, "share").apply { mkdirs() }
        return dir(c).listFiles { f -> f.extension == "jpg" && f.name.startsWith(csv.nameWithoutExtension) }
            ?.map { it.copyTo(File(out, it.name), true) } ?: emptyList()
    }

    fun gpx(c: Context, csv: File): File {
        val out = File(File(c.cacheDir, "share").apply { mkdirs() }, csv.nameWithoutExtension + ".gpx")
        val iso = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
        out.bufferedWriter().use { w ->
            w.write("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<gpx version=\"1.1\" creator=\"Underwing\" xmlns=\"http://www.topografix.com/GPX/1/1\"><trk><name>${csv.nameWithoutExtension}</name><trkseg>\n")
            csv.useLines { ls ->
                ls.drop(1).forEach { l ->
                    val a = l.split(',')
                    val t = a[0].toLongOrNull()
                    if (a.size > 5 && t != null) w.write("<trkpt lat=\"${a[1]}\" lon=\"${a[2]}\"><ele>${a[4]}</ele><time>${iso.format(Date(t))}</time></trkpt>\n")
                }
            }
            w.write("</trkseg></trk></gpx>\n")
        }
        return out
    }
}
