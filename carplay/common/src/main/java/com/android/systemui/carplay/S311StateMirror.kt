package com.android.systemui.carplay

import android.content.Context
import android.content.Intent
import com.android.systemui.carplay.orchestration.WirelessHotspotMode

/** Public, explicitly targeted mirror consumed by S311's :carplay process. */
internal object S311StateMirror {
    private const val ACTION = "com.s311.carplay.action.STATE"

    fun publish(context: Context, state: String, detail: String = "") {
        val safeState = when (state) {
            "connecting", "connected" -> state
            else -> "disconnected"
        }
        val app = context.applicationContext
        val text = detail.ifBlank {
            if (safeState == "connected") DiPlayPreferences.phoneName(app) else ""
        }
        runCatching {
            app.sendBroadcast(Intent(ACTION).setPackage(app.packageName)
                .putExtra("state", safeState)
                .putExtra("transport", transport(app))
                .putExtra("detail", text))
        }
    }

    private fun transport(ctx: Context): String {
        if (!AirPlayPersistence.loadWirelessEnabled(ctx)) return "usb"
        return when (AirPlayPersistence.loadWirelessHotspotMode(ctx)) {
            WirelessHotspotMode.WIFI_P2P -> "direct"
            WirelessHotspotMode.MANUAL -> "hotspot"
            WirelessHotspotMode.EXISTING_WIFI -> "lan"
            else -> "direct"
        }
    }
}
