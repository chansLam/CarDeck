package com.android.systemui.glass;

import android.content.Context;
import android.graphics.PorterDuff;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.LayerDrawable;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.widget.SeekBar;
import android.widget.TextView;

import com.android.systemui.ui.BackdropBlur;
import com.android.systemui.ui.CarDeckTheme;
import com.android.systemui.ui.GlassSurface;

/**
 * Binds tagged SystemUI plates onto the unified iOS 26 Liquid Glass component
 * ({@link GlassSurface}), driven by the active {@link CarDeckTheme.Palette}.
 */
public final class Frost {

    private static final String TAG = "CarDeck.FrostBind";
    private static final int TAG_PALETTE_KEY = 0x7F0F0001;
    private static final int TAG_SEEKBAR_PALETTE_KEY = 0x7F0F0002;

    private static final int PANEL_RADIUS = GlassSurface.RADIUS_LARGE_CARD; // 24 px
    private static final int HUD_RADIUS = GlassSurface.RADIUS_SMALL_HUD;    // 24 px
    private static final int ROW_RADIUS = GlassSurface.RADIUS_LARGE_CARD;   // 24 px
    private static final int CARD_RADIUS = GlassSurface.RADIUS_SMALL_HUD;   // 24 px
    private static final int PILL_RADIUS = 44;

    private Frost() {
    }

    private static int paletteSig(CarDeckTheme.Palette p) {
        return (p.themeId << 2) | (p.night ? 1 : 0);
    }

    /** Walk the tree and convert every tagged plate. Safe to call twice (it is idempotent). */
    public static void bindAll(final View root) {
        if (root == null) {
            return;
        }
        try {
            CarDeckTheme.Palette palette = CarDeckTheme.current(root.getContext());
            ensureBlurNonBlocking(root, palette);
            bind(root, palette);
            applyTextTheme(root, palette);
            root.setTag(TAG_PALETTE_KEY, Integer.valueOf(paletteSig(palette)));
        } catch (Throwable t) {
            Log.w(TAG, "bindAll failed: " + t);
        }
    }

    /** Refreshes every {@link GlassSurface} in {@code root}. */
    public static void applyTheme(final View root, CarDeckTheme.Palette palette) {
        if (root == null || palette == null) {
            return;
        }
        try {
            ensureBlurNonBlocking(root, palette);
            int sig = paletteSig(palette);
            Object prev = root.getTag(TAG_PALETTE_KEY);
            if (prev instanceof Integer && ((Integer) prev).intValue() == sig) {
                return;
            }
            applyThemeTree(root, palette);
            root.setTag(TAG_PALETTE_KEY, Integer.valueOf(sig));
        } catch (Throwable t) {
            Log.w(TAG, "applyTheme failed: " + t);
        }
    }

    private static void ensureBlurNonBlocking(final View root, CarDeckTheme.Palette palette) {
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            BackdropBlur.ensureWallpaperBlurAsync(root.getContext(), palette, new Runnable() {
                @Override
                public void run() {
                    root.invalidate();
                }
            });
        } else {
            BackdropBlur.ensureWallpaperBlur(root.getContext(), palette);
        }
    }

    private static void applyTextThemeSingle(View view, CarDeckTheme.Palette palette) {
        Object tag = view.getTag();
        if (tag instanceof String && view instanceof TextView) {
            TextView tv = (TextView) view;
            String kind = (String) tag;
            int target;
            if ("fg_primary".equals(kind)) {
                target = palette.textPrimary;
            } else if ("fg_secondary".equals(kind)) {
                target = palette.textSecondary;
            } else if ("fg_muted".equals(kind)) {
                target = palette.textMuted;
            } else if ("fg_accent".equals(kind)) {
                target = CarDeckTheme.activeAccent(palette);
            } else {
                return;
            }
            if (tv.getCurrentTextColor() != target) {
                tv.setTextColor(target);
            }
        }
    }

    /**
     * Re-colours tagged text so overlay copy follows the active theme instead of the static
     * {@code @color} XML tokens: {@code fg_primary} / {@code fg_secondary} / {@code fg_accent}.
     */
    public static void applyTextTheme(View root, CarDeckTheme.Palette palette) {
        if (root == null || palette == null) {
            return;
        }
        applyTextThemeSingle(root, palette);
        if (root instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) root;
            for (int i = 0; i < group.getChildCount(); i++) {
                applyTextTheme(group.getChildAt(i), palette);
            }
        }
    }

    /** Convert one known plate directly (used where the view is built in code, not inflated). */
    public static void bindPanel(View plate) {
        plate.setBackground(panelFor(plate.getContext()));
    }

    public static void bindHud(View plate) {
        plate.setBackground(GlassSurface.forHud(CarDeckTheme.current(plate.getContext()), HUD_RADIUS));
    }

    public static void bindRow(View row) {
        row.setBackground(GlassSurface.forCard(CarDeckTheme.current(row.getContext()), ROW_RADIUS));
    }

    public static void bindCard(View card) {
        card.setBackground(GlassSurface.forCard(CarDeckTheme.current(card.getContext()), CARD_RADIUS));
    }

    public static void bindPill(View pill) {
        pill.setBackground(GlassSurface.forInset(CarDeckTheme.current(pill.getContext()), PILL_RADIUS));
    }

    /** Creates an advanced glass HUD circular tile/orb button: active = accentSoft + gradient stroke + glow. */
    public static Drawable discDrawable(CarDeckTheme.Palette palette, boolean active) {
        CarDeckTheme.Palette p = palette != null ? palette : CarDeckTheme.palette(CarDeckTheme.THEME_CLASSIC, true);
        return GlassSurface.forTileSelector(p, active, 999f);
    }

    /** Creates an advanced glass HUD tile selector with explicit corner radius. */
    public static Drawable tileDrawable(CarDeckTheme.Palette palette, boolean active, float cornerRadiusPx) {
        CarDeckTheme.Palette p = palette != null ? palette : CarDeckTheme.palette(CarDeckTheme.THEME_CLASSIC, true);
        return GlassSurface.forTileSelector(p, active, cornerRadiusPx);
    }

    /** Tints a SeekBar's progress layer with the active theme accent and replaces its thumb with a HUD luminous knob. */
    public static void tintSeekBar(SeekBar bar, CarDeckTheme.Palette palette) {
        if (bar == null || palette == null) return;
        int sig = paletteSig(palette);
        Object prev = bar.getTag(TAG_SEEKBAR_PALETTE_KEY);
        if (prev instanceof Integer && ((Integer) prev).intValue() == sig) {
            return;
        }
        int trackColor = palette.markerInactive;
        int secondaryColor = palette.markerInactive;
        int progressColor = 0xFF000000 | (palette.accentBright & 0x00FFFFFF);
        Drawable d = bar.getProgressDrawable();
        if (d != null) {
            Drawable mutated = d.mutate();
            if (mutated instanceof LayerDrawable) {
                LayerDrawable layers = (LayerDrawable) mutated;
                Drawable bg = layers.findDrawableByLayerId(android.R.id.background);
                if (bg != null) {
                    Drawable bgMut = bg.mutate();
                    if (bgMut instanceof android.graphics.drawable.GradientDrawable) {
                        ((android.graphics.drawable.GradientDrawable) bgMut).setColor(trackColor);
                        bgMut.clearColorFilter();
                    } else {
                        bgMut.setColorFilter(trackColor, PorterDuff.Mode.SRC_IN);
                    }
                }
                Drawable sec = layers.findDrawableByLayerId(android.R.id.secondaryProgress);
                if (sec != null) {
                    sec.mutate().setColorFilter(secondaryColor, PorterDuff.Mode.SRC_IN);
                }
                Drawable prog = layers.findDrawableByLayerId(android.R.id.progress);
                if (prog != null) {
                    prog.mutate().setColorFilter(progressColor, PorterDuff.Mode.SRC_IN);
                }
            } else {
                mutated.setColorFilter(progressColor, PorterDuff.Mode.SRC_IN);
            }
        }
        bar.setThumb(liquidThumbDrawable(palette));
        bar.setThumbOffset(14);
        bar.setTag(TAG_SEEKBAR_PALETTE_KEY, Integer.valueOf(sig));
        bar.invalidate();
    }

    /**
     * Creates a cached HUD knob drawable (28x20 px): soft radial glow within bounds +
     * dark core with 2 px accentBright ring + bright white center dot (zero per-frame allocs).
     */
    public static Drawable liquidThumbDrawable(CarDeckTheme.Palette palette) {
        final CarDeckTheme.Palette p = palette != null ? palette : CarDeckTheme.palette(CarDeckTheme.THEME_CLASSIC, true);
        return new Drawable() {
            private final android.graphics.Paint mGlow = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
            private final android.graphics.Paint mCore = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
            private final android.graphics.Paint mRing = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
            private final android.graphics.Paint mDot = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
            private final int[] mGlowColors = new int[3];
            private final float[] mGlowStops = {0f, 0.5f, 1f};
            private float mLastGlowR = -1f;
            private float mLastCx = -1f;
            private float mLastCy = -1f;

            {
                mGlow.setStyle(android.graphics.Paint.Style.FILL);
                mCore.setStyle(android.graphics.Paint.Style.FILL);
                mCore.setColor(0xCC0D141E);
                mRing.setStyle(android.graphics.Paint.Style.STROKE);
                mRing.setStrokeWidth(2.0f);
                mRing.setColor(p.accentBright);
                mDot.setStyle(android.graphics.Paint.Style.FILL);
                mDot.setColor(0xFFFFFFFF);
                int r = android.graphics.Color.red(p.accentBright);
                int g = android.graphics.Color.green(p.accentBright);
                int b = android.graphics.Color.blue(p.accentBright);
                mGlowColors[0] = android.graphics.Color.argb(0x78, r, g, b);
                mGlowColors[1] = android.graphics.Color.argb(0x30, r, g, b);
                mGlowColors[2] = android.graphics.Color.argb(0x00, r, g, b);
            }

            @Override
            protected void onBoundsChange(android.graphics.Rect bounds) {
                super.onBoundsChange(bounds);
                mLastGlowR = -1f;
            }

            @Override
            public void draw(android.graphics.Canvas canvas) {
                if (canvas == null) return;
                android.graphics.Rect b = getBounds();
                if (b == null || b.isEmpty() || b.width() <= 0 || b.height() <= 0) return;
                try {
                    float cx = b.exactCenterX();
                    float cy = b.exactCenterY();
                    float maxR = Math.min(b.width(), b.height()) * 0.5f;
                    if (maxR <= 1f) return;
                    if (Math.abs(maxR - mLastGlowR) > 0.25f || Math.abs(cx - mLastCx) > 0.25f
                            || Math.abs(cy - mLastCy) > 0.25f) {
                        mGlow.setShader(new android.graphics.RadialGradient(
                                cx, cy, maxR, mGlowColors, mGlowStops, android.graphics.Shader.TileMode.CLAMP));
                        mLastGlowR = maxR;
                        mLastCx = cx;
                        mLastCy = cy;
                    }
                    canvas.drawCircle(cx, cy, maxR, mGlow);
                    float ringR = Math.max(2f, maxR - 3.0f);
                    float dotR = Math.max(1.5f, ringR * 0.44f);
                    canvas.drawCircle(cx, cy, ringR, mCore);
                    canvas.drawCircle(cx, cy, ringR, mRing);
                    canvas.drawCircle(cx, cy, dotR, mDot);
                } catch (Throwable ignored) {
                }
            }

            @Override
            public int getIntrinsicWidth() {
                return 28;
            }

            @Override
            public int getIntrinsicHeight() {
                return 20;
            }

            @Override
            public void setAlpha(int alpha) {
                mGlow.setAlpha(alpha);
                mCore.setAlpha(alpha);
                mRing.setAlpha(alpha);
                mDot.setAlpha(alpha);
            }

            @Override
            public void setColorFilter(android.graphics.ColorFilter cf) {
                mRing.setColorFilter(cf);
                mDot.setColorFilter(cf);
            }

            @Override
            public int getOpacity() {
                return android.graphics.PixelFormat.TRANSLUCENT;
            }
        };
    }

    /**
     * Cached circular HUD gauge ring drawable for Volume / Brightness HUDs (rule #8):
     * 2 px outer ring + cached radial tick Path + accent gradient arc progress + soft inner glow.
     * Draws strictly inside bounds with zero per-frame allocations.
     */
    public static final class HudCircularGaugeDrawable extends Drawable {
        private static final int TICK_COUNT = 24;
        private static final float START_ANGLE = 135f;
        private static final float SWEEP_TOTAL = 270f;
        private static final float[] GLOW_STOPS = {0.55f, 0.85f, 1f};

        private final android.graphics.Paint mOuterRingPaint = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        private final android.graphics.Paint mTickPaint = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        private final android.graphics.Paint mArcPaint = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        private final android.graphics.Paint mGlowPaint = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        private final android.graphics.Path mTickPath = new android.graphics.Path();
        private final android.graphics.RectF mArcRect = new android.graphics.RectF();
        private final int[] mGlowColors = new int[3];

        private CarDeckTheme.Palette mPalette;
        private float mFraction = 0.5f;
        private boolean mDirty = true;

        public HudCircularGaugeDrawable(CarDeckTheme.Palette palette) {
            mOuterRingPaint.setStyle(android.graphics.Paint.Style.STROKE);
            mOuterRingPaint.setStrokeWidth(2.0f);
            mTickPaint.setStyle(android.graphics.Paint.Style.STROKE);
            mTickPaint.setStrokeWidth(1.2f);
            mTickPaint.setStrokeCap(android.graphics.Paint.Cap.ROUND);
            mArcPaint.setStyle(android.graphics.Paint.Style.STROKE);
            mArcPaint.setStrokeWidth(2.6f);
            mArcPaint.setStrokeCap(android.graphics.Paint.Cap.ROUND);
            mGlowPaint.setStyle(android.graphics.Paint.Style.FILL);
            applyTheme(palette);
        }

        public void applyTheme(CarDeckTheme.Palette palette) {
            CarDeckTheme.Palette p = palette != null ? palette : CarDeckTheme.palette(CarDeckTheme.THEME_CLASSIC, true);
            if (mPalette == p) {
                return;
            }
            mPalette = p;
            int r = android.graphics.Color.red(p.accent);
            int g = android.graphics.Color.green(p.accent);
            int b = android.graphics.Color.blue(p.accent);
            mOuterRingPaint.setColor(android.graphics.Color.argb(0x4D, r, g, b));
            mTickPaint.setColor(0x4DFFFFFF);
            int br = android.graphics.Color.red(p.accentBright);
            int bg = android.graphics.Color.green(p.accentBright);
            int bb = android.graphics.Color.blue(p.accentBright);
            mGlowColors[0] = android.graphics.Color.argb(0x00, br, bg, bb);
            mGlowColors[1] = android.graphics.Color.argb(0x33, br, bg, bb);
            mGlowColors[2] = android.graphics.Color.argb(0x00, br, bg, bb);
            mDirty = true;
            invalidateSelf();
        }

        public void setFraction(float fraction) {
            float clamped = Math.max(0f, Math.min(1f, fraction));
            if (Math.abs(clamped - mFraction) > 0.002f) {
                mFraction = clamped;
                invalidateSelf();
            }
        }

        @Override
        protected void onBoundsChange(android.graphics.Rect bounds) {
            super.onBoundsChange(bounds);
            mDirty = true;
        }

        private void ensureGeometry(android.graphics.Rect b) {
            if (!mDirty) return;
            float cx = b.exactCenterX();
            float cy = b.exactCenterY();
            float radius = Math.min(b.width(), b.height()) * 0.5f - 2.0f;
            if (radius <= 2f) return;

            mArcRect.set(cx - radius, cy - radius, cx + radius, cy + radius);
            mTickPath.reset();
            float innerR = Math.max(1f, radius - 5.5f);
            float outerR = Math.max(1f, radius - 2.5f);
            for (int i = 0; i <= TICK_COUNT; i++) {
                double deg = START_ANGLE + (SWEEP_TOTAL * i) / TICK_COUNT;
                double rad = Math.toRadians(deg);
                float cos = (float) Math.cos(rad);
                float sin = (float) Math.sin(rad);
                mTickPath.moveTo(cx + cos * innerR, cy + sin * innerR);
                mTickPath.lineTo(cx + cos * outerR, cy + sin * outerR);
            }

            mArcPaint.setShader(new android.graphics.LinearGradient(
                    cx - radius, cy + radius, cx + radius, cy - radius,
                    mPalette.accent, mPalette.accentBright, android.graphics.Shader.TileMode.CLAMP));
            mGlowPaint.setShader(new android.graphics.RadialGradient(
                    cx, cy, Math.max(1f, radius + 1.5f), mGlowColors, GLOW_STOPS,
                    android.graphics.Shader.TileMode.CLAMP));
            mDirty = false;
        }

        @Override
        public void draw(android.graphics.Canvas canvas) {
            if (canvas == null) return;
            android.graphics.Rect b = getBounds();
            if (b == null || b.width() <= 4 || b.height() <= 4) return;
            ensureGeometry(b);
            float cx = b.exactCenterX();
            float cy = b.exactCenterY();
            float radius = Math.min(b.width(), b.height()) * 0.5f - 2.0f;
            if (radius <= 2f) return;

            canvas.drawCircle(cx, cy, radius, mGlowPaint);
            canvas.drawCircle(cx, cy, radius, mOuterRingPaint);
            canvas.drawPath(mTickPath, mTickPaint);
            if (mFraction > 0.005f) {
                canvas.drawArc(mArcRect, START_ANGLE, SWEEP_TOTAL * mFraction, false, mArcPaint);
            }
        }

        @Override
        public void setAlpha(int alpha) {
            mOuterRingPaint.setAlpha(alpha);
            mTickPaint.setAlpha(alpha);
            mArcPaint.setAlpha(alpha);
            mGlowPaint.setAlpha(alpha);
        }

        @Override
        public void setColorFilter(android.graphics.ColorFilter cf) {
            mArcPaint.setColorFilter(cf);
        }

        @Override
        public int getOpacity() {
            return android.graphics.PixelFormat.TRANSLUCENT;
        }
    }

    public static Drawable scrim(Context context) {
        return GlassSurface.forScrim(CarDeckTheme.current(context));
    }

    private static Drawable panelFor(Context context) {
        return GlassSurface.forHud(CarDeckTheme.current(context), PANEL_RADIUS);
    }

    private static void bind(View view, CarDeckTheme.Palette palette) {
        Object tag = view.getTag();
        if (tag instanceof String) {
            String kind = (String) tag;
            if (kind.startsWith("frost")) {
                if ("frost_panel".equals(kind)) {
                    view.setBackground(GlassSurface.forHud(palette, PANEL_RADIUS));
                } else if ("frost_shade".equals(kind)) {
                    view.setBackground(GlassSurface.forShade(palette, PANEL_RADIUS));
                } else if ("frost_hud".equals(kind)) {
                    view.setBackground(GlassSurface.forHud(palette, HUD_RADIUS));
                } else if ("frost_dialog".equals(kind)) {
                    view.setBackground(GlassSurface.forDialog(palette, GlassSurface.RADIUS_DIALOG));
                } else if ("frost_row".equals(kind)) {
                    view.setBackground(GlassSurface.forCard(palette, ROW_RADIUS));
                } else if ("frost_card".equals(kind)) {
                    view.setBackground(GlassSurface.forCard(palette, CARD_RADIUS));
                } else if ("frost_pill".equals(kind)) {
                    view.setBackground(GlassSurface.forInset(palette, PILL_RADIUS));
                } else if ("frost_scrim".equals(kind)) {
                    view.setBackground(GlassSurface.forScrim(palette));
                }
            }
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                bind(group.getChildAt(i), palette);
            }
        }
    }

    private static void applyThemeTree(View view, CarDeckTheme.Palette palette) {
        Drawable bg = view.getBackground();
        if (bg instanceof GlassSurface) {
            ((GlassSurface) bg).applyTheme(palette);
        }
        applyTextThemeSingle(view, palette);
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                applyThemeTree(group.getChildAt(i), palette);
            }
        }
    }
}
