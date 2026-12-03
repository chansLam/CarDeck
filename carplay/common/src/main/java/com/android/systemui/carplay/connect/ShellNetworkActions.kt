// SPDX-License-Identifier: AGPL-3.0-only
package com.android.systemui.carplay.connect

import android.app.Activity
import android.content.Context
import android.content.Intent
import com.android.systemui.carplay.ActiveSessionLog
import com.android.systemui.carplay.AirPlayPersistence
import com.android.systemui.carplay.AsyncDiagnosticLog
import com.android.systemui.carplay.OemSettingsIntents
import com.android.systemui.carplay.network.CarHotspotEnable
import com.android.systemui.carplay.network.CarHotspotStatus
import com.android.systemui.carplay.orchestration.WirelessHotspotMode
import com.android.systemui.carplay.util.AppLog
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/**
 * SoftAP open/close and OEM Settings launch helpers for the DiPlay shell.
 * Thin wrappers so [com.android.systemui.carplay.DiPlayActivity] stays one-liners.
 */
object ShellNetworkActions {
    private const val TAG = "HOTSPOT.auto"
    private const val HOTSPOT_AUTO_LOG_REL = "logs/hotspot-auto.log"
    private const val MAX_HOTSPOT_AUTO_LINES = 16
    const val DEFAULT_HOTSPOT_SSID = "CarDeck"
    const val DEFAULT_HOTSPOT_PASS = "12345678"
    private val radioGeneration = AtomicInteger()

    fun isCarHotspotEnabled(context: Context): Boolean =
        runCatching { CarHotspotStatus.isEnabled(context) == true }.getOrDefault(false)

    /**
     * Persist credentials (when blank, defaults) and enable SoftAP via [CarHotspotEnable],
     * returning the full [CarHotspotEnable.Result] and recording a `HOTSPOT.auto` diagnostic entry.
     */
    @JvmOverloads
    fun openCarHotspotWithResult(
        context: Context,
        ssid: String = AirPlayPersistence.loadManualHotspotSsid(context),
        passphrase: String = AirPlayPersistence.loadManualHotspotPassphrase(context),
        source: String = "auto",
    ): CarHotspotEnable.Result {
        val result = runCatching {
            val rom = if (ssid.isBlank()) CarHotspotStatus.savedSoftAp(context) else null
            val apSsid = ssid.ifBlank { rom?.ssid ?: DEFAULT_HOTSPOT_SSID }
            val apPass = when {
                passphrase.isNotBlank() -> passphrase
                rom != null -> rom.passphrase
                else -> DEFAULT_HOTSPOT_PASS
            }
            AirPlayPersistence.saveManualHotspotSsid(context, apSsid)
            AirPlayPersistence.saveManualHotspotPassphrase(context, apPass)
            val res = CarHotspotEnable.enable(
                context = context,
                ssid = apSsid,
                passphrase = apPass,
                waitUntilReadyMs = 1_500L,
            ) { msg -> AsyncDiagnosticLog.append(ActiveSessionLog.current, msg) }
            recordHotspotAutoEvent(context, source, res.ok, res.diagnostic, apSsid)
            res
        }.getOrElse { error ->
            val reason = "exception:${error.javaClass.simpleName}:${error.message ?: ""}"
            recordHotspotAutoEvent(context, source, false, reason, ssid)
            CarHotspotEnable.Result(false, reason)
        }
        return result
    }

    /**
     * Persist credentials (when blank, defaults) and enable SoftAP via [CarHotspotEnable].
     * @return true when the AP reports ready / enabled.
     */
    fun openCarHotspot(
        context: Context,
        ssid: String = AirPlayPersistence.loadManualHotspotSsid(context),
        passphrase: String = AirPlayPersistence.loadManualHotspotPassphrase(context),
    ): Boolean = openCarHotspotWithResult(context, ssid, passphrase, source = "open").ok

    @JvmStatic
    fun recordHotspotAutoEvent(
        context: Context,
        source: String,
        ok: Boolean,
        reason: String,
        ssid: String = "",
    ) {
        val safeReason = reason.replace('\n', ' ').replace('\r', ' ').trim()
        val line = "HOTSPOT.auto source=$source ok=$ok reason=$safeReason" +
            if (ssid.isNotBlank()) " ssid=$ssid" else ""
        if (ok) AppLog.i(TAG, line) else AppLog.w(TAG, line)
        AsyncDiagnosticLog.append(ActiveSessionLog.current, line)
        runCatching {
            val app = context.applicationContext ?: context
            val file = File(app.filesDir, HOTSPOT_AUTO_LOG_REL)
            file.parentFile?.mkdirs()
            val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
            val existing = if (file.isFile) {
                runCatching { file.readLines() }.getOrDefault(emptyList())
            } else {
                emptyList()
            }
            val updated = (existing + "$ts $line").takeLast(MAX_HOTSPOT_AUTO_LINES)
            file.writeText(updated.joinToString("\n") + "\n")
        }
    }

    @JvmStatic
    fun readLastHotspotAutoReport(context: Context): String {
        val app = context.applicationContext ?: context
        val file = File(app.filesDir, HOTSPOT_AUTO_LOG_REL)
        if (!file.isFile) return "(none)"
        return runCatching {
            file.readText().trim().ifEmpty { "(none)" }
        }.getOrElse { "(unreadable: ${it.javaClass.simpleName})" }
    }

    /**
     * Persist the chosen connection mode so it survives a restart. Each tab must set BOTH
     * the hotspot mode AND wireless-enabled, otherwise a stale mode (e.g. MANUAL left over
     * from the hotspot tab) makes "connect" run the wrong transport.
     */
    fun saveHomeConnectionTab(context: Context, tab: String) {
        when (tab) {
            "hotspot" -> {
                AirPlayPersistence.saveWirelessHotspotMode(context, WirelessHotspotMode.MANUAL)
                AirPlayPersistence.saveWirelessEnabled(context, true)
            }
            "lan" -> {
                AirPlayPersistence.saveWirelessHotspotMode(context, WirelessHotspotMode.EXISTING_WIFI)
                AirPlayPersistence.saveWirelessEnabled(context, true)
            }
            else -> {
                AirPlayPersistence.saveWirelessHotspotMode(context, WirelessHotspotMode.WIFI_P2P)
                AirPlayPersistence.saveWirelessEnabled(context, true)
            }
        }
    }

    fun prepareHomeConnectionRadio(
        context: Context,
        tab: String,
        enableWifi: () -> Boolean,
        onReady: () -> Unit,
    ) {
        val generation = radioGeneration.incrementAndGet()
        Thread({
            if (radioGeneration.get() != generation) return@Thread
            if (tab == "hotspot") {
                openCarHotspot(context)
            } else {
                // WiFi-direct / LAN share the radio with the car hotspot: close the AP first,
                // otherwise the hotspot keeps the radio busy and direct reports "open hotspot".
                if (radioGeneration.get() != generation) return@Thread
                if (isCarHotspotEnabled(context)) closeCarHotspot(context)
                if (radioGeneration.get() != generation) return@Thread
                enableWifi()
            }
            if (radioGeneration.get() != generation) return@Thread
            onReady()
        }, "diplay-home-radio").apply { isDaemon = true }.start()
    }

    fun closeCarHotspot(context: Context): Boolean = runCatching {
        val ok = CarHotspotEnable.disable(context, restoreStationWifi = true)
        AsyncDiagnosticLog.append(
            ActiveSessionLog.current,
            "CarHotspot: close apResult=$ok now=${isCarHotspotEnabled(context)}",
        )
        ok
    }.getOrDefault(false)

    /**
     * Try [preferred] first, then [OemSettingsIntents] components (stripped Freescale ROMs).
     * Invokes [onAllFailed] when nothing launches (e.g. toast).
     */
    fun openSystemSettings(
        activity: Activity,
        preferred: Intent? = null,
        onAllFailed: () -> Unit = {},
    ): Boolean {
        if (preferred != null && runCatching { activity.startActivity(preferred) }.isSuccess) {
            return true
        }
        for (component in OemSettingsIntents.candidates) {
            if (runCatching { activity.startActivity(Intent().setComponent(component)) }.isSuccess) {
                return true
            }
        }
        onAllFailed()
        return false
    }
}
