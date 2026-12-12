package io.github.madeye.meow.bg

import org.junit.Assert.*
import org.junit.Test

class WifiIdentityTest {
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
}
