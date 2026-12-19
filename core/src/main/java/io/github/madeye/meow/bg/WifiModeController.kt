package io.github.madeye.meow.bg

import io.github.madeye.meow.api.RouteMode
import io.github.madeye.meow.preference.WifiModeCommand
import io.github.madeye.meow.preference.WifiModeCommand.Result
import io.github.madeye.meow.preference.WifiModeConfig
import io.github.madeye.meow.preference.WifiModeRule
import io.github.madeye.meow.preference.WifiModeState

/** Called exclusively by the service's serialized queue. Temporary picks live only here. */
internal class WifiModeController(
    initialConfig: WifiModeConfig,
    private val saveConfig: (WifiModeConfig) -> Unit,
    private val saveDefault: (RouteMode?) -> Unit,
) {
    var config = initialConfig
        private set
    private var identity = WifiIdentity()
    private var override: RouteMode? = null
    private var generation = 0L
    private val matched get() = if (config.enabled && identity.isWifi) config.find(identity.name) else null

    fun network(next: WifiIdentity, physicalGeneration: Long) {
        if (generation != physicalGeneration || identity != next) clearOverride()
        generation = physicalGeneration
        identity = next
    }

    fun clearOverride() {
        override = null
    }

    fun state(defaultMode: RouteMode, access: WifiIdentity.Access = WifiIdentity.Access.Ready) =
        WifiModeState(
            config = config, wifi = identity.isWifi, ssid = identity.name, access = access,
            defaultMode = defaultMode, mode = override ?: matched?.routeMode ?: defaultMode,
            generation = generation, overrideMode = override,
        )

    fun execute(command: WifiModeCommand): Result {
        when (command) {
            WifiModeCommand.Refresh -> Unit
            is WifiModeCommand.Configure -> {
                if (command.enabled == null) saveDefault(command.defaultMode)
                else {
                    update(config.copy(enabled = command.enabled))
                    clearOverride()
                }
            }
            is WifiModeCommand.Select -> {
                val rule = matched
                // A pending temporary pick must never become a default write.
                if (command.generation != generation || command.rule != rule?.ssid) return Result.Failed
                if (rule == null) saveDefault(command.mode)
                else override = command.mode.takeUnless { it == rule.routeMode }
            }
            is WifiModeCommand.SetRule -> return setRule(command)
        }
        return Result.Applied
    }

    private fun setRule(command: WifiModeCommand.SetRule): Result {
        val (ssid, mode, target) = command
        if (!WifiModeRule.validName(ssid)) return Result.InvalidName
        val previous = config.find(ssid)
        if (target != null) {
            if (target != generation || !config.enabled || !identity.isWifi || identity.name != ssid) return Result.Failed
            // A stop or a subsequent pick may have cleared or replaced the displayed choice.
            if (mode == null || (previous != null && mode != override)) return Result.Failed
        }
        // Recheck the editor's intent in the writer, even if two screens were open.
        if (command.create && previous != null) return Result.Duplicate
        if (!command.create && previous == null) return Result.Failed
        val rules = if (mode == null) {
            config.rules.filterNot { it.ssid == ssid }
        } else {
            val next = previous?.copy(mode = mode.wire) ?: WifiModeRule(ssid, mode.wire)
            if (previous == null) config.rules + next else config.rules.map { if (it.ssid == ssid) next else it }
        }
        update(config.copy(rules = rules))
        if (identity.name == ssid) clearOverride()
        return Result.Applied
    }

    private fun update(next: WifiModeConfig) {
        if (next == config) return
        saveConfig(next)
        config = next
    }
}
