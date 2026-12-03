package com.android.systemui;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Shader;
import android.os.BatteryManager;
import android.util.AttributeSet;
import android.view.View;

import com.android.systemui.ui.CarDeckTheme;

/**
 * Battery meter drawn programmatically (the factory APK ships no battery PNGs; it draws
 * the level glyph in code, so this class keeps the same approach).
 */
public class BatteryMeterView extends View {
    private int mColorFrame;
    private int mColorFill;
    private int mColorWarn;
    private int mColorLow;
    private int mColorCharging;
    private int mColorChargingBright;

    private final Paint mFramePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF mRect = new RectF();
    private boolean mShaderDirty = true;
    private int mLastShaderColor = 0;

    private int mLevel = -1;
    private boolean mCharging;
    private boolean mRegistered;

    private final BroadcastReceiver mReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            applyIntent(intent);
        }
    };

    public BatteryMeterView(Context context) {
        this(context, null);
    }

    public BatteryMeterView(Context context, AttributeSet attrs) {
        super(context, attrs);
        mColorFrame = getResources().getColor(R.color.cardeck_text_secondary);
        mColorFill = CarDeckTheme.SEMANTIC_OK;
        mColorWarn = CarDeckTheme.SEMANTIC_WARN;
        mColorLow = CarDeckTheme.SEMANTIC_DANGER;
        mColorCharging = CarDeckTheme.SEMANTIC_INFO;
        mColorChargingBright = 0xFF76A4CA;
        mFramePaint.setStyle(Paint.Style.STROKE);
        mFramePaint.setStrokeWidth(1.6f);
        mFramePaint.setStrokeJoin(Paint.Join.ROUND);
        mFramePaint.setColor(mColorFrame);
        mFillPaint.setStyle(Paint.Style.FILL);
        mFillPaint.setColor(mColorFill);
        applyTheme(CarDeckTheme.current(context));
    }

    public void applyTheme(CarDeckTheme.Palette palette) {
        if (palette == null) return;
        mColorFrame = palette.textSecondary;
        mColorCharging = palette.accent;
        mColorChargingBright = palette.accentBright;
        mFramePaint.setColor(mColorFrame);
        mShaderDirty = true;
        invalidate();
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        mShaderDirty = true;
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (mRegistered) {
            return;
        }
        IntentFilter filter = new IntentFilter(Intent.ACTION_BATTERY_CHANGED);
        Intent sticky = getContext().registerReceiver(mReceiver, filter);
        mRegistered = true;
        if (sticky != null) {
            applyIntent(sticky);
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        if (mRegistered) {
            com.android.systemui.core.perf.MainThreadAndObservers.unregisterReceiverSafe(
                    getContext(), mReceiver);
            mRegistered = false;
        }
        super.onDetachedFromWindow();
    }

    private void applyIntent(Intent intent) {
        if (intent == null) {
            return;
        }
        int level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
        int scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
        if (level >= 0 && scale > 0) {
            mLevel = (int) (level * 100f / scale);
        }
        int status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
        mCharging = status == BatteryManager.BATTERY_STATUS_CHARGING
                || status == BatteryManager.BATTERY_STATUS_FULL;
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) {
            return;
        }
        float stroke = mFramePaint.getStrokeWidth();
        float capWidth = w * 0.08f;
        float capHeight = h * 0.30f;

        mFramePaint.setColor(mCharging ? mColorChargingBright : mColorFrame);
        mRect.set(stroke, stroke, w - capWidth - stroke, h - stroke);
        float radius = Math.min(mRect.width(), mRect.height()) * 0.12f;
        canvas.drawRoundRect(mRect, radius, radius, mFramePaint);

        // positive terminal
        mRect.set(w - capWidth, (h - capHeight) / 2f, w, (h + capHeight) / 2f);
        canvas.drawRect(mRect.left, mRect.top + 1, mRect.right, mRect.bottom - 1, mFramePaint);

        if (mLevel < 0) {
            return;
        }
        int baseColor = mCharging ? mColorCharging
                : (mLevel <= 15 ? mColorLow : (mLevel <= 30 ? mColorWarn : mColorFill));
        float inner = stroke + 1.5f;
        float fullWidth = w - capWidth - inner * 2;
        float fillWidth = Math.max(0, fullWidth * mLevel / 100f);
        if (mShaderDirty || mLastShaderColor != baseColor) {
            mLastShaderColor = baseColor;
            int endColor = mCharging ? mColorChargingBright
                    : Color.argb(0xFF,
                            Math.min(255, Color.red(baseColor) + 32),
                            Math.min(255, Color.green(baseColor) + 32),
                            Math.min(255, Color.blue(baseColor) + 32));
            mFillPaint.setShader(new LinearGradient(
                    inner, 0f, Math.max(inner + 1f, inner + fullWidth), 0f,
                    baseColor, endColor, Shader.TileMode.CLAMP));
            mShaderDirty = false;
        }
        mRect.set(inner, inner, inner + fillWidth, h - inner);
        if (fillWidth > 0) {
            canvas.drawRoundRect(mRect, radius, radius, mFillPaint);
        }
    }
}

