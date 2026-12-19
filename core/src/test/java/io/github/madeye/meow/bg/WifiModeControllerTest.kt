package io.github.madeye.meow.bg

import io.github.madeye.meow.api.RouteMode
import io.github.madeye.meow.api.RouteMode.Direct
import io.github.madeye.meow.api.RouteMode.Global
import io.github.madeye.meow.api.RouteMode.Rule
import io.github.madeye.meow.preference.WifiModeCommand
import io.github.madeye.meow.preference.WifiModeCommand.Configure
import io.github.madeye.meow.preference.WifiModeCommand.SetRule
import io.github.madeye.meow.preference.WifiModeCommand.Result
import io.github.madeye.meow.preference.WifiModeConfig
import io.github.madeye.meow.preference.WifiModeRule
import java.io.IOException
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class WifiModeControllerTest {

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
    private fun execute(command: WifiModeCommand) =
        controller.execute(Json.decodeFromString<WifiModeCommand>(Json.encodeToString(command)))
    private fun select(mode: RouteMode) = execute(state.select(mode))
    private fun join(name: String?, generation: Long = 1) = controller.network(WifiIdentity(true, name), generation)

    @Test fun effectiveModeResolvesRememberedOverrideDefaultUnknownCellularAndDisabled() {
        assertEquals(Rule, state.mode)
        join("Home")
        assertEquals(Direct, state.mode)
        select(Global)
        assertEquals(Global, state.mode)
        assertEquals(0, defaultWrites)
        join(normalizeWifiName("<unknown ssid>"))
        assertEquals(Rule, state.mode)
        join("Home")
        assertEquals(Direct, state.mode)
        controller.network(WifiIdentity(), 2)
        assertEquals(Rule, state.mode)
        execute(Configure(enabled = false))
        join("Home")
        assertEquals(Rule, state.mode)
        select(Global)
        assertEquals(1, defaultWrites)
        assertEquals(Direct, saved.find("Home")?.routeMode)
    }

    @Test fun overrideSurvivesCapabilityNoiseAndExpiresOnIdentityChangeOrVpnStop() {
        join("Home")
        select(Global)
        execute(WifiModeCommand.Refresh)
        join("Home")
        assertEquals(Global, state.overrideMode)
        join("Office")
        assertNull(state.overrideMode)
        join("Home")
        select(Global)
        val remember = state.remember()
        controller.clearOverride()
        assertEquals(Result.Failed, execute(remember))
        assertNull(state.overrideMode)
        assertEquals(Direct, state.mode)
    }

    @Test fun rememberOnlyWritesTheNetworkAndAnUnsetDefaultStillFollowsTheProfile() {
        default = null
        join("Office")
        assertEquals(Result.Applied, execute(state.remember()))
        assertEquals(0, defaultWrites)
        assertEquals(Rule, saved.find("Office")?.routeMode)
        controller.network(WifiIdentity(), 2)
        assertEquals(Global, controller.state(Global).mode)
    }

    @Test fun defaultCanFollowProfileWithoutChangingTheCurrentRule() {
        join("Home")
        execute(Configure(Global))
        assertEquals(Global, default)
        assertEquals(Direct, state.mode)
        execute(Configure())
        assertNull(default)
        assertEquals(Direct, state.mode)
        join(null)
        assertEquals(Rule, state.mode)
    }

    @Test fun sameNameOnANewPhysicalNetworkExpiresOverridesAndOldCommands() {
        controller.network(WifiIdentity(true, "Home"), 1)
        select(Global)
        val remember = state.remember()
        val pick = state.select(Rule)
        assertEquals(Direct, saved.find("Home")?.routeMode)
        join("Home", 2)
        assertEquals(Direct, state.mode)
        assertEquals(Result.Failed, execute(remember))
        assertEquals(Result.Failed, execute(pick))
        assertEquals(Direct, state.mode)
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
        val remember = state.remember()
        join("Office")
        select(Direct)
        val before = state
        val beforeConfig = saved
        val beforeWrites = defaultWrites

        assertEquals(Result.Failed, execute(remember))
        assertEquals(before, state)
        assertEquals(beforeConfig, saved)
        assertEquals(beforeWrites, defaultWrites)
        assertEquals(Direct, default)
    }

    @Test fun connectedCardRememberKeepsTheCurrentDefault() {
        join("Café")
        select(Global)
        assertEquals(Result.Applied, execute(state.remember()))
        assertEquals(Global, saved.find("Café")?.routeMode)
        assertEquals(Global, default)
        assertEquals(1, defaultWrites)
    }

    @Test fun rememberPersistsAcrossReconnectAndForgetRestoresDefault() {
        default = null
        join("Home")
        select(Global)
        select(Direct)
        assertNull(state.overrideMode)
        select(Global)
        assertEquals(Result.Applied, execute(state.remember()))
        assertEquals(Global, saved.find("Home")?.routeMode)
        assertEquals("wifi", saved.find("Home")?.dns)
        assertNull(state.overrideMode)
        assertNull(default)
        assertEquals(0, defaultWrites)
        join("Home", 2)
        assertEquals(Global, state.mode)
        select(Direct)
        val pending = state.select(Global)
        execute(SetRule("Home", null))
        assertEquals(Result.Failed, execute(pending))
        assertEquals(0, defaultWrites)
        assertEquals(Rule, state.mode)
        assertNull(saved.find("Home"))
        assertNull(state.overrideMode)
    }

    @Test fun addAndEditByExactNameKeepSpaces() {
        val add = SetRule(" Home ", Global, create = true)
        assertEquals(Result.Applied, execute(add))
        assertEquals(Result.Duplicate, execute(add))
        assertEquals(Result.InvalidName, execute(add.copy(ssid = "网".repeat(11))))
        join(" Home ")
        assertEquals(Global, state.mode)
        execute(SetRule(" Home ", Rule))
        assertEquals(Rule, state.mode)
        assertEquals(Direct, saved.find("Home")?.routeMode)
    }
}
