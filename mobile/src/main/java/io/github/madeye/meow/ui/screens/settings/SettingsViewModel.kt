package io.github.madeye.meow.ui.screens.settings

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.madeye.meow.boot.StartOnBootPreference
import io.github.madeye.meow.preference.AddCaptivePortalRuleResult
import io.github.madeye.meow.preference.BuiltinDnsPreference
import io.github.madeye.meow.preference.CaptivePortalConfig
import io.github.madeye.meow.preference.CaptivePortalPreference
import io.github.madeye.meow.preference.ExitIpPreference
import io.github.madeye.meow.preference.Ipv6Preference
import io.github.madeye.meow.preference.ThemeMode
import io.github.madeye.meow.preference.ThemeModePreference
import io.github.madeye.meow.ui.util.AppVersions
import io.github.madeye.meow.update.AppRelease
import io.github.madeye.meow.update.isNewerVersion
import java.io.IOException
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import timber.log.Timber

@Immutable
data class SettingsUiState(
    val appVersion: String = "",
    val engineVersion: String = "",
    val showExitIp: Boolean = false,
    /** Settings' "Built-in DNS" switch; a running VPN follows it. */
    val builtinDns: Boolean = true,
    /** Settings' captive-portal bypass switch (default on); reconnect to apply. */
    val captivePortalBypass: Boolean = true,
    /** User-added custom captive-portal bypass rules (`example.com` or `+.example.com`). */
    val captivePortalRules: List<String> = emptyList(),
    /** Settings' IPv6 switch. Off until the user turns it on; the next connect applies it. */
    val ipv6: Boolean = false,
    /** Settings' "Start on boot" switch: connect the VPN once the device boots. */
    val startOnBoot: Boolean = false,
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    /** An update check is waiting on GitHub. */
    val checkingForUpdate: Boolean = false,
    /** A newer release the last check found, until the user answers its dialog. */
    val update: AppRelease? = null,
)

/**
 * Settings' snackbars: the outcomes of an update check, and a DNS switch the
 * running VPN refused. A newer release is state instead
 * ([SettingsUiState.update]), so its dialog survives rotation.
 */
sealed interface SettingsEvent {
    data class UpToDate(val version: String) : SettingsEvent
    data class UpdateCheckFailed(val reason: String) : SettingsEvent
    data class BuiltinDnsFailed(val reason: String) : SettingsEvent
}

class SettingsViewModel(
    private val versions: AppVersions,
    private val exitIp: ExitIpPreference,
    private val builtinDns: BuiltinDnsPreference,
    private val captivePortal: CaptivePortalPreference,
    private val ipv6: Ipv6Preference,
    private val theme: ThemeModePreference,
    private val startOnBoot: StartOnBootPreference,
    /**
     * The newest GitHub release. Null in the Play build, which may only
     * update through Play: the route opens the store listing instead.
     */
    private val latestRelease: (suspend () -> AppRelease)?,
    private val installedVersion: String,
) : ViewModel() {

    private val versionPair = MutableStateFlow("" to "")
    private val checking = MutableStateFlow(false)
    private val update = MutableStateFlow<AppRelease?>(null)

    private val _events = MutableSharedFlow<SettingsEvent>(extraBufferCapacity = 4)
    val events: SharedFlow<SettingsEvent> = _events.asSharedFlow()

    /** The switches, as (show exit IP, built-in DNS, captive portal, start on boot, IPv6). */
    private val switches = combine(
        exitIp.enabled,
        builtinDns.enabled,
        captivePortal.config,
        startOnBoot.enabled,
        ipv6.enabled,
    ) { showExitIp, builtin, portal, onBoot, ipv6On ->
        SwitchPositions(showExitIp == true, builtin != false, portal, onBoot, ipv6On)
    }

    val uiState: StateFlow<SettingsUiState> = combine(
        versionPair,
        switches,
        checking,
        update,
        theme.mode,
    ) { (app, engine), switches, isChecking, newer, mode ->
        SettingsUiState(
            appVersion = app,
            engineVersion = engine,
            showExitIp = switches.showExitIp,
            builtinDns = switches.builtinDns,
            captivePortalBypass = switches.captivePortal.enabled,
            captivePortalRules = switches.captivePortal.customDomains,
            ipv6 = switches.ipv6,
            startOnBoot = switches.startOnBoot,
            themeMode = mode,
            checkingForUpdate = isChecking,
            update = newer,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SettingsUiState())

    init {
        viewModelScope.launch { versionPair.value = versions.read() }
        viewModelScope.launch {
            builtinDns.applyFailures.collect { _events.tryEmit(SettingsEvent.BuiltinDnsFailed(it)) }
        }
    }

    fun onShowExitIpChange(show: Boolean) = exitIp.set(show)

    fun onBuiltinDnsChange(enabled: Boolean) = builtinDns.set(enabled)

    fun onCaptivePortalBypassChange(enabled: Boolean) {
        try {
            captivePortal.setEnabled(enabled)
        } catch (e: IOException) {
            Timber.w(e, "saving the captive-portal bypass switch failed")
        }
    }

    fun onAddCaptivePortalRule(raw: String): AddCaptivePortalRuleResult = try {
        captivePortal.addCustomRule(raw)
    } catch (e: IOException) {
        Timber.w(e, "saving custom captive-portal rule failed")
        AddCaptivePortalRuleResult.Invalid
    }

    fun onRemoveCaptivePortalRule(rule: String) {
        try {
            captivePortal.removeCustomRule(rule)
        } catch (e: IOException) {
            Timber.w(e, "removing custom captive-portal rule failed")
        }
    }

    fun onIpv6Change(enabled: Boolean) {
        try {
            ipv6.set(enabled)
        } catch (e: IOException) {
            Timber.w(e, "saving the IPv6 switch failed")
        }
    }

    fun onThemeModeChange(mode: ThemeMode) = theme.set(mode)

    fun onStartOnBootChange(enabled: Boolean) = startOnBoot.set(enabled)

    /** A tap on "Check for updates"; ignored while a check is already running. */
    fun checkForUpdates() {
        val fetch = latestRelease ?: return
        if (checking.value) return
        checking.value = true
        viewModelScope.launch {
            try {
                val release = fetch()
                if (isNewerVersion(release.version, installedVersion)) {
                    update.value = release
                } else {
                    _events.tryEmit(SettingsEvent.UpToDate(installedVersion))
                }
            } catch (e: IOException) {
                Timber.w(e, "update check failed")
                _events.tryEmit(SettingsEvent.UpdateCheckFailed(e.message ?: e::class.java.simpleName))
            } finally {
                checking.value = false
            }
        }
    }

    fun onUpdateDialogClosed() {
        update.value = null
    }
}

/** One sample of the switches Settings shows. */
private data class SwitchPositions(
    val showExitIp: Boolean,
    val builtinDns: Boolean,
    val captivePortal: CaptivePortalConfig,
    val startOnBoot: Boolean,
    val ipv6: Boolean,
)
