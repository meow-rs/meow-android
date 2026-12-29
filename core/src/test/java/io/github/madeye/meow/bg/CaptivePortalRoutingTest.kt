package io.github.madeye.meow.bg

import io.github.madeye.meow.repo.PerAppMode
import java.net.InetAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptivePortalRoutingTest {

    @Test
    fun `filterSystemDnsAddresses drops loopback unspecified multicast TUN routers and duplicates`() {
        val input = listOf(
            "192.168.1.1",
            "127.0.0.1",
            "::1",
            "0.0.0.0",
            "::",
            "224.0.0.251",
            VpnService.PRIVATE_VLAN4_ROUTER,
            VpnService.PRIVATE_VLAN6_ROUTER,
            "192.168.1.1",
            "10.10.0.1",
            "2001:4860:4860::8888",
        ).map(InetAddress::getByName)

        assertEquals(
            listOf("192.168.1.1", "10.10.0.1", "2001:4860:4860:0:0:0:0:8888"),
            filterSystemDnsAddresses(input),
        )
    }

    @Test
    fun `resolveVpnAppRouting excludes CaptivePortalLogin when routing all apps`() {
        val routing = resolveVpnAppRouting(perAppMode = null, perAppPackages = emptySet())

        assertTrue(routing.allowed.isEmpty())
        assertEquals(VpnService.CAPTIVE_PORTAL_PACKAGES.toSet(), routing.disallowed)
    }

    @Test
    fun `resolveVpnAppRouting merges CaptivePortalLogin into Bypass disallowed set`() {
        val routing = resolveVpnAppRouting(
            perAppMode = PerAppMode.Bypass,
            perAppPackages = setOf("com.example.bank"),
        )

        assertTrue(routing.allowed.isEmpty())
        assertEquals(
            setOf("com.example.bank") + VpnService.CAPTIVE_PORTAL_PACKAGES,
            routing.disallowed,
        )
    }

    @Test
    fun `resolveVpnAppRouting keeps Proxy allowlist mutually exclusive with disallowed`() {
        val routing = resolveVpnAppRouting(
            perAppMode = PerAppMode.Proxy,
            perAppPackages = setOf("com.example.browser"),
        )

        assertEquals(setOf("com.example.browser"), routing.allowed)
        assertTrue(routing.disallowed.isEmpty())
    }

    @Test
    fun `resolveVpnAppRouting falls back to bypassing CaptivePortalLogin on unknown mode`() {
        val routing = resolveVpnAppRouting(
            perAppMode = null,
            perAppPackages = setOf("com.example.ignored"),
        )

        assertTrue(routing.allowed.isEmpty())
        assertEquals(VpnService.CAPTIVE_PORTAL_PACKAGES.toSet(), routing.disallowed)
    }

    @Test
    fun `resolveVpnAppRouting skips CaptivePortalLogin exclusion when disabled`() {
        val allApps = resolveVpnAppRouting(
            perAppMode = null,
            perAppPackages = emptySet(),
            captivePortalBypass = false,
        )
        assertTrue(allApps.allowed.isEmpty())
        assertTrue(allApps.disallowed.isEmpty())

        val bypassMode = resolveVpnAppRouting(
            perAppMode = PerAppMode.Bypass,
            perAppPackages = setOf("com.example.bank"),
            captivePortalBypass = false,
        )
        assertTrue(bypassMode.allowed.isEmpty())
        assertEquals(setOf("com.example.bank"), bypassMode.disallowed)
    }
}
