package com.android.systemui.carplay.compat

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CarPlayHardwareProfileTest {
    @Test
    fun knownS311IdentityUsesLegacyVideoPolicyEvenWithSpoofedNewerApi() {
        assertTrue(
            CarPlayHardwareProfile.isLegacyVideoHardware(
                sdkInt = 30,
                hardware = "freescale",
                board = "imx6q",
                product = "s311_wt",
                model = "head-unit",
            ),
        )
    }

    @Test
    fun unrelatedModernDeviceKeepsModernVideoPolicy() {
        assertFalse(
            CarPlayHardwareProfile.isLegacyVideoHardware(
                sdkInt = 30,
                hardware = "qcom",
                board = "lahaina",
                product = "generic",
                model = "phone",
            ),
        )
    }
}
