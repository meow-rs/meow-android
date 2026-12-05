package io.github.madeye.meow.bg

import io.github.madeye.meow.api.RouteMode.Direct
import io.github.madeye.meow.api.RouteMode.Global
import io.github.madeye.meow.api.RouteMode.Rule
import io.github.madeye.meow.preference.WifiModeCommand
import io.github.madeye.meow.preference.WifiModeCommand.Action
import io.github.madeye.meow.preference.WifiModeCommand.Result
import io.github.madeye.meow.preference.WifiModeConfig
import io.github.madeye.meow.preference.WifiModeRule
import io.github.madeye.meow.preference.WifiModeState.Suggestion
import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class WifiModeControllerTest {
    private var default = Rule
    private var defaultWrites = 0
    private var failDefaultWrite = false
    private var saved = WifiModeConfig(true, listOf(WifiModeRule("Home", "direct", "wifi")))
    private val controller = WifiModeController(saved, { saved = it }) {
        if (failDefaultWrite) throw IOException("Cannot write the default")
        default = it
        defaultWrites++
    }
    private val state get() = controller.state(default)
    private fun send(action: Action) = controller.execute(WifiModeCommand(action, visit = state.visit), default)
    private fun select(mode: io.github.madeye.meow.api.RouteMode) =
        controller.execute(WifiModeCommand(Action.Select, mode, visit = state.visit), default)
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
        controller.execute(WifiModeCommand(Action.Enable, enabled = false), default)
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
        assertEquals(Result.Stale, controller.execute(WifiModeCommand(Action.Remember, visit = visit), default))
        join("Home")
        select(Global)
        controller.newVisit() // detach invalidates the current visit, including pending commands
        assertNull(state.overrideMode)
        assertEquals(Direct, state.mode)
    }

    @Test fun rememberingSuggestionRestoresPriorDefaultAndKeepsEffectiveMode() {
        join("Café")
        assertEquals(Result.Applied, select(Global))
        assertEquals(Global, default)
        assertEquals(Global, state.mode)
        assertEquals(Suggestion(Global, Rule), state.suggestion)

        assertEquals(Result.Applied, send(Action.RememberSuggestion))
        assertEquals(Rule, default)
        assertEquals(Global, saved.find("Café")?.routeMode)
        assertEquals(Global, state.mode)
        assertNull(state.suggestion)

        join("Office")
        assertEquals(Rule, state.mode)
    }

    @Test fun secondPickKeepsTheFirstPreviousDefault() {
        join("Café")
        select(Global)
        select(Direct)
        assertEquals(Direct, default)
        assertEquals(Suggestion(Direct, Rule), state.suggestion)
        assertEquals(Result.Applied, send(Action.RememberSuggestion))
        assertEquals(Rule, default)
        assertEquals(Direct, saved.find("Café")?.routeMode)
        assertEquals(Direct, state.mode)
    }

    @Test fun notNowKeepsThePickAsDefaultAndHidesSuggestionForTheVisit() {
        join("Café")
        select(Global)
        assertEquals(Result.Applied, send(Action.Dismiss))
        assertEquals(Global, default)
        assertEquals(Global, state.mode)
        assertNull(state.suggestion)
        assertEquals(Result.Stale, send(Action.RememberSuggestion))

        select(Direct)
        assertEquals(Direct, default)
        assertNull(state.suggestion)
        assertNull(saved.find("Café"))
        join(null)
        join("Café")
        select(Global)
        assertEquals(Suggestion(Global, Direct), state.suggestion)
    }

    @Test fun staleSuggestionCommandAfterHandoverChangesNothing() {
        join("Café")
        select(Global)
        val remember = WifiModeCommand(Action.RememberSuggestion, visit = state.visit)
        join("Office")
        select(Direct)
        val before = state
        val beforeConfig = saved
        val beforeWrites = defaultWrites

        assertEquals(Result.Stale, controller.execute(remember, default))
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
        assertNull(state.suggestion)
    }

    @Test fun failedDefaultRestoreLeavesSuggestionRetryable() {
        join("Café")
        select(Global)
        failDefaultWrite = true
        assertThrows(IOException::class.java) { send(Action.RememberSuggestion) }
        assertNull(saved.find("Café"))
        assertEquals(Global, default)
        assertEquals(Suggestion(Global, Rule), state.suggestion)

        failDefaultWrite = false
        assertEquals(Result.Applied, send(Action.RememberSuggestion))
        assertEquals(Rule, default)
        assertEquals(Global, state.mode)
    }

    @Test fun undoRestoresPriorOverrideAndRememberPreservesDnsAndDefault() {
        join("Home")
        select(Global)
        val firstUndo = WifiModeCommand(Action.Undo, visit = state.visit, undoId = state.undoId)
        select(Rule)
        assertEquals(Result.Stale, controller.execute(firstUndo, default))
        assertEquals(Result.Applied, controller.execute(firstUndo.copy(undoId = state.undoId), default))
        assertEquals(Global, state.overrideMode)
        assertEquals(Result.Applied, send(Action.Remember))
        assertEquals(Global, saved.find("Home")?.routeMode)
        assertEquals("wifi", saved.find("Home")?.dns)
        assertNull(state.overrideMode)
        assertEquals(0, defaultWrites)
        controller.execute(WifiModeCommand(Action.Forget, ssid = "Home"), default)
        assertEquals(Rule, state.mode)
        assertNull(saved.find("Home"))
    }

    @Test fun addByNameRejectsExactDuplicateAndKeepsSpaces() {
        val add = WifiModeCommand(Action.Add, Global, " Home ")
        assertEquals(Result.Applied, controller.execute(add, default))
        assertEquals(Result.Duplicate, controller.execute(add, default))
        assertEquals(Result.InvalidName, controller.execute(add.copy(ssid = "网".repeat(11)), default))
        assertEquals(Global, saved.find(" Home ")?.routeMode)
        assertEquals(Direct, saved.find("Home")?.routeMode)
    }
}
