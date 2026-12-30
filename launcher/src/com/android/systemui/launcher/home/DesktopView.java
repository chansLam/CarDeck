package com.android.systemui.launcher.home;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.database.ContentObserver;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.FrameLayout;

import com.android.systemui.BuildConfig;
import com.android.systemui.CarDeckActions;
import com.android.systemui.Diag;
import com.android.systemui.car.CarApp;
import com.android.systemui.car.CarAppLauncher;
import com.android.systemui.car.AppCatalog;
import com.android.systemui.car.DesktopApps;
import com.android.systemui.perf.CarDeckBgPool;
import com.android.systemui.perf.IdleFrameQueue;
import com.android.systemui.perf.WarmCache;
import com.android.systemui.ui.CarDeckSettings;
import com.android.systemui.ui.CarDeckTheme;
import com.android.systemui.ui.DesktopRailView;
import com.android.systemui.ui.GlassSurface;
import com.android.systemui.ui.HomeMetrics;
import com.android.systemui.ui.PageIndicatorView;
import com.android.systemui.ui.PagerView;
import com.android.systemui.ui.WallpaperView;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executor;

/** Root of the desktop: wallpaper, page 1 widgets, paged app grid, factory top-right cluster. */
public final class DesktopView extends FrameLayout implements GridPage.PageHost {

    public interface StartupTiming {
        void phase(String name, long elapsedMs);
    }

    private static final String TAG = "CarDeck.Desktop";
    /** Ordered tile ids, comma separated, so a drag survives a reboot and can be reset by adb. */
    private static final String KEY_ORDER = "cardeck_desktop_order";
    /** Ids the user removed from the desktop; kept apart from the order so they stay gone. */
    private static final String KEY_HIDDEN = "cardeck_desktop_hidden";
    /** Controls whether the desktop-embedded 144 px left rail is shown (1 = show, 0 = hide). */
    static final String KEY_NAV_RAIL = "cardeck_nav_rail";
    /** Full physical screen width baseline (1920x720@240dpi). */
    static final int DISPLAY_WIDTH_PX = 1920;
    /** Vertical band at the top of the screen that starts a pull-down of the shade, in dp. */
    private static final int PULL_ZONE_DP = 170;
    /** Minimum interval before onResume() triggers another background PackageManager rescan. */
    private static final long RESUME_REFRESH_MIN_INTERVAL_MS = 2000L;
    /** Delay initial app-grid scan slightly so Frame 1 renders with zero PackageManager IPC. */
    private static final long INITIAL_APPS_DELAY_MS = 800L;

    /** Serialized PackageManager app-list loader running on the shared {@code cardeck-bg} pool. */
    private static final Executor APP_LOADER = CarDeckBgPool.newSerialExecutor();

    private final IdleFrameQueue mIdleQueue = new IdleFrameQueue();
    private ContentObserver mCarPlayPlayingObserver;

    private static final class LoadedApps {
        final List<CarApp> order;
        final List<String> hidden;

        LoadedApps(List<CarApp> order, List<String> hidden) {
            this.order = order;
            this.hidden = hidden;
        }
    }

    private final WallpaperView mWallpaper;
    private final StartupTiming mStartupTiming;
    /** Cold start builds the shell first and mounts cluster, rail, and widgets across later frames. */
    private final boolean mDeferChrome;
    private boolean mChromeFinished;
    private boolean mResumeChromePending;
    private final PagerView mPager;
    private final PageIndicatorView mIndicator;
    private StatusClusterView mCluster;
    private DesktopRailView mRail;
    private final ArrayList<CarApp> mOrder = new ArrayList<>();
    private final ArrayList<String> mHidden = new ArrayList<>();

    private WidgetsPage mWidgets;
    private AppMenuView mMenu;
    private com.android.systemui.ui.CarDeckTheme.Watcher mThemeWatcher;
    private boolean mFirstFramePainted;
    private boolean mDestroyed;
    private Runnable mPendingCatalogBind;
    private final long mShellStartMs = SystemClock.uptimeMillis();
    private boolean mResumed;
    private ContentObserver mRailObserver;
    private ContentObserver mIndicatorObserver;
    private ContentObserver mDesktopSettingsObserver;
    private BroadcastReceiver mRailReceiver;
    private BroadcastReceiver mPackageReceiver;
    /** Set when the tile list must be rebuilt as soon as HOME comes back (installer/removal). */
    private boolean mForceRefreshOnResume;
    private Boolean mLastRailEnabled;
    private Boolean mLastOemReserve;
    private String mLastAppearanceKey = "";
    private String mLastThemeKey = "";
    private int mLoadGeneration;
    private boolean mAppsLoaded;
    private boolean mInitialLoadScheduled;
    private boolean mLoadInFlight;
    /** 安装包变化后必须重建图标/标签；普通回桌面刷新在列表未变时跳过重建。 */
    private boolean mForceRebuildOnNextLoad;
    private long mLastLoadCompleteMs;
    /** App-grid page data kept off the first frame until the user reaches that page. */
    private final List<List<CarApp>> mPendingGridPages = new ArrayList<>();
    private int mPendingGridGeneration;
    private final Runnable mInitialAppsLoad = new Runnable() {
        @Override
        public void run() {
            mInitialLoadScheduled = false;
            if (!mAppsLoaded && !mLoadInFlight) {
                loadAppsAsync(false);
            }
        }
    };
    private final Runnable mDesktopSettingsCoalesce = new Runnable() {
        @Override
        public void run() {
            applyTheme();
            applyGridSettingsIfChanged(true);
        }
    };
    /** Debounce for package broadcasts: one installer pass fires several of them. */
    private static final long PACKAGE_REFRESH_DELAY_MS = 220L;
    private Runnable mPackageRefresh;
    private int mPackageRefreshAttempts;

    private final int mPullZone;
    private final int mPullSlop;
    private boolean mPullCandidate;
    private boolean mPanelPulled;
    private float mPullX;
    private float mPullY;

    public DesktopView(Context context) {
        this(context, null);
    }

    public DesktopView(Context context, StartupTiming startupTiming) {
        this(context, startupTiming, null);
    }

    public DesktopView(Context context, StartupTiming startupTiming, WallpaperView startupWallpaper) {
        super(context);
        mStartupTiming = startupTiming;
        mDeferChrome = startupTiming != null;
        long phaseStartMs = SystemClock.uptimeMillis();
        HomeMetrics.apply(context);
        mLastAppearanceKey = appearanceFingerprint(context);
        setClipChildren(true);
        float density = 1f; // 设计基准=物理像素, 不再乘 density
        mPullZone = (int) (PULL_ZONE_DP * density);        mPullSlop = Math.max(24, ViewConfiguration.get(context).getScaledTouchSlop() * 2);
        startupPhase("theme_resources", phaseStartMs);

        phaseStartMs = SystemClock.uptimeMillis();
        mWallpaper = startupWallpaper != null ? startupWallpaper : new WallpaperView(context);
        if (mWallpaper.getParent() instanceof android.view.ViewGroup) {
            ((android.view.ViewGroup) mWallpaper.getParent()).removeView(mWallpaper);
        }
        addView(mWallpaper, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
        startupPhase("wallpaper_view", phaseStartMs);

        // Clip PagerView strictly to its own bounds [contentLeft..width] so Page 0's navigation
        // card can never bleed behind the translucent left rail when scrolled to Page 1+.
        setClipChildren(true);
        long pagerStartMs = SystemClock.uptimeMillis();
        mPager = new PagerView(context);
        mPager.setClipChildren(true);
        mPager.setClipToPadding(true);
        addView(mPager, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
        startupPhase("pager_view", pagerStartMs);

        mIndicator = new PageIndicatorView(context);
        addView(mIndicator, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
        startupPhase("view_tree_inflate", phaseStartMs);

        if (mDeferChrome) {
            return;
        }
        mountStatusCluster();
        mountRail();
        mountWidgets();
        finishChrome();
    }

    /** Build the header and rail together, then mount cards with their final geometry.
     * Returning true lets HomeActivity yield before the more expensive card hierarchy. */
    public boolean mountNextStartupSlice() {
        if (!mDeferChrome || mChromeFinished) return false;
        if (mCluster == null) {
            long startMs = SystemClock.uptimeMillis();
            mountStatusCluster();
            startupPhase("status_cluster", startMs);
            startMs = SystemClock.uptimeMillis();
            mountRail();
            startupPhase("rail_build", startMs);
            return true;
        }
        mountWidgets();
        finishChrome();
        return false;
    }

    private void mountStatusCluster() {
        mCluster = new StatusClusterView(getContext());
        LayoutParams clusterParams = new LayoutParams(
                LayoutParams.WRAP_CONTENT,
                HomeMetrics.CLUSTER_HEIGHT);
        clusterParams.gravity = Gravity.TOP | Gravity.RIGHT;
        clusterParams.topMargin = HomeMetrics.CLUSTER_TOP;
        clusterParams.rightMargin = HomeMetrics.CLUSTER_RIGHT;
        addView(mCluster, clusterParams);
    }

    private void mountRail() {
        // The rail shell is cheap; defer its PackageManager/icon binding until after attach.
        mRail = new DesktopRailView(getContext(), false, false);
        LayoutParams railParams = new LayoutParams(
                DesktopRailView.RAIL_WIDTH_PX,
                LayoutParams.MATCH_PARENT);
        railParams.gravity = Gravity.LEFT | Gravity.TOP;
        addView(mRail, railParams);
    }

    private void mountWidgets() {
        long phaseStartMs = SystemClock.uptimeMillis();
        bindInitialPage();
        startupPhase("page_build", phaseStartMs);
    }

    private void finishChrome() {
        long phaseStartMs = SystemClock.uptimeMillis();
        applyRailVisibility(true);
        startupPhase("settings_read", phaseStartMs);
        phaseStartMs = SystemClock.uptimeMillis();
        applyTheme();
        startupPhase("theme_apply", phaseStartMs);
        mChromeFinished = true;
    }

    private void startupPhase(String name, long startMs) {
        if (mStartupTiming != null) {
            mStartupTiming.phase(name, SystemClock.uptimeMillis() - startMs);
        }
    }

    private void startupDuration(String name, long elapsedMs) {
        if (mStartupTiming != null) {
            mStartupTiming.phase(name, Math.max(0L, elapsedMs));
        }
    }

    public long getWallpaperRebuildMsForStartup() {
        return mWallpaper.getLastWallpaperRebuildMsForTest();
    }

    /** Pure layout policy: desktop content starts at 144 when rail is on, 0 when off. */
    static int resolveContentLeftPx(boolean navRailEnabled) {
        return navRailEnabled ? DesktopRailView.RAIL_WIDTH_PX : 0;
    }

    /** Pure layout policy: desktop content width is totalW - 144 when rail is on, totalW when off. */
    static int resolveContentWidthPx(int totalWidthPx, boolean navRailEnabled) {
        int base = totalWidthPx > 0 ? totalWidthPx : DISPLAY_WIDTH_PX;
        return Math.max(320, base - resolveContentLeftPx(navRailEnabled));
    }

    private boolean isNavRailEnabled() {
        return CarDeckSettings.getInt(getContext(), KEY_NAV_RAIL, 1) != 0;
    }

    /**
     * Reconciles embedded rail visibility and desktop content bounds against {@code cardeck_nav_rail}:
     * <ul>
     *   <li>{@code cardeck_nav_rail != 0}: rail {@code VISIBLE} at {@code 0..144}, pager + indicator
     *       occupy {@code 144..1920} ({@code 1776 px});</li>
     *   <li>{@code cardeck_nav_rail == 0}: rail {@code GONE}, pager + indicator expand to
     *       {@code 0..1920} ({@code 1920 px}) and every page re-layouts immediately.</li>
     * </ul>
     */
    public void applyRailVisibility() {
        applyRailVisibility(false);
    }

    private void applyRailVisibility(boolean forceLog) {
        if (mRail == null || mPager == null || mIndicator == null) {
            return;
        }
        boolean launcherOnlyReserve = !com.android.systemui.BuildConfig.HAS_SYSTEMUI
                && LauncherOnlyChrome.reserveOemNav(getContext());
        boolean railOn = !launcherOnlyReserve && isNavRailEnabled();
        boolean changed = mLastRailEnabled == null || mLastRailEnabled.booleanValue() != railOn
                || mLastOemReserve == null || mLastOemReserve.booleanValue() != launcherOnlyReserve;
        mLastRailEnabled = railOn;
        mLastOemReserve = launcherOnlyReserve;

        int contentLeft = launcherOnlyReserve
                ? LauncherOnlyChrome.OEM_NAV_PX
                : resolveContentLeftPx(railOn);
        int totalW = getWidth() > 0 ? getWidth() : resolveTotalDisplayWidth();
        int contentWidth = Math.max(320, (totalW > 0 ? totalW : DISPLAY_WIDTH_PX) - contentLeft);

        mRail.setVisibility(railOn ? VISIBLE : GONE);
        updateLeftMargin(mPager, contentLeft);
        updateLeftMargin(mIndicator, contentLeft);
        mPager.setPageWidth(contentWidth);
        if (railOn) {
            mRail.refresh();
        }
        if (changed) {
            requestLayout();
            invalidate();
        }
        if (changed || forceLog) {
            android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
            Diag.data(getContext(), "LAUNCHER_RAIL",
                    "visible=" + railOn
                            + " railW=" + contentLeft
                            + " contentLeft=" + contentLeft
                            + " contentW=" + contentWidth
                            + " display metrics=" + dm.widthPixels + "x" + dm.heightPixels);
        }
    }

    private int resolveTotalDisplayWidth() {
        try {
            android.view.WindowManager wm = (android.view.WindowManager)
                    getContext().getSystemService(Context.WINDOW_SERVICE);
            if (wm != null && wm.getDefaultDisplay() != null) {
                android.graphics.Point size = new android.graphics.Point();
                wm.getDefaultDisplay().getRealSize(size);
                if (size.x > 0) {
                    return size.x;
                }
            }
        } catch (Throwable ignored) {
            // fall through to display metrics / baseline
        }
        int dmW = getResources().getDisplayMetrics().widthPixels;
        return dmW > 0 ? dmW : DISPLAY_WIDTH_PX;
    }

    private static void updateLeftMargin(View view, int leftMargin) {
        LayoutParams lp = (LayoutParams) view.getLayoutParams();
        if (lp == null) {
            lp = new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT);
        }
        if (lp.leftMargin != leftMargin) {
            lp.leftMargin = leftMargin;
            view.setLayoutParams(lp);
        }
    }

    /** Package-private test accessors. */
    DesktopRailView getRailViewForTest() {
        return mRail;
    }

    PagerView getPagerViewForTest() {
        return mPager;
    }

    PageIndicatorView getIndicatorViewForTest() {
        return mIndicator;
    }

    WidgetsPage getWidgetsPageForTest() {
        return mWidgets;
    }

    /** Re-applies the active {@link com.android.systemui.ui.CarDeckTheme.Palette} across the desktop. */
    public void applyTheme() {
        applyTheme(true);
    }

    /** Applies theme across desktop; skips redundant work on resume when theme & bg are unchanged. */
    public void applyTheme(boolean force) {
        Context ctx = getContext();
        com.android.systemui.ui.CarDeckTheme.Palette p =
                com.android.systemui.ui.CarDeckTheme.current(ctx);
        String themeKey = p.themeId + "|" + (p.night ? 'N' : 'D')
                + "|" + CarDeckSettings.getBgSource(ctx, p.themeId)
                + "|" + CarDeckSettings.getEffectiveBgPath(ctx, p.themeId);
        if (!force && themeKey.equals(mLastThemeKey)) {
            return;
        }
        String previousThemeKey = mLastThemeKey;
        mLastThemeKey = themeKey;
        if (previousThemeKey.length() > 0 && !previousThemeKey.equals(themeKey)) {
            final boolean themeChanged = !previousThemeKey.startsWith(p.themeId + "|"
                    + (p.night ? 'N' : 'D'));
            final Context appCtx = ctx.getApplicationContext() != null
                    ? ctx.getApplicationContext() : ctx;
            CarDeckBgPool.execute(new Runnable() {
                @Override
                public void run() {
                    if (themeChanged) {
                        AppCatalog.invalidateDiskCache(appCtx, "theme-change");
                        WarmCache.invalidateMetrics(appCtx, "theme-change");
                    }
                    WarmCache.invalidateWallpaper(appCtx, "theme-change");
                }
            });
        }
        mWallpaper.applyTheme(p);
        mIndicator.applyTheme(p);
        if (mCluster != null) {
            mCluster.applyTheme(p);
        }
        if (mRail != null) {
            mRail.applyTheme(p);
        }
        if (mWidgets != null && (mChromeFinished || !mWidgets.isUsingPalette(p))) {
            mWidgets.applyTheme(p);
            for (int i = 0; i < mWidgets.getChildCount(); i++) {
                mWidgets.getChildAt(i).invalidate();
            }
        }
        if (mRail != null) {
            mRail.getPlateView().invalidate();
        }
        int count = mPager.getPageCount();
        for (int i = 0; i < count; i++) {
            View page = mPager.getPageAt(i);
            if (page instanceof GridPage) {
                ((GridPage) page).applyTheme(p);
            }
        }
    }

    /**
     * Mounts Page 1 (widgets) immediately so the first frame paints wallpaper + widgets without
     * blocking on PackageManager app/icon scanning, then loads the app grid pages asynchronously.
     */
    private void bindInitialPage() {
        mWidgets = new WidgetsPage(getContext(), mStartupTiming);
        mPager.addPage(mWidgets);
        mIndicator.setPages(1);
        mPager.setOnPageChangedListener(new PagerView.OnPageChangedListener() {
            @Override
            public void onPageChanged(int page) {
                mIndicator.setCurrentPage(page);
                mWidgets.setPageActive(page == 0);
                mountGridPageIfNeeded(page);
                updateVisibleGlassCardCount(page);
                if (page >= 1) {
                    loadCompleteCatalog();
                }
            }
        });
        if (!mLoadInFlight && !mAppsLoaded) {
            mInitialLoadScheduled = true;
            postDelayed(mInitialAppsLoad, INITIAL_APPS_DELAY_MS);
        }
        mPager.setOnScrollActiveListener(new PagerView.OnScrollActiveListener() {
            @Override
            public void onScrollActiveChanged(boolean active) {
                if (mWidgets != null) {
                    mWidgets.setQuietWhileSwiping(active);
                }
            }
        });
    }

    /** Rebuilds the app grid pages (page 1+) from {@link #mOrder}, preserving Page 0 widgets. */
    private void rebuildAppPages() {
        mPendingGridPages.clear();
        mPendingGridGeneration++;

        int currentPage = mPager.getCurrentPage();
        if (mWidgets == null) {
            mPager.clearPages();
            mWidgets = new WidgetsPage(getContext());
            mPager.addPage(mWidgets);
        } else {
            // 保持当前滚动位置，避免重建期间先跳回第 0 页再滑回应用列表造成闪烁。
            mPager.removePagesFrom(1, false);
        }

        int perPage = HomeMetrics.pageCapacity();
        int pages = mOrder.isEmpty() ? 0 : (mOrder.size() + perPage - 1) / perPage;
        for (int page = 0; page < pages; page++) {
            int from = page * perPage;
            int to = Math.min(mOrder.size(), from + perPage);
            List<CarApp> slice = new ArrayList<>(mOrder.subList(from, to));
            if (page == 0) {
                // Mount the first app page after the catalog is ready. Other pages stay as placeholders.
                mPager.addPage(new GridPage(getContext(), 1, slice, this));
            } else {
                mPendingGridPages.add(slice);
                mPager.addPage(new View(getContext()));
            }
        }
        mIndicator.setPages(pages + 1);
        int targetPage = Math.max(0, Math.min(currentPage, pages));
        int targetX = targetPage * mPager.getPageWidth();
        if (mPager.getScrollX() != targetX) {
            mPager.scrollTo(targetX, 0);
        }
        mountGridPageIfNeeded(targetPage);
    }

    private void mountGridPageIfNeeded(int pagerIndex) {
        if (pagerIndex < 2) {
            return;
        }
        int pendingIndex = pagerIndex - 2;
        if (pendingIndex < 0 || pendingIndex >= mPendingGridPages.size()) {
            return;
        }
        if (mPager.getPageAt(pagerIndex) instanceof GridPage) {
            return;
        }
        List<CarApp> slice = mPendingGridPages.get(pendingIndex);
        mPager.replacePage(pagerIndex,
                new GridPage(getContext(), pagerIndex, new ArrayList<>(slice), this));
    }

    private boolean mCompleteCatalogDone;
    private boolean mCompleteCatalogInFlight;

    /** Second pass: every installed package, only after the user opens the app grid. */
    private void loadCompleteCatalog() {
        if (mCompleteCatalogDone || mCompleteCatalogInFlight) {
            return;
        }
        mCompleteCatalogInFlight = true;
        loadAppsAsync(true, true);
    }

    private void loadAppsAsync(final boolean isRefresh) {
        loadAppsAsync(isRefresh, false);
    }

    private void loadAppsAsync(final boolean isRefresh, final boolean completeScan) {
        if (mDestroyed) return;
        mPendingCatalogBind = null;
        final int generation = ++mLoadGeneration;
        mLoadInFlight = true;
        final Context appContext = getContext().getApplicationContext();
        APP_LOADER.execute(new Runnable() {
            @Override
            public void run() {
                long catalogStartMs = SystemClock.uptimeMillis();
                final LoadedApps loaded = loadOrderSnapshot(appContext, completeScan);
                final boolean servedComplete = completeScan || AppCatalog.catalogServedFromCache();
                final long catalogMs = SystemClock.uptimeMillis() - catalogStartMs;
                new Handler(Looper.getMainLooper()).post(new Runnable() {
                    @Override
                    public void run() {
                        if (mDestroyed || generation != mLoadGeneration) {
                            if (completeScan) {
                                mCompleteCatalogInFlight = false;
                            }
                            return;
                        }
                        if (mDeferChrome && !mFirstFramePainted) {
                            mPendingCatalogBind = this;
                            return;
                        }
                        mLoadInFlight = false;
                        if (completeScan) {
                            mCompleteCatalogInFlight = false;
                        }
                        if (servedComplete) {
                            mCompleteCatalogDone = true;
                        }
                        mLastLoadCompleteMs = SystemClock.uptimeMillis();
                        boolean firstLoad = !mAppsLoaded;
                        boolean forceRebuild = mForceRebuildOnNextLoad;
                        mForceRebuildOnNextLoad = false;
                        mAppsLoaded = true;
                        if (!firstLoad && !forceRebuild
                                && sameTiles(loaded.order, mOrder)
                                && loaded.hidden.equals(mHidden)) {
                            // 回桌面刷新时列表未变化：不重建页面，避免停留在应用列表时闪回第一页。
                            WarmCache.completeAfterCatalog(appContext);
                            Log.i(TAG, "desktop refresh unchanged (" + mOrder.size() + " tiles)");
                            return;
                        }
                        int page = mPager.getCurrentPage();
                        mHidden.clear();
                        mHidden.addAll(loaded.hidden);
                        mOrder.clear();
                        mOrder.addAll(loaded.order);
                        startupDuration("icon_loading", catalogMs);
                        long pageStartMs = SystemClock.uptimeMillis();
                        rebuildAppPages();
                        startupPhase("page_build_deferred", pageStartMs);
                        if (firstLoad) startupPhase("shell_to_grid", mShellStartMs);
                        if (page > 0) {
                            mPager.smoothScrollToPage(Math.min(page, mPager.getPageCount() - 1));
                        }
                        WarmCache.completeAfterCatalog(appContext);
                        Log.i(TAG, (isRefresh ? "desktop refreshed (" : "desktop apps loaded (")
                                + mOrder.size() + " tiles)");
                    }
                });
            }
        });
    }

    // ------------------------------------------------------------------ pull-down shade gesture

    /**
     * The factory shade drops from the top edge, but on HOME our status bar window is detached
     * (the desktop draws its own top row), so nothing would ever see that stroke. The desktop
     * claims any downward drag that starts in the top band and hands it to {@link PanelGate}.
     * Taps still reach the widgets and the icon cluster: the claim happens on MOVE, never on DOWN.
     */
    @Override
    public boolean onInterceptTouchEvent(MotionEvent ev) {
        if (!BuildConfig.HAS_SYSTEMUI) {
            return super.onInterceptTouchEvent(ev);
        }
        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                mPullCandidate = ev.getY() <= mPullZone;
                mPanelPulled = false;
                mPullX = ev.getX();
                mPullY = ev.getY();
                break;
            case MotionEvent.ACTION_MOVE:
                if (mPullCandidate && !mPanelPulled) {
                    float dx = ev.getX() - mPullX;
                    float dy = ev.getY() - mPullY;
                    if (dy > mPullSlop && dy > Math.abs(dx) * 1.2f) {
                        mPanelPulled = true;
                        mPullCandidate = false;
                        PanelGate.show(getContext());
                        Log.d(TAG, "pull-down shade dy=" + (int) dy);
                        return true;
                    }
                }
                break;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                mPullCandidate = false;
                break;
            default:
                break;
        }
        return super.onInterceptTouchEvent(ev);
    }

    @Override
    public boolean onTouchEvent(MotionEvent ev) {
        if (mPanelPulled) {
            if (ev.getActionMasked() == MotionEvent.ACTION_UP
                    || ev.getActionMasked() == MotionEvent.ACTION_CANCEL) {
                mPanelPulled = false;
            }
            return true;
        }
        return super.onTouchEvent(ev);
    }

    // ------------------------------------------------------------------ order persistence

    /** Public ordered desktop app list snapshot (reused by live desktop preview). */
    public static List<CarApp> loadOrderedApps(Context context) {
        return DesktopApps.loadOrdered(context);
    }

    private static LoadedApps loadOrderSnapshot(Context context, boolean completeScan) {
        DesktopApps.OrderSnapshot snap = DesktopApps.loadOrderSnapshot(context, completeScan);
        return new LoadedApps(snap.order, snap.hidden);
    }

    private void saveOrder() {
        StringBuilder sb = new StringBuilder();
        for (CarApp app : mOrder) {
            if (sb.length() > 0) {
                sb.append(',');
            }
            sb.append(app.id);
        }
        CarDeckSettings.putString(getContext(), KEY_ORDER, sb.toString());
        Log.i(TAG, "desktop order saved (" + mOrder.size() + " tiles)");
    }

    private void saveHidden() {
        StringBuilder sb = new StringBuilder();
        for (String id : mHidden) {
            if (sb.length() > 0) {
                sb.append(',');
            }
            sb.append(id);
        }
        CarDeckSettings.putString(getContext(), KEY_HIDDEN, sb.toString());
        Log.i(TAG, "desktop hidden saved (" + mHidden.size() + " tiles)");
    }

    // ------------------------------------------------------------------ GridPage.PageHost

    @Override
    public void onPageReordered(GridPage page, List<CarApp> order) {
        int perPage = HomeMetrics.pageCapacity();
        int offset = (page.getPageIndex() - 1) * perPage;
        for (int i = 0; i < order.size() && offset + i < mOrder.size(); i++) {
            mOrder.set(offset + i, order.get(i));
        }
        saveOrder();
    }

    @Override
    public void onCellMenuRequested(GridPage page, CarApp entry, View cell) {
        showMenu(entry, cell);
    }

    @Override
    public void onDragStarted(GridPage page) {
        // Holding on after the long press means the gesture became a reorder, not a menu.
        dismissMenu();
    }

    // ------------------------------------------------------------------ long-press menu

    private void showMenu(final CarApp entry, View cell) {
        removeCallbacks(mMenuCleanup);
        dismissMenu();
        removeCallbacks(mMenuCleanup);
        int[] cellLocation = new int[2];
        cell.getLocationInWindow(cellLocation);
        int[] selfLocation = new int[2];
        getLocationInWindow(selfLocation);
        int left = cellLocation[0] - selfLocation[0];
        int top = cellLocation[1] - selfLocation[1];

        mMenu = new AppMenuView(getContext(), entry.label, isInstalled(entry.pkg),
                new AppMenuView.Listener() {
                    @Override
                    public void onPin() {
                        pinToFront(entry);
                    }

                    @Override
                    public void onUninstall() {
                        uninstall(entry.pkg, entry.label);
                    }

                    @Override
                    public void onRemove() {
                        removeTile(entry);
                    }

                    @Override
                    public void onAppInfo() {
                        openAppInfo(entry.pkg);
                    }
                },
                new Runnable() {
                    @Override
                    public void run() {
                        removeMenuView();
                    }
                });
        addView(mMenu, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
        mMenu.showAt(left, top, left + cell.getWidth(), top + cell.getHeight());
        Log.d(TAG, "menu " + entry.label + " cell=(" + left + "," + top + ","
                + cell.getWidth() + "x" + cell.getHeight() + ") host=("
                + selfLocation[0] + "," + selfLocation[1] + ")");
    }

    private void dismissMenu() {
        if (mMenu == null) {
            return;
        }
        mMenu.dismiss();
        // The fade-out is cosmetic only: a full-screen scrim left attached swallows every later
        // touch on the desktop (that is the "screen freezes after uninstalling" report), so the
        // removal never waits on the animator, and it is retried once in case it was paused.
        removeMenuView();
        postDelayed(mMenuCleanup, 220L);
    }

    private final Runnable mMenuCleanup = new Runnable() {
        @Override
        public void run() {
            removeMenuView();
        }
    };

    private void removeMenuView() {
        removeCallbacks(mMenuCleanup);
        for (int i = getChildCount() - 1; i >= 0; i--) {
            View child = getChildAt(i);
            if (child instanceof AppMenuView) {
                removeView(child);
            }
        }
        mMenu = null;
    }

    private void pinToFront(CarApp entry) {
        int index = mOrder.indexOf(entry);
        if (index <= 0) {
            return;
        }
        mLoadGeneration++;
        mLoadInFlight = false;
        mOrder.remove(index);
        mOrder.add(0, entry);
        saveOrder();
        rebuildAppPages();
        mPager.smoothScrollToPage(1);
        Log.i(TAG, "pinned " + entry.id + " to slot 1");
    }

    /** Hides the tile: the id is remembered separately from the order so it stays off the grid. */
    private void removeTile(CarApp entry) {
        int page = mPager.getCurrentPage();
        if (!mOrder.remove(entry)) {
            return;
        }
        mLoadGeneration++;
        mLoadInFlight = false;
        if (!mHidden.contains(entry.id)) {
            mHidden.add(entry.id);
        }
        saveOrder();
        saveHidden();
        rebuildAppPages();
        mPager.smoothScrollToPage(Math.max(1, Math.min(page, mPager.getPageCount() - 1)));
        Log.i(TAG, "removed " + entry.id + " from desktop");
    }

    /** System-installer uninstall: no silent removal, the platform asks the user to confirm. */
    private void uninstall(String pkg, String label) {
        // The installer takes over the screen; come back with a forced rescan so the removed icon
        // cannot linger as a dead tile (tapping those used to do nothing at all).
        mForceRefreshOnResume = true;
        try {
            Intent intent = new Intent(Intent.ACTION_DELETE, Uri.parse("package:" + pkg));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            getContext().startActivity(intent);
            Log.i(TAG, "uninstall requested for " + label + " (" + pkg + ")");
        } catch (Throwable t) {
            Log.w(TAG, "uninstall failed for " + pkg + ": " + t);
        }
    }

    private void updateVisibleGlassCardCount(int pagerIndex) {
        int count;
        if (pagerIndex <= 0) {
            count = mWidgets != null ? mWidgets.getChildCount() : 0;
        } else {
            View pageView = mPager.getPageAt(pagerIndex);
            if (pageView instanceof android.view.ViewGroup
                    && ((android.view.ViewGroup) pageView).getChildCount() > 0) {
                count = ((android.view.ViewGroup) pageView).getChildCount();
            } else {
                count = HomeMetrics.pageCapacity();
            }
        }
        boolean wasDegraded = GlassSurface.isDegradedMode();
        GlassSurface.setVisibleGlassCardCount(count);
        if (wasDegraded != GlassSurface.isDegradedMode()) {
            View current = mPager.getPageAt(pagerIndex);
            if (current != null) {
                current.invalidate();
            }
        }
    }

    /** Hides a tile immediately when a package disappeared while HOME was in front. */
    private void dropTilesForPackage(String pkg) {
        boolean changed = false;
        for (int i = mOrder.size() - 1; i >= 0; i--) {
            CarApp app = mOrder.get(i);
            if (app != null && pkg.equals(app.pkg)) {
                mOrder.remove(i);
                changed = true;
            }
        }
        if (!changed) {
            return;
        }
        mLoadGeneration++;
        mLoadInFlight = false;
        saveOrder();
        rebuildAppPages();
        int page = mPager.getCurrentPage();
        int maxPage = Math.max(0, mPager.getPageCount() - 1);
        if (page > maxPage) {
            mPager.smoothScrollToPage(maxPage);
        }
        Log.i(TAG, "package gone, tiles dropped " + pkg);
    }

    private boolean isInstalled(String pkg) {
        try {
            getContext().getPackageManager().getPackageInfo(pkg, 0);
            return true;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        } catch (Throwable t) {
            return false;
        }
    }

    private void openAppInfo(String pkg) {
        try {
            Intent intent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + pkg));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            getContext().startActivity(intent);
        } catch (Throwable t) {
            Log.w(TAG, "open app info failed for " + pkg + ": " + t);
        }
    }

    // ------------------------------------------------------------------ lifecycle

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        if (w > 0 && w != oldw) {
            // Launcher-only builds reserve 144px for the factory rail even when our own rail
            // is hidden. Reuse that policy instead of sizing the pager from the setting alone.
            applyRailVisibility(false);
        }
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        startRailWatchers();
        if (mRail != null) {
            applyRailVisibility(false);
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        stopRailWatchers();
        super.onDetachedFromWindow();
    }

    private void startRailWatchers() {
        if (mRailObserver == null) {
            mRailObserver = new ContentObserver(new Handler(Looper.getMainLooper())) {
                @Override
                public void onChange(boolean selfChange) {
                    applyRailVisibility(false);
                }
            };
            try {
                CarDeckSettings.registerObserver(getContext(), KEY_NAV_RAIL, mRailObserver);
            } catch (Throwable t) {
                Log.w(TAG, "register cardeck_nav_rail observer failed: " + t);
                com.android.systemui.core.perf.MainThreadAndObservers
                        .unregisterObserverSafe(getContext(), mRailObserver);
                mRailObserver = null;
            }
        }
        if (mRailReceiver == null) {
            mRailReceiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    applyRailVisibility(false);
                }
            };
            try {
                CarDeckActions.registerInternalReceiver(getContext(), mRailReceiver,
                        CarDeckActions.ACTION_RAIL_CHANGED);
            } catch (Throwable t) {
                Log.w(TAG, "register rail broadcast receiver failed: " + t);
                mRailReceiver = null;
            }
        }
        if (mIndicatorObserver == null) {
            mIndicatorObserver = new ContentObserver(new Handler(Looper.getMainLooper())) {
                @Override
                public void onChange(boolean selfChange) {
                    applyPageIndicatorSetting();
                }
            };
            try {
                CarDeckSettings.registerObserver(getContext(),
                        CarDeckSettings.KEY_PAGE_INDICATOR, mIndicatorObserver);
            } catch (Throwable t) {
                Log.w(TAG, "register page indicator observer failed: " + t);
                com.android.systemui.core.perf.MainThreadAndObservers
                        .unregisterObserverSafe(getContext(), mIndicatorObserver);
                mIndicatorObserver = null;
            }
        }
        if (mPackageReceiver == null) {
            mPackageReceiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    String pkg = intent == null || intent.getData() == null
                            ? null : intent.getData().getSchemeSpecificPart();
                    String action = intent == null ? null : intent.getAction();
                    if (pkg != null && Intent.ACTION_PACKAGE_REMOVED.equals(action)
                            && !intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)) {
                        dropTilesForPackage(pkg);
                    }
                    schedulePackageRefresh();
                }
            };
            IntentFilter filter = new IntentFilter();
            filter.addAction(Intent.ACTION_PACKAGE_ADDED);
            filter.addAction(Intent.ACTION_PACKAGE_REMOVED);
            filter.addAction(Intent.ACTION_PACKAGE_CHANGED);
            filter.addAction(Intent.ACTION_PACKAGE_REPLACED);
            filter.addDataScheme("package");
            try {
                getContext().registerReceiver(mPackageReceiver, filter);
            } catch (Throwable t) {
                Log.w(TAG, "register package receiver failed: " + t);
                mPackageReceiver = null;
            }
        }
        applyPageIndicatorSetting();
        if (mFirstFramePainted && mDesktopSettingsObserver == null) {
            mDesktopSettingsObserver = new ContentObserver(new Handler(Looper.getMainLooper())) {
                @Override
                public void onChange(boolean selfChange) {
                    // Coalesce bursty multi-key writes (e.g. bgSource + bgPath + theme) into one pass.
                    removeCallbacks(mDesktopSettingsCoalesce);
                    postDelayed(mDesktopSettingsCoalesce, 50L);
                }
            };
            try {
                String[] keys = {
                        CarDeckSettings.KEY_GRID_COLS,
                        CarDeckSettings.KEY_GRID_ROWS,
                        CarDeckSettings.KEY_ICON_SIZE,
                        CarDeckSettings.KEY_DESKTOP_LABELS,
                        CarDeckSettings.KEY_ICON_MAP,
                        CarDeckSettings.KEY_DESKTOP_ORDER,
                        CarDeckSettings.KEY_DESKTOP_HIDDEN,
                        CarDeckSettings.bgSourceKey(0), CarDeckSettings.bgSourceKey(1), CarDeckSettings.bgSourceKey(2),
                        CarDeckSettings.bgImageKey(0), CarDeckSettings.bgImageKey(1), CarDeckSettings.bgImageKey(2),
                        CarDeckSettings.bgOnlinePickKey(0), CarDeckSettings.bgOnlinePickKey(1), CarDeckSettings.bgOnlinePickKey(2),
                };
                for (String key : keys) {
                    CarDeckSettings.registerObserver(getContext(), key, mDesktopSettingsObserver);
                }
            } catch (Throwable t) {
                Log.w(TAG, "register desktop settings observer failed: " + t);
                com.android.systemui.core.perf.MainThreadAndObservers
                        .unregisterObserverSafe(getContext(), mDesktopSettingsObserver);
                mDesktopSettingsObserver = null;
            }
        }
        if (mCarPlayPlayingObserver == null) {
            mCarPlayPlayingObserver = new ContentObserver(new Handler(Looper.getMainLooper())) {
                @Override
                public void onChange(boolean selfChange) {
                    syncCarPlayPlayingState();
                }
            };
            try {
                CarDeckSettings.registerObserver(getContext(), "cardeck_carplay_playing", mCarPlayPlayingObserver);
            } catch (Throwable ignored) {
                com.android.systemui.core.perf.MainThreadAndObservers
                        .unregisterObserverSafe(getContext(), mCarPlayPlayingObserver);
                mCarPlayPlayingObserver = null;
            }
        }
    }

    private void stopRailWatchers() {
        mIdleQueue.clear();
        removeCallbacks(mDesktopSettingsCoalesce);
        removeCallbacks(mInitialAppsLoad);
        mInitialLoadScheduled = false;
        if (mCarPlayPlayingObserver != null) {
            com.android.systemui.core.perf.MainThreadAndObservers
                    .unregisterObserverSafe(getContext(), mCarPlayPlayingObserver);
            mCarPlayPlayingObserver = null;
        }
        if (mDesktopSettingsObserver != null) {
            com.android.systemui.core.perf.MainThreadAndObservers
                    .unregisterObserverSafe(getContext(), mDesktopSettingsObserver);
            mDesktopSettingsObserver = null;
        }
        if (mRailObserver != null) {
            com.android.systemui.core.perf.MainThreadAndObservers
                    .unregisterObserverSafe(getContext(), mRailObserver);
            mRailObserver = null;
        }
        if (mRailReceiver != null) {
            com.android.systemui.core.perf.MainThreadAndObservers
                    .unregisterReceiverSafe(getContext(), mRailReceiver);
            mRailReceiver = null;
        }
        if (mPackageReceiver != null) {
            com.android.systemui.core.perf.MainThreadAndObservers
                    .unregisterReceiverSafe(getContext(), mPackageReceiver);
            mPackageReceiver = null;
        }
        if (mIndicatorObserver != null) {
            com.android.systemui.core.perf.MainThreadAndObservers
                    .unregisterObserverSafe(getContext(), mIndicatorObserver);
            mIndicatorObserver = null;
        }
        if (mPackageRefresh != null) {
            removeCallbacks(mPackageRefresh);
        }
        removeCallbacks(mMenuCleanup);
    }

    /** Applies {@code cardeck_page_indicator} to the pager marker row. */
    private void applyPageIndicatorSetting() {
        if (mIndicator == null) {
            return;
        }
        boolean on = CarDeckSettings.showPageIndicator(getContext());
        if (mIndicator.isUserEnabled() != on) {
            mIndicator.setUserEnabled(on);
            Log.i(TAG, "page indicator " + (on ? "on" : "off"));
        }
    }

    /** Coalesces the burst of package broadcasts an install/uninstall produces into one rescan. */
    private void schedulePackageRefresh() {
        if (mPackageRefresh == null) {
            mPackageRefresh = new Runnable() {
                @Override
                public void run() {
                    if (mLoadInFlight && mPackageRefreshAttempts < 5) {
                        mPackageRefreshAttempts++;
                        postDelayed(this, 200L);
                        return;
                    }
                    mPackageRefreshAttempts = 0;
                    mLastLoadCompleteMs = 0L;
                    boolean needComplete = mCompleteCatalogDone
                            || (mPager != null && mPager.getCurrentPage() >= 1);
                    mCompleteCatalogDone = false;
                    mCompleteCatalogInFlight = false;
                    mForceRebuildOnNextLoad = true;
                    loadAppsAsync(true, needComplete);
                }
            };
        }
        removeCallbacks(mPackageRefresh);
        postDelayed(mPackageRefresh, PACKAGE_REFRESH_DELAY_MS);
    }

    /** Called by {@link com.android.systemui.launcher.HomeActivity} immediately after Frame 1 paints. */
    public void onFirstFramePainted() {
        if (mDestroyed || mFirstFramePainted || !mChromeFinished) return;
        mFirstFramePainted = true;
        if (mWidgets != null) mWidgets.onDesktopFramePainted();
        if (mResumeChromePending && mResumed) {
            mResumeChromePending = false;
            mCluster.onResume();
            mWidgets.onResume();
        }
        mIdleQueue.enqueue(new Runnable() {
            @Override
            public void run() {
                startRailWatchers();
                if (mResumed) {
                    startThemeWatcher();
                }
                // Re-read after registering so edits during the first draw are not missed.
                applyTheme(false);
                applyGridSettingsIfChanged(true);
            }
        });
        if (mPendingCatalogBind != null) {
            new Handler(Looper.getMainLooper()).post(mPendingCatalogBind);
            mPendingCatalogBind = null;
        }
        // Report the 6 widget cards on Page 0 to GlassSurface so degradation triggers cleanly if >6.
        GlassSurface.setVisibleGlassCardCount(mWidgets != null ? mWidgets.getChildCount() : 0);
        if (!mAppsLoaded && !mLoadInFlight) {
            removeCallbacks(mInitialAppsLoad);
            mInitialLoadScheduled = false;
            mIdleQueue.enqueue(new Runnable() {
                @Override
                public void run() {
                    if (!mAppsLoaded && !mLoadInFlight) {
                        loadAppsAsync(false);
                    }
                }
            });
        }
    }

    private void syncCarPlayPlayingState() {
        boolean playing = CarDeckSettings.getInt(getContext(), "cardeck_carplay_playing", 0) != 0;
        mWallpaper.setPausedForCarPlay(playing);
    }

    public void onResume() {
        mResumed = true;
        if (mDeferChrome && !mFirstFramePainted) {
            mResumeChromePending = true;
            // Read the catalog alongside chrome construction, but never mount grids before Page 0.
            if (!mLoadInFlight && !mAppsLoaded) loadAppsAsync(false);
            syncCarPlayPlayingState();
            return;
        }
        resumeChrome();
    }

    private void resumeChrome() {
        startRailWatchers();
        applyRailVisibility(false);
        syncCarPlayPlayingState();
        applyTheme(false);
        boolean appearanceChanged = applyGridSettingsIfChanged(false);
        if (mFirstFramePainted) {
            startThemeWatcher();
        }
        if (mCluster != null) {
            mCluster.onResume();
        }
        // applyRailVisibility already refreshes the visible rail.
        if (appearanceChanged) {
            mForceRebuildOnNextLoad = true;
            loadAppsAsync(true);
        } else {
            refreshApps();
        }
        // 导航卡：回到桌面时再试一次绑定（高德被系统拦过、之后自己跑起来的情况）。
        if (mWidgets != null) {
            mWidgets.onResume();
        }
    }

    private void startThemeWatcher() {
        if (mThemeWatcher == null) {
            mThemeWatcher = com.android.systemui.ui.CarDeckTheme.watch(
                    getContext(), new android.os.Handler(android.os.Looper.getMainLooper()),
                    new Runnable() {
                        @Override
                        public void run() {
                            applyTheme(true);
                        }
                    });
        }
        mThemeWatcher.start();
    }

    private static String appearanceFingerprint(Context ctx) {
        return CarDeckSettings.getGridCols(ctx) + "x" + CarDeckSettings.getGridRows(ctx)
                + ":" + CarDeckSettings.getIconSize(ctx)
                + ":" + (CarDeckSettings.showDesktopLabels(ctx) ? 1 : 0)
                + ":" + CarDeckSettings.getString(ctx, CarDeckSettings.KEY_ICON_MAP)
                + ":" + CarDeckSettings.getString(ctx, CarDeckSettings.KEY_DESKTOP_ORDER)
                + ":" + CarDeckSettings.getString(ctx, CarDeckSettings.KEY_DESKTOP_HIDDEN);
    }

    private boolean applyGridSettingsIfChanged(boolean triggerReload) {
        HomeMetrics.apply(getContext());
        String fp = appearanceFingerprint(getContext());
        if (fp.equals(mLastAppearanceKey)) {
            return false;
        }
        mLastAppearanceKey = fp;
        if (triggerReload && !mAppsLoaded && mLoadInFlight) {
            // Discard the prefetched order if settings changed before observers were registered.
            loadAppsAsync(true);
        }
        if (mAppsLoaded) {
            int page = mPager.getCurrentPage();
            rebuildAppPages();
            if (page > 0) {
                mPager.smoothScrollToPage(Math.min(page, mPager.getPageCount() - 1));
            }
            if (triggerReload && !mLoadInFlight) {
                loadAppsAsync(true);
            }
        }
        return true;
    }

    /** Picks up installs/uninstalls made while the desktop was in the background. */
    private void refreshApps() {
        if (mForceRefreshOnResume) {
            mForceRefreshOnResume = false;
            mLastLoadCompleteMs = 0L;
            mForceRebuildOnNextLoad = true;
            if (!mInitialLoadScheduled && !mLoadInFlight) {
                loadAppsAsync(true);
            }
            return;
        }
        if (mInitialLoadScheduled || mLoadInFlight) {
            return;
        }
        if (mAppsLoaded
                && SystemClock.uptimeMillis() - mLastLoadCompleteMs < RESUME_REFRESH_MIN_INTERVAL_MS) {
            return;
        }
        loadAppsAsync(true);
    }

    private boolean sameTiles(List<CarApp> a, List<CarApp> b) {
        if (a.size() != b.size()) {
            return false;
        }
        for (int i = 0; i < a.size(); i++) {
            if (!a.get(i).id.equals(b.get(i).id)) {
                return false;
            }
        }
        return true;
    }

    public void onPause() {
        mResumed = false;
        long maxFrameMs = mPager.consumeMaxScrollFrameMs();
        if (maxFrameMs > 0L) {
            Log.i(TAG, "PERF.desktop.frame.max=" + maxFrameMs);
            Diag.data(getContext(), "PERF.desktop.frame.max", String.valueOf(maxFrameMs));
        }
        if (mThemeWatcher != null) {
            mThemeWatcher.stop();
        }
        dismissMenu();
        mResumeChromePending = false;
        if (mCluster != null) {
            mCluster.onPause();
        }
        if (mWidgets != null) {
            mWidgets.onPause();
        }
    }

    /** Releases wallpaper bitmaps and desktop watchers when the hosting Activity is destroyed. */
    public void onDestroy() {
        mDestroyed = true;
        mLoadGeneration++;
        mPendingCatalogBind = null;
        mLoadInFlight = false;
        mResumed = false;
        stopRailWatchers();
        if (mThemeWatcher != null) {
            mThemeWatcher.stop();
        }
        if (mCluster != null) {
            mCluster.onPause();
        }
        if (mWidgets != null) {
            mWidgets.onPause();
        }
        if (mWallpaper != null) {
            mWallpaper.release();
        }
    }
}
