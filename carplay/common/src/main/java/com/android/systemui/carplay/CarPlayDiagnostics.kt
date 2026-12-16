package com.android.systemui.carplay

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import com.android.systemui.carplay.airplay.CarPlaySize
import com.android.systemui.carplay.connect.DiagnosticDownloadServer
import com.android.systemui.carplay.connect.QrCode
import com.android.systemui.carplay.host.CarPlayBackgroundSession
import java.io.File

/**
 * Public facade exposing CarDeck's CarPlay diagnostic collectors, privacy redactor, USB/Downloads
 * export store, QR encoder, and short-lived LAN download server to CarDeck's Java settings layer.
 */
object CarPlayDiagnostics {

    /**
     * Asks any live `:carplay` process to flush its buffered session logs before we read
     * `files/logs/` from disk. Uses an in-app broadcast so it never cold-starts `:carplay`.
     */
    @JvmStatic
    fun requestFlushLogs(context: Context) {
        val done = java.util.concurrent.CountDownLatch(2)
        val local = ActiveSessionLog.current
        if (local == null) done.countDown() else local.flushAsync { done.countDown() }
        val app = context.applicationContext
        runCatching {
            app.sendOrderedBroadcast(
                Intent(CarPlayConnectService.ACTION_FLUSH_LOGS).setPackage(app.packageName),
                null, object : android.content.BroadcastReceiver() {
                    override fun onReceive(context: Context?, intent: Intent?) = done.countDown()
                }, null, 0, null, null,
            )
        }.onFailure { done.countDown() }
        // Export runs on a worker. A missing service completes the ordered broadcast immediately.
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            try {
                done.await(2500L, java.util.concurrent.TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    /** Builds the CarDeck-equivalent CarPlay diagnostic block, fully redacted. */
    @JvmStatic
    fun buildCarPlayReportSection(context: Context): String {
        val appContext = context.applicationContext
        return buildString {
            appendLine("--- Last crash ---")
            appendLine(CrashRecord.report(appContext))
            appendLine()
            appendLine("--- Legacy USB / wireless / TLS provider diagnostics ---")
            append(LegacyConnectionProbe.report(appContext))
            appendLine("Connection: ${if (AirPlayPersistence.loadWirelessEnabled(appContext)) "wireless" else "USB"}")
            appendLine("Authentication: local experimental beta identity; no remote fallback")
            appendLine(
                "Video: H.264; ${AirPlayPersistence.loadFps(appContext)} fps; " +
                    "smoothVideo=${AirPlayPersistence.loadSmoothVideo(appContext)}",
            )
            val widthMm = AirPlayPersistence.loadWidthPhysicalMm(appContext)
            appendLine("CarPlay size: ${CarPlaySize.fromWidthMillimeters(widthMm).label} (${widthMm}mm)")
            appendLine(
                "Saved resolution preference (may differ from active session): " +
                    "${AirPlayPersistence.loadDisplayScalePercent(appContext)}%",
            )
            appendLine("Dock: ${CarPlayDock.load(appContext).name}")
            appendLine(
                "Audio channels: media=${AirPlayPersistence.loadMediaAudioChannel(appContext)} " +
                    "nav=${AirPlayPersistence.loadNavigationAudioChannel(appContext)} " +
                    "call=${AirPlayPersistence.loadCallAudioChannel(appContext)} " +
                    "echoCancel=${AirPlayPersistence.loadCallEchoCancellation(appContext)}",
            )
            appendLine(
                "Session: ${
                    if (CarPlayBackgroundSession.active) "active"
                    else if (CarPlayBackgroundSession.hasSession()) "connecting"
                    else "stopped"
                }",
            )
            appendLine("Head-unit board: ${Build.BOARD}; hardware: ${Build.HARDWARE}; build: ${Build.DISPLAY}")
            appendLine()
            appendLine("--- Last display negotiation (timestamps distinguish it from current settings) ---")
            appendLine(DisplayDiagnosticSnapshot.report(appContext))
            appendLine()
            appendLine("--- Last received boot and app-launch result ---")
            appendLine(StartupDiagnosticSnapshot.report(appContext))
            appendLine(
                "Startup settings: openAfterBoot=${AirPlayPersistence.loadAutoStartOnBoot(appContext)} " +
                    "connectWhenOpened=${DiPlayPreferences.autoConnect(appContext)}",
            )
            appendLine()
            appendLine("--- Hotspot auto-enable (HOTSPOT.auto) ---")
            appendLine(com.android.systemui.carplay.connect.ShellNetworkActions.readLastHotspotAutoReport(appContext))
            appendLine()
            appendLine("--- Recent own-app process exits (Android 11+) ---")
            appendLine(ProcessExitDiagnostics.report(appContext))
            appendLine()
            for (name in SessionLogFile.REPORT_NAMES) {
                val file = File(appContext.filesDir, "logs/$name")
                if (file.isFile) {
                    appendLine("--- $name ---")
                    runCatching {
                        file.useLines { lines ->
                            lines.forEach { line ->
                                DiagnosticRedactor.redact(line)?.let { appendLine(it) }
                            }
                        }
                    }.onFailure {
                        appendLine("(unreadable: ${it.javaClass.simpleName})")
                    }
                    appendLine()
                }
            }
        }
    }

    @JvmStatic
    fun redactLine(line: String): String? = DiagnosticRedactor.redact(line)

    @JvmStatic
    fun availableUsbVolumes(context: Context): List<File> =
        DiagnosticExportStore.availableUsbVolumes(context.applicationContext)

    @JvmStatic
    fun saveReport(
        context: Context,
        fileName: String,
        report: String,
        preferredRoot: File?,
    ): DiagnosticExportStore.SavedReport =
        DiagnosticExportStore.saveWithoutPicker(context.applicationContext, fileName, report, preferredRoot)

    @JvmStatic
    fun startDownloadServer(
        reportBytes: ByteArray,
        fileName: String,
        onDownloaded: Runnable?,
    ): DiagnosticDownloadServer? =
        DiagnosticDownloadServer.start(reportBytes, fileName) {
            onDownloaded?.run()
        }

    @JvmStatic
    fun renderQrBitmap(url: String, targetPx: Int): Bitmap = QrCode.toBitmap(url, targetPx)
}
