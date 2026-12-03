package com.android.systemui.carplay.orchestration

import android.content.Context
import com.android.systemui.carplay.network.CarHotspotStatus
import com.android.systemui.carplay.model.WirelessStartupException
import com.android.systemui.carplay.model.WirelessStartupFailure
import com.android.systemui.carplay.network.WirelessStartupPolicy

/**
 * P5: car-hotspot (framework SoftAP) enable precondition extracted from CarPlayController.
 *
 * Polls until the hidden `setWifiApEnabled` request takes effect, honouring cancellation.
 * Behaviour is unchanged: same deadline, same poll interval, same failure reason.
 */
internal object CarHotspotEnableGuard {
    fun awaitSoftApEnabled(context: Context, isCancelled: () -> Boolean) {
        val deadline = System.nanoTime() + WirelessStartupPolicy.SOFTAP_ENABLE_MILLIS * 1_000_000L
        while (System.nanoTime() < deadline) {
            if (isCancelled() || Thread.currentThread().isInterrupted) {
                throw java.io.InterruptedIOException("SoftAP enable wait cancelled")
            }
            if (CarHotspotStatus.isEnabled(context) == true) return
            try {
                Thread.sleep(WirelessStartupPolicy.INTERFACE_POLL_MILLIS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                throw java.io.InterruptedIOException("SoftAP enable wait interrupted")
            }
        }
        if (CarHotspotStatus.isEnabled(context) != true) {
            throw WirelessStartupException(
                WirelessStartupFailure.HOTSPOT_NOT_READY,
                "Timed out waiting for the car SoftAP to enable. Turn the hotspot on in car settings and connect again.",
            )
        }
    }
}
