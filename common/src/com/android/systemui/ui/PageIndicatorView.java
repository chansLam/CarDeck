package com.android.systemui.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.View;

/** Factory PagingItemDecoration marker row: long bar on the current page, short bars otherwise. */
public final class PageIndicatorView extends View {

    private static final int BOTTOM_EDGE_MARGIN_PX = 10;

    private final Paint mPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private int mPages;
    private int mCurrent;
    private int mActiveColor = HomeMetrics.MARKER_ACTIVE;
    private int mInactiveColor = HomeMetrics.MARKER_INACTIVE;

    public PageIndicatorView(Context context) {
        super(context);
        mPaint.setStyle(Paint.Style.STROKE);
        mPaint.setStrokeCap(Paint.Cap.ROUND);
        mPaint.setStrokeWidth(dp(HomeMetrics.MARKER_STROKE));
        setClickable(false);
        setFocusable(false);
        applyTheme(CarDeckTheme.current(context));
    }

    public void applyTheme(CarDeckTheme.Palette palette) {
        if (palette == null) {
            return;
        }
        mActiveColor = palette.markerActive;
        mInactiveColor = palette.markerInactive;
        invalidate();
    }

    public void setPages(int pages) {
        mPages = pages;
        setVisibility(pages > 1 ? VISIBLE : GONE);
        invalidate();
    }

    public void setCurrentPage(int page) {
        if (page != mCurrent) {
            mCurrent = page;
            invalidate();
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        if (mPages <= 1) {
            return;
        }
        int longLen = dp(HomeMetrics.MARKER_LONG);
        int shortLen = dp(HomeMetrics.MARKER_SHORT);
        int gap = dp(HomeMetrics.MARKER_GAP);
        int total = longLen + (mPages - 1) * (shortLen + gap);
        float x = (getWidth() - total) / 2f;
        float y = getHeight() - dp(BOTTOM_EDGE_MARGIN_PX);
        for (int i = 0; i < mPages; i++) {
            mPaint.setColor(i == mCurrent ? mActiveColor : mInactiveColor);
            int len = i == mCurrent ? longLen : shortLen;
            canvas.drawLine(x, y, x + len, y, mPaint);
            x += len + gap;
        }
    }

    private int dp(int value) {
        return value;
    }
}
