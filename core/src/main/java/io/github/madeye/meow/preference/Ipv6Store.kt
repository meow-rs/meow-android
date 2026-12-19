package io.github.madeye.meow.preference

import io.github.madeye.meow.Core
import java.io.File
import java.io.IOException

/**
 * Settings' IPv6 switch, replayed into every engine start. Off, the VPN
 * carries no IPv6 (the default). Only an explicitly saved on value turns it
 * on; missing, unreadable or invalid state stays off, so a profile that
 * sets `ipv6: true` cannot put IPv6 on the tunnel by itself.
 *
 * Same constraint as [RouteModeStore]: the UI process writes and `:vpn`
 * reads, so it is a one-line file read fresh on every start rather than
 * SharedPreferences, which `:vpn` would only ever read once.
 */
class Ipv6Store(private val file: File) {

    fun load(): Boolean =
        try {
            file.readText() == ENABLED
        } catch (_: Exception) {
            // IOException for a missing/gone file; the wide catch keeps an
            // undeclared RuntimeException from aborting MeowInstance.start
            // in :vpn — a lost switch restores the off default.
            false
        }

    fun save(enabled: Boolean) {
        val tmp = File(file.path + ".tmp")
        try {
            tmp.writeText(if (enabled) ENABLED else DISABLED)
            if (!tmp.renameTo(file)) throw IOException("cannot replace $file")
        } finally {
            tmp.delete()
        }
    }

    companion object {
        private const val ENABLED = "on"
        private const val DISABLED = "off"

        val default: Ipv6Store by lazy {
            Ipv6Store(File(Core.deviceStorage.noBackupFilesDir, "ipv6_enabled"))
        }
    }
}
