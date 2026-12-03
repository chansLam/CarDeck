package com.android.systemui.carplay

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.android.systemui.carplay.util.AppLog

/** Starts the CarPlay host after boot when the user has enabled the startup option. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        // A crash that killed the process during a session can leave the head unit on CARLIFE.
        // Nothing is listening after a reboot, so release the leftover source hold once.
        com.android.systemui.carplay.host.CarPlaySourceGate.release(context)
        val launchEnabled = AirPlayPersistence.loadAutoStartOnBoot(context)
        StartupDiagnosticSnapshot.received(context, launchEnabled)
        if (!launchEnabled) return

        // enable() sleeps while STA drops. goAsync keeps the process alive off the main thread.
        val pending = goAsync()
        Thread({
            try {
                bringUpBootHotspot(context)
                launchShell(context)
            } finally {
                pending.finish()
            }
        }, "diplay-boot").apply { isDaemon = true }.start()
    }

    private fun bringUpBootHotspot(context: Context) {
        // Wireless CarPlay needs the unit's own hotspot up before the iPhone can join. KitKat lets a
        // normal app enable the saved hotspot config, so do it right at boot instead of waiting for
        // the user to open the car's tethering settings.
        if (AirPlayPersistence.loadWirelessEnabled(context) &&
            AirPlayPersistence.loadWirelessHotspotMode(context) ==
            com.android.systemui.carplay.orchestration.WirelessHotspotMode.MANUAL &&
            com.android.systemui.carplay.network.CarHotspotStatus.isEnabled(context) == false
        ) {
            val ssid = AirPlayPersistence.loadManualHotspotSsid(context).ifBlank { null }
            val pass = AirPlayPersistence.loadManualHotspotPassphrase(context)
            val result = com.android.systemui.carplay.network.CarHotspotEnable.enable(
                context = context,
                ssid = ssid,
                passphrase = pass.takeIf { ssid != null },
                waitUntilReadyMs = 0L,
            )
            AppLog.i(TAG, "boot hotspot enable ${result.diagnostic} ok=${result.ok}")
        }
    }

    private fun launchShell(context: Context) {
        val launch = Intent(context, CarPlayConnectService::class.java).apply {
            action = CarPlayConnectService.ACTION_START
        }
        try {
            context.startService(launch)
            StartupDiagnosticSnapshot.launchResult(context)
        } catch (error: RuntimeException) {
            StartupDiagnosticSnapshot.launchResult(context, error)
            AppLog.w(TAG, "Boot auto-start could not start CarPlayConnectService", error)
        }
    }

    private companion object {
        const val TAG = "xcertplay-boot"
    }
}
