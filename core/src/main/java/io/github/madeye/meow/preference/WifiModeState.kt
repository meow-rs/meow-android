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
    val generation: Long = 0,
    val overrideMode: RouteMode? = null,
    val followsProfile: Boolean = true,
    val engineRunning: Boolean = false,
    val modeApplied: Boolean = true,
) {
    /** A saved rule stays editable even if automatic switching is off. */
    val remembered: WifiModeRule? get() = config.find(ssid)

    fun select(mode: RouteMode) =
        WifiModeCommand.Select(mode, generation, remembered?.ssid.takeIf { config.enabled && wifi })

    fun remember() = WifiModeCommand.SetRule(
        requireNotNull(ssid), mode, generation = generation, create = remembered == null,
    )
}

@Serializable
sealed interface WifiModeCommand {
    @Serializable data object Refresh : WifiModeCommand
    @Serializable data class Select(val mode: RouteMode, val generation: Long, val rule: String?) : WifiModeCommand

    /** Change the switch when present, otherwise set the default (null follows the profile). */
    @Serializable data class Configure(val defaultMode: RouteMode? = null, val enabled: Boolean? = null) : WifiModeCommand

    /** Null mode forgets a rule. Only Remember targets the currently connected network. */
    @Serializable data class SetRule(
        val ssid: String,
        val mode: RouteMode?,
        val generation: Long? = null,
        val create: Boolean = false,
    ) : WifiModeCommand

    enum class Result { Applied, InvalidName, Duplicate, Failed }
}
