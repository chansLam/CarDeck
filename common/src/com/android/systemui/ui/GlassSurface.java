package com.android.systemui.ui;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.RadialGradient;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.StateListDrawable;
import android.view.View;

/**
 * Unified iOS 26 Liquid Glass optical surface for CarDeck (API 19 compatible, zero RenderScript,
 * zero resource bitmap decoding, zero per-frame allocations in {@link #draw(Canvas)}, lazy
 * micro-frost noise tile init on first draw).
 *
 * <p>Optical drawing pipeline:
 * <ol>
 *   <li>Optional translucent base layer for overlays/shades/HUDs/dialogs or scrims; cards,
 *       capsules, status pills, and interactive Liquid Glass buttons use {@code 0%} opaque base
 *       so the atmospheric backdrop visibly refracts through;</li>
 *   <li>Subtle outer contact hairline shadow separating curved floating glass from light walls;</li>
 *   <li>Vertical translucent glass body + upper specular veil + top-left convex lens dome sheen +
 *       opposite bottom-right chromatic caustic bounce;</li>
 *   <li>Silky low-contrast procedural monochrome micro-frost grain (shared 64x64 {@link BitmapShader});</li>
 *   <li>Curved inner refractive thickness band + continuous diagonal outer specular meniscus rim
 *       wrapping the full rounded perimeter + delicate 1 px theme-accent chromatic dispersion rim.</li>
 * </ol>
 */
public class GlassSurface extends Drawable {
    private static volatile long sStartupDrawMs = -1L;

    /** Legacy / reference content card fill opacity tier (18%). */
    public static final float ALPHA_CARD = 0.18f;
    /** Legacy / reference overlay / HUD / dialog fill opacity tier (24%). */
    public static final float ALPHA_HUD = 0.24f;
    /** Default procedural frost grain opacity (5.0%, tactile micro-frost within 3%–6%). */
    public static final float DEFAULT_NOISE_ALPHA = 0.050f;
    /** Minimum allowed glass tint alpha. */
    public static final float MIN_GLASS_ALPHA = 0.10f;
    /** Maximum allowed glass tint alpha. */
    public static final float MAX_GLASS_ALPHA = 0.34f;
    /** Minimum allowed grain noise alpha. */
    public static final float MIN_NOISE_ALPHA = 0.03f;
    /** Maximum allowed grain noise alpha. */
    public static final float MAX_NOISE_ALPHA = 0.06f;

    /** Card / capsule vertical glass fill alpha stops (iOS dual-layer translucency). */
    public static final float CARD_TOP_ALPHA_DAY = 0.20f;
    public static final float CARD_BOTTOM_ALPHA_DAY = 0.10f;
    public static final float CARD_TOP_ALPHA_NIGHT = 0.26f;
    public static final float CARD_BOTTOM_ALPHA_NIGHT = 0.12f;

    /** Inset pill vertical glass fill alpha stops (controls inside overlays — uniform across full width). */
    public static final float INSET_TOP_ALPHA_DAY = 0.09f;
    public static final float INSET_BOTTOM_ALPHA_DAY = 0.07f;
    public static final float INSET_TOP_ALPHA_NIGHT = 0.11f;
    public static final float INSET_BOTTOM_ALPHA_NIGHT = 0.09f;

    /** Top inner specular highlight & bottom dark bevel edge opacities. */
    public static final float HIGHLIGHT_TOP_ALPHA_DAY = 0.34f;
    public static final float HIGHLIGHT_TOP_ALPHA_NIGHT = 0.35f;
    public static final float EDGE_BOTTOM_ALPHA_DAY = 0.12f;
    public static final float EDGE_BOTTOM_ALPHA_NIGHT = 0.28f;

    /** Monochrome base layer color for overlays at night (pure black). */
    public static final int BASE_OVERLAY_COLOR_NIGHT = 0xFF000000;
    /** Monochrome base layer color for overlays by day (pure white). */
    public static final int BASE_OVERLAY_COLOR_DAY = 0xFFFFFFFF;
    /** Translucent base layer opacity for overlays (panels / HUDs / dialogs) at night. */
    public static final float BASE_OVERLAY_ALPHA_NIGHT = 0.82f;
    /** Translucent base layer opacity for overlays (panels / HUDs / dialogs) by day. */
    public static final float BASE_OVERLAY_ALPHA_DAY = 0.84f;
    /** Full-screen scrim opacity (desktop dimming behind shade / recents). */
    public static final float BASE_SCRIM_ALPHA = 0.38f;
    /** Cards and capsules carry no opaque backing — background light bands shine directly through. */
    public static final float BASE_CARD_ALPHA_DAY = 0f;
    public static final float BASE_CARD_ALPHA_NIGHT = 0f;
    /** Base opacity for the full-shade glass columns (Control Center / notification shade). */
    public static final float SHADE_ALPHA_DAY = 0.93f;
    public static final float SHADE_ALPHA_NIGHT = 0.90f;

    /** Surface tier kind. */
    public static final int BASE_KIND_NONE = 0;
    public static final int BASE_KIND_OVERLAY = 1;
    public static final int BASE_KIND_CARD = 2;
    public static final int BASE_KIND_SCRIM = 3;
    public static final int BASE_KIND_INSET = 4;
    public static final int BASE_KIND_STRIP = 5;
    public static final int BASE_KIND_SHADE = 6;
    public static final int BASE_KIND_BUTTON = 7;
    public static final int BASE_KIND_STATUS_PILL = 8;

    /** Border stroke width in physical px (legacy constant kept for getter contract; visual border uses {@link #VISUAL_STROKE_WIDTH_PX}). */
    public static final float STROKE_WIDTH_PX = 0.5f;
    /** Visual border stroke width in physical px per style-ref (2 px theme cardStroke). */
    public static final float VISUAL_STROKE_WIDTH_PX = 2.0f;
    /** Accent gradient border starting opacity (55% = 0x8C / 255). */
    public static final float STROKE_GRADIENT_START_ALPHA = 0.55f;
    /** Accent gradient border ending opacity (0%, transparent). */
    public static final float STROKE_GRADIENT_END_ALPHA = 0f;

    /** Standard corner radii in physical px (unified 24 px card/HUD/dialog radius per style-ref). */
    public static final int RADIUS_LARGE_CARD = 24;
    public static final int RADIUS_SMALL_HUD = 24;
    public static final int RADIUS_CAPSULE = 32;
    public static final int RADIUS_DIALOG = 24;

    /** Hairline edge modes for full-bleed strip surfaces (e.g., navigation bar, status bar). */
    public static final int EDGE_NONE = 0;
    public static final int EDGE_RIGHT = 1;
    public static final int EDGE_TOP = 2;
    public static final int EDGE_BOTTOM = 3;

    /** Fixed optical shader stop arrays (cached to keep draw() allocation-free). */
    private static final float[] SPECULAR_RIM_STOPS = {0f, 0.32f, 0.66f, 1f};
    /**
     * Top rim sweep stops across the card width:
     * corner (12-15% of peak) -> end shoulder (28-32%) -> highlight band peak slightly right of
     * center (58%, within 45%-70%) -> right shoulder (35%) -> corner (12-15%).
     */
    private static final float[] RIM_SWEEP_STOPS = {0f, 0.12f, 0.45f, 0.58f, 0.70f, 0.88f, 1f};
    /** Bottom rim sweep stops for large outer containers (OVERLAY / SHADE), dimmer than top. */
    private static final float[] BOTTOM_RIM_SWEEP_STOPS = {0f, 0.16f, 0.50f, 0.84f, 1f};
    private static final float[] INNER_RIM_STOPS = {0f, 0.42f, 1f};
    private static final float[] DOME_STOPS = {0f, 0.52f, 1f};
    private static final float[] BOUNCE_STOPS = {0f, 0.60f, 1f};
    private static final float[] CARD_FILL_STOPS = {0f, 0.48f, 1f};
    private static final float[] STROKE_GRADIENT_STOPS = {0f, 0.50f, 1f};
    private static final float[] GLOW_RADIAL_STOPS = {0f, 0.55f, 1f};
    /** Bottom half-disc glow: bright at the border, gone by roughly two thirds of the height. */
    private static final float[] SEMI_GLOW_STOPS = {0f, 0.45f, 1f};

    /** Cool-white specular rim base colors (night #E8ECF3, day #F4F7FA). */
    private static final int RIM_COLOR_NIGHT = 0xFFE8ECF3;
    private static final int RIM_COLOR_DAY = 0xFFF4F7FA;

    /** Top highlight band height in px (6%-10% white sheen decaying to transparent over 8 px). */
    public static final float SHEEN_BAND_HEIGHT_PX = 8.0f;

    /** Shared procedural 64x64 frost noise tile, allocated lazily on first draw(). */
    private static final int NOISE_TILE_PX = 64;
    private static volatile Bitmap sNoiseBitmap;
    private static volatile BitmapShader sNoiseShader;

    private float mCornerRadiusPx;
    private int mTintColor;
    private float mAlphaScale;
    private int mStrokeColor;
    private float mNoiseAlpha;
    private boolean mHighlightTop;
    private boolean mNight;
    private int mHairlineEdge;
    private int mDrawableAlpha = 255;

    private final Paint mBackdropPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Paint mFrostVeilPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mBasePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mOuterShadowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mSheenPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mDomePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mBouncePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mNoisePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mInnerRimPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mSpecularRimPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mStrokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mHighlightPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mBottomEdgePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    /** Pre-allocated paints for > 6 cards GPU degradation mode (zero per-frame allocations). */
    private final Paint mDegradedFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mDegradedBorderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    /**
     * When visible glass card count on screen exceeds {@link #DEGRADE_CARD_THRESHOLD} (6),
     * cards degrade to translucent solid + 1 px highlight border to protect Vivante GC2000 fillrate.
     */
    public static final int DEGRADE_CARD_THRESHOLD = 6;
    private static volatile int sVisibleGlassCardCount = 0;

    /** Reports how many visible glass cards are concurrently on screen. */
    public static void setVisibleGlassCardCount(int count) {
        sVisibleGlassCardCount = Math.max(0, count);
    }

    public static int getVisibleGlassCardCount() {
        return sVisibleGlassCardCount;
    }

    /** True when the global visible glass card count exceeds {@link #DEGRADE_CARD_THRESHOLD}. */
    public static boolean isDegradedMode() {
        return sVisibleGlassCardCount > DEGRADE_CARD_THRESHOLD;
    }

    private final RectF mBoundsRect = new RectF();
    private final RectF mStrokeRect = new RectF();
    private final RectF mInnerRimRect = new RectF();
    private final RectF mSheenClipRect = new RectF();
    private final Matrix mDomeMatrix = new Matrix();
    private final Matrix mBackdropMatrix = new Matrix();
    private final int[] mScreenLoc = new int[2];
    private BitmapShader mBackdropShader;
    private int mBackdropVersion = -1;
    private int mLastBackdropLocX = Integer.MIN_VALUE;
    private int mLastBackdropLocY = Integer.MIN_VALUE;
    private float mLastBackdropScaleX = -1f;
    private float mLastBackdropScaleY = -1f;

    private float mLastFillHeight = -1f;
    private boolean mFillDirty = true;
    private float mLastSheenHeight = -1f;
    private boolean mSheenDirty = true;
    private float mLastStrokeW = -1f;
    private float mLastStrokeH = -1f;
    private boolean mStrokeDirty = true;
    private float mLastOpticsW = -1f;
    private float mLastOpticsH = -1f;
    private boolean mOpticsDirty = true;
    private boolean mNoiseBound = false;

    /** Monochrome base layer drawn under the translucent tint (overlays & scrims only). */
    private int mBaseColor = 0;
    private float mBaseAlpha = 0f;
    private boolean mBaseFollowsPalette = false;
    private int mBaseKind = BASE_KIND_CARD;

    /** Interactive Liquid Glass button / tile / selection configuration. */
    private boolean mButtonAccentTinted = false;
    private boolean mButtonPressed = false;
    private boolean mSelected = false;
    private boolean mAccentGlow = false;
    private boolean mActiveTile = false;
    private int mButtonColor = 0;
    private int mButtonBrightColor = 0;
    private int mAccentColor = 0xFF4A86B9;
    private int mAccentBrightColor = 0xFF76A4CA;
    private int mAccentSoftColor = 0x334A86B9;
    private int mChipFillColor = 0x24FFFFFF;
    private int mSheenTopColor = 0x59FFFFFF;
    private int mRefractAccent = 0xFF60A5FA;
    private final Paint mInnerGlowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    /** Accent halo hugging the inner edge of lit elements (3 nested strokes, no blur). */
    private final Paint mInnerHaloPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF mInnerHaloRect = new RectF();
    private final Paint mInnerHighlightPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mTopHairlinePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    /** Specular rim sweep: horizontal gradient along the top edge, peaks at 45%-70%, dies at corners. */
    private final Paint mRimSweepPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final int[] mRimSweepColorsBuf = new int[7];
    private float mLastRimSweepW = -1f;
    private float mLastRimSweepH = -1f;
    private boolean mRimSweepDirty = true;
    /** Secondary bottom rim sweep for large outer containers (OVERLAY / SHADE). */
    private final Paint mBottomRimSweepPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final int[] mBottomRimSweepColorsBuf = new int[5];
    private final RectF mRimClipRect = new RectF();
    private final RectF mInnerHighlightRect = new RectF();
    private final RectF mGlowRect = new RectF();
    private final int[] mFillColorsBuf = new int[3];
    private final int[] mStrokeColorsBuf = new int[3];
    private final int[] mGlowColorsBuf = new int[3];
    private final Matrix mGlowMatrix = new Matrix();
    private float mLastGlowW = -1f;
    private float mLastGlowH = -1f;
    private boolean mGlowDirty = true;
    /** Semicircular glow sunk into the bottom edge centre of lit elements (reference component look). */
    private final Paint mSemiGlowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final int[] mSemiGlowColorsBuf = new int[3];
    private final Matrix mSemiGlowMatrix = new Matrix();
    private float mLastSemiW = -1f;
    private float mLastSemiH = -1f;
    private boolean mSemiDirty = true;

    public GlassSurface(float cornerRadiusPx, int tintColor, float alphaScale,
                        int strokeColor, float noiseAlpha, boolean highlightTop) {
        this(cornerRadiusPx, tintColor, alphaScale, strokeColor, noiseAlpha,
                highlightTop, EDGE_NONE, isNightTint(tintColor));
    }

    public GlassSurface(float cornerRadiusPx, int tintColor, float alphaScale,
                        int strokeColor, float noiseAlpha, boolean highlightTop,
                        int hairlineEdge, boolean night) {
        mCornerRadiusPx = Math.max(0f, cornerRadiusPx);
        mTintColor = tintColor;
        mAlphaScale = clamp(alphaScale, MIN_GLASS_ALPHA, MAX_GLASS_ALPHA);
        mStrokeColor = strokeColor;
        mNoiseAlpha = clamp(noiseAlpha, MIN_NOISE_ALPHA, MAX_NOISE_ALPHA);
        mHighlightTop = highlightTop;
        mHairlineEdge = hairlineEdge;
        mNight = night;
        mSheenTopColor = night ? 0x59FFFFFF : 0x8CFFFFFF;
        mChipFillColor = night ? 0x24FFFFFF : 0x1F141820;
        if (strokeColor != 0) {
            mRefractAccent = strokeColor;
        }

        mBackdropPaint.setStyle(Paint.Style.FILL);
        mFrostVeilPaint.setStyle(Paint.Style.FILL);
        mBasePaint.setStyle(Paint.Style.FILL);
        mOuterShadowPaint.setStyle(Paint.Style.STROKE);
        mOuterShadowPaint.setStrokeWidth(0.6f);
        mFillPaint.setStyle(Paint.Style.FILL);
        mSheenPaint.setStyle(Paint.Style.FILL);
        mDomePaint.setStyle(Paint.Style.FILL);
        mBouncePaint.setStyle(Paint.Style.FILL);
        mNoisePaint.setStyle(Paint.Style.FILL);
        mInnerRimPaint.setStyle(Paint.Style.STROKE);
        mInnerRimPaint.setStrokeWidth(1.0f);
        mSpecularRimPaint.setStyle(Paint.Style.STROKE);
        mSpecularRimPaint.setStrokeWidth(0.7f);
        mStrokePaint.setStyle(Paint.Style.STROKE);
        mStrokePaint.setStrokeWidth(VISUAL_STROKE_WIDTH_PX);
        mHighlightPaint.setStyle(Paint.Style.STROKE);
        mHighlightPaint.setStrokeWidth(1.0f);
        mBottomEdgePaint.setStyle(Paint.Style.STROKE);
        mBottomEdgePaint.setStrokeWidth(STROKE_WIDTH_PX);
        mDegradedFillPaint.setStyle(Paint.Style.FILL);
        mDegradedBorderPaint.setStyle(Paint.Style.STROKE);
        mDegradedBorderPaint.setStrokeWidth(VISUAL_STROKE_WIDTH_PX);
        mInnerGlowPaint.setStyle(Paint.Style.FILL);
        mInnerHaloPaint.setStyle(Paint.Style.STROKE);
        mSemiGlowPaint.setStyle(Paint.Style.FILL);
        mInnerHighlightPaint.setStyle(Paint.Style.STROKE);
        mInnerHighlightPaint.setStrokeWidth(1.0f);
        mTopHairlinePaint.setStyle(Paint.Style.STROKE);
        mTopHairlinePaint.setStrokeWidth(1.0f);
        mRimSweepPaint.setStyle(Paint.Style.STROKE);
        mRimSweepPaint.setStrokeWidth(VISUAL_STROKE_WIDTH_PX);
        mBottomRimSweepPaint.setStyle(Paint.Style.STROKE);
        mBottomRimSweepPaint.setStrokeWidth(VISUAL_STROKE_WIDTH_PX);
        if (strokeColor != 0) {
            mAccentColor = 0xFF000000 | (strokeColor & 0x00FFFFFF);
            mAccentBrightColor = brightenColor(mAccentColor, 0.18f);
            mAccentSoftColor = Color.argb(0x33, Color.red(strokeColor), Color.green(strokeColor), Color.blue(strokeColor));
        }
        syncPaintColors();
    }

    private void bindPaletteTokens(CarDeckTheme.Palette p) {
        mSheenTopColor = p.cardSheenTop;
        mChipFillColor = p.chipFill;
        mAccentColor = p.accent;
        mAccentBrightColor = p.accentBright;
        mAccentSoftColor = p.accentSoft;
        mRefractAccent = CarDeckTheme.activeAccent(p);
    }

    /** Content card tier: vertical glass gradient + theme shimmer, 2 px vertical gradient stroke, 8 px waxed top sheen. */
    public static GlassSurface forCard(CarDeckTheme.Palette palette, float cornerRadiusPx) {
        CarDeckTheme.Palette p = palette != null ? palette : CarDeckTheme.palette(CarDeckTheme.THEME_CLASSIC, true);
        GlassSurface surface = new GlassSurface(cornerRadiusPx, p.glassTint, ALPHA_CARD,
                p.cardStroke, DEFAULT_NOISE_ALPHA, true, EDGE_NONE, p.night);
        surface.mBaseKind = BASE_KIND_CARD;
        surface.bindPaletteTokens(p);
        surface.setBaseColor(
                p.night ? BASE_OVERLAY_COLOR_NIGHT : BASE_OVERLAY_COLOR_DAY,
                p.night ? BASE_CARD_ALPHA_NIGHT : BASE_CARD_ALPHA_DAY,
                true);
        return surface;
    }

    /** App-grid card surface using the same translucent glass and directional rim as home cards. */
    public static GlassSurface forAppCell(CarDeckTheme.Palette palette, float cornerRadiusPx) {
        return forCard(palette, cornerRadiusPx);
    }

    /** Compatibility overload using the default night palette. */
    public static GlassSurface forAppCell(float cornerRadiusPx) {
        return forAppCell(CarDeckTheme.palette(CarDeckTheme.THEME_CLASSIC, true), cornerRadiusPx);
    }

    public static GlassSurface forCard(Context context, float cornerRadiusPx) {
        return forCard(CarDeckTheme.current(context), cornerRadiusPx);
    }

    /** Overlay tier: panels, HUDs and dialogs — vertical glass gradient + 2 px vertical gradient stroke + 8 px top sheen. */
    public static GlassSurface forOverlay(CarDeckTheme.Palette palette, float cornerRadiusPx) {
        CarDeckTheme.Palette p = palette != null ? palette : CarDeckTheme.palette(CarDeckTheme.THEME_CLASSIC, true);
        GlassSurface surface = new GlassSurface(cornerRadiusPx, p.glassTint, ALPHA_HUD,
                p.cardStroke, DEFAULT_NOISE_ALPHA, true, EDGE_NONE, p.night);
        surface.mBaseKind = BASE_KIND_OVERLAY;
        surface.bindPaletteTokens(p);
        surface.setBaseColor(
                p.night ? BASE_OVERLAY_COLOR_NIGHT : BASE_OVERLAY_COLOR_DAY,
                p.night ? BASE_OVERLAY_ALPHA_NIGHT : BASE_OVERLAY_ALPHA_DAY,
                true);
        return surface;
    }

    public static GlassSurface forHud(CarDeckTheme.Palette palette, float cornerRadiusPx) {
        return forOverlay(palette, cornerRadiusPx);
    }

    public static GlassSurface forHud(Context context, float cornerRadiusPx) {
        return forHud(CarDeckTheme.current(context), cornerRadiusPx);
    }

    /** Full-shade tier for the Control Center / notification columns. */
    public static GlassSurface forShade(CarDeckTheme.Palette palette, float cornerRadiusPx) {
        CarDeckTheme.Palette p = palette != null ? palette : CarDeckTheme.palette(CarDeckTheme.THEME_CLASSIC, true);
        GlassSurface surface = new GlassSurface(cornerRadiusPx, p.glassTint, ALPHA_HUD,
                p.cardStroke, DEFAULT_NOISE_ALPHA, true, EDGE_NONE, p.night);
        surface.mBaseKind = BASE_KIND_SHADE;
        surface.bindPaletteTokens(p);
        surface.setBaseColor(
                p.night ? BASE_OVERLAY_COLOR_NIGHT : BASE_OVERLAY_COLOR_DAY,
                p.night ? SHADE_ALPHA_NIGHT : SHADE_ALPHA_DAY,
                true);
        return surface;
    }

    /** Floating capsule tier (e.g., embedded left rail): same translucent glass as cards. */
    public static GlassSurface forCapsule(CarDeckTheme.Palette palette, float cornerRadiusPx) {
        return forCard(palette, cornerRadiusPx);
    }

    /** Recessed / inset glass pill tier for interactive controls placed inside frosted overlays. */
    public static GlassSurface forInset(CarDeckTheme.Palette palette, float cornerRadiusPx) {
        CarDeckTheme.Palette p = palette != null ? palette : CarDeckTheme.palette(CarDeckTheme.THEME_CLASSIC, true);
        GlassSurface surface = new GlassSurface(cornerRadiusPx, p.glassTint, ALPHA_CARD,
                p.cardStroke, MIN_NOISE_ALPHA, true, EDGE_NONE, p.night);
        surface.mBaseKind = BASE_KIND_INSET;
        surface.bindPaletteTokens(p);
        surface.mStrokePaint.setStrokeWidth(1.0f);
        surface.setBaseColor(0, 0f, false);
        return surface;
    }

    public static GlassSurface forDialog(CarDeckTheme.Palette palette, float cornerRadiusPx) {
        return forOverlay(palette, cornerRadiusPx);
    }

    /** Full-bleed translucent glass strip (status bar / edge rail) with single hairline edge. */
    public static GlassSurface forStrip(CarDeckTheme.Palette palette, int hairlineEdge) {
        CarDeckTheme.Palette p = palette != null ? palette : CarDeckTheme.palette(CarDeckTheme.THEME_CLASSIC, true);
        GlassSurface surface = new GlassSurface(0f, p.glassTint, ALPHA_HUD,
                p.cardStroke, MIN_NOISE_ALPHA, false, hairlineEdge, p.night);
        surface.mBaseKind = BASE_KIND_STRIP;
        surface.bindPaletteTokens(p);
        surface.setBaseColor(0, 0f, false);
        return surface;
    }

    /** Full-screen translucent dimming scrim behind Control Center / Recents. */
    public static GlassSurface forScrim(CarDeckTheme.Palette palette) {
        CarDeckTheme.Palette p = palette != null ? palette : CarDeckTheme.palette(CarDeckTheme.THEME_CLASSIC, true);
        GlassSurface surface = new GlassSurface(0f, 0x00000000, MIN_GLASS_ALPHA,
                0, MIN_NOISE_ALPHA, false, EDGE_NONE, p.night);
        surface.mBaseKind = BASE_KIND_SCRIM;
        surface.setBaseColor(
                p.night ? BASE_OVERLAY_COLOR_NIGHT : BASE_OVERLAY_COLOR_DAY,
                BASE_SCRIM_ALPHA,
                true);
        return surface;
    }

    /**
     * Floating glass status/indicator capsule pill (auto-clamps corner radius to h/2).
     */
    public static GlassSurface forStatusPill(CarDeckTheme.Palette palette) {
        CarDeckTheme.Palette p = palette != null ? palette : CarDeckTheme.palette(CarDeckTheme.THEME_CLASSIC, true);
        GlassSurface surface = new GlassSurface(999f, p.glassTint, ALPHA_CARD,
                p.cardStroke, MIN_NOISE_ALPHA, true, EDGE_NONE, p.night);
        surface.mBaseKind = BASE_KIND_STATUS_PILL;
        surface.bindPaletteTokens(p);
        surface.setBaseColor(0, 0f, false);
        return surface;
    }

    /**
     * Quick-tile surface per HUD spec (#5):
     * active = solid accent fill + 1 px light hairline;
     * inactive = vertical glass fill + 1 px white 20% border.
     */
    public static GlassSurface forTile(CarDeckTheme.Palette palette, boolean active,
                                       boolean pressed, float cornerRadiusPx) {
        CarDeckTheme.Palette p = palette != null ? palette : CarDeckTheme.palette(CarDeckTheme.THEME_CLASSIC, true);
        int stroke = active ? p.cardStroke : 0x33FFFFFF;
        GlassSurface surface = new GlassSurface(cornerRadiusPx, p.glassTint, ALPHA_CARD,
                stroke, MIN_NOISE_ALPHA, true, EDGE_NONE, p.night);
        surface.mBaseKind = BASE_KIND_BUTTON;
        surface.mActiveTile = true;
        surface.mSelected = active;
        surface.mAccentGlow = active;
        surface.mButtonAccentTinted = active;
        surface.mButtonPressed = pressed;
        surface.mButtonColor = p.accent;
        surface.mButtonBrightColor = p.accentBright;
        surface.bindPaletteTokens(p);
        surface.mStrokePaint.setStrokeWidth(1.0f);
        surface.setBaseColor(0, 0f, false);
        return surface;
    }

    /** StateListDrawable for quick-settings / rail / control-center tiles. */
    public static StateListDrawable forTileSelector(CarDeckTheme.Palette palette, boolean active,
                                                    float cornerRadiusPx) {
        StateListDrawable sld = new StateListDrawable();
        sld.addState(new int[]{android.R.attr.state_pressed},
                forTile(palette, active, true, cornerRadiusPx));
        sld.addState(new int[]{},
                forTile(palette, active, false, cornerRadiusPx));
        return sld;
    }

    /**
     * Interactive glass button / pill / circular orb surface.
     * Primary (accentTinted=true): 135° accentBright -> accent gradient + 1 px white 55% inner highlight + soft glow.
     * Secondary (accentTinted=false): glass gradient fill + 1 px accent 30% stroke.
     */
    public static GlassSurface forGlassButton(CarDeckTheme.Palette palette, boolean accentTinted,
                                              boolean pressed, float cornerRadiusPx) {
        CarDeckTheme.Palette p = palette != null ? palette : CarDeckTheme.palette(CarDeckTheme.THEME_CLASSIC, true);
        int activeAcc = CarDeckTheme.activeAccent(p);
        // Component-library buttons carry a hairline light edge, never an accent ring.
        int rim = accentTinted
                ? Color.argb(0x5C, Color.red(p.accentBright), Color.green(p.accentBright), Color.blue(p.accentBright))
                : 0x3DFFFFFF;
        GlassSurface surface = new GlassSurface(cornerRadiusPx, p.glassTint, ALPHA_CARD,
                rim, MIN_NOISE_ALPHA, true, EDGE_NONE, p.night);
        surface.mBaseKind = BASE_KIND_BUTTON;
        surface.mButtonAccentTinted = accentTinted;
        surface.mSelected = accentTinted;
        surface.mAccentGlow = accentTinted;
        surface.mButtonPressed = pressed;
        surface.mButtonColor = p.accent;
        surface.mButtonBrightColor = p.accentBright;
        surface.bindPaletteTokens(p);
        surface.mStrokePaint.setStrokeWidth(1.0f);
        surface.setBaseColor(0, 0f, false);
        return surface;
    }

    /** Interactive glass button tinted with an explicit semantic color (e.g. danger). */
    public static GlassSurface forGlassButton(CarDeckTheme.Palette palette, int customTintColor,
                                              boolean pressed, float cornerRadiusPx) {
        CarDeckTheme.Palette p = palette != null ? palette : CarDeckTheme.palette(CarDeckTheme.THEME_CLASSIC, true);
        int bright = brightenColor(customTintColor, 0.18f);
        int rim = 0x3DFFFFFF;
        GlassSurface surface = new GlassSurface(cornerRadiusPx, p.glassTint, ALPHA_CARD,
                rim, MIN_NOISE_ALPHA, true, EDGE_NONE, p.night);
        surface.mBaseKind = BASE_KIND_BUTTON;
        surface.mButtonAccentTinted = true;
        surface.mSelected = true;
        surface.mAccentGlow = true;
        surface.mButtonPressed = pressed;
        surface.mButtonColor = customTintColor;
        surface.mButtonBrightColor = bright;
        surface.bindPaletteTokens(p);
        surface.mAccentColor = customTintColor;
        surface.mAccentBrightColor = bright;
        surface.mAccentSoftColor = Color.argb(0x33, Color.red(customTintColor), Color.green(customTintColor), Color.blue(customTintColor));
        surface.mRefractAccent = bright;
        surface.setBaseColor(0, 0f, false);
        return surface;
    }

    /** StateListDrawable wrapping normal & pressed iOS 26 Liquid Glass button states. */
    public static StateListDrawable forGlassButtonSelector(CarDeckTheme.Palette palette,
                                                           boolean accentTinted,
                                                           float cornerRadiusPx) {
        StateListDrawable sld = new StateListDrawable();
        sld.addState(new int[]{android.R.attr.state_pressed},
                forGlassButton(palette, accentTinted, true, cornerRadiusPx));
        sld.addState(new int[]{},
                forGlassButton(palette, accentTinted, false, cornerRadiusPx));
        return sld;
    }

    /** StateListDrawable wrapping normal & pressed custom-tinted Liquid Glass button states. */
    public static StateListDrawable forGlassButtonSelector(CarDeckTheme.Palette palette,
                                                           int customTintColor,
                                                           float cornerRadiusPx) {
        StateListDrawable sld = new StateListDrawable();
        sld.addState(new int[]{android.R.attr.state_pressed},
                forGlassButton(palette, customTintColor, true, cornerRadiusPx));
        sld.addState(new int[]{},
                forGlassButton(palette, customTintColor, false, cornerRadiusPx));
        return sld;
    }

    /** Convenience factory for circular Liquid Glass orb buttons (e.g. AC +/- and Media controls). */
    public static GlassSurface forLiquidOrb(CarDeckTheme.Palette palette, boolean accentTinted,
                                            boolean pressed) {
        return forGlassButton(palette, accentTinted, pressed, 999f);
    }

    /** Convenience factory for single-state Liquid Glass pill buttons / row highlights. */
    public static GlassSurface forPillButton(CarDeckTheme.Palette palette, boolean accentTinted,
                                             float cornerRadiusPx, boolean pressed) {
        return forGlassButton(palette, accentTinted, pressed, cornerRadiusPx);
    }

    /** Convenience StateListDrawable factory for interactive Liquid Glass pill buttons. */
    public static StateListDrawable pillButtonDrawable(CarDeckTheme.Palette palette,
                                                       boolean accentTinted,
                                                       float cornerRadiusPx) {
        return forGlassButtonSelector(palette, accentTinted, cornerRadiusPx);
    }

    /** Updates tint/stroke/sheen/base in place when the active theme or day/night mode changes. */
    public void applyTheme(CarDeckTheme.Palette palette) {
        if (palette == null) return;
        mNight = palette.night;
        bindPaletteTokens(palette);
        if (mBaseKind == BASE_KIND_BUTTON) {
            mTintColor = palette.glassTint;
            mButtonColor = palette.accent;
            mButtonBrightColor = palette.accentBright;
            if (mActiveTile) {
                mStrokeColor = mSelected ? 0x59FFFFFF : 0x33FFFFFF;
                mStrokePaint.setStrokeWidth(1.0f);
            } else {
                mStrokeColor = mButtonAccentTinted
                        ? Color.argb(0x99, Color.red(palette.accentBright),
                                Color.green(palette.accentBright), Color.blue(palette.accentBright))
                        : Color.argb(0x4D, Color.red(palette.accent),
                                Color.green(palette.accent), Color.blue(palette.accent));
                mStrokePaint.setStrokeWidth(mButtonAccentTinted ? VISUAL_STROKE_WIDTH_PX : 1.0f);
            }
        } else if (mBaseKind == BASE_KIND_SCRIM) {
            mTintColor = 0x00000000;
            mStrokeColor = 0;
        } else {
            mTintColor = palette.glassTint;
            mStrokeColor = palette.cardStroke;
            if (mBaseKind == BASE_KIND_INSET) {
                mStrokePaint.setStrokeWidth(mSelected ? VISUAL_STROKE_WIDTH_PX : 1.0f);
            } else {
                mStrokePaint.setStrokeWidth(VISUAL_STROKE_WIDTH_PX);
            }
        }
        if (mBaseFollowsPalette) {
            int baseColor = palette.night ? BASE_OVERLAY_COLOR_NIGHT : BASE_OVERLAY_COLOR_DAY;
            float baseAlpha;
            if (mBaseKind == BASE_KIND_CARD) {
                baseAlpha = palette.night ? BASE_CARD_ALPHA_NIGHT : BASE_CARD_ALPHA_DAY;
            } else if (mBaseKind == BASE_KIND_SCRIM) {
                baseAlpha = BASE_SCRIM_ALPHA;
            } else if (mBaseKind == BASE_KIND_OVERLAY) {
                baseAlpha = palette.night ? BASE_OVERLAY_ALPHA_NIGHT : BASE_OVERLAY_ALPHA_DAY;
            } else if (mBaseKind == BASE_KIND_SHADE) {
                baseAlpha = palette.night ? SHADE_ALPHA_NIGHT : SHADE_ALPHA_DAY;
            } else {
                baseAlpha = mBaseAlpha;
            }
            setBaseColor(baseColor, baseAlpha, true);
        }
        mFillDirty = true;
        mSheenDirty = true;
        mStrokeDirty = true;
        mOpticsDirty = true;
        mGlowDirty = true;
        mSemiDirty = true;
        mRimSweepDirty = true;
        syncPaintColors();
        invalidateSelf();
    }

    /** Marks a card/tile as selected (switches top glass tint to accent 18% + adds 1 px inner white highlight + soft glow). */
    public void setSelected(boolean selected) {
        if (mSelected != selected) {
            mSelected = selected;
            mAccentGlow = selected;
            if (mBaseKind == BASE_KIND_INSET || (mBaseKind == BASE_KIND_BUTTON && mActiveTile)) {
                mStrokePaint.setStrokeWidth(selected ? VISUAL_STROKE_WIDTH_PX : 1.0f);
            }
            mFillDirty = true;
            mStrokeDirty = true;
            mGlowDirty = true;
        mSemiDirty = true;
            mRimSweepDirty = true;
            invalidateSelf();
        }
    }

    public boolean isSelected() {
        return mSelected;
    }

    /** Sets the monochrome base layer drawn first (0 alpha = pure translucent glass, e.g. cards). */
    public void setBaseColor(int color, float alpha, boolean followsPalette) {
        mBaseColor = color;
        mBaseAlpha = Math.max(0f, Math.min(1f, alpha));
        mBaseFollowsPalette = followsPalette;
        syncPaintColors();
        invalidateSelf();
    }

    public float getBaseAlpha() {
        return mBaseAlpha;
    }

    public int getBaseColor() {
        return mBaseColor;
    }

    /** Overrides the tint and stroke explicitly (used by legacy adapters). */
    public void setColors(int tintColor, int strokeColor) {
        mTintColor = tintColor;
        mStrokeColor = strokeColor;
        mNight = isNightTint(tintColor);
        if (strokeColor != 0) {
            mRefractAccent = strokeColor;
        }
        mFillDirty = true;
        mSheenDirty = true;
        mStrokeDirty = true;
        mOpticsDirty = true;
        mRimSweepDirty = true;
        syncPaintColors();
        invalidateSelf();
    }

    public void setCornerRadiusPx(float cornerRadiusPx) {
        float clamped = Math.max(0f, cornerRadiusPx);
        if (mCornerRadiusPx != clamped) {
            mCornerRadiusPx = clamped;
            invalidateSelf();
        }
    }

    public float getCornerRadiusPx() {
        return mCornerRadiusPx;
    }

    public int getTintColor() {
        return mTintColor;
    }

    public float getAlphaScale() {
        return mAlphaScale;
    }

    /** Effective glass tier opacity reference (0.18 for cards, 0.24 for HUDs/overlays). */
    public float getEffectiveAlpha() {
        return mAlphaScale;
    }

    /** Top vertical gradient alpha for card/capsule fill in the current day/night mode. */
    public float getFillTopAlpha() {
        if (mBaseKind == BASE_KIND_INSET) {
            return mNight ? INSET_TOP_ALPHA_NIGHT : INSET_TOP_ALPHA_DAY;
        }
        return mNight ? CARD_TOP_ALPHA_NIGHT : CARD_TOP_ALPHA_DAY;
    }

    /** Bottom vertical gradient alpha for card/capsule fill in the current day/night mode. */
    public float getFillBottomAlpha() {
        if (mBaseKind == BASE_KIND_INSET) {
            return mNight ? INSET_BOTTOM_ALPHA_NIGHT : INSET_BOTTOM_ALPHA_DAY;
        }
        return mNight ? CARD_BOTTOM_ALPHA_NIGHT : CARD_BOTTOM_ALPHA_DAY;
    }

    /** Top inner specular highlight opacity in the current day/night mode. */
    public float getHighlightTopAlpha() {
        return mNight ? HIGHLIGHT_TOP_ALPHA_NIGHT : HIGHLIGHT_TOP_ALPHA_DAY;
    }

    /** Bottom dark bevel edge opacity in the current day/night mode. */
    public float getBottomEdgeAlpha() {
        return mNight ? EDGE_BOTTOM_ALPHA_NIGHT : EDGE_BOTTOM_ALPHA_DAY;
    }

    public int getStrokeColor() {
        return mStrokeColor;
    }

    /** Normalized starting stroke alpha in [0, 1] (0x8C -> ~0.55). */
    public float getStrokeAlpha() {
        return Color.alpha(mStrokeColor) / 255f;
    }

    /** Normalized ending stroke alpha of the accent gradient border (always 0 = transparent). */
    public float getStrokeEndAlpha() {
        return STROKE_GRADIENT_END_ALPHA;
    }

    /** True when this surface draws a theme-accent gradient border stroke. */
    public boolean hasGradientStroke() {
        return mStrokeColor != 0 && Color.alpha(mStrokeColor) > 0;
    }

    /** Exposed for unit tests to inspect the gradient stroke shader after {@link #draw(Canvas)}. */
    public Shader getStrokeShaderForTest() {
        return mStrokePaint.getShader();
    }

    /** Exposed for unit tests to inspect the vertical glass fill shader after {@link #draw(Canvas)}. */
    public Shader getFillShaderForTest() {
        return mFillPaint.getShader();
    }

    /** Exposed for unit tests to inspect the frosted backdrop blur shader after {@link #draw(Canvas)}. */
    public Shader getBackdropShaderForTest() {
        return mBackdropPaint.getShader();
    }

    /** Exposed for unit tests to inspect the top specular rim sweep shader after {@link #draw(Canvas)}. */
    public Shader getRimSweepShaderForTest() {
        return mRimSweepPaint.getShader();
    }

    /** Exposed for unit tests to inspect the bottom rim sweep shader (outer containers only). */
    public Shader getBottomRimSweepShaderForTest() {
        return mBottomRimSweepPaint.getShader();
    }

    /** Exposed for unit tests to inspect the internal active radial glow shader. */
    public Shader getInnerGlowShaderForTest() {
        return mInnerGlowPaint.getShader();
    }

    /** Exposed for unit tests to inspect the bottom half-disc glow shader. */
    public Shader getSemiGlowShaderForTest() {
        return mSemiGlowPaint.getShader();
    }

    /** Exposed for unit tests to inspect the actual visual border stroke width. */
    public float getVisualStrokeWidthPxForTest() {
        return mStrokePaint.getStrokeWidth();
    }

    /** Exposed for unit tests to inspect the top rim sweep stroke width. */
    public float getRimSweepStrokeWidthPxForTest() {
        return mRimSweepPaint.getStrokeWidth();
    }

    /** Exposed for unit tests to inspect the top rim sweep peak alpha (0..255). */
    public int getRimSweepPeakAlphaForTest() {
        return Color.alpha(mRimSweepColorsBuf[3]);
    }

    /** Exposed for unit tests to inspect the top rim sweep corner alpha (0..255). */
    public int getRimSweepCornerAlphaForTest() {
        return Color.alpha(mRimSweepColorsBuf[0]);
    }

    /** Exposed for unit tests to inspect the top rim sweep peak RGB color (opaque). */
    public int getRimSweepPeakRgbForTest() {
        return mRimSweepColorsBuf[3] & 0x00FFFFFF;
    }

    /** Exposed for unit tests to inspect the vertical stroke top/mid/bottom colors after {@link #draw(Canvas)}. */
    public int getStrokeColorAtStopForTest(int index) {
        return mStrokeColorsBuf[index];
    }

    /** Exposed for unit tests to inspect the vertical fill top/mid/bottom colors after {@link #draw(Canvas)}. */
    public int getFillColorAtStopForTest(int index) {
        return mFillColorsBuf[index];
    }

    public float getStrokeWidthPx() {
        return STROKE_WIDTH_PX;
    }

    public float getNoiseAlpha() {
        return mNoiseAlpha;
    }

    public boolean hasHighlightTop() {
        return mHighlightTop;
    }

    /** Shared lazy 64x64 procedural noise shader (also reused by WallpaperView for anti-banding). */
    public static BitmapShader getSharedNoiseShader() {
        return ensureNoiseShader();
    }

    /** Exposed for unit tests to inspect the convex dome shader (null for horizontally-uniform inset pills). */
    public Shader getDomeShaderForTest() {
        return mDomePaint.getShader();
    }

    /** Exposed for unit tests to inspect the counter-refraction bounce shader. */
    public Shader getBounceShaderForTest() {
        return mBouncePaint.getShader();
    }

    /** Exposed for unit tests to verify lazy noise bitmap allocation. */
    public static boolean isNoiseInitializedForTest() {
        return sNoiseBitmap != null;
    }

    /** Exposed for unit tests to reset the static noise cache before testing lazy init. */
    public static void resetNoiseCacheForTest() {
        sNoiseShader = null;
        sNoiseBitmap = null;
    }

    private void syncPaintColors() {
        mBackdropPaint.setAlpha(mDrawableAlpha);
        int frostAlpha;
        if (mBaseKind == BASE_KIND_CARD) {
            frostAlpha = mNight ? 0x16 : 0x1E;
        } else if (mBaseKind == BASE_KIND_STATUS_PILL || mBaseKind == BASE_KIND_BUTTON) {
            frostAlpha = mNight ? 0x10 : 0x26;
        } else if (mBaseKind == BASE_KIND_OVERLAY || mBaseKind == BASE_KIND_SHADE) {
            frostAlpha = mNight ? 0x12 : 0x28;
        } else {
            frostAlpha = mNight ? 0x0C : 0x1C;
        }
        mFrostVeilPaint.setColor(Color.argb(scaleByte(frostAlpha, mDrawableAlpha), 255, 255, 255));

        int baseAlpha = scaleByte(Math.round(mBaseAlpha * 255f), mDrawableAlpha);
        mBasePaint.setColor(Color.argb(baseAlpha,
                Color.red(mBaseColor), Color.green(mBaseColor), Color.blue(mBaseColor)));

        int outerShadowAlpha = scaleByte(mNight ? 0x38 : 0x1A, mDrawableAlpha);
        if (mBaseKind == BASE_KIND_INSET) {
            outerShadowAlpha = Math.round(outerShadowAlpha * 0.45f);
        }
        mOuterShadowPaint.setColor(Color.argb(outerShadowAlpha, 0, 0, 0));

        int fillAlpha = scaleByte(Math.round(mAlphaScale * 255f), mDrawableAlpha);
        mFillPaint.setColor(Color.argb(fillAlpha,
                Color.red(mTintColor), Color.green(mTintColor), Color.blue(mTintColor)));

        int strokeAlpha = scaleByte(Color.alpha(mStrokeColor), mDrawableAlpha);
        mStrokePaint.setColor(Color.argb(strokeAlpha,
                Color.red(mStrokeColor), Color.green(mStrokeColor), Color.blue(mStrokeColor)));

        int highlightAlpha = scaleByte(
                Math.round((mNight ? HIGHLIGHT_TOP_ALPHA_NIGHT : HIGHLIGHT_TOP_ALPHA_DAY) * 255f),
                mDrawableAlpha);
        if (mBaseKind == BASE_KIND_INSET) {
            highlightAlpha = Math.round(highlightAlpha * 0.65f);
        }
        mHighlightPaint.setColor(Color.argb(highlightAlpha, 255, 255, 255));

        int bottomEdgeAlpha = scaleByte(
                Math.round((mNight ? EDGE_BOTTOM_ALPHA_NIGHT : EDGE_BOTTOM_ALPHA_DAY) * 255f),
                mDrawableAlpha);
        if (mBaseKind == BASE_KIND_INSET) {
            bottomEdgeAlpha = Math.round(bottomEdgeAlpha * 0.70f);
        }
        mBottomEdgePaint.setColor(Color.argb(bottomEdgeAlpha, 0, 0, 0));

        mNoisePaint.setAlpha(scaleByte(Math.round(mNoiseAlpha * 255f), mDrawableAlpha));

        int degradedFillAlpha = scaleByte(0x2E, mDrawableAlpha);
        mDegradedFillPaint.setColor(Color.argb(degradedFillAlpha, 0, 0, 0));
        int degradedBorderAlpha = scaleByte(Color.alpha(mStrokeColor), mDrawableAlpha);
        mDegradedBorderPaint.setColor(Color.argb(degradedBorderAlpha,
                Color.red(mStrokeColor), Color.green(mStrokeColor), Color.blue(mStrokeColor)));

        int innerHighlightAlpha = scaleByte(
                (mBaseKind == BASE_KIND_BUTTON && mButtonAccentTinted && !mActiveTile) ? 0x8C : 0x59,
                mDrawableAlpha);
        mInnerHighlightPaint.setColor(Color.argb(innerHighlightAlpha, 255, 255, 255));
        int topHairlineRgb = rimLightRgb();
        int topHairlineAlpha = scaleByte(mNight ? 0x1E : 0x2A, mDrawableAlpha);
        mTopHairlinePaint.setColor(Color.argb(topHairlineAlpha,
                Color.red(topHairlineRgb), Color.green(topHairlineRgb), Color.blue(topHairlineRgb)));
    }

    @Override
    protected void onBoundsChange(Rect bounds) {
        super.onBoundsChange(bounds);
        float strokeInset = mStrokePaint.getStrokeWidth() * 0.5f;
        mBoundsRect.set(bounds);
        mStrokeRect.set(bounds.left + strokeInset, bounds.top + strokeInset,
                bounds.right - strokeInset, bounds.bottom - strokeInset);
        mInnerRimRect.set(bounds.left + 2.0f, bounds.top + 2.0f,
                bounds.right - 2.0f, bounds.bottom - 2.0f);
        mInnerHighlightRect.set(bounds.left + 2.5f, bounds.top + 2.5f,
                bounds.right - 2.5f, bounds.bottom - 2.5f);
        mFillDirty = true;
        mSheenDirty = true;
        mStrokeDirty = true;
        mOpticsDirty = true;
        mGlowDirty = true;
        mSemiDirty = true;
        mRimSweepDirty = true;
    }

    @Override
    public void draw(Canvas canvas) {
        if (canvas == null) return;
        Rect bounds = getBounds();
        if (bounds == null || bounds.isEmpty() || bounds.width() <= 0 || bounds.height() <= 0) return;

        float strokeInset = mStrokePaint.getStrokeWidth() * 0.5f;
        mBoundsRect.set(bounds);
        mStrokeRect.set(bounds.left + strokeInset, bounds.top + strokeInset,
                bounds.right - strokeInset, bounds.bottom - strokeInset);
        mInnerRimRect.set(bounds.left + 2.0f, bounds.top + 2.0f,
                bounds.right - 2.0f, bounds.bottom - 2.0f);
        mInnerHighlightRect.set(bounds.left + 2.5f, bounds.top + 2.5f,
                bounds.right - 2.5f, bounds.bottom - 2.5f);

        float w = mBoundsRect.width();
        float h = mBoundsRect.height();
        if (w <= 0f || h <= 0f) return;
        float radius = effectiveRadius(w, h);
        boolean measureStartup = sStartupDrawMs < 0L;
        long drawStartMs = measureStartup ? android.os.SystemClock.uptimeMillis() : 0L;
        try {
            drawInternal(canvas, bounds, w, h, radius);
        } catch (Throwable ignored) {
            // Never allow transient Canvas/Shader/Bitmap errors to crash SystemUI or Launcher.
        } finally {
            if (measureStartup && sStartupDrawMs < 0L) {
                sStartupDrawMs = Math.max(0L, android.os.SystemClock.uptimeMillis() - drawStartMs);
                android.util.Log.i(com.android.systemui.CarDeckApplication.TAG,
                        "PERF.home.phase.glass_shader_compile=" + sStartupDrawMs + "ms");
                com.android.systemui.CarDeckApplication.note(null,
                        "HomeActivity phase glass_shader_compile (" + sStartupDrawMs + "ms)");
            }
        }
    }

    public static long getStartupDrawMs() {
        return sStartupDrawMs;
    }

    private void drawInternal(Canvas canvas, Rect bounds, float w, float h, float radius) {
        float strokeInset = VISUAL_STROKE_WIDTH_PX * 0.5f;

        // GPU fillrate guard (2.1): when > 6 visible glass cards are on screen simultaneously,
        // degrade card/inset surfaces to 18% black glass (#2E000000) + 2 px cardStroke border
        // (zero shaders, zero blur, zero noise, zero allocations, zero shadows).
        if (isDegradedMode() && (mBaseKind == BASE_KIND_CARD || mBaseKind == BASE_KIND_INSET)) {
            drawRounded(canvas, mBoundsRect, radius, mDegradedFillPaint);
            if (radius > 0f && w > 2f && h > 2f) {
                float borderR = Math.max(0f, radius - strokeInset);
                canvas.drawRoundRect(mStrokeRect, borderR, borderR, mDegradedBorderPaint);
            } else {
                canvas.drawRect(mStrokeRect, mDegradedBorderPaint);
            }
            return;
        }

        // 0a. Real screen-aligned frosted-glass backdrop blur (zero per-frame allocations)
        drawBackdropBlur(canvas, radius);

        // 0b. Full-screen dimming scrim only (cards/overlays/shades use unified #2E000000 glass, never opaque/white backing)
        if (mBaseKind == BASE_KIND_SCRIM && mBaseAlpha > 0f) {
            mBasePaint.setColor(Color.argb(
                    scaleByte(Math.round(mBaseAlpha * 255f), mDrawableAlpha),
                    0, 0, 0));
            drawRounded(canvas, mBoundsRect, radius, mBasePaint);
        }

        // 1. Vertical gradient glass body + theme shimmer (primary buttons: 135° accentBright->accent;
        //    active tiles: accentSoft 18%; cards/overlays: top white 16% -> mid black 10% -> bot black 26% + accent 5%).
        if (mBaseKind != BASE_KIND_SCRIM) {
            if (mFillDirty || Math.abs(h - mLastFillHeight) > 0.5f || mFillPaint.getShader() == null) {
                buildFillShader();
                mLastFillHeight = h;
                mFillDirty = false;
            }
            drawRounded(canvas, mBoundsRect, radius, mFillPaint);

            // Clear unused optical shaders for test/state cleanliness (zero shadows, zero white wash).
            if (mOpticsDirty) {
                mDomePaint.setShader(null);
                mBouncePaint.setShader(null);
                mInnerRimPaint.setShader(null);
                mSpecularRimPaint.setShader(null);
                mLastOpticsW = w;
                mLastOpticsH = h;
                mOpticsDirty = false;
            }
        }

        // 1b. Semicircular glow sunk into the bottom edge centre — the light source behind the
        //     glass sits on the middle of the bottom border and rises into the card as a half disc.
        //     This is the only glow in the grammar: no border-hugging inner halo.
        if (mBaseKind != BASE_KIND_SCRIM && w > 12f && h > 12f) {
            if (mSemiDirty || Math.abs(w - mLastSemiW) > 0.5f
                    || Math.abs(h - mLastSemiH) > 0.5f || mSemiGlowPaint.getShader() == null) {
                buildSemiGlowShader(w, h);
                mLastSemiW = w;
                mLastSemiH = h;
                mSemiDirty = false;
            }
            drawRounded(canvas, mBoundsRect, radius, mSemiGlowPaint);
        }

        // 2. Silky micro-frost grain overlay (shared 64x64 procedural BitmapShader, lazy init)
        BitmapShader noiseShader = ensureNoiseShader();
        if (noiseShader != null && mBaseKind != BASE_KIND_SCRIM) {
            if (!mNoiseBound || mNoisePaint.getShader() != noiseShader) {
                mNoisePaint.setShader(noiseShader);
                mNoiseBound = true;
            }
            drawRounded(canvas, mBoundsRect, radius, mNoisePaint);
        }

        // 3. Vertical LinearGradient border stroke (top accentBright 60% -> mid accent 35% -> bot accent 18%, 2 px)
        if (mStrokeColor != 0 && Color.alpha(mStrokeColor) > 0) {
            float curStrokeInset = mStrokePaint.getStrokeWidth() * 0.5f;
            if (mStrokeDirty || Math.abs(w - mLastStrokeW) > 0.5f
                    || Math.abs(h - mLastStrokeH) > 0.5f || mStrokePaint.getShader() == null) {
                buildStrokeShader(bounds);
                mLastStrokeW = w;
                mLastStrokeH = h;
                mStrokeDirty = false;
            }
            if (radius > 0f) {
                float rimR = Math.max(0f, radius - curStrokeInset);
                canvas.drawRoundRect(mStrokeRect, rimR, rimR, mStrokePaint);
            } else if (mHairlineEdge == EDGE_RIGHT) {
                float x = bounds.right - curStrokeInset;
                canvas.drawLine(x, bounds.top, x, bounds.bottom, mStrokePaint);
            } else if (mHairlineEdge == EDGE_TOP) {
                float y = bounds.top + curStrokeInset;
                canvas.drawLine(bounds.left, y, bounds.right, y, mStrokePaint);
            } else if (mHairlineEdge == EDGE_BOTTOM) {
                float y = bounds.bottom - curStrokeInset;
                canvas.drawLine(bounds.left, y, bounds.right, y, mStrokePaint);
            } else {
                canvas.drawRect(mStrokeRect, mStrokePaint);
            }
        }

        // 3c. Specular rim sweep along the top edge (and secondary bottom sweep on outer containers):
        //     horizontal gradient peaking slightly right of center (45%-70%), tapering to 25%-35%
        //     toward both ends and 12%-15% into the rounded corners (clipped to top/bottom band so
        //     the stroke wraps naturally into the corner arc without a flat double line).
        if (mBaseKind != BASE_KIND_SCRIM && mBaseKind != BASE_KIND_STRIP
                && !(mBaseKind == BASE_KIND_BUTTON && !mActiveTile) && w > 24f && h > 8f) {
            if (mRimSweepDirty || Math.abs(w - mLastRimSweepW) > 0.5f
                    || Math.abs(h - mLastRimSweepH) > 0.5f
                    || mRimSweepPaint.getShader() == null) {
                buildRimSweepShader(w, h, radius);
                mLastRimSweepW = w;
                mLastRimSweepH = h;
                mRimSweepDirty = false;
            }
            float curStrokeInset = mStrokePaint.getStrokeWidth() * 0.5f;
            float rimR = Math.max(0f, radius - curStrokeInset);
            boolean isInnerTile = isInnerTileTier();
            if (isInnerTile) {
                // Inner tiles/insets: crisp 1 px top highlight without replicating the heavy outer rim.
                float sweepInset = rimSweepInset(w, radius);
                float lineY = mBoundsRect.top + 0.5f;
                canvas.drawLine(mBoundsRect.left + sweepInset, lineY,
                        mBoundsRect.right - sweepInset, lineY, mRimSweepPaint);
            } else {
                // Clip strictly to the top edge band so the horizontal rim gradient paints along
                // the top run + upper corner entry without brightening the vertical side edges.
                float topRimBand = Math.min(h * 0.25f, Math.max(radius * 0.55f, 4f));
                mRimClipRect.set(mBoundsRect.left, mBoundsRect.top,
                        mBoundsRect.right, mBoundsRect.top + topRimBand);
                int rimSave = canvas.save();
                canvas.clipRect(mRimClipRect);
                if (rimR > 0f) {
                    canvas.drawRoundRect(mStrokeRect, rimR, rimR, mRimSweepPaint);
                } else {
                    canvas.drawRect(mStrokeRect, mRimSweepPaint);
                }
                canvas.restoreToCount(rimSave);

                // Outer large containers (OVERLAY / SHADE, e.g. rim-01 / rim-04) also catch a
                // softer specular highlight along the bottom edge with dark corners.
                if (!mSelected && (mBaseKind == BASE_KIND_OVERLAY || mBaseKind == BASE_KIND_SHADE)
                        && mBottomRimSweepPaint.getShader() != null) {
                    float botRimBand = Math.min(h * 0.22f, Math.max(radius * 0.50f, 4f));
                    mRimClipRect.set(mBoundsRect.left, mBoundsRect.bottom - botRimBand,
                            mBoundsRect.right, mBoundsRect.bottom);
                    int botSave = canvas.save();
                    canvas.clipRect(mRimClipRect);
                    if (rimR > 0f) {
                        canvas.drawRoundRect(mStrokeRect, rimR, rimR, mBottomRimSweepPaint);
                    } else {
                        canvas.drawRect(mStrokeRect, mBottomRimSweepPaint);
                    }
                    canvas.restoreToCount(botSave);
                }
            }
        }

        // 3b. Extra 1 px inner white highlight for selected/focused cards, active tiles, and primary buttons
        if (mSelected && mBaseKind != BASE_KIND_SCRIM && mBaseKind != BASE_KIND_STRIP
                && !(mBaseKind == BASE_KIND_BUTTON && !mActiveTile) && w > 8f && h > 8f) {
            float hiR = Math.max(0f, radius - 2.5f);
            if (hiR > 0f) {
                canvas.drawRoundRect(mInnerHighlightRect, hiR, hiR, mInnerHighlightPaint);
            } else {
                canvas.drawRect(mInnerHighlightRect, mInnerHighlightPaint);
            }
        }

        // 4. Waxed top highlight sheen: 6%-10% white sheen decaying cleanly over 8 px downward
        if (mHighlightTop && mBaseKind != BASE_KIND_SCRIM && mBaseKind != BASE_KIND_STRIP
                && w > 4f && h > 4f) {
            if (mSheenDirty || Math.abs(h - mLastSheenHeight) > 0.5f || mSheenPaint.getShader() == null) {
                buildSheenShader();
                mLastSheenHeight = h;
                mSheenDirty = false;
            }
            float bandH = Math.min(SHEEN_BAND_HEIGHT_PX, h * 0.45f);
            mSheenClipRect.set(mBoundsRect.left, mBoundsRect.top,
                    mBoundsRect.right, Math.min(mBoundsRect.bottom, mBoundsRect.top + bandH));
            int save = canvas.save();
            canvas.clipRect(mSheenClipRect);
            drawRounded(canvas, mBoundsRect, radius, mSheenPaint);
            canvas.restoreToCount(save);
        }
    }

    private boolean drawBackdropBlur(Canvas canvas, float radius) {
        // Only top-level glass surfaces directly over the wallpaper sample the backdrop blur;
        // nested controls (inset rows & buttons inside cards/shades) composite over their parent's
        // already-blurred surface so they never punch bright wallpaper cutouts through dark shades.
        if (mBaseKind == BASE_KIND_SCRIM
                || mBaseKind == BASE_KIND_INSET
                || mBaseKind == BASE_KIND_BUTTON) {
            return false;
        }
        boolean preview = BackdropBlur.isPreviewBackdropActive();
        Bitmap blurred = preview ? BackdropBlur.getPreviewBitmap() : BackdropBlur.getBitmap();
        if (blurred == null || blurred.isRecycled()) {
            return false;
        }
        int bw = blurred.getWidth();
        int bh = blurred.getHeight();
        if (bw <= 0 || bh <= 0) {
            return false;
        }

        int ver = preview ? (-100000 - BackdropBlur.getPreviewVersion()) : BackdropBlur.getVersion();
        if (mBackdropShader == null || mBackdropVersion != ver) {
            mBackdropShader = new BitmapShader(blurred, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
            mBackdropPaint.setShader(mBackdropShader);
            mBackdropVersion = ver;
            mLastBackdropLocX = Integer.MIN_VALUE;
            mLastBackdropLocY = Integer.MIN_VALUE;
        }

        int locX = 0;
        int locY = 0;
        View host = resolveHostView();
        if (host != null) {
            if (preview) {
                View stageRoot = BackdropBlur.getPreviewRoot();
                View cur = host;
                while (cur != null && cur != stageRoot) {
                    locX += cur.getLeft() - cur.getScrollX();
                    locY += cur.getTop() - cur.getScrollY();
                    android.view.ViewParent vp = cur.getParent();
                    cur = vp instanceof View ? (View) vp : null;
                }
            } else {
                host.getLocationOnScreen(mScreenLoc);
                locX = mScreenLoc[0];
                locY = mScreenLoc[1];
            }
        }

        float scaleX = (float) (preview ? BackdropBlur.getPreviewWidth() : BackdropBlur.getScreenWidth()) / bw;
        float scaleY = (float) (preview ? BackdropBlur.getPreviewHeight() : BackdropBlur.getScreenHeight()) / bh;
        if (locX != mLastBackdropLocX || locY != mLastBackdropLocY
                || Math.abs(scaleX - mLastBackdropScaleX) > 0.001f
                || Math.abs(scaleY - mLastBackdropScaleY) > 0.001f) {
            mBackdropMatrix.reset();
            mBackdropMatrix.setScale(scaleX, scaleY);
            mBackdropMatrix.postTranslate(-locX, -locY);
            mBackdropShader.setLocalMatrix(mBackdropMatrix);
            mLastBackdropLocX = locX;
            mLastBackdropLocY = locY;
            mLastBackdropScaleX = scaleX;
            mLastBackdropScaleY = scaleY;
        }

        // Content tiers only refract a hint of the scene (30-50%); the neutral body above supplies
        // the deep glass. This keeps theme wallpapers from tinting the cards blue/orange.
        int backdropAlpha = mDrawableAlpha;
        if (mBaseKind == BASE_KIND_CARD) {
            backdropAlpha = Math.round(mDrawableAlpha * 0.30f);
        } else if (mBaseKind == BASE_KIND_OVERLAY || mBaseKind == BASE_KIND_STATUS_PILL) {
            backdropAlpha = Math.round(mDrawableAlpha * 0.50f);
        }
        mBackdropPaint.setAlpha(backdropAlpha);
        drawRounded(canvas, mBoundsRect, radius, mBackdropPaint);
        return true;
    }

    private View resolveHostView() {
        Callback cb = getCallback();
        int guard = 0;
        while (cb instanceof Drawable && guard++ < 4) {
            cb = ((Drawable) cb).getCallback();
        }
        return cb instanceof View ? (View) cb : null;
    }

    private float effectiveRadius(float w, float h) {
        if (mCornerRadiusPx <= 0f) return 0f;
        // Component-library grammar: every standalone button is a full pill (radius = height/2).
        if (mBaseKind == BASE_KIND_BUTTON && !mActiveTile) {
            return Math.min(w, h) * 0.5f;
        }
        return Math.min(mCornerRadiusPx, Math.min(w, h) * 0.5f);
    }

    private void drawRounded(Canvas canvas, RectF rect, float radius, Paint paint) {
        if (radius > 0f) {
            canvas.drawRoundRect(rect, radius, radius, paint);
        } else {
            canvas.drawRect(rect, paint);
        }
    }

    private void buildFillShader() {
        mFillPaint.setColor(0xFFFFFFFF);
        int acc = mAccentColor != 0 ? mAccentColor : 0xFF4A86B9;
        int accBright = mAccentBrightColor != 0 ? mAccentBrightColor : brightenColor(acc, 0.18f);

        if (mBaseKind == BASE_KIND_BUTTON) {
            if (mActiveTile) {
                if (mSelected) {
                    // Selected quick tile: solid accent, the same filled block as the component library.
                    int a = scaleByte(mButtonPressed ? 0xE6 : 0xFF, mDrawableAlpha);
                    int deep = darkenColor(acc, 0.22f);
                    mFillColorsBuf[0] = Color.argb(a, Color.red(accBright), Color.green(accBright), Color.blue(accBright));
                    mFillColorsBuf[1] = Color.argb(a, Color.red(acc), Color.green(acc), Color.blue(acc));
                    mFillColorsBuf[2] = Color.argb(a, Color.red(deep), Color.green(deep), Color.blue(deep));
                    mFillPaint.setShader(new LinearGradient(
                            0f, mBoundsRect.top, 0f, mBoundsRect.bottom,
                            mFillColorsBuf, CARD_FILL_STOPS, Shader.TileMode.CLAMP));
                    return;
                }
                // Inactive inner quick tile (#6): neutral smoked glass 6%-10% brighter than outer card
                int topA = scaleByte(mButtonPressed ? 0xB8 : (mNight ? 0xAA : 0x9E), mDrawableAlpha);
                int midA = scaleByte(mButtonPressed ? 0xCC : (mNight ? 0xC4 : 0xB4), mDrawableAlpha);
                int botA = scaleByte(mButtonPressed ? 0xD6 : (mNight ? 0xCF : 0xBF), mDrawableAlpha);
                mFillColorsBuf[0] = Color.argb(topA, 0x34, 0x38, 0x41);
                mFillColorsBuf[1] = Color.argb(midA, 0x29, 0x2D, 0x35);
                mFillColorsBuf[2] = Color.argb(botA, 0x22, 0x25, 0x2C);
                mFillPaint.setShader(new LinearGradient(
                        0f, mBoundsRect.top, 0f, mBoundsRect.bottom,
                        mFillColorsBuf, CARD_FILL_STOPS, Shader.TileMode.CLAMP));
                return;
            }
            if (mButtonAccentTinted) {
                // Primary button (component library): opaque horizontal accent ramp, lit left edge
                // fading into a deeper tone on the right, flat across the height. No glass tint.
                int c0 = mButtonBrightColor != 0 ? mButtonBrightColor : accBright;
                int c1 = mButtonColor != 0 ? mButtonColor : acc;
                int c1d = Color.rgb((int) (Color.red(c1) * 0.70f),
                        (int) (Color.green(c1) * 0.70f), (int) (Color.blue(c1) * 0.70f));
                int a0 = scaleByte(mButtonPressed ? 0xF0 : 0xFF, mDrawableAlpha);
                int a1 = scaleByte(mButtonPressed ? 0xE6 : 0xFA, mDrawableAlpha);
                int startCol = Color.argb(a0, Color.red(c0), Color.green(c0), Color.blue(c0));
                int endCol = Color.argb(a1, Color.red(c1d), Color.green(c1d), Color.blue(c1d));
                mFillPaint.setShader(new LinearGradient(
                        mBoundsRect.left, mBoundsRect.top, mBoundsRect.right, mBoundsRect.bottom,
                        startCol, endCol, Shader.TileMode.CLAMP));
                return;
            }
            // Secondary button (component library): near-opaque smoked black pill, no theme tint.
            int topA = scaleByte(mButtonPressed ? 0xFA : 0xF0, mDrawableAlpha);
            int midA = scaleByte(mButtonPressed ? 0xFC : 0xF5, mDrawableAlpha);
            int botA = scaleByte(mButtonPressed ? 0xFE : 0xF9, mDrawableAlpha);
            mFillColorsBuf[0] = Color.argb(topA, 0x1E, 0x1D, 0x20);
            mFillColorsBuf[1] = Color.argb(midA, 0x1B, 0x1A, 0x1D);
            mFillColorsBuf[2] = Color.argb(botA, 0x18, 0x17, 0x1A);
            mFillPaint.setShader(new LinearGradient(
                    0f, mBoundsRect.top, 0f, mBoundsRect.bottom,
                    mFillColorsBuf, CARD_FILL_STOPS, Shader.TileMode.CLAMP));
            return;
        }

        // Inner recessed tile / inset (#6): 6%-10% brighter neutral dark glass than parent outer card
        if (mBaseKind == BASE_KIND_INSET && !mSelected) {
            int topA = scaleByte(mNight ? 0xB8 : 0xA8, mDrawableAlpha);
            int midA = scaleByte(mNight ? 0xCC : 0xB8, mDrawableAlpha);
            int botA = scaleByte(mNight ? 0xD6 : 0xC2, mDrawableAlpha);
            mFillColorsBuf[0] = Color.argb(topA, 0x34, 0x38, 0x41);
            mFillColorsBuf[1] = Color.argb(midA, 0x28, 0x2C, 0x34);
            mFillColorsBuf[2] = Color.argb(botA, 0x21, 0x24, 0x2B);
            mFillPaint.setShader(new LinearGradient(
                    0f, mBoundsRect.top, 0f, mBoundsRect.bottom,
                    mFillColorsBuf, CARD_FILL_STOPS, Shader.TileMode.CLAMP));
            return;
        }

        // Card / Overlay / Shade / Pill (#5):
        // Neutral dark glass, zero theme hue.
        // Night: #14161A - #1E2126 deep smoked body (82%-93% opacity).
        // Day: smoked dark glass (72%-82% opacity) over bright backdrops (rim-02 / rim-05), never white.
        int topA = scaleByte(mNight ? 0xD1 : 0xB8, mDrawableAlpha);
        int midA = scaleByte(mNight ? 0xE6 : 0xC7, mDrawableAlpha);
        int botA = scaleByte(mNight ? 0xED : 0xD1, mDrawableAlpha);
        int topColor = mSelected
                ? Color.argb(scaleByte(0x52, mDrawableAlpha), Color.red(acc), Color.green(acc), Color.blue(acc))
                : Color.argb(topA, 0x1E, 0x21, 0x26);
        int midColor = Color.argb(midA, 0x19, 0x1C, 0x21);
        int botColor = Color.argb(botA, 0x14, 0x16, 0x1A);
        mFillColorsBuf[0] = topColor;
        mFillColorsBuf[1] = midColor;
        mFillColorsBuf[2] = botColor;
        mFillPaint.setShader(new LinearGradient(
                0f, mBoundsRect.top, 0f, mBoundsRect.bottom,
                mFillColorsBuf, CARD_FILL_STOPS, Shader.TileMode.CLAMP));
    }

    /**
     * Accent halo inside the rim: three edge-flush round-rect strokes of decreasing width and
     * increasing alpha, so the light bleeds a few pixels inward from the border. All strokes live
     * inside the bounds, no blur filter, no allocation.
     */
    private void drawInnerHalo(Canvas canvas, float radius, float w, float h) {
        int acc = (mButtonAccentTinted && mButtonBrightColor != 0) ? mButtonBrightColor
                : (mAccentBrightColor != 0 ? mAccentBrightColor : mAccentColor);
        if (acc == 0) return;
        float band = Math.min(20f, Math.min(w, h) * 0.13f);
        if (band < 2f) return;
        // Stacked edge-flush rings: accent light bleeds ~20 px inward from the border, strongest
        // right behind the rim (active tiles / primary buttons read as lit, not flat).
        final int[] alphas = {0x2C, 0x26, 0x20, 0x1A, 0x15, 0x10, 0x0C, 0x08};
        float step = band / alphas.length;
        for (int i = 0; i < alphas.length; i++) {
            drawHaloRing(canvas, radius, step + 1.2f, alphas[i], acc, i * step);
        }
    }

    /**
     * Neutral rim bloom for every glass surface: the rim light bleeds a few pixels inward so the
     * card reads as lit glass instead of a flat rectangle with a hairline. Tinted by the theme rim
     * colour, strictly inside bounds, no blur.
     */
    private void drawInnerRimBloom(Canvas canvas, float radius, float w, float h) {
        int rgb = rimLightRgb();
        float band = Math.min(18f, Math.min(w, h) * 0.10f);
        if (band < 3f) return;
        float k = mNight ? 1.0f : 0.92f;
        // Eight edge-flush rings of ~2 px each approximating a linear falloff from the rim inward,
        // so the border bleeds ~18 px of light, brightest right behind the 2 px stroke.
        final int[] alphas = {0x1E, 0x1A, 0x16, 0x12, 0x0F, 0x0C, 0x09, 0x06};
        float step = band / alphas.length;
        for (int i = 0; i < alphas.length; i++) {
            int a = (int) (alphas[i] * k);
            float inset = i * step;
            drawHaloRing(canvas, radius, step + 1.2f, a, rgb, inset);
        }
    }

    private void drawHaloRing(Canvas canvas, float radius, float strokeW, int alpha, int rgb) {
        drawHaloRing(canvas, radius, strokeW, alpha, rgb, 0f);
    }

    private void drawHaloRing(Canvas canvas, float radius, float strokeW, int alpha, int rgb,
                              float extraInset) {
        float inset = strokeW * 0.5f + 1.0f + extraInset;
        mInnerHaloRect.set(mBoundsRect.left + inset, mBoundsRect.top + inset,
                mBoundsRect.right - inset, mBoundsRect.bottom - inset);
        mInnerHaloPaint.setStrokeWidth(strokeW);
        mInnerHaloPaint.setColor(Color.argb(scaleByte(alpha, mDrawableAlpha),
                Color.red(rgb), Color.green(rgb), Color.blue(rgb)));
        float rr = Math.max(0f, radius - inset);
        if (rr > 0f) {
            canvas.drawRoundRect(mInnerHaloRect, rr, rr, mInnerHaloPaint);
        } else {
            canvas.drawRect(mInnerHaloRect, mInnerHaloPaint);
        }
    }

    /**
     * Half-disc glow anchored on the middle of the bottom edge. Lit elements get an accent half
     * disc (31% at the border, gone by two thirds height); plain glass gets a weak rim-coloured one
     * (8%) so every card reads as a sheet of glass lit from below, matching the component library.
     */
    private void buildSemiGlowShader(float w, float h) {
        int rgb;
        int centerA;
        int midA;
        if (mAccentGlow) {
            rgb = (mButtonAccentTinted && mButtonBrightColor != 0) ? mButtonBrightColor
                    : (mAccentBrightColor != 0 ? mAccentBrightColor : mAccentColor);
            if (rgb == 0) rgb = 0xFF76A4CA;
            centerA = scaleByte(mActiveTile ? 0x62 : 0x52, mDrawableAlpha);
            midA = scaleByte(mActiveTile ? 0x24 : 0x1C, mDrawableAlpha);
        } else {
            rgb = rimLightRgb();
            centerA = scaleByte(mNight ? 0x1C : 0x1E, mDrawableAlpha);
            midA = scaleByte(mNight ? 0x0C : 0x0D, mDrawableAlpha);
        }
        int r = Color.red(rgb);
        int g = Color.green(rgb);
        int b = Color.blue(rgb);
        float cx = mBoundsRect.centerX();
        float cy = mBoundsRect.bottom - h * 0.10f;
        float rx = Math.max(10f, w * 0.62f);
        float ry = Math.max(10f, h * 0.55f);
        mSemiGlowColorsBuf[0] = Color.argb(centerA, r, g, b);
        mSemiGlowColorsBuf[1] = Color.argb(midA, r, g, b);
        mSemiGlowColorsBuf[2] = Color.argb(0, r, g, b);
        RadialGradient grad = new RadialGradient(cx, cy, rx, mSemiGlowColorsBuf,
                SEMI_GLOW_STOPS, Shader.TileMode.CLAMP);
        mSemiGlowMatrix.reset();
        mSemiGlowMatrix.setScale(1f, Math.max(0.3f, Math.min(1f, ry / rx)), cx, cy);
        grad.setLocalMatrix(mSemiGlowMatrix);
        mSemiGlowPaint.setShader(grad);
    }

    private void buildGlowShader(float w, float h) {
        int acc = mButtonAccentTinted && mButtonBrightColor != 0 ? mButtonBrightColor
                : (mAccentBrightColor != 0 ? mAccentBrightColor : mAccentColor);
        if (acc == 0) acc = 0xFF76A4CA;
        int r = Color.red(acc);
        int g = Color.green(acc);
        int b = Color.blue(acc);
        float cx = mBoundsRect.centerX();
        float cy = mBoundsRect.centerY();
        float radius = Math.max(8f, Math.max(w, h) * 0.52f);
        // Active internal radial glow, strictly clipped inside bounds, zero setShadowLayer.
        // 25%-30% at the edge decaying to a trace in the middle: visible bloom, not a flat wash.
        int edgeA = scaleByte(mActiveTile ? 0x3C : 0x32, mDrawableAlpha);
        int midA = scaleByte(mActiveTile ? 0x1B : 0x16, mDrawableAlpha);
        mGlowColorsBuf[0] = Color.argb(0, r, g, b);
        mGlowColorsBuf[1] = Color.argb(midA, r, g, b);
        mGlowColorsBuf[2] = Color.argb(edgeA, r, g, b);
        RadialGradient grad = new RadialGradient(
                cx, cy, radius, mGlowColorsBuf, GLOW_RADIAL_STOPS, Shader.TileMode.CLAMP);
        if (w > 1f && h > 1f && Math.abs(w - h) > 2f) {
            mGlowMatrix.reset();
            if (w > h) {
                mGlowMatrix.setScale(1f, Math.max(0.25f, h / w), cx, cy);
            } else {
                mGlowMatrix.setScale(Math.max(0.25f, w / h), 1f, cx, cy);
            }
            grad.setLocalMatrix(mGlowMatrix);
        }
        mInnerGlowPaint.setShader(grad);
    }

    private void buildSheenShader() {
        // Top sheen band (#5): subtle 6%-10% white sheen decaying cleanly over 8 px
        int sheenAlpha;
        if (isInnerTileTier()) {
            sheenAlpha = mNight ? 0x12 : 0x16;
        } else if (mBaseKind == BASE_KIND_OVERLAY || mBaseKind == BASE_KIND_SHADE) {
            sheenAlpha = mNight ? 0x1A : 0x1F;
        } else {
            sheenAlpha = mNight ? 0x16 : 0x1A;
        }
        int topAlpha = scaleByte(sheenAlpha, mDrawableAlpha);
        int topColor = Color.argb(topAlpha, 255, 255, 255);
        float startY = mBoundsRect.top;
        float endY = mBoundsRect.top + Math.min(SHEEN_BAND_HEIGHT_PX, Math.max(2.0f, mBoundsRect.height() * 0.45f));
        mSheenPaint.setShader(new LinearGradient(
                0f, startY, 0f, endY,
                topColor, 0x00FFFFFF, Shader.TileMode.CLAMP));
    }

    private void buildOpticalShaders(float w, float h) {
        if (w <= 1f || h <= 1f) {
            mDomePaint.setShader(null);
            mBouncePaint.setShader(null);
            mInnerRimPaint.setShader(null);
            mSpecularRimPaint.setShader(null);
            return;
        }

        // A. Convex Liquid Dome specular highlight pool (top-left glass curvature).
        // Skip asymmetric horizontal dome/bounce on inset pills so wide strips keep uniform color.
        if (mBaseKind == BASE_KIND_INSET) {
            mDomePaint.setShader(null);
            mBouncePaint.setShader(null);
        } else {
            float domeCx = mBoundsRect.left + w * 0.22f;
            float domeCy = mBoundsRect.top + h * 0.10f;
            float domeR = Math.max(16f, Math.max(w * 0.62f, h * 0.65f));
            float domePeak;
            if (mBaseKind == BASE_KIND_BUTTON) {
                domePeak = mButtonAccentTinted ? 0.26f : (mNight ? 0.18f : 0.32f);
            } else {
                domePeak = mNight ? 0.13f : 0.26f;
            }
            int d0 = Color.argb(scaleByte(Math.round(domePeak * 255f), mDrawableAlpha), 255, 255, 255);
            int d1 = Color.argb(scaleByte(Math.round(domePeak * 0.32f * 255f), mDrawableAlpha), 255, 255, 255);
            RadialGradient dome = new RadialGradient(
                    domeCx, domeCy, domeR,
                    new int[]{d0, d1, 0x00FFFFFF}, DOME_STOPS, Shader.TileMode.CLAMP);
            if (h < w * 0.85f) {
                mDomeMatrix.reset();
                mDomeMatrix.setScale(1f, Math.max(0.45f, h / w), domeCx, domeCy);
                dome.setLocalMatrix(mDomeMatrix);
            }
            mDomePaint.setShader(dome);

            // B. Opposite bottom-right subtle chromatic bounce (refracted edge glow)
            float bounceCx = mBoundsRect.left + w * 0.86f;
            float bounceCy = mBoundsRect.top + h * 0.90f;
            float bounceR = Math.max(12f, Math.min(w, h) * 0.72f);
            float bouncePeak = mNight ? 0.10f : 0.11f;
            int acc = mRefractAccent != 0 ? mRefractAccent : 0xFF60A5FA;
            int b0 = Color.argb(scaleByte(Math.round(bouncePeak * 255f), mDrawableAlpha),
                    Color.red(acc), Color.green(acc), Color.blue(acc));
            int b1 = Color.argb(scaleByte(Math.round(bouncePeak * 0.30f * 255f), mDrawableAlpha),
                    Color.red(acc), Color.green(acc), Color.blue(acc));
            mBouncePaint.setShader(new RadialGradient(
                    bounceCx, bounceCy, bounceR,
                    new int[]{b0, b1, Color.argb(0, Color.red(acc), Color.green(acc), Color.blue(acc))},
                    BOUNCE_STOPS, Shader.TileMode.CLAMP));
        }

        // C. Inner refractive glass thickness band (delicate inner hairline)
        float innerTopA;
        float innerBotA;
        if (mBaseKind == BASE_KIND_BUTTON) {
            innerTopA = mNight ? 0.20f : 0.34f;
            innerBotA = mNight ? 0.08f : 0.14f;
        } else if (mBaseKind == BASE_KIND_INSET) {
            innerTopA = mNight ? 0.10f : 0.20f;
            innerBotA = mNight ? 0.04f : 0.08f;
        } else {
            innerTopA = mNight ? 0.14f : 0.28f;
            innerBotA = mNight ? 0.06f : 0.11f;
        }
        int ir0 = Color.argb(scaleByte(Math.round(innerTopA * 255f), mDrawableAlpha), 255, 255, 255);
        int ir2 = Color.argb(scaleByte(Math.round(innerBotA * 255f), mDrawableAlpha), 255, 255, 255);
        mInnerRimPaint.setShader(new LinearGradient(
                mInnerRimRect.left, mInnerRimRect.top, mInnerRimRect.right, mInnerRimRect.bottom,
                new int[]{ir0, 0x00FFFFFF, ir2}, INNER_RIM_STOPS, Shader.TileMode.CLAMP));

        // D. Outer crisp Liquid Glass Specular Meniscus Rim (wraps full rounded perimeter)
        float rimTL;
        float rimMid1;
        float rimMid2;
        float rimBR;
        if (mBaseKind == BASE_KIND_BUTTON || mBaseKind == BASE_KIND_STATUS_PILL) {
            rimTL = mNight ? 0.56f : 0.72f;
            rimMid1 = mNight ? 0.12f : 0.24f;
            rimMid2 = mNight ? 0.06f : 0.14f;
            rimBR = mNight ? 0.30f : 0.46f;
        } else if (mBaseKind == BASE_KIND_INSET) {
            rimTL = mNight ? 0.28f : 0.46f;
            rimMid1 = mNight ? 0.07f : 0.15f;
            rimMid2 = mNight ? 0.04f : 0.08f;
            rimBR = mNight ? 0.15f : 0.26f;
        } else {
            rimTL = mNight ? 0.48f : 0.68f;
            rimMid1 = mNight ? 0.10f : 0.22f;
            rimMid2 = mNight ? 0.05f : 0.12f;
            rimBR = mNight ? 0.24f : 0.40f;
        }
        int s0 = Color.argb(scaleByte(Math.round(rimTL * 255f), mDrawableAlpha), 255, 255, 255);
        int s1 = Color.argb(scaleByte(Math.round(rimMid1 * 255f), mDrawableAlpha), 255, 255, 255);
        int s2 = Color.argb(scaleByte(Math.round(rimMid2 * 255f), mDrawableAlpha), 255, 255, 255);
        int s3 = Color.argb(scaleByte(Math.round(rimBR * 255f), mDrawableAlpha), 255, 255, 255);
        mSpecularRimPaint.setShader(new LinearGradient(
                mStrokeRect.left, mStrokeRect.top, mStrokeRect.right, mStrokeRect.bottom,
                new int[]{s0, s1, s2, s3}, SPECULAR_RIM_STOPS, Shader.TileMode.CLAMP));
    }

    /** True for nested inner tiles/insets that carry the light dual-layer border grammar (#6). */
    private boolean isInnerTileTier() {
        return !mSelected && (mBaseKind == BASE_KIND_INSET
                || (mBaseKind == BASE_KIND_BUTTON && mActiveTile));
    }

    /** Horizontal inset at which the inner-tile top hairline starts/stops before rounded corners. */
    private float rimSweepInset(float w, float radius) {
        return Math.max(5f, Math.min(radius * 0.62f, w * 0.22f));
    }

    /**
     * Horizontal specular gradient for the top rim (and bottom rim on large outer containers):
     * peaks slightly right of center (45%-70%), tapers to 25%-35% toward ends, and drops to
     * 12%-15% at the rounded corners.
     */
    private void buildRimSweepShader(float w, float h, float radius) {
        boolean isActive = mSelected || (mBaseKind == BASE_KIND_BUTTON && mButtonAccentTinted);
        boolean isOuterContainer = (mBaseKind == BASE_KIND_OVERLAY || mBaseKind == BASE_KIND_SHADE);
        boolean isInnerTile = isInnerTileTier();

        int peakColor;
        int peakAlpha;
        if (isActive) {
            // Active / selected element (#7): accent top sweep peaking at ~55% (0x8C)
            peakColor = mAccentBrightColor != 0 ? mAccentBrightColor : 0xFF76A4CA;
            peakAlpha = mNight ? 0x8C : 0x99;
            mRimSweepPaint.setStrokeWidth(VISUAL_STROKE_WIDTH_PX);
        } else if (isInnerTile) {
            // Inner tile / inset (#6): 1 px top specular highlight, lighter than outer card rim
            peakColor = rimLightRgb();
            peakAlpha = mNight ? 0x6B : 0x9E; // ~42% night, ~62% day
            mRimSweepPaint.setStrokeWidth(1.0f);
        } else if (isOuterContainer) {
            // Outer large container (rim-01 / rim-04): brighter, slightly wider rim light
            peakColor = rimLightRgb();
            peakAlpha = mNight ? 0xA6 : 0xE6; // ~65% night, ~90% day
            mRimSweepPaint.setStrokeWidth(VISUAL_STROKE_WIDTH_PX);
        } else {
            // Standard content card / status pill: theme-accent rim (#2: 0.55-0.65 night, 0.85-0.90 day)
            peakColor = rimLightRgb();
            peakAlpha = mNight ? 0x94 : 0xDB; // ~58% night, ~86% day
            mRimSweepPaint.setStrokeWidth(VISUAL_STROKE_WIDTH_PX);
        }

        int r = Color.red(peakColor);
        int g = Color.green(peakColor);
        int b = Color.blue(peakColor);
        // Curve per spec (#3): corners 12%-15% of peak (combined with vertical stroke base),
        // ends 28%-32%, peak plateau 45%-70% (peak at 58%).
        int sweepPeak;
        if (isActive || isInnerTile) {
            sweepPeak = peakAlpha;
        } else {
            int topBase = mNight ? (isOuterContainer ? 0x26 : 0x20) : (isOuterContainer ? 0x33 : 0x2B);
            sweepPeak = Math.max(0x40, Math.min(255,
                    Math.round((peakAlpha - topBase) * 255f / Math.max(1, 255 - topBase))));
        }
        float cornerFactor = isInnerTile ? 0.13f : 0.04f;
        float endFactor = isInnerTile ? 0.30f : 0.22f;
        mRimSweepColorsBuf[0] = Color.argb(scaleByte(Math.round(sweepPeak * cornerFactor), mDrawableAlpha), r, g, b);
        mRimSweepColorsBuf[1] = Color.argb(scaleByte(Math.round(sweepPeak * endFactor), mDrawableAlpha), r, g, b);
        mRimSweepColorsBuf[2] = Color.argb(scaleByte(Math.round(sweepPeak * 0.86f), mDrawableAlpha), r, g, b);
        mRimSweepColorsBuf[3] = Color.argb(scaleByte(sweepPeak, mDrawableAlpha), r, g, b);
        mRimSweepColorsBuf[4] = Color.argb(scaleByte(Math.round(sweepPeak * 0.84f), mDrawableAlpha), r, g, b);
        mRimSweepColorsBuf[5] = Color.argb(scaleByte(Math.round(sweepPeak * (endFactor + 0.02f)), mDrawableAlpha), r, g, b);
        mRimSweepColorsBuf[6] = Color.argb(scaleByte(Math.round(sweepPeak * cornerFactor), mDrawableAlpha), r, g, b);

        float x0 = isInnerTile ? (mBoundsRect.left + rimSweepInset(w, radius)) : mStrokeRect.left;
        float x1 = isInnerTile ? (mBoundsRect.right - rimSweepInset(w, radius)) : mStrokeRect.right;
        if (x1 <= x0 + 1f) {
            x0 = mBoundsRect.left;
            x1 = mBoundsRect.right;
        }
        mRimSweepPaint.setShader(new LinearGradient(
                x0, 0f, x1, 0f,
                mRimSweepColorsBuf, RIM_SWEEP_STOPS, Shader.TileMode.CLAMP));

        // Secondary bottom rim highlight for outer large containers (rim-01 / rim-04)
        if (!isActive && isOuterContainer) {
            int botPeak = mNight ? 0x5C : 0x85; // ~36% night, ~52% day; corners fade to ~10%
            mBottomRimSweepColorsBuf[0] = Color.argb(scaleByte(Math.round(botPeak * 0.12f), mDrawableAlpha), r, g, b);
            mBottomRimSweepColorsBuf[1] = Color.argb(scaleByte(Math.round(botPeak * 0.36f), mDrawableAlpha), r, g, b);
            mBottomRimSweepColorsBuf[2] = Color.argb(scaleByte(botPeak, mDrawableAlpha), r, g, b);
            mBottomRimSweepColorsBuf[3] = Color.argb(scaleByte(Math.round(botPeak * 0.36f), mDrawableAlpha), r, g, b);
            mBottomRimSweepColorsBuf[4] = Color.argb(scaleByte(Math.round(botPeak * 0.12f), mDrawableAlpha), r, g, b);
            mBottomRimSweepPaint.setShader(new LinearGradient(
                    mStrokeRect.left, 0f, mStrokeRect.right, 0f,
                    mBottomRimSweepColorsBuf, BOTTOM_RIM_SWEEP_STOPS, Shader.TileMode.CLAMP));
        } else {
            mBottomRimSweepPaint.setShader(null);
        }
    }

    /**
     * Specular rim colour for the current theme. Widget edges catch light in the theme accent
     * (amber, steel blue, teal), so the highlight itself is {@link #mAccentBrightColor}.
     * Alpha still fades from the top edge down; only the hue changes.
     */
    private int rimLightRgb() {
        int accent = mAccentBrightColor != 0 ? mAccentBrightColor : mAccentColor;
        if (accent == 0) {
            return mNight ? RIM_COLOR_NIGHT : RIM_COLOR_DAY;
        }
        return Color.rgb(Color.red(accent), Color.green(accent), Color.blue(accent));
    }

    private void buildStrokeShader(Rect bounds) {
        int acc = mAccentColor != 0 ? mAccentColor : (0xFF000000 | (mStrokeColor & 0x00FFFFFF));
        int accBright = mAccentBrightColor != 0 ? mAccentBrightColor : brightenColor(acc, 0.18f);
        float strokeInset = mStrokePaint.getStrokeWidth() * 0.5f;
        mStrokePaint.setColor(0xFFFFFFFF);

        // Selected quick tile sits on a solid accent fill, so the rim is a light hairline.
        if (mBaseKind == BASE_KIND_BUTTON && mActiveTile && mSelected) {
            int top = Color.argb(scaleByte(0x73, mDrawableAlpha), 255, 255, 255);
            int mid = Color.argb(scaleByte(0x40, mDrawableAlpha), 255, 255, 255);
            int bot = Color.argb(scaleByte(0x26, mDrawableAlpha), 255, 255, 255);
            mStrokeColorsBuf[0] = top;
            mStrokeColorsBuf[1] = mid;
            mStrokeColorsBuf[2] = bot;
            mStrokePaint.setShader(new LinearGradient(
                    0f, mStrokeRect.top, 0f, mStrokeRect.bottom,
                    mStrokeColorsBuf, STROKE_GRADIENT_STOPS, Shader.TileMode.CLAMP));
            return;
        }

        // Dual-layer inner tile / inset (#6): 1 px subtle 12% full-perimeter outline (top highlight
        // is drawn separately by mRimSweepPaint so nested tiles never replicate the heavy outer rim).
        if (isInnerTileTier()) {
            int rgb = rimLightRgb();
            int ringA = scaleByte(mNight ? 0x1F : 0x24, mDrawableAlpha); // ~12% night, ~14% day
            int c = Color.argb(ringA, Color.red(rgb), Color.green(rgb), Color.blue(rgb));
            mStrokePaint.setShader(new LinearGradient(
                    0f, mStrokeRect.top, 0f, mStrokeRect.bottom, c, c, Shader.TileMode.CLAMP));
            return;
        }
        // Secondary button (#6): 1 px subtle neutral/accent hairline
        if (mBaseKind == BASE_KIND_BUTTON && !mActiveTile && !mButtonAccentTinted) {
            int rgb = rimLightRgb();
            int cTop = Color.argb(scaleByte(mNight ? 0x45 : 0x61, mDrawableAlpha),
                    Color.red(rgb), Color.green(rgb), Color.blue(rgb));
            int cMid = Color.argb(scaleByte(mNight ? 0x2E : 0x3D, mDrawableAlpha),
                    Color.red(rgb), Color.green(rgb), Color.blue(rgb));
            int cBot = Color.argb(scaleByte(mNight ? 0x1A : 0x22, mDrawableAlpha),
                    Color.red(rgb), Color.green(rgb), Color.blue(rgb));
            mStrokeColorsBuf[0] = cTop;
            mStrokeColorsBuf[1] = cMid;
            mStrokeColorsBuf[2] = cBot;
            mStrokePaint.setShader(new LinearGradient(
                    0f, mStrokeRect.top, 0f, mStrokeRect.bottom,
                    mStrokeColorsBuf, STROKE_GRADIENT_STOPS, Shader.TileMode.CLAMP));
            return;
        }

        // Neutral vertical rim envelope for content tiers (#2 / #4):
        // Side peaks 0.20-0.30 alpha, bottom fades to 0.08-0.12 alpha ("lit from above, sinking into
        // shadow below"); top base stays low (0.10-0.14) so corners remain dim (~12%-15%) while the
        // horizontal sweep (3c) supplies the directional top highlight peaking at 45%-70%.
        if (!mSelected && (mBaseKind == BASE_KIND_CARD || mBaseKind == BASE_KIND_OVERLAY
                || mBaseKind == BASE_KIND_SHADE || mBaseKind == BASE_KIND_STATUS_PILL)) {
            int topRgb = rimLightRgb();
            boolean isOuter = (mBaseKind == BASE_KIND_OVERLAY || mBaseKind == BASE_KIND_SHADE);
            int topA = mNight ? (isOuter ? 0x26 : 0x20) : (isOuter ? 0x33 : 0x2B); // ~12%-20% corner base
            int midA = mNight ? (isOuter ? 0x45 : 0x3A) : (isOuter ? 0x4D : 0x42); // ~23%-30% sides
            int botA = mNight ? (isOuter ? 0x22 : 0x18) : (isOuter ? 0x29 : 0x1F); // ~9%-12% bottom
            mStrokeColorsBuf[0] = Color.argb(scaleByte(topA, mDrawableAlpha),
                    Color.red(topRgb), Color.green(topRgb), Color.blue(topRgb));
            mStrokeColorsBuf[1] = Color.argb(scaleByte(midA, mDrawableAlpha),
                    Color.red(topRgb), Color.green(topRgb), Color.blue(topRgb));
            mStrokeColorsBuf[2] = Color.argb(scaleByte(botA, mDrawableAlpha),
                    Color.red(topRgb), Color.green(topRgb), Color.blue(topRgb));
            mStrokePaint.setShader(new LinearGradient(
                    0f, mStrokeRect.top, 0f, mStrokeRect.bottom,
                    mStrokeColorsBuf, STROKE_GRADIENT_STOPS, Shader.TileMode.CLAMP));
            return;
        }

        // Active / selected accent gradient border (#7):
        // top 0.90 accentBright -> mid 0.45 accent -> bottom 0.25 accent
        int topCol = Color.argb(scaleByte(0xE6, mDrawableAlpha),
                Color.red(accBright), Color.green(accBright), Color.blue(accBright));
        int midCol = Color.argb(scaleByte(0x73, mDrawableAlpha),
                Color.red(acc), Color.green(acc), Color.blue(acc));
        int botCol = Color.argb(scaleByte(0x40, mDrawableAlpha),
                Color.red(acc), Color.green(acc), Color.blue(acc));
        mStrokeColorsBuf[0] = topCol;
        mStrokeColorsBuf[1] = midCol;
        mStrokeColorsBuf[2] = botCol;

        float x0;
        float y0;
        float x1;
        float y1;
        if (mCornerRadiusPx <= 0f && mHairlineEdge == EDGE_RIGHT) {
            float x = bounds.right - strokeInset;
            x0 = x;
            y0 = bounds.top;
            x1 = x;
            y1 = bounds.bottom;
        } else if (mCornerRadiusPx <= 0f && mHairlineEdge == EDGE_TOP) {
            float y = bounds.top + strokeInset;
            x0 = bounds.left;
            y0 = y;
            x1 = bounds.right;
            y1 = y;
        } else if (mCornerRadiusPx <= 0f && mHairlineEdge == EDGE_BOTTOM) {
            float y = bounds.bottom - strokeInset;
            x0 = bounds.left;
            y0 = y;
            x1 = bounds.right;
            y1 = y;
        } else {
            // Strictly vertical top -> bottom so the top edge glows brightest.
            x0 = 0f;
            y0 = mStrokeRect.top;
            x1 = 0f;
            y1 = mStrokeRect.bottom;
        }
        mStrokePaint.setShader(new LinearGradient(
                x0, y0, x1, y1, mStrokeColorsBuf, STROKE_GRADIENT_STOPS, Shader.TileMode.CLAMP));
    }

    private static BitmapShader ensureNoiseShader() {
        BitmapShader cached = sNoiseShader;
        if (cached != null) return cached;
        synchronized (GlassSurface.class) {
            if (sNoiseShader != null) return sNoiseShader;
            int[] pixels = new int[NOISE_TILE_PX * NOISE_TILE_PX];
            int seed = 0x5A17C053;
            for (int i = 0; i < pixels.length; i++) {
                seed ^= (seed << 13);
                seed ^= (seed >>> 17);
                seed ^= (seed << 5);
                int v = 96 + ((seed & 0xFF) >> 2);
                // Tactile monochrome micro-frost grain (frosted glass scatter texture).
                pixels[i] = Color.argb(255, v, v, v);
            }
            Bitmap bmp = Bitmap.createBitmap(pixels, NOISE_TILE_PX, NOISE_TILE_PX,
                    Bitmap.Config.ARGB_8888);
            BitmapShader shader = new BitmapShader(bmp, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT);
            sNoiseBitmap = bmp;
            sNoiseShader = shader;
            return shader;
        }
    }

    @Override
    public void setAlpha(int alpha) {
        int clamped = Math.max(0, Math.min(255, alpha));
        if (mDrawableAlpha != clamped) {
            mDrawableAlpha = clamped;
            mFillDirty = true;
            mSheenDirty = true;
            mStrokeDirty = true;
            mOpticsDirty = true;
            mGlowDirty = true;
        mSemiDirty = true;
            mRimSweepDirty = true;
            syncPaintColors();
            invalidateSelf();
        }
    }

    @Override
    public void setColorFilter(ColorFilter colorFilter) {
        mBackdropPaint.setColorFilter(colorFilter);
        mFrostVeilPaint.setColorFilter(colorFilter);
        mBasePaint.setColorFilter(colorFilter);
        mOuterShadowPaint.setColorFilter(colorFilter);
        mFillPaint.setColorFilter(colorFilter);
        mSheenPaint.setColorFilter(colorFilter);
        mDomePaint.setColorFilter(colorFilter);
        mBouncePaint.setColorFilter(colorFilter);
        mNoisePaint.setColorFilter(colorFilter);
        mInnerRimPaint.setColorFilter(colorFilter);
        mSpecularRimPaint.setColorFilter(colorFilter);
        mStrokePaint.setColorFilter(colorFilter);
        mHighlightPaint.setColorFilter(colorFilter);
        mBottomEdgePaint.setColorFilter(colorFilter);
        mInnerGlowPaint.setColorFilter(colorFilter);
        mInnerHaloPaint.setColorFilter(colorFilter);
        mSemiGlowPaint.setColorFilter(colorFilter);
        mInnerHighlightPaint.setColorFilter(colorFilter);
        mTopHairlinePaint.setColorFilter(colorFilter);
        mRimSweepPaint.setColorFilter(colorFilter);
        mBottomRimSweepPaint.setColorFilter(colorFilter);
        invalidateSelf();
    }

    @Override
    public int getOpacity() {
        return PixelFormat.TRANSLUCENT;
    }

    private static int darkenColor(int color, float frac) {
        float keep = 1f - frac;
        return Color.rgb(
                Math.round(Color.red(color) * keep),
                Math.round(Color.green(color) * keep),
                Math.round(Color.blue(color) * keep));
    }

    private static int brightenColor(int color, float frac) {
        int r = Math.min(255, Math.round(Color.red(color) + (255 - Color.red(color)) * frac));
        int g = Math.min(255, Math.round(Color.green(color) + (255 - Color.green(color)) * frac));
        int b = Math.min(255, Math.round(Color.blue(color) + (255 - Color.blue(color)) * frac));
        return Color.argb(255, r, g, b);
    }

    private static float clamp(float value, float min, float max) {
        return Math.max(min, Math.min(max, value));
    }

    private static int scaleByte(int base, int scale) {
        return (base * scale + 127) / 255;
    }

    private static boolean isNightTint(int tintColor) {
        int lum = (Color.red(tintColor) * 299
                + Color.green(tintColor) * 587
                + Color.blue(tintColor) * 114) / 1000;
        return lum < 128;
    }
}
