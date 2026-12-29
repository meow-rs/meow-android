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
                    "http://10.10.0.1:2060/wifidog/auth?token=abc",
                    "10.10.0.1/32",
                    "IP-CIDR,172.16.5.9/16,DIRECT,no-resolve",
                    "FD00:0000:0000::1",
                ),
            ),
        )

        val loaded = CaptivePortalStore(file).load()
        assertFalse(loaded.enabled)
        assertEquals(
            listOf(
                "auth.hotel.cn",
                "+.campus.edu.cn",
                "+.airport.cn",
                "10.10.0.1/32",
                "172.16.0.0/16",
                "fd00::1/128",
            ),
            loaded.customDomains,
        )
    }

    @Test
    fun `corrupt header defaults to enabled and drops invalid lines`() {
        val file = storeFile()
        file.writeText("unexpected\n0.0.0.0/0\nportal.example.com\n10.20.30.40\nnot a host\n")

        val loaded = CaptivePortalStore(file).load()
        assertTrue(loaded.enabled)
        assertEquals(listOf("portal.example.com", "10.20.30.40/32"), loaded.customDomains)
    }

    @Test
    fun `normalizeCaptivePortalRule parses supported forms and rejects invalid inputs`() {
        assertEquals("portal.example.com", normalizeCaptivePortalRule("portal.example.com."))
        assertEquals("portal.example.com", normalizeCaptivePortalRule("portal.example.com:8080"))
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

        // IPv4 / IPv6 / CIDR / IP:port / HTTP(S) IP URL / IP-CIDR / IP-CIDR6
        assertEquals("1.2.3.4/32", normalizeCaptivePortalRule("1.2.3.4"))
        assertEquals("1.2.3.4/32", normalizeCaptivePortalRule("1.2.3.4:2060"))
        assertEquals(
            "1.2.3.4/32",
            normalizeCaptivePortalRule("http://1.2.3.4:2060/wifidog/auth?token=abc"),
        )
        assertEquals("10.10.0.0/16", normalizeCaptivePortalRule("10.10.5.6/16"))
        assertEquals(
            "10.10.0.0/16",
            normalizeCaptivePortalRule("IP-CIDR,10.10.5.6/16,DIRECT,no-resolve"),
        )
        assertEquals("1.2.3.4/32", normalizeCaptivePortalRule("IP-CIDR,1.2.3.4,DIRECT"))
        assertEquals("fd00::1/128", normalizeCaptivePortalRule("FD00:0000:0000:0000::1"))
        assertEquals("fd00::1/128", normalizeCaptivePortalRule("[fd00::1]:2060"))
        assertEquals(
            "fd00::1/128",
            normalizeCaptivePortalRule("http://[fd00::1]:2060/wifidog/auth"),
        )
        assertEquals(
            "fd00::/64",
            normalizeCaptivePortalRule("IP-CIDR6,fd00::1/64,DIRECT,no-resolve"),
        )
        assertEquals(
            "2001:db8::1:0:0:1/128",
            normalizeCaptivePortalRule("2001:0db8:0000:0000:0001:0000:0000:0001"),
        )
        assertEquals(
            "2001:db8:0:1::1/128",
            normalizeCaptivePortalRule("2001:db8:0:1:0:0:0:1"),
        )

        for (invalid in listOf(
            "",
            "   ",
            "localhost",
            "+.",
            "DOMAIN-KEYWORD,portal,DIRECT",
            "-bad.example.com",
            "bad-.example.com",
            "bad_host.example.com",
            "0.0.0.0",
            "0.0.0.0/0",
            "0.1.2.3/32",
            "127.0.0.1",
            "127.1.2.3/24",
            "224.0.0.1",
            "255.255.255.255",
            "1.2.3.4/0",
            "1.2.3.4/33",
            "1.2.3.4/+32",
            "1.2.3.4:0",
            "1.2.3.4:abc",
            "01.2.3.4",
            "999.1.1.1",
            "::/0",
            "::",
            "::1",
            "ff02::1",
            "::ffff:1.2.3.4",
            "fd00::1/129",
            "fd00::1::2",
            "fd00:::1",
            "[1.2.3.4]:2060",
            "[example.com]:80",
            "IP-CIDR,fd00::/8,DIRECT",
            "IP-CIDR6,1.2.3.4/32,DIRECT",
            "DOMAIN,1.2.3.4,DIRECT",
            "DOMAIN-SUFFIX,1.2.3.4,DIRECT",
        )) {
            assertNull("must reject '$invalid'", normalizeCaptivePortalRule(invalid))
        }
    }

    @Test
    fun `preference toggles enabled and manages custom rules with duplicate detection`() {
        val pref = CaptivePortalPreference(CaptivePortalStore(storeFile()))
        assertTrue(pref.config.value.enabled)
        assertTrue("1.2.3.4/32" in BUILTIN_CAPTIVE_PORTAL_DOMAINS)

        assertEquals(
            AddCaptivePortalRuleResult.Added("auth.hotel.cn"),
            pref.addCustomRule("http://auth.hotel.cn/login"),
        )
        assertEquals(
            AddCaptivePortalRuleResult.Added("10.10.0.1/32"),
            pref.addCustomRule("http://10.10.0.1:2060/wifidog/auth"),
        )
        assertEquals(AddCaptivePortalRuleResult.Duplicate, pref.addCustomRule("auth.hotel.cn"))
        assertEquals(AddCaptivePortalRuleResult.Duplicate, pref.addCustomRule("10.10.0.1"))
        assertEquals(
            AddCaptivePortalRuleResult.Duplicate,
            pref.addCustomRule("http://1.2.3.4:2060/wifidog/auth?token=abc"),
        )
        assertEquals(AddCaptivePortalRuleResult.Duplicate, pref.addCustomRule("1.2.3.4"))
        assertEquals(
            AddCaptivePortalRuleResult.Duplicate,
            pref.addCustomRule("DOMAIN-SUFFIX,wiwide.com,DIRECT"),
        )
        assertEquals(
            AddCaptivePortalRuleResult.Duplicate,
            pref.addCustomRule("connectivitycheck.vivo.com.cn"),
        )
        assertEquals(AddCaptivePortalRuleResult.Invalid, pref.addCustomRule("0.0.0.0/0"))
        assertEquals(AddCaptivePortalRuleResult.Invalid, pref.addCustomRule("127.0.0.1"))

        pref.setEnabled(false)
        assertFalse(pref.config.value.enabled)
        assertEquals(listOf("auth.hotel.cn", "10.10.0.1/32"), pref.config.value.customDomains)

        pref.removeCustomRule("auth.hotel.cn")
        pref.removeCustomRule("10.10.0.1/32")
        assertTrue(pref.config.value.customDomains.isEmpty())
    }

    @Test
    fun `normalizeCaptivePortalRule enforces explicitly selected rule type`() {
        // Domain
        assertEquals(
            "portal.hotel.cn",
            normalizeCaptivePortalRule("portal.hotel.cn", CaptivePortalRuleType.Domain),
        )
        assertEquals(
            "portal.hotel.cn",
            normalizeCaptivePortalRule("http://portal.hotel.cn:8080/login", CaptivePortalRuleType.Domain),
        )
        assertEquals(
            "portal.hotel.cn",
            normalizeCaptivePortalRule("DOMAIN,portal.hotel.cn,DIRECT", CaptivePortalRuleType.Domain),
        )
        assertNull(normalizeCaptivePortalRule("+.hotel.cn", CaptivePortalRuleType.Domain))
        assertNull(normalizeCaptivePortalRule("DOMAIN-SUFFIX,hotel.cn,DIRECT", CaptivePortalRuleType.Domain))
        assertNull(normalizeCaptivePortalRule("1.2.3.4", CaptivePortalRuleType.Domain))
        assertNull(normalizeCaptivePortalRule("http://1.2.3.4:2060/auth", CaptivePortalRuleType.Domain))

        // DomainSuffix (bare domain automatically gets "+." prefix)
        assertEquals(
            "+.hotel.cn",
            normalizeCaptivePortalRule("hotel.cn", CaptivePortalRuleType.DomainSuffix),
        )
        assertEquals(
            "+.hotel.cn",
            normalizeCaptivePortalRule("+.hotel.cn", CaptivePortalRuleType.DomainSuffix),
        )
        assertEquals(
            "+.hotel.cn",
            normalizeCaptivePortalRule("*.hotel.cn", CaptivePortalRuleType.DomainSuffix),
        )
        assertEquals(
            "+.hotel.cn",
            normalizeCaptivePortalRule("http://hotel.cn/login", CaptivePortalRuleType.DomainSuffix),
        )
        assertEquals(
            "+.hotel.cn",
            normalizeCaptivePortalRule("DOMAIN-SUFFIX,hotel.cn,DIRECT", CaptivePortalRuleType.DomainSuffix),
        )
        assertNull(normalizeCaptivePortalRule("DOMAIN,hotel.cn,DIRECT", CaptivePortalRuleType.DomainSuffix))
        assertNull(normalizeCaptivePortalRule("1.2.3.4", CaptivePortalRuleType.DomainSuffix))

        // IpCidr (IPv4 only)
        assertEquals(
            "1.2.3.4/32",
            normalizeCaptivePortalRule("1.2.3.4", CaptivePortalRuleType.IpCidr),
        )
        assertEquals(
            "1.2.3.4/32",
            normalizeCaptivePortalRule("http://1.2.3.4:2060/wifidog/auth", CaptivePortalRuleType.IpCidr),
        )
        assertEquals(
            "10.10.0.0/16",
            normalizeCaptivePortalRule("10.10.5.6/16", CaptivePortalRuleType.IpCidr),
        )
        assertNull(normalizeCaptivePortalRule("fd00::1", CaptivePortalRuleType.IpCidr))
        assertNull(normalizeCaptivePortalRule("IP-CIDR6,fd00::1/64,DIRECT", CaptivePortalRuleType.IpCidr))
        assertNull(normalizeCaptivePortalRule("portal.hotel.cn", CaptivePortalRuleType.IpCidr))
        assertNull(normalizeCaptivePortalRule("http://portal.hotel.cn/login", CaptivePortalRuleType.IpCidr))
        assertNull(normalizeCaptivePortalRule("0.0.0.0/0", CaptivePortalRuleType.IpCidr))

        // IpCidr6 (IPv6 only)
        assertEquals(
            "fd00::1/128",
            normalizeCaptivePortalRule("FD00::1", CaptivePortalRuleType.IpCidr6),
        )
        assertEquals(
            "fd00::1/128",
            normalizeCaptivePortalRule("http://[fd00::1]:2060/wifidog/auth", CaptivePortalRuleType.IpCidr6),
        )
        assertEquals(
            "fd00::/64",
            normalizeCaptivePortalRule("IP-CIDR6,fd00::1/64,DIRECT", CaptivePortalRuleType.IpCidr6),
        )
        assertNull(normalizeCaptivePortalRule("1.2.3.4", CaptivePortalRuleType.IpCidr6))
        assertNull(normalizeCaptivePortalRule("IP-CIDR,1.2.3.4/32,DIRECT", CaptivePortalRuleType.IpCidr6))
        assertNull(normalizeCaptivePortalRule("portal.hotel.cn", CaptivePortalRuleType.IpCidr6))
        assertNull(normalizeCaptivePortalRule("::1", CaptivePortalRuleType.IpCidr6))
    }

    @Test
    fun `captivePortalRuleDisplay extracts rule type badge and payload`() {
        assertEquals(
            CaptivePortalRuleDisplay("DOMAIN", "auth.wis.ruijie.com.cn"),
            captivePortalRuleDisplay("auth.wis.ruijie.com.cn"),
        )
        assertEquals(
            CaptivePortalRuleDisplay("DOMAIN-SUFFIX", "wiwide.com"),
            captivePortalRuleDisplay("+.wiwide.com"),
        )
        assertEquals(
            CaptivePortalRuleDisplay("IP-CIDR", "1.2.3.4/32"),
            captivePortalRuleDisplay("1.2.3.4/32"),
        )
        assertEquals(
            CaptivePortalRuleDisplay("IP-CIDR6", "fd00::1/128"),
            captivePortalRuleDisplay("fd00::1/128"),
        )
    }
}
