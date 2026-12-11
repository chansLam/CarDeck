package com.android.systemui.ui;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.util.LruCache;
import android.util.SparseArray;

/**
 * Factory preset icons ship on a 136 px canvas with a wide transparent border (the classic-theme
 * art only covers about 72 of 136 px), while some installed apps load as small/rectangular bitmaps
 * under pinned 160 dpi density. Trimming empty margins and normalizing onto a uniform
 * {@link HomeMetrics#ICON_SIZE} square canvas keeps every tile on the desktop the same visual size.
 */
public final class IconTrimmer {

    private static final SparseArray<Bitmap> CACHE = new SparseArray<Bitmap>();
    /**
     * Bounded memory cache keyed by {@code pkg + ":" + targetPx} so installed-app icons are never
     * re-decoded or pixel-trimmed during desktop scrolling or resume refreshes (4 MB cap for KitKat).
     */
    private static final int ICON_CACHE_MAX_BYTES = 4 * 1024 * 1024;
    private static final LruCache<String, Bitmap> APP_ICON_CACHE = new LruCache<String, Bitmap>(ICON_CACHE_MAX_BYTES) {
        @Override
        protected int sizeOf(String key, Bitmap value) {
            if (value == null) return 0;
            return value.getRowBytes() * value.getHeight();
        }
    };

    /** Above this coverage and already near target size, no crop/rescale is needed. */
    private static final float FULL_COVERAGE = 0.92f;
    /** Ignore near-transparent fringe pixels so a faint shadow pixel cannot lock a huge border. */
    private static final int ALPHA_THRESHOLD = 12;

    private IconTrimmer() {
    }

    public static Drawable preset(Context context, int resId) {
        return preset(context, resId, HomeMetrics.ICON_SIZE);
    }

    @SuppressWarnings("deprecation")
    public static Drawable preset(Context context, int resId, int targetPx) {
        if (context == null || targetPx <= 0) {
            return null;
        }
        int key = resId * 31 + targetPx;
        Bitmap cachedBmp;
        synchronized (CACHE) {
            cachedBmp = CACHE.get(key);
        }
        if (cachedBmp != null && !cachedBmp.isRecycled()) {
            BitmapDrawable d = new BitmapDrawable(context.getResources(), cachedBmp);
            d.setBounds(0, 0, targetPx, targetPx);
            return d;
        }
        Drawable raw;
        try {
            raw = context.getResources().getDrawable(resId);
        } catch (Throwable ignored) {
            return null;
        }
        Drawable result = normalize(context, raw, targetPx);
        if (result instanceof BitmapDrawable) {
            Bitmap bmp = ((BitmapDrawable) result).getBitmap();
            if (bmp != null && !bmp.isRecycled()) {
                synchronized (CACHE) {
                    CACHE.put(key, bmp);
                }
            }
        }
        return result;
    }

    /** Returns a cached normalized app icon for {@code cacheKey} (typically pkg or path) if present. */
    public static Drawable getCached(Context context, String cacheKey, int targetPx) {
        if (context == null || cacheKey == null || cacheKey.isEmpty() || targetPx <= 0) {
            return null;
        }
        Bitmap bmp = APP_ICON_CACHE.get(cacheKey + ":" + targetPx);
        if (bmp != null && !bmp.isRecycled()) {
            BitmapDrawable d = new BitmapDrawable(context.getResources(), bmp);
            d.setBounds(0, 0, targetPx, targetPx);
            return d;
        }
        return null;
    }

    /**
     * Normalizes {@code raw} and stores the resulting {@link Bitmap} under {@code cacheKey + ":" + targetPx}
     * so repeated binds/scrolls avoid re-decoding and pixel-scanning.
     */
    public static Drawable normalizeCached(Context context, String cacheKey, Drawable raw, int targetPx) {
        if (context == null || targetPx <= 0) {
            return raw;
        }
        Drawable hit = getCached(context, cacheKey, targetPx);
        if (hit != null) {
            return hit;
        }
        Drawable result = normalize(context, raw, targetPx);
        if (cacheKey != null && !cacheKey.isEmpty() && result instanceof BitmapDrawable) {
            Bitmap bmp = ((BitmapDrawable) result).getBitmap();
            if (bmp != null && !bmp.isRecycled()) {
                APP_ICON_CACHE.put(cacheKey + ":" + targetPx, bmp);
            }
        }
        return result;
    }

    /** Evicts cached icons for a specific package/key (e.g., when a custom icon override changes). */
    public static void evict(String cacheKey) {
        if (cacheKey == null || cacheKey.isEmpty()) return;
        String prefix = cacheKey + ":";
        for (String key : APP_ICON_CACHE.snapshot().keySet()) {
            if (key.startsWith(prefix)) {
                APP_ICON_CACHE.remove(key);
            }
        }
    }

    /** Returns current LruCache entry count (unit tests / diagnostics). */
    public static int getAppCacheSizeForTest() {
        return APP_ICON_CACHE.snapshot().size();
    }

    /**
     * Crops transparent padding and scales proportionally onto a {@code targetPx x targetPx}
     * square {@link BitmapDrawable} so every desktop icon matches {@link HomeMetrics#ICON_SIZE}.
     */
    public static Drawable normalize(Context context, Drawable raw, int targetPx) {
        if (raw == null || context == null || targetPx <= 0) {
            return raw;
        }
        try {
            return trimAndScale(context, raw, targetPx);
        } catch (Throwable ignored) {
            return raw;
        }
    }

    private static Drawable trimAndScale(Context context, Drawable raw, int targetPx) {
        int width = raw.getIntrinsicWidth();
        int height = raw.getIntrinsicHeight();
        if (width <= 0 || height <= 0) {
            return raw;
        }
        // Tag every bitmap with the panel density so the trimmer's px math stays 1:1 with the
        // drawable's intrinsic size regardless of the source asset's own density tag.
        int targetDensity = context.getResources().getDisplayMetrics().densityDpi;
        if (targetDensity <= 0) {
            targetDensity = 160;
        }
        Bitmap source = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        source.setDensity(targetDensity);
        Canvas canvas = new Canvas(source);
        raw.setBounds(0, 0, width, height);
        raw.draw(canvas);

        int minX = width;
        int minY = height;
        int maxX = -1;
        int maxY = -1;
        int[] row = new int[width];
        for (int y = 0; y < height; y++) {
            source.getPixels(row, 0, width, 0, y, width, 1);
            for (int x = 0; x < width; x++) {
                if ((row[x] >>> 24) > ALPHA_THRESHOLD) {
                    if (x < minX) {
                        minX = x;
                    }
                    if (x > maxX) {
                        maxX = x;
                    }
                    if (y < minY) {
                        minY = y;
                    }
                    if (y > maxY) {
                        maxY = y;
                    }
                }
            }
        }
        if (maxX < minX || maxY < minY) {
            source.recycle();
            return raw;
        }
        int artWidth = maxX - minX + 1;
        int artHeight = maxY - minY + 1;
        boolean fullCanvas = artWidth >= width * FULL_COVERAGE && artHeight >= height * FULL_COVERAGE;
        if (fullCanvas && width == targetPx && height == targetPx) {
            source.recycle();
            return raw;
        }

        // Scale the trimmed art proportionally to fill the targetPx square box while keeping its
        // aspect ratio (e.g. classic_icon_music's tall note stays unstretched, centered at 100px).
        float scale = Math.min((float) targetPx / artWidth, (float) targetPx / artHeight);
        int dstW = Math.max(1, Math.round(artWidth * scale));
        int dstH = Math.max(1, Math.round(artHeight * scale));
        int dx = (targetPx - dstW) / 2;
        int dy = (targetPx - dstH) / 2;

        Bitmap normalized = Bitmap.createBitmap(targetPx, targetPx, Bitmap.Config.ARGB_8888);
        normalized.setDensity(targetDensity);
        Canvas out = new Canvas(normalized);
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG | Paint.DITHER_FLAG);
        Rect src = new Rect(minX, minY, maxX + 1, maxY + 1);
        Rect dst = new Rect(dx, dy, dx + dstW, dy + dstH);
        out.drawBitmap(source, src, dst, paint);
        source.recycle();

        BitmapDrawable result = new BitmapDrawable(context.getResources(), normalized);
        result.setBounds(0, 0, targetPx, targetPx);
        return result;
    }
}
