package com.android.systemui.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.View;

/**
 * Centred pager marker row above the gesture hint bar.
 */
public final class PageIndicatorView extends View {

    private static final int DOT_RADIUS_PX = 5;
    private static final int PILL_WIDTH_PX = 28;
    private static final int DOT_GAP_PX = 16;
    private static final int BOTTOM_EDGE_MARGIN_PX = 44;
    /** Chrome, not content: always near-white like the gesture hint, whatever the theme accent is. */
    private static final int ACTIVE_FALLBACK = 0xFFF4F7FC;
    private static final int INACTIVE_COLOR = 0x59FFFFFF;

    private final Paint mPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF mPill = new RectF();
    private int mPages;
    private int mCurrent;
    /** Mirrors {@code cardeck_page_indicator}: false hides the row even when pages > 1. */
    private boolean mUserEnabled = true;
    private int mActiveColor = ACTIVE_FALLBACK;
    private int mInactiveColor = INACTIVE_COLOR;
    private final int[] mScreenLoc = new int[2];

    public PageIndicatorView(Context context) {
        super(context);
        mPaint.setStyle(Paint.Style.FILL);
        setClickable(false);
        setFocusable(false);
        applyTheme(CarDeckTheme.current(context));
    }

    public void applyTheme(CarDeckTheme.Palette palette) {
        // The factory palette's markerInactive (0x4D0E141E) is invisible on the dark glass, so the
        // dots ignore the accent and track the same near-white ink as the gesture hint.
        mActiveColor = palette != null ? palette.textPrimary : ACTIVE_FALLBACK;
        mInactiveColor = INACTIVE_COLOR;
        invalidate();
    }

    public void setPages(int pages) {
        mPages = pages;
        updateVisibility();
        invalidate();
    }

    /**
     * Desktop-tab switch: keeps the marker row off the glass without dropping the page state, so
     * turning it back on re-shows it immediately at the current page.
     */
    public void setUserEnabled(boolean enabled) {
        if (mUserEnabled == enabled) {
            return;
        }
        mUserEnabled = enabled;
        updateVisibility();
    }

    public boolean isUserEnabled() {
        return mUserEnabled;
    }

    private void updateVisibility() {
        setVisibility(mUserEnabled && mPages > 1 ? VISIBLE : GONE);
    }

    public void setCurrentPage(int page) {
        if (page != mCurrent) {
            mCurrent = page;
            invalidate();
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        if (!mUserEnabled || mPages <= 1) {
            return;
        }
        // 按“实际墨迹宽度”居中：胶囊 28、圆点直径 10，空格统一 16。若按统一格子居中，
        // 当前页在左边时整排的可见部分会偏左（现场反馈“有点靠左”正是这个原因）。
        int total = mPages * PILL_WIDTH_PX + (mPages - 1) * DOT_GAP_PX;
        for (int i = 0; i < mPages; i++) {
            if (i != mCurrent) {
                total -= PILL_WIDTH_PX - DOT_RADIUS_PX * 2;
            }
        }
        // Centre on the display, not on this view: the pager content starts after the left rail
        // inset, so a view-local centre lands ~72 px right of the screen centre.
        getLocationOnScreen(mScreenLoc);
        int screenWidth = getResources().getDisplayMetrics().widthPixels;
        float x = (screenWidth - total) / 2f - mScreenLoc[0];
        float cy = getHeight() - BOTTOM_EDGE_MARGIN_PX;
        for (int i = 0; i < mPages; i++) {
            if (i == mCurrent) {
                mPaint.setColor(mActiveColor);
                mPill.set(x, cy - DOT_RADIUS_PX, x + PILL_WIDTH_PX, cy + DOT_RADIUS_PX);
                canvas.drawRoundRect(mPill, DOT_RADIUS_PX, DOT_RADIUS_PX, mPaint);
                x += PILL_WIDTH_PX + DOT_GAP_PX;
            } else {
                int dot = DOT_RADIUS_PX * 2;
                mPaint.setColor(mInactiveColor);
                canvas.drawCircle(x + DOT_RADIUS_PX, cy, DOT_RADIUS_PX, mPaint);
                x += dot + DOT_GAP_PX;
            }
        }
    }
}
