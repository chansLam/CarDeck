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
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import com.android.systemui.Diag;
import com.android.systemui.car.CarPackages;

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
 * non-system test builds (AVD without system permission) or when Amap does not export an
 * {@code AppWidgetProvider} (e.g. factory S311 {@code AutoMap}), {@link #attach} returns
 * {@code false} cleanly so the caller stays on the AIDL Surface / placeholder path.
 */
final class NavAppWidgetHost {

    private static final String TAG = "CarDeck.NavWidget";
    private static final int HOST_ID = 0x43534F53; // "CarDeck"
    private static final String PREFS_NAME = "cardeck_nav_appwidget";
    private static final String KEY_WIDGET_ID = "amap_widget_id";
    private static final String KEY_PROVIDER_CLASS = "amap_provider_class";

    static final String PROVIDER_4X3 = "com.autonavi.autowidget.AutoWidgetProvider";
    static final String PROVIDER_2X3 = "com.autonavi.autowidget.AutoWidgetProviderTwoXThree";
    static final String ACTION_START_BACKGROUND = "AUTONAVI_START_BACKGROUND";
    static final String ACTION_AMAP_APPWIDGET_UPDATE = "com.autonavi.amapauto.APPWIDGET_UPDATE";

    private final Context mContext;
    private AppWidgetManager mManager;
    private AppWidgetHost mHost;
    private AppWidgetHostView mHostView;
    private View mAttachedRoot;
    private ComponentName mBoundProvider;
    private int mAppWidgetId = AppWidgetManager.INVALID_APPWIDGET_ID;
    private boolean mListening;
    private boolean mBackgroundKickSent;

    NavAppWidgetHost(Context context) {
        mContext = context;
    }

    /**
     * Checks whether an Amap {@code AppWidgetProvider} (4x3 or 2x3) is installed and available via
     * {@link AppWidgetManager}.
     */
    static AppWidgetProviderInfo findAmapProvider(Context context) {
        try {
            AppWidgetManager mgr = AppWidgetManager.getInstance(context);
            if (mgr == null) {
                return null;
            }
            List<AppWidgetProviderInfo> providers = mgr.getInstalledProviders();
            if (providers == null || providers.isEmpty()) {
                return null;
            }
            AppWidgetProviderInfo fallback2x3 = null;
            AppWidgetProviderInfo fallbackAny = null;
            for (AppWidgetProviderInfo info : providers) {
                if (info == null || info.provider == null) {
                    continue;
                }
                if (!CarPackages.NAVI_AMAP.equals(info.provider.getPackageName())) {
                    continue;
                }
                String cls = info.provider.getClassName();
                if (PROVIDER_4X3.equals(cls)) {
                    return info;
                }
                if (PROVIDER_2X3.equals(cls)) {
                    fallback2x3 = info;
                } else if (fallbackAny == null) {
                    fallbackAny = info;
                }
            }
            return fallback2x3 != null ? fallback2x3 : fallbackAny;
        } catch (Throwable t) {
            Log.w(TAG, "findAmapProvider failed: " + t);
            return null;
        }
    }

    /**
     * Binds (or reuses a persisted binding for) Amap's AppWidget and attaches its
     * {@link AppWidgetHostView} into {@code container}. Returns {@code true} if the widget view is
     * attached and listening.
     */
    boolean attach(ViewGroup container, int widthPx, int heightPx) {
        if (mHostView != null && mAttachedRoot != null && mAttachedRoot.getParent() == container) {
            ensureListening();
            updateSize(widthPx, heightPx);
            return true;
        }
        try {
            AppWidgetProviderInfo info = findAmapProvider(mContext);
            if (info == null) {
                Diag.data(mContext, "NAV.widget", "state=no_provider");
                return false;
            }
            AppWidgetManager mgr = AppWidgetManager.getInstance(mContext);
            if (mgr == null) {
                return false;
            }
            mManager = mgr;
            if (mHost == null) {
                mHost = new AppWidgetHost(mContext.getApplicationContext(), HOST_ID);
            }
            ensureListening();

            int widgetId = restoreBoundId(mgr, info.provider);
            if (widgetId == AppWidgetManager.INVALID_APPWIDGET_ID) {
                widgetId = mHost.allocateAppWidgetId();
                boolean bound = bindSilently(mgr, widgetId, info.provider);
                if (!bound) {
                    mHost.deleteAppWidgetId(widgetId);
                    Diag.data(mContext, "NAV.widget", "state=bind_denied provider="
                            + info.provider.flattenToShortString());
                    Log.w(TAG, "bindAppWidgetIdIfAllowed refused for " + info.provider);
                    return false;
                }
                persistBoundId(widgetId, info.provider);
            }

            mAppWidgetId = widgetId;
            mBoundProvider = info.provider;
            AppWidgetHostView view = mHost.createView(mContext, widgetId, info);
            if (view == null) {
                return false;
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
            updateSize(widthPx, heightPx);
            nudgeAmapWidget(true);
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
            return false;
        }
    }

    /** Updates the widget's size options when the host card finishes measuring/layout. */
    void updateSize(int widthPx, int heightPx) {
        if (mHostView == null || widthPx <= 0 || heightPx <= 0) {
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
            }
        } catch (Throwable t) {
            Log.w(TAG, "updateSize failed: " + t);
        }
    }

    /** Called when Home returns to foreground: ensure listener is active and nudge widget update. */
    void onResume() {
        if (mHostView == null) {
            return;
        }
        ensureListening();
        nudgeAmapWidget(false);
    }

    /** Stops listening and removes the hosted view; keeps the allocated id for reuse. */
    void detach(ViewGroup container) {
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
        return mBoundProvider == null ? "" : mBoundProvider.getShortClassName();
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
            if (mHost != null) {
                mHost.deleteAppWidgetId(savedId);
            }
            sp.edit().remove(KEY_WIDGET_ID).remove(KEY_PROVIDER_CLASS).apply();
        } catch (Throwable t) {
            Log.w(TAG, "restoreBoundId failed: " + t);
        }
        return AppWidgetManager.INVALID_APPWIDGET_ID;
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
     * Nudges Amap v9's {@code AutoStartupReceiver} (once per host lifecycle) and sends an explicit
     * widget update broadcast to the bound provider so it renders its layout immediately without
     * waiting for the user to open Amap first.
     */
    private void nudgeAmapWidget(boolean startBackground) {
        try {
            if (startBackground && !mBackgroundKickSent) {
                mBackgroundKickSent = true;
                Intent bg = new Intent(ACTION_START_BACKGROUND);
                bg.setPackage(CarPackages.NAVI_AMAP);
                mContext.sendBroadcast(bg);
            }
            if (mBoundProvider != null && mAppWidgetId != AppWidgetManager.INVALID_APPWIDGET_ID) {
                Intent update = new Intent(ACTION_AMAP_APPWIDGET_UPDATE);
                update.setComponent(mBoundProvider);
                update.putExtra(AppWidgetManager.EXTRA_APPWIDGET_IDS, new int[]{mAppWidgetId});
                mContext.sendBroadcast(update);
            }
        } catch (Throwable t) {
            Log.w(TAG, "nudgeAmapWidget failed: " + t);
        }
    }
}
