package io.github.madeye.meow.bg

import io.github.madeye.meow.api.RouteMode
import io.github.madeye.meow.preference.WifiModeCommand
import io.github.madeye.meow.preference.WifiModeCommand.Action
import io.github.madeye.meow.preference.WifiModeCommand.Result
import io.github.madeye.meow.preference.WifiModeConfig
import io.github.madeye.meow.preference.WifiModeRule
import io.github.madeye.meow.preference.WifiModeState
import java.util.UUID

/** Called exclusively by the service's serialized queue. Visit state is memory-only. */
internal class WifiModeController(
    initialConfig: WifiModeConfig,
    private val saveConfig: (WifiModeConfig) -> Unit,
    private val saveDefault: (RouteMode?) -> Unit,
) {
    var config = initialConfig
        private set
    private var identity = WifiIdentity()
    private var visit = UUID.randomUUID().toString()
    private var override: RouteMode? = null
    private var beforeOverride: RouteMode? = null
    private var undoId = 0L
    private var generation = 0L
    private val matched get() = if (config.enabled && identity.isWifi) config.find(identity.name) else null

    fun network(next: WifiIdentity, physicalGeneration: Long = 0L) {
        if (generation != physicalGeneration || identity != next) {
            generation = physicalGeneration
            identity = next
            newVisit()
        }
    }

    fun newVisit() {
        visit = UUID.randomUUID().toString()
        clearOverride()
    }

    private fun clearOverride() {
        override = null
        beforeOverride = null
        undoId++
    }

    fun state(defaultMode: RouteMode, access: WifiIdentity.Access = WifiIdentity.Access.Ready) =
        WifiModeState(
            config = config, wifi = identity.isWifi, ssid = identity.name, access = access,
            defaultMode = defaultMode, mode = override.takeIf { matched != null } ?: matched?.routeMode ?: defaultMode,
            visit = visit, overrideMode = override.takeIf { matched != null }, undoId = undoId,
        )

    fun execute(command: WifiModeCommand, defaultMode: RouteMode): Result {
        if (command.visit != null && command.visit != visit) return Result.Stale
        when (command.action) {
            Action.Refresh -> Unit
            Action.SetDefault -> saveDefault(command.mode)
            Action.Enable -> {
                update(config.copy(enabled = command.enabled))
                newVisit()
            }
            Action.Select -> {
                val mode = command.mode ?: return Result.Failed
                if (matched != null) {
                    if (mode != (override ?: matched?.routeMode)) {
                        beforeOverride = override
                        override = mode
                        undoId++
                    }
                } else {
                    saveDefault(mode)
                }
            }
            Action.Undo -> {
                if (command.undoId != undoId || override == null) return Result.Stale
                override = beforeOverride
                beforeOverride = null
                undoId++
            }
            Action.Remember -> {
                if (command.visit != visit || !config.enabled) return Result.Stale
                val ssid = identity.name ?: return Result.Stale
                val rule = config.find(ssid)
                val mode = override ?: rule?.routeMode ?: defaultMode
                if (!WifiModeRule.validName(ssid)) return Result.InvalidName
                put(rule?.copy(mode = mode.wire) ?: WifiModeRule(ssid, mode.wire))
                clearOverride()
            }
            Action.Add, Action.Edit -> {
                val ssid = command.ssid ?: return Result.InvalidName
                if (!WifiModeRule.validName(ssid)) return Result.InvalidName
                val rule = config.find(ssid)
                if (command.action == Action.Add && rule != null) return Result.Duplicate
                if (command.action == Action.Edit && rule == null) return Result.Stale
                val mode = command.mode ?: return Result.Failed
                put(rule?.copy(mode = mode.wire) ?: WifiModeRule(ssid, mode.wire))
                if (identity.name == ssid) clearOverride()
            }
            Action.Forget -> {
                val ssid = command.ssid ?: return Result.Stale
                update(config.copy(rules = config.rules.filterNot { it.ssid == ssid }))
                if (identity.name == ssid) clearOverride()
            }
        }
        return Result.Applied
    }

    private fun put(rule: WifiModeRule) {
        val previous = config.find(rule.ssid)
        update(config.copy(rules = if (previous == null) config.rules + rule else
            config.rules.map { if (it.ssid == rule.ssid) rule else it }))
    }

    private fun update(next: WifiModeConfig) {
        if (next == config) return
        saveConfig(next)
        config = next
    }
}
