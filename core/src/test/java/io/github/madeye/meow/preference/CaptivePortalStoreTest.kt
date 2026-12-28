package io.github.madeye.meow.preference

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CaptivePortalStoreTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun storeFile(): File = File(tmp.root, "captive_portal")

    @Test
    fun `missing file defaults to enabled with no custom rules`() {
        val loaded = CaptivePortalStore(storeFile()).load()
        assertTrue(loaded.enabled)
        assertTrue(loaded.customDomains.isEmpty())
    }

    @Test
    fun `round-trips enabled flag and normalized custom rules`() {
        val file = storeFile()
        val store = CaptivePortalStore(file)
        store.save(
            CaptivePortalConfig(
                enabled = false,
                customDomains = listOf(
                    "http://Auth.Hotel.CN/login",
                    "DOMAIN-SUFFIX,Campus.Edu.CN,DIRECT",
                    "*.airport.cn",
                    "auth.hotel.cn",
                ),
            ),
        )

        val loaded = CaptivePortalStore(file).load()
        assertFalse(loaded.enabled)
        assertEquals(
            listOf("auth.hotel.cn", "+.campus.edu.cn", "+.airport.cn"),
            loaded.customDomains,
        )
    }

    @Test
    fun `corrupt header defaults to enabled and drops invalid lines`() {
        val file = storeFile()
        file.writeText("unexpected\n10.0.0.1\nportal.example.com\nnot a host\n")

        val loaded = CaptivePortalStore(file).load()
        assertTrue(loaded.enabled)
        assertEquals(listOf("portal.example.com"), loaded.customDomains)
    }

    @Test
    fun `normalizeCaptivePortalRule parses supported forms and rejects invalid inputs`() {
        assertEquals("portal.example.com", normalizeCaptivePortalRule("portal.example.com."))
        assertEquals("+.example.com", normalizeCaptivePortalRule("+.EXAMPLE.COM"))
        assertEquals("+.example.com", normalizeCaptivePortalRule("*.example.com"))
        assertEquals("+.example.com", normalizeCaptivePortalRule(".example.com"))
        assertEquals(
            "auth.wis.ruijie.com.cn",
            normalizeCaptivePortalRule("http://auth.wis.ruijie.com.cn:8080/portal?id=1"),
        )
        assertEquals(
            "auth.wis.ruijie.com.cn",
            normalizeCaptivePortalRule("DOMAIN,auth.wis.ruijie.com.cn,DIRECT"),
        )
        assertEquals(
            "+.wiwide.com",
            normalizeCaptivePortalRule("DOMAIN-SUFFIX,wiwide.com,DIRECT"),
        )

        for (invalid in listOf(
            "",
            "   ",
            "localhost",
            "192.168.1.1",
            "+.",
            "IP-CIDR,10.0.0.0/8,DIRECT",
            "DOMAIN-KEYWORD,portal,DIRECT",
            "-bad.example.com",
            "bad-.example.com",
            "bad_host.example.com",
        )) {
            assertNull("must reject '$invalid'", normalizeCaptivePortalRule(invalid))
        }
    }

    @Test
    fun `preference toggles enabled and manages custom rules with duplicate detection`() {
        val pref = CaptivePortalPreference(CaptivePortalStore(storeFile()))
        assertTrue(pref.config.value.enabled)

        assertEquals(
            AddCaptivePortalRuleResult.Added("auth.hotel.cn"),
            pref.addCustomRule("http://auth.hotel.cn/login"),
        )
        assertEquals(AddCaptivePortalRuleResult.Duplicate, pref.addCustomRule("auth.hotel.cn"))
        assertEquals(
            AddCaptivePortalRuleResult.Duplicate,
            pref.addCustomRule("DOMAIN-SUFFIX,wiwide.com,DIRECT"),
        )
        assertEquals(
            AddCaptivePortalRuleResult.Duplicate,
            pref.addCustomRule("connectivitycheck.vivo.com.cn"),
        )
        assertEquals(AddCaptivePortalRuleResult.Invalid, pref.addCustomRule("10.0.0.1"))

        pref.setEnabled(false)
        assertFalse(pref.config.value.enabled)
        assertEquals(listOf("auth.hotel.cn"), pref.config.value.customDomains)

        pref.removeCustomRule("auth.hotel.cn")
        assertTrue(pref.config.value.customDomains.isEmpty())
    }
}
