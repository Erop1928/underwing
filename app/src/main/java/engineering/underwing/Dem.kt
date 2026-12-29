package engineering.underwing

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import java.io.File
import kotlin.math.*

/** Terrain heights from "terrarium" PNG tiles saved with a route (Mapzen/AWS open data). */
class Dem(private val dir: File) {
    companion object {
        const val Z = 8
        const val N = 1 shl Z
        fun url(x: Int, y: Int) = "https://s3.amazonaws.com/elevation-tiles-prod/terrarium/$Z/$x/$y.png"
    }

    private val none = ShortArray(0)
    private val heights = LruCache<Int, ShortArray>(40)
    private val shades = LruCache<Int, Bitmap>(70)

    fun file(x: Int, y: Int) = File(dir, "${Z}_${x}_$y.png")

    private fun tile(x: Int, y: Int): ShortArray {
        val k = y * N + x
        heights.get(k)?.let { return it }
        val bmp = file(x, y).takeIf { it.exists() }?.let { BitmapFactory.decodeFile(it.path) }
        val res = if (bmp == null || bmp.width != 256) none else {
            val px = IntArray(65536); bmp.getPixels(px, 0, 256, 0, 0, 256, 256); bmp.recycle()
            ShortArray(65536) { val c = px[it]; (((c shr 16) and 255) * 256 + ((c shr 8) and 255) - 32768).toShort() }
        }
        heights.put(k, res)
        return res
    }

    /** Forget cached "no tile" answers after a download. */
    fun invalidate() { heights.evictAll() }

    /** Ground height in metres, 0 at sea or where nothing was downloaded. Reads files: not for the UI thread. */
    fun height(p: LatLon): Double {
        val fx = mercX(p.lon) * N; val fy = mercY(p.lat) * N
        val x = floor(fx).toInt().coerceIn(0, N - 1); val y = floor(fy).toInt().coerceIn(0, N - 1)
        val t = tile(x, y)
        if (t.isEmpty()) return 0.0
        val i = ((fy - y) * 256).toInt().coerceIn(0, 255) * 256 + ((fx - x) * 256).toInt().coerceIn(0, 255)
        return max(0.0, t[i].toDouble())
    }

    fun peekShade(x: Int, y: Int): Bitmap? = shades.get(y * N + x)

    /** Transparent relief overlay: slopes lit from the north-west plus a tint by height. */
    fun shade(x: Int, y: Int): Bitmap? {
        val k = y * N + x
        shades.get(k)?.let { return it }
        val t = tile(x, y)
        if (t.isEmpty()) return null
        val cell = 40075016.7 / N / 256 * cos(rad(mercLat((y + .5) / N)))
        val out = IntArray(65536)
        for (r in 0..255) for (c in 0..255) {
            val h = t[r * 256 + c].toInt()
            if (h <= 0) continue
            val dx = (t[r * 256 + min(255, c + 1)] - t[r * 256 + max(0, c - 1)]) / (2 * cell)
            val dy = (t[min(255, r + 1) * 256 + c] - t[max(0, r - 1) * 256 + c]) / (2 * cell)
            val light = ((dx + dy) * 2.6).coerceIn(-1.0, 1.0)
            val tint = (h / 3500.0).coerceIn(0.0, 1.0)
            // Warm brown grows with height; light then pushes it to white or black.
            val base = doubleArrayOf(60 + 110 * tint, 62 + 80 * tint, 50 + 55 * tint)
            val to = if (light > 0) 255.0 else 0.0
            val m = abs(light) * .55
            val a = (40 + 150 * tint + 120 * abs(light)).coerceAtMost(225.0).toInt()
            fun ch(i: Int) = (base[i] * (1 - m) + to * m).toInt().coerceIn(0, 255)
            out[r * 256 + c] = (a shl 24) or (ch(0) shl 16) or (ch(1) shl 8) or ch(2)
        }
        return Bitmap.createBitmap(out, 256, 256, Bitmap.Config.ARGB_8888).also { shades.put(k, it) }
    }
}
