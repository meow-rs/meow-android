package io.github.madeye.meow.bg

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
import io.github.madeye.meow.traffic.TrafficNetwork
import java.net.InetAddress
import timber.log.Timber

/**
 * Reports the network the engine's sockets go out on each time it changes,
 * until [stop]: the system's default network, which for this app is the VPN
 * itself, so the best one that is not a VPN is tracked instead. A change of
 * the network's capabilities alone is not reported; changes to its DNS servers
 * (`LinkProperties.dnsServers`) are reported via [onDnsServers].
 *
 * The registration per API level is shadowsocks-android's
 * `DefaultNetworkListener`, whose quirks it works around.
 */
internal class DefaultNetwork(
    context: Context,
    private val onDnsServers: (List<String>) -> Unit = {},
    private val onNetwork: (Network?, NetworkCapabilities?) -> Unit,
) {
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)

    private val callback = object : ConnectivityManager.NetworkCallback() {
        // Callbacks come one at a time, on the main looper (or, below API 26,
        // the system's connectivity thread).
        private var current: Network? = null
        private var lastDns: List<String>? = null

        // Below API 26 a network's capabilities need not follow its
        // onAvailable, so it is read there.
        override fun onAvailable(network: Network) {
            if (Build.VERSION.SDK_INT < 26) {
                changed(
                    network,
                    safeCapabilities(network),
                    safeLinkProperties(network),
                )
            }
        }

        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            changed(network, capabilities, safeLinkProperties(network))
        }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            if (network == current) {
                publishDns(linkProperties)
            }
        }

        private fun changed(
            network: Network,
            capabilities: NetworkCapabilities?,
            linkProperties: LinkProperties?,
        ) {
            if (network == current) return
            current = network
            // Push the new network's DNS servers before onNetwork (which tears
            // down old outbound connections) so immediate redials already query
            // the new network's gateway DNS.
            publishDns(linkProperties)
            onNetwork(network, capabilities)
        }

        private fun publishDns(linkProperties: LinkProperties?) {
            val servers = extractSystemDns(linkProperties)
            if (servers == lastDns) return
            lastDns = servers
            onDnsServers(servers)
        }

        override fun onLost(network: Network) {
            // The network handed over from can be reported lost after the
            // one that took over: that one still carries the traffic.
            if (network != current) return
            current = null
            if (lastDns != emptyList<String>()) {
                lastDns = emptyList()
                onDnsServers(emptyList())
            }
            onNetwork(null, null)
        }
    }

    private fun safeCapabilities(network: Network): NetworkCapabilities? = try {
        connectivity.getNetworkCapabilities(network)
    } catch (e: RuntimeException) {
        Timber.w(e, "DefaultNetwork: could not read capabilities for $network")
        null
    }

    private fun safeLinkProperties(network: Network): LinkProperties? = try {
        connectivity.getLinkProperties(network)
    } catch (e: RuntimeException) {
        Timber.w(e, "DefaultNetwork: could not read link properties for $network")
        null
    }

    // INTERNET and NOT_RESTRICTED on top of the builder's NOT_VPN.
    private val request = NetworkRequest.Builder()
        .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
        .build()

    fun start() {
        val handler = Handler(Looper.getMainLooper())
        try {
            when {
                Build.VERSION.SDK_INT >= 31 -> registerBestMatching(handler)
                // A request, not a listen: it follows the network that wins.
                Build.VERSION.SDK_INT >= 28 -> connectivity.requestNetwork(request, callback, handler)
                Build.VERSION.SDK_INT >= 26 -> connectivity.registerDefaultNetworkCallback(callback, handler)
                else -> connectivity.registerDefaultNetworkCallback(callback)
            }
        } catch (e: RuntimeException) {
            // Too many requests for this uid, or an OEM refusal: the session
            // runs on without hearing of network changes.
            Timber.w(e, "DefaultNetwork: could not track the default network")
        }
    }

    @TargetApi(31)
    private fun registerBestMatching(handler: Handler) =
        connectivity.registerBestMatchingNetworkCallback(request, callback, handler)

    fun stop() {
        try {
            connectivity.unregisterNetworkCallback(callback)
        } catch (e: IllegalArgumentException) {
            // Never registered: start() was refused.
            Timber.d(e, "DefaultNetwork: nothing to unregister")
        }
    }
}

/**
 * Snapshot of the active physical (non-VPN) network's DNS servers at engine
 * start, before [DefaultNetwork] delivers its first callback.
 */
internal fun currentSystemDns(context: Context): List<String> = try {
    val connectivity = context.getSystemService(ConnectivityManager::class.java)
    val active = connectivity.activeNetwork
    val capabilities = active?.let { connectivity.getNetworkCapabilities(it) }
    if (active != null &&
        capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) == true
    ) {
        extractSystemDns(connectivity.getLinkProperties(active))
    } else {
        emptyList()
    }
} catch (e: RuntimeException) {
    Timber.w(e, "DefaultNetwork: could not snapshot system DNS servers")
    emptyList()
}

internal fun extractSystemDns(linkProperties: LinkProperties?): List<String> =
    filterSystemDnsAddresses(linkProperties?.dnsServers.orEmpty())

private val TUN_DNS_ROUTERS: Set<InetAddress> = setOf(
    InetAddress.getByName(VpnService.PRIVATE_VLAN4_ROUTER),
    InetAddress.getByName(VpnService.PRIVATE_VLAN6_ROUTER),
)

/**
 * Normalizes physical-network DNS server addresses, dropping loopback,
 * unspecified, multicast, and the VPN's own TUN DNS router addresses so
 * `system` DNS queries can never loop back into tun2socks.
 */
internal fun filterSystemDnsAddresses(addresses: Iterable<InetAddress>): List<String> {
    val out = ArrayList<String>()
    for (addr in addresses) {
        if (addr.isLoopbackAddress ||
            addr.isAnyLocalAddress ||
            addr.isMulticastAddress ||
            addr in TUN_DNS_ROUTERS
        ) {
            continue
        }
        val host = addr.hostAddress?.takeIf { it.isNotEmpty() } ?: continue
        if (host !in out) {
            out += host
        }
    }
    return out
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
