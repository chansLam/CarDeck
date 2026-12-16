package com.android.systemui.ui;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.os.Handler;
import android.os.SystemClock;
import android.util.Log;
import android.view.View;

import com.android.systemui.Diag;
import com.android.systemui.core.ui.CarDeckBitmapUtils;
import com.android.systemui.core.ui.ThemeBackdrop;
import com.android.systemui.perf.CarDeckBgPool;
import com.android.systemui.perf.WarmCache;

import java.io.InputStream;
import java.util.concurrent.Executor;

/**
 * Atmospheric desktop background for CarDeck (API 19 compatible, zero RenderScript blur, zero
 * per-frame allocations in {@link #onDraw(Canvas)}).
 *
 * <p>Supports per-theme background sources:
 * <ul>
 *   <li>{@code default}: single-pass offscreen {@link ThemeBackdrop} RGB_565 composite
 *       ({@link com.android.systemui.core.ui.ThemeGradient} base + procedural perspective mesh +
 *       ambient light orbs + multi-stroke highlight filament + veil + 2.5% grain noise), drawn via
 *       one {@link BitmapShader} {@code drawRect} per frame; build failures fall back cleanly to
 *       pure {@link com.android.systemui.core.ui.ThemeGradient} rendering;</li>
 *   <li>{@code local} / {@code online}: sampled bitmap decoded to fit 1920x720, drawn with
 *       {@link BitmapShader} + CENTER_CROP matrix + theme readability veil (day white 8%, night
 *       black 18%) + 2.5% grain noise. Decode failures cleanly fall back to gradient rendering.</li>
 * </ul>
 */
public final class WallpaperView extends View {

    private static final String TAG = "CarDeck.Wallpaper";

    /** Subtle anti-banding grain opacity over the background gradients / bitmaps. */
    private static final float BG_NOISE_ALPHA = 0.025f;
    /** Enhanced frost grain opacity when full-screen frosted backdrop mode is enabled (Settings). */
    private static final float FROSTED_BG_NOISE_ALPHA = 0.052f;
    /** Readability veil over custom bitmap wallpapers: day white 12% mist (#11), night black 18%. */
    private static final int VEIL_DAY = Color.argb(Math.round(0.12f * 255f), 255, 255, 255);
    private static final int VEIL_NIGHT = Color.argb(Math.round(0.18f * 255f), 0, 0, 0);
    /** Day white mist veil (12%) layered over default backdrop when day mode is active (#11). */
    private static final int DAY_MIST_VEIL = Color.argb(Math.round(0.12f * 255f), 255, 255, 255);
    /** Ambient accent aura + corner vignette stops for gradient fallback (#10). */
    private static final float[] AMBIENT_AURA_STOPS = {0.0f, 0.50f, 1.0f};
    private static final float[] VIGNETTE_STOPS = {0.0f, 0.56f, 0.84f, 1.0f};
    private static final int[] VIGNETTE_COLORS = {0x00000000, 0x00000000, 0x2E000000, 0x59000000};
    /** Frosted veil for full-screen blurred backdrops (e.g. borderless SettingsActivity): dark glass veil in both modes so light ink stays crisp. */
    private static final int FROSTED_VEIL_DAY = 0x3D000000;
    private static final int FROSTED_VEIL_NIGHT = 0x3D000000;
    /**
     * Neutralizes the blurred wallpaper behind full-screen frosted backdrops: the component-library
     * grammar calls for a low-frequency neutral ambient haze, never a colourful wallpaper wash.
     */
    private static ColorMatrixColorFilter sFrostedNeutralFilter;

    /**
     * The procedural {@code default} backdrop is theme-only: it is always composited from the
     * night palette, so day and night share byte-identical background pixels. Day/night still
     * drives component ink (cards, text, status bar) and only re-tints the surface above it.
     */
    private static final boolean BACKDROP_ALWAYS_NIGHT = true;

    /**
     * Built-in desktop artwork that <em>replaces</em> the procedural {@code default} backdrop
     * (index == theme id: classic / sport / simple). Both day and night draw the same artwork;
     * day/night only changes component ink. Missing or undecodable artwork falls back to the
     * procedural {@link ThemeBackdrop} composite, then to the pure gradient.
     */
    private static final String[] THEME_ART_ASSETS = {
            "backdrops/classic.webp",
            "backdrops/sport.webp",
            "backdrops/simple.webp",
    };

    /** Readability veil painted over theme artwork (both modes) so cards/text keep contrast. */
    private static final int ART_VEIL = Color.argb(18, 0, 0, 0);   // ~7% black

    /**
     * One sample step below the 1920x720 panel. A full-size RGB_565 decode of a 2–3 MB
     * wallpaper took about 3.3 s on the i.MX6; the view scales this bitmap up.
     */
    private static final int TARGET_DECODE_W = 960;
    private static final int TARGET_DECODE_H = 360;
    /** Shared LRU cache for built-in backdrop artwork composites keyed by (themeId, vw, vh). */
    private static final Object ART_CACHE_LOCK = new Object();
    private static final int ART_CACHE_MAX_ENTRIES = 3;
    private static final java.util.LinkedHashMap<String, java.lang.ref.WeakReference<Bitmap>>
            sArtCompositeCache = new java.util.LinkedHashMap<String, java.lang.ref.WeakReference<Bitmap>>(
                    ART_CACHE_MAX_ENTRIES + 1, 0.75f, true);
    /** Strong LRU backing (max 2 entries, ~5.4MB total in RGB_565) to prevent churn on theme toggle. */
    private static final java.util.LinkedHashMap<String, Bitmap> sArtStrongLru =
            new java.util.LinkedHashMap<String, Bitmap>(3, 0.75f, true);
    private static final int ART_STRONG_MAX = 2;

    /** Shared serialized worker on {@link CarDeckBgPool} for async wallpaper decoding & BackdropBlur. */
    private static final Executor BG_WORKER = CarDeckBgPool.newSerialExecutor();
    private static final Handler MAIN_HANDLER =
            com.android.systemui.core.perf.MainThreadAndObservers.mainHandler();
    /** Global toggle for unit tests that need synchronous bitmap decoding. */
    private static volatile boolean sSyncDecodeForTest = false;
    private boolean mPausedForCarPlay;

    /** Pauses wallpaper composite rebuilds / invalidations while CarPlay video is playing (2.4). */
    public void setPausedForCarPlay(boolean paused) {
        if (mPausedForCarPlay == paused) {
            return;
        }
        mPausedForCarPlay = paused;
        if (!paused) {
            invalidate();
        }
    }

    public boolean isPausedForCarPlay() {
        return mPausedForCarPlay;
    }

    /** Enables/disables synchronous wallpaper decode for deterministic Robolectric tests. */
    public static void setSyncDecodeForTest(boolean sync) {
        sSyncDecodeForTest = sync;
    }

    private final Paint mBasePaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.DITHER_FLAG);
    private final Paint mAuraPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.DITHER_FLAG);
    private final Paint mVignettePaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.DITHER_FLAG);
    private final int[] mAuraColors = new int[3];
    private final Paint mNoisePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mBitmapPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG | Paint.DITHER_FLAG);
    private final Paint mVeilPaint = new Paint();
    private final Matrix mBitmapMatrix = new Matrix();

    /**
     * Single-pass composited wallpaper cache (procedural {@link ThemeBackdrop} RGB_565 composite
     * OR custom bitmap + readability veil + noise). Drawn in {@link #onDraw(Canvas)} via one
     * {@link BitmapShader} {@code drawRect} call.
     */
    private final Paint mCompositePaint = new Paint(Paint.DITHER_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Matrix mCompositeMatrix = new Matrix();
    private final ThemeBackdrop mBackdrop = new ThemeBackdrop();
    private Bitmap mCompositeBitmap;
    private BitmapShader mCompositeShader;
    private boolean mCompositeOwnedByBackdrop;
    private boolean mCompositeOwnedBySharedCache;
    private int mCompThemeId = Integer.MIN_VALUE;
    private boolean mCompNight;
    private boolean mCompHasBitmap;
    private String mCompBgSource = "";
    private String mCompBgPath = "";
    private int mCompW;
    private int mCompH;
    private long mLastRebuildMs = -1L;
    private boolean mCompositeBuildInFlight;
    private int mCompositeBuildGeneration;
    private int mDefaultBuildCount;
    private int mFallbackGradientCount;
    private boolean mFallbackGradientActive;

    private CarDeckTheme.Palette mPalette;
    private int mThemeId = -1;
    private boolean mNight;
    private int mLastW;
    private int mLastH;
    private boolean mNoiseBound;

    private String mBgSource = CarDeckSettings.BG_DEFAULT;
    private String mBgPath = "";
    private Bitmap mBgBitmap;
    private BitmapShader mBgShader;
    private int mLastBmpW;
    private int mLastBmpH;
    private int mDecodeGeneration;
    private boolean mFrostedBackdrop;
    private boolean mPreviewMode;
    private boolean mDiskCompositeReady;
    private final Paint mFrostedPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG | Paint.DITHER_FLAG);
    private final Matrix mFrostedMatrix = new Matrix();
    private BitmapShader mFrostedShader;
    private int mFrostedVersion = -1;
    private int mLastFrostedW;
    private int mLastFrostedH;

    /** Starts a disk read for the pre-scaled wallpaper without touching the first-frame thread. */
    public static void warm(Context context) {
        WarmCache.preloadWallpaperAsync(context);
    }

    /** Starts a disk read for the pre-scaled wallpaper without touching the first-frame thread. */
    public static void warmAsync(Context context) {
        WarmCache.preloadWallpaperAsync(context);
    }

    public WallpaperView(Context context) {
        super(context);
        setWillNotDraw(false);
        mNoisePaint.setAlpha(Math.round(BG_NOISE_ALPHA * 255f));
        mFrostedPaint.setColorFilter(frostedNeutralFilter());
        applyTheme(CarDeckTheme.current(context));
    }

    /** Desaturates the blurred backdrop to a near-monochrome haze, then dims it before the veil. */
    private static ColorMatrixColorFilter frostedNeutralFilter() {
        ColorMatrixColorFilter filter = sFrostedNeutralFilter;
        if (filter == null) {
            ColorMatrix cm = new ColorMatrix();
            cm.setSaturation(0.16f);
            cm.postConcat(new ColorMatrix(new float[] {
                    0.60f, 0f, 0f, 0f, 0f,
                    0f, 0.60f, 0f, 0f, 0f,
                    0f, 0f, 0.60f, 0f, 0f,
                    0f, 0f, 0f, 1f, 0f }));
            filter = new ColorMatrixColorFilter(cm);
            sFrostedNeutralFilter = filter;
        }
        return filter;
    }

    /**
     * Enables full-screen frosted-glass backdrop mode (renders the blurred wallpaper + milky frost
     * veil + tactile frost grain, ideal behind borderless screens such as {@code SettingsActivity}).
     */
    public void setFrostedBackdrop(boolean frosted) {
        if (mFrostedBackdrop == frosted) {
            return;
        }
        mFrostedBackdrop = frosted;
        mNoisePaint.setAlpha(Math.round((frosted ? FROSTED_BG_NOISE_ALPHA : BG_NOISE_ALPHA) * 255f));
        syncBackdropBlur();
        invalidate();
    }

    public boolean isFrostedBackdrop() {
        return mFrostedBackdrop;
    }

    /**
     * When {@code true}, this {@link WallpaperView} renders an isolated preview without modifying
     * the global {@link BackdropBlur} cache shared by live windows.
     */
    public void setPreviewMode(boolean previewMode) {
        mPreviewMode = previewMode;
    }

    /** Applies an explicit preview palette and background source/path without touching global blur. */
    public void applyPreview(CarDeckTheme.Palette palette, String source, String path) {
        if (palette == null) {
            return;
        }
        boolean paletteChanged = mPalette == null || mThemeId != palette.themeId || mNight != palette.night;
        if (paletteChanged) {
            if (mPalette != null && mPalette.gradient != null) {
                mPalette.gradient.clearCache();
            }
            mPalette = palette;
            mThemeId = palette.themeId;
            mNight = palette.night;
            mLastW = 0;
            mLastH = 0;
            mBasePaint.setShader(null);
            mAuraPaint.setShader(null);
            mVignettePaint.setShader(null);
            invalidateDefaultBackdropOnSwitch();
        }
        boolean bgChanged = applyBackgroundSourceInternal(source, path);
        if (!mPreviewMode) {
            syncBackdropBlur();
        }
        if (paletteChanged || bgChanged) {
            invalidate();
        }
    }

    /** Builds a downscaled StackBlurred bitmap matching this view's current palette/background. */
    public Bitmap buildBlurredSnapshot(int targetW, int targetH, int radius) {
        if (mPalette == null || targetW <= 0 || targetH <= 0) {
            return null;
        }
        if (mBgBitmap != null && !mBgBitmap.isRecycled()) {
            int veil = mPalette.night ? BackdropBlur.VEIL_NIGHT : BackdropBlur.VEIL_DAY;
            return BackdropBlur.createBlurredCopy(mBgBitmap, targetW, targetH, radius, veil);
        }
        return BackdropBlur.renderProceduralBlurred(mPalette, targetW, targetH, radius);
    }

    /**
     * Applies the theme palette and refreshes the per-theme background source from
     * {@code Settings.System} so desktop, settings, and previews stay in sync automatically.
     */
    public void applyTheme(CarDeckTheme.Palette palette) {
        if (palette == null) {
            return;
        }
        boolean paletteChanged = mPalette == null || mThemeId != palette.themeId || mNight != palette.night;
        if (paletteChanged) {
            if (mPalette != null && mPalette.gradient != null) {
                mPalette.gradient.clearCache();
            }
            mPalette = palette;
            mThemeId = palette.themeId;
            mNight = palette.night;
            mLastW = 0;
            mLastH = 0;
            mBasePaint.setShader(null);
            mAuraPaint.setShader(null);
            mVignettePaint.setShader(null);
            invalidateDefaultBackdropOnSwitch();
        }
        Context ctx = getContext();
        String source = CarDeckSettings.getBgSource(ctx, palette.themeId);
        String path = CarDeckSettings.getEffectiveBgPath(ctx, palette.themeId);
        boolean bgChanged = applyBackgroundSourceInternal(source, path);
        syncBackdropBlur();
        if (paletteChanged || bgChanged) {
            invalidate();
        }
    }

    /**
     * Explicitly sets the background source ({@code default/local/online}) and image file path.
     * Passing {@code default} or an unreadable path falls back to procedural rendering without crashing.
     */
    public void applyBackgroundSource(String source, String path) {
        if (applyBackgroundSourceInternal(source, path)) {
            syncBackdropBlur();
            invalidate();
        }
    }

    /** Returns the currently decoded custom wallpaper bitmap (or null in procedural mode). */
    public Bitmap getCurrentBitmap() {
        return (mBgBitmap != null && !mBgBitmap.isRecycled()) ? mBgBitmap : null;
    }

    private void syncBackdropBlur() {
        if (mPreviewMode || mPalette == null) {
            return;
        }
        final CarDeckTheme.Palette palette = mPalette;
        final String source = mBgSource;
        final String path = mBgPath;
        final Bitmap bmp = (mBgBitmap != null && !mBgBitmap.isRecycled()) ? mBgBitmap : null;
        final int sw = getWidth() > 0 ? getWidth() : BackdropBlur.DEFAULT_SCREEN_WIDTH;
        final int sh = getHeight() > 0 ? getHeight() : BackdropBlur.DEFAULT_SCREEN_HEIGHT;
        if (sSyncDecodeForTest) {
            if (bmp != null && !bmp.isRecycled()) {
                BackdropBlur.updateFromBitmap(palette.themeId, palette.night, source, path, bmp, sw, sh);
            } else {
                BackdropBlur.updateFromProcedural(palette, sw, sh);
            }
            return;
        }
        // Compute downscaled StackBlur off the main thread so HomeActivity cold start & theme
        // switches never stall Frame 1.
        BG_WORKER.execute(new Runnable() {
            @Override
            public void run() {
                boolean updated;
                if (bmp != null && !bmp.isRecycled()) {
                    updated = BackdropBlur.updateFromBitmap(
                            palette.themeId, palette.night, source, path, bmp, sw, sh);
                } else {
                    updated = BackdropBlur.updateFromProcedural(palette, sw, sh);
                }
                if (updated) {
                    MAIN_HANDLER.post(new Runnable() {
                        @Override
                        public void run() {
                            if (mFrostedBackdrop) {
                                invalidate();
                            }
                        }
                    });
                }
            }
        });
    }

    private boolean applyBackgroundSourceInternal(String rawSource, String rawPath) {
        String source = CarDeckSettings.normalizeBgSource(rawSource);
        String path = CarDeckSettings.BG_DEFAULT.equals(source) || rawPath == null ? "" : rawPath.trim();
        if (source.equals(mBgSource) && path.equals(mBgPath)) {
            return false;
        }
        mBgSource = source;
        mBgPath = path;
        final int gen = ++mDecodeGeneration;
        recycleBgBitmap();
        invalidateCompositeCache();
        if (adoptPreloadedWallpaper()) {
            return true;
        }
        if (!CarDeckSettings.BG_DEFAULT.equals(source) && !path.isEmpty()) {
            if (sSyncDecodeForTest) {
                Bitmap decoded = decodeSampledWallpaper(path, TARGET_DECODE_W, TARGET_DECODE_H);
                applyDecodedBitmap(decoded, path);
            } else {
                // Async decode off the UI thread: keep fast procedural/solid placeholder on Frame 1
                // and swap in the decoded custom wallpaper once ready.
                final String targetPath = path;
                BG_WORKER.execute(new Runnable() {
                    @Override
                    public void run() {
                        final Bitmap decoded = decodeSampledWallpaper(
                                targetPath, TARGET_DECODE_W, TARGET_DECODE_H);
                        MAIN_HANDLER.post(new Runnable() {
                            @Override
                            public void run() {
                                if (gen != mDecodeGeneration) {
                                    if (decoded != null && !decoded.isRecycled()) {
                                        try {
                                            decoded.recycle();
                                        } catch (Throwable ignored) {
                                        }
                                    }
                                    return;
                                }
                                applyDecodedBitmap(decoded, targetPath);
                                syncBackdropBlur();
                                invalidate();
                            }
                        });
                    }
                });
            }
        }
        return true;
    }

    /** Installs a worker-loaded composite when it matches this view's current source and size. */
    private boolean adoptPreloadedWallpaper() {
        if (mPalette == null || mCompositeBitmap != null || mPreviewMode) {
            return false;
        }
        int width = getWidth();
        int height = getHeight();
        if (width <= 0 || height <= 0) {
            android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
            width = dm.widthPixels;
            height = dm.heightPixels;
        }
        if (width <= 0 || height <= 0) {
            return false;
        }
        Bitmap cached = WarmCache.takePreloadedWallpaper(
                mPalette, width, height, mBgSource, mBgPath);
        if (cached == null || cached.isRecycled()) {
            return false;
        }
        try {
            mCompositeBitmap = cached;
            mCompositeOwnedBySharedCache = true;
            mDiskCompositeReady = true;
            mCompositeShader = new BitmapShader(cached, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
            mCompositePaint.setShader(mCompositeShader);
            mCompositeMatrix.reset();
            mCompositeShader.setLocalMatrix(mCompositeMatrix);
            mCompThemeId = mPalette.themeId;
            mCompNight = CarDeckSettings.BG_DEFAULT.equals(mBgSource)
                    ? BACKDROP_ALWAYS_NIGHT : mPalette.night;
            mCompHasBitmap = !CarDeckSettings.BG_DEFAULT.equals(mBgSource);
            mCompBgSource = mBgSource;
            mCompBgPath = mBgPath;
            mCompW = width;
            mCompH = height;
            mLastRebuildMs = 0L;
            Log.i(TAG, "PERF.wallpaper.disk_hit=" + width + "x" + height);
            return true;
        } catch (Throwable t) {
            try {
                cached.recycle();
            } catch (Throwable ignored) {
            }
            return false;
        }
    }

    private void persistCompositeAsync(int width, int height) {
        if (sSyncDecodeForTest || mPreviewMode || mCompositeBitmap == null
                || mCompositeBitmap.isRecycled() || mPalette == null) {
            return;
        }
        WarmCache.persistWallpaperAsync(getContext(), mCompositeBitmap, mPalette, width, height,
                mBgSource, mBgPath);
    }

    private void applyDecodedBitmap(Bitmap decoded, String path) {
        if (decoded != null) {
            mBgBitmap = decoded;
            mBgShader = new BitmapShader(decoded, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
            mBitmapPaint.setShader(mBgShader);
            mLastBmpW = 0;
            mLastBmpH = 0;
            invalidateCompositeCache();
        } else {
            Log.w(TAG, "decode wallpaper failed, falling back to procedural: " + path);
        }
    }

    private void invalidateCompositeCache() {
        mCompositeBuildGeneration++;
        mCompW = 0;
        mCompH = 0;
        mFallbackGradientActive = false;
    }

    /**
     * Releases the old offscreen backdrop bitmap on theme or day/night switch so memory is
     * reclaimed immediately and the cache invalidates exactly once for the next draw.
     */
    private void invalidateDefaultBackdropOnSwitch() {
        if (mCompositeOwnedByBackdrop || mBackdrop.getCachedBitmap() != null) {
            recycleCompositeBitmap();
        } else {
            invalidateCompositeCache();
        }
    }

    /** Exposed for unit tests to verify single-pass cached wallpaper compositing. */
    public boolean hasCachedCompositeForTest() {
        return mCompositeBitmap != null && !mCompositeBitmap.isRecycled() && mCompositeShader != null;
    }

    /** Exposed for unit tests to inspect the active cached composite bitmap instance. */
    public Bitmap getCompositeBitmapForTest() {
        return mCompositeBitmap;
    }

    /** Exposed for unit tests / perf diagnostics. */
    public long getLastWallpaperRebuildMsForTest() {
        return mLastRebuildMs;
    }

    /** Exposed for unit tests to verify single-build caching and theme/night invalidation counts. */
    public int getDefaultBuildCountForTest() {
        return mDefaultBuildCount;
    }

    /** Exposed for unit tests to verify gradient fallback count on backdrop build failure. */
    public int getFallbackGradientCountForTest() {
        return mFallbackGradientCount;
    }

    /** Exposed for unit tests to verify whether the last default draw fell back to pure gradient. */
    public boolean isFallbackGradientActiveForTest() {
        return mFallbackGradientActive;
    }

    /** Exposed for unit tests to simulate offscreen ThemeBackdrop failure. */
    public void setForceBackdropFailureForTest(boolean forceFailure) {
        mBackdrop.setForceFailureForTest(forceFailure);
        invalidateCompositeCache();
    }

    /** Exposed for tests to verify the active palette applied to the wallpaper. */
    public CarDeckTheme.Palette getAppliedPaletteForTest() {
        return mPalette;
    }

    /** Exposed for tests to inspect active background mode. */
    public boolean isBitmapModeActiveForTest() {
        return mBgBitmap != null && mBgShader != null;
    }

    /** Pure sample-size helper (power of 2) for decoding wallpapers safely within 1920x720. */
    public static int computeInSampleSize(int rawW, int rawH, int reqW, int reqH) {
        return CarDeckBitmapUtils.computeInSampleSize(rawW, rawH, reqW, reqH);
    }

    private static Bitmap decodeSampledWallpaper(String path, int reqW, int reqH) {
        return CarDeckBitmapUtils.decodeSampledFile(
                path, reqW, reqH, Bitmap.Config.RGB_565, true);
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        adoptPreloadedWallpaper();
        if (mPalette != null && getWidth() > 0 && getHeight() > 0
                && !mFrostedBackdrop
                && (mBgBitmap == null || mBgBitmap.isRecycled())) {
            boolean cacheValid = mCompositeBitmap != null
                    && !mCompositeBitmap.isRecycled()
                    && mCompositeShader != null
                    && !mCompHasBitmap
                    && mCompW == getWidth()
                    && mCompH == getHeight()
                    && mCompThemeId == mPalette.themeId
                    && mCompNight == BACKDROP_ALWAYS_NIGHT;
            if (!cacheValid) {
                if (sSyncDecodeForTest) {
                    rebuildCompositeCache(getWidth(), getHeight(), false);
                } else if (CarDeckSettings.BG_DEFAULT.equals(mBgSource)) {
                    requestCompositeBuild(getWidth(), getHeight(), false);
                }
            }
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        int vw = getWidth();
        int vh = getHeight();
        if (vw <= 0 || vh <= 0 || mPalette == null) {
            return;
        }
        adoptPreloadedWallpaper();
        if (mPausedForCarPlay) {
            if (mCompositeShader != null) {
                canvas.drawRect(0f, 0f, vw, vh, mCompositePaint);
            }
            return;
        }

        if (mFrostedBackdrop) {
            Bitmap blurred = BackdropBlur.getBitmap();
            if (blurred != null && !blurred.isRecycled()) {
                int ver = BackdropBlur.getVersion();
                if (mFrostedShader == null || mFrostedVersion != ver) {
                    mFrostedShader = new BitmapShader(blurred, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
                    mFrostedPaint.setShader(mFrostedShader);
                    mFrostedVersion = ver;
                    mLastFrostedW = 0;
                    mLastFrostedH = 0;
                }
                if (vw != mLastFrostedW || vh != mLastFrostedH) {
                    mFrostedMatrix.reset();
                    mFrostedMatrix.setScale(
                            (float) vw / Math.max(1, blurred.getWidth()),
                            (float) vh / Math.max(1, blurred.getHeight()));
                    mFrostedShader.setLocalMatrix(mFrostedMatrix);
                    mLastFrostedW = vw;
                    mLastFrostedH = vh;
                }
                canvas.drawRect(0f, 0f, vw, vh, mFrostedPaint);
                mVeilPaint.setColor(mPalette.night ? FROSTED_VEIL_NIGHT : FROSTED_VEIL_DAY);
                canvas.drawRect(0f, 0f, vw, vh, mVeilPaint);
                drawNoiseOverlay(canvas, vw, vh);
                return;
            }
        }

        // Single-pass composited BitmapShader cache: rebuild only when theme/night/source/size changes.
        // Scalar comparison avoids per-frame StringBuilder/String allocation on Dalvik.
        boolean hasBitmap = mBgBitmap != null && mBgShader != null && !mBgBitmap.isRecycled();
        boolean diskCacheMatch = mDiskCompositeReady
                && mCompositeBitmap != null && !mCompositeBitmap.isRecycled()
                && mCompositeShader != null && mCompW == vw && mCompH == vh
                && mCompThemeId == mPalette.themeId
                && (!mCompHasBitmap || mCompNight == mPalette.night)
                && mCompHasBitmap == !CarDeckSettings.BG_DEFAULT.equals(mBgSource)
                && mCompBgSource.equals(mBgSource) && mCompBgPath.equals(mBgPath);
        boolean cacheMatch = diskCacheMatch || (mCompositeBitmap != null
                && !mCompositeBitmap.isRecycled()
                && mCompositeShader != null
                && mCompW == vw
                && mCompH == vh
                && mCompThemeId == mPalette.themeId
                && mCompNight == (hasBitmap ? mPalette.night : BACKDROP_ALWAYS_NIGHT)
                && mCompHasBitmap == hasBitmap
                && (!hasBitmap || (mBgSource.equals(mCompBgSource) && mBgPath.equals(mCompBgPath))));
        if (!cacheMatch) {
            if (sSyncDecodeForTest) {
                rebuildCompositeCache(vw, vh, hasBitmap);
            } else if (!mFallbackGradientActive
                    && (hasBitmap || CarDeckSettings.BG_DEFAULT.equals(mBgSource))) {
                requestCompositeBuild(vw, vh, hasBitmap);
            }
        }
        if (mCompositeShader != null) {
            canvas.drawRect(0f, 0f, vw, vh, mCompositePaint);
            // Day theme mist veil (#11): 12% white mist over default backdrop while keeping BACKDROP_ALWAYS_NIGHT intact
            if (!hasBitmap && !mPalette.night) {
                mVeilPaint.setColor(DAY_MIST_VEIL);
                canvas.drawRect(0f, 0f, vw, vh, mVeilPaint);
            }
            return;
        }

        // Internal fallback: pure ThemeGradient (default) or direct custom bitmap draw
        drawLayersDirect(canvas, vw, vh, hasBitmap);
    }

    /**
     * Builds the expensive full-screen bitmap away from the UI thread.  Until it is ready the
     * lightweight direct renderer keeps the first frame responsive; the completed bitmap is then
     * installed on the main thread and reused for subsequent draws.
     */
    private void requestCompositeBuild(final int vw, final int vh, final boolean hasBitmap) {
        if (mCompositeBuildInFlight || vw <= 0 || vh <= 0 || mPalette == null) {
            return;
        }
        mCompositeBuildInFlight = true;
        final int generation = mCompositeBuildGeneration;
        final CarDeckTheme.Palette palette = mPalette;
        final String source = mBgSource;
        final String path = mBgPath;
        final Bitmap sourceBitmap = mBgBitmap;
        BG_WORKER.execute(new Runnable() {
            @Override
            public void run() {
                Bitmap built = null;
                boolean ownedBySharedCache = false;
                long startMs = SystemClock.uptimeMillis();
                try {
                    if (!hasBitmap) {
                        built = getOrBuildThemeArtComposite(palette.themeId, vw, vh);
                        if (built != null && !built.isRecycled()) {
                            ownedBySharedCache = true;
                        } else {
                            // Fall back to procedural ThemeBackdrop just like rebuildCompositeCache()
                            // so missing/corrupt webp assets never cause an infinite retry loop.
                            int targetW = Math.min(vw, ThemeBackdrop.DEFAULT_WIDTH);
                            int targetH = Math.min(vh, ThemeBackdrop.DEFAULT_HEIGHT);
                            CarDeckTheme.Palette backdropPalette = palette.night
                                    ? palette : CarDeckTheme.palette(palette.themeId, true);
                            Bitmap procedural = Bitmap.createBitmap(
                                    targetW, targetH, Bitmap.Config.RGB_565);
                            Canvas offscreen = new Canvas(procedural);
                            ThemeBackdrop bgBackdrop = new ThemeBackdrop();
                            if (bgBackdrop.drawToCanvas(offscreen, backdropPalette, targetW, targetH)) {
                                built = procedural;
                            } else {
                                procedural.recycle();
                            }
                        }
                    } else if (sourceBitmap != null && !sourceBitmap.isRecycled()) {
                        built = buildBitmapComposite(sourceBitmap, palette, vw, vh);
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "async wallpaper build failed: " + t);
                }
                final Bitmap result = built;
                final boolean sharedCache = ownedBySharedCache;
                final long elapsed = Math.max(0L, SystemClock.uptimeMillis() - startMs);
                MAIN_HANDLER.post(new Runnable() {
                    @Override
                    public void run() {
                        mCompositeBuildInFlight = false;
                        if (generation != mCompositeBuildGeneration || mPalette != palette
                                || vw != getWidth() || vh != getHeight()
                                || !source.equals(mBgSource) || !path.equals(mBgPath)) {
                            if (result != null && !result.isRecycled() && !sharedCache) {
                                try {
                                    result.recycle();
                                } catch (Throwable ignored) {
                                }
                            }
                            if (getWidth() > 0 && getHeight() > 0 && mPalette != null) {
                                invalidate();
                            }
                            return;
                        }
                        if (result == null || result.isRecycled()) {
                            mFallbackGradientActive = true;
                            mFallbackGradientCount++;
                            return;
                        }
                        installAsyncComposite(result, palette, source, path, vw, vh, hasBitmap,
                                sharedCache, elapsed);
                        invalidate();
                    }
                });
            }
        });
    }

    private static Bitmap buildBitmapComposite(Bitmap source, CarDeckTheme.Palette palette,
                                               int vw, int vh) {
        Bitmap result = Bitmap.createBitmap(vw, vh, Bitmap.Config.RGB_565);
        Canvas canvas = new Canvas(result);
        Paint bitmapPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG
                | Paint.DITHER_FLAG);
        BitmapShader shader = new BitmapShader(source, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
        Matrix matrix = new Matrix();
        float scale = Math.max((float) vw / Math.max(1, source.getWidth()),
                (float) vh / Math.max(1, source.getHeight()));
        matrix.setScale(scale, scale);
        matrix.postTranslate((vw - source.getWidth() * scale) * 0.5f,
                (vh - source.getHeight() * scale) * 0.5f);
        shader.setLocalMatrix(matrix);
        bitmapPaint.setShader(shader);
        canvas.drawRect(0f, 0f, vw, vh, bitmapPaint);
        Paint veil = new Paint();
        veil.setColor(palette.night ? VEIL_NIGHT : VEIL_DAY);
        canvas.drawRect(0f, 0f, vw, vh, veil);
        return result;
    }

    private void installAsyncComposite(Bitmap bitmap, CarDeckTheme.Palette palette,
                                       String source, String path, int vw, int vh,
                                       boolean hasBitmap, boolean ownedBySharedCache, long elapsed) {
        recycleCompositeBitmap();
        mCompositeBitmap = bitmap;
        mCompositeOwnedByBackdrop = false;
        mCompositeOwnedBySharedCache = ownedBySharedCache;
        mCompositeShader = new BitmapShader(bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
        mCompositePaint.setShader(mCompositeShader);
        mCompositeMatrix.reset();
        if (bitmap.getWidth() != vw || bitmap.getHeight() != vh) {
            mCompositeMatrix.setScale(
                    (float) vw / Math.max(1, bitmap.getWidth()),
                    (float) vh / Math.max(1, bitmap.getHeight()));
        }
        mCompositeShader.setLocalMatrix(mCompositeMatrix);
        mCompThemeId = palette.themeId;
        mCompNight = hasBitmap ? palette.night : BACKDROP_ALWAYS_NIGHT;
        mCompHasBitmap = hasBitmap;
        mCompBgSource = source;
        mCompBgPath = path;
        mCompW = vw;
        mCompH = vh;
        if (!hasBitmap) {
            mDefaultBuildCount++;
        }
        mLastRebuildMs = elapsed;
        if (!mPreviewMode) {
            Log.i(TAG, "PERF.wallpaper.async_rebuild=" + elapsed + "ms bmp=" + hasBitmap
                    + " " + vw + "x" + vh);
            Diag.data(getContext(), "PERF.wallpaper.rebuild", String.valueOf(elapsed));
        }
        persistCompositeAsync(vw, vh);
    }

    private void rebuildCompositeCache(int vw, int vh, boolean hasBitmap) {
        long startMs = SystemClock.uptimeMillis();
        mFallbackGradientActive = false;

        if (!hasBitmap) {
            // Built-in theme artwork (assets/backdrops/*.webp) replaces the procedural composite.
            // Cached by (themeId, vw, vh) so onSizeChanged / theme toggle never leaks or churns
            // unrecycled full-screen bitmaps.
            Bitmap cachedArt = getOrBuildThemeArtComposite(mPalette.themeId, vw, vh);
            if (cachedArt != null && !cachedArt.isRecycled()) {
                if (!mCompositeOwnedByBackdrop && !mCompositeOwnedBySharedCache) {
                    recycleCompositeBitmap();
                } else {
                    mCompositeBitmap = null;
                    mCompositeShader = null;
                    mCompositePaint.setShader(null);
                    mCompositeOwnedByBackdrop = false;
                }
                try {
                    mCompositeBitmap = cachedArt;
                    mCompositeOwnedByBackdrop = false;
                    mCompositeOwnedBySharedCache = true;
                    mCompositeShader = new BitmapShader(cachedArt, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
                    mCompositePaint.setShader(mCompositeShader);
                    mCompositeMatrix.reset();
                    mCompositeShader.setLocalMatrix(mCompositeMatrix);
                    mCompThemeId = mPalette.themeId;
                    mCompNight = BACKDROP_ALWAYS_NIGHT;
                    mCompHasBitmap = false;
                    mCompBgSource = "";
                    mCompBgPath = "";
                    mCompW = vw;
                    mCompH = vh;
                    mDefaultBuildCount++;
                    long elapsed = SystemClock.uptimeMillis() - startMs;
                    mLastRebuildMs = elapsed;
                    if (!mPreviewMode) {
                        Log.i(TAG, "WALLPAPER.art=theme" + mCompThemeId + " " + vw + "x" + vh
                                + " buildMs=" + elapsed);
                        Diag.data(getContext(), "WALLPAPER.buildMs", String.valueOf(elapsed));
                    }
                    persistCompositeAsync(vw, vh);
                    return;
                } catch (Throwable t) {
                    Log.w(TAG, "theme art composite failed, falling back to procedural: " + t);
                    recycleCompositeBitmap();
                }
            }
            // Default procedural branch: single offscreen RGB_565 composite via ThemeBackdrop.
            int targetW = Math.min(vw, ThemeBackdrop.DEFAULT_WIDTH);
            int targetH = Math.min(vh, ThemeBackdrop.DEFAULT_HEIGHT);
            if (!mCompositeOwnedByBackdrop) {
                recycleCompositeBitmap();
            }
            Bitmap rendered = mBackdrop.render(
                    mPalette.night ? mPalette : CarDeckTheme.palette(mPalette.themeId, true),
                    targetW, targetH);
            if (rendered != null && !rendered.isRecycled()) {
                boolean bitmapChanged = (rendered != mCompositeBitmap) || (mCompositeShader == null);
                mCompositeBitmap = rendered;
                mCompositeOwnedByBackdrop = true;
                if (bitmapChanged) {
                    mCompositeShader = new BitmapShader(rendered, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
                    mCompositePaint.setShader(mCompositeShader);
                }
                if (rendered.getWidth() != vw || rendered.getHeight() != vh) {
                    mCompositeMatrix.reset();
                    mCompositeMatrix.setScale(
                            (float) vw / Math.max(1, rendered.getWidth()),
                            (float) vh / Math.max(1, rendered.getHeight()));
                    mCompositeShader.setLocalMatrix(mCompositeMatrix);
                } else {
                    mCompositeMatrix.reset();
                    mCompositeShader.setLocalMatrix(mCompositeMatrix);
                }
                mCompThemeId = mPalette.themeId;
                mCompNight = BACKDROP_ALWAYS_NIGHT;
                mCompHasBitmap = false;
                mCompBgSource = "";
                mCompBgPath = "";
                mCompW = vw;
                mCompH = vh;
                mDefaultBuildCount++;
                long buildMs = mBackdrop.getLastBuildMs();
                if (buildMs < 0L) {
                    buildMs = Math.max(0L, SystemClock.uptimeMillis() - startMs);
                }
                mLastRebuildMs = buildMs;
                if (!mPreviewMode) {
                    int bytes = mBackdrop.getAllocatedBytes();
                    Log.i(TAG, "WALLPAPER.buildMs=" + buildMs + " theme=" + mCompThemeId
                            + " night=" + mCompNight + " " + rendered.getWidth() + "x" + rendered.getHeight());
                    Log.i(TAG, "PERF.wallpaper.rebuild=" + buildMs + "ms theme=" + mCompThemeId
                            + " night=" + mCompNight + " bmp=false " + vw + "x" + vh);
                    Log.i(TAG, "MEM.wallpaper.bytes=" + bytes);
                    Diag.data(getContext(), "WALLPAPER.buildMs", String.valueOf(buildMs));
                    Diag.data(getContext(), "PERF.wallpaper.rebuild", String.valueOf(buildMs));
                }
                persistCompositeAsync(vw, vh);
                return;
            }
            // Offscreen procedural build failed -> fall back cleanly to pure ThemeGradient
            recycleCompositeBitmap();
            mFallbackGradientActive = true;
            mFallbackGradientCount++;
            Log.w(TAG, "WALLPAPER.fallback=gradient theme=" + mPalette.themeId
                    + " night=" + mPalette.night + " " + vw + "x" + vh);
            if (!mPreviewMode) {
                Diag.data(getContext(), "WALLPAPER.fallback", "gradient");
            }
            return;
        }

        // Local / online custom bitmap branch (unchanged RGB_565 single-pass composite)
        recycleCompositeBitmap();
        try {
            // Use RGB_565 (~2.7 MB at 1920x720 instead of 5.5 MB ARGB_8888) for low-RAM i.MX6.
            Bitmap cache = Bitmap.createBitmap(vw, vh, Bitmap.Config.RGB_565);
            Canvas offscreen = new Canvas(cache);
            drawLayersDirect(offscreen, vw, vh, true);
            mCompositeBitmap = cache;
            mCompositeOwnedByBackdrop = false;
            mCompositeShader = new BitmapShader(cache, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
            mCompositePaint.setShader(mCompositeShader);
            mCompThemeId = mPalette.themeId;
            mCompNight = mPalette.night;
            mCompHasBitmap = true;
            mCompBgSource = mBgSource;
            mCompBgPath = mBgPath;
            mCompW = vw;
            mCompH = vh;
            long elapsed = SystemClock.uptimeMillis() - startMs;
            mLastRebuildMs = elapsed;
            if (!mPreviewMode) {
                int bytes = cache.getRowBytes() * cache.getHeight();
                Log.i(TAG, "PERF.wallpaper.rebuild=" + elapsed + "ms theme=" + mCompThemeId
                        + " night=" + mCompNight + " bmp=true " + vw + "x" + vh);
                Log.i(TAG, "MEM.wallpaper.bytes=" + bytes);
                Diag.data(getContext(), "PERF.wallpaper.rebuild", String.valueOf(elapsed));
            }
            persistCompositeAsync(vw, vh);
        } catch (Throwable t) {
            Log.w(TAG, "rebuildCompositeCache OOM/error, falling back to direct draw: " + t);
            recycleCompositeBitmap();
        }
    }

    private void drawLayersDirect(Canvas canvas, int vw, int vh, boolean hasBitmap) {
        if (hasBitmap && mBgBitmap != null && mBgShader != null && !mBgBitmap.isRecycled()) {
            if (vw != mLastBmpW || vh != mLastBmpH) {
                updateCenterCropMatrix(vw, vh, mBgBitmap.getWidth(), mBgBitmap.getHeight());
                mLastBmpW = vw;
                mLastBmpH = vh;
            }
            canvas.drawRect(0f, 0f, vw, vh, mBitmapPaint);
            mVeilPaint.setColor(mPalette.night ? VEIL_NIGHT : VEIL_DAY);
            canvas.drawRect(0f, 0f, vw, vh, mVeilPaint);
        } else {
            if (vw != mLastW || vh != mLastH || mBasePaint.getShader() == null) {
                mBasePaint.setShader(mPalette.gradient != null ? mPalette.gradient.shader(vw, vh) : null);
                int acc = mPalette.night ? mPalette.accentBright : mPalette.accent;
                int r = Color.red(acc);
                int g = Color.green(acc);
                int b = Color.blue(acc);
                float auraR = Math.max(4f, vw * 0.60f);
                float acx = mPalette.themeId == CarDeckTheme.THEME_SPORT ? vw * 0.50f
                        : (mPalette.themeId == CarDeckTheme.THEME_SIMPLE ? vw * 0.84f : vw * 0.18f);
                float acy = mPalette.themeId == CarDeckTheme.THEME_SPORT ? vh * 0.96f : vh * 0.84f;
                int peakA = mPalette.night ? 0x2B : 0x1A; // <= 18%
                mAuraColors[0] = Color.argb(peakA, r, g, b);
                mAuraColors[1] = Color.argb(peakA / 3, r, g, b);
                mAuraColors[2] = Color.argb(0, r, g, b);
                mAuraPaint.setShader(new android.graphics.RadialGradient(
                        acx, acy, auraR, mAuraColors, AMBIENT_AURA_STOPS, Shader.TileMode.CLAMP));
                float vRadius = Math.max(4f, (float) Math.hypot(vw * 0.5f, vh * 0.5f));
                mVignettePaint.setShader(new android.graphics.RadialGradient(
                        vw * 0.5f, vh * 0.5f, vRadius, VIGNETTE_COLORS, VIGNETTE_STOPS, Shader.TileMode.CLAMP));
                mLastW = vw;
                mLastH = vh;
            }
            if (mBasePaint.getShader() != null) {
                canvas.drawRect(0f, 0f, vw, vh, mBasePaint);
            }
            if (mAuraPaint.getShader() != null) {
                canvas.drawRect(0f, 0f, vw, vh, mAuraPaint);
            }
            if (mVignettePaint.getShader() != null) {
                canvas.drawRect(0f, 0f, vw, vh, mVignettePaint);
            }
            if (!mPalette.night) {
                mVeilPaint.setColor(DAY_MIST_VEIL);
                canvas.drawRect(0f, 0f, vw, vh, mVeilPaint);
            }
        }
        drawNoiseOverlay(canvas, vw, vh);
    }

    /**
     * Looks up or builds a composited RGB_565 artwork bitmap keyed by {@code (themeId, vw, vh)}.
     * Decodes {@code assets/backdrops/*.webp} directly in {@code RGB_565} with sampling and
     * recycles the transient source bitmap immediately after compositing so memory stays bounded.
     */
    private Bitmap getOrBuildThemeArtComposite(int themeId, int vw, int vh) {
        if (vw <= 0 || vh <= 0) {
            return null;
        }
        int idx = (themeId >= 0 && themeId < THEME_ART_ASSETS.length) ? themeId : 0;
        String key = idx + "|" + vw + "x" + vh;
        synchronized (ART_CACHE_LOCK) {
            Bitmap strong = sArtStrongLru.get(key);
            if (strong != null && !strong.isRecycled()) {
                return strong;
            }
            java.lang.ref.WeakReference<Bitmap> ref = sArtCompositeCache.get(key);
            Bitmap weak = ref != null ? ref.get() : null;
            if (weak != null && !weak.isRecycled()) {
                putStrongArtLocked(key, weak);
                return weak;
            }
        }
        Bitmap art = decodeThemeArtSampled(idx, vw, vh);
        if (art == null || art.isRecycled()) {
            return null;
        }
        Bitmap composite = null;
        try {
            composite = Bitmap.createBitmap(vw, vh, Bitmap.Config.RGB_565);
            Canvas offscreen = new Canvas(composite);
            drawArtCover(offscreen, art, vw, vh);
            Paint veilPaint = new Paint();
            veilPaint.setColor(ART_VEIL);
            offscreen.drawRect(0f, 0f, vw, vh, veilPaint);
            drawNoiseOverlayOffscreen(offscreen, vw, vh);
        } catch (Throwable t) {
            Log.w(TAG, "theme art composite build failed (" + THEME_ART_ASSETS[idx] + "): " + t);
            if (composite != null && !composite.isRecycled()) {
                try {
                    composite.recycle();
                } catch (Throwable ignored) {
                }
            }
            composite = null;
        } finally {
            // Transient source bitmap is never retained once baked into the RGB_565 composite.
            try {
                if (!art.isRecycled()) {
                    art.recycle();
                }
            } catch (Throwable ignored) {
            }
        }
        if (composite != null && !composite.isRecycled()) {
            synchronized (ART_CACHE_LOCK) {
                sArtCompositeCache.put(key, new java.lang.ref.WeakReference<Bitmap>(composite));
                putStrongArtLocked(key, composite);
                while (sArtCompositeCache.size() > ART_CACHE_MAX_ENTRIES) {
                    java.util.Iterator<String> it = sArtCompositeCache.keySet().iterator();
                    if (!it.hasNext()) break;
                    it.next();
                    it.remove();
                }
            }
        }
        return composite;
    }

    private static void putStrongArtLocked(String key, Bitmap bmp) {
        sArtStrongLru.put(key, bmp);
        while (sArtStrongLru.size() > ART_STRONG_MAX) {
            java.util.Iterator<java.util.Map.Entry<String, Bitmap>> it = sArtStrongLru.entrySet().iterator();
            if (!it.hasNext()) break;
            // Drop strong reference only (do not recycle synchronously while another view's
            // BitmapShader may still hold a reference; GC reclaims safely once unused).
            it.next();
            it.remove();
        }
    }

    private Bitmap decodeThemeArtSampled(int idx, int reqW, int reqH) {
        String asset = THEME_ART_ASSETS[idx];
        InputStream boundsIn = null;
        int sample = 1;
        try {
            boundsIn = getContext().getAssets().open(asset);
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inJustDecodeBounds = true;
            BitmapFactory.decodeStream(boundsIn, null, opts);
            if (opts.outWidth > 0 && opts.outHeight > 0 && reqW > 0 && reqH > 0) {
                while ((opts.outWidth / (sample * 2)) >= reqW
                        && (opts.outHeight / (sample * 2)) >= reqH) {
                    sample *= 2;
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (boundsIn != null) {
                try {
                    boundsIn.close();
                } catch (Throwable ignored) {
                }
            }
        }
        InputStream in = null;
        try {
            in = getContext().getAssets().open(asset);
            BitmapFactory.Options decodeOpts = new BitmapFactory.Options();
            decodeOpts.inSampleSize = sample;
            decodeOpts.inPreferredConfig = Bitmap.Config.RGB_565;
            decodeOpts.inDither = true;
            Bitmap bmp = BitmapFactory.decodeStream(in, null, decodeOpts);
            return (bmp != null && !bmp.isRecycled()) ? bmp : null;
        } catch (Throwable t) {
            Log.w(TAG, "theme art decode failed (" + asset + "): " + t);
            return null;
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /** Draws {@code art} center-crop (cover) into the {@code vw x vh} target rect using local Paint. */
    private static void drawArtCover(Canvas canvas, Bitmap art, int vw, int vh) {
        float scale = Math.max((float) vw / art.getWidth(), (float) vh / art.getHeight());
        int srcW = Math.min(art.getWidth(), Math.round(vw / scale));
        int srcH = Math.min(art.getHeight(), Math.round(vh / scale));
        int srcX = (art.getWidth() - srcW) / 2;
        int srcY = (art.getHeight() - srcH) / 2;
        Rect src = new Rect(srcX, srcY, srcX + srcW, srcY + srcH);
        RectF dst = new RectF(0f, 0f, vw, vh);
        Paint artPaint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.DITHER_FLAG);
        canvas.drawBitmap(art, src, dst, artPaint);
    }

    private static void drawNoiseOverlayOffscreen(Canvas canvas, int vw, int vh) {
        BitmapShader noise = GlassSurface.getSharedNoiseShader();
        if (noise != null) {
            Paint noisePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            noisePaint.setAlpha(Math.round(BG_NOISE_ALPHA * 255f));
            noisePaint.setShader(noise);
            canvas.drawRect(0f, 0f, vw, vh, noisePaint);
        }
    }

    private void recycleCompositeBitmap() {
        mCompositePaint.setShader(null);
        mCompositeShader = null;
        mCompW = 0;
        mCompH = 0;
        mDiskCompositeReady = false;
        if (mCompositeOwnedBySharedCache) {
            // Shared LRU entry may be referenced by another WallpaperView; never recycle here.
            mCompositeBitmap = null;
            mCompositeOwnedBySharedCache = false;
            return;
        }
        if (mCompositeOwnedByBackdrop) {
            mCompositeBitmap = null;
            mCompositeOwnedByBackdrop = false;
            mBackdrop.release();
            return;
        }
        if (mCompositeBitmap != null) {
            if (sSyncDecodeForTest) {
                try {
                    if (!mCompositeBitmap.isRecycled()) {
                        mCompositeBitmap.recycle();
                    }
                } catch (Throwable ignored) {
                }
            }
            // In async production mode, WarmCache.persistWallpaperAsync() may still be encoding
            // this bitmap on a background thread. Clear the reference so GC reclaims safely once
            // any in-flight worker finishes instead of racing native Skia pixels with recycle().
            mCompositeBitmap = null;
        }
    }

    private void drawNoiseOverlay(Canvas canvas, int vw, int vh) {
        BitmapShader noise = GlassSurface.getSharedNoiseShader();
        if (noise != null) {
            if (!mNoiseBound || mNoisePaint.getShader() != noise) {
                mNoisePaint.setShader(noise);
                mNoiseBound = true;
            }
            canvas.drawRect(0f, 0f, vw, vh, mNoisePaint);
        }
    }

    private void updateCenterCropMatrix(int vw, int vh, int bw, int bh) {
        if (bw <= 0 || bh <= 0 || mBgShader == null) {
            return;
        }
        float scale = Math.max((float) vw / bw, (float) vh / bh);
        float dx = (vw - bw * scale) * 0.5f;
        float dy = (vh - bh * scale) * 0.5f;
        mBitmapMatrix.reset();
        mBitmapMatrix.setScale(scale, scale);
        mBitmapMatrix.postTranslate(dx, dy);
        mBgShader.setLocalMatrix(mBitmapMatrix);
    }

    private void recycleBgBitmap() {
        mBitmapPaint.setShader(null);
        mBgShader = null;
        final Bitmap oldBg = mBgBitmap;
        mBgBitmap = null;
        if (oldBg != null) {
            if (sSyncDecodeForTest) {
                try {
                    if (!oldBg.isRecycled()) {
                        oldBg.recycle();
                    }
                } catch (Throwable ignored) {
                }
            } else {
                // Serialize recycle on BG_WORKER so any in-flight syncBackdropBlur() or
                // buildBitmapComposite() task referencing oldBg completes before native pixels free.
                BG_WORKER.execute(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            if (!oldBg.isRecycled()) {
                                oldBg.recycle();
                            }
                        } catch (Throwable ignored) {
                        }
                    }
                });
            }
        }
        mLastBmpW = 0;
        mLastBmpH = 0;
    }

    public void release() {
        mDecodeGeneration++;
        mCompositeBuildGeneration++;
        recycleCompositeBitmap();
        mBackdrop.release();
        recycleBgBitmap();
        mFrostedPaint.setShader(null);
        mFrostedShader = null;
        mFrostedVersion = -1;
        mBasePaint.setShader(null);
        mAuraPaint.setShader(null);
        mVignettePaint.setShader(null);
        mNoisePaint.setShader(null);
        mNoiseBound = false;
    }
}
