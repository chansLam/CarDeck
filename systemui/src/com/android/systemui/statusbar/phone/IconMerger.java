package com.android.systemui.statusbar.phone;

import android.content.Context;
import android.util.AttributeSet;
import android.view.View;
import android.widget.LinearLayout;

/**
 * Horizontal container for notification icons. When the icons overflow the available
 * width it collapses the extra ones into a "more" indicator, matching the factory
 * {@code IconMerger}.
 */
public class IconMerger extends LinearLayout {
    private View mMoreView;
    private int mIconSize;
    private int mMaxIcons = Integer.MAX_VALUE;

    public IconMerger(Context context) {
        this(context, null);
    }

    public IconMerger(Context context, AttributeSet attrs) {
        super(context, attrs);
        setOrientation(HORIZONTAL);
        mIconSize = 18;
    }

    public void setMoreView(View moreView) {
        mMoreView = moreView;
        updateMoreVisibility();
    }

    public void setMaxIcons(int max) {
        mMaxIcons = max;
    }

    @Override
    public void addView(View child, int index, android.view.ViewGroup.LayoutParams params) {
        super.addView(child, index, params);
        updateMoreVisibility();
    }

    @Override
    public void removeView(View view) {
        super.removeView(view);
        updateMoreVisibility();
    }

    private void updateMoreVisibility() {
        if (mMoreView == null) {
            return;
        }
        int icons = 0;
        for (int i = 0; i < getChildCount(); i++) {
            View child = getChildAt(i);
            if (child != mMoreView && child.getVisibility() != GONE) {
                icons++;
            }
        }
        mMoreView.setVisibility(icons > mMaxIcons ? VISIBLE : GONE);
    }
}
