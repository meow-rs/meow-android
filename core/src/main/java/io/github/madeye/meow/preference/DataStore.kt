package io.github.madeye.meow.preference

import androidx.preference.PreferenceManager
import io.github.madeye.meow.Core

object DataStore {
    private val prefs get() = PreferenceManager.getDefaultSharedPreferences(Core.deviceStorage)

    var serviceMode: String
        get() = prefs.getString("serviceMode", "vpn") ?: "vpn"
        set(value) = prefs.edit().putString("serviceMode", value).apply()

    var portProxy: Int
        get() = prefs.getInt("portProxy", 7890)
        set(value) = prefs.edit().putInt("portProxy", value).apply()

    var portLocalDns: Int
        get() = prefs.getInt("portLocalDns", 1053)
        set(value) = prefs.edit().putInt("portLocalDns", value).apply()

    var perAppMode: String
        get() = prefs.getString("perAppMode", "proxy") ?: "proxy"
        set(value) = prefs.edit().putString("perAppMode", value).apply()

    var perAppPackages: String
        get() = prefs.getString("perAppPackages", "[]") ?: "[]"
        set(value) = prefs.edit().putString("perAppPackages", value).apply()

    /** The UI asks for POST_NOTIFICATIONS once, ever; see `rememberNotificationPermissionRequest`. */
    var notificationPermissionAsked: Boolean
        get() = prefs.getBoolean("notificationPermissionAsked", false)
        set(value) = prefs.edit().putBoolean("notificationPermissionAsked", value).apply()

    /**
     * Home's exit-IP card. Opt-in: every lookup shows the user's public IP to
     * a third-party service. Off means the lookup services are never contacted.
     */
    var showExitIp: Boolean
        get() = prefs.getBoolean("showExitIp", false)
        set(value) = prefs.edit().putBoolean("showExitIp", value).apply()

    /** Light/dark override; a [ThemeMode] wire value. */
    var themeMode: String
        get() = prefs.getString("themeMode", "system") ?: "system"
        set(value) = prefs.edit().putString("themeMode", value).apply()

    /** Update channel for non-Play GitHub checks; an [UpdateChannel] wire value. */
    var updateChannel: String
        get() = prefs.getString("updateChannel", "stable") ?: "stable"
        set(value) = prefs.edit().putString("updateChannel", value).apply()

}
