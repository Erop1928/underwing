package engineering.underwing

import android.app.Application
import android.content.Context
import java.io.File

class App : Application() {
    val world by lazy { World(this) }
    val airports by lazy { Airports(this) }
    private val demDir by lazy { File(filesDir, "dem").apply { mkdirs() } }
    val dem by lazy { Dem(demDir) }
    val routes by lazy { Routes(this, world, airports, dem, demDir) }
    val attitude by lazy { Attitude(this) }
}

val Context.app get() = applicationContext as App
