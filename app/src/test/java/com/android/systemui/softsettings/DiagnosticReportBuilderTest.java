package com.android.systemui.softsettings;

import android.content.Context;
import android.content.SharedPreferences;
import android.provider.Settings;

import com.android.systemui.BuildConfig;
import com.android.systemui.ui.CarDeckSettings;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * Unit tests for {@link DiagnosticReportBuilder}:
 * verifies full report assembly, section completeness, module flags, log tailing,
 * and strict privacy redaction.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {30}, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
public class DiagnosticReportBuilderTest {

    private Context context;

    @Before
    public void setUp() {
        context = RuntimeEnvironment.getApplication();
    }

    @Test
    public void fullReportContainsAllStructuredSectionsAndModuleFlags() {
        // Seed tv prefs so optional module telemetry paths are exercised when compiled
        SharedPreferences tvPrefs = context.getSharedPreferences("cardeck_tv_prefs", Context.MODE_PRIVATE);
        tvPrefs.edit()
                .putString("selected_source_id", "recommended")
                .putString("favorite_channels_json", "[\"cctv1\",\"cctv13\"]")
                .putString("custom_m3u_url", "https://secret-host.example/live.m3u?token=abc")
                .apply();

        // Seed a cardeck_* setting that contains sensitive patterns to ensure redaction
        Settings.System.putString(context.getContentResolver(),
                CarDeckSettings.KEY_ONLINE_BASE, "http://192.168.1.99:8080/api?auth=private-feed");

        String report = DiagnosticReportBuilder.build(context);
        assertNotNull(report);
        assertTrue("Report should be non-trivial", report.length() > 1000);

        // Header & Executive Health Summary
        assertTrue(report.contains("Comprehensive Diagnostic Report"));
        assertTrue(report.contains("Modules: " + BuildConfig.CarDeck_MODULES));
        assertTrue(report.contains("--- Executive Health Summary ---"));
        assertTrue(report.contains("DefaultHome:"));
        assertTrue(report.contains("SettingsWrite:"));
        assertTrue(report.contains("CarPlayOfflineMfi:"));
        assertTrue(report.contains("LegacyTls:"));
        assertTrue(report.contains("CrashRecord:"));

        // All structured sections including crash diagnostics
        assertTrue(report.contains("--- 1. App, Build & Runtime Identity ---"));
        assertTrue(report.contains("--- 2. Device, Hardware, Display, Memory, Storage & Audio ---"));
        assertTrue(report.contains("--- 3. Processes, Services, Permissions & HOME / IPC ---"));
        assertTrue(report.contains("--- 4. Network, TLS, OEM Binder Services & Vehicle State ---"));
        assertTrue(report.contains("--- 5. Module & Feature Status ---"));
        assertTrue(report.contains("--- 6. CarPlay Diagnostics ---"));
        assertTrue(report.contains("--- 7. Settings (cardeck_*) ---"));
        assertTrue(report.contains("--- 8. CarDeck boot.log ("));
        assertTrue(report.contains("--- 9. CarDeck diag.log ("));
        assertTrue(report.contains("--- 10. Logcat Errors (*:E,"));
        assertTrue(report.contains("--- Logcat crash buffer ---"));
        assertTrue(report.contains("--- CarDeck crash files ---"));
        assertTrue(report.contains("--- 12. Logcat Main ("));
        assertTrue(report.contains("--- End of Diagnostic Report ("));

        // Module telemetry matches BuildConfig flags
        assertTrue(report.contains("ModuleSystemUI: compiled=" + BuildConfig.HAS_SYSTEMUI));
        assertFalse(report.contains("ModuleBrowser:"));
        assertTrue(report.contains("ModuleTv: compiled=" + BuildConfig.HAS_TV));
        if (BuildConfig.HAS_TV) {
            assertTrue(report.contains("sourceId=recommended hasCustomM3u=true favorites=2"));
        }

        // Privacy assertions: custom M3U URL & raw IP must never leak into the report
        assertFalse("Raw TV custom URL must never leak", report.contains("secret-host.example"));
        assertFalse("Raw IPv4 in cardeck_online_base must be redacted", report.contains("192.168.1.99"));
        assertFalse("URL credentials must be omitted", report.contains("private-feed"));
        assertTrue("Redacted URL placeholder should appear", report.contains("cardeck_online_base=[url]"));
    }

    @Test
    public void logBundleCollectsEveryFileIncludingNestedWithBootDiagFirst() throws Exception {
        File root = new File(context.getCacheDir(), "diag-bundle-test");
        new File(root, "crash").mkdirs();
        for (String rel : new String[]{"boot.log", "diag.log", "hotspot-auto.log", "connect.log"}) {
            File f = new File(root, rel);
            try (FileOutputStream fos = new FileOutputStream(f)) {
                fos.write((rel + " body\n").getBytes(StandardCharsets.UTF_8));
            }
        }
        File nested = new File(root, "crash/last-crash.txt");
        try (FileOutputStream fos = new FileOutputStream(nested)) {
            fos.write("crash body\n".getBytes(StandardCharsets.UTF_8));
        }

        java.util.List<File> files = DiagnosticReportBuilder.collectLogFiles(root, true);
        assertEquals("every log file, nested included", 5, files.size());
        assertEquals("boot.log", files.get(0).getName());
        assertEquals("diag.log", files.get(1).getName());
        assertTrue(files.contains(nested));

        // Empty / missing root must degrade to an empty list, never throw
        assertEquals(0, DiagnosticReportBuilder.collectLogFiles(new File(root, "nope"), true).size());

        nested.delete();
    }

    @Test
    public void readRedactedFileTailAppliesLineLimitAndPrivacyRedaction() throws Exception {
        File tmpDir = new File(context.getCacheDir(), "diag-tail-test");
        tmpDir.mkdirs();

        // Missing file
        File missing = new File(tmpDir, "missing.log");
        assertEquals("(boot.log not found)\n",
                DiagnosticReportBuilder.readRedactedFileTail(missing, 5, "boot.log"));

        // Populated file with secrets, IPs, MACs, and > maxLines entries
        File logFile = new File(tmpDir, "boot.log");
        StringBuilder content = new StringBuilder();
        content.append("line-1 safe\n");
        content.append("line-2 password=supersecret\n");
        content.append("line-3 ssid=MyHomeWifi\n");
        content.append("line-4 deviceName=JohnsPhone\n");
        content.append("line-5 peer 10.0.0.42 aa:bb:cc:dd:ee:ff ok\n");
        content.append("line-6 safe tail\n");
        content.append("line-7 FATAL exception java.lang.RuntimeException: boom\n");
        try (FileOutputStream fos = new FileOutputStream(logFile)) {
            fos.write(content.toString().getBytes(StandardCharsets.UTF_8));
        }

        String tail = DiagnosticReportBuilder.readRedactedFileTail(logFile, 3, "boot.log");
        // Kept lines should be last 3 non-dropped lines: line-5, line-6, line-7 (line-1 dropped by cap)
        assertFalse(tail.contains("line-1"));
        assertFalse(tail.contains("supersecret"));
        assertFalse(tail.contains("MyHomeWifi"));
        assertFalse(tail.contains("JohnsPhone"));
        assertFalse(tail.contains("10.0.0.42"));
        assertFalse(tail.contains("aa:bb:cc:dd:ee:ff"));
        assertTrue(tail.contains("line-5 peer [ip] [address] ok"));
        assertTrue(tail.contains("line-6 safe tail"));
        assertTrue(tail.contains("line-7 FATAL exception"));
        assertTrue(tail.contains("(redacted lines skipped: 3)"));

        logFile.delete();
    }

    @Test
    public void systemUiRunningStateReflectsRealPidNotMereServicePresence() {
        android.app.ActivityManager.RunningServiceInfo dead = new android.app.ActivityManager.RunningServiceInfo();
        dead.service = new android.content.ComponentName("com.android.systemui",
                "com.android.systemui.SystemUIService");
        dead.pid = 0;
        dead.crashCount = 4;

        android.app.ActivityManager.RunningServiceInfo alive = new android.app.ActivityManager.RunningServiceInfo();
        alive.service = new android.content.ComponentName("com.android.systemui",
                "com.android.systemui.SystemUIService");
        alive.pid = 3818;

        assertEquals("unknown", DiagnosticReportBuilder.resolveSystemUiRunningState(null, false));
        assertEquals("false", DiagnosticReportBuilder.resolveSystemUiRunningState(
                java.util.Collections.<android.app.ActivityManager.RunningServiceInfo>emptyList(), true));
        assertEquals("false", DiagnosticReportBuilder.resolveSystemUiRunningState(
                java.util.Collections.singletonList(dead), true));
        assertEquals("true", DiagnosticReportBuilder.resolveSystemUiRunningState(
                java.util.Collections.singletonList(alive), true));
    }

    @Test
    public void processCrashLogRetainsLatestThreeEntriesAndAppearsInReport() throws Exception {
        for (int i = 1; i <= 4; i++) {
            com.android.systemui.ProcessCrashLog.recordCrash(
                    context,
                    com.android.systemui.ProcessCrashLog.FILE_SYSTEMUI,
                    Thread.currentThread(),
                    new RuntimeException("boom-" + i));
        }
        String crashSection = DiagnosticReportBuilder.buildCarDeckCrashFilesSection(context);
        assertFalse("FIFO cap of 3 must evict oldest entry boom-1", crashSection.contains("boom-1"));
        assertTrue(crashSection.contains("boom-2"));
        assertTrue(crashSection.contains("boom-3"));
        assertTrue(crashSection.contains("boom-4"));

        File f = com.android.systemui.ProcessCrashLog.resolveFile(
                context, com.android.systemui.ProcessCrashLog.FILE_SYSTEMUI);
        if (f != null) f.delete();
    }

    @Test
    public void formatDurationAndIsoTimeHandleEdgeCases() {
        assertEquals("n/a", DiagnosticReportBuilder.formatDurationMs(-1L));
        assertEquals("5s", DiagnosticReportBuilder.formatDurationMs(5000L));
        assertEquals("2m 05s", DiagnosticReportBuilder.formatDurationMs(125_000L));
        assertEquals("1h 01m 01s", DiagnosticReportBuilder.formatDurationMs(3_661_000L));
        assertEquals("1d 02h 03m 04s", DiagnosticReportBuilder.formatDurationMs(93_784_000L));
        assertEquals("n/a", DiagnosticReportBuilder.formatIsoTime(0L));
        assertTrue(DiagnosticReportBuilder.formatIsoTime(1_700_000_000_000L).matches("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}"));
    }
}
