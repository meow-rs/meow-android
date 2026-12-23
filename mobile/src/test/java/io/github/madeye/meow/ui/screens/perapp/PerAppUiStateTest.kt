package io.github.madeye.meow.ui.screens.perapp

import io.github.madeye.meow.repo.InstalledApp
import org.junit.Assert.assertEquals
import org.junit.Test

class PerAppUiStateTest {
    private val store = InstalledApp("com.android.vending", "Google Play Store", isSystem = true, hasLauncher = true)
    private val services = InstalledApp("com.google.android.gms", "Google Play services", isSystem = true)
    private val browser = InstalledApp("com.example.browser", "Browser", isSystem = false)
    private val systemState = PerAppUiState(apps = listOf(store, services, browser))

    private val apps = listOf(
        InstalledApp("com.example.alpha", "Alpha", isSystem = false),
        InstalledApp("com.example.beta", "Beta", isSystem = false),
        InstalledApp("com.example.gamma", "Gamma", isSystem = false),
        InstalledApp("com.example.delta", "Delta", isSystem = false),
    )

    @Test
    fun launcherSystemAppsRemainVisibleByDefault() {
        assertEquals(listOf(store, browser), systemState.visibleApps)
        assertEquals(listOf(store, services, browser), systemState.copy(showSystemApps = true).visibleApps)
    }

    @Test
    fun searchCanFindHiddenSystemPackagesByLabelAndPackage() {
        assertEquals(listOf(services), systemState.copy(query = "  play services ").visibleApps)
        assertEquals(listOf(services), systemState.copy(query = "com.google.android.gms").visibleApps)
        assertEquals(listOf(store, browser), systemState.copy(query = "  ").visibleApps)
    }

    @Test
    fun selectedSystemPackagesStayVisibleWithoutBroadeningOtherRows() {
        assertEquals(
            listOf(services, store, browser),
            systemState.copy(selected = setOf(services.packageName)).visibleApps,
        )
        assertEquals(
            listOf(browser),
            systemState.copy(selected = setOf(services.packageName), query = "browser").visibleApps,
        )
    }

    @Test
    fun `selected apps are sorted first while preserving alphabetical order`() {
        val state = PerAppUiState(
            selected = setOf("com.example.gamma", "com.example.alpha"),
            apps = apps,
        )
        assertEquals(
            listOf("com.example.alpha", "com.example.gamma", "com.example.beta", "com.example.delta"),
            state.visibleApps.map { it.packageName },
        )
    }

    @Test
    fun `order is unchanged when nothing is selected`() {
        val state = PerAppUiState(apps = apps)
        assertEquals(
            apps.map { it.packageName },
            state.visibleApps.map { it.packageName },
        )
    }

    @Test
    fun `search filters within selected-first order`() {
        val state = PerAppUiState(
            selected = setOf("com.example.delta"),
            query = "a",
            apps = apps,
        )
        assertEquals(
            listOf("com.example.delta", "com.example.alpha", "com.example.beta", "com.example.gamma"),
            state.visibleApps.map { it.packageName },
        )
    }
}
