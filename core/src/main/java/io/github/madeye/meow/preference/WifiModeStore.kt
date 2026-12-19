package io.github.madeye.meow.preference

import io.github.madeye.meow.Core
import io.github.madeye.meow.api.RouteMode
import java.io.File
import java.io.IOException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class WifiModeRule(val ssid: String, val mode: String, val dns: String = "profile") {
    val routeMode get() = checkNotNull(RouteMode.fromWire(mode))

    companion object {
        fun validName(name: String): Boolean = name.isNotEmpty() && name != "<unknown ssid>" &&
            Charsets.UTF_8.newEncoder().canEncode(name) && name.toByteArray(Charsets.UTF_8).size <= 32
    }
}

@Serializable
data class WifiModeConfig(val enabled: Boolean = false, val rules: List<WifiModeRule> = emptyList()) {
    fun find(ssid: String?): WifiModeRule? = rules.firstOrNull { it.ssid == ssid }
}

/** The service is the sole writer. Readers in either process open the current file afresh. */
class WifiModeStore(private val file: File, private val legacyFile: File? = null) {
    private val json = Json { encodeDefaults = true }

    fun load(): WifiModeConfig =
        (if (file.exists()) read(file) else legacyFile?.let(::read)) ?: WifiModeConfig()

    /** The service imports a previously provisioned file once, leaving the old copy intact. */
    internal fun migrate() {
        if (!file.exists()) legacyFile?.let(::read)?.let(::save)
    }

    private fun read(source: File): WifiModeConfig? = try {
        json.decodeFromString<WifiModeConfig>(source.readText()).takeIf(::valid)
    } catch (_: IOException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    fun save(config: WifiModeConfig) {
        require(valid(config))
        val tmp = File.createTempFile("wifi_modes", ".tmp", file.parentFile)
        try {
            tmp.outputStream().use {
                it.write(json.encodeToString(config).toByteArray(Charsets.UTF_8))
                it.fd.sync()
            }
            if (!tmp.renameTo(file)) throw IOException("Could not replace Wi-Fi modes")
        } finally {
            tmp.delete()
        }
    }

    private fun valid(config: WifiModeConfig): Boolean =
        config.rules.map { it.ssid }.toSet().size == config.rules.size &&
            config.rules.all { WifiModeRule.validName(it.ssid) && RouteMode.fromWire(it.mode) != null }

    companion object {
        val default by lazy {
            val context = Core.deviceStorage
            val protected = context.createDeviceProtectedStorageContext()
            val filename = "wifi_modes.json"
            val file = File(protected.noBackupFilesDir, filename)
            val legacy = File(context.noBackupFilesDir, filename).takeUnless { it == file }
            WifiModeStore(file, legacy)
        }
    }
}
