package com.android.systemui.car;

import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.drawable.Drawable;
import android.text.TextUtils;
import android.util.Log;
import android.view.inputmethod.InputMethodInfo;
import android.view.inputmethod.InputMethodManager;

import com.android.systemui.Diag;
import com.android.systemui.perf.DiskCacheStore;
import com.android.systemui.perf.CarDeckBgPool;
import com.android.systemui.ui.CarDeckTheme;
import com.android.systemui.ui.HomeMetrics;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.text.Collator;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Single source of truth for launchable head-unit applications and clean display labels.
 *
 * <p>Shared by both the desktop app grid ({@code DesktopApps}) and the left rail app picker
 * ({@code RailController}) as well as {@code SettingsActivity}, guaranteeing identical app lists
 * and label sanitization with zero whitelist/blacklist filtering.
 *
 * <p>Only two technical exclusions are applied:
 * <ul>
 *   <li>Our own host package ({@code context.getPackageName()}, i.e. {@code com.android.systemui}):
 *       the launcher/SystemUI shell itself is already on screen (its settings entry is synthesized
 *       explicitly as "桌面设置").</li>
 *   <li>Installed Input Method (IME) service packages reported by {@link InputMethodManager}:
 *       on KitKat head units keyboards occasionally declare a launcher entry that only shows an
 *       empty IME settings stub and should not clutter the car app grid.</li>
 * </ul>
 */
public final class AppCatalog {

    private static final String TAG = "CarDeck.AppCatalog";

    public interface IconNormalizer {
        Drawable normalizePreset(Context context, int resId);
        Drawable normalizeDrawable(Context context, Drawable raw);
        Drawable normalizeDrawable(Context context, String pkg, Drawable raw);
    }

    /** Reason why an installed package did not appear in the launchable app catalog. */
    public static final class SkippedApp {
        public final String pkg;
        public final String label;
        public final String reason;

        public SkippedApp(String pkg, String label, String reason) {
            this.pkg = pkg;
            this.label = label;
            this.reason = reason;
        }
    }

    /** Full catalog snapshot including both launchable apps and recorded skip diagnostics. */
    public static final class LoadResult {
        public final List<CarApp> apps;
        public final List<SkippedApp> skipped;

        public LoadResult(List<CarApp> apps, List<SkippedApp> skipped) {
            this.apps = apps;
            this.skipped = skipped;
        }
    }

    private static volatile List<SkippedApp> sLastSkipped = Collections.emptyList();
    private static final Object DISK_CACHE_LOCK = new Object();
    private static final int CACHE_VERSION = 1;

    /** Returns the skipped-package diagnostics from the most recent catalog scan. */
    public static List<SkippedApp> getLastSkippedApps() {
        return Collections.unmodifiableList(new ArrayList<SkippedApp>(sLastSkipped));
    }

    private AppCatalog() {
    }

    /**
     * Loads every installed application that exposes a launcher entry (via either
     * {@code ACTION_MAIN / CATEGORY_LAUNCHER} or {@link PackageManager#getLaunchIntentForPackage}),
     * with zero whitelist/blacklist filtering.
     */
    public static List<CarApp> loadLaunchableApps(Context context, IconNormalizer normalizer) {
        return loadLaunchableAppsWithDiagnostics(context, normalizer).apps;
    }

    private static volatile boolean sCatalogFromCache;

    /** True when the last {@link #loadLauncherIntentApps} call returned the on-disk catalog. */
    public static boolean catalogServedFromCache() {
        return sCatalogFromCache;
    }

    /**
     * Desktop cold path. Uses the disk catalog when present. Otherwise enumerates only
     * {@code MAIN}/{@code LAUNCHER} activities and does not walk every installed package.
     * The result is not written back, so a later full scan can still fill the cache.
     */
    public static List<CarApp> loadLauncherIntentApps(Context context) {
        synchronized (DISK_CACHE_LOCK) {
            LoadResult cached = readDiskCache(context);
            if (cached != null) {
                sCatalogFromCache = true;
                sLastSkipped = cached.skipped;
                Log.i(TAG, "catalog cache hit count=" + cached.apps.size());
                return cached.apps;
            }
        }
        sCatalogFromCache = false;
        return loadLaunchableAppsWithDiagnosticsUncached(context, null, false).apps;
    }

    /**
     * Loads every installed launchable app and captures structured {@link SkippedApp} diagnostics
     * (and {@code APPCAT.skip} logs) for every installed package that is excluded.
     */
    public static LoadResult loadLaunchableAppsWithDiagnostics(
            Context context, IconNormalizer normalizer) {
        return loadLaunchableAppsWithDiagnostics(context, normalizer, false);
    }

    static LoadResult loadLaunchableAppsWithDiagnostics(
            Context context, IconNormalizer normalizer, boolean requireCompleteScan) {
        synchronized (DISK_CACHE_LOCK) {
            LoadResult cached = readDiskCache(context);
            if (cached != null) {
                sLastSkipped = cached.skipped;
                Log.i(TAG, "catalog cache hit count=" + cached.apps.size());
                return cached;
            }
            // A header mismatch means version, density, theme, or the file format changed. Drop
            // all old icon files before rebuilding so no stale-density or stale-theme icon remains.
            try {
                DiskCacheStore store = new DiskCacheStore(context, "warmcache/catalog");
                if (store.contains("catalog")) {
                    store.clear();
                    Log.i(TAG, "catalog invalidated reason=header-mismatch");
                }
            } catch (Throwable t) {
                Log.w(TAG, "catalog mismatch cleanup failed", t);
            }
        }
        LoadResult result = loadLaunchableAppsWithDiagnosticsUncached(
                context, normalizer, true, requireCompleteScan);
        // PNG encoding for every package icon is expensive on the KitKat head unit. Return the
        // usable catalog first; persistence is a warm-cache optimization and can finish later.
        final Context appContext = context.getApplicationContext() != null
                ? context.getApplicationContext() : context;
        final List<CarApp> appsForCache = new ArrayList<CarApp>(result.apps);
        CarDeckBgPool.execute(new Runnable() {
            @Override
            public void run() {
                writeDiskCache(appContext, appsForCache);
            }
        });
        return result;
    }

    private static LoadResult loadLaunchableAppsWithDiagnosticsUncached(
            Context context, IconNormalizer normalizer, boolean scanInstalledPackages) {
        return loadLaunchableAppsWithDiagnosticsUncached(
                context, normalizer, scanInstalledPackages, false);
    }

    private static LoadResult loadLaunchableAppsWithDiagnosticsUncached(
            Context context, IconNormalizer normalizer, boolean scanInstalledPackages,
            boolean requireCompleteScan) {
        PackageManager pm = context.getPackageManager();
        String self = context.getPackageName();
        Set<String> imePackages = queryInputMethodPackages(context);

        // 1. Collect MAIN/LAUNCHER activities first (also captures packages whose manifest uses
        //    non-standard filters that getLaunchIntentForPackage misses). Use flag=0 (unfiltered,
        //    no artificial cap, no MATCH_DEFAULT_ONLY restriction that drops apps without DEFAULT).
        Map<String, String> launcherClasses = new LinkedHashMap<>();
        Map<String, ResolveInfo> launcherResolves = new HashMap<>();
        Map<String, ApplicationInfo> appInfos = new HashMap<>();
        Throwable scanFailure = null;
        try {
            Intent main = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
            List<ResolveInfo> resolved = pm.queryIntentActivities(main, 0);
            if (resolved != null) {
                for (ResolveInfo ri : resolved) {
                    if (ri == null || ri.activityInfo == null
                            || TextUtils.isEmpty(ri.activityInfo.packageName)
                            || TextUtils.isEmpty(ri.activityInfo.name)) {
                        continue;
                    }
                    String pkg = ri.activityInfo.packageName;
                    if (!launcherClasses.containsKey(pkg)) {
                        launcherClasses.put(pkg, ri.activityInfo.name);
                        launcherResolves.put(pkg, ri);
                    }
                    if (ri.activityInfo.applicationInfo != null && !appInfos.containsKey(pkg)) {
                        appInfos.put(pkg, ri.activityInfo.applicationInfo);
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "queryIntentActivities failed: " + t);
            scanFailure = t;
        }

        // 2. Full scans also merge getInstalledApplications() + getInstalledPackages() so a
        //    package with no LAUNCHER category is still considered. The desktop cold path skips
        //    this: on KitKat those two calls walk every package and dominated a 38 s catalog.
        List<ApplicationInfo> installed = new ArrayList<ApplicationInfo>();
        Set<String> seenInstalled = new HashSet<String>();
        if (scanInstalledPackages) {
            try {
                List<ApplicationInfo> apps = pm.getInstalledApplications(0);
                if (apps != null) {
                    for (ApplicationInfo info : apps) {
                        if (info != null && !TextUtils.isEmpty(info.packageName)
                                && seenInstalled.add(info.packageName)) {
                            installed.add(info);
                        }
                    }
                }
            } catch (Throwable t) {
                Log.w(TAG, "getInstalledApplications failed: " + t);
                if (scanFailure == null) scanFailure = t;
            }
            try {
                List<android.content.pm.PackageInfo> pkgs = pm.getInstalledPackages(0);
                if (pkgs != null) {
                    for (android.content.pm.PackageInfo pi : pkgs) {
                        if (pi != null && pi.applicationInfo != null
                                && !TextUtils.isEmpty(pi.packageName)
                                && seenInstalled.add(pi.packageName)) {
                            installed.add(pi.applicationInfo);
                        }
                    }
                }
            } catch (Throwable t) {
                Log.w(TAG, "getInstalledPackages fallback failed: " + t);
                if (scanFailure == null) scanFailure = t;
            }
        }

        ArrayList<SkippedApp> skipped = new ArrayList<SkippedApp>();
        for (ApplicationInfo info : installed) {
            String pkg = info.packageName;
            if (!appInfos.containsKey(pkg)) {
                appInfos.put(pkg, info);
            }
            if (!launcherClasses.containsKey(pkg)) {
                String cls = resolveLaunchClass(pm, pkg);
                if (cls != null) {
                    launcherClasses.put(pkg, cls);
                } else {
                    String reason = !info.enabled ? "disabled" : "no_launcher_intent";
                    String label = safeLoadLabel(pm, info, pkg);
                    recordSkip(context, skipped, pkg, label, reason);
                }
            }
        }

        ArrayList<CarApp> out = new ArrayList<>(launcherClasses.size());
        for (Map.Entry<String, String> entry : launcherClasses.entrySet()) {
            String pkg = entry.getKey();
            String cls = entry.getValue();
            ApplicationInfo info = appInfos.get(pkg);
            if (info == null) {
                try {
                    info = pm.getApplicationInfo(pkg, 0);
                } catch (Throwable ignored) {
                    info = null;
                }
            }
            if (pkg.equals(self)) {
                recordSkip(context, skipped, pkg, safeLoadLabel(pm, info, pkg), "self_host");
                continue;
            }
            if (imePackages.contains(pkg)) {
                recordSkip(context, skipped, pkg, safeLoadLabel(pm, info, pkg), "ime_service");
                continue;
            }
            if (info != null && !info.enabled) {
                recordSkip(context, skipped, pkg, safeLoadLabel(pm, info, pkg), "disabled");
                continue;
            }

            ResolveInfo resolveInfo = launcherResolves.get(pkg);
            String label = safeLoadLabel(pm, resolveInfo, info, pkg);

            // Unified OEM + non-default PackageManager + LabelIcon fallback resolution:
            // explicit package matches use ic_oem_*; real third-party icons are preserved;
            // null/default Android green-robot icons fall back to label-keyword OEM icons or LabelIcon.
            int iconRes = OemAppIcons.iconResFor(pkg);
            Drawable pmIcon = (iconRes != 0) ? null : loadRawLauncherIcon(pm, pkg, resolveInfo, info);
            if (iconRes == 0 && OemAppIcons.isDefaultActivityIcon(context, pmIcon)) {
                iconRes = OemAppIcons.iconResFor(null, label);
            }
            Drawable icon = OemAppIcons.resolve(context, pkg, label, pmIcon);
            out.add(new CarApp("pkg:" + pkg, label, pkg, cls, iconRes, icon));
        }

        Collections.sort(out, LABEL_ORDER);
        if (scanFailure != null && requireCompleteScan) {
            throw new IllegalStateException("desktop enumeration count=" + out.size(), scanFailure);
        }
        sLastSkipped = new ArrayList<SkippedApp>(skipped);
        Diag.data(context, "APPS", "count=" + out.size() + " skipped=" + skipped.size());
        Log.i(TAG, "loaded launchable apps count=" + out.size() + " skipped=" + skipped.size());
        return new LoadResult(out, skipped);
    }

    /** Deletes the complete app catalog and all decoded icon files. */
    public static void invalidateDiskCache(Context context, String reason) {
        synchronized (DISK_CACHE_LOCK) {
            try {
                new DiskCacheStore(context, "warmcache/catalog").clear();
                Log.i(TAG, "catalog invalidated reason=" + reason);
            } catch (Throwable t) {
                Log.w(TAG, "catalog invalidation failed reason=" + reason, t);
            }
        }
    }

    private static LoadResult readDiskCache(Context context) {
        try {
            DiskCacheStore store = new DiskCacheStore(context, "warmcache/catalog");
            byte[] bytes = store.get("catalog");
            if (bytes == null) {
                return null;
            }
            String text = new String(bytes, "UTF-8");
            String[] lines = text.split("\\n", -1);
            if (lines.length == 0) {
                return null;
            }
            String[] header = lines[0].split("\\|", -1);
            if (header.length < 8 || !"catalog".equals(header[0])
                    || CACHE_VERSION != Integer.parseInt(header[1])
                    || !currentHostVersion(context).equals(unescape(header[2]))
                    || currentDensity(context) != Integer.parseInt(header[4])) {
                return null;
            }
            CarDeckTheme.Palette palette = CarDeckTheme.current(context);
            if (palette.themeId != Integer.parseInt(header[5])
                    || (palette.night ? 1 : 0) != Integer.parseInt(header[6])) {
                return null;
            }
            int count = Integer.parseInt(header[7]);
            if (count < 0 || lines.length - 1 != count) {
                return null;
            }
            ArrayList<CarApp> apps = new ArrayList<CarApp>(count);
            for (int i = 0; i < count; i++) {
                String[] fields = lines[i + 1].split("\\|", -1);
                if (fields.length < 8 || !"app".equals(fields[0])) {
                    return null;
                }
                String pkg = unescape(fields[1]);
                String cls = unescape(fields[2]);
                String label = unescape(fields[3]);
                String iconFile = unescape(fields[4]);
                int iconRes = Integer.parseInt(fields[5]);
                int orderFlag = Integer.parseInt(fields[6]);
                if (orderFlag != i || pkg.length() == 0 || cls.length() == 0
                        || iconFile.length() == 0) {
                    return null;
                }
                Bitmap icon = BitmapFactory.decodeFile(new File(store.getRootDir(), iconFile).getPath());
                if (icon == null || icon.isRecycled()) {
                    return null;
                }
                apps.add(new CarApp("pkg:" + pkg, label, pkg, cls, iconRes,
                        new android.graphics.drawable.BitmapDrawable(
                                context.getResources(), icon)));
            }
            return new LoadResult(apps, Collections.<SkippedApp>emptyList());
        } catch (Throwable t) {
            Log.w(TAG, "catalog cache read failed, using PackageManager", t);
            return null;
        }
    }

    private static void writeDiskCache(Context context, List<CarApp> apps) {
        synchronized (DISK_CACHE_LOCK) {
            try {
                DiskCacheStore store = new DiskCacheStore(context, "warmcache/catalog");
                String hostVersion = currentHostVersion(context);
                CarDeckTheme.Palette palette = CarDeckTheme.current(context);
                StringBuilder out = new StringBuilder(256 + apps.size() * 160);
                out.append("catalog|").append(CACHE_VERSION).append('|')
                        .append(escape(hostVersion)).append('|')
                        .append(currentDensity(context)).append('|')
                        .append(palette.themeId).append('|')
                        .append(palette.night ? 1 : 0).append('|')
                        .append(apps.size()).append('\n');
                // Keep the historical header layout stable for readers created during the same
                // rollout. The explicit host version and density are still checked above.
                String header = "catalog|" + CACHE_VERSION + "|" + escape(hostVersion)
                        + "|host|" + currentDensity(context) + "|" + palette.themeId + "|"
                        + (palette.night ? 1 : 0) + "|" + apps.size();
                out.setLength(0);
                out.append(header).append('\n');
                for (int i = 0; i < apps.size(); i++) {
                    CarApp app = apps.get(i);
                    String iconKey = "icon|" + palette.themeId + "|" + (palette.night ? 1 : 0)
                            + "|" + currentDensity(context) + "|" + app.pkg + "|" + app.cls;
                    Bitmap bitmap = drawableBitmap(context, app.iconDrawable);
                    if (bitmap == null) {
                        store.clear();
                        return;
                    }
                    ByteArrayOutputStream png = new ByteArrayOutputStream(8192);
                    if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, png)) {
                        bitmap.recycle();
                        store.clear();
                        return;
                    }
                    bitmap.recycle();
                    if (!store.put(iconKey, png.toByteArray())) {
                        store.clear();
                        return;
                    }
                    out.append("app|").append(escape(app.pkg)).append('|')
                            .append(escape(app.cls)).append('|').append(escape(app.label)).append('|')
                            .append(escape(DiskCacheStore.safeFileName(iconKey))).append('|')
                            .append(app.icon).append('|').append(i).append("|v1\n");
                }
                if (out.length() > 0 && out.charAt(out.length() - 1) == '\n') {
                    out.setLength(out.length() - 1);
                }
                store.put("catalog", out.toString().getBytes("UTF-8"));
            } catch (Throwable t) {
                Log.w(TAG, "catalog cache write failed, slow path remains available", t);
            }
        }
    }

    private static Bitmap drawableBitmap(Context context, Drawable drawable) {
        if (drawable == null) {
            return null;
        }
        try {
            Drawable copy = drawable;
            Drawable.ConstantState cs = drawable.getConstantState();
            if (cs != null) {
                Drawable cloned = cs.newDrawable(context != null ? context.getResources() : null);
                if (cloned != null) {
                    copy = cloned;
                }
            }
            int size = HomeMetrics.ICON_SIZE;
            Bitmap bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(bitmap);
            int width = copy.getIntrinsicWidth();
            int height = copy.getIntrinsicHeight();
            if (width <= 0) width = size;
            if (height <= 0) height = size;
            float scale = Math.min((float) size / width, (float) size / height);
            int drawWidth = Math.max(1, Math.round(width * scale));
            int drawHeight = Math.max(1, Math.round(height * scale));
            int left = (size - drawWidth) / 2;
            int top = (size - drawHeight) / 2;
            copy.setBounds(left, top, left + drawWidth, top + drawHeight);
            copy.draw(canvas);
            return bitmap;
        } catch (Throwable t) {
            return null;
        }
    }

    private static int currentDensity(Context context) {
        int dpi = context.getResources().getDisplayMetrics().densityDpi;
        return dpi > 0 ? dpi : 160;
    }

    private static String currentHostVersion(Context context) {
        try {
            android.content.pm.PackageInfo info = context.getPackageManager()
                    .getPackageInfo(context.getPackageName(), 0);
            return String.valueOf(info.versionCode) + ":" + escape(info.versionName);
        } catch (Throwable t) {
            return "unknown";
        }
    }

    private static String escape(String value) {
        if (value == null) return "";
        return value.replace("%", "%25").replace("|", "%7C")
                .replace("\n", "%0A").replace("\r", "%0D");
    }

    private static String unescape(String value) {
        if (value == null) return "";
        return value.replace("%0D", "\r").replace("%0A", "\n")
                .replace("%7C", "|").replace("%25", "%");
    }

    private static Drawable loadRawLauncherIcon(PackageManager pm, String pkg,
                                                ResolveInfo ri, ApplicationInfo info) {
        boolean hasExplicitIcon = (ri != null && (ri.icon != 0
                || (ri.activityInfo != null && ri.activityInfo.icon != 0)))
                || (info != null && info.icon != 0);
        if (ri != null && (ri.icon != 0
                || (ri.activityInfo != null && ri.activityInfo.icon != 0))) {
            try {
                Drawable d = ri.loadIcon(pm);
                if (d != null) {
                    return d;
                }
            } catch (Throwable ignored) {
                // fall through to application icon
            }
        }
        try {
            Drawable d = pm.getApplicationIcon(pkg);
            if (d != null) {
                return d;
            }
        } catch (Throwable ignored) {
            // fall through to ResolveInfo / ApplicationInfo
        }
        if (!hasExplicitIcon) {
            return null;
        }
        if (ri != null) {
            try {
                Drawable d = ri.loadIcon(pm);
                if (d != null) {
                    return d;
                }
            } catch (Throwable ignored) {
                // fall through to ApplicationInfo
            }
        }
        if (info != null) {
            try {
                return info.loadIcon(pm);
            } catch (Throwable ignored) {
                return null;
            }
        }
        return null;
    }

    private static String safeLoadLabel(PackageManager pm, ResolveInfo ri, ApplicationInfo info, String pkg) {
        CharSequence rawLabel = null;
        if (ri != null) {
            try {
                rawLabel = ri.loadLabel(pm);
            } catch (Throwable ignored) {
                rawLabel = null;
            }
        }
        if (TextUtils.isEmpty(rawLabel) && info != null) {
            try {
                rawLabel = pm.getApplicationLabel(info);
            } catch (Throwable ignored) {
                rawLabel = null;
            }
        }
        return sanitizeLabel(rawLabel, pkg);
    }

    private static String safeLoadLabel(PackageManager pm, ApplicationInfo info, String pkg) {
        return safeLoadLabel(pm, null, info, pkg);
    }

    private static void recordSkip(Context context, List<SkippedApp> skipped,
                                   String pkg, String label, String reason) {
        skipped.add(new SkippedApp(pkg, label, reason));
        Log.d(TAG, "APPCAT.skip pkg=" + pkg + " reason=" + reason);
        Diag.data(context, "APPCAT.skip", "pkg=" + pkg + " reason=" + reason);
    }

    /**
     * Cleans an application display label:
     * <ul>
     *   <li>Uses {@code raw} (from {@code ApplicationInfo.loadLabel(pm)}) when it is a real
     *       human-readable name.</li>
     *   <li>Strips legacy {@code " · tail"} suffixes if present.</li>
     *   <li>Rejects empty strings, raw package names, and activity/component class names such as
     *       {@code ".MainActivity"}, {@code "com.foo.MainActivity"}, or {@code "Name.MainActivity"},
     *       falling back to the capitalized last package segment.</li>
     * </ul>
     */
    public static String sanitizeLabel(CharSequence raw, String pkg) {
        String s = raw == null ? "" : raw.toString().trim();
        // Strip legacy disambiguation suffix " · tail" if ever passed through.
        int dotSep = s.indexOf(" · ");
        if (dotSep > 0) {
            s = s.substring(0, dotSep).trim();
        }
        // Strip accidental ".ActivityName" / ".MainActivity" / ".XXX" tail attached to a label.
        if (!s.isEmpty() && !s.equals(pkg)) {
            int lastDot = s.lastIndexOf('.');
            if (lastDot > 0 && lastDot < s.length() - 1) {
                String tail = s.substring(lastDot + 1);
                String head = s.substring(0, lastDot).trim();
                if (!head.isEmpty() && looksLikeClassOrPkgTail(tail, head, pkg)) {
                    s = head;
                }
            }
        }
        if (s.isEmpty() || looksLikeComponentOrPackage(s, pkg)) {
            return fallbackLabelFromPackage(pkg);
        }
        return s;
    }

    private static boolean looksLikeClassOrPkgTail(String tail, String head, String pkg) {
        if (!isAsciiIdentifier(tail)) {
            return false;
        }
        // "应用名.MainActivity" or "应用名.LaunchActivity" or "com.foo.Bar"
        if (tail.endsWith("Activity") || tail.endsWith("Fragment") || tail.endsWith("Service")
                || tail.endsWith("Launcher") || tail.endsWith("Main") || tail.endsWith("Entry")
                || tail.endsWith("App")) {
            return true;
        }
        // If head itself is a dotted package prefix (e.g. "com.foo.bar"), the whole thing is FQN
        // and will be caught by looksLikeComponentOrPackage; for non-ASCII head + ASCII ".XXX"
        // (like "腾讯地图.pop" or "音乐.Main"), strip the ".XXX" component suffix.
        return containsNonAscii(head) && (pkg != null && (pkg.endsWith("." + tail)
                || Character.isUpperCase(tail.charAt(0))));
    }

    private static boolean looksLikeComponentOrPackage(String label, String pkg) {
        if (label.startsWith(".")) {
            return true;
        }
        if (pkg != null && !pkg.isEmpty()) {
            if (label.equals(pkg) || label.startsWith(pkg + ".") || label.startsWith(pkg + "/")) {
                return true;
            }
        }
        // Dotted fully-qualified identifier like "com.vendor.app.MainActivity" with no spaces.
        if (label.indexOf(' ') < 0 && label.indexOf('.') > 0) {
            String[] parts = label.split("\\.");
            if (parts.length >= 2) {
                boolean allIdent = true;
                for (String p : parts) {
                    if (!isAsciiIdentifier(p)) {
                        allIdent = false;
                        break;
                    }
                }
                if (allIdent) {
                    String last = parts[parts.length - 1];
                    if (parts.length >= 3 || last.endsWith("Activity") || last.endsWith("Service")
                            || last.endsWith("Launcher")) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    public static String fallbackLabelFromPackage(String pkg) {
        if (TextUtils.isEmpty(pkg)) {
            return "App";
        }
        int dot = pkg.lastIndexOf('.');
        String seg = (dot >= 0 && dot + 1 < pkg.length()) ? pkg.substring(dot + 1) : pkg;
        seg = seg.replace('_', ' ').replace('-', ' ').trim();
        if (seg.isEmpty()) {
            return pkg;
        }
        return Character.toUpperCase(seg.charAt(0)) + seg.substring(1);
    }

    private static boolean isAsciiIdentifier(String s) {
        if (s == null || s.isEmpty()) {
            return false;
        }
        char c0 = s.charAt(0);
        if (!((c0 >= 'a' && c0 <= 'z') || (c0 >= 'A' && c0 <= 'Z') || c0 == '_')) {
            return false;
        }
        for (int i = 1; i < s.length(); i++) {
            char c = s.charAt(i);
            if (!((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '_' || c == '$')) {
                return false;
            }
        }
        return true;
    }

    private static boolean containsNonAscii(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) > 0x7F) {
                return true;
            }
        }
        return false;
    }

    private static String resolveLaunchClass(PackageManager pm, String pkg) {
        try {
            Intent launch = pm.getLaunchIntentForPackage(pkg);
            if (launch == null || launch.getComponent() == null) {
                return null;
            }
            return launch.getComponent().getClassName();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Set<String> queryInputMethodPackages(Context context) {
        Set<String> out = new HashSet<>();
        try {
            InputMethodManager imm = (InputMethodManager) context.getSystemService(
                    Context.INPUT_METHOD_SERVICE);
            if (imm != null) {
                List<InputMethodInfo> list = imm.getInputMethodList();
                if (list != null) {
                    for (InputMethodInfo info : list) {
                        if (info != null && !TextUtils.isEmpty(info.getPackageName())) {
                            out.add(info.getPackageName());
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
            // Best effort; pure Robolectric or headless environments may have no IMM.
        }
        return out;
    }

    public static final Comparator<CarApp> LABEL_ORDER = new Comparator<CarApp>() {
        private final Collator collator = createCollator();

        @Override
        public int compare(CarApp a, CarApp b) {
            if (collator != null) {
                int byLabel = collator.compare(a.label, b.label);
                if (byLabel != 0) {
                    return byLabel;
                }
            }
            int byStr = a.label.compareToIgnoreCase(b.label);
            if (byStr != 0) {
                return byStr;
            }
            return a.pkg.compareTo(b.pkg);
        }
    };

    private static Collator createCollator() {
        try {
            Collator c = Collator.getInstance(Locale.CHINA);
            c.setStrength(Collator.PRIMARY);
            return c;
        } catch (Throwable t) {
            return null;
        }
    }
}
