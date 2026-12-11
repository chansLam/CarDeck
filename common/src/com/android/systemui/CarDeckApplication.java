package com.android.systemui;

import android.app.ActivityManager;
import android.app.Application;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.Environment;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;
import com.android.systemui.perf.CarDeckBgPool;
import com.android.systemui.perf.WarmCache;

import java.io.File;
import java.io.FileWriter;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.Executor;

public class CarDeckApplication extends Application
        implements com.android.systemui.carplay.CarAppCatalog.DesktopSource {

    @Override
    public com.android.systemui.carplay.CarAppCatalog.DesktopSnapshot desktopApps() {
        com.android.systemui.car.DesktopApps.OrderSnapshot snapshot =
                com.android.systemui.car.DesktopApps.loadOrderSnapshot(this, true, true);
        java.util.List<com.android.systemui.carplay.CarAppCatalog.App> apps =
                new java.util.ArrayList<>(snapshot.order.size());
        for (com.android.systemui.car.CarApp app : snapshot.order) {
            android.content.Intent launch = new android.content.Intent(android.content.Intent.ACTION_MAIN)
                    .addCategory(android.content.Intent.CATEGORY_LAUNCHER)
                    .setClassName(app.pkg, app.cls)
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
            apps.add(new com.android.systemui.carplay.CarAppCatalog.App(
                    app.label, launch, app.pkg, app.cls));
        }
        return new com.android.systemui.carplay.CarAppCatalog.DesktopSnapshot(
                apps, snapshot.hidden.size());
    }

    @Override
    public void logCarPlayApps(String message) {
        Diag.data(this, "CP.apps", message);
    }
    public static final String TAG = "CarDeck";
    /** Boot journal on external storage: the only trace available when the unit has no adb. */
    private static final String BOOT_DIR = "CarDeck";
    private static final String BOOT_FILE = "boot.log";
    private static final long BOOT_LOG_MAX = 512 * 1024;
    private static final long DIAG_DELAY_MS = 12000L;

    /** Process startup timestamp (uptimeMillis) captured at class load / attachBaseContext. */
    private static volatile long sProcessStartUptimeMs = SystemClock.uptimeMillis();

    /** Serialized log writer running on the shared {@code cardeck-bg} thread pool. */
    private static final Executor LOG_WRITER = CarDeckBgPool.newSerialExecutor();
    private static final RollingFileLog BOOT_LOG = new RollingFileLog(
            new File(new File(Environment.getExternalStorageDirectory(), BOOT_DIR), BOOT_FILE),
            BOOT_LOG_MAX);
    // Accessed only by LOG_WRITER. Initialize locale/calendar machinery on that worker.
    private static SimpleDateFormat sAsyncBootFormat;
    private static final Date ASYNC_BOOT_DATE = new Date();

    public static long getProcessStartUptimeMs() {
        return sProcessStartUptimeMs;
    }

    private static volatile String sLastMultiDexSource = "uninitialized";

    /** Returns the MultiDex source used by this process (for diagnostics). */
    public static String getLastMultiDexSource() {
        return sLastMultiDexSource;
    }

    private String mProcessName;

    @Override
    protected void attachBaseContext(Context base) {
        if (sProcessStartUptimeMs <= 0L) {
            sProcessStartUptimeMs = SystemClock.uptimeMillis();
        }
        super.attachBaseContext(base);
        mProcessName = peekProcessName();
        // Install earliest possible process crash file handler before onCreate so any
        // startup crash in systemui or :launcher leaves a full stack trace on external files dir.
        if (mProcessName != null && mProcessName.endsWith(":launcher")) {
            ProcessCrashLog.install(this, ProcessCrashLog.FILE_LAUNCHER);
        } else if (CarDeckProcesses.isDefaultProcess(mProcessName, getPackageName())) {
            ProcessCrashLog.install(this, ProcessCrashLog.FILE_SYSTEMUI);
        }
        note(this, "attachBaseContext process=" + mProcessName + " uid=" + Process.myUid());
        // The APK is intentionally single-dex. Startup never touches code_cache, so a
        // directory owned by another shared-UID process cannot prevent the application from
        // attaching or starting its services.
        sLastMultiDexSource = "single-dex";
        note(this, "single-dex startup process=" + mProcessName + " uid=" + Process.myUid());
        installCrashJournal();
        // KitKat does not unpack JNI for privileged system apps in /system/priv-app and deletes
        // stale app-lib entries on boot. Only :carplay needs native libraries synchronously at
        // process startup; :launcher lazily ensures libconscrypt_jni on a background HTTP thread
        // inside LegacyTls.build(), so SystemUI and Launcher avoid APK ZIP scanning before their
        // first frame.
        if (mProcessName != null && mProcessName.endsWith(":carplay")) {
            try {
                com.android.systemui.carplay.host.PrivilegedNativeLibraries.INSTANCE.ensure(this);
            } catch (Throwable t) {
                note(this, "PrivilegedNativeLibraries.ensure failed " + t);
            }
        }
    }

    /**
     * Retained for callers in the startup recovery path. A single-dex APK has no secondary
     * extraction failure to block recovery.
     */
    public static void clearMultiDexBlockedMarkerOnSystemUiAlive() {
    }

    public static boolean isMultiDexBlockedThisBoot() {
        return false;
    }

    /**
     * Appends startup failure diagnostics directly to {@code /sdcard/CarDeck/systemui-start-fail.log}
     * (reusing {@link SystemUiRecovery#FAILURE_LOG} and matching {@code captureStartFailure}'s
     * timestamp + reason append format) without depending on secondary dex classes.
     */
    private static void appendStartFailureLog(String reason, Throwable error) {
        FileWriter writer = null;
        try {
            File dir = new File(Environment.getExternalStorageDirectory(), BOOT_DIR);
            if (!dir.isDirectory() && !dir.mkdirs()) {
                return;
            }
            File out = new File(dir, SystemUiRecovery.FAILURE_LOG);
            StringBuilder sb = new StringBuilder(2048);
            sb.append("\n=== SystemUI start failure ===\n");
            sb.append("time=").append(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
                    .format(new Date()))
                    .append(" reason=").append(reason)
                    .append(" pid=").append(Process.myPid())
                    .append('\n');
            if (error != null) {
                java.io.StringWriter sw = new java.io.StringWriter();
                error.printStackTrace(new java.io.PrintWriter(sw));
                sb.append(sw.toString());
                if (sb.charAt(sb.length() - 1) != '\n') {
                    sb.append('\n');
                }
            }
            writer = new FileWriter(out, true);
            writer.write(sb.toString());
            writer.flush();
        } catch (Throwable t) {
            Log.w(TAG, "write " + SystemUiRecovery.FAILURE_LOG + " failed", t);
        } finally {
            if (writer != null) {
                try {
                    writer.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /**
     * Every process records uncaught exceptions in the boot journal. A head unit with no adb is
     * precisely where a crash loop looks like "nothing on screen", so the stack has to survive on
     * the SD card.
     */
    private void installCrashJournal() {
        final Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
            @Override
            public void uncaughtException(Thread thread, Throwable error) {
                try {
                    java.io.StringWriter sw = new java.io.StringWriter();
                    error.printStackTrace(new java.io.PrintWriter(sw));
                    noteSync(CarDeckApplication.this, "FATAL thread=" + thread.getName() + " "
                            + error + "\n" + sw.toString());
                } catch (Throwable ignored) {
                }
                if (previous != null) {
                    previous.uncaughtException(thread, error);
                }
            }
        });
    }

    @Override
    public void onCreate() {
        super.onCreate();
        final String process = mProcessName != null ? mProcessName : currentProcessName();
        Log.i(TAG, "CarDeckApplication onCreate process=" + process + " modules=" + BuildConfig.CarDeck_MODULES);
        note(this, "DESIGN canvas 1920x720 px, density="
                + getResources().getDisplayMetrics().density
                + " dpi=" + getResources().getDisplayMetrics().densityDpi
                + " modules=" + BuildConfig.CarDeck_MODULES);
        if (process != null && process.endsWith(":launcher")) {
            com.android.systemui.launcher.home.DesktopGestures.start(this);
            // A launcher-only build (com.android.launcherWT) may never run in the default process,
            // so the OEM snapshot hook lives here too; the store lock keeps both from duplicating.
            if (com.android.systemui.factory.FactoryBackup.shouldRefreshOnStart(this)) {
                com.android.systemui.factory.FactoryBackup.refreshAsync(this, true);
            }
        }
        final boolean isDefault = CarDeckProcesses.isDefaultProcess(process, getPackageName());
        if (isDefault) {
            com.android.systemui.car.HomeRole.claimIfNeeded(this);
            // One snapshot scan per installed version: keeps the OEM APKs this build replaced so
            // "恢复出厂版本" can install them before the current package disappears.
            if (com.android.systemui.factory.FactoryBackup.shouldRefreshOnStart(this)) {
                com.android.systemui.factory.FactoryBackup.refreshAsync(this, true);
            }
            if (BuildConfig.HAS_SYSTEMUI) {
                // Pull SystemUIService up immediately in parallel with :launcher inflation so the
                // core system UI comes up fast while keeping :carplay/:tv/:softsettings
                // strictly on-demand (2.7 process policy).
                try {
                    startService(new Intent().setClassName(this, CarDeckActions.SYSTEMUI_SERVICE_CLASS));
                    note(this, "app started SystemUIService early");
                } catch (Throwable t) {
                    note(this, "early SystemUIService start failed " + t);
                }
            }
        }
        // Diagnostics, WTConfigure, and PackageManager/ServiceManager dumps stay completely off
        // the cold-boot critical path.
        // Skip heavy diagnostics in :tv so launching it stays minimal and snappy.
        if (process == null || !process.endsWith(":tv")) {
            backgroundDiag("app:" + process, isDefault);
        }
    }

    /** Package/service dumps and non-essential init, scheduled on {@link CarDeckBgPool} without Thread.sleep. */
    private void backgroundDiag(final String label, final boolean isDefault) {
        CarDeckBgPool.scheduleDelayed(new Runnable() {
            @Override
            public void run() {
                try {
                    if (BuildConfig.HAS_SYSTEMUI) {
                        try {
                            Class.forName("com.wt.common.WTConfigure")
                                    .getMethod("init", Context.class)
                                    .invoke(null, CarDeckApplication.this);
                        } catch (Throwable ignored) {
                        }
                    }
                    if (isDefault) {
                        note(CarDeckApplication.this, describeEnvironment());
                    }
                    Diag.environment(getApplicationContext(), label);
                    if (isDefault) {
                        if (WarmCache.isWarmDone(getApplicationContext())) {
                            note(CarDeckApplication.this,
                                    "warm fast path skipped one-time service/package scans");
                        } else {
                            Diag.services(getApplicationContext());
                            Diag.packages(getApplicationContext());
                        }
                    }
                } catch (Throwable t) {
                    note(CarDeckApplication.this, "diag failed " + t);
                }
            }
        }, DIAG_DELAY_MS);
    }

    /** Facts that decide whether a head unit can resolve a HOME at all. */
    private String describeEnvironment() {
        StringBuilder sb = new StringBuilder();
        try {
            sb.append("uid=").append(Process.myUid());
            sb.append(" multidex=").append(sLastMultiDexSource);
            sb.append(" codePath=").append(getPackageCodePath());
            try {
                sb.append(" ver=").append(getPackageManager()
                        .getPackageInfo(getPackageName(), 0).versionName);
            } catch (Throwable ignored) {
            }
            PackageManager pm = getPackageManager();
            Intent home = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
            ResolveInfo ri = pm.resolveActivity(home, PackageManager.MATCH_DEFAULT_ONLY);
            ComponentName cn = ri == null || ri.activityInfo == null ? null
                    : new ComponentName(ri.activityInfo.packageName, ri.activityInfo.name);
            sb.append(" homeResolves=").append(cn == null ? "NONE" : cn.flattenToShortString());
            // A stale preferred activity left behind by the previous package name is the usual
            // reason a head unit boots to a black screen with no launcher at all.
            java.util.List<ResolveInfo> all = pm.queryIntentActivities(
                    new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), 0);
            sb.append(" homeCandidates=").append(all == null ? 0 : all.size());
        } catch (Throwable t) {
            sb.append(" envQueryFailed=").append(t);
        }
        return sb.toString();
    }

    /**
     * Appends one line to {@code /sdcard/CarDeck/boot.log} off the calling thread so main-thread boot
     * code never stalls on FUSE/SD card I/O. Logcat is written immediately.
     */
    public static void note(Context ctx, final String message) {
        Log.i(TAG, "boot " + message);
        final long tsMs = System.currentTimeMillis();
        final int pid = Process.myPid();
        try {
            LOG_WRITER.execute(new Runnable() {
                @Override
                public void run() {
                    if (sAsyncBootFormat == null) {
                        sAsyncBootFormat = new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US);
                    }
                    ASYNC_BOOT_DATE.setTime(tsMs);
                    String stamp = sAsyncBootFormat.format(ASYNC_BOOT_DATE);
                    appendBootLine(stamp + " p" + pid + " " + message + "\n");
                }
            });
        } catch (Throwable ignored) {
        }
    }

    /** Synchronous journal write for fatal crashes / MultiDex errors right before process exit. */
    private static void noteSync(Context ctx, String message) {
        Log.i(TAG, "boot " + message);
        appendBootLine(formatBootLine(message));
    }

    private static String formatBootLine(String message) {
        String stamp = new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
                .format(new Date());
        return stamp + " p" + Process.myPid() + " " + message + "\n";
    }

    private static void appendBootLine(String line) {
        // Failures stay on logcat; the rolling writer already swallows storage errors.
        BOOT_LOG.append(line);
    }

    /** Returns the current OS process name (e.g. {@code com.android.systemui:watchdog}). */
    public static String resolveProcessName(Context context) {
        String name = null;
        java.io.FileReader fr = null;
        try {
            fr = new java.io.FileReader("/proc/self/cmdline");
            StringBuilder sb = new StringBuilder();
            int c;
            while ((c = fr.read()) > 0) {
                sb.append((char) c);
            }
            name = sb.toString().trim();
        } catch (Throwable ignored) {
        } finally {
            if (fr != null) {
                try {
                    fr.close();
                } catch (Throwable ignored) {
                }
            }
        }
        if (name != null && !name.isEmpty()) {
            return name;
        }
        if (context != null) {
            try {
                int pid = android.os.Process.myPid();
                ActivityManager am = (ActivityManager) context.getSystemService(ACTIVITY_SERVICE);
                if (am != null && am.getRunningAppProcesses() != null) {
                    for (ActivityManager.RunningAppProcessInfo info : am.getRunningAppProcesses()) {
                        if (info.pid == pid && info.processName != null) {
                            return info.processName;
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
            return context.getPackageName();
        }
        return "";
    }

    private String peekProcessName() {
        return resolveProcessName(this);
    }

    private String currentProcessName() {
        return resolveProcessName(this);
    }
}
