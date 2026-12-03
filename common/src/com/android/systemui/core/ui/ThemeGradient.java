package com.android.systemui.core.ui;

import android.graphics.LinearGradient;
import android.graphics.RadialGradient;
import android.graphics.Shader;

/**
 * Immutable gradient specification and size-keyed {@link Shader} cache for CarDeck theme wallpapers.
 *
 * <p>Replaces the legacy multi-pass light-band / aurora-orb / horizon composite with a single
 * deterministic {@link LinearGradient} or {@link RadialGradient} derived from the factory
 * WT-Launcher theme gradients. Strictly API 19 / Dalvik compatible (no Java 8 APIs).
 */
public final class ThemeGradient {

    public enum Type {
        LINEAR,
        RADIAL
    }

    /** Immutable gradient stop ({@code pos} in {@code [0, 1]}, opaque ARGB {@code color}). */
    public static final class Stop {
        public final float pos;
        public final int color;

        public Stop(float pos, int color) {
            this.pos = pos;
            this.color = color;
        }
    }

    public final Type type;
    /** Linear gradient angle in degrees (CSS-style: 0° bottom->top, 90° left->right or vertical spec). */
    public final float angleDeg;
    /** Normalized radial center X in {@code [0, 1]} (unused for linear). */
    public final float centerX;
    /** Normalized radial center Y in {@code [0, 1]} (unused for linear). */
    public final float centerY;

    private final Stop[] mStops;
    private final int[] mColors;
    private final float[] mPositions;

    // Single-slot size-keyed Shader cache per ThemeGradient instance (avoids per-frame allocation).
    private final Object mCacheLock = new Object();
    private Shader mCachedShader;
    private int mCachedW;
    private int mCachedH;

    private ThemeGradient(Type type, float angleDeg, float centerX, float centerY, Stop[] stops) {
        if (type == null) {
            throw new IllegalArgumentException("type == null");
        }
        if (stops == null || stops.length < 2) {
            throw new IllegalArgumentException("stops must contain at least 2 entries");
        }
        float prev = -1f;
        Stop[] copied = new Stop[stops.length];
        int[] colors = new int[stops.length];
        float[] positions = new float[stops.length];
        for (int i = 0; i < stops.length; i++) {
            Stop s = stops[i];
            if (s == null) {
                throw new IllegalArgumentException("null stop at index " + i);
            }
            if (s.pos < 0f || s.pos > 1f || s.pos < prev) {
                throw new IllegalArgumentException("non-monotonic stop pos at index " + i + ": " + s.pos);
            }
            prev = s.pos;
            copied[i] = s;
            colors[i] = s.color;
            positions[i] = s.pos;
        }
        this.type = type;
        this.angleDeg = angleDeg;
        this.centerX = centerX;
        this.centerY = centerY;
        this.mStops = copied;
        this.mColors = colors;
        this.mPositions = positions;
    }

    /** Creates a linear gradient specification with explicit angle in degrees and ordered stops. */
    public static ThemeGradient linear(float angleDeg, Stop... stops) {
        return new ThemeGradient(Type.LINEAR, angleDeg, 0.5f, 0.5f, stops);
    }

    /** Creates a radial gradient specification with normalized center {@code (centerX, centerY)}. */
    public static ThemeGradient radial(float centerX, float centerY, Stop... stops) {
        return new ThemeGradient(Type.RADIAL, 0f, centerX, centerY, stops);
    }

    /** Returns a defensive copy of the gradient stops. */
    public Stop[] stops() {
        Stop[] copy = new Stop[mStops.length];
        System.arraycopy(mStops, 0, copy, 0, mStops.length);
        return copy;
    }

    /** Number of gradient stops. */
    public int stopCount() {
        return mStops.length;
    }

    /** Stop at {@code index}. */
    public Stop stopAt(int index) {
        return mStops[index];
    }

    /** Convenience accessor for the color at {@code index}. */
    public int colorAt(int index) {
        return mColors[index];
    }

    /** Convenience accessor for the normalized position at {@code index}. */
    public float positionAt(int index) {
        return mPositions[index];
    }

    /** Defensive copy of stop colors array (for drawables such as swatch previews). */
    public int[] colors() {
        int[] copy = new int[mColors.length];
        System.arraycopy(mColors, 0, copy, 0, mColors.length);
        return copy;
    }

    /**
     * Returns a cached {@link Shader} for {@code (w, h)}, rebuilding only when the requested
     * dimensions change or {@link #clearCache()} was called.
     */
    public Shader shader(int w, int h) {
        if (w <= 0 || h <= 0) {
            return null;
        }
        synchronized (mCacheLock) {
            if (mCachedShader != null && mCachedW == w && mCachedH == h) {
                return mCachedShader;
            }
            Shader created = buildShader(w, h);
            mCachedShader = created;
            mCachedW = w;
            mCachedH = h;
            return created;
        }
    }

    /** Clears the cached {@link Shader} (called on theme switch or memory trim). */
    public void clearCache() {
        synchronized (mCacheLock) {
            mCachedShader = null;
            mCachedW = 0;
            mCachedH = 0;
        }
    }

    private Shader buildShader(int w, int h) {
        if (type == Type.RADIAL) {
            float cx = w * centerX;
            float cy = h * centerY;
            // Radius spans from center to the farthest edge/corner along the top coverage.
            float dx = Math.max(cx, w - cx);
            float dy = Math.max(cy, h - cy);
            float radius = Math.max(1f, (float) Math.hypot(dx, dy));
            return new RadialGradient(cx, cy, radius, mColors, mPositions, Shader.TileMode.CLAMP);
        }

        // Linear gradient geometry:
        // - 90°  : vertical top -> bottom (0, 0) -> (0, h)
        // - 135° : diagonal top-center -> bottom-right (w * 0.5, 0) -> (w, h)
        // - general angleDeg: vector oriented along angleDeg (0° = right, 90° = down, 135° = down-right/SW)
        float x0;
        float y0;
        float x1;
        float y1;
        if (Math.abs(angleDeg - 90f) < 0.01f) {
            x0 = 0f;
            y0 = 0f;
            x1 = 0f;
            y1 = h;
        } else if (Math.abs(angleDeg - 135f) < 0.01f) {
            // Factory Classic spec: 135° diagonal, start top-center -> end bottom-right.
            x0 = w * 0.5f;
            y0 = 0f;
            x1 = w;
            y1 = h;
        } else {
            double rad = Math.toRadians(angleDeg);
            float vx = (float) Math.cos(rad);
            float vy = (float) Math.sin(rad);
            float halfLen = (Math.abs(vx) * w + Math.abs(vy) * h) * 0.5f;
            float cx = w * 0.5f;
            float cy = h * 0.5f;
            x0 = cx - vx * halfLen;
            y0 = cy - vy * halfLen;
            x1 = cx + vx * halfLen;
            y1 = cy + vy * halfLen;
        }
        return new LinearGradient(x0, y0, x1, y1, mColors, mPositions, Shader.TileMode.CLAMP);
    }
}
