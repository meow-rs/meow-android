package io.github.madeye.meow.preference

import io.github.madeye.meow.api.RouteMode
import io.github.madeye.meow.bg.WifiIdentity
import kotlinx.serialization.Serializable

@Serializable
data class WifiModeState(
    val config: WifiModeConfig = WifiModeConfig(),
    val wifi: Boolean = false,
    val ssid: String? = null,
    val access: WifiIdentity.Access = WifiIdentity.Access.Ready,
    val defaultMode: RouteMode = RouteMode.Rule,
    val mode: RouteMode = RouteMode.Rule,
    val visit: String = "",
    val overrideMode: RouteMode? = null,
    val undoId: Long = 0,
    val suggestion: Suggestion? = null,
    val engineRunning: Boolean = false,
    val modeApplied: Boolean = true,
) {
    @Serializable
    data class Suggestion(val mode: RouteMode, val previousDefault: RouteMode)

    /** A saved rule stays editable even if automatic switching is off. */
    val remembered: WifiModeRule? get() = config.find(ssid)
}

@Serializable
data class WifiModeCommand(
    val action: Action,
    val mode: RouteMode? = null,
    val ssid: String? = null,
    val visit: String? = null,
    val undoId: Long = 0,
    val enabled: Boolean = false,
) {
    enum class Action { Refresh, Select, Undo, Dismiss, Remember, RememberSuggestion, Enable, Add, Edit, Forget }
    enum class Result { Applied, Stale, InvalidName, Duplicate, Failed }
}
