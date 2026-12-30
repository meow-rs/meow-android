package io.github.madeye.meow.ui.screens.settings

import io.github.madeye.meow.boot.StartOnBootPreference
import io.github.madeye.meow.preference.BuiltinDnsPreference
import io.github.madeye.meow.preference.BuiltinDnsStore
import io.github.madeye.meow.preference.CaptivePortalPreference
import io.github.madeye.meow.preference.CaptivePortalStore
import io.github.madeye.meow.preference.ExitIpPreference
import io.github.madeye.meow.preference.Ipv6Preference
import io.github.madeye.meow.preference.Ipv6Store
import io.github.madeye.meow.preference.ThemeMode
import io.github.madeye.meow.preference.ThemeModePreference
import io.github.madeye.meow.preference.UpdateChannel
import io.github.madeye.meow.preference.UpdateChannelPreference
import io.github.madeye.meow.update.AppRelease
import java.io.File
import kotlinx.coroutines.CoroutineScope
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
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class SettingsViewModelTest {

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

    private fun viewModel(
        scope: CoroutineScope,
        initialChannel: UpdateChannel = UpdateChannel.STABLE,
        installedVersion: String = "1.0.12",
        latestRelease: (suspend (UpdateChannel) -> AppRelease)?,
    ): SettingsViewModel {
        val written = mutableListOf<UpdateChannel>()
        return SettingsViewModel(
            readVersions = { "$installedVersion (1000029)" to "0.34.1" },
            exitIp = ExitIpPreference(scope, read = { false }, write = {}),
            builtinDns = BuiltinDnsPreference(scope, BuiltinDnsStore(File(tempFolder.root, "dns"))),
            captivePortal = CaptivePortalPreference(CaptivePortalStore(File(tempFolder.root, "portal"))),
            ipv6 = Ipv6Preference(Ipv6Store(File(tempFolder.root, "ipv6"))),
            theme = ThemeModePreference(read = { ThemeMode.SYSTEM }, write = {}),
            updateChannel = UpdateChannelPreference(read = { initialChannel }, write = { written += it }),
            startOnBoot = StartOnBootPreference(read = { false }, write = {}),
            latestRelease = latestRelease,
            installedVersion = installedVersion,
        )
    }

    @Test
    fun `switching update channel updates uiState and routes update checks to that channel`() = runTest {
        val requestedChannels = mutableListOf<UpdateChannel>()
        val stable = AppRelease("1.0.12", "", "https://example.com/stable", "https://example.com/stable.apk")
        val alpha = AppRelease("1.0.12+alpha.b7925b7", "", "https://example.com/alpha", "https://example.com/alpha.apk")
        val vm = viewModel(
            scope = backgroundScope,
            installedVersion = "1.0.12",
            latestRelease = { channel ->
                requestedChannels += channel
                when (channel) {
                    UpdateChannel.STABLE -> stable
                    UpdateChannel.ALPHA -> alpha
                }
            },
        )
        val events = mutableListOf<SettingsEvent>()
        backgroundScope.launch { vm.uiState.collect {} }
        backgroundScope.launch { vm.events.collect { events += it } }
        runCurrent()

        assertEquals(UpdateChannel.STABLE, vm.uiState.value.updateChannel)

        // Stable check finds the same version -> UpToDate event, no dialog.
        vm.checkForUpdates()
        runCurrent()
        assertNull(vm.uiState.value.update)
        assertEquals(listOf(SettingsEvent.UpToDate("1.0.12")), events)

        // Switch to Alpha -> uiState updates and check offers the rolling Alpha build.
        vm.onUpdateChannelChange(UpdateChannel.ALPHA)
        runCurrent()
        assertEquals(UpdateChannel.ALPHA, vm.uiState.value.updateChannel)

        vm.checkForUpdates()
        runCurrent()
        assertEquals(alpha, vm.uiState.value.update)
        assertEquals(listOf(UpdateChannel.STABLE, UpdateChannel.ALPHA), requestedChannels)
    }

    @Test
    fun `installed alpha build is up to date on matching alpha commit and upgrades on new commit`() = runTest {
        val alphaSame = AppRelease("1.0.12+alpha.b7925b7", "", "https://example.com/a", "https://example.com/a.apk")
        val alphaNewer = AppRelease("1.0.12+alpha.abcdef1", "", "https://example.com/b", "https://example.com/b.apk")
        var current = alphaSame
        val vm = viewModel(
            scope = backgroundScope,
            initialChannel = UpdateChannel.ALPHA,
            installedVersion = "1.0.12+alpha.b7925b7",
            latestRelease = { current },
        )
        val events = mutableListOf<SettingsEvent>()
        backgroundScope.launch { vm.uiState.collect {} }
        backgroundScope.launch { vm.events.collect { events += it } }
        runCurrent()

        vm.checkForUpdates()
        runCurrent()
        assertNull(vm.uiState.value.update)
        assertEquals(listOf(SettingsEvent.UpToDate("1.0.12+alpha.b7925b7")), events)

        current = alphaNewer
        vm.checkForUpdates()
        runCurrent()
        assertEquals(alphaNewer, vm.uiState.value.update)
    }
}
