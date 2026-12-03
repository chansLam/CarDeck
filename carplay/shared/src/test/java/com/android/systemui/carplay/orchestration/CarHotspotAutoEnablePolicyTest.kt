package com.android.systemui.carplay.orchestration

import com.android.systemui.carplay.network.CarHotspotEnable
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for Task C: automatic SoftAP hotspot activation policy under WIRELESS and AUTO modes.
 */
class CarHotspotAutoEnablePolicyTest {

    @Test
    fun wirelessAndAutoWithoutWiredUsbAutoEnableHotspot() {
        assertTrue(
            CarPlayConnectionPolicy.shouldAutoEnableHotspot(
                connectionMode = CarPlayConnectionMode.WIRELESS,
                hotspotMode = WirelessHotspotMode.MANUAL,
                hasWiredUsbConnection = false,
            ),
        )
        assertTrue(
            CarPlayConnectionPolicy.shouldAutoEnableHotspot(
                connectionMode = CarPlayConnectionMode.AUTO,
                hotspotMode = WirelessHotspotMode.MANUAL,
                hasWiredUsbConnection = false,
            ),
        )
    }

    @Test
    fun wiredModeOrActiveUsbOrNonHotspotModeNeverAutoEnableHotspot() {
        assertFalse(
            CarPlayConnectionPolicy.shouldAutoEnableHotspot(
                connectionMode = CarPlayConnectionMode.WIRED,
                hotspotMode = WirelessHotspotMode.MANUAL,
                hasWiredUsbConnection = false,
            ),
        )
        assertFalse(
            CarPlayConnectionPolicy.shouldAutoEnableHotspot(
                connectionMode = CarPlayConnectionMode.AUTO,
                hotspotMode = WirelessHotspotMode.MANUAL,
                hasWiredUsbConnection = true,
            ),
        )
        assertFalse(
            CarPlayConnectionPolicy.shouldAutoEnableHotspot(
                connectionMode = CarPlayConnectionMode.WIRELESS,
                hotspotMode = WirelessHotspotMode.WIFI_P2P,
                hasWiredUsbConnection = false,
            ),
        )
        assertFalse(
            CarPlayConnectionPolicy.shouldAutoEnableHotspot(
                connectionMode = CarPlayConnectionMode.WIRELESS,
                hotspotMode = WirelessHotspotMode.EXISTING_WIFI,
                hasWiredUsbConnection = false,
            ),
        )
    }

    @Test
    fun hotspotResultCarriesDiagnosticReason() {
        val failure = CarHotspotEnable.Result(false, "failed requested=false detail=SecurityException:denied")
        assertFalse(failure.ok)
        assertTrue(failure.diagnostic.contains("SecurityException"))
    }
}
