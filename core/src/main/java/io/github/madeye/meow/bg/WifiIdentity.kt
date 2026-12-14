package io.github.madeye.meow.bg

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat

/** Identity of the selected physical network. Never put this value in logs. */
data class WifiIdentity(val isWifi: Boolean = false, val name: String? = null) {
    enum class Access { Ready, LocationOff, ForegroundDenied, BackgroundMissing }

    companion object {
        fun supported(api: Int) = api >= 28

        internal inline fun identify(api: Int, wifi: Boolean, name: () -> String?): WifiIdentity =
            if (supported(api) && wifi) WifiIdentity(true, name()) else WifiIdentity()

        fun access(context: Context): Access = when {
            !supported(Build.VERSION.SDK_INT) -> Access.Ready
            !LocationManagerCompat.isLocationEnabled(context.getSystemService(LocationManager::class.java)) ->
                Access.LocationOff
            !granted(context, Manifest.permission.ACCESS_FINE_LOCATION) -> Access.ForegroundDenied
            Build.VERSION.SDK_INT >= 29 && !granted(context, Manifest.permission.ACCESS_BACKGROUND_LOCATION) ->
                Access.BackgroundMissing
            else -> Access.Ready
        }

        private fun granted(context: Context, permission: String): Boolean =
            ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

        @SuppressLint("MissingPermission") // access() checks Android's runtime location grants.
        @Suppress("DEPRECATION")
        internal fun read(
            context: Context,
            network: Network?,
            capabilities: NetworkCapabilities?,
            readName: Boolean,
        ): WifiIdentity {
            val wifi = network != null && capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
            return identify(Build.VERSION.SDK_INT, wifi) {
                if (!readName || access(context) != Access.Ready) return@identify null
                try {
                    if (Build.VERSION.SDK_INT >= 31) {
                        // The only modern source is transportInfo on our registered callback.
                        normalizeWifiName((capabilities?.transportInfo as? WifiInfo)?.ssid)
                    } else {
                        val info = context.getSystemService(ConnectivityManager::class.java).getNetworkInfo(network!!)
                        val association = context.applicationContext.getSystemService(WifiManager::class.java).connectionInfo
                        legacyWifiName(info?.isConnected == true, info?.extraInfo, association?.ssid)
                    }
                } catch (_: SecurityException) {
                    null
                }
            }
        }
    }
}

internal fun normalizeWifiName(raw: String?): String? = raw?.removeSurrounding("\"")
    ?.takeUnless { it.isEmpty() || it == "<unknown ssid>" }

/** The legacy WifiManager association must agree with this specific Network. */
internal fun legacyWifiName(connected: Boolean, selected: String?, associated: String?): String? =
    normalizeWifiName(associated)?.takeIf { connected && normalizeWifiName(selected) == it }
