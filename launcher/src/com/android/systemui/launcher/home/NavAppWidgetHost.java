package com.android.systemui.launcher.home;

import android.appwidget.AppWidgetHost;
import android.appwidget.AppWidgetHostView;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProviderInfo;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import com.android.systemui.Diag;
import com.android.systemui.car.CarPackages;
import com.android.systemui.ui.CarDeckSettings;

import java.util.List;

/**
 * Hosts Amap Auto's standard Android {@code AppWidgetProvider} (4x3 primary, 2x3 fallback) inside
 * the desktop navigation card.
 *
 * <p>Amap Auto v9 public releases (e.g. {@code 9.1.0.600087}, {@code widgetType 3006 == 0}) declare
 * {@code AutoSimilarWidgetService} in their manifest, but their multi-screen controller never
 * attaches a {@code widgetExtScreen} to it. Instead, Amap v9 renders its background map snapshots,
 * cruise view, and turn-by-turn guidance via {@code com.autonavi.autowidget.AutoWidgetProvider}
 * once an active launcher binds that AppWidget via {@link AppWidgetHost}.
 *
 * <p>CarDeck runs with {@code sharedUserId="android.uid.system"} and {@code BIND_APPWIDGET}, so it
 * can bind the provider silently with {@link AppWidgetManager#bindAppWidgetIdIfAllowed}. On
 * non-system test builds (AVD without system permission) or when the installed navigation app does
 * not export an {@code AppWidgetProvider} (e.g. factory S311 {@code AutoMap}, or a slimmed Amap
 * build with the widget classes stripped), {@link #attach} returns {@code false} cleanly so the
 * caller stays on the AIDL Surface / placeholder path.
 *
 * <p>Provider lookup is not hard-wired to Amap: candidates are tried in {@link #CANDIDATE_PACKAGES}
 * order (Amap first, then Tencent 车机版 {@code com.tencent.wecarnavi}), so a slimmed Amap that
 * cannot draw still shows the Tencent map instead of the placeholder.
 */
final class NavAppWidgetHost {

    private static final String TAG = "CarDeck.NavWidget";
    private static final int HOST_ID = 0x43534F53; // "CarDeck"
    private static final String PREFS_NAME = "cardeck_nav_appwidget";
    private static final String KEY_WIDGET_ID = "amap_widget_id";
    private static final String KEY_PROVIDER_CLASS = "amap_provider_class";

    static final String PROVIDER_4X3 = "com.autonavi.autowidget.AutoWidgetProvider";
    static final String PROVIDER_2X3 = "com.autonavi.autowidget.AutoWidgetProviderTwoXThree";
    /** 腾讯地图车机版的导航卡 provider，取原厂 WT_Launcher 默认工作区 appwidget 配置。 */
    static final String PROVIDER_TENCENT_NAVI = "com.tencent.wecarnavi.appwidget.NaviAppWidget";
    static final String ACTION_START_BACKGROUND = "AUTONAVI_START_BACKGROUND";
    static final String ACTION_AMAP_APPWIDGET_UPDATE = "com.autonavi.amapauto.APPWIDGET_UPDATE";

    /** Lookup order: 高德 first (the card is documented as 优先高德), Tencent as the fallback. */
    private static final String[] CANDIDATE_PACKAGES = {
            CarPackages.NAVI_AMAP, CarPackages.NAVI_TENCENT};

    private final Context mContext;
    private final Handler mMain = new Handler(Looper.getMainLooper());
    private Runnable mPendingRetry;
    private AppWidgetHost mHost;
    private AppWidgetHostView mHostView;
    private View mAttachedRoot;
    private ComponentName mBoundProvider;
    private int mAppWidgetId = AppWidgetManager.INVALID_APPWIDGET_ID;
    private boolean mListening;
    private boolean mBackgroundKickSent;
    /** Last size pushed to the provider; repeated identical pushes make Amap re-render the widget. */
    private int mPushedW;
    private int mPushedH;

    NavAppWidgetHost(Context context) {
        mContext = context;
    }

    /**
     * Picks the best available navigation AppWidget: Amap's 4x3 → Amap's 2x3 → any Amap provider →
     * any Tencent 车机版 provider. Returns {@code null} when no candidate exports one.
     */
    static AppWidgetProviderInfo findProvider(Context context) {
        return findProvider(context, CarDeckSettings.getNavProvider(context));
    }

    /**
     * Same as {@link #findProvider(Context)} but honours the provider preference picked on the
     * settings page: {@code tencent} keeps only 腾讯车机版 candidates (the factory WT_Launcher
     * nav card), {@code amap} keeps only 高德, {@code auto} keeps the 高德 → 腾讯 order.
     */
    static AppWidgetProviderInfo findProvider(Context context, String providerPref) {
        try {
            AppWidgetManager mgr = AppWidgetManager.getInstance(context);
            if (mgr == null) {
                return null;
            }
            List<AppWidgetProviderInfo> providers = mgr.getInstalledProviders();
            if (providers == null || providers.isEmpty()) {
                return null;
            }
            AppWidgetProviderInfo best = null;
            int bestRank = -1;
            for (AppWidgetProviderInfo info : providers) {
                if (info == null || info.provider == null) {
                    continue;
                }
                if (!acceptsPackage(providerPref, info.provider.getPackageName())) {
                    continue;
                }
                int rank = rankOf(info);
                if (rank < 0) {
                    continue;
                }
                if (rank > bestRank || (rank == bestRank && area(info) > area(best))) {
                    bestRank = rank;
                    best = info;
                }
            }
            return best;
        } catch (Throwable t) {
            Log.w(TAG, "findProvider failed: " + t);
            return null;
        }
    }

    /** Pure filter for {@link #findProvider(Context, String)} so the preference is unit-testable. */
    static boolean acceptsPackage(String providerPref, String packageName) {
        if (CarDeckSettings.NAV_PROVIDER_TENCENT.equals(providerPref)) {
            return CarPackages.NAVI_TENCENT.equals(packageName);
        }
        if (CarDeckSettings.NAV_PROVIDER_AMAP.equals(providerPref)) {
            return CarPackages.NAVI_AMAP.equals(packageName);
        }
        return true;
    }

    /**
     * Rank inside {@link #CANDIDATE_PACKAGES}: Amap 4x3 = 20, Amap 2x3 = 19, other Amap = 18,
     * Tencent = 9 (any class). Negative means "not a candidate".
     */
    private static int rankOf(AppWidgetProviderInfo info) {
        return providerRank(info.provider.getPackageName(), info.provider.getClassName());
    }

    /** Pure ranking used by {@link #rankOf} so the Amap-before-Tencent order is unit-testable. */
    static int providerRank(String packageName, String className) {
        for (int i = 0; i < CANDIDATE_PACKAGES.length; i++) {
            if (!CANDIDATE_PACKAGES[i].equals(packageName)) {
                continue;
            }
            int base = (CANDIDATE_PACKAGES.length - i) * 10;
            if (!CarPackages.NAVI_AMAP.equals(packageName)) {
                // 腾讯车机版的导航卡就是 NaviAppWidget；同包其它 provider 仍然可用但排在它后面。
                return PROVIDER_TENCENT_NAVI.equals(className) ? base : base - 1;
            }
            if (PROVIDER_4X3.equals(className)) {
                return base;
            }
            if (PROVIDER_2X3.equals(className)) {
                return base - 1;
            }
            return base - 2;
        }
        return -1;
    }

    private static long area(AppWidgetProviderInfo info) {
        return info == null ? -1L : (long) info.minWidth * (long) info.minHeight;
    }

    /**
     * Binds (or reuses a persisted binding for) Amap's AppWidget and attaches its
     * {@link AppWidgetHostView} into {@code container}. Returns {@code true} if the widget view is
     * attached and listening.
     */
    boolean attach(ViewGroup container, int widthPx, int heightPx, Runnable retry) {
        return attach(container, widthPx, heightPx, retry, null);
    }

    /**
     * @param providerPref amap / tencent 时按 NavSource 当前实际使用的后端取卡片；null 走设置页偏好。
     */
    boolean attach(ViewGroup container, int widthPx, int heightPx, Runnable retry,
            String providerPref) {
        if (mPendingRetry != null) {
            return false;
        }
        int widgetId = AppWidgetManager.INVALID_APPWIDGET_ID;
        try {
            AppWidgetProviderInfo info = providerPref == null
                    ? findProvider(mContext) : findProvider(mContext, providerPref);
            if (info == null) {
                detach(container);
                Diag.data(mContext, "NAV.widget", "state=no_provider");
                return false;
            }
            if (mHostView != null) {
                if (info.provider.equals(mBoundProvider) && mAttachedRoot != null
                        && mAttachedRoot.getParent() == container) {
                    ensureListening();
                    updateSize(widthPx, heightPx);
                    return true;
                }
                detach(container);
            }
            AppWidgetManager mgr = AppWidgetManager.getInstance(mContext);
            if (mgr == null) {
                return false;
            }
            if (mHost == null) {
                mHost = new AppWidgetHost(mContext.getApplicationContext(), HOST_ID);
            }
            ensureListening();

            widgetId = restoreBoundId(mgr, info.provider);
            if (widgetId == AppWidgetManager.INVALID_APPWIDGET_ID) {
                widgetId = mHost.allocateAppWidgetId();
                boolean bound = bindSilently(mgr, widgetId, info.provider);
                if (!bound) {
                    discardBoundId(widgetId);
                    Diag.data(mContext, "NAV.widget", "state=bind_denied provider="
                            + info.provider.flattenToShortString());
                    Log.w(TAG, "bindAppWidgetIdIfAllowed refused for " + info.provider);
                    scheduleRetry(retry);
                    return false;
                }
            }

            mAppWidgetId = widgetId;
            mBoundProvider = info.provider;
            AppWidgetHostView view = mHost.createView(mContext, widgetId, info);
            if (view == null) {
                throw new IllegalStateException("AppWidgetHost.createView returned null");
            }
            view.setAppWidget(widgetId, info);
            view.setPadding(0, 0, 0, 0);
            mHostView = view;

            container.removeAllViews();
            float density = currentDensity();
            if (density > 1.01f) {
                // WidgetsPage uses 1:1 physical-pixel coordinates calibrated for 160dpi head units
                // (732x526 px == 732x526 dp). On higher-density preview tablets/phones (e.g. 320dpi),
                // Amap's dp-based RemoteViews would otherwise inflate at 2x scale and clip text;
                // measure the host view at logical 160dpi dimensions and scale it cleanly into the card.
                ScaledWidgetWrapper wrapper = new ScaledWidgetWrapper(mContext, density);
                wrapper.addView(view);
                mAttachedRoot = wrapper;
            } else {
                mAttachedRoot = view;
            }
            container.addView(mAttachedRoot, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT));
            persistBoundId(widgetId, info.provider);
            updateSize(widthPx, heightPx);
            nudgeProvider(true);
            Diag.data(mContext, "NAV.widget", "state=attached id=" + widgetId
                    + " provider=" + info.provider.flattenToShortString()
                    + " size=" + widthPx + "x" + heightPx
                    + " density=" + density);
            Log.i(TAG, "attached amap AppWidget id=" + widgetId + " provider=" + info.provider);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "attach AppWidget failed: " + t);
            Diag.data(mContext, "NAV.widget", "state=error detail=" + t.getClass().getSimpleName());
            detach(container);
            if (widgetId != AppWidgetManager.INVALID_APPWIDGET_ID) {
                discardBoundId(widgetId);
                scheduleRetry(retry);
            }
            return false;
        }
    }

    boolean isRetryPending() {
        return mPendingRetry != null;
    }

    private void scheduleRetry(Runnable retry) {
        if (retry == null) {
            return;
        }
        mPendingRetry = () -> {
            mPendingRetry = null;
            retry.run();
        };
        mMain.postDelayed(mPendingRetry, 1000L);
    }

    /**
     * 高德 {@code AutoWidgetProvider} 每次收到 {@code onAppWidgetOptionsChanged} 都会重建截图管线并
     * 引入数秒延迟；氢桌面同样不调用 {@code updateAppWidgetOptions}，仅依赖容器与客户端缩放。
     */
    static boolean shouldPushWidgetOptions(String packageName) {
        return !CarPackages.NAVI_AMAP.equals(packageName);
    }

    /**
     * 高德已挂出视图且 {@link AppWidgetHost} 保持监听时，会持续主动推送 RemoteViews；每次回桌面再发
     * {@code APPWIDGET_UPDATE} 反而会打断高德刷新节奏。仅在非高德（如腾讯）或高德视图尚未填充时催一次。
     */
    static boolean shouldNudgeOnResume(String packageName, int childCount) {
        if (!CarPackages.NAVI_AMAP.equals(packageName)) {
            return true;
        }
        return childCount <= 0;
    }

    /** Updates the widget's size options when the host card finishes measuring/layout. */
    void updateSize(int widthPx, int heightPx) {
        if (mHostView == null || widthPx <= 0 || heightPx <= 0) {
            return;
        }
        if (mBoundProvider != null && !shouldPushWidgetOptions(mBoundProvider.getPackageName())) {
            return;
        }
        if (widthPx == mPushedW && heightPx == mPushedH) {
            // Same card size as last push: avoid redundant IPC and provider re-render.
            return;
        }
        try {
            float density = currentDensity();
            float scale = density > 1.01f ? density : 1f;
            int wDp = Math.max(1, Math.round(widthPx * scale / density));
            int hDp = Math.max(1, Math.round(heightPx * scale / density));
            Bundle opts = new Bundle();
            opts.putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, wDp);
            opts.putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, wDp);
            opts.putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, hDp);
            opts.putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, hDp);
            if (Build.VERSION.SDK_INT >= 16) {
                mHostView.updateAppWidgetOptions(opts);
                mPushedW = widthPx;
                mPushedH = heightPx;
            }
        } catch (Throwable t) {
            Log.w(TAG, "updateSize failed: " + t);
        }
    }

    /** Called when Home returns to foreground: ensure listener is active; avoid interrupting Amap. */
    void onResume() {
        if (mHostView == null) {
            return;
        }
        ensureListening();
        if (mBoundProvider != null && shouldNudgeOnResume(
                mBoundProvider.getPackageName(), mHostView.getChildCount())) {
            nudgeProvider(false);
        }
    }

    /** Stops listening and removes the hosted view; keeps the allocated id for reuse. */
    void detach(ViewGroup container) {
        if (mPendingRetry != null) {
            mMain.removeCallbacks(mPendingRetry);
            mPendingRetry = null;
        }
        stopListening();
        if (mAttachedRoot != null) {
            try {
                if (container != null && mAttachedRoot.getParent() == container) {
                    container.removeView(mAttachedRoot);
                } else if (mAttachedRoot.getParent() instanceof ViewGroup) {
                    ((ViewGroup) mAttachedRoot.getParent()).removeView(mAttachedRoot);
                }
            } catch (Throwable ignored) {
                // ignore detach failure
            }
            mAttachedRoot = null;
        }
        mHostView = null;
        mPushedW = 0;
        mPushedH = 0;
    }

    private float currentDensity() {
        float density = mContext.getResources().getDisplayMetrics().density;
        return density > 0f ? density : 1f;
    }

    /**
     * Measures the child {@link AppWidgetHostView} at 160dpi-equivalent dp dimensions and scales it
     * down by {@code 1 / density} so Amap's dp-based widget renders identically on high-DPI screens.
     */
    private static final class ScaledWidgetWrapper extends FrameLayout {
        private final float mDensity;

        ScaledWidgetWrapper(Context context, float density) {
            super(context);
            mDensity = density > 1.01f ? density : 1f;
            setClipChildren(true);
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            int w = MeasureSpec.getSize(widthMeasureSpec);
            int h = MeasureSpec.getSize(heightMeasureSpec);
            setMeasuredDimension(w, h);
            int childW = Math.round(w * mDensity);
            int childH = Math.round(h * mDensity);
            int cwSpec = MeasureSpec.makeMeasureSpec(childW, MeasureSpec.EXACTLY);
            int chSpec = MeasureSpec.makeMeasureSpec(childH, MeasureSpec.EXACTLY);
            for (int i = 0; i < getChildCount(); i++) {
                getChildAt(i).measure(cwSpec, chSpec);
            }
        }

        @Override
        protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
            int childW = Math.round((right - left) * mDensity);
            int childH = Math.round((bottom - top) * mDensity);
            float inv = 1f / mDensity;
            for (int i = 0; i < getChildCount(); i++) {
                View child = getChildAt(i);
                child.layout(0, 0, childW, childH);
                child.setPivotX(0f);
                child.setPivotY(0f);
                child.setScaleX(inv);
                child.setScaleY(inv);
            }
        }
    }

    boolean isAttached() {
        return mHostView != null;
    }

    String describeProvider() {
        return mBoundProvider == null
                ? "" : mBoundProvider.getPackageName() + "/" + mBoundProvider.getShortClassName();
    }

    private void ensureListening() {
        if (mHost != null && !mListening) {
            try {
                mHost.startListening();
                mListening = true;
            } catch (Throwable t) {
                Log.w(TAG, "startListening failed: " + t);
            }
        }
    }

    private void stopListening() {
        if (mHost != null && mListening) {
            try {
                mHost.stopListening();
            } catch (Throwable t) {
                Log.w(TAG, "stopListening failed: " + t);
            }
            mListening = false;
        }
    }

    private boolean bindSilently(AppWidgetManager mgr, int widgetId, ComponentName provider) {
        try {
            if (Build.VERSION.SDK_INT >= 17) {
                return mgr.bindAppWidgetIdIfAllowed(widgetId, provider, null);
            }
            return mgr.bindAppWidgetIdIfAllowed(widgetId, provider);
        } catch (Throwable t) {
            Log.w(TAG, "bindAppWidgetIdIfAllowed threw: " + t);
            return false;
        }
    }

    private int restoreBoundId(AppWidgetManager mgr, ComponentName expectedProvider) {
        try {
            SharedPreferences sp = mContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            int savedId = sp.getInt(KEY_WIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID);
            String savedCls = sp.getString(KEY_PROVIDER_CLASS, null);
            if (savedId == AppWidgetManager.INVALID_APPWIDGET_ID) {
                return AppWidgetManager.INVALID_APPWIDGET_ID;
            }
            AppWidgetProviderInfo bound = mgr.getAppWidgetInfo(savedId);
            if (bound != null && expectedProvider.equals(bound.provider)
                    && expectedProvider.getClassName().equals(savedCls)) {
                return savedId;
            }
            // Stale or provider changed (e.g. Amap reinstalled): reclaim old id.
            discardBoundId(savedId);
        } catch (Throwable t) {
            Log.w(TAG, "restoreBoundId failed: " + t);
        }
        return AppWidgetManager.INVALID_APPWIDGET_ID;
    }

    private void discardBoundId(int widgetId) {
        mAppWidgetId = AppWidgetManager.INVALID_APPWIDGET_ID;
        mBoundProvider = null;
        try {
            mHost.deleteAppWidgetId(widgetId);
        } catch (Throwable t) {
            Log.w(TAG, "deleteAppWidgetId failed for " + widgetId, t);
        }
        mContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                .remove(KEY_WIDGET_ID).remove(KEY_PROVIDER_CLASS).apply();
    }

    private void persistBoundId(int widgetId, ComponentName provider) {
        try {
            mContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putInt(KEY_WIDGET_ID, widgetId)
                    .putString(KEY_PROVIDER_CLASS, provider.getClassName())
                    .apply();
        } catch (Throwable t) {
            Log.w(TAG, "persistBoundId failed: " + t);
        }
    }

    /**
     * Nudges the bound provider so it renders immediately without waiting for the user to open the
     * nav app. Amap v9 additionally needs its {@code AutoStartupReceiver} kick (once per host
     * lifecycle) and listens on its own update action; every other provider gets the standard
     * {@link AppWidgetManager#ACTION_APPWIDGET_UPDATE}.
     */
    private void nudgeProvider(boolean startBackground) {
        try {
            if (mBoundProvider == null) {
                return;
            }
            boolean amap = CarPackages.NAVI_AMAP.equals(mBoundProvider.getPackageName());
            if (startBackground && !mBackgroundKickSent && amap) {
                mBackgroundKickSent = true;
                Intent bg = new Intent(ACTION_START_BACKGROUND);
                bg.setPackage(CarPackages.NAVI_AMAP);
                mContext.sendBroadcast(bg);
            }
            if (mAppWidgetId != AppWidgetManager.INVALID_APPWIDGET_ID) {
                Intent update = new Intent(amap
                        ? ACTION_AMAP_APPWIDGET_UPDATE : AppWidgetManager.ACTION_APPWIDGET_UPDATE);
                update.setComponent(mBoundProvider);
                update.putExtra(AppWidgetManager.EXTRA_APPWIDGET_IDS, new int[]{mAppWidgetId});
                mContext.sendBroadcast(update);
            }
        } catch (Throwable t) {
            Log.w(TAG, "nudgeProvider failed: " + t);
        }
    }
}
