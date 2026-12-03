package com.android.systemui.statusbar.phone;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.util.AttributeSet;
import android.view.View;

import com.android.systemui.glass.Frost;
import com.android.systemui.ui.CarDeckTheme;

/**
 * Circular iOS 26 Liquid Glass A/C power toggle used by the pull-down HVAC card.
 */
public class AcPowerView extends View {
    private CarDeckTheme.Palette mPalette;
    private int mOffGlyph = 0xCCF2F6FC;

    private final Paint mGlyph = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF mArc = new RectF();
    private boolean mOn;

    public AcPowerView(Context context) {
        this(context, null);
    }

    public AcPowerView(Context context, AttributeSet attrs) {
        this(context, attrs, 0);
    }

    public AcPowerView(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        mGlyph.setStyle(Paint.Style.STROKE);
        mGlyph.setStrokeCap(Paint.Cap.ROUND);
        setClickable(true);
        applyTheme(CarDeckTheme.current(context));
    }

    public void applyTheme(CarDeckTheme.Palette palette) {
        if (palette == null) return;
        mPalette = palette;
        mOffGlyph = palette.textPrimary;
        syncBackground();
        invalidate();
    }

    public void setOn(boolean on) {
        if (mOn != on) {
            mOn = on;
            syncBackground();
            invalidate();
        }
    }

    private void syncBackground() {
        CarDeckTheme.Palette p = mPalette != null ? mPalette : CarDeckTheme.current(getContext());
        setBackground(Frost.discDrawable(p, mOn));
    }

    public boolean isOn() {
        return mOn;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        float w = getWidth();
        float h = getHeight();
        float cx = w / 2f;
        float cy = h / 2f;
        float r = Math.min(w, h) / 2f - 1f;

        int onGlyph = mPalette != null ? mPalette.accentBright : Color.WHITE;
        mGlyph.setColor(mOn ? onGlyph : mOffGlyph);
        mGlyph.setStrokeWidth(Math.max(2.0f, r * 0.11f));
        float gr = r * 0.42f;
        mArc.set(cx - gr, cy - gr, cx + gr, cy + gr);
        canvas.drawArc(mArc, -62f, 304f, false, mGlyph);
        canvas.drawLine(cx, cy - gr * 1.12f, cx, cy - gr * 0.16f, mGlyph);
    }
}
