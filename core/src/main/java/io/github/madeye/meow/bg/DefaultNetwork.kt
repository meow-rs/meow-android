package io.github.madeye.meow.bg

import android.annotation.SuppressLint
import android.annotation.TargetApi
import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Handler
import android.os.Looper
import io.github.madeye.meow.net.PhysicalNetworkSelection
import io.github.madeye.meow.traffic.TrafficNetwork
import timber.log.Timber

/**
 * Tracks the best physical Internet network even while this app's VPN is the default.
 * Transport/SSID updates are separate from handovers so they do not reset traffic.
 */
internal class DefaultNetwork(
    private val context: Context,
    private val onIdentity: (WifiIdentity) -> Unit = {},
    private val onNetwork: (Network?, NetworkCapabilities?) -> Unit,
) {
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val bestMatching = Build.VERSION.SDK_INT >= 28
    private var callback: ConnectivityManager.NetworkCallback? = null
    private var selected: Network? = null
    private var current: Network? = null
    private var includeLocation = false
    private var selection = PhysicalNetworkSelection<Network>()
    private val capabilities = mutableMapOf<Network, NetworkCapabilities>()
    private val generations = NetworkCallbackGeneration()

    @SuppressLint("MissingPermission") // ACCESS_NETWORK_STATE is declared in the core manifest.
    private fun physicalDefault(): Network? = connectivity.activeNetwork?.takeIf {
        connectivity.getNetworkCapabilities(it)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) == true
    }

    @Synchronized private fun available(epoch: Long, network: Network) {
        if (!generations.accepts(epoch)) return
        val change = if (bestMatching) selection.bestAvailable(network)
            else selection.available(network, physicalDefault())
        if (change != null && bestMatching) capabilities.clear()
        // API 24–25 do not guarantee an initial capability callback.
        if (Build.VERSION.SDK_INT < 26 && network !in capabilities) {
            connectivity.getNetworkCapabilities(network)?.let { capabilities[network] = it }
        }
        if (change == null) return
        selected = change.network
        if (selected in capabilities || Build.VERSION.SDK_INT < 26) publish()
        else if (selected != current) onIdentity(WifiIdentity())
    }

    @Synchronized private fun changed(epoch: Long, network: Network, caps: NetworkCapabilities) {
        if (!generations.accepts(epoch) || !selection.contains(network)) return
        capabilities[network] = caps
        selection.capabilitiesChanged(network, if (bestMatching) null else physicalDefault())?.let {
            selected = it.network
        }
        if (selected == network || (selected != current && selected in capabilities)) publish()
    }

    @Synchronized private fun legacyLinkChanged(epoch: Long, network: Network) {
        if (generations.accepts(epoch) && network == selected && includeLocation) publish()
    }

    @Synchronized private fun lost(epoch: Long, network: Network) {
        if (!generations.accepts(epoch)) return
        capabilities.remove(network)
        val change = selection.lost(network, if (bestMatching) null else physicalDefault()) ?: return
        selected = change.network
        publish()
    }

    private fun publish() {
        val network = selected
        val caps = capabilities[network]
        if (current != network) {
            current = network
            onNetwork(network, caps)
        }
        onIdentity(WifiIdentity.read(context, network, caps, includeLocation))
    }

    // The flags constructor is API 31. Keep the legacy constructor in its own class.
    private inner class LegacyCallback(private val epoch: Long) : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = available(epoch, network)
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = changed(epoch, network, caps)
        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) =
            legacyLinkChanged(epoch, network)
        override fun onLost(network: Network) = lost(epoch, network)
    }

    @TargetApi(31)
    private inner class BestCallback(private val epoch: Long) : ConnectivityManager.NetworkCallback(
        if (includeLocation) FLAG_INCLUDE_LOCATION_INFO else 0,
    ) {
        override fun onAvailable(network: Network) = available(epoch, network)
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = changed(epoch, network, caps)
        override fun onLost(network: Network) = lost(epoch, network)
    }

    private val request = NetworkRequest.Builder()
        .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
        .build()

    @Synchronized fun start(readWifiName: Boolean = false) {
        if (callback != null) return
        includeLocation = readWifiName
        val epoch = generations.start()
        val handler = Handler(Looper.getMainLooper())
        try {
            if (Build.VERSION.SDK_INT >= 31) registerBestMatching(epoch, handler)
            else {
                val next = LegacyCallback(epoch).also { callback = it }
                when {
                    bestMatching -> connectivity.requestNetwork(request, next, handler)
                    Build.VERSION.SDK_INT >= 26 -> connectivity.registerNetworkCallback(request, next, handler)
                    else -> connectivity.registerNetworkCallback(request, next)
                }
            }
        } catch (_: RuntimeException) {
            unregister()
            Timber.w("DefaultNetwork: could not track the physical network")
        }
    }

    @TargetApi(31)
    private fun registerBestMatching(epoch: Long, handler: Handler) =
        connectivity.registerBestMatchingNetworkCallback(request, BestCallback(epoch).also { callback = it }, handler)

    /** Reregister after access changes while keeping the traffic network stable. */
    @Synchronized fun refreshIdentity(readWifiName: Boolean) {
        val caps = capabilities[selected]
        onIdentity(WifiIdentity(isWifi = caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true))
        if (Build.VERSION.SDK_INT < 31 && callback != null) {
            includeLocation = readWifiName
            publish()
        } else {
            unregister()
            start(readWifiName)
        }
    }

    @Synchronized fun stop() {
        unregister()
        current = null
    }

    private fun unregister() {
        generations.stop()
        val old = callback
        callback = null
        selection = PhysicalNetworkSelection()
        selected = null
        capabilities.clear()
        if (old != null) {
            try {
                connectivity.unregisterNetworkCallback(old)
            } catch (_: IllegalArgumentException) {
                // Registration may have been refused.
            }
        }
    }
}

/** One registration's late deliveries must not enter the next registration. */
internal class NetworkCallbackGeneration {
    private var epoch = 0L
    private var active = false

    fun start(): Long = (++epoch).also { active = true }
    fun stop() { active = false }
    fun accepts(token: Long): Boolean = active && token == epoch
}

/** The transports a logbook entry names a network by, in that order. */
internal fun NetworkCapabilities.transportNames(): List<String> = listOfNotNull(
    "Wi-Fi".takeIf { hasTransport(NetworkCapabilities.TRANSPORT_WIFI) },
    "cellular".takeIf { hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) },
    "Ethernet".takeIf { hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) },
)

internal fun NetworkCapabilities.kindName(): String = transportNames().firstOrNull() ?: "network"

/** A network as logbook entries name it: `Wi-Fi 324`. */
internal fun Network.describe(capabilities: NetworkCapabilities?): String =
    "${capabilities?.kindName() ?: "network"} $this"

/** The network as the traffic ledger labels it ([TrafficNetwork]). */
internal fun NetworkCapabilities.ledgerLabel(): String = when {
    hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> TrafficNetwork.WIFI
    hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> TrafficNetwork.CELLULAR
    hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> TrafficNetwork.ETHERNET
    else -> TrafficNetwork.OTHER
}
