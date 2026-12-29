package io.github.madeye.meow.ui.screens.captiveportal

import io.github.madeye.meow.preference.AddCaptivePortalRuleResult
import io.github.madeye.meow.preference.CaptivePortalPreference
import io.github.madeye.meow.preference.CaptivePortalRuleType
import io.github.madeye.meow.preference.CaptivePortalStore
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class CaptivePortalViewModelTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Before
    fun setUp() {
        Dispatchers.setMain(StandardTestDispatcher())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun preference(): CaptivePortalPreference =
        CaptivePortalPreference(CaptivePortalStore(File(tempFolder.root, "captive_portal")))

    @Test
    fun `defaults to enabled with no custom rules`() = runTest {
        val vm = CaptivePortalViewModel(preference())
        backgroundScope.launch { vm.uiState.collect {} }
        runCurrent()

        assertTrue(vm.uiState.value.enabled)
        assertEquals(emptyList<String>(), vm.uiState.value.customRules)
    }

    @Test
    fun `toggles enabled state and updates flow`() = runTest {
        val pref = preference()
        val vm = CaptivePortalViewModel(pref)
        backgroundScope.launch { vm.uiState.collect {} }
        runCurrent()

        vm.onEnabledChange(false)
        runCurrent()
        assertFalse(vm.uiState.value.enabled)
        assertFalse(pref.config.value.enabled)

        vm.onEnabledChange(true)
        runCurrent()
        assertTrue(vm.uiState.value.enabled)
    }

    @Test
    fun `adds normalizes deduplicates and removes custom rules`() = runTest {
        val vm = CaptivePortalViewModel(preference())
        backgroundScope.launch { vm.uiState.collect {} }
        runCurrent()

        assertEquals(
            AddCaptivePortalRuleResult.Added("portal.hotel.example.com"),
            vm.onAddRule("http://portal.hotel.example.com/login"),
        )
        assertEquals(
            AddCaptivePortalRuleResult.Added("+.campus.edu.cn"),
            vm.onAddRule("DOMAIN-SUFFIX,campus.edu.cn,DIRECT"),
        )
        assertEquals(
            AddCaptivePortalRuleResult.Added("1.2.3.5/32"),
            vm.onAddRule("http://1.2.3.5:2060/wifidog/auth"),
        )
        assertEquals(AddCaptivePortalRuleResult.Duplicate, vm.onAddRule("portal.hotel.example.com"))
        assertEquals(AddCaptivePortalRuleResult.Duplicate, vm.onAddRule("captive.apple.com"))
        assertEquals(AddCaptivePortalRuleResult.Duplicate, vm.onAddRule("1.2.3.4"))
        assertEquals(AddCaptivePortalRuleResult.Invalid, vm.onAddRule("0.0.0.0/0"))
        assertEquals(AddCaptivePortalRuleResult.Invalid, vm.onAddRule("127.0.0.1"))
        runCurrent()

        assertEquals(
            listOf("portal.hotel.example.com", "+.campus.edu.cn", "1.2.3.5/32"),
            vm.uiState.value.customRules,
        )

        vm.onRemoveRule("portal.hotel.example.com")
        runCurrent()
        assertEquals(listOf("+.campus.edu.cn", "1.2.3.5/32"), vm.uiState.value.customRules)
    }

    @Test
    fun `enforces selected rule type when adding rules`() = runTest {
        val vm = CaptivePortalViewModel(preference())
        backgroundScope.launch { vm.uiState.collect {} }
        runCurrent()

        assertEquals(
            AddCaptivePortalRuleResult.Added("auth.hotel.cn"),
            vm.onAddRule("auth.hotel.cn", CaptivePortalRuleType.Domain),
        )
        assertEquals(
            AddCaptivePortalRuleResult.Added("+.airport.cn"),
            vm.onAddRule("airport.cn", CaptivePortalRuleType.DomainSuffix),
        )
        assertEquals(
            AddCaptivePortalRuleResult.Added("10.10.0.0/16"),
            vm.onAddRule("10.10.5.6/16", CaptivePortalRuleType.IpCidr),
        )
        assertEquals(
            AddCaptivePortalRuleResult.Added("fd00::/64"),
            vm.onAddRule("fd00::1/64", CaptivePortalRuleType.IpCidr6),
        )
        assertEquals(
            AddCaptivePortalRuleResult.Invalid,
            vm.onAddRule("1.2.3.5", CaptivePortalRuleType.Domain),
        )
        assertEquals(
            AddCaptivePortalRuleResult.Invalid,
            vm.onAddRule("portal.hotel.cn", CaptivePortalRuleType.IpCidr),
        )
        assertEquals(
            AddCaptivePortalRuleResult.Invalid,
            vm.onAddRule("1.2.3.5", CaptivePortalRuleType.IpCidr6),
        )
        runCurrent()

        assertEquals(
            listOf("auth.hotel.cn", "+.airport.cn", "10.10.0.0/16", "fd00::/64"),
            vm.uiState.value.customRules,
        )
    }
}
