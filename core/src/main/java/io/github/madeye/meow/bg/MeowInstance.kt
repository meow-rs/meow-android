package io.github.madeye.meow.bg

import android.content.Context
import android.net.Network
import android.net.NetworkCapabilities
import io.github.madeye.meow.Core
import io.github.madeye.meow.aidl.SessionStats
import io.github.madeye.meow.aidl.TrafficStats
import io.github.madeye.meow.core.MeowCore
import io.github.madeye.meow.api.RouteMode
import io.github.madeye.meow.database.ClashProfile
import io.github.madeye.meow.preference.ApiSecretStore
import io.github.madeye.meow.preference.BuiltinDnsStore
import io.github.madeye.meow.preference.Ipv6Store
import io.github.madeye.meow.preference.RouteModeStore
import io.github.madeye.meow.traffic.TrafficNetwork
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File

class MeowInstance internal constructor(val profile: ClashProfile, private val wifiModes: WifiModesRuntime?) {
    constructor(profile: ClashProfile) : this(profile, null)

    val profileName: String get() = profile.name

    companion object {
        /// The engine home dir (`.../no_backup/meow`). meow-rs resolves
        /// geodata at `$XDG_CONFIG_HOME/meow/Country.mmdb`, i.e. relative to
        /// this dir's parent.
        fun homeDir(context: Context): File =
            File(Core.deviceStorage.noBackupFilesDir, "meow").apply { mkdirs() }

        /// Seed bundled GeoX databases and register the home dir with meow-rs
        /// (which also sets `XDG_CONFIG_HOME`). Idempotent and cheap on repeat
        /// calls. Needed before [MeowCore.nativeValidateConfig] so config
        /// validation (YAML editor, config import) can load the GeoIP DB even
        /// when the VPN has never been started this process.
        fun prepareEngineHome(context: Context): File {
            val dir = homeDir(context)
            copyGeoxAssets(context, dir)
            MeowCore.nativeSetHomeDir(dir.absolutePath)
            return dir
        }

        // Copy bundled GeoX databases from APK assets into the engine home
        // dir. Skips files that already exist (cached from a prior start).
        // Asset names follow the upstream release naming; targets follow
        // meow-rs's discovery names (`Country.mmdb` with capital C, see
        // meow_config::default_geoip_path).
        private fun copyGeoxAssets(context: Context, configDir: File) {
            val files = listOf(
                "country.mmdb" to "Country.mmdb",
                "GeoLite2-ASN.mmdb" to "GeoLite2-ASN.mmdb",
            )
            for ((assetName, targetName) in files) {
                val target = File(configDir, targetName)
                if (target.exists() && target.length() > 0) continue
                try {
                    context.assets.open("geox/$assetName").use { input ->
                        target.outputStream().use { output -> input.copyTo(output) }
                    }
                    Timber.d("MeowInstance: seeded $targetName from assets (${target.length()} bytes)")
                } catch (e: Exception) {
                    Timber.w(e, "MeowInstance: failed to seed $targetName from assets")
                }
            }
        }
    }

    private var prevTx: Long = 0
    private var prevRx: Long = 0
    private var lastUpdate: Long = 0

    // Set once the engine is up, for the Statistics screen; see sessionStats.
    @Volatile private var meter: NetworkTrafficMeter? = null
    private var engineSession = 0L
    private var networks: DefaultNetwork? = null

    // JNI startup blocks while loading remote proxy/rule providers. Keep it
    // off the service's main thread so lifecycle callbacks remain responsive.
    // Await completion before establishing the TUN; cancellation still waits
    // for native startup to unwind before BaseService tears the engine down.
    suspend fun start(configDir: File, context: Context) = withContext(Dispatchers.IO) {
        // Seed the engine home dir with bundled GeoX databases so meow-rs
        // never has to reach the network on first start — the upstream
        // pre-VPN fetch in meow-config goes via raw github.com which is
        // unreliable on censored / metered links. APK assets are populated
        // at build time by the `:core:downloadGeoxAssets` Gradle task.
        copyGeoxAssets(context, configDir)
        // Note: nativeSetHomeDir is also called below; prepareEngineHome and
        // this start() path share copyGeoxAssets via the companion object.

        val configFile = File(configDir, "config.yaml")
        // Only strip the app-managed `subscriptions:` block. Listener ports
        // and `sniffer:` are stripped, and `dns:` pinned to in-process
        // fake-IP, on the Rust side by `engine::strip_and_inject`.
        val yaml = profile.yamlContent
            .replace(Regex("(?m)^subscriptions:.*?(?=^[a-z]|\\Z)", RegexOption.DOT_MATCHES_ALL), "")
        configFile.writeText(yaml)
        MeowCore.nativeSetHomeDir(configDir.absolutePath)
        // The Home route-mode pick overrides the profile's `mode:`; empty
        // means the user never picked one.
        val routeMode = RouteModeStore.default.load()?.wire.orEmpty()
        // Settings' "Built-in DNS" switch; off follows the profile's `dns:`.
        val builtinDns = BuiltinDnsStore.default.load()
        // Settings' IPv6 switch overrides the profile's `ipv6:`. Off unless
        // the user turned it on; the TUN is built from the value the engine
        // records (see [tunIpv6]).
        val ipv6 = Ipv6Store.default.load()
        // A fresh secret per start, so no other app on the device can use the
        // API; a profile that sets `secret:` keeps its own instead.
        // Before the start, so the traffic ledger counts days in the
        // device's zone from its first flush.
        pushTimeZone()
        val result = MeowCore.nativeStartEngine(
            "127.0.0.1:9090",
            ApiSecretStore.mint(),
            routeMode,
            builtinDns,
            ipv6,
        )
        if (result != 0) {
            throw RuntimeException("Failed to start engine: ${MeowCore.nativeGetLastError()}")
        }
        // A flip saved after the read above, and sent before the engine was
        // up, found nothing to switch; the store has it.
        val flipped = BuiltinDnsStore.default.load()
        if (flipped != builtinDns && MeowCore.nativeSetBuiltinDns(flipped) != 0) {
            Timber.w("MeowInstance: built-in DNS switch: ${MeowCore.nativeGetLastError()}")
        }
        val meter = NetworkTrafficMeter(startedAt = System.currentTimeMillis())
        var outbound: Network? = null
        fun networkChanged(network: Network?, capabilities: NetworkCapabilities?) {
            // Every network change also re-reads the zone: one that moves
            // the device to another is, more often than not, a trip.
            pushTimeZone()
            if (network != null) {
                MeowCore.nativeSetTrafficInterface(capabilities?.ledgerLabel() ?: TrafficNetwork.OTHER)
            }
            meter.onNetwork(
                capabilities?.trafficKind(),
                MeowCore.nativeGetUploadTraffic(),
                MeowCore.nativeGetDownloadTraffic(),
            )
            if (network == null) return
            // What the engine opened on the network before (connections,
            // pooled and QUIC sessions, DNS upstreams) is cut off with it or
            // left on a network no longer in use: it is torn down for the
            // apps and the engine to redial, as FlClash does.
            if (outbound != null && network != outbound) {
                MeowCore.nativeResetOutbound(network.describe(capabilities))
            }
            outbound = network
        }
        if (wifiModes == null) {
            networks = DefaultNetwork(context, onNetwork = ::networkChanged).also { it.start() }
        } else {
            engineSession = MeowCore.nativeEngineSession()
            val configured = RouteMode.configured(profile.yamlContent)
            val bootMode = MeowCore.nativeEngineMode()?.let(RouteMode::fromWire) ?: configured
            val profileMode = if (routeMode.isEmpty()) bootMode else configured
            wifiModes.attach(engineSession, profileMode, bootMode, ::networkChanged)
        }
        this@MeowInstance.meter = meter
        // Before the service reports Connected, which is when the UI starts
        // calling the API. Should the write fail, the VPN still runs; only the
        // app's own screens are refused (401) until the next start.
        try {
            ApiSecretStore.default.save(MeowCore.nativeApiSecret().orEmpty())
        } catch (e: Exception) {
            Timber.e(e, "MeowInstance: could not share the API secret")
        }
        Timber.d("MeowInstance: engine started")
    }

    /** Tells the engine's traffic ledger which day it is where the device is. */
    private fun pushTimeZone() {
        val now = Instant.now()
        val rules = ZoneId.systemDefault().rules
        val next = rules.nextTransition(now)
        MeowCore.nativeSetTimeZone(
            rules.getOffset(now).totalSeconds,
            next?.toEpochSecond() ?: 0L,
            next?.offsetAfter?.totalSeconds ?: 0,
        )
    }

    /** Whether the started engine's IPv6 switch lets the VPN carry IPv6. */
    fun tunIpv6(): Boolean = MeowCore.nativeTunIpv6()

    fun startTun2Socks(vpnService: android.net.VpnService, fd: Int) {
        val result = MeowCore.nativeStartTun2Socks(vpnService, fd, 1053)
        if (result != 0) {
            throw RuntimeException("Failed to start tun2socks: ${MeowCore.nativeGetLastError()}")
        }
        Timber.d("MeowInstance: tun2socks started")
    }

    suspend fun stop() {
        wifiModes?.detach(engineSession)
        networks?.stop()
        networks = null
        meter = null
        MeowCore.nativeStopEngine()
        Timber.d("MeowInstance: engine stopped")
    }

    /** The session so far, or null until the engine is up. Any thread. */
    fun sessionStats(): SessionStats? =
        meter?.read(MeowCore.nativeGetUploadTraffic(), MeowCore.nativeGetDownloadTraffic())

    fun requestTrafficUpdate(): TrafficStats {
        val tx = MeowCore.nativeGetUploadTraffic()
        val rx = MeowCore.nativeGetDownloadTraffic()
        val now = System.currentTimeMillis()
        val elapsed = if (lastUpdate > 0) now - lastUpdate else 1000L
        val stats = TrafficStats(
            txRate = if (elapsed > 0) (tx - prevTx) * 1000 / elapsed else 0,
            rxRate = if (elapsed > 0) (rx - prevRx) * 1000 / elapsed else 0,
            txTotal = tx,
            rxTotal = rx,
        )
        prevTx = tx
        prevRx = rx
        lastUpdate = now
        return stats
    }
}
