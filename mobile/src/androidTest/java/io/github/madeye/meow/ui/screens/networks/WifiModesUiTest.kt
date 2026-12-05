package io.github.madeye.meow.ui.screens.networks

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.test.platform.app.InstrumentationRegistry
import io.github.madeye.meow.R
import io.github.madeye.meow.api.RouteMode
import io.github.madeye.meow.bg.WifiIdentity
import io.github.madeye.meow.preference.WifiModeCommand
import io.github.madeye.meow.preference.WifiModeConfig
import io.github.madeye.meow.preference.WifiModeRule
import io.github.madeye.meow.preference.WifiModeState
import io.github.madeye.meow.ui.screens.home.HomeUiState
import io.github.madeye.meow.ui.screens.home.StatusCard
import io.github.madeye.meow.ui.theme.MeowTheme
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class WifiModesUiTest {
    @get:Rule val compose = createComposeRule()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val rule = WifiModeRule("HomeNet", "direct")
    private val connected = WifiModeState(
        config = WifiModeConfig(true, listOf(rule)),
        wifi = true, ssid = rule.ssid, mode = RouteMode.Direct,
    )

    private fun home(
        state: WifiModeState,
        select: (RouteMode) -> Unit = {},
        networks: () -> Unit = {},
        remember: () -> Unit = {},
        dismiss: () -> Unit = {},
        fix: () -> Unit = {},
    ) {
        compose.setContent {
            MeowTheme {
                StatusCard(HomeUiState(routeMode = state.mode, wifiMode = state), {}, select, networks, remember, dismiss, fix)
            }
        }
    }

    @Test fun rememberedRowOpensNetworksAndModeRemainsEnabled() {
        var opened = false
        var selected: RouteMode? = null
        home(connected, select = { selected = it }, networks = { opened = true })
        compose.onNodeWithTag("route_mode_direct").assertIsSelected()
        compose.onNodeWithTag("route_mode_rule").assertIsEnabled().performClick()
        compose.onNodeWithText(text(R.string.wifi_remembered_here, "HomeNet", text(R.string.route_mode_direct))).assertExists()
        compose.onNodeWithTag("wifi_home_context").performClick()
        compose.runOnIdle {
            assertTrue(opened)
            assertEquals(RouteMode.Rule, selected)
        }
    }

    @Test fun overrideShowsTemporaryAndRememberedModesAndOffersRemember() {
        var remembered = false
        home(connected.copy(mode = RouteMode.Rule, overrideMode = RouteMode.Rule), remember = { remembered = true })
        compose.onNodeWithTag("route_mode_rule").assertIsSelected()
        compose.onNodeWithText(text(R.string.wifi_for_now, text(R.string.route_mode_rule), "HomeNet")).assertExists()
        compose.onNodeWithText(text(R.string.wifi_when_rejoin, text(R.string.route_mode_direct))).assertExists()
        compose.onNodeWithText(text(R.string.wifi_remember)).performClick()
        compose.runOnIdle { assertTrue(remembered) }
    }

    @Test fun unrememberedSuggestionOffersDismissAndRemember() {
        var dismissed = false
        var remembered = false
        home(
            connected.copy(ssid = "Café Lumen", mode = RouteMode.Global,
                defaultMode = RouteMode.Global,
                suggestion = WifiModeState.Suggestion(RouteMode.Global, previousDefault = RouteMode.Rule)),
            dismiss = { dismissed = true }, remember = { remembered = true },
        )
        compose.onNodeWithTag("wifi_suggestion").assertExists()
        compose.onNodeWithText(text(R.string.wifi_suggestion, text(R.string.route_mode_global), "Café Lumen")).assertExists()
        compose.onNodeWithText(
            text(R.string.wifi_suggestion_elsewhere, text(R.string.route_mode_rule)),
        ).assertExists()
        compose.onNodeWithText(text(R.string.wifi_not_now)).performClick()
        compose.onNodeWithText(text(R.string.wifi_remember)).performClick()
        compose.runOnIdle { assertTrue(dismissed && remembered) }
    }

    @Test fun locationUnavailableOffersFixAndLeavesDefaultPickerEnabled() {
        var fixed = false
        home(connected.copy(ssid = null, mode = RouteMode.Rule, access = WifiIdentity.Access.LocationOff), fix = { fixed = true })
        compose.onNodeWithText(text(R.string.wifi_location_off)).assertExists()
        compose.onNodeWithTag("route_mode_rule").assertIsSelected()
        compose.onNodeWithTag("route_mode_global").assertIsEnabled()
        compose.onNodeWithText(text(R.string.wifi_fix)).performClick()
        compose.runOnIdle { assertTrue(fixed) }
    }

    @Test fun networksShowsConnectedOnceAndGroupsOtherRulesAndEditSheetCanForget() {
        var command: WifiModeCommand? = null
        val networks = connected.copy(config = connected.config.copy(rules = listOf(
            WifiModeRule("Office", "global"), rule, WifiModeRule("Mom's place", "direct"),
        )))
        compose.setContent {
            MeowTheme {
                NetworksScreen(networks, PaddingValues(), onRemember = {}) {
                    command = it
                    WifiModeCommand.Result.Applied
                }
            }
        }
        compose.onNodeWithText(text(R.string.wifi_switch_title)).assertExists()
        compose.onNodeWithTag("wifi_current").assertExists()
        val inRemembered = hasAnyAncestor(hasTestTag("wifi_remembered"))
        compose.onNode(inRemembered and hasText("Office")).assertExists()
        compose.onNode(inRemembered and hasText("Mom's place")).assertExists()
        compose.onNode(inRemembered and hasText("HomeNet")).assertDoesNotExist()
        compose.onNodeWithTag("wifi_networks").performScrollToNode(hasText(text(R.string.wifi_everywhere_detail)))
        compose.onNodeWithText(text(R.string.wifi_everywhere_detail)).assertExists()
        compose.onNodeWithTag("wifi_networks").performScrollToNode(hasText("HomeNet"))
        compose.onAllNodesWithText("HomeNet").assertCountEquals(1)
        compose.onNode(
            hasAnyAncestor(hasTestTag("wifi_current")) and hasText("HomeNet"),
        ).performClick()
        compose.onNodeWithTag("wifi_edit_sheet").assertExists()
        compose.onNode(
            hasAnyAncestor(hasTestTag("wifi_edit_sheet")) and hasText(text(R.string.wifi_connected_now)),
        ).assertExists()
        compose.onNodeWithText(text(R.string.wifi_mode_label)).assertExists()
        compose.onNodeWithText(text(R.string.wifi_forget)).performClick()
        compose.runOnIdle {
            assertEquals(WifiModeCommand.Action.Forget, command?.action)
            assertEquals("HomeNet", command?.ssid)
        }
    }

    @Test fun unrememberedConnectedNetworkShowsRememberInsteadOfMode() {
        var remembered = false
        compose.setContent {
            MeowTheme {
                NetworksScreen(connected.copy(ssid = "Café Lumen", mode = RouteMode.Global), PaddingValues(),
                    onRemember = { remembered = true }) { WifiModeCommand.Result.Applied }
            }
        }
        val inCurrent = hasAnyAncestor(hasTestTag("wifi_current"))
        compose.onNode(inCurrent and hasText("Café Lumen")).assertExists()
        compose.onNode(inCurrent and hasText(text(R.string.route_mode_global))).assertDoesNotExist()
        compose.onNode(inCurrent and hasText(text(R.string.wifi_remember))).assertIsEnabled().performClick()
        compose.runOnIdle { assertTrue(remembered) }
    }

    @Test fun addSheetRejectsDupeAndSavesExactName() {
        var added: WifiModeCommand? = null
        compose.setContent {
            MeowTheme {
                NetworksScreen(connected, PaddingValues(), onRemember = {}) {
                    added = it
                    WifiModeCommand.Result.Applied
                }
            }
        }
        compose.onNodeWithTag("wifi_networks").performScrollToNode(hasText(text(R.string.wifi_add)))
        compose.onNodeWithText(text(R.string.wifi_add)).performClick()
        compose.onNodeWithTag("wifi_name").performTextInput("HomeNet")
        compose.onNodeWithText(text(R.string.wifi_done)).performClick()
        compose.onNodeWithText(text(R.string.wifi_name_duplicate)).assertExists()
        compose.onNodeWithTag("wifi_name").performTextInput(" ")
        compose.onNodeWithText(text(R.string.wifi_done)).performClick()
        compose.runOnIdle { assertEquals("HomeNet ", added?.ssid) }
    }

    @Test fun permissionDisclosureShowsPrivacyPromisesAndActions() {
        var continued = false
        compose.setContent {
            MeowTheme { WifiPermissionSheet(onContinue = { continued = true }, onDismiss = {}) }
        }
        compose.onNodeWithText(text(R.string.wifi_permission_title)).assertExists()
        compose.onNodeWithText(text(R.string.wifi_no_coordinates)).assertExists()
        compose.onNodeWithText(text(R.string.wifi_no_scanning)).assertExists()
        compose.onNodeWithText(text(R.string.wifi_local_only)).assertExists()
        compose.onNodeWithText(text(R.string.wifi_not_now)).assertExists()
        compose.onNodeWithText(text(R.string.wifi_continue)).performClick()
        compose.runOnIdle { assertTrue(continued) }
    }

    private fun text(id: Int, vararg args: Any): String = context.getString(id, *args)
}
