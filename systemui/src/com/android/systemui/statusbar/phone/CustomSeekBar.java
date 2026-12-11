package com.android.systemui.statusbar.phone;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.LayerDrawable;
import android.util.AttributeSet;
import android.widget.SeekBar;

import com.android.systemui.ui.CarDeckTheme;

/**
 * SeekBar that paints the progress layer up to the current fraction with a cached accent gradient
 * and luminous tip highlight (zero per-frame allocations).
 */
public class CustomSeekBar extends SeekBar {
    private final Paint mFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mTickPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mMarkerPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF mFillRect = new RectF();
    private int mAccent = 0xFF4A86B9;
    private int mAccentBright = 0xFF76A4CA;
    private int mMarkerInactive = 0x66FFFFFF;
    private boolean mThemeApplied;
    private float mLastTrackW = -1f;
    private boolean mShaderDirty = true;

    public CustomSeekBar(Context context) {
        this(context, null);
    }

    public CustomSeekBar(Context context, AttributeSet attrs) {
        this(context, attrs, 0);
    }

    public CustomSeekBar(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        mFillPaint.setStyle(Paint.Style.FILL);
        mTickPaint.setStyle(Paint.Style.STROKE);
        mTickPaint.setStrokeWidth(1.0f);
        mMarkerPaint.setStyle(Paint.Style.STROKE);
        mMarkerPaint.setStrokeWidth(2.0f);
        applyTheme(CarDeckTheme.current(context));
    }

    public void applyTheme(CarDeckTheme.Palette palette) {
        if (palette == null) return;
        if (mThemeApplied
                && mAccent == palette.accent
                && mAccentBright == palette.accentBright
                && mMarkerInactive == palette.markerInactive) {
            return;
        }
        mThemeApplied = true;
        mAccent = palette.accent;
        mAccentBright = palette.accentBright;
        mMarkerInactive = palette.markerInactive;
        mTickPaint.setColor(palette.markerInactive);
        mMarkerPaint.setColor(palette.accentBright);
        mShaderDirty = true;
        invalidate();
    }

    @Override
    public void setProgressDrawable(Drawable d) {
        super.setProgressDrawable(d);
        if (getWidth() > 0 && getHeight() > 0) {
            updateTrackBounds(getWidth(), getHeight());
        }
        mShaderDirty = true;
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        updateTrackBounds(w, h);
        mShaderDirty = true;
    }

    /** The custom renderer does not call SeekBar.onDraw, so it must establish drawable bounds. */
    private void updateTrackBounds(int w, int h) {
        Drawable drawable = getProgressDrawable();
        if (drawable == null) {
            return;
        }
        int trackWidth = Math.max(0, w - getPaddingLeft() - getPaddingRight());
        int trackHeight = Math.max(1, h - getPaddingTop() - getPaddingBottom());
        drawable.setBounds(0, 0, trackWidth, trackHeight);
    }

    private void ensureShaders(Rect rect) {
        float w = Math.max(1f, rect.width());
        if (!mShaderDirty && Math.abs(w - mLastTrackW) < 0.5f && mFillPaint.getShader() != null) {
            return;
        }
        mLastTrackW = w;
        mFillPaint.setShader(new LinearGradient(
                rect.left, 0f, rect.right, 0f, mAccent, mAccentBright, Shader.TileMode.CLAMP));
        mShaderDirty = false;
    }

    @Override
    protected synchronized void onDraw(Canvas canvas) {
        Drawable d = getProgressDrawable();
        if (d != null && d.getBounds().isEmpty() && getWidth() > 0 && getHeight() > 0) {
            updateTrackBounds(getWidth(), getHeight());
        }
        drawTrack(canvas);
        drawThumb(canvas);
    }

    private void drawTrack(Canvas canvas) {
        Drawable d = getProgressDrawable();
        if (d == null) {
            return;
        }
        int saveCount = canvas.save();
        canvas.translate(getPaddingLeft(), getPaddingTop());
        Drawable background = null;
        if (d instanceof LayerDrawable) {
            background = ((LayerDrawable) d).findDrawableByLayerId(android.R.id.background);
        }
        if (background == null) {
            background = d;
        }
        background.draw(canvas);
        Rect rect = d.getBounds();
        if (rect.width() > 0 && rect.height() > 0) {
            ensureShaders(rect);
            float fillW = rect.width() * getFrac();
            if (fillW > 0.5f) {
                float radius = rect.height() * 0.5f;
                mFillRect.set(rect.left, rect.top, rect.left + fillW, rect.bottom);
                canvas.drawRoundRect(mFillRect, radius, radius, mFillPaint);
                float tipX = Math.max(rect.left + radius, Math.min(rect.right - radius, rect.left + fillW));
                mMarkerPaint.setStrokeWidth(2.0f);
                canvas.drawLine(tipX, rect.top - 3.0f, tipX, rect.bottom + 5.0f, mMarkerPaint);

                int tickCount = 10;
                int selectedTick = Math.round(getFrac() * tickCount);
                float tickY = rect.bottom + 3.0f;
                float tickBottom = Math.min(getHeight(), tickY + 4.0f);
                if (tickBottom > tickY) {
                    for (int i = 0; i <= tickCount; i++) {
                        float tickX = rect.left + rect.width() * i / tickCount;
                        mTickPaint.setColor(i == selectedTick ? mAccentBright : 0x66FFFFFF);
                        canvas.drawLine(tickX, tickY, tickX, tickBottom, mTickPaint);
                    }
                }
            }
        }
        canvas.restoreToCount(saveCount);
    }

    private void drawThumb(Canvas canvas) {
        // The HUD draws its own vertical progress marker in drawTrack(). Keeping the framework
        // thumb hidden avoids Frost.tintSeekBar() adding a second circular marker on API 19.
    }

    private float getFrac() {
        return getMax() <= 0 ? 0f : (float) getProgress() / getMax();
    }
}
