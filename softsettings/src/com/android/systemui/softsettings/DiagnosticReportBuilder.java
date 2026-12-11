package com.android.systemui.softsettings;

import android.app.ActivityManager;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.res.AssetManager;
import android.content.res.Configuration;
import android.database.Cursor;
import android.media.AudioManager;
import android.net.ConnectivityManager;
import android.net.NetworkInfo;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Debug;
import android.os.Environment;
import android.os.Process;
import android.os.StatFs;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.Surface;
import android.view.WindowManager;

import com.android.systemui.BuildConfig;
import com.android.systemui.car.CarPackages;
import com.android.systemui.car.CarStateHub;
import com.android.systemui.carplay.CarPlayDiagnostics;
import com.android.systemui.net.LegacyTls;
import com.android.systemui.ui.CarDeckSettings;
import com.android.systemui.ui.CarDeckTheme;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.RandomAccessFile;
import java.lang.reflect.Method;
import java.net.NetworkInterface;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;

/**
 * Builds the comprehensive, privacy-redacted CarDeck diagnostic report exported from
 * Settings -> About -> Generate Diagnostic Report.
 *
 * <p>Design constraints:
 * <ul>
 *   <li>Runs on Android 4.4 (API 19) through modern Android without assuming optional modules
 *       (SystemUI / TV) are compiled into the APK.</li>
 *   <li>Every collector is fault-isolated so a broken vendor service or restricted permission
 *       never aborts the rest of the report.</li>
 *   <li>All untrusted / external / log / setting values pass through
 *       {@link CarPlayDiagnostics#redactLine(String)}, and field labels avoid redactor drop
 *       triggers (such as {@code name=}, {@code ssid}, {@code token}, {@code certificate}).</li>
 * </ul>
 */
final class DiagnosticReportBuilder {

    static final int BOOT_LOG_TAIL_LINES = 400;
    static final int DIAG_LOG_TAIL_LINES = 500;
    static final int LOGCAT_ERROR_TAIL_LINES = 150;
    static final int LOGCAT_CRASH_TAIL_LINES = 100;
    static final int LOGCAT_CRASH_MAX_BYTES = 60 * 1024;
    static final long LOGCAT_CRASH_TIMEOUT_MS = 5000L;
    static final int LOGCAT_MAIN_TAIL_LINES = 500;
    /** Wired NCM bridge tag in LwipNcmBridge; its own tag keeps the direct-path evidence
     *  out of the generic 500-line main tail, where a connect-time line can be pushed out. */
    static final String NCM_BRIDGE_LOG_TAG = "xcertplay-usb";
    static final int NCM_DIRECT_TAIL_LINES = 300;
    /** Log aggregation: per-file tail, file-count cap and total char budget. */
    static final int LOG_BUNDLE_TAIL_LINES = 200;
    static final int LOG_BUNDLE_MAX_TAIL_FILES = 24;
    static final int LOG_BUNDLE_CHAR_BUDGET = 512 * 1024;
    /** Do not walk a multi-megabyte log from byte 0 just to keep the last few hundred lines. */
    private static final int LOG_TAIL_MAX_BYTES = 256 * 1024;
    private static final int LOG_TAIL_MAX_LINE_CHARS = 4096;

    private static final long LOW_DATA_WARN_BYTES = 200L * 1024L * 1024L;
    private static final long LOW_RAM_WARN_BYTES = 128L * 1024L * 1024L;
    private static final long EXEC_READ_BUDGET_MS = 2500L;

    private static final String[] KEY_PERMISSIONS = {
            "android.permission.SYSTEM_ALERT_WINDOW",
            "android.permission.WRITE_SETTINGS",
            "android.permission.WRITE_SECURE_SETTINGS",
            "android.permission.STATUS_BAR",
            "android.permission.STATUS_BAR_SERVICE",
            "android.permission.RECEIVE_BOOT_COMPLETED",
            "android.permission.INTERNET",
            "android.permission.ACCESS_NETWORK_STATE",
            "android.permission.ACCESS_WIFI_STATE",
            "android.permission.CHANGE_WIFI_STATE",
            "android.permission.BLUETOOTH",
            "android.permission.BLUETOOTH_ADMIN",
            "android.permission.WRITE_EXTERNAL_STORAGE",
            "android.permission.READ_EXTERNAL_STORAGE",
            "android.permission.MANAGE_USB",
            "android.permission.KILL_BACKGROUND_PROCESSES",
            "coagent.permission.SEND_PROTOCOL"
    };

    private static final String[] SAFE_SYS_PROPS = {
            "ro.build.display.id",
            "ro.build.version.incremental",
            "ro.build.type",
            "ro.build.tags",
            "ro.product.board",
            "ro.board.platform",
            "ro.hardware",
            "ro.product.cpu.abi",
            "ro.product.cpu.abi2",
            "ro.sf.lcd_density",
            "persist.sys.timezone",
            "persist.sys.language",
            "persist.sys.country",
            "sys.boot_completed",
            "init.svc.bootanim",
            "ro.coagent.platform",
            "ro.coagent.cartype",
            "ro.incall.version",
            "persist.coagent.daynight"
    };

    private static final String[] OEM_SYSTEM_SETTINGS = {
            "coagent_settings_day_night_mode",
            "coagent_settings_key_test_mode",
            "navi_app",
            "screen_brightness",
            "screen_brightness_mode",
            "screen_off_timeout",
            "accelerometer_rotation",
            "font_scale"
    };

    private static final String[] OEM_PACKAGES = {
            CarPackages.NAVI_TENCENT,
            CarPackages.NAVI_AMAP,
            CarPackages.DESKTOP_MAP,
            CarPackages.MUSIC_WT,
            CarPackages.RADIO_TENCENT,
            CarPackages.DESKTOP_RADIO,
            CarPackages.PHONE,
            CarPackages.CALL_CENTER,
            CarPackages.AIR_CONDITIONER,
            CarPackages.VEHICLE_SETTING,
            CarPackages.COMFORT_COCKPIT,
            CarPackages.CAR_DVR,
            CarPackages.ERYANET_LINK,
            CarPackages.SYSTEM_SETTING,
            CarPackages.SOFT_MANAGER,
            CarPackages.FILE_MANAGER,
            CarPackages.USER_CENTER,
            CarPackages.INSTRUCTIONS,
            CarPackages.SPEECH,
            CarPackages.LAUNCHER_WT
    };

    private DiagnosticReportBuilder() {
    }

    static String build(Context context) {
        final Context appCtx = context.getApplicationContext() != null
                ? context.getApplicationContext() : context;
        final long startMs = SystemClock.elapsedRealtime();

        PackageInfo pi = loadPackageInfo(appCtx);
        String pkg = appCtx.getPackageName();
        String verLabel = pi != null
                ? (pi.versionName + " (" + pi.versionCode + ")")
                : (BuildConfig.VERSION_NAME + " (" + BuildConfig.VERSION_CODE + ")");

        // Collect reusable snapshots once so Health Summary and detail sections stay consistent.
        List<ActivityManager.RunningAppProcessInfo> ownProcs = loadOwnProcesses(appCtx);
        List<ActivityManager.RunningServiceInfo> ownServices = loadOwnServices(appCtx);
        boolean servicesQueried = ownServices != null;
        if (ownServices == null) {
            ownServices = Collections.emptyList();
        }
        HomeSnapshot homeSnap = loadHomeSnapshot(appCtx);
        boolean canWriteSettings = safeCanWrite(appCtx);
        boolean configProviderReachable = probeConfigProvider(appCtx);
        boolean notifListenerEnabled = isNotificationListenerEnabled(appCtx);
        StorageStats dataStorage = readStatFs("/data");
        ActivityManager.MemoryInfo amMem = loadAmMemoryInfo(appCtx);
        MfiStatus mfiStatus = checkMfiAssets(appCtx);
        List<String> nativeLibs = listNativeLibraries(pi);
        TlsSnapshot tlsSnap = probeTls(appCtx);
        String carPlaySection = safeBuildCarPlaySection(appCtx);
        String cardeckCrashFilesSection = buildCarDeckCrashFilesSection(appCtx);
        boolean hasProcessCrashFile = hasNonEmptyProcessCrashFile(appCtx);
        boolean hasRecordedCrash = hasProcessCrashFile || (carPlaySection != null
                && !carPlaySection.contains("--- Last crash ---\nnone")
                && !carPlaySection.contains("--- Last crash ---\r\nnone")
                && !carPlaySection.contains("No crash recorded"));

        StringBuilder sb = new StringBuilder(65536);

        // ==== 1. Header & Executive Health Summary ====
        sb.append("====================================================================\n");
        sb.append("CarDeck ").append(verLabel).append(" · Comprehensive Diagnostic Report\n");
        sb.append("====================================================================\n");
        sb.append("GeneratedAt: ").append(formatIsoTime(System.currentTimeMillis()))
                .append(" (tz=").append(TimeZone.getDefault().getID())
                .append(", locale=").append(Locale.getDefault().toString()).append(")\n");
        sb.append("Modules: ").append(BuildConfig.CarDeck_MODULES)
                .append(" [systemui=").append(BuildConfig.HAS_SYSTEMUI)
                .append(", tv=").append(BuildConfig.HAS_TV).append("]\n");
        sb.append("Package: ").append(pkg)
                .append(" | Android ").append(Build.VERSION.RELEASE)
                .append(" (API ").append(Build.VERSION.SDK_INT).append(")\n");
        sb.append("HeadUnit: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
                .append(" | CarType: ").append(readCarType(appCtx)).append("\n\n");

        appendHealthSummary(sb, pi, pkg, ownProcs, ownServices, servicesQueried, homeSnap,
                canWriteSettings, configProviderReachable, notifListenerEnabled,
                dataStorage, amMem, mfiStatus, nativeLibs, tlsSnap, hasRecordedCrash);

        // ==== 2. App, Build & Runtime Identity ====
        sb.append("\n--- 1. App, Build & Runtime Identity ---\n");
        appendAppRuntimeSection(sb, appCtx, pi, nativeLibs);

        // ==== 3. Device, Display, CPU, Memory, Storage & Audio ====
        sb.append("\n--- 2. Device, Hardware, Display, Memory, Storage & Audio ---\n");
        appendHardwareAndSystemSection(sb, appCtx, dataStorage, amMem);

        // ==== 4. Processes, Services, Permissions & HOME / IPC ====
        sb.append("\n--- 3. Processes, Services, Permissions & HOME / IPC ---\n");
        appendProcessServicePermissionSection(sb, appCtx, ownProcs, ownServices,
                homeSnap, canWriteSettings, configProviderReachable, notifListenerEnabled);

        // ==== 5. Network, TLS, OEM Services & Vehicle State ====
        sb.append("\n--- 4. Network, TLS, OEM Binder Services & Vehicle State ---\n");
        appendNetworkAndOemSection(sb, appCtx, tlsSnap);

        // ==== 6. Module & Feature Diagnostics ====
        sb.append("\n--- 5. Module & Feature Status ---\n");
        appendModuleStatusSection(sb, appCtx, mfiStatus);

        // ==== 7. CarPlay Diagnostics (CarDeck collectors) ====
        sb.append("\n--- 6. CarPlay Diagnostics ---\n");
        if (!TextUtils.isEmpty(carPlaySection)) {
            sb.append(carPlaySection);
            if (!carPlaySection.endsWith("\n")) sb.append('\n');
        } else {
            sb.append("(CarPlay diagnostics unavailable)\n");
        }

        // ==== 7b. Wired NCM direct path (own tag, survives main-tail rotation) ====
        sb.append("\n--- 6b. Wired NCM direct (logcat tag ")
                .append(NCM_BRIDGE_LOG_TAG)
                .append(", last ").append(NCM_DIRECT_TAIL_LINES)
                .append(" lines, redacted; empty = bridge never started this boot) ---\n");
        sb.append(readRedactedLogcat(
                new String[]{"logcat", "-v", "threadtime", "-d", "-s", NCM_BRIDGE_LOG_TAG + ":V"},
                new String[]{"logcat", "-d", "-s", NCM_BRIDGE_LOG_TAG + ":V"},
                NCM_DIRECT_TAIL_LINES,
                "ncm-direct"));

        // ==== 8. CarDeck Settings (cardeck_*) ====
        sb.append("\n--- 7. Settings (cardeck_*) ---\n");
        appendCarDeckSettingsSection(sb, appCtx);

        // ==== 9. Boot Log (/sdcard/CarDeck/boot.log) ====
        File cardeckDir = new File(Environment.getExternalStorageDirectory(), "CarDeck");
        File bootLog = new File(cardeckDir, "boot.log");
        sb.append("\n--- 8. CarDeck boot.log (")
                .append(describeFileMeta(bootLog))
                .append(", last ").append(BOOT_LOG_TAIL_LINES).append(" lines, redacted) ---\n");
        sb.append(readRedactedFileTail(bootLog, BOOT_LOG_TAIL_LINES, "boot.log"));

        // ==== 10. Diag Log (/sdcard/CarDeck/diag.log) ====
        File diagLog = new File(cardeckDir, "diag.log");
        sb.append("\n--- 9. CarDeck diag.log (")
                .append(describeFileMeta(diagLog))
                .append(", last ").append(DIAG_LOG_TAIL_LINES).append(" lines, redacted) ---\n");
        sb.append(readRedactedFileTail(diagLog, DIAG_LOG_TAIL_LINES, "diag.log"));

        // ==== 10b. Aggregate every log file we own (inventory + tails) ====
        sb.append("\n--- 9b. All log files (inventory + tails, redacted) ---\n");
        appendLogBundleSection(sb, appCtx);

        // ==== 11. Logcat Errors & Crash Buffer ====
        sb.append("\n--- 10. Logcat Errors (*:E, last ")
                .append(LOGCAT_ERROR_TAIL_LINES).append(" lines, redacted) ---\n");
        sb.append(readRedactedLogcat(
                new String[]{"logcat", "-v", "threadtime", "-d", "*:E"},
                new String[]{"logcat", "-d", "*:E"},
                LOGCAT_ERROR_TAIL_LINES,
                "logcat-errors"));

        // ==== 11. Logcat Crash Buffer (all API levels, 5s timeout, 60KB cap) ====
        sb.append("\n--- Logcat crash buffer ---\n");
        sb.append(readLogcatCrashBuffer());

        // ==== 11b. CarDeck crash files ====
        sb.append("\n--- CarDeck crash files ---\n");
        sb.append(cardeckCrashFilesSection);

        // ==== 12. Logcat Main Tail ====
        sb.append("\n--- 12. Logcat Main (last ")
                .append(LOGCAT_MAIN_TAIL_LINES).append(" lines, redacted) ---\n");
        sb.append(readRedactedLogcat(
                new String[]{"logcat", "-v", "threadtime", "-d", "-t",
                        String.valueOf(LOGCAT_MAIN_TAIL_LINES)},
                new String[]{"logcat", "-d", "-t", String.valueOf(LOGCAT_MAIN_TAIL_LINES)},
                LOGCAT_MAIN_TAIL_LINES,
                "logcat"));

        long elapsedMs = SystemClock.elapsedRealtime() - startMs;
        sb.append("\n--- End of Diagnostic Report (collected in ")
                .append(elapsedMs).append(" ms, ")
                .append(sb.length()).append(" chars) ---\n");
        return sb.toString();
    }

    // ------------------------------------------------------------------ Health Summary

    private static void appendHealthSummary(
            StringBuilder sb,
            PackageInfo pi,
            String pkg,
            List<ActivityManager.RunningAppProcessInfo> ownProcs,
            List<ActivityManager.RunningServiceInfo> ownServices,
            boolean servicesQueried,
            HomeSnapshot homeSnap,
            boolean canWriteSettings,
            boolean configProviderReachable,
            boolean notifListenerEnabled,
            StorageStats dataStorage,
            ActivityManager.MemoryInfo amMem,
            MfiStatus mfiStatus,
            List<String> nativeLibs,
            TlsSnapshot tlsSnap,
            boolean hasRecordedCrash) {

        sb.append("--- Executive Health Summary ---\n");

        // 1. System / Persistent privileges
        ApplicationInfo ai = pi != null ? pi.applicationInfo : null;
        boolean isSystem = ai != null && (ai.flags & ApplicationInfo.FLAG_SYSTEM) != 0;
        boolean isPersistent = ai != null && (ai.flags & ApplicationInfo.FLAG_PERSISTENT) != 0;
        if (BuildConfig.HAS_SYSTEMUI) {
            sb.append(isSystem ? "[OK]   " : "[WARN] ")
                    .append("SystemPrivilege: systemApp=").append(isSystem)
                    .append(" persistent=").append(isPersistent)
                    .append(" sharedUid=").append(pi != null && pi.sharedUserId != null ? pi.sharedUserId : "<none>")
                    .append('\n');
        } else {
            sb.append("[INFO] ")
                    .append("StandaloneMode: systemApp=").append(isSystem)
                    .append(" persistent=").append(isPersistent)
                    .append(" sharedUid=").append(pi != null && pi.sharedUserId != null ? pi.sharedUserId : "<none>")
                    .append('\n');
        }

        // 2. Default HOME launcher
        boolean homeIsSelf = pkg.equals(homeSnap.defaultHomePkg);
        sb.append(homeIsSelf ? "[OK]   " : "[INFO] ")
                .append("DefaultHome: ").append(homeSnap.defaultHomeComponent)
                .append(" (candidates=").append(homeSnap.candidates.size()).append(")\n");

        // 3. Settings persistence
        sb.append(canWriteSettings ? "[OK]   " : "[WARN] ")
                .append("SettingsWrite: writable=").append(canWriteSettings)
                .append(" configProvider=").append(configProviderReachable).append('\n');

        // 4. SystemUI service check (only when SystemUI module is included)
        if (BuildConfig.HAS_SYSTEMUI) {
            String runningVal = resolveSystemUiRunningState(ownServices, servicesQueried);
            ActivityManager.RunningServiceInfo sysUiSvc = findServiceContaining(ownServices, "SystemUIService");
            boolean ok = "true".equals(runningVal);
            sb.append(ok ? "[OK]   " : "[WARN] ")
                    .append("SystemUIService: running=").append(runningVal);
            if (sysUiSvc != null) {
                sb.append(" pid=").append(sysUiSvc.pid)
                        .append(" crashes=").append(sysUiSvc.crashCount);
            }
            sb.append(" notifListenerEnabled=").append(notifListenerEnabled).append('\n');
        }

        // 5. Own processes & services
        sb.append("[INFO] ")
                .append("OwnRuntime: processes=").append(ownProcs.size())
                .append(" services=").append(ownServices.size())
                .append(" nativeLibs=").append(nativeLibs.size()).append('\n');

        // 6. Native libraries & CarPlay MFi assets
        if (nativeLibs.isEmpty()) {
            sb.append("[WARN] NativeLibs: none found in nativeLibraryDir (check PrivilegedNativeLibraries on API 19)\n");
        }
        sb.append((mfiStatus.hasKey && mfiStatus.hasP7b) ? "[OK]   " : "[INFO] ")
                .append("CarPlayOfflineMfi: keyPk8=").append(mfiStatus.hasKey ? (mfiStatus.keyBytes + "B") : "missing")
                .append(" p7b=").append(mfiStatus.hasP7b ? (mfiStatus.p7bBytes + "B") : "missing")
                .append('\n');

        // 7. TLS provider
        sb.append(tlsSnap.ok ? "[OK]   " : "[WARN] ")
                .append("LegacyTls: ").append(tlsSnap.summary).append('\n');

        // 8. RAM & /data storage
        if (amMem != null) {
            boolean lowRam = amMem.lowMemory || (amMem.availMem > 0 && amMem.availMem < LOW_RAM_WARN_BYTES);
            sb.append(lowRam ? "[WARN] " : "[OK]   ")
                    .append("Memory: avail=").append(formatBytes(amMem.availMem))
                    .append(" / total=").append(formatBytes(amMem.totalMem))
                    .append(" lowMemory=").append(amMem.lowMemory).append('\n');
        }
        if (dataStorage != null) {
            boolean lowData = dataStorage.availBytes < LOW_DATA_WARN_BYTES;
            sb.append(lowData ? "[WARN] " : "[OK]   ")
                    .append("DataStorage: avail=").append(formatBytes(dataStorage.availBytes))
                    .append(" / total=").append(formatBytes(dataStorage.totalBytes))
                    .append(" (").append(dataStorage.usedPercent()).append("% used)\n");
        }

        // 9. Crash record check
        sb.append(hasRecordedCrash ? "[WARN] " : "[OK]   ")
                .append("CrashRecord: ").append(hasRecordedCrash ? "crash recorded (see CarPlay Diagnostics & boot.log)" : "none")
                .append('\n');
    }

    // ------------------------------------------------------------------ Section 1: App & Runtime

    private static void appendAppRuntimeSection(
            StringBuilder sb, Context ctx, PackageInfo pi, List<String> nativeLibs) {
        sb.append("Version: ").append(BuildConfig.VERSION_NAME)
                .append(" (code=").append(BuildConfig.VERSION_CODE)
                .append(", buildType=").append(BuildConfig.BUILD_TYPE)
                .append(", debug=").append(BuildConfig.DEBUG).append(")\n");
        sb.append("Modules: ").append(BuildConfig.CarDeck_MODULES)
                .append(" (systemui=").append(BuildConfig.HAS_SYSTEMUI)
                .append(", tv=").append(BuildConfig.HAS_TV).append(")\n");
        sb.append("Process: pid=").append(Process.myPid())
                .append(" uid=").append(Process.myUid())
                .append(" proc=").append(readCurrentProcessName()).append('\n');
        sb.append("Uptime: elapsed=").append(formatDurationMs(SystemClock.elapsedRealtime()))
                .append(" awake=").append(formatDurationMs(SystemClock.uptimeMillis())).append('\n');

        if (pi != null) {
            sb.append("PkgInfo: pkg=").append(pi.packageName)
                    .append(" ver=").append(pi.versionName)
                    .append(" code=").append(pi.versionCode)
                    .append(" sharedUid=").append(pi.sharedUserId != null ? pi.sharedUserId : "<none>")
                    .append('\n');
            sb.append("InstallTime: first=").append(formatIsoTime(pi.firstInstallTime))
                    .append(" updated=").append(formatIsoTime(pi.lastUpdateTime)).append('\n');
            ApplicationInfo ai = pi.applicationInfo;
            if (ai != null) {
                boolean isSystem = (ai.flags & ApplicationInfo.FLAG_SYSTEM) != 0;
                boolean isUpdatedSys = (ai.flags & ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0;
                boolean isPersistent = (ai.flags & ApplicationInfo.FLAG_PERSISTENT) != 0;
                boolean isDebuggable = (ai.flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0;
                sb.append("AppFlags: targetSdk=").append(ai.targetSdkVersion)
                        .append(" system=").append(isSystem)
                        .append(" updatedSystem=").append(isUpdatedSys)
                        .append(" persistent=").append(isPersistent)
                        .append(" debuggable=").append(isDebuggable).append('\n');
                sb.append("SourceApk: ").append(safePath(ai.sourceDir))
                        .append(" (").append(describeFileSize(ai.sourceDir)).append(")\n");
                sb.append("DataDir: ").append(safePath(ai.dataDir)).append('\n');
                sb.append("NativeLibDir: ").append(safePath(ai.nativeLibraryDir))
                        .append(" (").append(nativeLibs.size()).append(" files)\n");
                if (!nativeLibs.isEmpty()) {
                    sb.append("NativeLibs: ").append(joinStrings(nativeLibs, ", ")).append('\n');
                }
            }
        }
    }

    // ------------------------------------------------------------------ Section 2: Hardware & System

    @SuppressWarnings("deprecation")
    private static void appendHardwareAndSystemSection(
            StringBuilder sb, Context ctx, StorageStats dataStorage, ActivityManager.MemoryInfo amMem) {
        // OS / Build / Kernel
        sb.append("Android: release=").append(Build.VERSION.RELEASE)
                .append(" sdk=").append(Build.VERSION.SDK_INT)
                .append(" codename=").append(Build.VERSION.CODENAME)
                .append(" incremental=").append(Build.VERSION.INCREMENTAL).append('\n');
        sb.append("Device: manufacturer=").append(Build.MANUFACTURER)
                .append(" brand=").append(Build.BRAND)
                .append(" model=").append(Build.MODEL)
                .append(" product=").append(Build.PRODUCT)
                .append(" device=").append(Build.DEVICE).append('\n');
        sb.append("Hardware: board=").append(Build.BOARD)
                .append(" hardware=").append(Build.HARDWARE)
                .append(" abis=").append(readSupportedAbis()).append('\n');
        sb.append("BuildId: display=").append(Build.DISPLAY)
                .append(" type=").append(Build.TYPE)
                .append(" tags=").append(Build.TAGS).append('\n');
        appendRedactedLine(sb, "Fingerprint: " + Build.FINGERPRINT);
        appendRedactedLine(sb, "Kernel: " + readSingleLine("/proc/version", "unknown"));
        sb.append("LoadAvg: ").append(readSingleLine("/proc/loadavg", "unknown"))
                .append(" | ProcUptime: ").append(readSingleLine("/proc/uptime", "unknown")).append('\n');

        // Display & Configuration
        DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
        Configuration cfg = ctx.getResources().getConfiguration();
        String realSize = "unknown";
        String rotation = "unknown";
        String refresh = "unknown";
        try {
            WindowManager wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
            if (wm != null) {
                Display d = wm.getDefaultDisplay();
                if (d != null) {
                    DisplayMetrics realDm = new DisplayMetrics();
                    d.getRealMetrics(realDm);
                    realSize = realDm.widthPixels + "x" + realDm.heightPixels;
                    rotation = rotationLabel(d.getRotation());
                    refresh = String.format(Locale.US, "%.1fHz", d.getRefreshRate());
                }
            }
        } catch (Throwable ignored) {
        }
        sb.append("Display: metrics=").append(dm.widthPixels).append('x').append(dm.heightPixels)
                .append(" real=").append(realSize)
                .append(" dpi=").append(dm.densityDpi)
                .append(" density=").append(String.format(Locale.US, "%.2f", dm.density))
                .append(" scaledDensity=").append(String.format(Locale.US, "%.2f", dm.scaledDensity))
                .append(" rot=").append(rotation)
                .append(" refresh=").append(refresh).append('\n');
        int nightMask = cfg.uiMode & Configuration.UI_MODE_NIGHT_MASK;
        String nightStr = nightMask == Configuration.UI_MODE_NIGHT_YES ? "NIGHT"
                : (nightMask == Configuration.UI_MODE_NIGHT_NO ? "DAY" : "UNDEF");
        sb.append("Config: orientation=").append(cfg.orientation == Configuration.ORIENTATION_LANDSCAPE ? "LAND"
                        : (cfg.orientation == Configuration.ORIENTATION_PORTRAIT ? "PORT" : String.valueOf(cfg.orientation)))
                .append(" screenDp=").append(cfg.screenWidthDp).append('x').append(cfg.screenHeightDp)
                .append(" swDp=").append(cfg.smallestScreenWidthDp)
                .append(" uiMode=0x").append(Integer.toHexString(cfg.uiMode))
                .append('(').append(nightStr).append(')')
                .append(" fontScale=").append(cfg.fontScale).append('\n');

        // CPU
        sb.append("CPU: ").append(readCpuDetail()).append('\n');

        // Memory
        Map<String, Long> memInfo = readProcMemInfoKb();
        if (!memInfo.isEmpty()) {
            sb.append("ProcMemInfo:");
            String[] keys = {"MemTotal", "MemFree", "MemAvailable", "Buffers", "Cached", "SwapTotal", "SwapFree"};
            for (String k : keys) {
                Long kb = memInfo.get(k);
                if (kb != null) {
                    sb.append(' ').append(k).append('=').append(formatBytes(kb * 1024L));
                }
            }
            sb.append('\n');
        }
        if (amMem != null) {
            sb.append("ActivityManagerMem: avail=").append(formatBytes(amMem.availMem))
                    .append(" total=").append(formatBytes(amMem.totalMem))
                    .append(" threshold=").append(formatBytes(amMem.threshold))
                    .append(" lowMemory=").append(amMem.lowMemory).append('\n');
        }
        Runtime rt = Runtime.getRuntime();
        long heapUsed = rt.totalMemory() - rt.freeMemory();
        sb.append("JvmHeap: used=").append(formatBytes(heapUsed))
                .append(" total=").append(formatBytes(rt.totalMemory()))
                .append(" max=").append(formatBytes(rt.maxMemory()))
                .append(" nativeHeapAlloc=").append(formatBytes(Debug.getNativeHeapAllocatedSize()))
                .append('\n');

        // Storage
        appendStorageLine(sb, "/data", dataStorage);
        appendStorageLine(sb, "/system", readStatFs("/system"));
        appendStorageLine(sb, "/cache", readStatFs("/cache"));
        String extState = "unknown";
        File extDir = null;
        try {
            extState = Environment.getExternalStorageState();
            extDir = Environment.getExternalStorageDirectory();
        } catch (Throwable ignored) {
        }
        sb.append("ExternalStorage: state=").append(extState);
        if (extDir != null) {
            StorageStats extStats = readStatFs(extDir.getAbsolutePath());
            sb.append(" path=").append(extDir.getAbsolutePath());
            if (extStats != null) {
                sb.append(" avail=").append(formatBytes(extStats.availBytes))
                        .append(" / total=").append(formatBytes(extStats.totalBytes));
            }
        }
        sb.append('\n');
        sb.append("AppDirs: filesDir=").append(formatBytes(dirSizeBounded(ctx.getFilesDir(), 200)))
                .append(" cacheDir=").append(formatBytes(dirSizeBounded(ctx.getCacheDir(), 200)))
                .append('\n');

        // Audio & Brightness
        appendAudioAndBrightness(sb, ctx);
    }

    private static void appendAudioAndBrightness(StringBuilder sb, Context ctx) {
        try {
            AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
            if (am != null) {
                sb.append("Audio: mode=").append(audioModeLabel(am.getMode()))
                        .append(" ringer=").append(ringerModeLabel(am.getRingerMode()))
                        .append(" musicActive=").append(am.isMusicActive())
                        .append(" speaker=").append(am.isSpeakerphoneOn())
                        .append(" btA2dp=").append(am.isBluetoothA2dpOn())
                        .append(" btSco=").append(am.isBluetoothScoOn()).append('\n');
                sb.append("Volumes:")
                        .append(" music=").append(volPair(am, AudioManager.STREAM_MUSIC))
                        .append(" ring=").append(volPair(am, AudioManager.STREAM_RING))
                        .append(" notif=").append(volPair(am, AudioManager.STREAM_NOTIFICATION))
                        .append(" call=").append(volPair(am, AudioManager.STREAM_VOICE_CALL))
                        .append(" system=").append(volPair(am, AudioManager.STREAM_SYSTEM))
                        .append(" alarm=").append(volPair(am, AudioManager.STREAM_ALARM))
                        .append('\n');
            }
        } catch (Throwable t) {
            sb.append("Audio: unavailable (").append(t.getClass().getSimpleName()).append(")\n");
        }
        try {
            ContentResolver cr = ctx.getContentResolver();
            int brightness = Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS, -1);
            int mode = Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE, -1);
            sb.append("ScreenBrightness: value=").append(brightness)
                    .append(" mode=").append(mode == Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC ? "AUTO"
                            : (mode == Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL ? "MANUAL" : String.valueOf(mode)))
                    .append('\n');
        } catch (Throwable ignored) {
        }
    }

    // ------------------------------------------------------------------ Section 3: Processes, Services, Permissions, HOME

    private static void appendProcessServicePermissionSection(
            StringBuilder sb,
            Context ctx,
            List<ActivityManager.RunningAppProcessInfo> ownProcs,
            List<ActivityManager.RunningServiceInfo> ownServices,
            HomeSnapshot homeSnap,
            boolean canWriteSettings,
            boolean configProviderReachable,
            boolean notifListenerEnabled) {

        // Own processes + PSS memory
        sb.append("OwnProcesses (").append(ownProcs.size()).append("):\n");
        if (ownProcs.isEmpty()) {
            sb.append("  (none visible)\n");
        } else {
            ActivityManager am = (ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
            int[] pids = new int[ownProcs.size()];
            for (int i = 0; i < ownProcs.size(); i++) {
                pids[i] = ownProcs.get(i).pid;
            }
            Debug.MemoryInfo[] memInfos = null;
            if (am != null) {
                try {
                    memInfos = am.getProcessMemoryInfo(pids);
                } catch (Throwable ignored) {
                }
            }
            for (int i = 0; i < ownProcs.size(); i++) {
                ActivityManager.RunningAppProcessInfo p = ownProcs.get(i);
                sb.append("  - pid=").append(p.pid)
                        .append(" uid=").append(p.uid)
                        .append(" imp=").append(p.importance)
                        .append(" proc=").append(p.processName);
                if (memInfos != null && i < memInfos.length && memInfos[i] != null) {
                    sb.append(" pss=").append(memInfos[i].getTotalPss()).append("KB")
                            .append(" privDirty=").append(memInfos[i].getTotalPrivateDirty()).append("KB");
                }
                sb.append('\n');
            }
        }

        // Own running services
        sb.append("OwnServices (").append(ownServices.size()).append("):\n");
        if (ownServices.isEmpty()) {
            sb.append("  (none visible)\n");
        } else {
            long now = SystemClock.elapsedRealtime();
            for (ActivityManager.RunningServiceInfo s : ownServices) {
                String cls = s.service != null ? s.service.getShortClassName() : "unknown";
                long ageMs = s.activeSince > 0 ? Math.max(0L, now - s.activeSince) : -1L;
                sb.append("  - svc=").append(cls)
                        .append(" proc=").append(s.process)
                        .append(" pid=").append(s.pid)
                        .append(" fg=").append(s.foreground)
                        .append(" crashes=").append(s.crashCount)
                        .append(" restarting=").append(s.restarting > 0)
                        .append(" active=").append(ageMs >= 0 ? formatDurationMs(ageMs) : "n/a")
                        .append('\n');
            }
        }

        // HOME resolution & IPC
        sb.append("DefaultHome: ").append(homeSnap.defaultHomeComponent).append('\n');
        sb.append("HomeCandidates (").append(homeSnap.candidates.size()).append("): ")
                .append(homeSnap.candidates.isEmpty() ? "(none)" : joinStrings(homeSnap.candidates, ", "))
                .append('\n');
        sb.append("SettingsIpc: canWrite=").append(canWriteSettings)
                .append(" configProvider=").append(configProviderReachable)
                .append(" notifListenerEnabled=").append(notifListenerEnabled)
                .append(" diagEnabled=").append(CarDeckSettings.isDiagEnabled(ctx)).append('\n');

        // Key permissions
        PackageManager pm = ctx.getPackageManager();
        String pkg = ctx.getPackageName();
        List<String> granted = new ArrayList<String>();
        List<String> denied = new ArrayList<String>();
        for (String perm : KEY_PERMISSIONS) {
            String shortPerm = perm.startsWith("android.permission.")
                    ? perm.substring("android.permission.".length()) : perm;
            try {
                if (pm.checkPermission(perm, pkg) == PackageManager.PERMISSION_GRANTED) {
                    granted.add(shortPerm);
                } else {
                    denied.add(shortPerm);
                }
            } catch (Throwable ignored) {
                denied.add(shortPerm + "?");
            }
        }
        sb.append("PermissionsGranted (").append(granted.size()).append("): ")
                .append(granted.isEmpty() ? "(none)" : joinStrings(granted, ", ")).append('\n');
        sb.append("PermissionsDenied (").append(denied.size()).append("): ")
                .append(denied.isEmpty() ? "(none)" : joinStrings(denied, ", ")).append('\n');
    }

    // ------------------------------------------------------------------ Section 4: Network, TLS, OEM & Vehicle

    @SuppressWarnings("deprecation")
    private static void appendNetworkAndOemSection(StringBuilder sb, Context ctx, TlsSnapshot tlsSnap) {
        // Connectivity
        try {
            ConnectivityManager cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null) {
                NetworkInfo active = cm.getActiveNetworkInfo();
                if (active != null) {
                    sb.append("ActiveNetwork: type=").append(active.getTypeName())
                            .append(" sub=").append(active.getSubtypeName())
                            .append(" state=").append(active.getState())
                            .append(" detailed=").append(active.getDetailedState())
                            .append(" connected=").append(active.isConnected())
                            .append('\n');
                } else {
                    sb.append("ActiveNetwork: none\n");
                }
                NetworkInfo[] all = cm.getAllNetworkInfo();
                if (all != null && all.length > 0) {
                    List<String> parts = new ArrayList<String>();
                    for (NetworkInfo ni : all) {
                        if (ni == null) continue;
                        parts.add(ni.getTypeName() + ":" + ni.getState());
                    }
                    sb.append("AllNetworks: ").append(joinStrings(parts, ", ")).append('\n');
                }
            }
        } catch (Throwable t) {
            sb.append("Connectivity: unavailable (").append(t.getClass().getSimpleName()).append(")\n");
        }

        // Wi-Fi link telemetry (strictly no SSID / BSSID / IP)
        try {
            WifiManager wm = (WifiManager) ctx.getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                int wifiState = wm.getWifiState();
                String apState = readWifiApState(wm);
                WifiInfo info = wm.getConnectionInfo();
                sb.append("Wifi: state=").append(wifiStateLabel(wifiState))
                        .append(" apState=").append(apState);
                if (info != null && info.getNetworkId() >= 0) {
                    sb.append(" linked=true rssi=").append(info.getRssi()).append("dBm")
                            .append(" linkSpeed=").append(info.getLinkSpeed()).append("Mbps");
                } else {
                    sb.append(" linked=false");
                }
                sb.append('\n');
            }
        } catch (Throwable t) {
            sb.append("Wifi: unavailable (").append(t.getClass().getSimpleName()).append(")\n");
        }

        // Network interfaces (interface label / up / loopback / mtu only; never IPs or MACs)
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            List<String> list = new ArrayList<String>();
            if (ifaces != null) {
                while (ifaces.hasMoreElements()) {
                    NetworkInterface nif = ifaces.nextElement();
                    if (nif == null) continue;
                    String iface = nif.getName();
                    boolean up = false;
                    boolean lo = false;
                    int mtu = -1;
                    try {
                        up = nif.isUp();
                        lo = nif.isLoopback();
                        mtu = nif.getMTU();
                    } catch (Throwable ignored) {
                    }
                    list.add(iface + "(" + (up ? "UP" : "DOWN") + (lo ? ",LO" : "") + ",mtu=" + mtu + ")");
                }
            }
            sb.append("NetInterfaces (").append(list.size()).append("): ")
                    .append(list.isEmpty() ? "(none)" : joinStrings(list, ", ")).append('\n');
        } catch (Throwable t) {
            sb.append("NetInterfaces: unavailable (").append(t.getClass().getSimpleName()).append(")\n");
        }

        // LegacyTls
        sb.append("LegacyTls: ").append(tlsSnap.summary).append('\n');

        // CarStateHub snapshot
        try {
            CarStateHub hub = CarStateHub.get(ctx);
            sb.append("CarStateHub: wifiOn=").append(hub.isWifiEnabled())
                    .append(" wifiConn=").append(hub.isWifiConnected())
                    .append(" btAvail=").append(hub.isBluetoothAvailable())
                    .append(" btOn=").append(hub.isBluetoothEnabled())
                    .append(" btConn=").append(hub.isBluetoothConnected())
                    .append(" muted=").append(hub.isMuted())
                    .append(" simAbsent=").append(hub.isSimAbsent())
                    .append(" usb=").append(hub.isUsbAttached())
                    .append(" dvr=").append(hub.isDvrRecording()).append('\n');
        } catch (Throwable t) {
            sb.append("CarStateHub: unavailable (").append(t.getClass().getSimpleName()).append(")\n");
        }

        // OEM Binder Services via android.os.ServiceManager.listServices()
        appendOemBinderServices(sb);

        // Safe System Properties (allowlist)
        appendSafeSystemProperties(sb);

        // OEM Settings.System keys
        List<String> oemVals = new ArrayList<String>();
        ContentResolver cr = ctx.getContentResolver();
        for (String key : OEM_SYSTEM_SETTINGS) {
            try {
                String v = Settings.System.getString(cr, key);
                if (v != null) {
                    String safe = CarPlayDiagnostics.redactLine(key + "=" + v);
                    if (safe != null) {
                        oemVals.add(safe);
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        sb.append("SystemSettingsOem: ")
                .append(oemVals.isEmpty() ? "(none)" : joinStrings(oemVals, ", ")).append('\n');

        // Installed Launcher Apps & OEM packages
        appendInstalledPackagesSummary(sb, ctx);
    }

    private static void appendOemBinderServices(StringBuilder sb) {
        try {
            String[] all = com.android.systemui.core.ipc.HiddenApiBridge.listServices();
            if (all == null) {
                sb.append("BinderServices: null\n");
                return;
            }
            List<String> oem = new ArrayList<String>();
            for (String svc : all) {
                if (svc == null) continue;
                String low = svc.toLowerCase(Locale.US);
                if (low.contains("coagent") || low.contains("incall") || low.startsWith("wt")
                        || low.contains("can") || low.contains("car") || low.contains("mcu")
                        || low.contains("dvr") || low.contains("ac") || low.contains("source")
                        || low.contains("statusbar") || low.contains("usb")) {
                    oem.add(svc);
                }
            }
            Collections.sort(oem);
            sb.append("BinderServices: total=").append(all.length)
                    .append(" matchedOemOrKey=").append(oem.size()).append('\n');
            if (!oem.isEmpty()) {
                appendRedactedLine(sb, "BinderServicesMatched: " + joinStrings(oem, ", "));
            }
        } catch (Throwable t) {
            sb.append("BinderServices: unavailable (").append(t.getClass().getSimpleName()).append(")\n");
        }
    }

    private static void appendSafeSystemProperties(StringBuilder sb) {
        List<String> found = new ArrayList<String>();
        try {
            for (String prop : SAFE_SYS_PROPS) {
                String val = com.android.systemui.core.ipc.HiddenApiBridge.getSystemProperty(prop, "");
                if (!TextUtils.isEmpty(val)) {
                    String safe = CarPlayDiagnostics.redactLine(prop + "=" + val);
                    if (safe != null) {
                        found.add(safe);
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        sb.append("SystemProperties (").append(found.size()).append("):\n");
        if (found.isEmpty()) {
            sb.append("  (none readable)\n");
        } else {
            for (String line : found) {
                sb.append("  ").append(line).append('\n');
            }
        }
    }

    private static void appendInstalledPackagesSummary(StringBuilder sb, Context ctx) {
        PackageManager pm = ctx.getPackageManager();
        int launcherCount = -1;
        try {
            Intent main = new Intent(Intent.ACTION_MAIN);
            main.addCategory(Intent.CATEGORY_LAUNCHER);
            List<ResolveInfo> apps = pm.queryIntentActivities(main, 0);
            launcherCount = apps != null ? apps.size() : 0;
        } catch (Throwable ignored) {
        }
        List<String> present = new ArrayList<String>();
        int missing = 0;
        for (String pkg : OEM_PACKAGES) {
            try {
                PackageInfo info = pm.getPackageInfo(pkg, 0);
                if (info != null) {
                    present.add(pkg + "@" + (info.versionName != null ? info.versionName : info.versionCode));
                }
            } catch (Throwable ignored) {
                missing++;
            }
        }
        sb.append("LauncherActivities: ").append(launcherCount)
                .append(" | OemPackagesPresent: ").append(present.size())
                .append(" / ").append(OEM_PACKAGES.length)
                .append(" (missing=").append(missing).append(")\n");
        if (!present.isEmpty()) {
            appendRedactedLine(sb, "OemPackages: " + joinStrings(present, ", "));
        }
    }

    // ------------------------------------------------------------------ Section 5: Module Status

    private static void appendModuleStatusSection(StringBuilder sb, Context ctx, MfiStatus mfiStatus) {
        // Launcher & Theme & Wallpapers
        int themeId = CarDeckTheme.getThemeId(ctx);
        String themeMode = CarDeckTheme.getThemeMode(ctx);
        int rows = CarDeckSettings.getGridRows(ctx);
        int cols = CarDeckSettings.getGridCols(ctx);
        int iconSize = CarDeckSettings.getIconSize(ctx);
        boolean labels = CarDeckSettings.getInt(ctx, CarDeckSettings.KEY_DESKTOP_LABELS, CarDeckSettings.DEFAULT_LABELS) != 0;
        List<String> hidden = CarDeckSettings.parseCsv(CarDeckSettings.getString(ctx, CarDeckSettings.KEY_DESKTOP_HIDDEN));
        List<String> order = CarDeckSettings.parseCsv(CarDeckSettings.getString(ctx, CarDeckSettings.KEY_DESKTOP_ORDER));
        List<String> rail = CarDeckSettings.parseCsv(CarDeckSettings.getString(ctx, CarDeckSettings.KEY_RAIL_APPS));
        Map<String, String> iconMap = CarDeckSettings.getIconMap(ctx);

        sb.append("Launcher: themeId=").append(themeId)
                .append(" mode=").append(themeMode)
                .append(" grid=").append(cols).append('x').append(rows)
                .append(" iconSize=").append(iconSize)
                .append(" labels=").append(labels)
                .append(" customOrder=").append(order.size())
                .append(" hiddenApps=").append(hidden.size())
                .append(" railApps=").append(rail.size())
                .append(" customIcons=").append(iconMap.size()).append('\n');

        for (int t = 0; t < CarDeckTheme.THEME_COUNT; t++) {
            String src = CarDeckSettings.normalizeBgSource(CarDeckSettings.getString(ctx, CarDeckSettings.bgSourceKey(t)));
            String localPath = CarDeckSettings.getString(ctx, CarDeckSettings.bgImageKey(t));
            String onlinePick = CarDeckSettings.getString(ctx, CarDeckSettings.bgOnlinePickKey(t));
            String resolved = CarDeckSettings.resolveBackgroundPath(src, localPath, onlinePick);
            String fileStatus = "none";
            if (!TextUtils.isEmpty(resolved)) {
                File f = new File(resolved);
                fileStatus = f.isFile() ? ("exists(" + formatBytes(f.length()) + ")") : "missing";
            }
            sb.append("Wallpaper[t").append(t).append("]: src=").append(src)
                    .append(" file=").append(fileStatus).append('\n');
        }

        // CarPlay assets & session log files inventory
        sb.append("CarPlayAssets: offlineMfiKeyPk8=")
                .append(mfiStatus.hasKey ? (mfiStatus.keyBytes + "B") : "missing")
                .append(" offlineMfiP7b=")
                .append(mfiStatus.hasP7b ? (mfiStatus.p7bBytes + "B") : "missing")
                .append('\n');
        File logsDir = new File(ctx.getFilesDir(), "logs");
        File[] logFiles = logsDir.isDirectory() ? logsDir.listFiles() : null;
        if (logFiles != null && logFiles.length > 0) {
            Arrays.sort(logFiles);
            List<String> inv = new ArrayList<String>();
            for (File f : logFiles) {
                if (f != null && f.isFile()) {
                    inv.add(f.getName() + "(" + formatBytes(f.length()) + ")");
                }
            }
            sb.append("CarPlayLogFiles (").append(inv.size()).append("): ")
                    .append(joinStrings(inv, ", ")).append('\n');
        } else {
            sb.append("CarPlayLogFiles: (none)\n");
        }

        // SystemUI module status
        sb.append("ModuleSystemUI: compiled=").append(BuildConfig.HAS_SYSTEMUI);
        if (BuildConfig.HAS_SYSTEMUI) {
            sb.append(" navRail=").append(CarDeckSettings.getInt(ctx, CarDeckSettings.KEY_NAV_RAIL, 1))
                    .append(" gestureNav=").append(CarDeckSettings.getInt(ctx, CarDeckSettings.KEY_GESTURE_NAV, 1));
        }
        sb.append('\n');

        // TV module status (reads SharedPreferences directly; no compile dependency on tv/)
        sb.append("ModuleTv: compiled=").append(BuildConfig.HAS_TV);
        if (BuildConfig.HAS_TV) {
            try {
                SharedPreferences tvPrefs = ctx.getSharedPreferences("cardeck_tv_prefs", Context.MODE_PRIVATE);
                String srcId = tvPrefs.getString("selected_source_id", "recommended");
                boolean hasCustomUrl = !TextUtils.isEmpty(tvPrefs.getString("custom_m3u_url", ""));
                int favCount = countJsonArrayString(tvPrefs.getString("favorite_channels_json", ""));
                int cachedCount = countTvDiskCachedChannels(ctx, srcId);
                if (cachedCount < 0) {
                    cachedCount = countJsonArrayString(tvPrefs.getString("cache_v1_" + srcId, ""));
                }
                sb.append(" sourceId=").append(srcId)
                        .append(" hasCustomM3u=").append(hasCustomUrl)
                        .append(" favorites=").append(Math.max(0, favCount))
                        .append(" cachedChannels=").append(Math.max(0, cachedCount));
            } catch (Throwable t) {
                sb.append(" error=").append(t.getClass().getSimpleName());
            }
        }
        sb.append('\n');
    }

    // ------------------------------------------------------------------ Section 7: Settings (cardeck_*)

    private static int countTvDiskCachedChannels(Context ctx, String sourceId) {
        try {
            File cacheDir = ctx.getCacheDir();
            if (cacheDir == null) return -1;
            File f = new File(cacheDir, "tv_channels.json");
            if (!f.isFile() || f.length() <= 0L || f.length() > 2 * 1024 * 1024) return -1;
            FileInputStream in = null;
            String raw;
            try {
                in = new FileInputStream(f);
                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                byte[] buf = new byte[4096];
                int n;
                int total = 0;
                while ((n = in.read(buf)) > 0 && total < 2 * 1024 * 1024) {
                    baos.write(buf, 0, n);
                    total += n;
                }
                raw = new String(baos.toByteArray(), "UTF-8");
            } finally {
                if (in != null) {
                    try {
                        in.close();
                    } catch (Throwable ignored) {
                    }
                }
            }
            if (TextUtils.isEmpty(raw)) return -1;
            JSONObject root = new JSONObject(raw);
            JSONObject sources = root.optJSONObject("sources");
            if (sources == null) return -1;
            JSONObject entry = sources.optJSONObject(sourceId);
            if (entry == null) return -1;
            JSONArray channels = entry.optJSONArray("channels");
            return channels != null ? channels.length() : -1;
        } catch (Throwable ignored) {
            return -1;
        }
    }

    private static void appendCarDeckSettingsSection(StringBuilder sb, Context ctx) {
        Set<String> keys = new LinkedHashSet<String>();
        Collections.addAll(keys, knownCarDeckKeys());
        // Dynamically discover any extra cardeck_* keys present in Settings.System
        Cursor cursor = null;
        try {
            cursor = ctx.getContentResolver().query(
                    Settings.System.CONTENT_URI,
                    new String[]{"name"},
                    "name LIKE ?",
                    new String[]{"cardeck_%"},
                    "name ASC");
            if (cursor != null) {
                while (cursor.moveToNext()) {
                    String k = cursor.getString(0);
                    if (!TextUtils.isEmpty(k)) {
                        keys.add(k);
                    }
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (cursor != null) {
                try {
                    cursor.close();
                } catch (Throwable ignored) {
                }
            }
        }

        for (String key : keys) {
            String val = CarDeckSettings.getString(ctx, key);
            String line = key + "=" + (val == null ? "<unset>" : val);
            String safe = CarPlayDiagnostics.redactLine(line);
            if (safe != null) {
                sb.append(safe).append('\n');
            } else {
                sb.append(key).append("=[redacted]\n");
            }
        }
    }

    static String[] knownCarDeckKeys() {
        return new String[]{
                CarDeckTheme.KEY_THEME_ID, CarDeckTheme.KEY_THEME_MODE,
                CarDeckSettings.KEY_DESKTOP_LABELS, CarDeckSettings.KEY_ICON_SIZE,
                CarDeckSettings.KEY_GRID_ROWS, CarDeckSettings.KEY_GRID_COLS,
                "cardeck_bg_source_t0", "cardeck_bg_image_t0", "cardeck_bg_online_mode_t0", "cardeck_bg_online_pick_t0",
                "cardeck_bg_source_t1", "cardeck_bg_image_t1", "cardeck_bg_online_mode_t1", "cardeck_bg_online_pick_t1",
                "cardeck_bg_source_t2", "cardeck_bg_image_t2", "cardeck_bg_online_mode_t2", "cardeck_bg_online_pick_t2",
                CarDeckSettings.KEY_ONLINE_BASE, CarDeckSettings.KEY_UPDATE_BASE,
                CarDeckSettings.KEY_CERT_UPDATE_URL, CarDeckSettings.KEY_CERT_INSTALLED_VERSION,
                CarDeckSettings.KEY_CERT_LAST_UPDATE_TIME, CarDeckSettings.KEY_CERT_LAST_UPDATE_RESULT,
                CarDeckSettings.KEY_ICON_MAP, CarDeckSettings.KEY_DESKTOP_ORDER,
                CarDeckSettings.KEY_DESKTOP_HIDDEN, CarDeckSettings.KEY_RAIL_APPS,
                CarDeckSettings.KEY_NAV_RAIL, CarDeckSettings.KEY_GESTURE_NAV,
                CarDeckSettings.KEY_CARPLAY_AUTOCONNECT, CarDeckSettings.KEY_CARPLAY_USB_AUTO,
                CarDeckSettings.KEY_CARPLAY_DISPLAY_SIZE, CarDeckSettings.KEY_CARPLAY_DISPLAY_SCALE,
                CarDeckSettings.KEY_CARPLAY_FPS, CarDeckSettings.KEY_CARPLAY_DOCK,
                CarDeckSettings.KEY_CARPLAY_MEDIA_CHANNEL, CarDeckSettings.KEY_CARPLAY_NAV_CHANNEL,
                CarDeckSettings.KEY_CARPLAY_CALL_CHANNEL, CarDeckSettings.KEY_CARPLAY_CALL_ECHO,
                CarDeckSettings.KEY_CARPLAY_SMOOTH_VIDEO,
                CarDeckSettings.KEY_DIAG_ON,
                "cardeck_phone_usb_sim", "cardeck_phone_sim", "cardeck_phone_wifi_sim", "cardeck_phone_mode",
                "cardeck_phone_hotspot_on", "cardeck_phone_wifi_enabled",
                "cardeck_status_sim_bt", "cardeck_status_sim_wifi", "cardeck_status_sim_signal", "cardeck_status_sim_cartype"
        };
    }

    // ------------------------------------------------------------------ File & Logcat readers

    /** Log roots aggregated into the report: /sdcard/CarDeck and the app-private logs dir. */
    static List<File> logBundleRoots(Context appCtx) {
        List<File> roots = new ArrayList<File>();
        roots.add(new File(Environment.getExternalStorageDirectory(), "CarDeck"));
        roots.add(new File(appCtx.getFilesDir(), "logs"));
        return roots;
    }

    /** Regular files inside [root]; one nested level so crash subdirs are picked up too. */
    static List<File> collectLogFiles(File root, boolean recurseOneLevel) {
        List<File> out = new ArrayList<File>();
        if (root == null || !root.isDirectory()) return out;
        collectLogFilesInto(root, recurseOneLevel, out);
        Collections.sort(out, new Comparator<File>() {
            @Override
            public int compare(File a, File b) {
                int ra = logRank(a);
                int rb = logRank(b);
                if (ra != rb) return ra - rb;
                return a.getName().compareToIgnoreCase(b.getName());
            }
        });
        return out;
    }

    private static int logRank(File f) {
        String n = f.getName();
        if ("boot.log".equals(n)) return 0;
        if ("diag.log".equals(n)) return 1;
        return 2;
    }

    private static void collectLogFilesInto(File dir, boolean recurse, List<File> out) {
        File[] children = dir.listFiles();
        if (children == null) return;
        for (File child : children) {
            if (child.isFile()) {
                out.add(child);
            } else if (recurse && child.isDirectory()) {
                collectLogFilesInto(child, false, out);
            }
        }
    }

    /**
     * Lists every log file under the known roots, then appends a redacted tail of each.
     * boot.log / diag.log are listed but not re-tailed (sections 8/9 already carry them).
     */
    static void appendLogBundleSection(StringBuilder sb, Context appCtx) {
        List<File> roots = logBundleRoots(appCtx);
        List<File> tailQueue = new ArrayList<File>();
        String bootPath = new File(new File(Environment.getExternalStorageDirectory(), "CarDeck"), "boot.log").getAbsolutePath();
        String diagPath = new File(new File(Environment.getExternalStorageDirectory(), "CarDeck"), "diag.log").getAbsolutePath();
        for (File root : roots) {
            List<File> files = collectLogFiles(root, true);
            sb.append("DIR ").append(root.getAbsolutePath());
            if (files.isEmpty()) {
                sb.append("  (missing or empty)\n");
                continue;
            }
            long total = 0;
            for (File f : files) total += f.length();
            sb.append("  files=").append(files.size())
                    .append(" total=").append(formatBytes(total)).append('\n');
            for (File f : files) {
                String path = f.getAbsolutePath();
                sb.append("  ").append(f.getName())
                        .append(' ').append(formatBytes(f.length()))
                        .append(" mtime=").append(formatIsoTime(f.lastModified()));
                if (path.equals(bootPath) || path.equals(diagPath)) {
                    sb.append("  (tail above)");
                } else {
                    tailQueue.add(f);
                }
                sb.append('\n');
            }
        }
        if (tailQueue.isEmpty()) {
            sb.append("(no extra log files to tail)\n");
            return;
        }
        int budgetEnd = sb.length() + LOG_BUNDLE_CHAR_BUDGET;
        int emitted = 0;
        for (File f : tailQueue) {
            if (emitted >= LOG_BUNDLE_MAX_TAIL_FILES) {
                sb.append("(tails truncated at ").append(LOG_BUNDLE_MAX_TAIL_FILES).append(" files)\n");
                return;
            }
            if (sb.length() > budgetEnd) {
                sb.append("(char budget reached; ")
                        .append(tailQueue.size() - emitted)
                        .append(" file tails skipped)\n");
                return;
            }
            sb.append("\n--- tail: ").append(f.getAbsolutePath())
                    .append(" (last ").append(LOG_BUNDLE_TAIL_LINES).append(" lines) ---\n");
            sb.append(readRedactedFileTail(f, LOG_BUNDLE_TAIL_LINES, f.getName()));
            emitted++;
        }
    }

    static String readRedactedFileTail(File file, int maxLines, String label) {
        if (file == null || !file.isFile()) {
            return "(" + label + " not found)\n";
        }
        if (maxLines <= 0) {
            return "(" + label + " empty)\n";
        }
        RandomAccessFile raf = null;
        try {
            raf = new RandomAccessFile(file, "r");
            long length = raf.length();
            int toRead = (int) Math.min(length, LOG_TAIL_MAX_BYTES);
            byte[] data = new byte[toRead];
            if (toRead > 0) {
                if (length > toRead) raf.seek(length - toRead);
                raf.readFully(data);
            }
            int offset = 0;
            if (length > toRead) {
                int newline = 0;
                while (newline < data.length && data[newline] != '\n') newline++;
                if (newline < data.length) {
                    offset = newline + 1;
                }
            }
            ArrayDeque<String> tail = new ArrayDeque<String>(maxLines + 1);
            int dropped = 0;
            int lineStart = offset;
            for (int i = offset; i <= data.length; i++) {
                boolean atEnd = i == data.length;
                if (!atEnd && data[i] != '\n') continue;
                if (atEnd && lineStart >= data.length) break;
                int lineEnd = i;
                if (lineEnd > lineStart && data[lineEnd - 1] == '\r') lineEnd--;
                int len = lineEnd - lineStart;
                if (len > LOG_TAIL_MAX_LINE_CHARS) len = LOG_TAIL_MAX_LINE_CHARS;
                if (len < 0) len = 0;
                String line = len == 0 ? "" : new String(data, lineStart, len, "UTF-8");
                lineStart = i + 1;
                String safe = CarPlayDiagnostics.redactLine(line);
                if (safe == null) {
                    dropped++;
                    continue;
                }
                if (tail.size() >= maxLines) {
                    tail.removeFirst();
                }
                tail.addLast(safe);
            }
            if (tail.isEmpty()) {
                return "(" + label + " empty" + (dropped > 0 ? ", redacted=" + dropped : "") + ")\n";
            }
            StringBuilder sb = new StringBuilder();
            for (String l : tail) {
                sb.append(l).append('\n');
            }
            if (dropped > 0) {
                sb.append("(redacted lines skipped: ").append(dropped).append(")\n");
            }
            return sb.toString();
        } catch (Throwable t) {
            return "(" + label + " unreadable: " + t.getClass().getSimpleName() + ")\n";
        } finally {
            closeQuietly(raf);
        }
    }

    private static String readRedactedLogcat(String[] primaryCmd, String[] fallbackCmd, int maxLines, String label) {
        String out = execRedactedTail(primaryCmd, maxLines);
        if (out == null && fallbackCmd != null) {
            out = execRedactedTail(fallbackCmd, maxLines);
        }
        if (out == null) {
            return "(" + label + " unavailable)\n";
        }
        if (out.isEmpty()) {
            return "(" + label + " empty)\n";
        }
        return out;
    }

    static String readLogcatCrashBuffer() {
        if (Build.VERSION.SDK_INT < 21) {
            return "(crash buffer unsupported on API " + Build.VERSION.SDK_INT + ")\n";
        }
        java.lang.Process proc = null;
        BufferedReader br = null;
        try {
            proc = new ProcessBuilder("logcat", "-b", "crash", "-d")
                    .redirectErrorStream(true)
                    .start();
            br = new BufferedReader(new InputStreamReader(proc.getInputStream(), "UTF-8"));
            StringBuilder raw = new StringBuilder();
            long deadline = SystemClock.elapsedRealtime() + LOGCAT_CRASH_TIMEOUT_MS;
            String line;
            int lineCount = 0;
            boolean truncated = false;
            while ((line = br.readLine()) != null) {
                lineCount++;
                String safe = CarPlayDiagnostics.redactLine(line);
                if (safe != null) {
                    if (raw.length() + safe.length() + 1 > LOGCAT_CRASH_MAX_BYTES) {
                        int remaining = LOGCAT_CRASH_MAX_BYTES - raw.length();
                        if (remaining > 0) {
                            raw.append(safe, 0, Math.min(remaining, safe.length()));
                        }
                        raw.append("\n(logcat crash buffer truncated at 60KB)\n");
                        truncated = true;
                        break;
                    }
                    raw.append(safe).append('\n');
                }
                if ((lineCount & 31) == 0 && SystemClock.elapsedRealtime() > deadline) {
                    raw.append("(logcat crash buffer timed out at 5s)\n");
                    truncated = true;
                    break;
                }
            }
            if (!truncated) {
                try {
                    int exit = waitForExitBounded(proc, Math.max(50L, deadline - SystemClock.elapsedRealtime()));
                    if (exit != 0 && raw.length() == 0) {
                        return "unavailable\n";
                    }
                } catch (Throwable ignored) {
                }
            }
            if (raw.length() == 0) {
                return "(empty)\n";
            }
            return raw.toString();
        } catch (Throwable ignored) {
            return "unavailable\n";
        } finally {
            closeQuietly(br);
            if (proc != null) {
                closeQuietly(proc.getInputStream());
                closeQuietly(proc.getOutputStream());
                closeQuietly(proc.getErrorStream());
                try {
                    proc.destroy();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static int waitForExitBounded(java.lang.Process proc, long timeoutMs) {
        long end = SystemClock.elapsedRealtime() + Math.max(0L, timeoutMs);
        while (true) {
            try {
                return proc.exitValue();
            } catch (IllegalThreadStateException stillRunning) {
                if (SystemClock.elapsedRealtime() >= end) {
                    return -1;
                }
                try {
                    Thread.sleep(25L);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return -1;
                }
            }
        }
    }

    static String buildCarDeckCrashFilesSection(Context ctx) {
        StringBuilder out = new StringBuilder();
        appendNamedCrashFile(out, "systemui-crash.log",
                resolveCrashFile(ctx, com.android.systemui.ProcessCrashLog.FILE_SYSTEMUI));
        appendNamedCrashFile(out, "launcher-crash.log",
                resolveCrashFile(ctx, com.android.systemui.ProcessCrashLog.FILE_LAUNCHER));
        File carplayInternal = null;
        try {
            File filesDir = ctx.getFilesDir();
            if (filesDir != null) {
                carplayInternal = new File(new File(filesDir, "logs"), "last-crash.txt");
            }
        } catch (Throwable ignored) {
        }
        appendNamedCrashFile(out, "carplay/last-crash.txt", carplayInternal);
        File carplayExt = resolveCrashFile(ctx, "carplay-crash.log");
        if (carplayExt != null && carplayExt.isFile()) {
            appendNamedCrashFile(out, "carplay-crash.log", carplayExt);
        }
        return out.toString();
    }

    private static File resolveCrashFile(Context ctx, String fileName) {
        File ext = com.android.systemui.ProcessCrashLog.resolveFile(ctx, fileName);
        if (ext != null && ext.isFile()) {
            return ext;
        }
        try {
            File internal = ctx != null ? ctx.getFilesDir() : null;
            if (internal != null) {
                File f = new File(internal, fileName);
                if (f.isFile()) {
                    return f;
                }
            }
        } catch (Throwable ignored) {
        }
        return ext;
    }

    private static boolean hasNonEmptyProcessCrashFile(Context ctx) {
        File sys = resolveCrashFile(ctx, com.android.systemui.ProcessCrashLog.FILE_SYSTEMUI);
        if (sys != null && sys.isFile() && sys.length() > 0L) {
            return true;
        }
        File lch = resolveCrashFile(ctx, com.android.systemui.ProcessCrashLog.FILE_LAUNCHER);
        return lch != null && lch.isFile() && lch.length() > 0L;
    }

    private static void appendNamedCrashFile(StringBuilder out, String label, File file) {
        out.append("[").append(label).append("] ");
        if (file == null || !file.isFile()) {
            out.append("(not found)\n");
            return;
        }
        out.append(describeFileMeta(file)).append('\n');
        out.append(readRedactedFileTail(file, 200, label));
    }

    private static String execRedactedTail(String[] cmd, int maxLines) {
        java.lang.Process proc = null;
        BufferedReader br = null;
        try {
            proc = new ProcessBuilder(cmd)
                    .redirectErrorStream(true)
                    .start();
            br = new BufferedReader(new InputStreamReader(proc.getInputStream(), "UTF-8"));
            ArrayDeque<String> tail = new ArrayDeque<String>(maxLines + 1);
            String line;
            long deadline = SystemClock.elapsedRealtime() + EXEC_READ_BUDGET_MS;
            int totalRead = 0;
            while ((line = br.readLine()) != null) {
                totalRead++;
                String safe = CarPlayDiagnostics.redactLine(line);
                if (safe != null) {
                    if (tail.size() >= maxLines) {
                        tail.removeFirst();
                    }
                    tail.addLast(safe);
                }
                if ((totalRead & 63) == 0 && SystemClock.elapsedRealtime() > deadline) {
                    tail.addLast("(logcat read truncated at time budget)");
                    break;
                }
            }
            StringBuilder sb = new StringBuilder();
            for (String l : tail) {
                sb.append(l).append('\n');
            }
            return sb.toString();
        } catch (Throwable ignored) {
            return null;
        } finally {
            closeQuietly(br);
            if (proc != null) {
                closeQuietly(proc.getInputStream());
                closeQuietly(proc.getOutputStream());
                closeQuietly(proc.getErrorStream());
                try {
                    proc.destroy();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    // ------------------------------------------------------------------ Collectors & Helpers

    private static PackageInfo loadPackageInfo(Context ctx) {
        try {
            return ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static List<ActivityManager.RunningAppProcessInfo> loadOwnProcesses(Context ctx) {
        List<ActivityManager.RunningAppProcessInfo> out = new ArrayList<ActivityManager.RunningAppProcessInfo>();
        try {
            ActivityManager am = (ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
            List<ActivityManager.RunningAppProcessInfo> all = am != null ? am.getRunningAppProcesses() : null;
            String pkg = ctx.getPackageName();
            if (all != null) {
                for (ActivityManager.RunningAppProcessInfo p : all) {
                    if (p != null && p.processName != null
                            && (p.processName.equals(pkg) || p.processName.startsWith(pkg + ":"))) {
                        out.add(p);
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    @SuppressWarnings("deprecation")
    private static List<ActivityManager.RunningServiceInfo> loadOwnServices(Context ctx) {
        try {
            ActivityManager am = (ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
            if (am == null) {
                return null;
            }
            List<ActivityManager.RunningServiceInfo> all = am.getRunningServices(100);
            if (all == null) {
                return null;
            }
            List<ActivityManager.RunningServiceInfo> out = new ArrayList<ActivityManager.RunningServiceInfo>();
            String pkg = ctx.getPackageName();
            for (ActivityManager.RunningServiceInfo s : all) {
                if (s != null && s.service != null && pkg.equals(s.service.getPackageName())) {
                    out.add(s);
                }
            }
            return out;
        } catch (Throwable ignored) {
            return null;
        }
    }

    static ActivityManager.RunningServiceInfo findServiceContaining(
            List<ActivityManager.RunningServiceInfo> services, String simpleClass) {
        if (services == null || simpleClass == null) {
            return null;
        }
        for (ActivityManager.RunningServiceInfo s : services) {
            if (s != null && s.service != null && s.service.getClassName().contains(simpleClass)) {
                return s;
            }
        }
        return null;
    }

    /**
     * Resolves truthful SystemUIService running state based on real {@code pid != 0}:
     * returns {@code "unknown"} if ActivityManager could not be queried, {@code "true"} only when
     * SystemUIService exists with {@code pid > 0}, and {@code "false"} otherwise (including when
     * {@code pid == 0} with {@code crashes > 0, restarting=false}).
     */
    static String resolveSystemUiRunningState(
            List<ActivityManager.RunningServiceInfo> services, boolean servicesQueried) {
        if (!servicesQueried || services == null) {
            return "unknown";
        }
        ActivityManager.RunningServiceInfo svc = findServiceContaining(services, "SystemUIService");
        if (svc == null) {
            return "false";
        }
        return svc.pid != 0 ? "true" : "false";
    }

    private static final class HomeSnapshot {
        final String defaultHomePkg;
        final String defaultHomeComponent;
        final List<String> candidates;

        HomeSnapshot(String pkg, String comp, List<String> candidates) {
            this.defaultHomePkg = pkg;
            this.defaultHomeComponent = comp;
            this.candidates = candidates;
        }
    }

    private static HomeSnapshot loadHomeSnapshot(Context ctx) {
        String defPkg = "unknown";
        String defComp = "unresolved";
        List<String> candidates = new ArrayList<String>();
        try {
            PackageManager pm = ctx.getPackageManager();
            Intent home = new Intent(Intent.ACTION_MAIN);
            home.addCategory(Intent.CATEGORY_HOME);
            ResolveInfo def = pm.resolveActivity(home, PackageManager.MATCH_DEFAULT_ONLY);
            if (def != null && def.activityInfo != null) {
                defPkg = def.activityInfo.packageName;
                defComp = def.activityInfo.packageName + "/" + def.activityInfo.name;
            }
            List<ResolveInfo> all = pm.queryIntentActivities(home, 0);
            if (all != null) {
                for (ResolveInfo ri : all) {
                    if (ri != null && ri.activityInfo != null) {
                        candidates.add(ri.activityInfo.packageName + "/" + ri.activityInfo.name);
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return new HomeSnapshot(defPkg, defComp, candidates);
    }

    private static boolean safeCanWrite(Context ctx) {
        try {
            return CarDeckSettings.canWrite(ctx);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean probeConfigProvider(Context ctx) {
        try {
            android.os.Bundle res = ctx.getContentResolver().call(
                    CarDeckSettings.configAuthorityUri(ctx),
                    "get",
                    CarDeckSettings.KEY_DIAG_ON,
                    null);
            return res != null;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean isNotificationListenerEnabled(Context ctx) {
        try {
            String flat = Settings.Secure.getString(
                    ctx.getContentResolver(), "enabled_notification_listeners");
            return !TextUtils.isEmpty(flat) && flat.contains(ctx.getPackageName());
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static final class StorageStats {
        final long totalBytes;
        final long availBytes;

        StorageStats(long totalBytes, long availBytes) {
            this.totalBytes = totalBytes;
            this.availBytes = availBytes;
        }

        int usedPercent() {
            if (totalBytes <= 0L) return 0;
            long used = Math.max(0L, totalBytes - availBytes);
            return (int) Math.min(100L, (used * 100L) / totalBytes);
        }
    }

    @SuppressWarnings("deprecation")
    private static StorageStats readStatFs(String path) {
        try {
            File f = new File(path);
            if (!f.exists()) return null;
            StatFs stat = new StatFs(path);
            long blockSize = stat.getBlockSizeLong();
            long total = stat.getBlockCountLong() * blockSize;
            long avail = stat.getAvailableBlocksLong() * blockSize;
            return new StorageStats(total, avail);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void appendStorageLine(StringBuilder sb, String mount, StorageStats stats) {
        sb.append("Storage[").append(mount).append("]: ");
        if (stats == null) {
            sb.append("unavailable\n");
        } else {
            sb.append("avail=").append(formatBytes(stats.availBytes))
                    .append(" / total=").append(formatBytes(stats.totalBytes))
                    .append(" (").append(stats.usedPercent()).append("% used)\n");
        }
    }

    private static ActivityManager.MemoryInfo loadAmMemoryInfo(Context ctx) {
        try {
            ActivityManager am = (ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
            if (am == null) return null;
            ActivityManager.MemoryInfo info = new ActivityManager.MemoryInfo();
            am.getMemoryInfo(info);
            return info;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static final class MfiStatus {
        final boolean hasKey;
        final long keyBytes;
        final boolean hasP7b;
        final long p7bBytes;

        MfiStatus(boolean hasKey, long keyBytes, boolean hasP7b, long p7bBytes) {
            this.hasKey = hasKey;
            this.keyBytes = keyBytes;
            this.hasP7b = hasP7b;
            this.p7bBytes = p7bBytes;
        }
    }

    private static MfiStatus checkMfiAssets(Context ctx) {
        long keyLen = assetLength(ctx, "offline-mfi/identity.pk8");
        long p7bLen = assetLength(ctx, "offline-mfi/certificate.p7b");
        return new MfiStatus(keyLen > 0, Math.max(0L, keyLen), p7bLen > 0, Math.max(0L, p7bLen));
    }

    private static long assetLength(Context ctx, String path) {
        InputStream is = null;
        try {
            AssetManager am = ctx.getAssets();
            if (am == null) return -1L;
            is = am.open(path);
            byte[] buf = new byte[1024];
            long total = 0L;
            int r;
            while ((r = is.read(buf)) > 0) {
                total += r;
            }
            return total;
        } catch (Throwable ignored) {
            return -1L;
        } finally {
            closeQuietly(is);
        }
    }

    private static List<String> listNativeLibraries(PackageInfo pi) {
        List<String> libs = new ArrayList<String>();
        if (pi == null || pi.applicationInfo == null || TextUtils.isEmpty(pi.applicationInfo.nativeLibraryDir)) {
            return libs;
        }
        try {
            File dir = new File(pi.applicationInfo.nativeLibraryDir);
            File[] files = dir.isDirectory() ? dir.listFiles() : null;
            if (files != null) {
                Arrays.sort(files);
                for (File f : files) {
                    if (f != null && f.isFile()) {
                        libs.add(f.getName() + "(" + formatBytes(f.length()) + ")");
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return libs;
    }

    private static final class TlsSnapshot {
        final boolean ok;
        final String summary;

        TlsSnapshot(boolean ok, String summary) {
            this.ok = ok;
            this.summary = summary;
        }
    }

    private static TlsSnapshot probeTls(Context ctx) {
        try {
            LegacyTls tls = LegacyTls.get(ctx);
            return new TlsSnapshot(true, "provider=" + tls.provider + " bundledCaRoots=" + tls.bundledRoots);
        } catch (Throwable t) {
            return new TlsSnapshot(false, "error=" + t.getClass().getSimpleName());
        }
    }

    private static String safeBuildCarPlaySection(Context ctx) {
        try {
            return CarPlayDiagnostics.buildCarPlayReportSection(ctx);
        } catch (Throwable t) {
            return "(CarPlayDiagnostics failed: " + t.getClass().getSimpleName() + ")\n";
        }
    }

    private static String readCurrentProcessName() {
        String cmdline = readSingleLine("/proc/self/cmdline", "");
        if (!TextUtils.isEmpty(cmdline)) {
            int nul = cmdline.indexOf('\0');
            return nul > 0 ? cmdline.substring(0, nul) : cmdline.trim();
        }
        return "unknown";
    }

    @SuppressWarnings("deprecation")
    private static String readSupportedAbis() {
        try {
            String[] abis = (String[]) Build.class.getField("SUPPORTED_ABIS").get(null);
            if (abis != null && abis.length > 0) {
                return TextUtils.join(",", abis);
            }
        } catch (Throwable ignored) {
            // API 19 has CPU_ABI / CPU_ABI2 only. A direct SUPPORTED_ABIS read fails verification.
        }
        if (!TextUtils.isEmpty(Build.CPU_ABI2)) {
            return Build.CPU_ABI + "," + Build.CPU_ABI2;
        }
        return Build.CPU_ABI != null ? Build.CPU_ABI : "unknown";
    }

    private static String readCpuDetail() {
        String model = null;
        String hardware = null;
        BufferedReader br = null;
        try {
            br = new BufferedReader(new InputStreamReader(new FileInputStream("/proc/cpuinfo"), "UTF-8"));
            String line;
            while ((line = br.readLine()) != null) {
                int colon = line.indexOf(':');
                if (colon <= 0) continue;
                String k = line.substring(0, colon).trim();
                String v = line.substring(colon + 1).trim();
                if (v.isEmpty()) continue;
                if ("Hardware".equalsIgnoreCase(k) && hardware == null) {
                    hardware = v;
                } else if (("model name".equalsIgnoreCase(k) || "Processor".equalsIgnoreCase(k)) && model == null) {
                    model = v;
                }
            }
        } catch (Throwable ignored) {
        } finally {
            closeQuietly(br);
        }
        String desc = hardware != null ? hardware : (model != null ? model : Build.HARDWARE);
        if (hardware != null && model != null && !hardware.equals(model)) {
            desc = hardware + " / " + model;
        }
        return (TextUtils.isEmpty(desc) ? "unknown" : desc)
                + " (" + Runtime.getRuntime().availableProcessors() + " cores)";
    }

    private static Map<String, Long> readProcMemInfoKb() {
        Map<String, Long> map = new LinkedHashMap<String, Long>();
        BufferedReader br = null;
        try {
            br = new BufferedReader(new InputStreamReader(new FileInputStream("/proc/meminfo"), "UTF-8"));
            String line;
            while ((line = br.readLine()) != null) {
                int colon = line.indexOf(':');
                if (colon <= 0) continue;
                String k = line.substring(0, colon).trim();
                String digits = line.substring(colon + 1).replaceAll("[^0-9]", "");
                if (!digits.isEmpty()) {
                    try {
                        map.put(k, Long.parseLong(digits));
                    } catch (NumberFormatException ignored) {
                    }
                }
            }
        } catch (Throwable ignored) {
        } finally {
            closeQuietly(br);
        }
        return map;
    }

    private static String readCarType(Context ctx) {
        String sim = CarDeckSettings.getString(ctx, "cardeck_status_sim_cartype");
        if (!TextUtils.isEmpty(sim)) {
            return sim.trim() + " (sim)";
        }
        // Factory sources only: persist.sys.cartype, else the 16-byte MCU offline config.
        String value = com.android.systemui.car.CarTypeProvider.get();
        if (!TextUtils.isEmpty(value)) {
            return value + " (src=" + com.android.systemui.car.CarTypeProvider.source() + ")";
        }
        return "unknown (no " + com.android.systemui.car.CarTypeProvider.PROP_CARTYPE
                + ", offline config unreadable)";
    }

    private static String readWifiApState(WifiManager wm) {
        try {
            Method m = wm.getClass().getMethod("getWifiApState");
            Object res = m.invoke(wm);
            if (res instanceof Integer) {
                int st = (Integer) res;
                switch (st) {
                    case 10: return "DISABLING";
                    case 11: return "DISABLED";
                    case 12: return "ENABLING";
                    case 13: return "ENABLED";
                    case 14: return "FAILED";
                    default: return String.valueOf(st);
                }
            }
        } catch (Throwable ignored) {
        }
        return "unknown";
    }

    private static String wifiStateLabel(int state) {
        switch (state) {
            case WifiManager.WIFI_STATE_DISABLING: return "DISABLING";
            case WifiManager.WIFI_STATE_DISABLED: return "DISABLED";
            case WifiManager.WIFI_STATE_ENABLING: return "ENABLING";
            case WifiManager.WIFI_STATE_ENABLED: return "ENABLED";
            default: return "UNKNOWN(" + state + ")";
        }
    }

    private static String audioModeLabel(int mode) {
        switch (mode) {
            case AudioManager.MODE_NORMAL: return "NORMAL";
            case AudioManager.MODE_RINGTONE: return "RINGTONE";
            case AudioManager.MODE_IN_CALL: return "IN_CALL";
            case AudioManager.MODE_IN_COMMUNICATION: return "IN_COMM";
            default: return String.valueOf(mode);
        }
    }

    private static String ringerModeLabel(int mode) {
        switch (mode) {
            case AudioManager.RINGER_MODE_SILENT: return "SILENT";
            case AudioManager.RINGER_MODE_VIBRATE: return "VIBRATE";
            case AudioManager.RINGER_MODE_NORMAL: return "NORMAL";
            default: return String.valueOf(mode);
        }
    }

    private static String volPair(AudioManager am, int stream) {
        try {
            return am.getStreamVolume(stream) + "/" + am.getStreamMaxVolume(stream);
        } catch (Throwable ignored) {
            return "?/?";
        }
    }

    private static String rotationLabel(int rot) {
        switch (rot) {
            case Surface.ROTATION_0: return "0";
            case Surface.ROTATION_90: return "90";
            case Surface.ROTATION_180: return "180";
            case Surface.ROTATION_270: return "270";
            default: return String.valueOf(rot);
        }
    }

    private static int countJsonArrayString(String raw) {
        if (TextUtils.isEmpty(raw)) return 0;
        try {
            return new JSONArray(raw).length();
        } catch (Throwable ignored) {
            return -1;
        }
    }

    private static long dirSizeBounded(File dir, int maxFiles) {
        if (dir == null || !dir.isDirectory()) return 0L;
        long total = 0L;
        int visited = 0;
        ArrayDeque<File> stack = new ArrayDeque<File>();
        stack.push(dir);
        while (!stack.isEmpty() && visited < maxFiles) {
            File cur = stack.pop();
            File[] children = cur.listFiles();
            if (children == null) continue;
            for (File c : children) {
                if (visited >= maxFiles) break;
                visited++;
                if (c.isFile()) {
                    total += c.length();
                } else if (c.isDirectory()) {
                    stack.push(c);
                }
            }
        }
        return total;
    }

    private static String describeFileMeta(File f) {
        if (f == null || !f.isFile()) return "missing";
        return formatBytes(f.length()) + ", mtime=" + formatIsoTime(f.lastModified());
    }

    private static String describeFileSize(String path) {
        if (TextUtils.isEmpty(path)) return "unknown";
        File f = new File(path);
        return f.isFile() ? formatBytes(f.length()) : "missing";
    }

    private static String readSingleLine(String path, String fallback) {
        return com.android.systemui.core.storage.CarDeckIo.readFirstLine(path, fallback);
    }

    private static void appendRedactedLine(StringBuilder sb, String line) {
        String safe = CarPlayDiagnostics.redactLine(line);
        if (safe != null) {
            sb.append(safe).append('\n');
        }
    }

    private static String safePath(String p) {
        return TextUtils.isEmpty(p) ? "<none>" : p;
    }

    private static String joinStrings(List<String> items, String sep) {
        return com.android.systemui.core.util.CarDeckUtils.join(items, sep);
    }

    static String formatIsoTime(long millis) {
        return com.android.systemui.core.util.CarDeckUtils.formatDateTime(millis);
    }

    static String formatDurationMs(long ms) {
        return com.android.systemui.core.util.CarDeckUtils.formatDurationMs(ms);
    }

    static String formatBytes(long bytes) {
        return com.android.systemui.core.util.CarDeckUtils.formatBytes(bytes);
    }

    private static void closeQuietly(java.io.Closeable c) {
        com.android.systemui.core.storage.CarDeckIo.closeQuietly(c);
    }
}
