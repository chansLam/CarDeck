package com.android.systemui;

import android.app.ActivityManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.database.Cursor;
import android.graphics.Point;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Process;
import android.provider.Settings;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Display;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.ImageView;
import android.widget.TextView;

import com.android.systemui.perf.CarDeckBgPool;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Executor;

/**
 * Field diagnostics for a head unit that cannot be attached to adb.
 *
 * <p>Everything lands in {@code /sdcard/CarDeck/diag.log}: environment, the display metrics the
 * layout was built against, every {@code cardeck_*} setting, the launcher package set (so the
 * desktop whitelist can be corrected on the real ROM), the state of our own windows, and a full
 * snapshot of the desktop view tree including every visible text — that is what tells "UI wrong"
 * apart from "data missing" without a debugger.
 */
public final class Diag {
    public static final String TAG = "CarDeck.Diag";
    private static final String DIR = "CarDeck";
    private static final String FILE = "diag.log";
    private static final long MAX = 1024 * 1024;
    private static final Executor FILE_WRITER = CarDeckBgPool.newSerialExecutor();
    private static final RollingFileLog DIAG_LOG = new RollingFileLog(
            new File(new File(Environment.getExternalStorageDirectory(), DIR), FILE), MAX);
    private static final long DIAG_CACHE_TTL_MS = 10_000L;
    private static volatile boolean sDiagEnabledCache = true;
    private static volatile long sDiagCacheCheckedAtMs = 0L;
    private static volatile boolean sDiagObserverRegistered = false;
    // FILE_WRITER serializes access and initializes this away from the startup thread.
    private static SimpleDateFormat sWriterDateFormat;
    private static final Date WRITER_DATE = new Date();

    private Diag() {
    }

    /** Called by {@link com.android.systemui.ui.CarDeckSettings#putInt} when diag toggle changes. */
    public static void onDiagToggleChanged(boolean enabled) {
        sDiagEnabledCache = enabled;
        sDiagCacheCheckedAtMs = android.os.SystemClock.uptimeMillis();
    }

    /** Resets cached diag flag (unit tests). */
    public static void resetCacheForTest() {
        sDiagCacheCheckedAtMs = 0L;
        sDiagEnabledCache = true;
    }

    static boolean isDiagEnabledCached(Context ctx) {
        if (ctx == null) {
            return true;
        }
        long now = android.os.SystemClock.uptimeMillis();
        long last = sDiagCacheCheckedAtMs;
        if (last != 0L && (now - last) < DIAG_CACHE_TTL_MS && (now - last) >= 0L) {
            return sDiagEnabledCache;
        }
        boolean enabled = com.android.systemui.ui.CarDeckSettings.isDiagEnabled(ctx);
        sDiagEnabledCache = enabled;
        sDiagCacheCheckedAtMs = now;
        if (!sDiagObserverRegistered) {
            registerDiagObserver(ctx);
        }
        return enabled;
    }

    private static void registerDiagObserver(final Context ctx) {
        if (sDiagObserverRegistered) return;
        sDiagObserverRegistered = true;
        try {
            final Context app = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
            app.getContentResolver().registerContentObserver(
                    Settings.System.getUriFor(com.android.systemui.ui.CarDeckSettings.KEY_DIAG_ON),
                    false,
                    new android.database.ContentObserver(
                            new android.os.Handler(android.os.Looper.getMainLooper())) {
                        @Override
                        public void onChange(boolean selfChange) {
                            sDiagEnabledCache = com.android.systemui.ui.CarDeckSettings.isDiagEnabled(app);
                            sDiagCacheCheckedAtMs = android.os.SystemClock.uptimeMillis();
                        }
                    });
        } catch (Throwable ignored) {
            sDiagObserverRegistered = false;
        }
    }

    public static void section(Context ctx, String title) {
        write(ctx, "\n===== " + title + " =====");
    }

    public static void write(Context ctx, final String line) {
        if (!isDiagEnabledCached(ctx)) {
            return;
        }
        Log.i(TAG, line);
        final long tsMs = System.currentTimeMillis();
        final int pid = Process.myPid();
        try {
            FILE_WRITER.execute(new Runnable() {
                @Override
                public void run() {
                    if (sWriterDateFormat == null) {
                        sWriterDateFormat = new SimpleDateFormat("HH:mm:ss.SSS", Locale.US);
                    }
                    WRITER_DATE.setTime(tsMs);
                    String stamp = sWriterDateFormat.format(WRITER_DATE);
                    appendLine(stamp + " p" + pid + " " + line + "\n");
                }
            });
        } catch (Throwable ignored) {
        }
    }

    private static void appendLine(String record) {
        DIAG_LOG.append(record);
    }

    /** Environment: build, display, settings, packages, HOME resolution. */
    public static void environment(Context ctx, String why) {
        section(ctx, "ENV (" + why + ")");
        try {
            write(ctx, "process=" + currentProcess(ctx) + " uid=" + Process.myUid()
                    + " pid=" + Process.myPid());
            write(ctx, "model=" + Build.MODEL + " device=" + Build.DEVICE
                    + " build=" + Build.DISPLAY + " sdk=" + Build.VERSION.SDK_INT
                    + " abi=" + Build.CPU_ABI);
            try {
                write(ctx, "pkg=" + ctx.getPackageName()
                        + " pkgVersion=" + ctx.getPackageManager()
                        .getPackageInfo(ctx.getPackageName(), 0).versionName
                        + " modules=" + BuildConfig.CarDeck_MODULES
                        + " codePath=" + ctx.getPackageCodePath());
            } catch (Throwable t) {
                write(ctx, "pkgVersion FAILED " + t);
            }
            DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
            write(ctx, "display metrics=" + dm.widthPixels + "x" + dm.heightPixels
                    + " density=" + dm.density + " dpi=" + dm.densityDpi);
            WindowManager wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
            if (wm != null) {
                Display d = wm.getDefaultDisplay();
                Point real = new Point();
                try {
                    d.getRealSize(real);
                    write(ctx, "display real=" + real.x + "x" + real.y
                            + " rotation=" + d.getRotation());
                } catch (Throwable t) {
                    write(ctx, "display real FAILED " + t);
                }
            }
            write(ctx, "settings " + dumpCarDeckSettings(ctx));
            write(ctx, "home " + describeHome(ctx));
            write(ctx, "windows(own)" + ""); // filled by SystemUIService
        } catch (Throwable t) {
            write(ctx, "ENV FAILED " + t);
        }
    }

    /** Launcher apps plus the factory packages the desktop whitelist is looking for. */
    public static void packages(Context ctx) {
        section(ctx, "PACKAGES");
        try {
            PackageManager pm = ctx.getPackageManager();
            Intent main = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
            List<ResolveInfo> apps = pm.queryIntentActivities(main, 0);
            write(ctx, "launcherActivities=" + (apps == null ? 0 : apps.size()));
            if (apps != null) {
                for (ResolveInfo ri : apps) {
                    String label = String.valueOf(ri.loadLabel(pm));
                    write(ctx, "  launcher " + ri.activityInfo.packageName + " | " + label
                            + " | " + ri.activityInfo.name);
                }
            }
            write(ctx, "-- tokens --");
            String[] tokens = {"com.incall.apps.callcenter", "com.coagent.dvr", "com.wt.music",
                    "airconditioner", "setting", "vehiclesetting", "softmanager"};
            for (String token : tokens) {
                write(ctx, "  token " + token + " -> " + matchPackages(ctx, token));
            }
            write(ctx, "-- packages whose label looks like a factory tile --");
            List<ApplicationInfo> installed = pm.getInstalledApplications(0);
            for (ApplicationInfo ai : installed) {
                String label = String.valueOf(pm.getApplicationLabel(ai));
                if (label.contains("一点通") || label.contains("升级") || label.contains("环视")
                        || label.contains("记录仪") || label.contains("工程模式")
                        || label.contains("空调") || label.contains("设置")
                        || label.contains("音乐") || label.contains("日志")) {
                    write(ctx, "  factoryish " + ai.packageName + " | " + label);
                }
            }
        } catch (Throwable t) {
            write(ctx, "PACKAGES FAILED " + t);
        }
    }

    /**
     * Dumps the desktop view tree with geometry and every visible text. Called a few times after
     * the desktop comes up, so the log shows both the final layout and what the data sources
     * eventually filled in.
     */
    public static void desktop(Context ctx, View root, String why) {
        section(ctx, "DESKTOP (" + why + ")");
        try {
            dumpView(ctx, root, 0, 6);
        } catch (Throwable t) {
            write(ctx, "DESKTOP FAILED " + t);
        }
        section(ctx, "TEXTS (" + why + ")");
        try {
            sCount = 0;
            collectTexts(ctx, root, 0, 0);
        } catch (Throwable t) {
            write(ctx, "TEXTS FAILED " + t);
        }
        section(ctx, "ICONS (" + why + ")");
        try {
            sCount = 0;
            collectIcons(ctx, root, 0, 0);
        } catch (Throwable t) {
            write(ctx, "ICONS FAILED " + t);
        }
    }

    private static int sCount;

    /** Every visible string on screen with its absolute rect — the "what does the user read" list. */
    private static void collectTexts(Context ctx, View v, int ox, int oy) {
        if (v == null || sCount > 400) {
            return;
        }
        int x = ox + v.getLeft();
        int y = oy + v.getTop();
        if (v.getVisibility() != View.VISIBLE) {
            return;
        }
        if (v instanceof TextView) {
            CharSequence text = ((TextView) v).getText();
            if (text != null && text.length() > 0) {
                sCount++;
                write(ctx, "  TXT @" + x + "," + y + " " + v.getWidth() + "x" + v.getHeight()
                        + " \"" + text + "\"");
            }
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                collectTexts(ctx, g.getChildAt(i), x, y);
            }
        }
    }

    /** Every icon on screen: rect, drawable class and intrinsic size (identifies a fallback). */
    private static void collectIcons(Context ctx, View v, int ox, int oy) {
        if (v == null || sCount > 120) {
            return;
        }
        int x = ox + v.getLeft();
        int y = oy + v.getTop();
        if (v.getVisibility() != View.VISIBLE) {
            return;
        }
        if (v instanceof ImageView) {
            sCount++;
            android.graphics.drawable.Drawable d = ((ImageView) v).getDrawable();
            write(ctx, "  IMG @" + x + "," + y + " " + v.getWidth() + "x" + v.getHeight()
                    + " drawable=" + (d == null ? "null" : d.getClass().getSimpleName())
                    + " intrinsic=" + (d == null ? "0x0"
                    : d.getIntrinsicWidth() + "x" + d.getIntrinsicHeight()));
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                collectIcons(ctx, g.getChildAt(i), x, y);
            }
        }
    }

    /** Every binder service the platform published — shows whether the vendor CAN/AC stack exists. */
    public static void services(Context ctx) {
        section(ctx, "SERVICES");
        try {
            String[] names = com.android.systemui.core.ipc.HiddenApiBridge.listServices();
            write(ctx, "count=" + (names == null ? 0 : names.length));
            if (names != null) {
                StringBuilder sb = new StringBuilder();
                for (String name : names) {
                    sb.append(name).append(' ');
                }
                write(ctx, sb.toString());
                for (String name : names) {
                    if (name.startsWith("coagent") || name.contains("ac") || name.contains("can")
                            || name.contains("media")) {
                        write(ctx, "  vendorish " + name);
                    }
                }
            }
        } catch (Throwable t) {
            write(ctx, "SERVICES FAILED " + t);
        }
    }

    /**
     * Data-source probe. Written only when the payload changes or every 10 s, so a source that
     * refreshes every second does not flood the file. "real=false" / "not available" is the
     * evidence that the card is running on the simulation channel in the field.
     */
    public static void data(Context ctx, String tag, String payload) {
        long now = android.os.SystemClock.uptimeMillis();
        synchronized (sLast) {
            String prev = sLast.get(tag);
            Long when = sWhen.get(tag);
            if (prev != null && prev.equals(payload) && when != null && now - when < 10000) {
                return;
            }
            sLast.put(tag, payload);
            sWhen.put(tag, Long.valueOf(now));
        }
        write(ctx, "DATA " + tag + " " + payload);
    }

    private static final Map<String, String> sLast = new HashMap<String, String>();
    private static final Map<String, Long> sWhen = new HashMap<String, Long>();

    private static void dumpView(Context ctx, View v, int depth, int maxDepth) {
        if (v == null) {
            return;
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < depth; i++) {
            sb.append("  ");
        }
        sb.append(v.getClass().getSimpleName());
        try {
            if (v.getId() != View.NO_ID) {
                sb.append('#').append(ctx.getResources().getResourceEntryName(v.getId()));
            }
        } catch (Throwable ignored) {
        }
        sb.append(" @").append(v.getLeft()).append(',').append(v.getTop())
                .append(" ").append(v.getWidth()).append('x').append(v.getHeight());
        sb.append(" ").append(v.getVisibility() == View.VISIBLE ? "vis" : "hid");
        if (v instanceof TextView) {
            CharSequence text = ((TextView) v).getText();
            if (text != null && text.length() > 0) {
                sb.append(" text=\"").append(text).append('"');
            }
        } else if (v instanceof ImageView) {
            try {
                if (((ImageView) v).getDrawable() != null) {
                    sb.append(" icon=").append(((ImageView) v).getDrawable().getClass()
                            .getSimpleName())
                            .append(' ').append(((ImageView) v).getDrawable().getIntrinsicWidth())
                            .append('x')
                            .append(((ImageView) v).getDrawable().getIntrinsicHeight());
                } else {
                    sb.append(" icon=null");
                }
            } catch (Throwable ignored) {
            }
        } else if (v instanceof android.widget.ImageButton) {
            sb.append(" imageButton");
        }
        write(ctx, sb.toString());
        if (depth < maxDepth && v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                dumpView(ctx, g.getChildAt(i), depth + 1, maxDepth);
            }
        }
    }

    private static String dumpCarDeckSettings(Context ctx) {
        StringBuilder sb = new StringBuilder();
        Cursor c = null;
        try {
            Uri uri = Settings.System.CONTENT_URI;
            c = ctx.getContentResolver().query(uri, new String[]{"name", "value"}, null, null, null);
            if (c != null) {
                while (c.moveToNext()) {
                    String name = c.getString(0);
                    if (name != null && name.startsWith("cardeck_")) {
                        sb.append(name).append('=').append(c.getString(1)).append(' ');
                    }
                }
            }
        } catch (Throwable t) {
            sb.append("queryFailed=").append(t);
        } finally {
            if (c != null) {
                try {
                    c.close();
                } catch (Throwable ignored) {
                }
            }
        }
        return sb.length() == 0 ? "(none)" : sb.toString();
    }

    private static String describeHome(Context ctx) {
        try {
            PackageManager pm = ctx.getPackageManager();
            Intent home = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
            ResolveInfo ri = pm.resolveActivity(home, PackageManager.MATCH_DEFAULT_ONLY);
            ComponentName cn = ri == null || ri.activityInfo == null ? null
                    : new ComponentName(ri.activityInfo.packageName, ri.activityInfo.name);
            List<ResolveInfo> all = pm.queryIntentActivities(home, 0);
            return "resolves=" + (cn == null ? "NONE" : cn.flattenToShortString())
                    + " candidates=" + (all == null ? 0 : all.size());
        } catch (Throwable t) {
            return "FAILED " + t;
        }
    }

    private static String matchPackages(Context ctx, String token) {
        try {
            PackageManager pm = ctx.getPackageManager();
            StringBuilder sb = new StringBuilder();
            List<ApplicationInfo> installed = pm.getInstalledApplications(0);
            int hits = 0;
            for (ApplicationInfo ai : installed) {
                if (ai.packageName != null && ai.packageName.contains(token)) {
                    if (hits > 0) {
                        sb.append(',');
                    }
                    sb.append(ai.packageName);
                    hits++;
                    if (hits >= 4) {
                        break;
                    }
                }
            }
            return hits == 0 ? "MISS" : sb.toString();
        } catch (Throwable t) {
            return "FAILED " + t;
        }
    }

    private static String currentProcess(Context ctx) {
        try {
            ActivityManager am = (ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
            if (am != null) {
                for (ActivityManager.RunningAppProcessInfo info : am.getRunningAppProcesses()) {
                    if (info.pid == Process.myPid()) {
                        return info.processName;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return ctx.getPackageName();
    }
}
