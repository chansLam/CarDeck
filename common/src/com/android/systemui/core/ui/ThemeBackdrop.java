package com.android.systemui.core.ui;

import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.Shader;

import com.android.systemui.ui.CarDeckTheme;
import com.android.systemui.ui.GlassSurface;

/**
 * Procedural offscreen backdrop compositor for CarDeck default theme wallpapers.
 *
 * <p>Renders all four atmospheric layers once into a single reusable {@code RGB_565} offscreen
 * {@link Bitmap} (default {@code 1920x720}, ~2.76 MB):
 * <ol>
 *   <li>Base gradient ({@link ThemeGradient}) matching the factory WT-Launcher stops;</li>
 *   <li>Procedural structural layer:
 *       <ul>
 *         <li>1–2 large-radius ambient light orbs (radial falloff, zero blur filter);</li>
 *         <li>Ultra-fine perspective wireframe surface mesh (curved/warped quad grid with
 *             far-dense/dim to near-sparse/bright progression, 1 px anti-aliased strokes);</li>
 *         <li>1 luminous highlight filament along the mesh spine/crest approximated via
 *             multi-pass decreasing-alpha strokes (no {@code BlurMaskFilter});</li>
 *       </ul>
 *   </li>
 *   <li>Subtle readability veil (day white / night dark low-alpha tint);</li>
 *   <li>2.5% deterministic anti-banding grain noise ({@link GlassSurface#getSharedNoiseShader()}).</li>
 * </ol>
 *
 * <p>Strictly deterministic (no randomness), zero per-frame allocations in callers, reuses one
 * {@link Bitmap}, one {@link Canvas}, one {@link Path}, and one pre-allocated set of {@link Paint}
 * instances per {@code ThemeBackdrop} object. Strictly API 19 / Dalvik compatible (no Java 8 APIs).
 */
public final class ThemeBackdrop {

    /** Default full-cockpit offscreen bitmap dimensions (1920 x 720, RGB_565 = 2,764,800 bytes). */
    public static final int DEFAULT_WIDTH = 1920;
    public static final int DEFAULT_HEIGHT = 720;

    /** Anti-banding grain opacity (2.5%). */
    public static final float NOISE_ALPHA = 0.025f;

    /** Day structural/filament intensity ratio relative to night (~40%, within 35%–45%). */
    public static final float DAY_INTENSITY_SCALE = 0.55f;
    /** Night full structural/filament intensity. */
    public static final float NIGHT_INTENSITY_SCALE = 1.00f;

    /** Subtle readability veil over the composited procedural surface. */
    private static final int VEIL_DAY = Color.argb(31, 255, 255, 255);    // ~12% white mist for day backdrop (#11)
    private static final int VEIL_NIGHT = Color.argb(20, 0, 0, 0);        // ~7.8% black

    /** Corner vignette stops (transparent center -> 35% black at corners, #10). */
    private static final float[] VIGNETTE_STOPS = {0.0f, 0.56f, 0.84f, 1.0f};
    private static final int[] VIGNETTE_COLORS = {
            0x00000000,
            0x00000000,
            0x2E000000,
            0x59000000, // 35% black
    };
    /** Ambient accent aura stops (peak <= 18% alpha, radius ~60% screen width, #10). */
    private static final float[] AURA_STOPS = {0.0f, 0.50f, 1.0f};

    /** Multi-pass filament glow widths (px) & relative alpha weights (outer -> core, zero blur). */
    private static final float[] FILAMENT_GLOW_WIDTHS_PX = {15.0f, 7.5f, 3.6f, 1.7f};
    private static final float[] FILAMENT_GLOW_WEIGHTS = {0.10f, 0.24f, 0.54f, 1.00f};

    /** Radial orb stop positions (shared immutable array to avoid allocation). */
    private static final float[] ORB_STOPS = {0.0f, 0.42f, 0.78f, 1.0f};

    /** Mesh curve tessellation samples (polyline segments per curve). */
    private static final int CURVE_SAMPLES = 28;

    /** Maximum number of radial orbs per theme spec. */
    public static final int MAX_ORBS = 2;

    /** Immutable normalized radial light orb specification (all coordinates in [0, 1]). */
    public static final class OrbSpec {
        public final float cx;
        public final float cy;
        /** Radius normalized to canvas width. */
        public final float radiusNorm;
        public final int rgb;
        /** Peak alpha in night mode [0, 1]; day scales by {@link #DAY_INTENSITY_SCALE}. */
        public final float nightAlpha;

        public OrbSpec(float cx, float cy, float radiusNorm, int rgb, float nightAlpha) {
            this.cx = cx;
            this.cy = cy;
            this.radiusNorm = radiusNorm;
            this.rgb = rgb & 0x00FFFFFF;
            this.nightAlpha = nightAlpha;
        }

        public float effectiveAlpha(boolean night) {
            return night ? nightAlpha : nightAlpha * DAY_INTENSITY_SCALE;
        }
    }

    /** Immutable normalized highlight filament endpoint & control geometry (all in [0, 1]). */
    public static final class FilamentSpec {
        public final float startX;
        public final float startY;
        public final float endX;
        public final float endY;
        public final int rgbNight;
        public final int rgbDay;
        /** Peak core alpha in night mode [0, 1]. */
        public final float nightAlpha;
        /** Core stroke width in px. */
        public final float coreWidthPx;

        public FilamentSpec(float startX, float startY, float endX, float endY,
                            int rgbNight, int rgbDay, float nightAlpha, float coreWidthPx) {
            this.startX = startX;
            this.startY = startY;
            this.endX = endX;
            this.endY = endY;
            this.rgbNight = rgbNight & 0x00FFFFFF;
            this.rgbDay = rgbDay & 0x00FFFFFF;
            this.nightAlpha = nightAlpha;
            this.coreWidthPx = coreWidthPx;
        }

        public float effectiveAlpha(boolean night) {
            return night ? nightAlpha : nightAlpha * DAY_INTENSITY_SCALE;
        }
    }

    /**
     * Immutable procedural structural specification for a single theme.
     * Day and night share the exact same geometry instance; only intensity scales by
     * {@link #DAY_INTENSITY_SCALE} (40%) in day mode.
     */
    public static final class StructureSpec {
        public final int themeId;
        public final String geometryKind;
        /** Primary curve family count (longitudinal / horizontal perspective lines). */
        public final int primaryCurveCount;
        /** Secondary curve family count (transverse / rib perspective lines). */
        public final int secondaryCurveCount;
        /** Perspective density exponent (> 1 packs far lines closer together). */
        public final float perspectivePower;
        /** Far-edge line alpha (night, [0, 1]). */
        public final float meshFarNightAlpha;
        /** Near-edge line alpha (night, [0, 1]). */
        public final float meshNearNightAlpha;
        /** Wireframe stroke color RGB (night). */
        public final int meshRgbNight;
        /** Wireframe stroke color RGB (day). */
        public final int meshRgbDay;
        /** Ambient radial orbs (1 or 2). */
        private final OrbSpec[] mOrbs;
        /** Single luminous highlight filament along the mesh crest/spine. */
        public final FilamentSpec filament;

        StructureSpec(int themeId, String geometryKind,
                      int primaryCurveCount, int secondaryCurveCount,
                      float perspectivePower,
                      float meshFarNightAlpha, float meshNearNightAlpha,
                      int meshRgbNight, int meshRgbDay,
                      OrbSpec[] orbs, FilamentSpec filament) {
            this.themeId = themeId;
            this.geometryKind = geometryKind;
            this.primaryCurveCount = primaryCurveCount;
            this.secondaryCurveCount = secondaryCurveCount;
            this.perspectivePower = perspectivePower;
            this.meshFarNightAlpha = meshFarNightAlpha;
            this.meshNearNightAlpha = meshNearNightAlpha;
            this.meshRgbNight = meshRgbNight & 0x00FFFFFF;
            this.meshRgbDay = meshRgbDay & 0x00FFFFFF;
            this.mOrbs = orbs;
            this.filament = filament;
        }

        public int totalCurveCount() {
            return primaryCurveCount + secondaryCurveCount;
        }

        public int orbCount() {
            return mOrbs.length;
        }

        public OrbSpec orbAt(int index) {
            return mOrbs[index];
        }

        public float effectiveMeshNearAlpha(boolean night) {
            return night ? meshNearNightAlpha : meshNearNightAlpha * DAY_INTENSITY_SCALE;
        }

        public float effectiveMeshFarAlpha(boolean night) {
            return night ? meshFarNightAlpha : meshFarNightAlpha * DAY_INTENSITY_SCALE;
        }
    }

    // ------------------------------------------------------------------ Three Distinct Theme Specs

    /**
     * Classic (0):
     * - Light orbs: cold blue upper-left-center (0.28, 0.24) + subtle crimson lower-right (0.86, 0.84)
     * - Mesh: tilted ribbon surface sweeping across the middle from upper-left to lower-right,
     *   narrowing into perspective distance toward the left/upper edge, with gentle organic bulge
     * - Filament: 1 cool blue-white luminous strand along the top crest of the surface (0.04, 0.40) -> (0.94, 0.72)
     */
    private static final StructureSpec SPEC_CLASSIC = new StructureSpec(
            CarDeckTheme.THEME_CLASSIC,
            "classic_diagonal_surface",
            15, 22,
            1.75f,
            0.11f, 0.34f,
            0x9CC8F0, 0x2F608C,
            new OrbSpec[]{
                    new OrbSpec(0.28f, 0.24f, 0.44f, 0x5BA2E0, 0.40f),
                    new OrbSpec(0.86f, 0.84f, 0.36f, 0xB8425A, 0.26f),
            },
            new FilamentSpec(
                    0.04f, 0.40f, 0.94f, 0.72f,
                    0xD6ECFF, 0x3D77AA,
                    0.82f, 1.35f)
    );

    /**
     * Sport (1):
     * - Light orb: fiery orange-red core at bottom-center (0.50, 0.96)
     * - Mesh: arched ribbon spanning the lower third, bowing upward in the middle and tapering
     *   into darkness at both left and right flanks
     * - Filament: 1 warm amber-orange luminous arc crowning the top edge of the arched ribbon
     *   (0.08, 0.86) -> (0.92, 0.86), cresting near (0.50, 0.56)
     */
    private static final StructureSpec SPEC_SPORT = new StructureSpec(
            CarDeckTheme.THEME_SPORT,
            "sport_bottom_arch_ribbon",
            12, 26,
            1.90f,
            0.10f, 0.36f,
            0xFF9452, 0x9C3D12,
            new OrbSpec[]{
                    new OrbSpec(0.50f, 0.96f, 0.48f, 0xE85A18, 0.50f),
            },
            new FilamentSpec(
                    0.08f, 0.86f, 0.92f, 0.86f,
                    0xFFD2A6, 0xB84610,
                    0.86f, 1.45f)
    );

    /**
     * Simple (2):
     * - Light orb: cool cyan-blue glow at top-left (0.14, 0.16)
     * - Mesh: top-down perspective plane occupying the right 2/3 of the frame (x in [0.33, 1.0]),
     *   with denser rows toward the bottom and wider spacing toward the top, subtly warped along
     *   an S-curve ridge
     * - Filament: 1 S-shaped cyan-white filament threading through the middle of the right-side grid
     *   (0.36, 0.14) -> (0.95, 0.84)
     */
    private static final StructureSpec SPEC_SIMPLE = new StructureSpec(
            CarDeckTheme.THEME_SIMPLE,
            "simple_right_perspective_plane",
            18, 19,
            2.15f,
            0.10f, 0.33f,
            0x72D8E8, 0x0B5E78,
            new OrbSpec[]{
                    new OrbSpec(0.14f, 0.16f, 0.42f, 0x22B8D6, 0.40f),
            },
            new FilamentSpec(
                    0.36f, 0.14f, 0.95f, 0.84f,
                    0xCCF9FF, 0x0A7899,
                    0.84f, 1.35f)
    );

    private static final StructureSpec[] SPECS = {
            SPEC_CLASSIC,
            SPEC_SPORT,
            SPEC_SIMPLE,
    };

    /** Returns the immutable structural spec for {@code themeId} (normalized to {@code 0..2}). */
    public static StructureSpec specFor(int themeId) {
        return SPECS[CarDeckTheme.normalizeThemeId(themeId)];
    }

    // ------------------------------------------------------------------ Reusable Offscreen State

    private Bitmap mBitmap;
    private Canvas mCanvas;
    private int mWidth;
    private int mHeight;
    private int mBuiltThemeId = Integer.MIN_VALUE;
    private boolean mBuiltNight;
    private boolean mValid;
    private int mBuildCount;
    private long mLastBuildMs = -1L;

    private final Paint mBasePaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.DITHER_FLAG);
    private final Paint mOrbPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.DITHER_FLAG);
    private final Paint mMeshPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.DITHER_FLAG);
    private final Paint mFilamentPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.DITHER_FLAG);
    private final Paint mHazePaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.DITHER_FLAG);
    private final int[] mHazeStops = new int[3];
    private final Paint mAuraPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.DITHER_FLAG);
    private final int[] mAuraColorsBuf = new int[3];
    private final Paint mVignettePaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.DITHER_FLAG);
    private final Paint mVeilPaint = new Paint(Paint.DITHER_FLAG);
    private final Paint mNoisePaint = new Paint(Paint.DITHER_FLAG);
    private final Path mWorkPath = new Path();
    private final int[] mOrbColorsBuf = new int[4];
    private final float[] mPointBuf = new float[2];

    /** Optional test hook to simulate allocation or canvas failure cleanly. */
    private boolean mForceFailureForTest;

    public ThemeBackdrop() {
        mMeshPaint.setStyle(Paint.Style.STROKE);
        mMeshPaint.setStrokeWidth(1.0f);
        mMeshPaint.setStrokeCap(Paint.Cap.ROUND);
        mMeshPaint.setStrokeJoin(Paint.Join.ROUND);

        mFilamentPaint.setStyle(Paint.Style.STROKE);
        mFilamentPaint.setStrokeCap(Paint.Cap.ROUND);
        mFilamentPaint.setStrokeJoin(Paint.Join.ROUND);

        mNoisePaint.setAlpha(Math.round(NOISE_ALPHA * 255f));
    }

    /**
     * Renders (or returns the already-valid cached) offscreen {@code RGB_565} backdrop bitmap for
     * {@code palette} at {@code (width, height)}.
     *
     * <p>Rebuilds only when {@code (themeId, night, width, height)} changes or after
     * {@link #invalidate()} / {@link #release()}. Reuses the existing {@link Bitmap} and
     * {@link Canvas} in place when dimensions match, avoiding redundant allocation on theme/day-night
     * switches; recycles and reallocates only when dimensions change or buffer was released.
     *
     * @return the composited {@code RGB_565} {@link Bitmap}, or {@code null} on failure (caller
     *         must fall back to pure gradient).
     */
    public Bitmap render(CarDeckTheme.Palette palette, int width, int height) {
        if (mForceFailureForTest || palette == null || palette.gradient == null
                || width <= 0 || height <= 0) {
            return null;
        }
        if (mValid && mBitmap != null && !mBitmap.isRecycled()
                && mWidth == width && mHeight == height
                && mBuiltThemeId == palette.themeId
                && mBuiltNight == palette.night) {
            return mBitmap;
        }

        long startNs = System.nanoTime();
        try {
            if (!ensureBuffer(width, height)) {
                return null;
            }
            if (!drawToCanvas(mCanvas, palette, width, height)) {
                mValid = false;
                return null;
            }
            mBuiltThemeId = palette.themeId;
            mBuiltNight = palette.night;
            mValid = true;
            mBuildCount++;
            mLastBuildMs = Math.max(0L, (System.nanoTime() - startNs) / 1_000_000L);
            return mBitmap;
        } catch (Throwable t) {
            mValid = false;
            return null;
        }
    }

    /**
     * Draws all four procedural layers directly onto {@code canvas}. Exposed for deterministic
     * unit testing (including null-canvas / 0-size failure handling) and internal offscreen rendering.
     *
     * @return {@code true} if all layers were rendered; {@code false} on invalid input or error.
     */
    public boolean drawToCanvas(Canvas canvas, CarDeckTheme.Palette palette, int width, int height) {
        if (mForceFailureForTest || canvas == null || palette == null || palette.gradient == null
                || width <= 0 || height <= 0) {
            return false;
        }
        Shader baseShader = palette.gradient.shader(width, height);
        if (baseShader == null) {
            return false;
        }

        // 1. Base gradient (existing ThemeGradient, unmodified stops)
        mBasePaint.setShader(baseShader);
        canvas.drawRect(0f, 0f, width, height, mBasePaint);

        // 2. Procedural structural layer: ambient orbs + perspective mesh + multi-stroke filament
        StructureSpec spec = specFor(palette.themeId);
        drawOrbs(canvas, spec, palette.night, width, height);
        drawHaze(canvas, spec, palette.night, width, height);
        drawMesh(canvas, spec, palette.night, width, height);
        drawFilament(canvas, spec, palette.night, width, height);

        // 2b. Large-scale HUD ambient accent aura (radius ~60% width, peak <= 18%) + corner vignette (0 -> 35% black)
        drawAmbientAuraAndVignette(canvas, palette, width, height);

        // 3. Subtle readability veil (day: 12% white mist, night: 7.8% black)
        mVeilPaint.setColor(palette.night ? VEIL_NIGHT : VEIL_DAY);
        canvas.drawRect(0f, 0f, width, height, mVeilPaint);

        // 4. 2.5% deterministic anti-banding noise
        BitmapShader noise = GlassSurface.getSharedNoiseShader();
        if (noise != null) {
            if (mNoisePaint.getShader() != noise) {
                mNoisePaint.setShader(noise);
            }
            canvas.drawRect(0f, 0f, width, height, mNoisePaint);
        }
        return true;
    }

    /** Marks the cached composite dirty so the next {@link #render} rebuilds in place. */
    public void invalidate() {
        mValid = false;
    }

    /**
     * Releases and recycles the underlying offscreen {@link Bitmap}, resetting cached state.
     * Must be called when the owning view detaches or releases resources, or when reclaiming memory.
     */
    public void release() {
        mValid = false;
        mWidth = 0;
        mHeight = 0;
        mBuiltThemeId = Integer.MIN_VALUE;
        mCanvas = null;
        mBasePaint.setShader(null);
        mOrbPaint.setShader(null);
        mAuraPaint.setShader(null);
        mVignettePaint.setShader(null);
        mNoisePaint.setShader(null);
        if (mBitmap != null) {
            try {
                if (!mBitmap.isRecycled()) {
                    mBitmap.recycle();
                }
            } catch (Throwable ignored) {
            }
            mBitmap = null;
        }
    }

    /** Returns the currently cached bitmap if valid and non-recycled, otherwise {@code null}. */
    public Bitmap getCachedBitmap() {
        return (mValid && mBitmap != null && !mBitmap.isRecycled()) ? mBitmap : null;
    }

    /** Returns the most recent build time in milliseconds, or {@code -1} if never built. */
    public long getLastBuildMs() {
        return mLastBuildMs;
    }

    /** Returns total number of completed offscreen builds performed by this instance. */
    public int getBuildCount() {
        return mBuildCount;
    }

    /** Returns byte size of the currently allocated RGB_565 bitmap, or 0 if unallocated. */
    public int getAllocatedBytes() {
        if (mBitmap == null || mBitmap.isRecycled()) {
            return 0;
        }
        return mBitmap.getRowBytes() * mBitmap.getHeight();
    }

    /** Test hook: forces {@link #render} / {@link #drawToCanvas} to fail so fallback paths can be verified. */
    public void setForceFailureForTest(boolean forceFailure) {
        mForceFailureForTest = forceFailure;
    }

    private boolean ensureBuffer(int width, int height) {
        if (mBitmap != null && !mBitmap.isRecycled() && mWidth == width && mHeight == height
                && mCanvas != null) {
            return true;
        }
        if (mBitmap != null) {
            try {
                if (!mBitmap.isRecycled()) {
                    mBitmap.recycle();
                }
            } catch (Throwable ignored) {
            }
            mBitmap = null;
            mCanvas = null;
        }
        Bitmap created = Bitmap.createBitmap(width, height, Bitmap.Config.RGB_565);
        if (created == null) {
            return false;
        }
        mBitmap = created;
        mCanvas = new Canvas(created);
        mWidth = width;
        mHeight = height;
        return true;
    }

    // ------------------------------------------------------------------ Layer 2a: Ambient Light Orbs

    private void drawOrbs(Canvas canvas, StructureSpec spec, boolean night, int w, int h) {
        int count = spec.orbCount();
        for (int i = 0; i < count; i++) {
            OrbSpec orb = spec.orbAt(i);
            float cx = orb.cx * w;
            float cy = orb.cy * h;
            float radius = Math.max(2f, orb.radiusNorm * w);
            float alpha = orb.effectiveAlpha(night);
            int r = (orb.rgb >> 16) & 0xFF;
            int g = (orb.rgb >> 8) & 0xFF;
            int b = orb.rgb & 0xFF;

            mOrbColorsBuf[0] = Color.argb(clampByte(alpha * 255f), r, g, b);
            mOrbColorsBuf[1] = Color.argb(clampByte(alpha * 0.56f * 255f), r, g, b);
            mOrbColorsBuf[2] = Color.argb(clampByte(alpha * 0.16f * 255f), r, g, b);
            mOrbColorsBuf[3] = Color.argb(0, r, g, b);

            RadialGradient grad = new RadialGradient(
                    cx, cy, radius, mOrbColorsBuf, ORB_STOPS, Shader.TileMode.CLAMP);
            mOrbPaint.setShader(grad);
            canvas.drawCircle(cx, cy, radius, mOrbPaint);
        }
        mOrbPaint.setShader(null);
    }

    /**
     * Large-scale theme accent aura (radius = 60% of canvas width, peak alpha <= 18%)
     * plus four-corner radial vignette (transparent center -> 35% black at corners).
     * Baked once into the offscreen RGB_565 composite (zero per-frame shader allocations).
     */
    private void drawAmbientAuraAndVignette(Canvas canvas, CarDeckTheme.Palette palette, int w, int h) {
        if (w <= 0 || h <= 0 || palette == null) {
            return;
        }
        int acc = palette.night ? palette.accentBright : palette.accent;
        int r = Color.red(acc);
        int g = Color.green(acc);
        int b = Color.blue(acc);
        float auraR = Math.max(4f, w * 0.60f);
        float cx;
        float cy;
        if (palette.themeId == CarDeckTheme.THEME_SPORT) {
            cx = w * 0.50f;
            cy = h * 0.96f;
        } else if (palette.themeId == CarDeckTheme.THEME_SIMPLE) {
            cx = w * 0.84f;
            cy = h * 0.82f;
        } else {
            cx = w * 0.18f;
            cy = h * 0.85f;
        }
        // Peak <= 18% (0x2E = 46/255) at night, scaled down softly in day
        int peakA = palette.night ? 0x2B : 0x1A; // ~17% night / ~10% day
        mAuraColorsBuf[0] = Color.argb(peakA, r, g, b);
        mAuraColorsBuf[1] = Color.argb(peakA / 3, r, g, b);
        mAuraColorsBuf[2] = Color.argb(0, r, g, b);
        mAuraPaint.setShader(new RadialGradient(cx, cy, auraR, mAuraColorsBuf, AURA_STOPS, Shader.TileMode.CLAMP));
        canvas.drawRect(0f, 0f, w, h, mAuraPaint);
        mAuraPaint.setShader(null);

        // Four-corner radial vignette (transparent center -> 35% black at corners)
        float vCx = w * 0.5f;
        float vCy = h * 0.5f;
        float vRadius = Math.max(4f, (float) Math.hypot(vCx, vCy));
        mVignettePaint.setShader(new RadialGradient(vCx, vCy, vRadius, VIGNETTE_COLORS, VIGNETTE_STOPS, Shader.TileMode.CLAMP));
        canvas.drawRect(0f, 0f, w, h, mVignettePaint);
        mVignettePaint.setShader(null);
    }

    // ------------------------------------------------------------------ Layer 2b: Perspective Mesh

    /**
     * Volumetric haze bands: two wide soft light/dark sweeps per theme so the surface reads as
     * layered air (light in the back, dark in the front) instead of a flat gradient. Two linear
     * gradient shaders per build; no per-frame cost, no blur.
     */
    private void drawHaze(Canvas canvas, StructureSpec spec, boolean night, int w, int h) {
        int theme = spec.themeId == CarDeckTheme.THEME_SPORT ? 1
                : spec.themeId == CarDeckTheme.THEME_SIMPLE ? 2 : 0;
        float scale = night ? NIGHT_INTENSITY_SCALE : DAY_INTENSITY_SCALE;

        // Band A: main luminous sweep behind the mesh (the "back light" of the scene).
        drawHazeBand(canvas, w, h,
                theme == 0 ? 33f : theme == 1 ? 6f : 26f,
                theme == 0 ? 0.42f : theme == 1 ? 0.66f : 0.36f,
                theme == 0 ? 0.44f : theme == 1 ? 0.34f : 0.48f,
                theme == 0 ? 0xCFE3FF : theme == 1 ? 0xFFB27A : 0x9FE0F0,
                (theme == 0 ? 0.10f : theme == 1 ? 0.13f : 0.085f) * scale);

        // Band B: soft dark sweep in front (depth separation + keeps top/bottom from washing out).
        drawHazeBand(canvas, w, h,
                theme == 0 ? 33f : theme == 1 ? 6f : 26f,
                theme == 0 ? 0.96f : theme == 1 ? 0.06f : 0.98f,
                0.30f, 0x000000,
                (theme == 0 ? 0.10f : theme == 1 ? 0.12f : 0.11f) * scale);

        // Sport adds a warm horizon glow above the bottom light core.
        if (theme == 1) {
            drawHazeBand(canvas, w, h, 6f, 0.50f, 0.24f, 0xFFC08A, 0.10f * scale);
        }
    }

    private void drawHazeBand(Canvas canvas, int w, int h, float angleDeg, float centerY,
                              float thickness, int rgb, float alpha) {
        if (alpha <= 0.002f || w <= 0 || h <= 0) {
            return;
        }
        int a = Math.min(255, Math.round(alpha * 255f));
        mHazeStops[0] = 0x00000000;
        mHazeStops[1] = (a << 24) | (rgb & 0x00FFFFFF);
        mHazeStops[2] = 0x00000000;
        float cyPx = centerY * h;
        float half = Math.max(1f, thickness * h * 0.5f);
        mHazePaint.setShader(new LinearGradient(0f, cyPx - half, 0f, cyPx + half,
                mHazeStops, null, Shader.TileMode.CLAMP));
        canvas.save();
        canvas.rotate(angleDeg, w * 0.5f, cyPx);
        canvas.drawRect(-w, cyPx - half, w * 2f, cyPx + half, mHazePaint);
        canvas.restore();
    }

    private void drawMesh(Canvas canvas, StructureSpec spec, boolean night, int w, int h) {
        int rgb = night ? spec.meshRgbNight : spec.meshRgbDay;
        int r = (rgb >> 16) & 0xFF;
        int g = (rgb >> 8) & 0xFF;
        int b = rgb & 0xFF;
        float farAlpha = spec.effectiveMeshFarAlpha(night);
        float nearAlpha = spec.effectiveMeshNearAlpha(night);

        int uCount = spec.primaryCurveCount;
        int vCount = spec.secondaryCurveCount;

        // Primary curve family (constant v, sweeping u in [0, 1])
        for (int i = 0; i < uCount; i++) {
            float linearT = (uCount <= 1) ? 0.5f : (float) i / (float) (uCount - 1);
            // Perspective crowding: far side (t near 0) is denser and dimmer; near side sparser and brighter
            float v = (float) Math.pow(linearT, spec.perspectivePower);
            float depthAlpha = lerp(farAlpha, nearAlpha, linearT);
            // Soft edge taper at the outermost ribbons so boundaries melt cleanly into dark canvas
            float edgeFade = (i == 0 || i == uCount - 1) ? 0.55f : 1.0f;
            int alphaByte = clampByte(depthAlpha * edgeFade * 255f);
            if (alphaByte <= 0) {
                continue;
            }
            mMeshPaint.setColor(Color.argb(alphaByte, r, g, b));
            mMeshPaint.setStrokeWidth(lerp(0.8f, 1.15f, linearT));
            buildPrimaryCurvePath(spec.themeId, v, w, h, mWorkPath);
            canvas.drawPath(mWorkPath, mMeshPaint);
        }

        // Secondary curve family (constant u, sweeping v in [0, 1])
        for (int j = 0; j < vCount; j++) {
            float linearS = (vCount <= 1) ? 0.5f : (float) j / (float) (vCount - 1);
            float u = mapSecondaryParameter(spec.themeId, linearS);
            float ribAlpha = computeRibAlpha(spec.themeId, linearS, farAlpha, nearAlpha);
            int alphaByte = clampByte(ribAlpha * 255f);
            if (alphaByte <= 0) {
                continue;
            }
            mMeshPaint.setColor(Color.argb(alphaByte, r, g, b));
            mMeshPaint.setStrokeWidth(0.95f);
            buildSecondaryCurvePath(spec.themeId, u, w, h, mWorkPath);
            canvas.drawPath(mWorkPath, mMeshPaint);
        }
    }

    private void buildPrimaryCurvePath(int themeId, float v, int w, int h, Path out) {
        out.reset();
        for (int s = 0; s <= CURVE_SAMPLES; s++) {
            float u = (float) s / (float) CURVE_SAMPLES;
            evalSurfacePoint(themeId, u, v, w, h, mPointBuf);
            if (s == 0) {
                out.moveTo(mPointBuf[0], mPointBuf[1]);
            } else {
                out.lineTo(mPointBuf[0], mPointBuf[1]);
            }
        }
    }

    private void buildSecondaryCurvePath(int themeId, float u, int w, int h, Path out) {
        out.reset();
        for (int s = 0; s <= CURVE_SAMPLES; s++) {
            float v = (float) s / (float) CURVE_SAMPLES;
            evalSurfacePoint(themeId, u, v, w, h, mPointBuf);
            if (s == 0) {
                out.moveTo(mPointBuf[0], mPointBuf[1]);
            } else {
                out.lineTo(mPointBuf[0], mPointBuf[1]);
            }
        }
    }

    // ------------------------------------------------------------------ Layer 2c: Multi-Pass Highlight Filament

    private void drawFilament(Canvas canvas, StructureSpec spec, boolean night, int w, int h) {
        FilamentSpec fil = spec.filament;
        int rgb = night ? fil.rgbNight : fil.rgbDay;
        int r = (rgb >> 16) & 0xFF;
        int g = (rgb >> 8) & 0xFF;
        int b = rgb & 0xFF;
        float baseAlpha = fil.effectiveAlpha(night);

        buildFilamentPath(spec.themeId, w, h, mWorkPath);

        // Multi-stroke decreasing-alpha glow approximation (strictly zero BlurMaskFilter)
        float widthScale = fil.coreWidthPx / FILAMENT_GLOW_WIDTHS_PX[FILAMENT_GLOW_WIDTHS_PX.length - 1];
        for (int pass = 0; pass < FILAMENT_GLOW_WIDTHS_PX.length; pass++) {
            float passAlpha = baseAlpha * FILAMENT_GLOW_WEIGHTS[pass];
            int a = clampByte(passAlpha * 255f);
            if (a <= 0) {
                continue;
            }
            // Innermost core mixes slightly toward pure white at night for crisp specular edge
            if (pass == FILAMENT_GLOW_WIDTHS_PX.length - 1 && night) {
                int cr = (r + 255) >> 1;
                int cg = (g + 255) >> 1;
                int cb = (b + 255) >> 1;
                mFilamentPaint.setColor(Color.argb(a, cr, cg, cb));
            } else {
                mFilamentPaint.setColor(Color.argb(a, r, g, b));
            }
            mFilamentPaint.setStrokeWidth(FILAMENT_GLOW_WIDTHS_PX[pass] * widthScale);
            canvas.drawPath(mWorkPath, mFilamentPaint);
        }
    }

    private void buildFilamentPath(int themeId, int w, int h, Path out) {
        out.reset();
        final int steps = 40;
        for (int i = 0; i <= steps; i++) {
            float t = (float) i / (float) steps;
            evalFilamentPoint(themeId, t, w, h, mPointBuf);
            if (i == 0) {
                out.moveTo(mPointBuf[0], mPointBuf[1]);
            } else {
                out.lineTo(mPointBuf[0], mPointBuf[1]);
            }
        }
    }

    // ------------------------------------------------------------------ Deterministic Surface Equations

    /**
     * Maps normalized surface parameters {@code (u, v) in [0, 1]^2} to pixel coordinates
     * {@code (out[0], out[1])} for each theme's unique 3D-like mesh geometry.
     *
     * <ul>
     *   <li><b>Classic (0)</b>: Diagonal swept ribbon from upper-left toward lower-right. Far end
     *       (small {@code u}) narrows vertically; near end (large {@code u}) opens wider; organic
     *       sinusoidal crest lifts the middle like a gently lifted veil.</li>
     *   <li><b>Sport (1)</b>: Lower-third arched ribbon crowning above the bottom-center glow.
     *       Both left and right flanks dip into the bottom corners and compress in thickness,
     *       creating a taut aerodynamic wing arch.</li>
     *   <li><b>Simple (2)</b>: Top-down perspective grid plane anchored to the right 2/3 of the
     *       screen ({@code x in [0.32w, 1.02w]}). Row spacing compresses toward the bottom
     *       (horizon/receding edge) and opens toward the top, with an S-wave surface warp driven
     *       by the central filament.</li>
     * </ul>
     */
    static void evalSurfacePoint(int themeId, float u, float v, int w, int h, float[] out) {
        int id = CarDeckTheme.normalizeThemeId(themeId);
        if (id == CarDeckTheme.THEME_CLASSIC) {
            // Classic: tilted diagonal veil across the middle, narrowing at upper-left far end.
            float xNorm = lerp(-0.04f, 1.04f, u) + (v - 0.5f) * lerp(0.03f, 0.14f, u);
            float crestY = 0.34f + 0.36f * u
                    - 0.085f * (float) Math.sin(Math.PI * u)
                    + 0.025f * (float) Math.sin(2.0 * Math.PI * u);
            // Perspective band thickness widens from far-left (0.14h) to near-right (0.48h)
            float bandThickness = lerp(0.14f, 0.48f, (float) Math.pow(u, 1.25f));
            // Gentle dome uplift along the middle of the ribbon
            float warpY = -0.055f * (float) Math.sin(Math.PI * u) * (float) Math.sin(Math.PI * v);
            float yNorm = crestY + v * bandThickness + warpY;
            out[0] = xNorm * w;
            out[1] = yNorm * h;
            return;
        }

        if (id == CarDeckTheme.THEME_SPORT) {
            // Sport: arched ribbon across lower 1/3, bowing upward at center and tapering at flanks.
            float xNorm = lerp(0.02f, 0.98f, u);
            float arch = (float) Math.sin(Math.PI * u); // 0 at flanks, 1 at center
            float topEdgeY = 0.90f - 0.32f * (float) Math.pow(arch, 1.35f);
            // Ribbon depth expands toward center and pinches tight at both sides
            float depth = lerp(0.05f, 0.36f, arch);
            // Slight inward perspective pull as v goes from top edge (0) to bottom edge (1)
            float xPull = (0.5f - u) * 0.08f * v * (1.0f - arch * 0.5f);
            float yNorm = topEdgeY + v * depth
                    - 0.03f * (float) Math.sin(Math.PI * v) * arch;
            out[0] = (xNorm + xPull) * w;
            out[1] = yNorm * h;
            return;
        }

        // Simple (2): top-down perspective grid on the right 2/3, rows denser at bottom, sparser at top.
        // v = 0 at far/bottom (dense, dim), v = 1 at near/top (sparse, brighter).
        float depth = v; // 0 = bottom (far/dense), 1 = top (near/sparse)
        float yBase = lerp(0.96f, 0.06f, depth);
        // Perspective fan: bottom edge slightly narrower, top edge flares toward right
        float leftBound = lerp(0.42f, 0.32f, depth);
        float rightBound = lerp(0.98f, 1.04f, depth);
        float xBase = lerp(leftBound, rightBound, u);

        // S-curve warp centered around the diagonal S-filament path across the right plane
        float sCenterU = 0.50f + 0.14f * (float) Math.sin(Math.PI * (2.0f * depth - 1.0f));
        float distFromRidge = u - sCenterU;
        float gaussian = (float) Math.exp(-distFromRidge * distFromRidge * 14.0f);
        float warpY = -0.055f * gaussian * (float) Math.sin(Math.PI * depth);
        float warpX = 0.022f * gaussian * (float) Math.cos(Math.PI * depth);

        out[0] = (xBase + warpX) * w;
        out[1] = (yBase + warpY) * h;
    }

    /**
     * Evaluates the single highlight filament curve at {@code t in [0, 1]} so it hugs the exact
     * top crest / S-spine of each theme's mesh surface and matches {@link FilamentSpec} endpoints.
     */
    static void evalFilamentPoint(int themeId, float t, int w, int h, float[] out) {
        int id = CarDeckTheme.normalizeThemeId(themeId);
        FilamentSpec fil = specFor(id).filament;

        if (id == CarDeckTheme.THEME_CLASSIC) {
            // Sweeps from left-middle (0.04, 0.40) to bottom-right (0.94, 0.72) along top crest
            float xNorm = lerp(fil.startX, fil.endX, t);
            float yLinear = lerp(fil.startY, fil.endY, t);
            float yArc = -0.085f * (float) Math.sin(Math.PI * t)
                    + 0.022f * (float) Math.sin(2.0 * Math.PI * t);
            out[0] = xNorm * w;
            out[1] = (yLinear + yArc) * h;
            return;
        }

        if (id == CarDeckTheme.THEME_SPORT) {
            // Warm arc along the upper crest of the lower-third arched ribbon
            float xNorm = lerp(fil.startX, fil.endX, t);
            float arch = (float) Math.sin(Math.PI * t);
            float yNorm = lerp(fil.startY, fil.endY, t) - 0.30f * (float) Math.pow(arch, 1.35f);
            out[0] = xNorm * w;
            out[1] = yNorm * h;
            return;
        }

        // Simple (2): S-shaped cyan-white filament threading through the right-2/3 grid
        float xLinear = lerp(fil.startX, fil.endX, t);
        float yLinear = lerp(fil.startY, fil.endY, t);
        // Classic S-inflection: swings right in upper half, swings left in lower half
        float sOffsetX = 0.065f * (float) Math.sin(2.0 * Math.PI * t);
        float sOffsetY = -0.035f * (float) Math.sin(Math.PI * t);
        out[0] = (xLinear + sOffsetX) * w;
        out[1] = (yLinear + sOffsetY) * h;
    }

    private static float mapSecondaryParameter(int themeId, float linearS) {
        int id = CarDeckTheme.normalizeThemeId(themeId);
        if (id == CarDeckTheme.THEME_CLASSIC) {
            // Pack ribs tighter on the far-left and wider toward the near-right
            return (float) Math.pow(linearS, 1.40f);
        }
        if (id == CarDeckTheme.THEME_SPORT) {
            // Symmetric density: slightly tighter toward outer flanks, open over the central crest
            float centered = linearS * 2.0f - 1.0f; // [-1, 1]
            float sign = centered < 0f ? -1f : 1f;
            float curved = sign * (float) Math.pow(Math.abs(centered), 0.82f);
            return (curved + 1.0f) * 0.5f;
        }
        // Simple: slightly denser toward the left edge of the right-2/3 plane
        return (float) Math.pow(linearS, 1.15f);
    }

    private static float computeRibAlpha(int themeId, float linearS, float farAlpha, float nearAlpha) {
        int id = CarDeckTheme.normalizeThemeId(themeId);
        // Transverse ribs stay subtly softer than primary perspective curves (75% weight)
        float mid = lerp(farAlpha, nearAlpha, 0.55f) * 0.78f;
        if (id == CarDeckTheme.THEME_CLASSIC) {
            return lerp(farAlpha * 0.75f, nearAlpha * 0.82f, linearS);
        }
        if (id == CarDeckTheme.THEME_SPORT) {
            // Brighter over the central bottom glow, fading into black on both flanks
            float arch = (float) Math.sin(Math.PI * linearS);
            return lerp(farAlpha * 0.35f, nearAlpha * 0.85f, arch);
        }
        // Simple: gentle fade at far left/right edges of the plane
        float arch = (float) Math.sin(Math.PI * linearS);
        return mid * (0.45f + 0.55f * arch);
    }

    private static float lerp(float a, float b, float t) {
        return a + (b - a) * t;
    }

    private static int clampByte(float v) {
        int n = Math.round(v);
        if (n < 0) return 0;
        if (n > 255) return 255;
        return n;
    }
}
