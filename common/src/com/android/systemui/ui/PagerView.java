package com.android.systemui.ui;

import android.content.Context;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewGroup;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;

/**
 * Horizontal page host. Same behaviour as the factory {@code CustomRecyclerView} with
 * {@code HorizontalPageLayoutManager(2, 5)}: one page per screen width, snapped fling.
 */
public final class PagerView extends HorizontalScrollView {

    public interface OnPageChangedListener {
        void onPageChanged(int page);
    }

    /**
     * Tells the desktop when a swipe is in flight so per-frame widget work (media ticker, clock,
     * status refresh) can stand down until the stroke settles. The first swipe after a long idle
     * is the one that used to stall on i.MX6, because it landed on top of a periodic card redraw.
     */
    public interface OnScrollActiveListener {
        void onScrollActiveChanged(boolean active);
    }

    private static final String TAG = "CarDeck.Pager";
    private final LinearLayout mStrip;
    private VelocityTracker mVelocity;
    private int mPageWidth;
    private OnPageChangedListener mListener;
    private int mLastPage = -1;
    private long mLastScrollFrameMs;
    private long mMaxScrollFrameMs;
    private int mJank200Count;
    private long mLastBackdropSyncMs;
    /** Minimum interval between Page 0 glass-backdrop invalidates while scrolling (~30fps cap). */
    private static final long BACKDROP_SYNC_INTERVAL_MS = 33L;
    /** Grace period after the last finger-up before widget tickers are allowed back in. */
    private static final long SCROLL_SETTLE_MS = 280L;

    private OnScrollActiveListener mActiveListener;
    private boolean mScrollActive;
    private final Runnable mScrollEnd = new Runnable() {
        @Override
        public void run() {
            setScrollActive(false);
        }
    };

    public PagerView(Context context) {
        super(context);
        mPageWidth = resolvePageWidth(context);
        setHorizontalScrollBarEnabled(false);
        setOverScrollMode(OVER_SCROLL_NEVER);
        setFillViewport(true);
        setClipChildren(true);
        setClipToPadding(true);
        mStrip = new LinearLayout(context);
        mStrip.setOrientation(LinearLayout.HORIZONTAL);
        mStrip.setClipChildren(true);
        addView(mStrip, new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT));
    }

    @Override
    public void setOverScrollMode(int mode) {
        // View invokes this before our constructor body. Suppress the default edge effects
        // there, avoiding bitmap decodes for glows the pager immediately disables. Once the
        // strip exists, explicit calls retain HorizontalScrollView's normal behavior.
        super.setOverScrollMode(mStrip == null ? OVER_SCROLL_NEVER : mode);
    }

    /**
     * Updates the width of every page when the desktop content area expands/contracts (e.g., when
     * the embedded 144 px left rail toggles between {@code 1776 px} and {@code 1920 px}).
     */
    public void setPageWidth(int width) {
        if (width <= 0 || width == mPageWidth) {
            return;
        }
        int currentPage = mPageWidth > 0 ? getCurrentPage() : 0;
        mPageWidth = width;
        int count = mStrip.getChildCount();
        for (int i = 0; i < count; i++) {
            View child = mStrip.getChildAt(i);
            ViewGroup.LayoutParams lp = child.getLayoutParams();
            if (lp == null) {
                child.setLayoutParams(new LinearLayout.LayoutParams(
                        mPageWidth, ViewGroup.LayoutParams.MATCH_PARENT));
            } else if (lp.width != mPageWidth) {
                lp.width = mPageWidth;
                child.setLayoutParams(lp);
            }
        }
        mStrip.requestLayout();
        requestLayout();
        int clamped = Math.max(0, Math.min(currentPage, Math.max(0, count - 1)));
        scrollTo(clamped * mPageWidth, 0);
    }

    public int getPageWidth() {
        return mPageWidth;
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int measuredW = MeasureSpec.getSize(widthMeasureSpec);
        if (measuredW > 0 && measuredW != mPageWidth) {
            applyPageWidthInMeasure(measuredW);
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec);
    }

    /**
     * Updates child page widths during {@link #onMeasure} without calling {@link #requestLayout()}
     * inside a measure pass (avoids redundant double layout passes on i.MX6).
     */
    private void applyPageWidthInMeasure(int width) {
        int currentPage = mPageWidth > 0 ? getCurrentPage() : 0;
        mPageWidth = width;
        int count = mStrip.getChildCount();
        for (int i = 0; i < count; i++) {
            View child = mStrip.getChildAt(i);
            ViewGroup.LayoutParams lp = child.getLayoutParams();
            if (lp == null) {
                child.setLayoutParams(new LinearLayout.LayoutParams(
                        mPageWidth, ViewGroup.LayoutParams.MATCH_PARENT));
            } else if (lp.width != mPageWidth) {
                lp.width = mPageWidth;
            }
        }
        int clamped = Math.max(0, Math.min(currentPage, Math.max(0, count - 1)));
        scrollTo(clamped * mPageWidth, 0);
    }

    /**
     * One page is exactly one screen wide. The panel is 1920 px in practice; the resources'
     * widthPixels is not trustworthy on this ROM (density override made it 1776), so ask the
     * display itself and fall back to the design width.
     */
    private static int resolvePageWidth(Context context) {
        try {
            android.view.WindowManager wm = (android.view.WindowManager)
                    context.getSystemService(Context.WINDOW_SERVICE);
            if (wm != null) {
                android.graphics.Point size = new android.graphics.Point();
                wm.getDefaultDisplay().getRealSize(size);
                if (size.x > 0) {
                    com.android.systemui.Diag.write(context, "PAGER width=" + size.x
                            + " (metrics=" + context.getResources().getDisplayMetrics().widthPixels
                            + ")");
                    return size.x;
                }
            }
        } catch (Throwable t) {
            com.android.systemui.Diag.write(context, "PAGER real size FAILED " + t);
        }
        return 1920;
    }

    public void addPage(View page) {
        LinearLayout.LayoutParams params =
                new LinearLayout.LayoutParams(mPageWidth, ViewGroup.LayoutParams.MATCH_PARENT);
        mStrip.addView(page, params);
    }

    public void replacePage(int index, View page) {
        if (page == null || index < 0 || index >= mStrip.getChildCount()) {
            return;
        }
        LinearLayout.LayoutParams params =
                new LinearLayout.LayoutParams(mPageWidth, ViewGroup.LayoutParams.MATCH_PARENT);
        mStrip.removeViewAt(index);
        mStrip.addView(page, index, params);
        mStrip.requestLayout();
    }

    /** Drops every page; used when the tile order is rebuilt from persistence. */
    public void clearPages() {
        mStrip.removeAllViews();
        scrollTo(0, 0);
        mLastPage = -1;
    }

    /** Removes all pages from {@code startIndex} onward, preserving earlier pages (e.g. Page 0 widgets). */
    public void removePagesFrom(int startIndex) {
        removePagesFrom(startIndex, true);
    }

    /**
     * Removes all pages from {@code startIndex} onward. With {@code clampScroll} false the current
     * scroll position is kept, so a caller that immediately re-adds pages and restores its target
     * page never jumps back to Page 0 in between (which would flash the widget page).
     */
    public void removePagesFrom(int startIndex, boolean clampScroll) {
        int count = mStrip.getChildCount();
        if (startIndex >= 0 && startIndex < count) {
            mStrip.removeViews(startIndex, count - startIndex);
        }
        if (!clampScroll) {
            return;
        }
        int maxPage = Math.max(0, mStrip.getChildCount() - 1);
        if (getCurrentPage() > maxPage) {
            scrollTo(maxPage * mPageWidth, 0);
            mLastPage = -1;
            dispatchPageChanged();
        }
    }

    public int getPageCount() {
        return mStrip.getChildCount();
    }

    public View getPageAt(int index) {
        if (index < 0 || index >= mStrip.getChildCount()) {
            return null;
        }
        return mStrip.getChildAt(index);
    }

    public int getCurrentPage() {
        return Math.round((float) getScrollX() / mPageWidth);
    }

    public void setOnPageChangedListener(OnPageChangedListener listener) {
        mListener = listener;
        dispatchPageChanged();
    }

    public void setOnScrollActiveListener(OnScrollActiveListener listener) {
        mActiveListener = listener;
    }

    public boolean isScrollActive() {
        return mScrollActive;
    }

    private void setScrollActive(boolean active) {
        if (mScrollActive == active) {
            return;
        }
        mScrollActive = active;
        if (mActiveListener != null) {
            mActiveListener.onScrollActiveChanged(active);
        }
    }

    /** Keeps the "swiping now" flag up for the whole stroke plus its snap-back animation. */
    private void holdScrollActive() {
        removeCallbacks(mScrollEnd);
        setScrollActive(true);
        postDelayed(mScrollEnd, SCROLL_SETTLE_MS);
    }

    /** The factory never flings freely: every gesture lands on a page boundary. */
    @Override
    public void fling(int velocityX) {
        // Intentionally ignored; onTouchEvent() snaps instead.
    }

    @Override
    public boolean onTouchEvent(MotionEvent ev) {
        if (mVelocity == null) {
            mVelocity = VelocityTracker.obtain();
        }
        mVelocity.addMovement(ev);
        // A child may consume DOWN before the pager intercepts MOVE. Extend the quiet
        // period through long drags as well as the final snap animation.
        if (ev.getActionMasked() == MotionEvent.ACTION_DOWN
                || (ev.getActionMasked() == MotionEvent.ACTION_MOVE && !mScrollActive)) {
            removeCallbacks(mScrollEnd);
            setScrollActive(true);
        }
        boolean handled = super.onTouchEvent(ev);
        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                mVelocity.computeCurrentVelocity(1000);
                int velocityX = (int) mVelocity.getXVelocity();
                int base = getScrollX() / mPageWidth;
                int page;
                if (Math.abs(velocityX) > 600) {
                    page = velocityX < 0 ? base + 1 : base;
                } else {
                    page = Math.round((float) getScrollX() / mPageWidth);
                }
                smoothScrollToPage(page);
                recycleVelocityTracker();
                holdScrollActive();
                break;
            default:
                break;
        }
        return handled;
    }

    private void recycleVelocityTracker() {
        if (mVelocity != null) {
            mVelocity.recycle();
            mVelocity = null;
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        removeCallbacks(mScrollEnd);
        setScrollActive(false);
        recycleVelocityTracker();
        super.onDetachedFromWindow();
    }

    public void smoothScrollToPage(int page) {
        int target = Math.max(0, Math.min(page, getPageCount() - 1));
        smoothScrollTo(target * mPageWidth, 0);
        dispatchPageChanged();
    }

    @Override
    protected void onScrollChanged(int l, int t, int oldl, int oldt) {
        super.onScrollChanged(l, t, oldl, oldt);
        dispatchPageChanged();
        if (l != oldl) {
            long now = android.os.SystemClock.uptimeMillis();
            final boolean firstDeltaAfterIdle = mLastScrollFrameMs == 0L;
            if (mLastScrollFrameMs > 0L) {
                long dt = now - mLastScrollFrameMs;
                if (dt < 1000L && dt > mMaxScrollFrameMs) {
                    mMaxScrollFrameMs = dt;
                }
                if (dt > 200L && dt < 1000L) {
                    mJank200Count++;
                    android.util.Log.w(TAG, "FPS.desktop.jank200=" + dt + "ms count=" + mJank200Count);
                }
            }
            mLastScrollFrameMs = now;
            // Throttle Page 0 glass-backdrop invalidation during swipes so i.MX6 GPU does not
            // re-rasterize every widget card on every touch pixel. The very first delta after an
            // idle stretch is skipped: it would otherwise repaint the whole widget page exactly
            // when the finger starts moving, which is the "first swipe feels stuck" report.
            boolean firstDelta = firstDeltaAfterIdle;
            if (mStrip.getChildCount() > 0 && l < mPageWidth && !firstDelta
                    && (now - mLastBackdropSyncMs >= BACKDROP_SYNC_INTERVAL_MS || l == 0)) {
                mLastBackdropSyncMs = now;
                View page0 = mStrip.getChildAt(0);
                if (page0 != null) {
                    page0.invalidate();
                }
            }
        }
    }

    /** Returns total count of inter-scroll desktop frames exceeding 200ms. */
    public int getJank200Count() {
        return mJank200Count;
    }

    /** Returns and resets the worst inter-scroll frame delta (ms) recorded during recent swipes. */
    public long consumeMaxScrollFrameMs() {
        long max = mMaxScrollFrameMs;
        mMaxScrollFrameMs = 0L;
        mLastScrollFrameMs = 0L;
        return max;
    }

    private void dispatchPageChanged() {
        int page = getCurrentPage();
        if (page != mLastPage) {
            mLastPage = page;
            if (mListener != null) {
                mListener.onPageChanged(page);
            }
        }
    }
}
