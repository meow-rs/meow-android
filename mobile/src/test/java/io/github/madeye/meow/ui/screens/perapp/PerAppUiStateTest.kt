package io.github.madeye.meow.ui.screens.perapp

import io.github.madeye.meow.repo.InstalledApp
import org.junit.Assert.assertEquals
import org.junit.Test

class PerAppUiStateTest {

    private val apps = listOf(
        InstalledApp("com.example.alpha", "Alpha", isSystem = false),
        InstalledApp("com.example.beta", "Beta", isSystem = false),
        InstalledApp("com.example.gamma", "Gamma", isSystem = false),
        InstalledApp("com.example.delta", "Delta", isSystem = false),
    )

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
