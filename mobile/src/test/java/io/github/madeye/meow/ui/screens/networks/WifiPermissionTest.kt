package io.github.madeye.meow.ui.screens.networks

import io.github.madeye.meow.bg.WifiIdentity.Access
import org.junit.Assert.assertEquals
import org.junit.Test

class WifiPermissionTest {
    @Test fun denialCanRetryAndPermanentDenialOpensAppSettings() {
        assertEquals(WifiPermissionStep.Foreground, wifiPermissionStep(Access.ForegroundDenied, 35, false, false))
        assertEquals(WifiPermissionStep.Foreground, wifiPermissionStep(Access.ForegroundDenied, 35, true, true))
        assertEquals(WifiPermissionStep.AppSettings, wifiPermissionStep(Access.ForegroundDenied, 35, true, false))
    }

    @Test fun backgroundIsRequestedSeparatelyOnTenAndViaSettingsOnEleven() {
        assertEquals(WifiPermissionStep.Background, wifiPermissionStep(Access.BackgroundMissing, 29, false, false))
        assertEquals(WifiPermissionStep.AppSettings, wifiPermissionStep(Access.BackgroundMissing, 29, true, false))
        assertEquals(WifiPermissionStep.AppSettings, wifiPermissionStep(Access.BackgroundMissing, 30, false, false))
    }

    @Test fun locationOffUsesLocationSettings() {
        assertEquals(WifiPermissionStep.LocationSettings, wifiPermissionStep(Access.LocationOff, 35, true, false))
        assertEquals(WifiPermissionStep.Ready, wifiPermissionStep(Access.Ready, 35, false, false))
    }
}
