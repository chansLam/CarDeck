package com.android.systemui.softsettings;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import com.android.systemui.car.CarApp;
import com.android.systemui.car.DesktopApps;
import com.android.systemui.launcher.home.GridPage;
import com.android.systemui.launcher.home.StatusClusterView;
import com.android.systemui.launcher.home.WidgetsPage;
import com.android.systemui.perf.CarDeckBgPool;
import com.android.systemui.ui.BackdropBlur;
import com.android.systemui.ui.CarDeckSettings;
import com.android.systemui.ui.CarDeckTheme;
import com.android.systemui.ui.DesktopRailView;
import com.android.systemui.ui.HomeMetrics;
import com.android.systemui.ui.PageIndicatorView;
import com.android.systemui.ui.PagerView;
import com.android.systemui.ui.WallpaperView;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executor;

/**
 * Real-time 16:6 scaled live desktop preview.
 *
 * <p>Renders an authentic virtual {@code 1920 x 720} desktop stage (real {@link WallpaperView},
 * real left {@link DesktopRailView}, real Page 0 {@link WidgetsPage} with frosted-glass cards,
 * real Page 1..N {@link GridPage}s populated with actual installed app icons and labels, real
 * {@link StatusClusterView}, and real {@link PageIndicatorView}) scaled proportionally into the
 * preview bounds.
 *
 * <p>Touch policy: supports smooth horizontal page swiping across all desktop pages, while
 * strictly intercepting every touch so no tap, click, or long-press ever activates or launches
 * any child item inside the preview.
 */
final class DesktopPreviewView extends FrameLayout {

    interface PageListener {
        void onPageInfoChanged(int currentPage, int totalPages);
    }

    static final int STAGE_WIDTH = HomeMetrics.CANVAS_WIDTH;   // 1920
    static final int STAGE_HEIGHT = HomeMetrics.CANVAS_HEIGHT; // 720
    private static final float CORNER_RADIUS_PX = 24f;
    private static final int BLUR_W = 160;
    private static final int BLUR_H = 60;
    private static final int BLUR_RADIUS = 7;

    private static final Executor APP_LOADER = CarDeckBgPool.newSerialExecutor();
    private static final Executor BLUR_WORKER = CarDeckBgPool.newSerialExecutor();

    private final FrameLayout mStage;
    private final WallpaperView mWallpaper;
    private final PagerView mPager;
    private final PageIndicatorView mIndicator;
    private final StatusClusterView mCluster;
    private final DesktopRailView mRail;
    private final WidgetsPage mWidgets;

    private final List<CarApp> mApps = new ArrayList<CarApp>();
    private boolean mAppsLoaded;
    private boolean mInitialPageChosen;
    private int mLoadGeneration;

    private CarDeckTheme.Palette mPalette;
    private String mBgSource = CarDeckSettings.BG_DEFAULT;
    private String mBgPath = "";
    private int mRows = HomeMetrics.ROWS;
    private int mCols = HomeMetrics.COLUMNS;
    private int mIconSize = HomeMetrics.ICON_SIZE;
    private boolean mShowLabels = true;
    private boolean mRailVisible = true;
    private String mLastGridSignature = "";

    private Bitmap mPreviewBlurBitmap;
    private String mPreviewBlurKey = "";
    private String mBlurPendingKey = "";
    private int mPreviewBlurVersion;
    private int mBlurGen;

    private final Paint mRimPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mSheenPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF mBoundsRect = new RectF();
    private final RectF mRimRect = new RectF();
    private final RectF mSheenClipRect = new RectF();
    private final int[] mRimColors = new int[3];
    private static final float[] RIM_STOPS = {0f, 0.5f, 1f};
    private final Path mClipPath = new Path();
    private int mLastRimW;
    private int mLastRimH;
    private boolean mRimDirty = true;

    private float mScaleX = 1f;
    private final int mTouchSlop;
    private float mDownX;
    private float mDownY;
    private int mStartScrollX;
    private boolean mDragging;
    private VelocityTracker mVelocity;
    private PageListener mPageListener;

    DesktopPreviewView(Context context) {
        super(context);
        setWillNotDraw(false);
        setClipChildren(true);
        setClipToPadding(true);
        mTouchSlop = Math.max(8, ViewConfiguration.get(context).getScaledTouchSlop());
        mPalette = CarDeckTheme.current(context);
        mRailVisible = CarDeckSettings.getInt(context, CarDeckSettings.KEY_NAV_RAIL, 1) != 0;

        mRimPaint.setStyle(Paint.Style.STROKE);
        mRimPaint.setStrokeWidth(2.0f);

        mStage = new FrameLayout(context);
        mStage.setClipChildren(true);
        mStage.setClipToPadding(true);
        mStage.setPivotX(0f);
        mStage.setPivotY(0f);

        mWallpaper = new WallpaperView(context);
        mWallpaper.setPreviewMode(true);
        mStage.addView(mWallpaper, new LayoutParams(STAGE_WIDTH, STAGE_HEIGHT));

        mPager = new PagerView(context);
        mPager.setClipChildren(true);
        mPager.setClipToPadding(true);
        mStage.addView(mPager, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));

        mIndicator = new PageIndicatorView(context);
        mStage.addView(mIndicator, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));

        mCluster = new StatusClusterView(context);
        LayoutParams clusterLp = new LayoutParams(LayoutParams.WRAP_CONTENT, HomeMetrics.CLUSTER_HEIGHT);
        clusterLp.gravity = Gravity.TOP | Gravity.RIGHT;
        clusterLp.topMargin = HomeMetrics.CLUSTER_TOP;
        clusterLp.rightMargin = HomeMetrics.CLUSTER_RIGHT;
        mStage.addView(mCluster, clusterLp);

        mRail = new DesktopRailView(context);
        LayoutParams railLp = new LayoutParams(DesktopRailView.RAIL_WIDTH_PX, LayoutParams.MATCH_PARENT);
        railLp.gravity = Gravity.LEFT | Gravity.TOP;
        mStage.addView(mRail, railLp);

        mWidgets = new WidgetsPage(context, true);
        mPager.addPage(mWidgets);
        // Always mount Page 2 (app grid preview) immediately so the preview is strictly 2 pages
        // (Page 1 = widgets, Page 2 = app grid) from frame 1 and never stuck at "1/1".
        mPager.setOnPageChangedListener(new PagerView.OnPageChangedListener() {
            @Override
            public void onPageChanged(int page) {
                mIndicator.setCurrentPage(page);
                notifyPageListener();
            }
        });

        addView(mStage, new LayoutParams(STAGE_WIDTH, STAGE_HEIGHT));

        applyRailLayout();
        rebuildAppPages(false);
        applyPaletteToChildren();
        ensurePreviewBlur();
        loadAppsAsync();
    }

    void setPageListener(PageListener listener) {
        mPageListener = listener;
        notifyPageListener();
    }

    int getCurrentPage() {
        return mPager.getCurrentPage();
    }

    int getPageCount() {
        return mPager.getPageCount();
    }

    /** Jumps directly to a desktop page index (clamped). */
    void setCurrentPage(int page, boolean smooth) {
        int count = mPager.getPageCount();
        if (count <= 0) return;
        int clamped = Math.max(0, Math.min(page, count - 1));
        if (smooth) {
            mPager.smoothScrollToPage(clamped);
        } else {
            mPager.scrollTo(clamped * mPager.getPageWidth(), 0);
            mIndicator.setCurrentPage(clamped);
            notifyPageListener();
        }
        invalidate();
    }

    /** Triggers a background refresh of the real desktop app list (e.g. after app order/icon edits). */
    void reloadApps() {
        loadAppsAsync();
    }

    /** Backwards-compatible update signature (reads current left-rail visibility from settings). */
    void update(CarDeckTheme.Palette palette, String bgSource, String bgPath,
                int rows, int cols, int iconSize, boolean showLabels) {
        boolean railOn = CarDeckSettings.getInt(getContext(), CarDeckSettings.KEY_NAV_RAIL, 1) != 0;
        update(palette, bgSource, bgPath, rows, cols, iconSize, showLabels, railOn);
    }

    /** Updates all live preview properties immediately without mutating global HomeMetrics. */
    void update(CarDeckTheme.Palette palette, String bgSource, String bgPath,
                int rows, int cols, int iconSize, boolean showLabels, boolean railVisible) {
        CarDeckTheme.Palette nextPalette = palette != null ? palette : CarDeckTheme.current(getContext());
        String nextSource = CarDeckSettings.normalizeBgSource(bgSource);
        String nextPath = bgPath == null ? "" : bgPath.trim();
        int nextRows = CarDeckSettings.normalizeGridRows(rows);
        int nextCols = CarDeckSettings.normalizeGridCols(cols);
        int nextIconSize = CarDeckSettings.normalizeIconSize(iconSize);

        boolean paletteChanged = mPalette == null
                || mPalette.themeId != nextPalette.themeId
                || mPalette.night != nextPalette.night;
        boolean bgChanged = !nextSource.equals(mBgSource) || !nextPath.equals(mBgPath);
        boolean railChanged = railVisible != mRailVisible;

        mPalette = nextPalette;
        mBgSource = nextSource;
        mBgPath = nextPath;
        mRows = nextRows;
        mCols = nextCols;
        mIconSize = nextIconSize;
        mShowLabels = showLabels;
        mRailVisible = railVisible;

        if (paletteChanged || bgChanged) {
            mWallpaper.applyPreview(mPalette, mBgSource, mBgPath);
            mRimDirty = true;
            ensurePreviewBlur();
        }
        if (railChanged) {
            applyRailLayout();
        }

        String iconMapSig = CarDeckSettings.getString(getContext(), CarDeckSettings.KEY_ICON_MAP);
        String hiddenSig = CarDeckSettings.getString(getContext(), CarDeckSettings.KEY_DESKTOP_HIDDEN);
        String gridSig = mRows + "x" + mCols + ":" + mIconSize + ":" + (mShowLabels ? 1 : 0)
                + ":" + (iconMapSig == null ? "" : iconMapSig)
                + ":" + (hiddenSig == null ? "" : hiddenSig);
        if (!gridSig.equals(mLastGridSignature)) {
            mLastGridSignature = gridSig;
            rebuildAppPages(false);
        }
        if (paletteChanged || bgChanged || railChanged) {
            applyPaletteToChildren();
        }
        if (mRailVisible) {
            mRail.refresh();
        }
        invalidateStageChildren();
        invalidate();
    }

    /** Exposed for unit tests to inspect the mounted Page 2 GridPage (index 1). */
    GridPage getAppGridPageForTest() {
        View p = mPager.getPageAt(1);
        return p instanceof GridPage ? (GridPage) p : null;
    }

    /** Exposed for unit tests to inspect the mounted Page 1 WidgetsPage (index 0). */
    WidgetsPage getWidgetsPageForTest() {
        return mWidgets;
    }

    /** Exposed for unit tests to populate deterministic app entries synchronously. */
    void setAppsForTest(List<CarApp> apps) {
        mApps.clear();
        if (apps != null) {
            mApps.addAll(apps);
        }
        mAppsLoaded = true;
        rebuildAppPages(true);
    }

    /** Builds lightweight placeholder tiles so Page 2 renders the exact rows x cols grid before async load finishes. */
    private List<CarApp> buildPlaceholderApps(int capacity) {
        int count = Math.max(1, capacity);
        ArrayList<CarApp> placeholders = new ArrayList<CarApp>(count);
        for (int i = 0; i < count; i++) {
            placeholders.add(new CarApp(
                    "preview:" + i,
                    "应用 " + (i + 1),
                    "com.android.systemui.preview." + i,
                    null,
                    android.R.drawable.sym_def_app_icon,
                    null));
        }
        return placeholders;
    }

    private void loadAppsAsync() {
        final int gen = ++mLoadGeneration;
        final Context appCtx = getContext().getApplicationContext();
        APP_LOADER.execute(new Runnable() {
            @Override
            public void run() {
                final List<CarApp> loaded = DesktopApps.loadOrdered(appCtx);
                post(new Runnable() {
                    @Override
                    public void run() {
                        if (gen != mLoadGeneration) return;
                        mApps.clear();
                        if (loaded != null) {
                            mApps.addAll(loaded);
                        }
                        mAppsLoaded = true;
                        rebuildAppPages(!mInitialPageChosen);
                        mInitialPageChosen = true;
                    }
                });
            }
        });
    }

    private void applyRailLayout() {
        int contentLeft = mRailVisible ? DesktopRailView.RAIL_WIDTH_PX : 0;
        int contentWidth = Math.max(320, STAGE_WIDTH - contentLeft);
        mRail.setVisibility(mRailVisible ? VISIBLE : GONE);
        setLeftMargin(mPager, contentLeft);
        setLeftMargin(mIndicator, contentLeft);
        mPager.setPageWidth(contentWidth);
    }

    private static void setLeftMargin(View view, int leftMargin) {
        LayoutParams lp = (LayoutParams) view.getLayoutParams();
        if (lp == null) {
            lp = new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT);
        }
        if (lp.leftMargin != leftMargin) {
            lp.leftMargin = leftMargin;
            view.setLayoutParams(lp);
        }
    }

    private void rebuildAppPages(boolean preferAppsPage) {
        int prevPage = mPager.getCurrentPage();
        mPager.removePagesFrom(1);

        HomeMetrics.GridLayout grid = HomeMetrics.computeGrid(mCols, mRows);
        int perPage = Math.max(1, grid.pageCapacity());
        // Strictly 2 pages: Page 1 (index 0) = widget cards, Page 2 (index 1) = app icon grid
        // reflecting current rows x cols x iconSize x showLabels x customIcons.
        List<CarApp> pageApps;
        if (!mApps.isEmpty()) {
            int to = Math.min(mApps.size(), perPage);
            pageApps = new ArrayList<CarApp>(mApps.subList(0, to));
        } else {
            pageApps = buildPlaceholderApps(perPage);
        }
        GridPage gp = new GridPage(
                getContext(), 1,
                pageApps,
                null,
                grid, mIconSize, mShowLabels);
        gp.applyTheme(mPalette);
        mPager.addPage(gp);

        int totalPages = 2;
        mIndicator.setPages(totalPages);

        int targetPage;
        if (preferAppsPage) {
            targetPage = 1;
        } else {
            targetPage = Math.max(0, Math.min(prevPage, totalPages - 1));
        }
        final int jumpPage = targetPage;
        mPager.scrollTo(jumpPage * mPager.getPageWidth(), 0);
        mIndicator.setCurrentPage(jumpPage);
        // Ensure post-layout scroll position stays aligned after page strip re-measures
        mPager.post(new Runnable() {
            @Override
            public void run() {
                int clamped = Math.max(0, Math.min(jumpPage, Math.max(0, mPager.getPageCount() - 1)));
                mPager.scrollTo(clamped * mPager.getPageWidth(), 0);
                mIndicator.setCurrentPage(clamped);
                notifyPageListener();
                invalidate();
            }
        });
        notifyPageListener();
        requestLayout();
        invalidate();
    }

    private void applyPaletteToChildren() {
        if (mPalette == null) return;
        mIndicator.applyTheme(mPalette);
        mCluster.applyTheme(mPalette);
        mRail.applyTheme(mPalette);
        mWidgets.applyTheme(mPalette);
        int count = mPager.getPageCount();
        for (int i = 0; i < count; i++) {
            View page = mPager.getPageAt(i);
            if (page instanceof GridPage) {
                ((GridPage) page).applyTheme(mPalette);
            }
        }
    }

    private void invalidateStageChildren() {
        for (int i = 0; i < mWidgets.getChildCount(); i++) {
            mWidgets.getChildAt(i).invalidate();
        }
        mRail.getPlateView().invalidate();
    }

    private void ensurePreviewBlur() {
        if (mPalette == null) return;
        final String key = mPalette.themeId + "|" + (mPalette.night ? 'N' : 'D')
                + "|" + mBgSource + "|" + mBgPath;
        if (key.equals(mPreviewBlurKey)
                && mPreviewBlurBitmap != null && !mPreviewBlurBitmap.isRecycled()) {
            return;
        }
        if (key.equals(mBlurPendingKey)) {
            return;
        }
        mBlurPendingKey = key;
        final int gen = ++mBlurGen;
        final CarDeckTheme.Palette pal = mPalette;
        // WallpaperView owns (and recycles on the main thread) its current bitmap; reading it from
        // BLUR_WORKER raced a wallpaper swap / detach. Take a tiny centre-crop copy here instead
        // (160x60, a few hundred microseconds) and let the worker own that copy outright.
        final Bitmap bmp = snapshotForBlur(mWallpaper.getCurrentBitmap());
        BLUR_WORKER.execute(new Runnable() {
            @Override
            public void run() {
                Bitmap built = null;
                if (bmp != null && !bmp.isRecycled()) {
                    int veil = pal.night ? BackdropBlur.VEIL_NIGHT : BackdropBlur.VEIL_DAY;
                    built = BackdropBlur.createBlurredCopy(bmp, BLUR_W, BLUR_H, BLUR_RADIUS, veil);
                }
                if (bmp != null && !bmp.isRecycled()) {
                    bmp.recycle();
                }
                if (built == null) {
                    built = BackdropBlur.renderProceduralBlurred(pal, BLUR_W, BLUR_H, BLUR_RADIUS);
                }
                final Bitmap result = built;
                post(new Runnable() {
                    @Override
                    public void run() {
                        if (gen != mBlurGen) {
                            if (result != null && !result.isRecycled()) {
                                try {
                                    result.recycle();
                                } catch (Throwable ignored) {
                                }
                            }
                            return;
                        }
                        recyclePreviewBlur();
                        mPreviewBlurBitmap = result;
                        mPreviewBlurKey = key;
                        mBlurPendingKey = "";
                        mPreviewBlurVersion++;
                        invalidateStageChildren();
                        invalidate();
                    }
                });
            }
        });
    }

    /** Main thread: centre-crop {@code src} into a private BLUR_W x BLUR_H bitmap, or null. */
    private static Bitmap snapshotForBlur(Bitmap src) {
        if (src == null || src.isRecycled()) {
            return null;
        }
        try {
            int bw = src.getWidth();
            int bh = src.getHeight();
            if (bw <= 0 || bh <= 0) {
                return null;
            }
            Bitmap out = Bitmap.createBitmap(BLUR_W, BLUR_H, Bitmap.Config.ARGB_8888);
            android.graphics.Canvas c = new android.graphics.Canvas(out);
            float scale = Math.max((float) BLUR_W / bw, (float) BLUR_H / bh);
            android.graphics.Matrix m = new android.graphics.Matrix();
            m.setScale(scale, scale);
            m.postTranslate((BLUR_W - bw * scale) * 0.5f, (BLUR_H - bh * scale) * 0.5f);
            c.drawBitmap(src, m, new android.graphics.Paint(
                    android.graphics.Paint.ANTI_ALIAS_FLAG | android.graphics.Paint.FILTER_BITMAP_FLAG));
            return out;
        } catch (Throwable t) {
            return null;
        }
    }

    private void recyclePreviewBlur() {
        mPreviewBlurKey = "";
        mBlurPendingKey = "";
        if (mPreviewBlurBitmap != null) {
            try {
                if (!mPreviewBlurBitmap.isRecycled()) {
                    mPreviewBlurBitmap.recycle();
                }
            } catch (Throwable ignored) {
            }
            mPreviewBlurBitmap = null;
        }
    }

    private void notifyPageListener() {
        if (mPageListener != null) {
            mPageListener.onPageInfoChanged(mPager.getCurrentPage(), Math.max(1, mPager.getPageCount()));
        }
    }

    // ------------------------------------------------------------------ measure & layout

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int wMode = MeasureSpec.getMode(widthMeasureSpec);
        int wSize = MeasureSpec.getSize(widthMeasureSpec);
        int hMode = MeasureSpec.getMode(heightMeasureSpec);
        int hSize = MeasureSpec.getSize(heightMeasureSpec);

        int w = wSize > 0 ? wSize : 960;
        int h = Math.max(120, Math.round(w * 6f / 16f));
        if ((hMode == MeasureSpec.AT_MOST || hMode == MeasureSpec.EXACTLY) && hSize > 0 && h > hSize) {
            h = hSize;
            if (wMode != MeasureSpec.EXACTLY) {
                w = Math.max(240, Math.round(h * 16f / 6f));
                if (wSize > 0 && w > wSize) {
                    w = wSize;
                }
            }
        }
        setMeasuredDimension(w, h);

        // Always measure the virtual stage at the authentic 1920x720 desktop resolution.
        mStage.measure(
                MeasureSpec.makeMeasureSpec(STAGE_WIDTH, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(STAGE_HEIGHT, MeasureSpec.EXACTLY));
    }

    @Override
    protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
        int w = right - left;
        int h = bottom - top;
        mStage.layout(0, 0, STAGE_WIDTH, STAGE_HEIGHT);
        if (w > 0 && h > 0) {
            mScaleX = (float) w / (float) STAGE_WIDTH;
            float scaleY = (float) h / (float) STAGE_HEIGHT;
            mStage.setPivotX(0f);
            mStage.setPivotY(0f);
            mStage.setScaleX(mScaleX);
            mStage.setScaleY(scaleY);
        }
    }

    // ------------------------------------------------------------------ swipe-only, non-clickable touch

    /**
     * Always intercepts touch so NO tap, click, or long-press ever reaches any child view inside
     * the preview stage.
     */
    @Override
    public boolean onInterceptTouchEvent(MotionEvent ev) {
        return true;
    }

    @Override
    public boolean onTouchEvent(MotionEvent ev) {
        if (mVelocity == null) {
            mVelocity = VelocityTracker.obtain();
        }
        mVelocity.addMovement(ev);

        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                mDownX = ev.getX();
                mDownY = ev.getY();
                mStartScrollX = mPager.getScrollX();
                mDragging = false;
                return true;

            case MotionEvent.ACTION_MOVE: {
                float dx = ev.getX() - mDownX;
                float dy = ev.getY() - mDownY;
                if (!mDragging && Math.abs(dx) > mTouchSlop && Math.abs(dx) > Math.abs(dy)) {
                    mDragging = true;
                    if (getParent() != null) {
                        getParent().requestDisallowInterceptTouchEvent(true);
                    }
                }
                if (mDragging) {
                    float scale = mScaleX > 0.05f ? mScaleX : 0.5f;
                    int virtualDx = Math.round(dx / scale);
                    int pageW = Math.max(1, mPager.getPageWidth());
                    int maxScroll = Math.max(0, (mPager.getPageCount() - 1) * pageW);
                    int targetX = Math.max(0, Math.min(maxScroll, mStartScrollX - virtualDx));
                    mPager.scrollTo(targetX, 0);
                    invalidate();
                }
                return true;
            }

            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL: {
                if (mDragging) {
                    mVelocity.computeCurrentVelocity(1000);
                    float scale = mScaleX > 0.05f ? mScaleX : 0.5f;
                    float vx = mVelocity.getXVelocity() / scale;
                    int pageW = Math.max(1, mPager.getPageWidth());
                    int base = mPager.getScrollX() / pageW;
                    int target;
                    if (Math.abs(vx) > 550f) {
                        target = vx < 0 ? base + 1 : base;
                    } else {
                        target = Math.round((float) mPager.getScrollX() / pageW);
                    }
                    mPager.smoothScrollToPage(target);
                    if (getParent() != null) {
                        getParent().requestDisallowInterceptTouchEvent(false);
                    }
                    mDragging = false;
                    invalidate();
                } else if (ev.getActionMasked() == MotionEvent.ACTION_UP && mPager.getPageCount() > 1) {
                    // Tap flips between Page 1 (widgets) and Page 2 (app grid) without ever
                    // forwarding clicks to child tiles inside the preview stage.
                    int next = (mPager.getCurrentPage() + 1) % mPager.getPageCount();
                    setCurrentPage(next, true);
                }
                if (mVelocity != null) {
                    mVelocity.recycle();
                    mVelocity = null;
                }
                return true;
            }

            default:
                return true;
        }
    }

    // ------------------------------------------------------------------ rendering with preview blur

    @Override
    protected void dispatchDraw(Canvas canvas) {
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;

        mBoundsRect.set(0f, 0f, w, h);
        mClipPath.reset();
        mClipPath.addRoundRect(mBoundsRect, CORNER_RADIUS_PX, CORNER_RADIUS_PX, Path.Direction.CW);

        ensurePreviewBlur();
        int save = canvas.save();
        canvas.clipPath(mClipPath);
        if (mPreviewBlurBitmap != null && !mPreviewBlurBitmap.isRecycled()) {
            BackdropBlur.pushPreviewBackdrop(
                    mPreviewBlurBitmap, mPreviewBlurVersion, mStage, STAGE_WIDTH, STAGE_HEIGHT);
        }
        try {
            super.dispatchDraw(canvas);
        } finally {
            BackdropBlur.popPreviewBackdrop();
            canvas.restoreToCount(save);
        }

        // 2 px vertical gradient stroke (#2) + 8 px top highlight band (#3)
        if (mRimDirty || w != mLastRimW || h != mLastRimH) {
            mLastRimW = w;
            mLastRimH = h;
            mRimDirty = false;
            int accent = mPalette != null ? mPalette.accent : 0xFF4A86B9;
            int bright = mPalette != null ? mPalette.accentBright : 0xFF76A4CA;
            mRimColors[0] = android.graphics.Color.argb(0x99,
                    android.graphics.Color.red(bright), android.graphics.Color.green(bright), android.graphics.Color.blue(bright));
            mRimColors[1] = android.graphics.Color.argb(0x59,
                    android.graphics.Color.red(accent), android.graphics.Color.green(accent), android.graphics.Color.blue(accent));
            mRimColors[2] = android.graphics.Color.argb(0x2E,
                    android.graphics.Color.red(accent), android.graphics.Color.green(accent), android.graphics.Color.blue(accent));
            mRimPaint.setShader(new LinearGradient(
                    0f, 0f, 0f, h, mRimColors, RIM_STOPS, Shader.TileMode.CLAMP));
            mSheenPaint.setShader(new LinearGradient(
                    0f, 1f, 0f, 9f, 0x99FFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP));
        }
        mSheenClipRect.set(1f, 1f, w - 1f, Math.min(h - 1f, 9f));
        int sheenSave = canvas.save();
        canvas.clipRect(mSheenClipRect);
        canvas.drawRoundRect(mBoundsRect, CORNER_RADIUS_PX, CORNER_RADIUS_PX, mSheenPaint);
        canvas.restoreToCount(sheenSave);

        mRimRect.set(1.0f, 1.0f, w - 1.0f, h - 1.0f);
        canvas.drawRoundRect(mRimRect, CORNER_RADIUS_PX - 1.0f, CORNER_RADIUS_PX - 1.0f, mRimPaint);
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        mLoadGeneration++;
        mBlurGen++;
        if (mVelocity != null) {
            mVelocity.recycle();
            mVelocity = null;
        }
        mWallpaper.release();
        recyclePreviewBlur();
    }
}
