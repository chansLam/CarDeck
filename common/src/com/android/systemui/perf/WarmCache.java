package com.android.systemui.perf;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Build;
import android.graphics.Point;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.WindowManager;

import com.android.systemui.ui.CarDeckSettings;
import com.android.systemui.ui.CarDeckTheme;
import com.android.systemui.ui.HomeMetrics;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * Persistent first-launch work for the launcher. Every operation is best effort and may be
 * skipped by callers when the cache is unavailable.
 */
public final class WarmCache {

    private static final String TAG = "CarDeck.WarmCache";
    private static final int IMAGE_MAGIC = 0x43574C31;
    private static final int IMAGE_HEADER_BYTES = 28;

    private static final Object WALLPAPER_LOCK = new Object();
    private static Bitmap sWallpaper;
    private static String sWallpaperKey;
    private static String sWallpaperLoadKey;

    private WarmCache() {
    }

    /** Starts all disk reads without waiting for the first frame. */
    public static void start(Context context) {
        if (context == null) {
            return;
        }
        final Context app = context.getApplicationContext() != null
                ? context.getApplicationContext() : context;
        try {
            HomeMetrics.preloadAsync(app);
        } catch (Throwable t) {
            Log.w(TAG, "metrics preload failed", t);
        }
        try {
            preloadWallpaperAsync(app);
        } catch (Throwable t) {
            Log.w(TAG, "wallpaper preload failed", t);
        }
        CarDeckBgPool.execute(new Runnable() {
            @Override
            public void run() {
                Log.i(TAG, "fast_path=" + isWarmDone(app));
            }
        });
    }

    /** Returns whether the current APK build has completed the first-frame warm pass. */
    public static boolean isWarmDone(Context context) {
        try {
            DiskCacheStore store = new DiskCacheStore(context, "warmcache/marker");
            byte[] data = store.get(markerKey());
            if (data == null) {
                return false;
            }
            String value = new String(data, "UTF-8").trim();
            return Build.FINGERPRINT.equals(value);
        } catch (Throwable t) {
            return false;
        }
    }

    /** Marks the first complete launcher warm pass after classes and the catalog are ready. */
    public static void completeAfterCatalog(final Context context) {
        if (context == null || isWarmDone(context)) {
            return;
        }
        final Context app = context.getApplicationContext() != null
                ? context.getApplicationContext() : context;
        CarDeckBgPool.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    prewarmClasses(app);
                    byte[] marker = Build.FINGERPRINT.getBytes("UTF-8");
                    new DiskCacheStore(app, "warmcache/marker").put(markerKey(), marker);
                    Log.i(TAG, "warm_done fingerprint=" + Build.FINGERPRINT);
                } catch (Throwable t) {
                    Log.w(TAG, "warm completion failed, slow path remains available", t);
                }
            }
        });
    }

    /** The package receiver uses this to invalidate only the package catalog namespace. */
    public static void invalidateCatalog(Context context, String reason) {
        try {
            new DiskCacheStore(context, "warmcache/catalog").clear();
            Log.i(TAG, "catalog invalidated reason=" + reason);
        } catch (Throwable t) {
            Log.w(TAG, "catalog invalidation failed reason=" + reason, t);
        }
    }

    /** Invalidates wallpaper and palette files when a selected background changes. */
    public static void invalidateWallpaper(Context context, String reason) {
        try {
            new DiskCacheStore(context, "warmcache/wallpaper").clear();
            synchronized (WALLPAPER_LOCK) {
                recycleWallpaperLocked();
                sWallpaperKey = null;
                sWallpaperLoadKey = null;
            }
            Log.i(TAG, "wallpaper invalidated reason=" + reason);
        } catch (Throwable t) {
            Log.w(TAG, "wallpaper invalidation failed reason=" + reason, t);
        }
    }

    /** Invalidates the metrics namespace. The next application of settings recomputes values. */
    public static void invalidateMetrics(Context context, String reason) {
        try {
            new DiskCacheStore(context, "warmcache/metrics").clear();
            HomeMetrics.clearPreloadForTest();
            Log.i(TAG, "metrics invalidated reason=" + reason);
        } catch (Throwable t) {
            Log.w(TAG, "metrics invalidation failed reason=" + reason, t);
        }
    }

    /** Computes a stable key for a pre-scaled wallpaper. */
    public static String wallpaperKey(CarDeckTheme.Palette palette, int width, int height,
                                      String source, String path) {
        long sourceLength = sourceFileLength(source, path);
        return "wallpaper|" + palette.themeId + "|" + (palette.night ? 1 : 0)
                + "|" + width + "x" + height + "|" + safe(source) + "|" + safe(path)
                + "|" + sourceLength;
    }

    /** Reads a pre-scaled wallpaper that was loaded by the background preloader. */
    public static Bitmap takePreloadedWallpaper(CarDeckTheme.Palette palette, int width, int height,
                                                String source, String path) {
        String key = wallpaperKey(palette, width, height, source, path);
        synchronized (WALLPAPER_LOCK) {
            if (!key.equals(sWallpaperKey) || sWallpaper == null || sWallpaper.isRecycled()) {
                return null;
            }
            Bitmap result = sWallpaper;
            sWallpaper = null;
            sWallpaperKey = null;
            return result;
        }
    }

    /** Loads the current wallpaper cache on a worker. A cache miss does not perform any build. */
    public static void preloadWallpaperAsync(final Context context) {
        if (context == null) {
            return;
        }
        final Context app = context.getApplicationContext() != null
                ? context.getApplicationContext() : context;
        CarDeckBgPool.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    DisplayMetrics dm = app.getResources().getDisplayMetrics();
                    Point real = new Point();
                    try {
                        WindowManager wm = (WindowManager) app.getSystemService(Context.WINDOW_SERVICE);
                        if (wm != null && wm.getDefaultDisplay() != null) {
                            wm.getDefaultDisplay().getRealSize(real);
                        }
                    } catch (Throwable ignored) {
                    }
                    int width = real.x > 0 ? real.x : Math.max(1, dm.widthPixels);
                    int height = real.y > 0 ? real.y : Math.max(1, dm.heightPixels);
                    CarDeckTheme.Palette palette = CarDeckTheme.current(app);
                    String source = CarDeckSettings.getBgSource(app, palette.themeId);
                    String path = CarDeckSettings.getEffectiveBgPath(app, palette.themeId);
                    loadWallpaperIntoMemory(app, palette, width, height, source, path);
                } catch (Throwable t) {
                    Log.w(TAG, "wallpaper disk read failed", t);
                }
            }
        });
    }

    /** Persists a completed composite and its palette without blocking the drawing thread. */
    public static void persistWallpaperAsync(final Context context, final Bitmap bitmap,
                                             final CarDeckTheme.Palette palette, final int width,
                                             final int height, final String source,
                                             final String path) {
        if (context == null || bitmap == null || palette == null || bitmap.isRecycled()
                || width <= 0 || height <= 0) {
            return;
        }
        final Context app = context.getApplicationContext() != null
                ? context.getApplicationContext() : context;
        final Bitmap sourceBitmap = bitmap;
        CarDeckBgPool.execute(new Runnable() {
            @Override
            public void run() {
                Bitmap copy = null;
                try {
                    if (sourceBitmap.isRecycled()) {
                        return;
                    }
                    copy = sourceBitmap.copy(Bitmap.Config.RGB_565, false);
                    if (copy == null || copy.isRecycled()) {
                        return;
                    }
                    ByteArrayOutputStream bytes = new ByteArrayOutputStream(256 * 1024);
                    DataOutputStream out = new DataOutputStream(bytes);
                    out.writeInt(IMAGE_MAGIC);
                    out.writeInt(width);
                    out.writeInt(height);
                    out.writeLong(sourceFileLength(source, path));
                    out.writeInt(palette.themeId);
                    out.writeInt(palette.night ? 1 : 0);
                    copy.compress(Bitmap.CompressFormat.PNG, 100, out);
                    out.close();
                    new DiskCacheStore(app, "warmcache/wallpaper", 8L * 1024L * 1024L,
                            16L * 1024L * 1024L).put(
                            wallpaperKey(palette, width, height, source, path), bytes.toByteArray());
                    String paletteText = paletteText(palette, width, height);
                    new DiskCacheStore(app, "warmcache/wallpaper").put(
                            "palette|" + palette.themeId + "|" + (palette.night ? 1 : 0),
                            paletteText.getBytes("UTF-8"));
                } catch (Throwable t) {
                    Log.w(TAG, "wallpaper disk write failed", t);
                } finally {
                    try {
                        if (copy != null) {
                            copy.recycle();
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
        });
    }

    private static void loadWallpaperIntoMemory(Context context, CarDeckTheme.Palette palette,
                                                int width, int height, String source, String path) {
        String key = wallpaperKey(palette, width, height, source, path);
        synchronized (WALLPAPER_LOCK) {
            if (key.equals(sWallpaperLoadKey) || key.equals(sWallpaperKey)) {
                return;
            }
            sWallpaperLoadKey = key;
        }
        Bitmap decoded = null;
        try {
            byte[] bytes = new DiskCacheStore(context, "warmcache/wallpaper",
                    8L * 1024L * 1024L, 16L * 1024L * 1024L).get(key);
            if (bytes != null && bytes.length > IMAGE_HEADER_BYTES) {
                DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes));
                int magic = in.readInt();
                int storedWidth = in.readInt();
                int storedHeight = in.readInt();
                long storedLength = in.readLong();
                int storedTheme = in.readInt();
                int storedNight = in.readInt();
                if (magic == IMAGE_MAGIC && storedWidth == width && storedHeight == height
                        && storedLength == sourceFileLength(source, path)
                        && storedTheme == palette.themeId
                        && storedNight == (palette.night ? 1 : 0)) {
                    ByteArrayInputStream image = new ByteArrayInputStream(
                            bytes, IMAGE_HEADER_BYTES, bytes.length - IMAGE_HEADER_BYTES);
                    // persistWallpaperAsync stores an opaque RGB_565 composite. Restore that
                    // format instead of expanding it to ARGB_8888 during cold-start preload.
                    BitmapFactory.Options options = new BitmapFactory.Options();
                    options.inPreferredConfig = Bitmap.Config.RGB_565;
                    decoded = BitmapFactory.decodeStream(image, null, options);
                    image.close();
                }
                in.close();
            }
        } catch (Throwable t) {
            Log.w(TAG, "wallpaper cache decode failed", t);
        }
        synchronized (WALLPAPER_LOCK) {
            sWallpaperLoadKey = null;
            if (decoded != null && !decoded.isRecycled()) {
                recycleWallpaperLocked();
                sWallpaper = decoded;
                sWallpaperKey = key;
                Log.i(TAG, "wallpaper cache hit " + width + "x" + height
                        + " bytes=" + decoded.getRowBytes() * decoded.getHeight());
            }
        }
    }

    private static void prewarmClasses(Context context) {
        String key = "classes|" + Build.FINGERPRINT;
        DiskCacheStore store = new DiskCacheStore(context, "warmcache/prewarm");
        if (store.contains(key)) {
            return;
        }
        ArrayList<String> names = new ArrayList<String>();
        String[] roots = {
                "com.android.systemui.launcher.home.DesktopView",
                "com.android.systemui.launcher.home.WidgetsPage",
                "com.android.systemui.launcher.home.GridPage",
                "com.android.systemui.launcher.home.AppCell",
                "com.android.systemui.ui.GlassSurface",
                "com.android.systemui.launcher.HomeActivity"
        };
        for (String root : roots) {
            warmClassTree(root, names);
        }
        StringBuilder out = new StringBuilder();
        for (String name : names) {
            if (out.length() > 0) {
                out.append('\n');
            }
            out.append(name);
        }
        try {
            store.put(key, out.toString().getBytes("UTF-8"));
        } catch (Throwable t) {
            Log.w(TAG, "class prewarm record failed", t);
        }
        Log.i(TAG, "class prewarm count=" + names.size());
    }

    private static void warmClassTree(String name, List<String> names) {
        try {
            Class<?> type = Class.forName(name);
            if (!names.contains(name)) {
                names.add(name);
            }
            Class<?>[] nested = type.getDeclaredClasses();
            if (nested != null) {
                for (Class<?> child : nested) {
                    if (child != null) {
                        warmClassTree(child.getName(), names);
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "class prewarm skipped " + name + ": " + t);
        }
    }

    private static String markerKey() {
        return "warm_done|" + Build.FINGERPRINT;
    }

    private static long sourceFileLength(String source, String path) {
        if (path == null || path.length() == 0 || CarDeckSettings.BG_DEFAULT.equals(source)) {
            return 0L;
        }
        try {
            return new File(path).isFile() ? new File(path).length() : 0L;
        } catch (Throwable ignored) {
            return 0L;
        }
    }

    private static String paletteText(CarDeckTheme.Palette p, int width, int height) {
        return p.themeId + "|" + (p.night ? 1 : 0) + "|" + width + "|" + height
                + "|" + p.glassTint + "|" + p.cardFill + "|" + p.cardStroke
                + "|" + p.accent + "|" + p.accentBright + "|" + p.textPrimary
                + "|" + p.textSecondary + "|" + p.textMuted;
    }

    private static String safe(String value) {
        return value == null ? "" : value;
    }

    private static void recycleWallpaperLocked() {
        if (sWallpaper != null) {
            try {
                if (!sWallpaper.isRecycled()) {
                    sWallpaper.recycle();
                }
            } catch (Throwable ignored) {
            }
            sWallpaper = null;
        }
    }
}
