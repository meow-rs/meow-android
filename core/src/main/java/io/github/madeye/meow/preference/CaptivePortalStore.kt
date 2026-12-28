package io.github.madeye.meow.preference

import io.github.madeye.meow.Core
import java.io.File
import java.io.IOException

/**
 * Settings' captive-portal bypass configuration, replayed into every engine
 * start and VPN establish.
 *
 * Enabled by default so public Wi-Fi portals (e.g. Starbucks/WiWide, Ruijie)
 * and China-reachable OEM connectivity-check probes bypass Fake-IP, resolve
 * through Android's physical-network DHCP DNS, and connect `DIRECT`.
 *
 * Same constraint as [RouteModeStore] and [PerAppConfigStore]: the UI process
 * writes and `:vpn` reads fresh on every start, so it lives in a small file
 * under [Core.deviceStorage.noBackupFilesDir] rather than SharedPreferences.
 *
 * Wire layout:
 * - Line 1: `"on"` or `"off"` (anything else, or a missing file, defaults to on).
 * - Remaining lines: normalized custom rules (`example.com` or `+.example.com`),
 *   one per line.
 */
data class CaptivePortalConfig(
    val enabled: Boolean = true,
    val customDomains: List<String> = emptyList(),
)

/**
 * Built-in captive-portal and China-reachable OEM connectivity-check domains
 * mirrored in Rust `engine::CAPTIVE_PORTAL_DOMAINS`.
 */
val BUILTIN_CAPTIVE_PORTAL_DOMAINS: List<String> = listOf(
    "+.wiwide.com",
    "+.wiwide.net",
    "auth.wis.ruijie.com.cn",
    "wifi.vivo.com.cn",
    "wifi.vivo.com",
    "connectivitycheck.vivo.com.cn",
    "conn1.oppomobile.com",
    "conn2.oppomobile.com",
    "conn1.coloros.com",
    "conn2.coloros.com",
    "conn3.coloros.com",
    "conn4.coloros.com",
    "conn5.coloros.com",
    "connect.rom.miui.com",
    "connectivitycheck.platform.hicloud.com",
    "connectivitycheck.platform.hihonorcloud.com",
    "connectivity.samsung.com.cn",
    "captive.apple.com",
)

/**
 * Normalizes a user-supplied captive-portal bypass rule into canonical syntax:
 * - Exact host (`auth.wis.ruijie.com.cn`)
 * - Subdomain suffix (`+.wiwide.com`)
 *
 * Accepts exact hosts, wildcard suffixes (`+.host`, `*.host`, `.host`),
 * HTTP(S) URLs (`http://auth.wis.ruijie.com.cn/login`), and Clash rules
 * (`DOMAIN,host[,DIRECT]` / `DOMAIN-SUFFIX,host[,DIRECT]`). Returns `null`
 * for invalid hosts, IP literals, or unsupported rule kinds.
 */
fun normalizeCaptivePortalRule(raw: String): String? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return null

    val comma = trimmed.indexOf(',')
    val (candidate, includeSubdomains) = if (comma >= 0) {
        val kind = trimmed.substring(0, comma).trim()
        val rest = trimmed.substring(comma + 1)
        val payload = rest.substringBefore(',').trim()
        when {
            kind.equals("DOMAIN", ignoreCase = true) -> payload to false
            kind.equals("DOMAIN-SUFFIX", ignoreCase = true) -> payload to true
            else -> return null
        }
    } else if (trimmed.startsWith("http://", ignoreCase = true) ||
        trimmed.startsWith("https://", ignoreCase = true)
    ) {
        val afterScheme = trimmed.substringAfter("://")
        val authority = afterScheme.substringBefore('/').substringBefore('?').substringBefore('#')
        val hostPort = authority.substringAfterLast('@')
        val host = hostPort.substringBefore(':')
        host to false
    } else if (trimmed.startsWith("+.")) {
        trimmed.substring(2) to true
    } else if (trimmed.startsWith("*.")) {
        trimmed.substring(2) to true
    } else if (trimmed.startsWith(".")) {
        trimmed.substring(1) to true
    } else {
        trimmed to false
    }

    val host = normalizeDomainHost(candidate) ?: return null
    return if (includeSubdomains) "+.$host" else host
}

private fun normalizeDomainHost(raw: String): String? {
    val host = raw.trim().trimEnd('.')
    if (host.isEmpty() || host.length > 253 || '.' !in host) return null
    val labels = host.split('.')
    for (label in labels) {
        if (label.isEmpty() || label.length > 63) return null
        if (label.startsWith('-') || label.endsWith('-')) return null
        if (!label.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' }) {
            return null
        }
    }
    val tld = labels.last()
    if (!tld.any { it in 'a'..'z' || it in 'A'..'Z' }) return null
    return host.lowercase()
}

class CaptivePortalStore(private val file: File) {

    fun load(): CaptivePortalConfig = try {
        val lines = file.readLines()
        if (lines.isEmpty()) {
            CaptivePortalConfig()
        } else {
            val enabled = lines[0].trim() != DISABLED
            val custom = lines.drop(1).mapNotNull(::normalizeCaptivePortalRule).distinct()
            CaptivePortalConfig(enabled = enabled, customDomains = custom)
        }
    } catch (_: Exception) {
        // IOException for a missing/gone file; the wide catch keeps an
        // undeclared RuntimeException from aborting MeowInstance.start in
        // :vpn — a lost file restores the enabled default.
        CaptivePortalConfig()
    }

    private val tmpFile get() = File(file.path + ".tmp")

    fun save(config: CaptivePortalConfig) {
        val normalized = config.customDomains.mapNotNull(::normalizeCaptivePortalRule).distinct()
        val lines = listOf(if (config.enabled) ENABLED else DISABLED) + normalized
        try {
            tmpFile.writeText(lines.joinToString("\n"))
            if (!tmpFile.renameTo(file)) throw IOException("cannot replace $file")
        } finally {
            tmpFile.delete()
        }
    }

    companion object {
        private const val ENABLED = "on"
        private const val DISABLED = "off"

        val default: CaptivePortalStore by lazy {
            CaptivePortalStore(File(Core.deviceStorage.noBackupFilesDir, "captive_portal"))
        }
    }
}
