package io.github.madeye.meow.preference

import io.github.madeye.meow.Core
import io.github.madeye.meow.api.RouteMode
import java.io.File
import java.io.IOException

/**
 * The route mode the user picked on Home, replayed into every engine start so
 * it survives reconnects and `:vpn` restarts. `null` until the user picks one,
 * meaning "follow the profile's `mode:`".
 *
 * The service writes it. Both processes can read a complete snapshot.
 */
class RouteModeStore(private val file: File, private val legacy: File? = null) {

    fun load(): RouteMode? =
        try {
            (if (file.exists()) file else legacy)?.let { RouteMode.fromWire(it.readText()) }
        } catch (_: Exception) {
            // IOException for a missing/gone file; the wide catch keeps an
            // undeclared RuntimeException from aborting MeowInstance.start
            // in :vpn — a lost mode just follows the profile's default.
            null
        }

    internal fun migrate() {
        if (!file.exists()) load()?.let(::save)
    }

    fun save(mode: RouteMode?) {
        // An explicit empty snapshot keeps a legacy fixed mode from resurfacing.
        val tmp = File(file.path + ".tmp")
        try {
            tmp.writeText(mode?.wire.orEmpty())
            if (!tmp.renameTo(file)) throw IOException("cannot replace $file")
        } finally {
            tmp.delete()
        }
    }

    companion object {
        val default: RouteModeStore by lazy {
            val context = Core.deviceStorage
            val protected = context.createDeviceProtectedStorageContext()
            RouteModeStore(File(protected.noBackupFilesDir, "route_mode"), File(context.noBackupFilesDir, "route_mode"))
        }
    }
}
