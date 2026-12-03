package com.android.systemui.car;

import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.text.TextUtils;

/**
 * Pure Canvas fallback app icon: draws a low-saturation Liquid Glass rounded square tile with a
 * centered white first character from the app's display label (or package fallback).
 *
 * <p>Guarantees that no launchable app ever renders Android's default green robot icon, without
 * depending on any bitmap or drawable resource.
 */
public final class LabelIcon extends Drawable {

    /** 6 low-saturation automotive-friendly glass base tints selected deterministically by pkg hash. */
    private static final int[] PALETTE_TOP = {
            0xFF455A64, // slate blue-gray
            0xFF3E5C76, // steel blue
            0xFF4A635D, // sage teal
            0xFF5D576B, // muted plum
            0xFF6B5B53, // warm taupe
            0xFF4F6272, // cool dusk
    };

    private static final int[] PALETTE_BOTTOM = {
            0xFF2B3A42,
            0xFF243B4E,
            0xFF2D403C,
            0xFF3A3545,
            0xFF443934,
            0xFF313F4B,
    };

    private final String mPkg;
    private final String mGlyph;
    private final int mColorIndex;
    private final Paint mBgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mStrokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mHighlightPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mTextPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF mRect = new RectF();
    private final RectF mInnerHighlight = new RectF();
    private int mLastShaderHeight = -1;
    private int mAlpha = 255;
    private float mCachedTextSize = -1f;
    private final Paint.FontMetrics mFontMetrics = new Paint.FontMetrics();

    public LabelIcon(String pkg, String label) {
        mPkg = pkg == null ? "" : pkg;
        mGlyph = extractGlyph(label, mPkg);
        int hash = mPkg.isEmpty() ? mGlyph.hashCode() : mPkg.hashCode();
        mColorIndex = (hash & 0x7FFFFFFF) % PALETTE_TOP.length;

        mBgPaint.setStyle(Paint.Style.FILL);

        mStrokePaint.setStyle(Paint.Style.STROKE);
        mStrokePaint.setColor(0x4DFFFFFF);

        mHighlightPaint.setStyle(Paint.Style.FILL);
        mHighlightPaint.setColor(0x1EFFFFFF);

        mTextPaint.setColor(0xFFFFFFFF);
        mTextPaint.setTextAlign(Paint.Align.CENTER);
        mTextPaint.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));
    }

    public String getGlyph() {
        return mGlyph;
    }

    public int getColorIndex() {
        return mColorIndex;
    }

    @Override
    public void draw(Canvas canvas) {
        if (canvas == null) {
            return;
        }
        Rect bounds = getBounds();
        if (bounds == null || bounds.width() <= 0 || bounds.height() <= 0) {
            return;
        }
        float w = bounds.width();
        float h = bounds.height();
        float side = Math.min(w, h);
        float inset = Math.max(1f, side * 0.04f);
        mRect.set(bounds.left + inset, bounds.top + inset,
                bounds.right - inset, bounds.bottom - inset);
        float radius = side * 0.24f;

        if (mLastShaderHeight != bounds.height() || mBgPaint.getShader() == null) {
            mLastShaderHeight = bounds.height();
            mBgPaint.setShader(new LinearGradient(
                    mRect.left, mRect.top, mRect.left, mRect.bottom,
                    PALETTE_TOP[mColorIndex], PALETTE_BOTTOM[mColorIndex],
                    Shader.TileMode.CLAMP));
        }
        mBgPaint.setAlpha(mAlpha);
        canvas.drawRoundRect(mRect, radius, radius, mBgPaint);

        // Subtle top glass sheen
        mInnerHighlight.set(mRect.left + inset, mRect.top + inset,
                mRect.right - inset, mRect.top + mRect.height() * 0.45f);
        mHighlightPaint.setAlpha((int) (0x1E * (mAlpha / 255f)));
        canvas.drawRoundRect(mInnerHighlight, radius * 0.85f, radius * 0.85f, mHighlightPaint);

        // Specular rim stroke
        mStrokePaint.setStrokeWidth(Math.max(1f, side * 0.02f));
        mStrokePaint.setAlpha((int) (0x4D * (mAlpha / 255f)));
        canvas.drawRoundRect(mRect, radius, radius, mStrokePaint);

        // Centered white initial character. setTextSize reloads the typeface on API 19.
        float textSize = side * 0.46f;
        if (mCachedTextSize != textSize) {
            mCachedTextSize = textSize;
            mTextPaint.setTextSize(textSize);
            mTextPaint.getFontMetrics(mFontMetrics);
        }
        mTextPaint.setAlpha(mAlpha);
        float cx = mRect.centerX();
        float cy = mRect.centerY() - (mFontMetrics.ascent + mFontMetrics.descent) * 0.5f;
        canvas.drawText(mGlyph, cx, cy, mTextPaint);
    }

    @Override
    public void setAlpha(int alpha) {
        mAlpha = Math.max(0, Math.min(255, alpha));
        invalidateSelf();
    }

    @Override
    public void setColorFilter(ColorFilter colorFilter) {
        mBgPaint.setColorFilter(colorFilter);
        mTextPaint.setColorFilter(colorFilter);
        invalidateSelf();
    }

    @Override
    public int getOpacity() {
        return PixelFormat.TRANSLUCENT;
    }

    @Override
    public int getIntrinsicWidth() {
        return 136;
    }

    @Override
    public int getIntrinsicHeight() {
        return 136;
    }

    private static String extractGlyph(String label, String pkg) {
        String src = label == null ? "" : label.trim();
        if (TextUtils.isEmpty(src) && !TextUtils.isEmpty(pkg)) {
            int dot = pkg.lastIndexOf('.');
            src = (dot >= 0 && dot + 1 < pkg.length()) ? pkg.substring(dot + 1) : pkg;
        }
        if (src != null) {
            for (int i = 0; i < src.length(); ) {
                int cp = src.codePointAt(i);
                int charCount = Character.charCount(cp);
                if (!Character.isWhitespace(cp)) {
                    String ch = src.substring(i, i + charCount);
                    if (cp >= 'a' && cp <= 'z') {
                        return ch.toUpperCase(java.util.Locale.US);
                    }
                    return ch;
                }
                i += charCount;
            }
        }
        return "A";
    }
}
