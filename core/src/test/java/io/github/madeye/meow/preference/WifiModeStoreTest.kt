package io.github.madeye.meow.preference

import io.github.madeye.meow.api.RouteMode
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WifiModeStoreTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun readsProvisionedRulesAndPreservesDnsOnEditAndReload() {
        val file = folder.newFile("wifi_modes.json")
        file.writeText("""{"enabled":true,"rules":[{"ssid":" HomeNet ","mode":"direct","dns":"wifi"},{"ssid":"Café Lumen","mode":"rule"}]}""")
        val writer = WifiModeStore(file)
        val reader = WifiModeStore(file)
        val existing = reader.load()
        assertTrue(existing.enabled)
        assertNull(existing.find("HomeNet"))
        assertEquals("wifi", existing.find(" HomeNet ")?.dns)
        assertEquals("profile", existing.find("Café Lumen")?.dns)
        val changed = existing.copy(rules = existing.rules.map { it.copy(mode = RouteMode.Global.wire) })
        writer.save(changed)
        assertEquals(changed, reader.load())
        assertEquals("wifi", reader.load().find(" HomeNet ")?.dns)
        assertEquals(listOf("wifi_modes.json"), file.parentFile?.list()?.toList())
    }

    @Test fun importsLegacyPathAndPrefersDeviceProtectedSnapshot() {
        val current = folder.newFolder("device-protected").resolve("wifi_modes.json")
        val legacy = folder.newFile("wifi_modes.json")
        val provisioned = WifiModeConfig(true, listOf(WifiModeRule(" HomeNet ", "direct", "wifi")))
        WifiModeStore(legacy).save(provisioned)
        val store = WifiModeStore(current, legacy)
        assertEquals(provisioned, store.load())
        store.migrate()
        assertEquals(provisioned, WifiModeStore(current).load())
        store.save(provisioned.copy(enabled = false))
        store.migrate()
        assertFalse(store.load().enabled)
        assertEquals(provisioned, WifiModeStore(legacy).load())
    }

    @Test fun upgradeKeepsCurrentRulesAndMigratesOnlyTheLegacyDefault() {
        val protected = folder.newFolder("protected", "no_backup")
        val rules = protected.resolve("wifi_modes.json")
        val json = """{"enabled":true,"rules":[{"ssid":" A ","mode":"direct","dns":"wifi"},{"ssid":"B","mode":"rule","dns":"profile"}]}"""
        rules.writeText(json)
        val config = WifiModeStore(rules)
        val old = folder.newFolder("app", "no_backup").resolve("route_mode")
        val current = protected.resolve("route_mode")
        val defaults = RouteModeStore(current, old)
        defaults.migrate()
        assertNull(defaults.load())
        old.writeText("global")
        assertEquals(RouteMode.Global, defaults.load())
        defaults.migrate()
        config.migrate()
        assertEquals(RouteMode.Global, RouteModeStore(current).load())
        assertTrue(config.load().enabled)
        assertEquals("wifi", config.load().find(" A ")?.dns)
        assertEquals(RouteMode.Rule, config.load().find("B")?.routeMode)
        assertEquals(json, rules.readText())
        defaults.save(null)
        defaults.migrate()
        assertNull(RouteModeStore(current, old).load())
        assertEquals("global", old.readText())
    }

    @Test fun invalidFilesFallBackAndInvalidSaveKeepsLastSnapshot() {
        val file = folder.newFile("wifi_modes.json")
        val store = WifiModeStore(file)
        file.writeText("{broken")
        assertEquals(WifiModeConfig(), store.load())
        val saved = WifiModeConfig(true, listOf(WifiModeRule("A", "rule")))
        store.save(saved)
        assertThrows(IllegalArgumentException::class.java) { store.save(saved.copy(rules = saved.rules + saved.rules)) }
        assertEquals(saved, store.load())
    }

    @Test fun namesUseExactUtf8Bytes() {
        assertTrue(WifiModeRule.validName("网".repeat(10) + "  "))
        assertFalse(WifiModeRule.validName("网".repeat(11)))
        assertTrue(WifiModeRule.validName("  "))
        assertFalse(WifiModeRule.validName("<unknown ssid>"))
        assertFalse(WifiModeRule.validName(""))
        assertFalse(WifiModeRule.validName("\uD800"))
    }
}
