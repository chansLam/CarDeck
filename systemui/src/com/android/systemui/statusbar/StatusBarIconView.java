package com.android.systemui.statusbar;

import android.content.Context;
import android.graphics.drawable.Drawable;
import android.util.AttributeSet;
import android.widget.ImageView;

/**
 * Single status bar icon (notification or system icon slot).
 *
 * <p>P1 keeps the factory role: it is a fixed-size {@link ImageView} that renders a
 * {@link Drawable} supplied by the icon controllers. The animation / alpha rules that the
 * factory applies for "dimmed" and "no filters" states arrive with P3.
 */
public class StatusBarIconView extends ImageView {
    private String mSlot;

    public StatusBarIconView(Context context) {
        this(context, null);
    }

    public StatusBarIconView(Context context, AttributeSet attrs) {
        super(context, attrs);
        setScaleType(ImageView.ScaleType.CENTER_INSIDE);
    }

    public void setSlot(String slot) {
        mSlot = slot;
    }

    public String getSlot() {
        return mSlot;
    }

    public void setIcon(Drawable icon) {
        setImageDrawable(icon);
    }

    public void setIconVisibility(boolean visible) {
        setVisibility(visible ? VISIBLE : GONE);
    }
}
