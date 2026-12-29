package io.github.madeye.meow.bg

import org.junit.Assert.*
import org.junit.Test

class WifiIdentityTest {
    @Test fun onlyPhysicalCallbacksSupportIdentity() {
        for (api in 24..27) {
            assertEquals(WifiIdentity(), WifiIdentity.identify(api, true) { error("Unexpected name read") })
        }
        for (api in listOf(28, 30, 31)) {
            assertEquals(WifiIdentity(true, "A"), WifiIdentity.identify(api, true) { "A" })
        }
    }

    @Test fun redactedAndEmptyNamesAreUnknown() {
        for (raw in listOf(null, "", "\"\"", "<unknown ssid>", "\"<unknown ssid>\"")) {
            assertNull(normalizeWifiName(raw))
        }
        assertEquals(" Café ", normalizeWifiName("\" Café \""))
    }

    @Test fun legacyAssociationMustAgreeWithSelectedConnectedNetwork() {
        assertEquals(" Café ", legacyWifiName(true, " Café ", "\" Café \""))
        assertNull(legacyWifiName(true, "other", "\" Café \""))
        assertNull(legacyWifiName(false, " Café ", "\" Café \""))
        assertNull(legacyWifiName(true, "<unknown ssid>", "<unknown ssid>"))
    }

    @Test fun physicalGenerationChangesOnlyOnHandoverOrLoss() {
        val tracker = PhysicalGeneration<String>()
        assertFalse(tracker.moveTo(null))
        assertTrue(tracker.moveTo("first"))
        val initial = tracker.value
        assertFalse(tracker.moveTo("first"))
        assertEquals(initial, tracker.value)
        assertTrue(tracker.moveTo("second"))
        assertTrue(tracker.moveTo(null))
        assertFalse(tracker.moveTo(null))
        assertTrue(tracker.moveTo("second"))
        assertEquals(initial + 3, tracker.value)
    }

    @Test fun permissionRefreshCannotPairAPendingCandidateWithTheOldGeneration() {
        val tracker = PhysicalGeneration<String>()
        tracker.moveTo("old")
        assertEquals("old", tracker.confirmed("old"))
        assertNull(tracker.confirmed("pending"))
        assertNull(tracker.confirmed(null))
        tracker.moveTo("pending")
        assertEquals("pending", tracker.confirmed("pending"))
        assertNull(tracker.confirmed("old"))
    }

    @Test fun stoppedCallbacksStayInvalidAfterRestart() {
        val generations = NetworkCallbackGeneration()
        val first = generations.start()
        assertTrue(generations.accepts(first))
        generations.stop()
        assertFalse(generations.accepts(first))
        val next = generations.start()
        assertFalse(generations.accepts(first))
        assertTrue(generations.accepts(next))
    }

    @Test fun dnsPrecedesRedialAndLinkChangesNeedNoSnapshotConsumer() {
        val events = mutableListOf<String>()
        val tracker = PhysicalGeneration<String> { events += "dns:$it" }
        fun change(network: String?, vararg dns: String) {
            tracker.publish(network, dns.toList()) { events += "network:$network" }
        }
        change("a", "first")
        change("a", "first")
        tracker.updateDns(listOf("second"))
        change("b", "third")
        change("c", "third")
        change(null)
        change(null)
        tracker.stop()
        change("a")
        assertEquals(listOf(
            "dns:[first]", "network:a", "dns:[second]", "dns:[third]", "network:b",
            "network:c", "dns:[]", "network:null", "dns:[]", "network:a",
        ), events)
    }

    @Test fun underlyingNetworkReplaysTheLatestSelectionOnlyWhileAttached() {
        val underlying = UnderlyingNetwork<String>()
        val events = mutableListOf<String?>()
        underlying.update("old")
        underlying.update("active")
        underlying.observe { events += it }
        underlying.update(null)
        underlying.observe(null)
        underlying.update("later")
        assertEquals(listOf("active", null), events)
    }
}
