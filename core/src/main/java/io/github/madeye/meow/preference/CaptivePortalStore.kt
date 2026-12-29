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
 * - Remaining lines: normalized custom rules (`example.com`, `+.example.com`,
 *   `1.2.3.4/32`, `fd00::1/128`), one per line.
 */
data class CaptivePortalConfig(
    val enabled: Boolean = true,
    val customDomains: List<String> = emptyList(),
)

/**
 * Built-in captive-portal domains, virtual gateway IPs, and China-reachable
 * OEM connectivity-check domains mirrored in Rust
 * `engine::CAPTIVE_PORTAL_DOMAINS` and `engine::CAPTIVE_PORTAL_IP_CIDRS`.
 */
val BUILTIN_CAPTIVE_PORTAL_DOMAINS: List<String> = listOf(
    "+.wiwide.com",
    "+.wiwide.net",
    "auth.wis.ruijie.com.cn",
    "1.2.3.4/32",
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
 * User-selectable rule type in the captive-portal bypass editor.
 */
enum class CaptivePortalRuleType(val wireName: String) {
    /** Exact domain match (`DOMAIN`, e.g. `auth.wis.ruijie.com.cn`). */
    Domain("DOMAIN"),

    /** Domain and subdomain match (`DOMAIN-SUFFIX`, stored as `+.wiwide.com`). */
    DomainSuffix("DOMAIN-SUFFIX"),

    /** IPv4 address or CIDR (`IP-CIDR`, e.g. `1.2.3.4/32`). */
    IpCidr("IP-CIDR"),

    /** IPv6 address or CIDR (`IP-CIDR6`, e.g. `fd00::1/128`). */
    IpCidr6("IP-CIDR6"),
}

/**
 * Display parts for a canonical captive-portal rule: a Clash-style type badge
 * (`DOMAIN`, `DOMAIN-SUFFIX`, `IP-CIDR`, or `IP-CIDR6`) and its payload.
 */
data class CaptivePortalRuleDisplay(
    val typeBadge: String,
    val payload: String,
)

fun captivePortalRuleDisplay(canonical: String): CaptivePortalRuleDisplay = when {
    canonical.startsWith("+.") ->
        CaptivePortalRuleDisplay("DOMAIN-SUFFIX", canonical.removePrefix("+."))
    '/' in canonical && ':' in canonical ->
        CaptivePortalRuleDisplay("IP-CIDR6", canonical)
    '/' in canonical ->
        CaptivePortalRuleDisplay("IP-CIDR", canonical)
    else ->
        CaptivePortalRuleDisplay("DOMAIN", canonical)
}

/**
 * Normalizes a user-supplied captive-portal bypass rule into canonical syntax:
 * - Exact host (`auth.wis.ruijie.com.cn`)
 * - Subdomain suffix (`+.wiwide.com`)
 * - IPv4 / IPv6 CIDR (`1.2.3.4/32`, `10.10.0.0/16`, `fd00::1/128`)
 *
 * Accepts exact hosts, `host:port`, wildcard suffixes (`+.host`, `*.host`,
 * `.host`), IPv4/IPv6 addresses and CIDRs, HTTP(S) URLs
 * (`http://auth.wis.ruijie.com.cn/login`, `http://1.2.3.4:2060/wifidog/auth`),
 * and Clash rules (`DOMAIN`, `DOMAIN-SUFFIX`, `IP-CIDR`, `IP-CIDR6`). Returns
 * `null` for invalid hosts, unsafe CIDRs (`0.0.0.0/8`, loopback, multicast,
 * broadcast, `/0`), or unsupported rule kinds.
 */
fun normalizeCaptivePortalRule(raw: String): String? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return null

    val comma = trimmed.indexOf(',')
    if (comma >= 0) {
        val kind = trimmed.substring(0, comma).trim()
        val payload = trimmed.substring(comma + 1).substringBefore(',').trim()
        return when {
            kind.equals("DOMAIN", ignoreCase = true) -> normalizeDomainHost(payload)
            kind.equals("DOMAIN-SUFFIX", ignoreCase = true) ->
                normalizeDomainHost(payload)?.let { "+.$it" }
            kind.equals("IP-CIDR", ignoreCase = true) ->
                normalizeIpCidr(payload, allowV4 = true, allowV6 = false)
            kind.equals("IP-CIDR6", ignoreCase = true) ->
                normalizeIpCidr(payload, allowV4 = false, allowV6 = true)
            else -> null
        }
    }

    if (trimmed.startsWith("http://", ignoreCase = true) ||
        trimmed.startsWith("https://", ignoreCase = true)
    ) {
        val host = extractHttpHost(trimmed) ?: return null
        return parseHostOrIp(host)
    }

    if (trimmed.startsWith("+.")) {
        return normalizeDomainHost(trimmed.substring(2))?.let { "+.$it" }
    }
    if (trimmed.startsWith("*.")) {
        return normalizeDomainHost(trimmed.substring(2))?.let { "+.$it" }
    }
    if (trimmed.startsWith(".")) {
        return normalizeDomainHost(trimmed.substring(1))?.let { "+.$it" }
    }

    if ('/' in trimmed) {
        return normalizeIpCidr(trimmed, allowV4 = true, allowV6 = true)
    }

    val host = stripOptionalPort(trimmed) ?: return null
    return parseHostOrIp(host)
}

/**
 * Normalizes a user-supplied rule according to an explicitly chosen
 * [CaptivePortalRuleType] from the UI type selector.
 *
 * - [CaptivePortalRuleType.Domain]: exact domain, `host:port`, HTTP(S) URL
 *   with a domain host, or `DOMAIN,...`.
 * - [CaptivePortalRuleType.DomainSuffix]: bare domain (`example.com` →
 *   `+.example.com`), wildcard suffix (`+.` / `*.` / `.`), `host:port`,
 *   HTTP(S) URL with a domain host, or `DOMAIN-SUFFIX,...`.
 * - [CaptivePortalRuleType.IpCidr]: IPv4 literal, `IP:port`, CIDR, HTTP(S)
 *   IPv4 URL, or `IP-CIDR,...`.
 * - [CaptivePortalRuleType.IpCidr6]: IPv6 literal, `[IPv6]:port`, CIDR,
 *   HTTP(S) IPv6 URL, or `IP-CIDR6,...`.
 */
fun normalizeCaptivePortalRule(raw: String, type: CaptivePortalRuleType): String? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return null

    val comma = trimmed.indexOf(',')
    if (comma >= 0) {
        val kind = trimmed.substring(0, comma).trim()
        val payload = trimmed.substring(comma + 1).substringBefore(',').trim()
        return when (type) {
            CaptivePortalRuleType.Domain ->
                if (kind.equals("DOMAIN", ignoreCase = true)) normalizeDomainHost(payload) else null
            CaptivePortalRuleType.DomainSuffix ->
                if (kind.equals("DOMAIN-SUFFIX", ignoreCase = true)) {
                    normalizeDomainHost(payload)?.let { "+.$it" }
                } else {
                    null
                }
            CaptivePortalRuleType.IpCidr ->
                if (kind.equals("IP-CIDR", ignoreCase = true)) {
                    normalizeIpCidr(payload, allowV4 = true, allowV6 = false)
                } else {
                    null
                }
            CaptivePortalRuleType.IpCidr6 ->
                if (kind.equals("IP-CIDR6", ignoreCase = true)) {
                    normalizeIpCidr(payload, allowV4 = false, allowV6 = true)
                } else {
                    null
                }
        }
    }

    val isHttp = trimmed.startsWith("http://", ignoreCase = true) ||
        trimmed.startsWith("https://", ignoreCase = true)

    return when (type) {
        CaptivePortalRuleType.Domain -> {
            if (isHttp) {
                val host = extractHttpHost(trimmed) ?: return null
                normalizeDomainHost(host)
            } else if (trimmed.startsWith("+.") || trimmed.startsWith("*.") || trimmed.startsWith(".") || '/' in trimmed) {
                null
            } else {
                val host = stripOptionalPort(trimmed) ?: return null
                normalizeDomainHost(host)
            }
        }

        CaptivePortalRuleType.DomainSuffix -> {
            val host = when {
                isHttp -> extractHttpHost(trimmed) ?: return null
                trimmed.startsWith("+.") -> trimmed.substring(2)
                trimmed.startsWith("*.") -> trimmed.substring(2)
                trimmed.startsWith(".") -> trimmed.substring(1)
                '/' in trimmed -> return null
                else -> stripOptionalPort(trimmed) ?: return null
            }
            normalizeDomainHost(host)?.let { "+.$it" }
        }

        CaptivePortalRuleType.IpCidr -> {
            when {
                isHttp -> {
                    val host = extractHttpHost(trimmed) ?: return null
                    normalizeIpCidr(host, allowV4 = true, allowV6 = false)
                }
                '/' in trimmed -> normalizeIpCidr(trimmed, allowV4 = true, allowV6 = false)
                else -> {
                    val host = stripOptionalPort(trimmed) ?: return null
                    normalizeIpCidr(host, allowV4 = true, allowV6 = false)
                }
            }
        }

        CaptivePortalRuleType.IpCidr6 -> {
            when {
                isHttp -> {
                    val host = extractHttpHost(trimmed) ?: return null
                    normalizeIpCidr(host, allowV4 = false, allowV6 = true)
                }
                '/' in trimmed -> normalizeIpCidr(trimmed, allowV4 = false, allowV6 = true)
                else -> {
                    val host = stripOptionalPort(trimmed) ?: return null
                    normalizeIpCidr(host, allowV4 = false, allowV6 = true)
                }
            }
        }
    }
}

private fun extractHttpHost(url: String): String? {
    val afterScheme = url.substringAfter("://")
    val authority = afterScheme.substringBefore('/').substringBefore('?').substringBefore('#')
    val hostPort = authority.substringAfterLast('@')
    return stripOptionalPort(hostPort)
}

private fun parseHostOrIp(host: String): String? =
    normalizeIpCidr(host, allowV4 = true, allowV6 = true) ?: normalizeDomainHost(host)

private fun stripOptionalPort(raw: String): String? {
    if (raw.startsWith('[')) {
        val close = raw.indexOf(']')
        if (close < 0) return null
        val host = raw.substring(1, close)
        if (':' !in host) return null
        val after = raw.substring(close + 1)
        if (after.isEmpty()) return host
        if (!after.startsWith(':')) return null
        if (!isValidPort(after.substring(1))) return null
        return host
    }
    // Single colon => host:port (bare IPv6 has >= 2 colons and no port).
    val colon = raw.indexOf(':')
    if (colon >= 0) {
        val port = raw.substring(colon + 1)
        if (':' !in port) {
            if (!isValidPort(port)) return null
            return raw.substring(0, colon)
        }
    }
    return raw
}

private fun isValidPort(raw: String): Boolean {
    if (raw.isEmpty() || !raw.all { it in '0'..'9' }) return false
    val port = raw.toIntOrNull() ?: return false
    return port in 1..65535
}

private fun parsePrefix(raw: String, max: Int): Int? {
    if (raw.isEmpty() || !raw.all { it in '0'..'9' }) return null
    val prefix = raw.toIntOrNull() ?: return null
    return prefix.takeIf { it in 1..max }
}

private fun normalizeIpCidr(raw: String, allowV4: Boolean, allowV6: Boolean): String? {
    val trimmed = raw.trim()
    val slash = trimmed.indexOf('/')
    val addrStr: String
    val prefixStr: String?
    if (slash >= 0) {
        addrStr = trimmed.substring(0, slash).trim()
        prefixStr = trimmed.substring(slash + 1).trim()
    } else {
        addrStr = trimmed
        prefixStr = null
    }

    if (allowV4 && ':' !in addrStr) {
        val ip = parseIpv4(addrStr)
        if (ip != null) {
            val prefix = if (prefixStr == null) 32 else parsePrefix(prefixStr, 32) ?: return null
            val mask = (-1L shl (32 - prefix)) and 0xFFFF_FFFFL
            val masked = ip and mask
            val o0 = ((masked ushr 24) and 0xFFL).toInt()
            val o1 = ((masked ushr 16) and 0xFFL).toInt()
            val o2 = ((masked ushr 8) and 0xFFL).toInt()
            val o3 = (masked and 0xFFL).toInt()
            if (o0 == 0 || o0 == 127 || o0 in 224..239 || masked == 0xFFFF_FFFFL) {
                return null
            }
            return "$o0.$o1.$o2.$o3/$prefix"
        }
    }

    if (allowV6 && ':' in addrStr && '.' !in addrStr) {
        val groups = parseIpv6(addrStr)
        if (groups != null) {
            val prefix = if (prefixStr == null) 128 else parsePrefix(prefixStr, 128) ?: return null
            val masked = IntArray(8)
            for (i in 0 until 8) {
                val bitStart = i * 16
                masked[i] = when {
                    prefix >= bitStart + 16 -> groups[i]
                    prefix <= bitStart -> 0
                    else -> {
                        val keep = prefix - bitStart
                        val mask = (0xFFFF shl (16 - keep)) and 0xFFFF
                        groups[i] and mask
                    }
                }
            }
            val isUnspecified = masked.all { it == 0 }
            val isLoopback = (0..6).all { masked[it] == 0 } && masked[7] == 1
            val isMulticast = (masked[0] and 0xFF00) == 0xFF00
            if (isUnspecified || isLoopback || isMulticast) {
                return null
            }
            return "${formatIpv6(masked)}/$prefix"
        }
    }

    return null
}

private fun parseIpv4(raw: String): Long? {
    val parts = raw.split('.')
    if (parts.size != 4) return null
    var acc = 0L
    for (part in parts) {
        if (part.isEmpty() || part.length > 3) return null
        if (part.length > 1 && part[0] == '0') return null
        if (!part.all { it in '0'..'9' }) return null
        val octet = part.toIntOrNull() ?: return null
        if (octet !in 0..255) return null
        acc = (acc shl 8) or octet.toLong()
    }
    return acc
}

private fun parseIpv6(raw: String): IntArray? {
    if (raw.isEmpty() || ":::" in raw) return null
    val doubleColon = raw.indexOf("::")
    val result = IntArray(8)
    if (doubleColon < 0) {
        val parts = raw.split(':')
        if (parts.size != 8) return null
        for (i in 0 until 8) {
            result[i] = parseHexGroup(parts[i]) ?: return null
        }
        return result
    }
    if (raw.indexOf("::", doubleColon + 2) >= 0) return null
    val leftStr = raw.substring(0, doubleColon)
    val rightStr = raw.substring(doubleColon + 2)
    val leftParts = if (leftStr.isEmpty()) emptyList() else leftStr.split(':')
    val rightParts = if (rightStr.isEmpty()) emptyList() else rightStr.split(':')
    if (leftParts.size + rightParts.size >= 8) return null
    for (i in leftParts.indices) {
        result[i] = parseHexGroup(leftParts[i]) ?: return null
    }
    val rightOffset = 8 - rightParts.size
    for (i in rightParts.indices) {
        result[rightOffset + i] = parseHexGroup(rightParts[i]) ?: return null
    }
    return result
}

private fun parseHexGroup(part: String): Int? {
    if (part.isEmpty() || part.length > 4) return null
    if (!part.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return null
    return part.toIntOrNull(16)
}

private fun formatIpv6(groups: IntArray): String {
    // RFC 5952 Section 4.2: compress the longest run of >= 2 zero 16-bit groups
    // (leftmost wins ties).
    var bestStart = -1
    var bestLen = 0
    var curStart = -1
    var curLen = 0
    for (i in 0 until 8) {
        if (groups[i] == 0) {
            if (curStart < 0) curStart = i
            curLen++
            if (curLen > bestLen) {
                bestStart = curStart
                bestLen = curLen
            }
        } else {
            curStart = -1
            curLen = 0
        }
    }
    if (bestLen < 2) {
        return groups.joinToString(":") { it.toString(16) }
    }
    val sb = StringBuilder()
    var i = 0
    while (i < 8) {
        if (i == bestStart) {
            sb.append("::")
            i += bestLen
            continue
        }
        if (i > 0 && i != bestStart + bestLen) {
            sb.append(':')
        }
        sb.append(groups[i].toString(16))
        i++
    }
    return sb.toString()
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
