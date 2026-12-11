package com.android.systemui.statusbar.phone;

import android.animation.ArgbEvaluator;
import android.animation.ValueAnimator;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.view.View;

/**
 * Background alpha transitions for the status / navigation bars.
 *
 * <p>The factory {@code BarTransitions} cross-fades {@code system_bar_background} between
 * transparent, semi-transparent and opaque. The colors here come from
 * {@code colors.xml} ({@code system_bar_background_opaque} = #00000000,
 * {@code system_bar_background_semi_transparent} = #66000000).
 */
public class BarTransitions {
    public static final int MODE_TRANSPARENT = 0;
    public static final int MODE_SEMI_TRANSPARENT = 1;
    public static final int MODE_OPAQUE = 2;

    private static final int COLOR_SEMI = 0x66000000;
    private static final int COLOR_OPAQUE = 0x00000000;

    private final View mView;
    private final ColorDrawable mBackground = new ColorDrawable(Color.TRANSPARENT);
    private ValueAnimator mAnimator;
    private int mMode = MODE_TRANSPARENT;

    public BarTransitions(View view) {
        mView = view;
        view.setBackground(mBackground);
    }

    public int getMode() {
        return mMode;
    }

    public void setMode(int mode, boolean animate) {
        if (mMode == mode) {
            return;
        }
        mMode = mode;
        int target = targetColor(mode);
        if (mAnimator != null) {
            mAnimator.cancel();
        }
        if (!animate) {
            mBackground.setColor(target);
            return;
        }
        mAnimator = ValueAnimator.ofObject(new ArgbEvaluator(), mBackground.getColor(), target);
        mAnimator.setDuration(250);
        mAnimator.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override
            public void onAnimationUpdate(ValueAnimator animation) {
                mBackground.setColor((Integer) animation.getAnimatedValue());
            }
        });
        mAnimator.start();
    }

    private static int targetColor(int mode) {
        switch (mode) {
            case MODE_OPAQUE:
                return COLOR_OPAQUE;
            case MODE_SEMI_TRANSPARENT:
                return COLOR_SEMI;
            default:
                return Color.TRANSPARENT;
        }
    }
}
