package com.android.systemui.ui;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Point;
import android.graphics.Shader;
import android.util.Log;
import android.view.WindowManager;

/**
 * API 19 compatible, pure-Java frosted-glass backdrop blur engine for CarDeck.
 *
 * <p>Uses Mario Klingemann's O(W*H) integer StackBlur over a downscaled {@code 240x90}
 * {@code ARGB_8888} representation of the active wallpaper (~86 KB RAM, ~2-4 ms on CPU, zero
 * RenderScript, zero per-frame allocations). Every {@link GlassSurface} maps this shared blurred
 * bitmap into its exact on-screen coordinates via a per-drawable {@link android.graphics.BitmapShader}
 * with bilinear filtering ({@link Paint#FILTER_BITMAP_FLAG}), producing authentic iOS-style
 * frosted glass across the launcher, settings center, and SystemUI overlays.
 */
public final class BackdropBlur {

    private static final String TAG = "CarDeck.BackdropBlur";

    /** Downscaled blur buffer dimensions (1/8 of 1920x720 = 16:6 aspect, ~86 KB ARGB_8888). */
    public static final int BLUR_WIDTH = 240;
    public static final int BLUR_HEIGHT = 90;
    /** Default StackBlur radius on the 240x90 buffer (~72 px effective screen-space blur). */
    public static final int DEFAULT_BLUR_RADIUS = 9;
    /** Default physical screen dimensions for coordinate mapping. */
    public static final int DEFAULT_SCREEN_WIDTH = 1920;
    public static final int DEFAULT_SCREEN_HEIGHT = 720;

    /** Readability veil matching WallpaperView (day white 8%, night black 18%). */
    public static final int VEIL_DAY = Color.argb(Math.round(0.08f * 255f), 255, 255, 255);
    public static final int VEIL_NIGHT = Color.argb(Math.round(0.18f * 255f), 0, 0, 0);

    private static final Object LOCK = new Object();
    private static final int BLUR_LRU_MAX = 4;
    private static final java.util.LinkedHashMap<String, Bitmap> sBlurLru =
            new java.util.LinkedHashMap<String, Bitmap>(6, 0.75f, true);
    private static volatile Bitmap sBlurredBitmap;
    private static volatile String sCacheKey = "";
    private static volatile int sVersion = 0;
    private static volatile int sScreenWidth = DEFAULT_SCREEN_WIDTH;
    private static volatile int sScreenHeight = DEFAULT_SCREEN_HEIGHT;
    private static volatile int sCachedDisplayW;
    private static volatile int sCachedDisplayH;
    private static final android.os.Handler MAIN_HANDLER =
            new android.os.Handler(android.os.Looper.getMainLooper());
    private static final java.util.concurrent.Executor BLUR_EXEC =
            com.android.systemui.perf.CarDeckBgPool.newSerialExecutor();

    /** Active preview-stage backdrop override (main thread during DesktopPreviewView draw). */
    private static Bitmap sPreviewBitmap;
    private static int sPreviewVersion = 0;
    private static android.view.View sPreviewRoot;
    private static int sPreviewWidth = DEFAULT_SCREEN_WIDTH;
    private static int sPreviewHeight = DEFAULT_SCREEN_HEIGHT;

    private BackdropBlur() {
    }

    /**
     * Pushes a temporary backdrop blur context while a scaled live preview renders its virtual
     * {@code virtualW x virtualH} stage, so {@link GlassSurface} cards inside the preview sample
     * the previewed wallpaper in virtual coordinates without touching global backdrop state.
     */
    public static void pushPreviewBackdrop(Bitmap blurred, int version,
                                           android.view.View stageRoot,
                                           int virtualW, int virtualH) {
        sPreviewBitmap = blurred;
        sPreviewVersion = version;
        sPreviewRoot = stageRoot;
        sPreviewWidth = virtualW > 0 ? virtualW : DEFAULT_SCREEN_WIDTH;
        sPreviewHeight = virtualH > 0 ? virtualH : DEFAULT_SCREEN_HEIGHT;
    }

    /** Pops the temporary preview backdrop context after the preview finishes drawing. */
    public static void popPreviewBackdrop() {
        sPreviewBitmap = null;
        sPreviewRoot = null;
    }

    static boolean isPreviewBackdropActive() {
        return sPreviewBitmap != null && !sPreviewBitmap.isRecycled() && sPreviewRoot != null;
    }

    static Bitmap getPreviewBitmap() {
        return sPreviewBitmap;
    }

    static int getPreviewVersion() {
        return sPreviewVersion;
    }

    static android.view.View getPreviewRoot() {
        return sPreviewRoot;
    }

    static int getPreviewWidth() {
        return sPreviewWidth;
    }

    static int getPreviewHeight() {
        return sPreviewHeight;
    }

    /** Returns the current shared blurred wallpaper bitmap, or {@code null} if not initialized. */
    public static Bitmap getBitmap() {
        return sBlurredBitmap;
    }

    /** Monotonic version incremented whenever the cached blurred bitmap changes. */
    public static int getVersion() {
        return sVersion;
    }

    public static int getScreenWidth() {
        return sScreenWidth;
    }

    public static int getScreenHeight() {
        return sScreenHeight;
    }

    /** Resets the static blur cache (unit tests). */
    public static void clearForTest() {
        synchronized (LOCK) {
            sBlurLru.clear();
            sBlurredBitmap = null;
            sCacheKey = "";
            sVersion++;
            sScreenWidth = DEFAULT_SCREEN_WIDTH;
            sScreenHeight = DEFAULT_SCREEN_HEIGHT;
        }
    }

    private static Bitmap lookupLru(String key) {
        synchronized (LOCK) {
            Bitmap hit = sBlurLru.get(key);
            if (hit != null && !hit.isRecycled()) {
                return hit;
            }
            if (hit != null) {
                sBlurLru.remove(key);
            }
            return null;
        }
    }

    /**
     * Ensures the shared blurred wallpaper backdrop matches the active theme and background source
     * stored in {@link CarDeckSettings}. Safe to call from any process ({@code :launcher},
     * {@code :softsettings}, {@code :systemui}); returns immediately on cache hit.
     */
    public static boolean ensureWallpaperBlur(Context context, CarDeckTheme.Palette palette) {
        if (context == null || palette == null) {
            return false;
        }
        String source = CarDeckSettings.getBgSource(context, palette.themeId);
        String path = CarDeckSettings.getEffectiveBgPath(context, palette.themeId);
        int[] screen = resolveScreenSize(context);
        String key = buildKey(palette.themeId, palette.night, source, path, screen[0], screen[1]);
        if (key.equals(sCacheKey) && sBlurredBitmap != null && !sBlurredBitmap.isRecycled()) {
            return false;
        }
        Bitmap lruHit = lookupLru(key);
        if (lruHit != null) {
            return commit(key, lruHit, screen[0], screen[1]);
        }

        long startMs = android.os.SystemClock.uptimeMillis();
        Bitmap blurred = null;
        int veilColor = palette.night ? VEIL_NIGHT : VEIL_DAY;
        if (!CarDeckSettings.BG_DEFAULT.equals(source) && path != null && !path.isEmpty()) {
            Bitmap decoded = decodeSmallWallpaper(path, BLUR_WIDTH * 2, BLUR_HEIGHT * 2);
            if (decoded != null) {
                try {
                    blurred = createBlurredCopy(decoded, BLUR_WIDTH, BLUR_HEIGHT,
                            DEFAULT_BLUR_RADIUS, veilColor);
                } finally {
                    try {
                        decoded.recycle();
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
        if (blurred == null) {
            blurred = renderProceduralBlurred(palette, BLUR_WIDTH, BLUR_HEIGHT, DEFAULT_BLUR_RADIUS);
        }
        boolean committed = commit(key, blurred, screen[0], screen[1]);
        if (committed) {
            long elapsedMs = Math.max(0L, android.os.SystemClock.uptimeMillis() - startMs);
            int bytes = blurred != null ? blurred.getRowBytes() * blurred.getHeight() : 0;
            Log.i(TAG, "PERF.blur.build=" + elapsedMs + "ms MEM.blur.bytes=" + bytes
                    + " source=" + source);
        }
        return committed;
    }

    /**
     * Offloads {@link #ensureWallpaperBlur(Context, CarDeckTheme.Palette)} to {@code CarDeckBgPool}
     * so UI-thread callers never stall on disk decode or StackBlur, then runs {@code onUpdated}
     * on the main thread if the backdrop changed.
     */
    public static void ensureWallpaperBlurAsync(Context context,
                                                final CarDeckTheme.Palette palette,
                                                final Runnable onUpdated) {
        if (context == null || palette == null) {
            return;
        }
        final Context app = context.getApplicationContext() != null
                ? context.getApplicationContext() : context;
        BLUR_EXEC.execute(new Runnable() {
            @Override
            public void run() {
                boolean changed = ensureWallpaperBlur(app, palette);
                if (changed && onUpdated != null) {
                    MAIN_HANDLER.post(onUpdated);
                }
            }
        });
    }

    /**
     * Updates the shared blurred backdrop directly from an already-decoded wallpaper bitmap
     * (avoids a second disk decode when called from {@code WallpaperView}).
     */
    public static boolean updateFromBitmap(int themeId, boolean night, String source, String path,
                                           Bitmap sourceBitmap, int screenW, int screenH) {
        if (sourceBitmap == null || sourceBitmap.isRecycled()) {
            return false;
        }
        int sw = screenW > 0 ? screenW : DEFAULT_SCREEN_WIDTH;
        int sh = screenH > 0 ? screenH : DEFAULT_SCREEN_HEIGHT;
        String key = buildKey(themeId, night, source, path, sw, sh);
        if (key.equals(sCacheKey) && sBlurredBitmap != null && !sBlurredBitmap.isRecycled()) {
            return false;
        }
        int veilColor = night ? VEIL_NIGHT : VEIL_DAY;
        Bitmap blurred = createBlurredCopy(sourceBitmap, BLUR_WIDTH, BLUR_HEIGHT,
                DEFAULT_BLUR_RADIUS, veilColor);
        return commit(key, blurred, sw, sh);
    }

    /**
     * Updates the shared blurred backdrop from a procedural {@link CarDeckTheme.Palette} wallpaper.
     */
    public static boolean updateFromProcedural(CarDeckTheme.Palette palette, int screenW, int screenH) {
        if (palette == null) {
            return false;
        }
        int sw = screenW > 0 ? screenW : DEFAULT_SCREEN_WIDTH;
        int sh = screenH > 0 ? screenH : DEFAULT_SCREEN_HEIGHT;
        String key = buildKey(palette.themeId, palette.night, CarDeckSettings.BG_DEFAULT, "", sw, sh);
        if (key.equals(sCacheKey) && sBlurredBitmap != null && !sBlurredBitmap.isRecycled()) {
            return false;
        }
        Bitmap lruHit = lookupLru(key);
        if (lruHit != null) {
            return commit(key, lruHit, sw, sh);
        }
        Bitmap blurred = renderProceduralBlurred(palette, BLUR_WIDTH, BLUR_HEIGHT, DEFAULT_BLUR_RADIUS);
        return commit(key, blurred, sw, sh);
    }

    private static boolean commit(String key, Bitmap blurred, int screenW, int screenH) {
        if (blurred == null || blurred.isRecycled()) {
            return false;
        }
        synchronized (LOCK) {
            sBlurLru.put(key, blurred);
            while (sBlurLru.size() > BLUR_LRU_MAX) {
                java.util.Iterator<java.util.Map.Entry<String, Bitmap>> it = sBlurLru.entrySet().iterator();
                if (!it.hasNext()) break;
                java.util.Map.Entry<String, Bitmap> eldest = it.next();
                // Drop from LRU map without immediate recycle while UI BitmapShaders may draw it;
                // Dalvik GC reclaims once no Drawable holds the BitmapShader reference.
                if (eldest.getValue() != blurred) {
                    it.remove();
                } else {
                    break;
                }
            }
            sBlurredBitmap = blurred;
            sCacheKey = key;
            sScreenWidth = screenW > 0 ? screenW : DEFAULT_SCREEN_WIDTH;
            sScreenHeight = screenH > 0 ? screenH : DEFAULT_SCREEN_HEIGHT;
            sVersion++;
        }
        return true;
    }

    private static String buildKey(int themeId, boolean night, String source, String path,
                                   int screenW, int screenH) {
        return themeId + "|" + (night ? 'N' : 'D') + "|"
                + CarDeckSettings.normalizeBgSource(source) + "|"
                + (path == null ? "" : path.trim()) + "|"
                + screenW + "x" + screenH;
    }

    /**
     * Creates a center-cropped {@code targetW x targetH} ARGB_8888 copy of {@code src}, optionally
     * applies a readability veil, and runs fast O(W*H) StackBlur with {@code radius}.
     */
    public static Bitmap createBlurredCopy(Bitmap src, int targetW, int targetH,
                                           int radius, int veilColor) {
        if (src == null || src.isRecycled() || targetW <= 0 || targetH <= 0) {
            return null;
        }
        try {
            Bitmap out = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(out);
            Paint p = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
            int bw = src.getWidth();
            int bh = src.getHeight();
            if (bw > 0 && bh > 0) {
                float scale = Math.max((float) targetW / bw, (float) targetH / bh);
                float dx = (targetW - bw * scale) * 0.5f;
                float dy = (targetH - bh * scale) * 0.5f;
                Matrix m = new Matrix();
                m.setScale(scale, scale);
                m.postTranslate(dx, dy);
                c.drawBitmap(src, m, p);
            }
            if (Color.alpha(veilColor) > 0) {
                c.drawColor(veilColor);
            }
            if (radius >= 1) {
                stackBlurInPlace(out, radius);
            }
            return out;
        } catch (Throwable t) {
            Log.w(TAG, "createBlurredCopy failed: " + t);
            return null;
        }
    }

    /** Renders the procedural theme wallpaper at {@code targetW x targetH} and blurs it. */
    public static Bitmap renderProceduralBlurred(CarDeckTheme.Palette palette,
                                                 int targetW, int targetH, int radius) {
        if (palette == null || targetW <= 0 || targetH <= 0) {
            return null;
        }
        try {
            // Backdrop is theme-only (always the night composite), so glass cards must blur that
            // same surface; blurring the day-light gradient made day cards read as flat opaque grey.
            CarDeckTheme.Palette bg = palette.night
                    ? palette : CarDeckTheme.palette(palette.themeId, true);
            Bitmap out = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(out);
            drawProceduralWallpaper(c, targetW, targetH, bg);
            if (radius >= 1) {
                stackBlurInPlace(out, radius);
            }
            return out;
        } catch (Throwable t) {
            Log.w(TAG, "renderProceduralBlurred failed: " + t);
            return null;
        }
    }

    /**
     * Draws the CarDeck theme gradient wallpaper (matching {@code WallpaperView}) in a single pass
     * via {@link com.android.systemui.core.ui.ThemeGradient#shader(int, int)}.
     */
    public static void drawProceduralWallpaper(Canvas canvas, int vw, int vh, CarDeckTheme.Palette p) {
        if (canvas == null || p == null || p.gradient == null || vw <= 0 || vh <= 0) {
            return;
        }
        Shader shader = p.gradient.shader(vw, vh);
        if (shader == null) {
            return;
        }
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.DITHER_FLAG);
        paint.setShader(shader);
        canvas.drawRect(0f, 0f, vw, vh, paint);
    }

    /**
     * Pure-Java O(W*H) integer StackBlur (Mario Klingemann algorithm). Operates in place on a
     * mutable {@code ARGB_8888} bitmap; strictly API 19 compatible with zero native/RenderScript
     * dependencies.
     */
    public static void stackBlurInPlace(Bitmap bitmap, int radius) {
        if (bitmap == null || bitmap.isRecycled() || !bitmap.isMutable() || radius < 1) {
            return;
        }
        int w = bitmap.getWidth();
        int h = bitmap.getHeight();
        if (w < 2 || h < 2) {
            return;
        }
        int r = Math.min(radius, 48);

        int[] pix = new int[w * h];
        bitmap.getPixels(pix, 0, w, 0, 0, w, h);

        int wm = w - 1;
        int hm = h - 1;
        int wh = w * h;
        int div = r + r + 1;

        int[] rArr = new int[wh];
        int[] gArr = new int[wh];
        int[] bArr = new int[wh];
        int rsum, gsum, bsum, x, y, i, p, yp, yi, yw;
        int[] vmin = new int[Math.max(w, h)];

        int divsum = (div + 1) >> 1;
        divsum *= divsum;
        int[] dv = new int[256 * divsum];
        for (i = 0; i < 256 * divsum; i++) {
            dv[i] = i / divsum;
        }

        yw = yi = 0;

        int[][] stack = new int[div][3];
        int stackpointer;
        int stackstart;
        int[] sir;
        int rbs;
        int r1 = r + 1;
        int routsum, goutsum, boutsum;
        int rinsum, ginsum, binsum;

        // Horizontal pass
        for (y = 0; y < h; y++) {
            rinsum = ginsum = binsum = routsum = goutsum = boutsum = rsum = gsum = bsum = 0;
            for (i = -r; i <= r; i++) {
                p = pix[yi + Math.min(wm, Math.max(i, 0))];
                sir = stack[i + r];
                sir[0] = (p & 0xff0000) >> 16;
                sir[1] = (p & 0x00ff00) >> 8;
                sir[2] = (p & 0x0000ff);
                rbs = r1 - Math.abs(i);
                rsum += sir[0] * rbs;
                gsum += sir[1] * rbs;
                bsum += sir[2] * rbs;
                if (i > 0) {
                    rinsum += sir[0];
                    ginsum += sir[1];
                    binsum += sir[2];
                } else {
                    routsum += sir[0];
                    goutsum += sir[1];
                    boutsum += sir[2];
                }
            }
            stackpointer = r;

            for (x = 0; x < w; x++) {
                rArr[yi] = dv[rsum];
                gArr[yi] = dv[gsum];
                bArr[yi] = dv[bsum];

                rsum -= routsum;
                gsum -= goutsum;
                bsum -= boutsum;

                stackstart = stackpointer - r + div;
                sir = stack[stackstart % div];

                routsum -= sir[0];
                goutsum -= sir[1];
                boutsum -= sir[2];

                if (y == 0) {
                    vmin[x] = Math.min(x + r + 1, wm);
                }
                p = pix[yw + vmin[x]];

                sir[0] = (p & 0xff0000) >> 16;
                sir[1] = (p & 0x00ff00) >> 8;
                sir[2] = (p & 0x0000ff);

                rinsum += sir[0];
                ginsum += sir[1];
                binsum += sir[2];

                rsum += rinsum;
                gsum += ginsum;
                bsum += binsum;

                stackpointer = (stackpointer + 1) % div;
                sir = stack[stackpointer % div];

                routsum += sir[0];
                goutsum += sir[1];
                boutsum += sir[2];

                rinsum -= sir[0];
                ginsum -= sir[1];
                binsum -= sir[2];

                yi++;
            }
            yw += w;
        }

        // Vertical pass
        for (x = 0; x < w; x++) {
            rinsum = ginsum = binsum = routsum = goutsum = boutsum = rsum = gsum = bsum = 0;
            yp = -r * w;
            for (i = -r; i <= r; i++) {
                yi = Math.max(0, yp) + x;

                sir = stack[i + r];
                sir[0] = rArr[yi];
                sir[1] = gArr[yi];
                sir[2] = bArr[yi];

                rbs = r1 - Math.abs(i);
                rsum += rArr[yi] * rbs;
                gsum += gArr[yi] * rbs;
                bsum += bArr[yi] * rbs;

                if (i > 0) {
                    rinsum += sir[0];
                    ginsum += sir[1];
                    binsum += sir[2];
                } else {
                    routsum += sir[0];
                    goutsum += sir[1];
                    boutsum += sir[2];
                }

                if (i < hm) {
                    yp += w;
                }
            }
            yi = x;
            stackpointer = r;
            for (y = 0; y < h; y++) {
                pix[yi] = (0xff000000 & pix[yi]) | (dv[rsum] << 16) | (dv[gsum] << 8) | dv[bsum];

                rsum -= routsum;
                gsum -= goutsum;
                bsum -= boutsum;

                stackstart = stackpointer - r + div;
                sir = stack[stackstart % div];

                routsum -= sir[0];
                goutsum -= sir[1];
                boutsum -= sir[2];

                if (x == 0) {
                    vmin[y] = Math.min(y + r1, hm) * w;
                }
                p = x + vmin[y];

                sir[0] = rArr[p];
                sir[1] = gArr[p];
                sir[2] = bArr[p];

                rinsum += sir[0];
                ginsum += sir[1];
                binsum += sir[2];

                rsum += rinsum;
                gsum += ginsum;
                bsum += binsum;

                stackpointer = (stackpointer + 1) % div;
                sir = stack[stackpointer];

                routsum += sir[0];
                goutsum += sir[1];
                boutsum += sir[2];

                rinsum -= sir[0];
                ginsum -= sir[1];
                binsum -= sir[2];

                yi += w;
            }
        }

        bitmap.setPixels(pix, 0, w, 0, 0, w, h);
    }

    private static Bitmap decodeSmallWallpaper(String path, int reqW, int reqH) {
        return com.android.systemui.core.ui.CarDeckBitmapUtils.decodeSampledFile(
                path, reqW, reqH, Bitmap.Config.RGB_565, false);
    }

    private static int[] resolveScreenSize(Context context) {
        int cw = sCachedDisplayW;
        int ch = sCachedDisplayH;
        if (cw > 0 && ch > 0) {
            return new int[]{cw, ch};
        }
        try {
            WindowManager wm = (WindowManager) context.getSystemService(Context.WINDOW_SERVICE);
            if (wm != null && wm.getDefaultDisplay() != null) {
                Point pt = new Point();
                wm.getDefaultDisplay().getRealSize(pt);
                if (pt.x > 0 && pt.y > 0) {
                    sCachedDisplayW = pt.x;
                    sCachedDisplayH = pt.y;
                    return new int[]{pt.x, pt.y};
                }
            }
        } catch (Throwable ignored) {
        }
        return new int[]{DEFAULT_SCREEN_WIDTH, DEFAULT_SCREEN_HEIGHT};
    }
}
