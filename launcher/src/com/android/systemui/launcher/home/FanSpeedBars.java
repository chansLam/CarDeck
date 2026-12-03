package com.android.systemui.launcher.home;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.view.View;

import com.android.systemui.ui.CarDeckTheme;

/**
 * Factory {@code WTFanSpeedBar} equivalent: ascending HUD glass capsule bars with accent gradient
 * and soft inner glow on the active peak bar.
 */
final class FanSpeedBars extends View {

    private static final int BARS = AcSource.WIND_MAX;
    private static final int BAR_W = 7;
    private static final int BAR_GAP = 5;
    private static final int BAR_MIN_H = 7;
    private static final int BAR_STEP = 2;
    private static final float[] GLOW_STOPS = {0f, 0.5f, 1f};

    private final Paint mPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mActivePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mGlowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mRimPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF mRect = new RectF();
    private final int[] mGlowColors = new int[3];
    private int mActiveColor = 0xFF4A86B9;
    private int mActiveBright = 0xFF76A4CA;
    private int mRailColor = 0x30FFFFFF;
    private int mLevel;
    private int mLastH = -1;
    private boolean mShaderDirty = true;

    FanSpeedBars(Context context) {
        super(context);
        mRimPaint.setStyle(Paint.Style.STROKE);
        mRimPaint.setStrokeWidth(0.9f);
        mGlowPaint.setStyle(Paint.Style.FILL);
        applyTheme(CarDeckTheme.current(context));
    }

    void applyTheme(CarDeckTheme.Palette palette) {
        if (palette == null) return;
        mActiveColor = palette.accent;
        mActiveBright = palette.accentBright;
        mRailColor = palette.markerInactive;
        mRimPaint.setColor(Color.argb(0x99,
                Color.red(palette.accentBright), Color.green(palette.accentBright), Color.blue(palette.accentBright)));
        mShaderDirty = true;
        invalidate();
    }

    void setLevel(int level) {
        int clamped = Math.max(0, Math.min(BARS, level));
        if (clamped != mLevel) {
            mLevel = clamped;
            invalidate();
        }
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        mShaderDirty = true;
    }

    private void ensureShaders(int h) {
        if (!mShaderDirty && h == mLastH && mActivePaint.getShader() != null) {
            return;
        }
        mLastH = h;
        mShaderDirty = false;
        mActivePaint.setShader(new LinearGradient(
                0f, 0f, 0f, Math.max(1f, h),
                mActiveBright, mActiveColor, Shader.TileMode.CLAMP));
        int r = Color.red(mActiveBright);
        int g = Color.green(mActiveBright);
        int b = Color.blue(mActiveBright);
        mGlowColors[0] = Color.argb(0x52, r, g, b);
        mGlowColors[1] = Color.argb(0x1E, r, g, b);
        mGlowColors[2] = Color.argb(0x00, r, g, b);
        mGlowPaint.setShader(new RadialGradient(0f, 0f, 9f, mGlowColors, GLOW_STOPS, Shader.TileMode.CLAMP));
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int w = BARS * BAR_W + (BARS - 1) * BAR_GAP;
        int h = BAR_MIN_H + (BARS - 1) * BAR_STEP;
        setMeasuredDimension(w, h);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        int vh = getHeight();
        if (vh <= 0) return;
        ensureShaders(vh);
        float bottom = vh;
        for (int i = 0; i < BARS; i++) {
            float h = BAR_MIN_H + i * BAR_STEP;
            float left = i * (BAR_W + BAR_GAP);
            mRect.set(left, bottom - h, left + BAR_W, bottom);
            boolean active = i < mLevel;
            float r = BAR_W / 2f;
            if (active) {
                if (i == mLevel - 1) {
                    canvas.save();
                    canvas.translate(left + r, bottom - h * 0.5f);
                    canvas.drawCircle(0f, 0f, Math.min(9f, Math.min(left + r, vh * 0.5f)), mGlowPaint);
                    canvas.restore();
                }
                canvas.drawRoundRect(mRect, r, r, mActivePaint);
                canvas.drawRoundRect(mRect, r, r, mRimPaint);
            } else {
                mPaint.setColor(mRailColor);
                canvas.drawRoundRect(mRect, r, r, mPaint);
            }
        }
    }
}
