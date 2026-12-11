package com.android.systemui.statusbar.phone;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.util.AttributeSet;
import android.view.View;

import com.android.systemui.ui.CarDeckTheme;

/**
 * Eight-step fan level meter used by the air-condition HUDs.
 *
 * <p>Upgraded with cached vertical accent gradient bars and subtle peak glow (within view bounds,
 * zero per-frame allocations).
 */
public class WTFanSpeedBar extends View {
    private static final int ITEM_WIDTH = 10;
    private static final int ITEM_INTERVAL = 12;
    private static final int ITEM_MIN_HEIGHT = 12;
    private static final int ITEM_HEIGHT_DELTA = 4;
    private static final float[] GLOW_STOPS = {0f, 0.55f, 1f};

    private final Paint mPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mActivePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mGlowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF mBar = new RectF();
    private final int[] mGlowColors = new int[3];
    private int mActiveColor = 0xFF4A86B9;
    private int mAccentBright = 0xFF76A4CA;
    private int mRailColor = 0x33FFFFFF;
    private boolean mThemeApplied;
    private int mMax = 8;
    private int mProgress = 3;
    private boolean mShaderDirty = true;

    public WTFanSpeedBar(Context context) {
        this(context, null);
    }

    public WTFanSpeedBar(Context context, AttributeSet attrs) {
        this(context, attrs, 0);
    }

    public WTFanSpeedBar(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        mActivePaint.setStyle(Paint.Style.FILL);
        mGlowPaint.setStyle(Paint.Style.FILL);
        applyTheme(CarDeckTheme.current(context));
    }

    public void applyTheme(CarDeckTheme.Palette palette) {
        if (palette == null) return;
        if (mThemeApplied
                && mActiveColor == palette.accent
                && mAccentBright == palette.accentBright
                && mRailColor == palette.markerInactive) {
            return;
        }
        mThemeApplied = true;
        mActiveColor = palette.accent;
        mAccentBright = palette.accentBright;
        mRailColor = palette.markerInactive;
        mShaderDirty = true;
        invalidate();
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        mShaderDirty = true;
    }

    private void ensureShaders(float top, float bottom) {
        if (!mShaderDirty && mActivePaint.getShader() != null) {
            return;
        }
        mActivePaint.setShader(new LinearGradient(
                0f, top, 0f, bottom, mAccentBright, mActiveColor, Shader.TileMode.CLAMP));
        int r = Color.red(mAccentBright);
        int g = Color.green(mAccentBright);
        int b = Color.blue(mAccentBright);
        mGlowColors[0] = Color.argb(0x55, r, g, b);
        mGlowColors[1] = Color.argb(0x20, r, g, b);
        mGlowColors[2] = Color.argb(0x00, r, g, b);
        mGlowPaint.setShader(new RadialGradient(0f, 0f, 10f, mGlowColors, GLOW_STOPS, Shader.TileMode.CLAMP));
        mShaderDirty = false;
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int desiredWidth = mMax > 0
                ? (ITEM_WIDTH * mMax) + (ITEM_INTERVAL * (mMax - 1)) : 0;
        int desiredHeight = mMax > 0 ? ITEM_MIN_HEIGHT + (ITEM_HEIGHT_DELTA * (mMax - 1)) : 0;
        setMeasuredDimension(
                resolveSize(desiredWidth + getPaddingLeft() + getPaddingRight(), widthMeasureSpec),
                resolveSize(desiredHeight + getPaddingTop() + getPaddingBottom(), heightMeasureSpec));
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float usable = getHeight() - getPaddingTop() - getPaddingBottom();
        float bottom = getPaddingTop() + usable;
        ensureShaders(getPaddingTop(), bottom);
        canvas.save();
        canvas.translate(getPaddingLeft(), 0f);
        if (mProgress > 0 && mProgress <= mMax) {
            int peak = mProgress - 1;
            float peakH = ITEM_MIN_HEIGHT + ITEM_HEIGHT_DELTA * peak;
            float peakCx = (ITEM_WIDTH + ITEM_INTERVAL) * peak + ITEM_WIDTH * 0.5f;
            float peakCy = bottom - peakH * 0.5f;
            float maxR = Math.min(10f, Math.min(peakCy - getPaddingTop(), bottom - peakCy));
            if (maxR > 2f) {
                canvas.save();
                canvas.translate(peakCx, peakCy);
                canvas.drawCircle(0f, 0f, maxR, mGlowPaint);
                canvas.restore();
            }
        }
        mPaint.setColor(mRailColor);
        for (int i = 0; i < mMax; i++) {
            float h = ITEM_MIN_HEIGHT + ITEM_HEIGHT_DELTA * i;
            float left = (ITEM_WIDTH + ITEM_INTERVAL) * i;
            mBar.set(left, bottom - h, left + ITEM_WIDTH, bottom);
            canvas.drawRoundRect(mBar, 3f, 3f, i < mProgress ? mActivePaint : mPaint);
        }
        canvas.restore();
    }

    public void setProgress(int progress) {
        int clamped = Math.max(0, Math.min(mMax, progress));
        if (mProgress != clamped) {
            mProgress = clamped;
            invalidate();
        }
    }

    public int getProgress() {
        return mProgress;
    }

    public void setMax(int max) {
        if (max >= 0 && mMax != max) {
            mMax = max;
            if (mProgress > mMax) {
                mProgress = mMax;
            }
            if (getWidth() > 0) {
                requestLayout();
                invalidate();
            }
        }
    }

    public int getMax() {
        return mMax;
    }
}
