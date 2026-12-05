package io.github.madeye.meow.ui.screens.home

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.madeye.meow.analytics.Analytics
import io.github.madeye.meow.api.RouteMode
import io.github.madeye.meow.bg.BaseService
import io.github.madeye.meow.preference.RouteModeStore
import io.github.madeye.meow.preference.WifiModeCommand
import io.github.madeye.meow.preference.WifiModeState
import io.github.madeye.meow.repo.ProfileRepository
import io.github.madeye.meow.vpn.VpnStateRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

@Immutable
data class HomeUiState(
    val state: BaseService.State = BaseService.State.Idle,
    val profileName: String = "",
    val hasProfile: Boolean = false,
    /** False until Room's first answer, so launch doesn't flash the no-profile prompt. */
    val profileLoaded: Boolean = false,
    val routeMode: RouteMode = RouteMode.Rule,
    val wifiMode: WifiModeState? = null,
) {
    val isConnected: Boolean get() = state == BaseService.State.Connected

    /** The switch is inert mid-transition, matching the old Flutter behaviour. */
    val isBusy: Boolean
        get() = state == BaseService.State.Connecting || state == BaseService.State.Stopping
}

class HomeViewModel(
    private val vpn: VpnStateRepository,
    private val profiles: ProfileRepository,
    private val analytics: Analytics,
    private val routeModes: RouteModeStore,
    private val routeChanges: RouteChanges,
) : ViewModel() {

    /** The user's persisted pick; `null` until they make one. */
    private val savedMode = MutableStateFlow<RouteMode?>(null)

    private val modeSwitch = Mutex()

    /** Respect the saved pick or profile before the service publishes its snapshot. */
    private val routeMode: Flow<RouteMode> = combine(
        savedMode,
        profiles.observeSelected().map { it?.yamlContent }.distinctUntilChanged(),
    ) { saved, yaml -> saved ?: yaml?.let(RouteMode::configured) ?: RouteMode.Rule }

    val uiState: StateFlow<HomeUiState> = combine(
        vpn.state,
        profiles.observeSelected(),
        routeMode,
        vpn.wifiModes,
    ) { state, profile, fallback, wifi ->
        HomeUiState(
            state = state,
            profileName = profile?.name.orEmpty(),
            hasProfile = profile != null,
            profileLoaded = true,
            routeMode = wifi?.mode ?: fallback,
            wifiMode = wifi,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), HomeUiState())

    init {
        viewModelScope.launch {
            savedMode.value = withContext(Dispatchers.IO) { routeModes.load() }
        }
        viewModelScope.launch {
            profiles.observeSelected().map { it?.yamlContent }.distinctUntilChanged().collect {
                withContext(Dispatchers.IO) {
                    vpn.wifiModeCommand(WifiModeCommand(WifiModeCommand.Action.Refresh))
                }
            }
        }
        viewModelScope.launch {
            vpn.wifiModes
                .map { state -> state?.mode?.takeIf { state.engineRunning && state.modeApplied } }
                .distinctUntilChanged()
                .collect { if (it != null && vpn.state.value == BaseService.State.Connected) routeChanges.notifyChanged() }
        }
    }

    fun onResume() {
        vpn.refresh()
    }

    fun onConnectRequested() = analytics.vpnConnect()

    fun onDisconnect(context: android.content.Context) {
        analytics.vpnDisconnect()
        vpn.requestStop(context)
    }

    suspend fun selectRouteMode(mode: RouteMode, visit: String?): WifiModeCommand.Result = modeSwitch.withLock {
        val current = visit ?: withTimeoutOrNull(2_000) { vpn.wifiModes.filterNotNull().first().visit }
            ?: return@withLock WifiModeCommand.Result.Failed
        val result = withContext(Dispatchers.IO) {
            vpn.wifiModeCommand(WifiModeCommand(WifiModeCommand.Action.Select, mode, visit = current))
        }
        if (result == WifiModeCommand.Result.Applied) analytics.routeModeSelect(mode.wire)
        result
    }
}
