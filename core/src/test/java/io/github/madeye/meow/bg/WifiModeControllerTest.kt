package io.github.madeye.meow.bg

import io.github.madeye.meow.api.RouteMode
import io.github.madeye.meow.api.RouteMode.Direct
import io.github.madeye.meow.api.RouteMode.Global
import io.github.madeye.meow.api.RouteMode.Rule
import io.github.madeye.meow.preference.RouteModeStore
import io.github.madeye.meow.preference.WifiModeCommand
import io.github.madeye.meow.preference.WifiModeCommand.Action
import io.github.madeye.meow.preference.WifiModeCommand.Result
import io.github.madeye.meow.preference.WifiModeConfig
import io.github.madeye.meow.preference.WifiModeRule
import java.io.File
import java.io.IOException
import org.junit.Assert.*
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WifiModeControllerTest {
    @get:org.junit.Rule val folder = TemporaryFolder()

    private var default: RouteMode? = Rule
    private var defaultWrites = 0
    private var failDefaultWrite = false
    private var saved = WifiModeConfig(true, listOf(WifiModeRule("Home", "direct", "wifi")))
    private val controller = WifiModeController(saved, { saved = it }) {
        if (failDefaultWrite) throw IOException("Cannot write the default")
        default = it
        defaultWrites++
    }
    private val state get() = controller.state(default ?: Rule)
    private fun execute(command: WifiModeCommand) = controller.execute(command, default ?: Rule)
    private fun send(action: Action) = execute(WifiModeCommand(action, visit = state.visit))
    private fun select(mode: RouteMode) =
        execute(WifiModeCommand(Action.Select, mode, visit = state.visit))
    private fun join(name: String?) = controller.network(WifiIdentity(true, name))

    @Test fun effectiveModeResolvesRememberedOverrideDefaultUnknownCellularAndDisabled() {
        assertEquals(Rule, state.mode)
        join("Home")
        assertEquals(Direct, state.mode)
        select(Global)
        assertEquals(Global, state.mode)
        assertEquals(0, defaultWrites)
        join(null)
        assertEquals(Rule, state.mode)
        join("Home")
        assertEquals(Direct, state.mode)
        controller.network(WifiIdentity())
        assertEquals(Rule, state.mode)
        execute(WifiModeCommand(Action.Enable, enabled = false))
        join("Home")
        assertEquals(Rule, state.mode)
        select(Global)
        assertEquals(1, defaultWrites)
        assertEquals(Direct, saved.find("Home")?.routeMode)
    }

    @Test fun overrideSurvivesCapabilityNoiseAndExpiresOnIdentityChangeOrVpnStop() {
        join("Home")
        select(Global)
        val visit = state.visit
        join("Home")
        assertEquals(visit, state.visit)
        assertEquals(Global, state.overrideMode)
        join("Office")
        assertNull(state.overrideMode)
        assertEquals(Result.Stale, execute(WifiModeCommand(Action.Remember, visit = visit)))
        join("Home")
        select(Global)
        controller.newVisit() // detach invalidates the current visit, including pending commands
        assertNull(state.overrideMode)
        assertEquals(Direct, state.mode)
    }

    @Test fun rememberOnlyWritesTheNetworkAndAnUnsetDefaultStillFollowsTheProfile() {
        val file = File(folder.root, "route_mode")
        val store = RouteModeStore(file)
        val controller = WifiModeController(saved, { saved = it }, store::save)
        controller.network(WifiIdentity(true, "Office"))
        val visit = controller.state(Rule).visit
        assertEquals(Result.Applied, controller.execute(WifiModeCommand(Action.Remember, visit = visit), Rule))
        assertFalse(file.exists())
        assertEquals(Rule, saved.find("Office")?.routeMode)
        controller.network(WifiIdentity())
        assertEquals(Global, controller.state(store.load() ?: Global).mode)
    }

    @Test fun defaultCanFollowProfileWithoutChangingTheCurrentRule() {
        join("Home")
        execute(WifiModeCommand(Action.SetDefault, Global))
        assertEquals(Global, default)
        assertEquals(Direct, state.mode)
        execute(WifiModeCommand(Action.SetDefault))
        assertNull(default)
        assertEquals(Direct, state.mode)
        join(null)
        assertEquals(Rule, state.mode)
    }

    @Test fun sameNameOnANewPhysicalNetworkExpiresOverridesAndOldCommands() {
        controller.network(WifiIdentity(true, "Home"), 1)
        select(Global)
        val old = state.visit
        controller.network(WifiIdentity(true, "Home"), 2)
        assertEquals(Direct, state.mode)
        assertEquals(Result.Stale, execute(WifiModeCommand(Action.Remember, visit = old)))
        assertEquals(Result.Stale, execute(WifiModeCommand(Action.Remember)))
    }

    @Test fun failedDefaultWriteDoesNotPersistANetworkRule() {
        join("Office")
        failDefaultWrite = true
        assertThrows(IOException::class.java) { select(Global) }
        assertEquals(Rule, state.mode)
        assertNull(saved.find("Office"))
    }

    @Test fun staleRememberCommandAfterHandoverChangesNothing() {
        join("Café")
        select(Global)
        val remember = WifiModeCommand(Action.Remember, visit = state.visit)
        join("Office")
        select(Direct)
        val before = state
        val beforeConfig = saved
        val beforeWrites = defaultWrites

        assertEquals(Result.Stale, execute(remember))
        assertEquals(before, state)
        assertEquals(beforeConfig, saved)
        assertEquals(beforeWrites, defaultWrites)
        assertEquals(Direct, default)
    }

    @Test fun connectedCardRememberKeepsTheCurrentDefault() {
        join("Café")
        select(Global)
        assertEquals(Result.Applied, send(Action.Remember))
        assertEquals(Global, saved.find("Café")?.routeMode)
        assertEquals(Global, default)
        assertEquals(1, defaultWrites)
    }

    @Test fun undoRestoresPriorOverrideAndRememberPreservesDnsAndDefault() {
        default = null
        join("Home")
        select(Global)
        val firstUndo = WifiModeCommand(Action.Undo, visit = state.visit, undoId = state.undoId)
        select(Rule)
        assertEquals(Result.Stale, execute(firstUndo))
        assertEquals(Result.Applied, execute(firstUndo.copy(undoId = state.undoId)))
        assertEquals(Global, state.overrideMode)
        assertEquals(Result.Applied, send(Action.Remember))
        assertEquals(Global, saved.find("Home")?.routeMode)
        assertEquals("wifi", saved.find("Home")?.dns)
        assertNull(state.overrideMode)
        assertNull(default)
        assertEquals(0, defaultWrites)
        execute(WifiModeCommand(Action.Forget, ssid = "Home"))
        assertEquals(Rule, state.mode)
        assertNull(saved.find("Home"))
    }

    @Test fun addByNameRejectsExactDuplicateAndKeepsSpaces() {
        val add = WifiModeCommand(Action.Add, Global, " Home ")
        assertEquals(Result.Applied, execute(add))
        assertEquals(Result.Duplicate, execute(add))
        assertEquals(Result.InvalidName, execute(add.copy(ssid = "网".repeat(11))))
        assertEquals(Global, saved.find(" Home ")?.routeMode)
        assertEquals(Direct, saved.find("Home")?.routeMode)
    }
}
