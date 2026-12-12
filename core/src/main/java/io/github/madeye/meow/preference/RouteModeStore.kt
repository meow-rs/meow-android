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
class RouteModeStore(private val file: File) {

    fun load(): RouteMode? =
        try {
            RouteMode.fromWire(file.readText())
        } catch (_: Exception) {
            // IOException for a missing/gone file; the wide catch keeps an
            // undeclared RuntimeException from aborting MeowInstance.start
            // in :vpn — a lost mode just follows the profile's default.
            null
        }

    fun save(mode: RouteMode?) {
        if (mode == null) {
            if (!file.delete() && file.exists()) throw IOException("cannot remove $file")
            return
        }
        val tmp = File(file.path + ".tmp")
        try {
            tmp.writeText(mode.wire)
            if (!tmp.renameTo(file)) throw IOException("cannot replace $file")
        } finally {
            tmp.delete()
        }
    }

    companion object {
        val default: RouteModeStore by lazy {
            RouteModeStore(File(Core.deviceStorage.noBackupFilesDir, "route_mode"))
        }
    }
}
