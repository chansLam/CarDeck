package com.android.systemui.statusbar.phone;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.util.AttributeSet;
import android.widget.ProgressBar;

import com.android.systemui.ui.CarDeckTheme;

/**
 * Ten-step segmented bar used by the light-height HUD.
 *
 * <p>Upgraded with cached vertical accent gradient ticks and soft radial glow behind the active
 * leading tick (drawn strictly inside bounds, zero per-frame allocations).
 */
public class WTTickMarkBar extends ProgressBar {
    private static final int TICK_HEIGHT = 12;
    private static final int TICK_WIDTH = 3;
    private static final float[] GLOW_STOPS = {0f, 0.5f, 1f};

    private final Paint mPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mActivePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mGlowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final int[] mGlowColors = new int[3];
    private int mProgressColor = 0xFF4A86B9;
    private int mAccentBright = 0xFF76A4CA;
    private int mRailColor = 0x33FFFFFF;
    private boolean mThemeApplied;
    private boolean mShaderDirty = true;

    public WTTickMarkBar(Context context) {
        this(context, null);
    }

    public WTTickMarkBar(Context context, AttributeSet attrs) {
        this(context, attrs, 0);
    }

    public WTTickMarkBar(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        mActivePaint.setStyle(Paint.Style.FILL);
        mGlowPaint.setStyle(Paint.Style.FILL);
        applyTheme(CarDeckTheme.current(context));
    }

    public void applyTheme(CarDeckTheme.Palette palette) {
        if (palette == null) return;
        if (mThemeApplied
                && mProgressColor == palette.accent
                && mAccentBright == palette.accentBright
                && mRailColor == palette.markerInactive) {
            return;
        }
        mThemeApplied = true;
        mProgressColor = palette.accent;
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
                0f, top, 0f, bottom, mAccentBright, mProgressColor, Shader.TileMode.CLAMP));
        int r = Color.red(mAccentBright);
        int g = Color.green(mAccentBright);
        int b = Color.blue(mAccentBright);
        mGlowColors[0] = Color.argb(0x66, r, g, b);
        mGlowColors[1] = Color.argb(0x26, r, g, b);
        mGlowColors[2] = Color.argb(0x00, r, g, b);
        float glowR = Math.max(4f, Math.min(9f, (bottom - top) * 0.7f));
        mGlowPaint.setShader(new RadialGradient(0f, 0f, glowR, mGlowColors, GLOW_STOPS, Shader.TileMode.CLAMP));
        mShaderDirty = false;
    }

    @Override
    protected synchronized void onDraw(Canvas canvas) {
        int widthUsable = getWidth() - getPaddingLeft() - getPaddingRight();
        if (widthUsable <= 0) {
            return;
        }
        float delta = (widthUsable - TICK_WIDTH) / (float) Math.max(1, getMax());
        float bottom = getHeight() - 1f;
        float top = bottom - TICK_HEIGHT;
        ensureShaders(top, bottom);

        int prog = getProgress();
        canvas.save();
        canvas.translate(getPaddingLeft(), 0f);
        if (prog >= 0 && prog <= getMax()) {
            float leadCx = prog * delta + TICK_WIDTH * 0.5f;
            float leadCy = (top + bottom) * 0.5f;
            float maxR = Math.min(8f, Math.min(leadCy, getHeight() - leadCy));
            if (maxR > 2f) {
                canvas.save();
                canvas.translate(leadCx, leadCy);
                canvas.drawCircle(0f, 0f, maxR, mGlowPaint);
                canvas.restore();
            }
        }
        mPaint.setColor(mRailColor);
        for (int i = 0; i <= getMax(); i++) {
            boolean on = i <= prog;
            float left = i * delta;
            canvas.drawRect(left, top, left + TICK_WIDTH, bottom, on ? mActivePaint : mPaint);
        }
        canvas.restore();
    }

    public void setProgressColor(int progressColor) {
        if (mProgressColor == progressColor) {
            return;
        }
        mProgressColor = progressColor;
        mShaderDirty = true;
        invalidate();
    }

    @Override
    public synchronized void setProgress(int progress) {
        super.setProgress(progress);
        invalidate();
    }
}
