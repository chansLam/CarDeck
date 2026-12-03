package com.android.systemui.launcher.home;

import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.ServiceConnection;
import android.content.pm.ResolveInfo;
import android.database.ContentObserver;
import android.net.Uri;
import android.os.Binder;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.provider.Settings;
import android.util.Log;
import android.view.Surface;

import com.android.systemui.Diag;
import com.android.systemui.car.CarPackages;

/**
 * 高德地图画面源（导航卡）。
 *
 * <h3>协议（反编译查证，见计划文档 P23）</h3>
 * 宿主 <b>自己</b>持有 {@code SurfaceView}，把 {@code SurfaceHolder.getSurface()} 经 binder 交给高德，
 * 高德在自己进程里往这块 Surface 渲染。不涉及 {@code SurfaceControl}（API19 没有公开类，两版高德也都没用）；
 * {@code NaviWidgetSurfaceView} 是高德「窗口模式」自己 {@code WindowManager.addView} 的 SurfaceView，不对宿主开放；
 * {@code WidgetRemoteIntentService} 未在 manifest 声明（action FOO/BAZ 是模板代码），不可用。
 * <ul>
 *   <li>服务：{@code com.autonavi.amapauto/com.autonavi.amapauto.adapter.internal.widget.AutoSimilarWidgetService}，
 *       exported、无 permission，intent-filter action {@value #WIDGET_ACTION}（低版本 3.2.9 与 9.1 相同）。</li>
 *   <li>接口 {@value #DESCRIPTOR}：tx1 {@code addSurface(Surface,int)}、tx2 {@code removedSurface(Surface,int)}、
 *       tx3 {@code isMapRunning()}、tx4 {@code setWidgetStateControl(IAutoWidgetStateProvider)}、
 *       tx5 {@code dispatchTouchEvent(MotionEvent)}；<b>仅低版本</b>有 tx6
 *       {@code addSurfaceWithSize(Surface,w,h,type)}（内部 {@code WidgetConfig.a(w,h)} 设渲染尺寸后再 addSurface）。</li>
 *   <li>回调 {@value #PROVIDER_DESCRIPTOR}：低版本 tx2 = {@code notifyWidgetRenderReady}（tx1 未用到）；
 *       9.1 tx1 {@code onWidgetFirstFrameDrawn}、tx2 {@code onWidgetRenderPause}、tx3 {@code onReceiveWidgetOperateResult(int)}。</li>
 *   <li>尺寸变化：没有专门的 resize 调用 —— {@code surfaceChanged} 尺寸变了就 removedSurface + 重新 add（低版本带尺寸）。</li>
 *   <li>触摸：tx5 {@code dispatchTouchEvent(MotionEvent)}，高德转给 widget 地图 view
 *       （{@code mGMapview.addTouchEvent}），坐标须是 Surface 内坐标，由卡片换算后传入。</li>
 * </ul>
 * 版本判别：先发 tx6，{@code transact()} 返回 false（9.1 的 Stub 不认识）即切到 9.1 分支用 tx1。
 * 连接：{@code bindService(action + setPackage)}，{@value #BIND_TIMEOUT_MS} ms 内无回调即 unbind 标离线；
 * 服务断开 / binder 死亡后置离线并主动重连一次（设置或包变化时重置这次机会）。
 *
 * <h3>模拟 / 调试开关（Settings.System）</h3>
 * <ul>
 *   <li>{@value #KEY_SOURCE}：{@code auto}（默认：有高德就接 Surface，首帧/地图运行后才算在线，否则占位）、
 *       {@code surface}（只走真实通路，交出 Surface 即算在线、撤占位）、{@code placeholder}（强制占位底图，截图用）。</li>
 *   <li>{@value #KEY_SURFACE_TYPE}：addSurface 的 type/mode 参数，默认 0（低版本 3/4 是 Harman 大小卡专用值）。</li>
 * </ul>
 * 所有 binder / PackageManager 操作都在工作线程，异常一律吞掉降级为占位。
 */
final class NavSource {

    private static final String TAG = "CarDeck.Nav";

    static final String KEY_SOURCE = "cardeck_nav_source";
    static final String KEY_SURFACE_TYPE = "cardeck_nav_surface_type";
    static final String MODE_AUTO = "auto";
    static final String MODE_SURFACE = "surface";
    static final String MODE_WIDGET = "widget";
    static final String MODE_PLACEHOLDER = "placeholder";

    static final String WIDGET_SERVICE =
            "com.autonavi.amapauto.adapter.internal.widget.AutoSimilarWidgetService";
    static final String WIDGET_ACTION = "com.similar.widget.view.service";
    private static final String DESCRIPTOR =
            "com.autosimilarwidget.view.IAutoSimilarWidgetViewService";
    private static final String PROVIDER_DESCRIPTOR =
            "com.autosimilarwidget.view.IAutoWidgetStateProvider";

    private static final int TX_ADD_SURFACE = 1;
    private static final int TX_REMOVED_SURFACE = 2;
    private static final int TX_IS_MAP_RUNNING = 3;
    private static final int TX_SET_STATE_CONTROL = 4;
    private static final int TX_DISPATCH_TOUCH = 5;
    private static final int TX_ADD_SURFACE_WITH_SIZE = 6; // 仅低版本

    private static final long POLL_MS = 2000;
    /**
     * 高德 9.1 APK 超 130 MB，i.MX6 冷启动拉起进程实测常超过 5s（diag-1126.log p3677/p3530 两次在 5s 处
     * 触发 bind timeout，p5567 耗时 4.1s 才连上）；放宽到 15s 并在超时后按重试节奏继续尝试。
     */
    private static final long BIND_TIMEOUT_MS = 15000;
    /**
     * 高德 9.1 公众版（widgetType 3006 == 0）虽然导出了 AutoSimilarWidgetService，但内部多屏管理器
     * 不会为它创建 widgetExtScreen（10s 后内部超时丢弃）。投递 Surface 超过该时间仍无首帧且 isMapRunning=false、
     * 且系统存在高德 AppWidgetProvider 时，自动降级切换到标准 AppWidgetHost 渲染路线。
     */
    static final long V9_SURFACE_NO_FRAME_FALLBACK_MS = 11000;
    /**
     * 绑定被系统拒绝或超时后的重试节奏。华为 / 部分 ROM 的 iaware 会拦「第三方拉起别的应用的服务」，
     * {@code bindService} 直接返回 false；i.MX6 冷启动高德也可能超时。等高德启动完成或常驻后重试即可连上。
     */
    private static final long BIND_RETRY_MS = 5000;
    private static final int MAX_BIND_RETRIES = 6;

    /** 卡片渲染所需的全部状态。 */
    static final class Snapshot {
        final String mode;
        /** 卡片是否应挂 TextureView Surface（已 bind 高德 AIDL 服务且未切到 AppWidget 模式）。 */
        final boolean hostSurface;
        /** 卡片是否应挂标准 Android AppWidgetHostView（高德 9.1 公众版 AutoWidgetProvider）。 */
        final boolean hostAppWidget;
        /** 画面可用：撤掉占位底图。 */
        final boolean online;
        /** 高德已回报首帧 / 渲染就绪；false 时占位底图继续盖住 Surface，避免黑块。 */
        final boolean frameReady;
        /** null = 未判定；true = 原车低版本（tx6）；false = 9.1 分支。 */
        final Boolean legacy;
        final String detail;

        Snapshot(String mode, boolean hostSurface, boolean hostAppWidget, boolean online,
                boolean frameReady, Boolean legacy, String detail) {
            this.mode = mode;
            this.hostSurface = hostSurface;
            this.hostAppWidget = hostAppWidget;
            this.online = online;
            this.frameReady = frameReady;
            this.legacy = legacy;
            this.detail = detail;
        }
    }

    interface Listener {
        void onNavSnapshot(Snapshot snapshot);
    }

    private final Context mContext;
    private final Listener mListener;
    private final Handler mMain = new Handler(Looper.getMainLooper());
    private volatile Handler mWorker;
    private HandlerThread mThread;
    private ContentObserver mObserver;
    private BroadcastReceiver mPackageReceiver;
    private volatile boolean mRunning;

    // ---- 工作线程状态
    private String mMode = MODE_AUTO;
    private int mType;
    private boolean mInstalled;
    private boolean mHasAppWidgetProvider;
    private boolean mUseAppWidget;
    private ServiceConnection mConnection;
    private boolean mBound;
    private IBinder mService;
    private IBinder.DeathRecipient mDeath;
    private IBinder mProvider;
    private Boolean mLegacy;
    private Surface mSurface;
    private int mSurfaceW;
    private int mSurfaceH;
    private boolean mDelivered;
    private int mDeliveredW;
    private int mDeliveredH;
    private int mDeliveredType;
    private boolean mFrameReady;
    /** 兼容原车低版本在 deliverLocked 之前就立即通过 setWidgetStateControl 回调 renderReady 的竞态。 */
    private boolean mPendingFrameReady;
    private boolean mMapRunning;
    private String mDetail = "";
    /** 断开后的主动重连只做一次；refreshLocked（设置 / 包变化）时重置。 */
    private boolean mRetried;
    /** bindService 被系统拒绝 / 超时的重试次数，连接成功后归零。 */
    private int mBindRetries;
    private final Runnable mBindRetry = new Runnable() {
        @Override
        public void run() {
            if (mRunning) {
                refreshLocked();
            }
        }
    };
    private final Runnable mPoll = new Runnable() {
        @Override
        public void run() {
            pollLocked();
        }
    };
    private final Runnable mV9Fallback = new Runnable() {
        @Override
        public void run() {
            if (!mRunning || !mDelivered || mFrameReady || mMapRunning) {
                return;
            }
            if (Boolean.FALSE.equals(mLegacy) && MODE_AUTO.equals(mMode) && mHasAppWidgetProvider) {
                Log.i(TAG, "v9 AutoSimilarWidgetService produced no frame, falling back to AppWidget");
                removeSurfaceLocked();
                unbindLocked();
                mUseAppWidget = true;
                mDetail = "v9 appwidget fallback";
                publishLocked();
            }
        }
    };
    private final Runnable mBindTimeout = new Runnable() {
        @Override
        public void run() {
            if (mBound && mService == null) {
                Log.w(TAG, "bind timeout, unbinding");
                unbindLocked();
                scheduleBindRetryLocked("bind timeout");
                publishLocked();
            }
        }
    };

    NavSource(Context context, Listener listener) {
        mContext = context.getApplicationContext() != null
                ? context.getApplicationContext() : context;
        mListener = listener;
    }

    void start() {
        if (mRunning) {
            return;
        }
        mRunning = true;
        mThread = new HandlerThread("cardeck-nav", android.os.Process.THREAD_PRIORITY_BACKGROUND);
        mThread.start();
        final Handler worker = new Handler(mThread.getLooper());
        mWorker = worker;
        mObserver = new ContentObserver(worker) {
            @Override
            public void onChange(boolean selfChange) {
                refreshLocked();
            }
        };
        com.android.systemui.core.perf.MainThreadAndObservers.registerSystemObserversSafe(
                mContext, mObserver, KEY_SOURCE, KEY_SURFACE_TYPE);
        mPackageReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                Uri data = intent == null ? null : intent.getData();
                if (data != null && CarPackages.NAVI_AMAP.equals(data.getSchemeSpecificPart())) {
                    refreshLocked();
                }
            }
        };
        IntentFilter filter = new IntentFilter();
        filter.addAction(Intent.ACTION_PACKAGE_ADDED);
        filter.addAction(Intent.ACTION_PACKAGE_REMOVED);
        filter.addAction(Intent.ACTION_PACKAGE_REPLACED);
        filter.addAction(Intent.ACTION_PACKAGE_CHANGED);
        filter.addDataScheme("package");
        if (!com.android.systemui.core.perf.MainThreadAndObservers
                .registerReceiverSafe(mContext, mPackageReceiver, filter, worker)) {
            mPackageReceiver = null;
        }
        worker.post(new Runnable() {
            @Override
            public void run() {
                refreshLocked();
            }
        });
    }

    void stop() {
        if (!mRunning) {
            return;
        }
        mRunning = false;
        com.android.systemui.core.perf.MainThreadAndObservers
                .unregisterObserverSafe(mContext, mObserver);
        if (mPackageReceiver != null) {
            com.android.systemui.core.perf.MainThreadAndObservers
                    .unregisterReceiverSafe(mContext, mPackageReceiver);
            mPackageReceiver = null;
        }
        final HandlerThread thread = mThread;
        final Handler worker = mWorker;
        mWorker = null;
        mThread = null;
        if (worker != null) {
            worker.post(new Runnable() {
                @Override
                public void run() {
                    worker.removeCallbacks(mPoll);
                    worker.removeCallbacks(mBindRetry);
                    worker.removeCallbacks(mV9Fallback);
                    removeSurfaceLocked();
                    unbindLocked();
                    thread.quit();
                }
            });
        }
    }

    // ------------------------------------------------------------------ 卡片（主线程）调用

    /**
     * 桌面回到前台（或用户点过导航卡之后）再试一次绑定，顺带把重试额度清零：被 iaware 拦下的场景
     * 只要高德自己被打开过一次、进程常驻，同样的 bind 就能成功。
     */
    void refresh() {
        Handler worker = mWorker;
        if (worker == null) {
            return;
        }
        worker.post(new Runnable() {
            @Override
            public void run() {
                mBindRetries = 0;
                refreshLocked();
            }
        });
    }

    /** SurfaceHolder.Callback#surfaceChanged：首次创建后也一定会来一次，尺寸在这里拿。 */
    void surfaceChanged(final Surface surface, final int width, final int height) {
        post(new Runnable() {
            @Override
            public void run() {
                mSurface = surface;
                mSurfaceW = width;
                mSurfaceH = height;
                deliverLocked();
                publishLocked();
            }
        });
    }

    /** SurfaceHolder.Callback#surfaceDestroyed：通知高德停画。 */
    void surfaceDestroyed() {
        post(new Runnable() {
            @Override
            public void run() {
                removeSurfaceLocked();
                mSurface = null;
                mSurfaceW = 0;
                mSurfaceH = 0;
                publishLocked();
            }
        });
    }

    /**
     * 卡片触摸转发（tx5）。{@code event} 必须是调用方 {@code MotionEvent.obtain()} 出来、已换算到
     * Surface 内坐标的副本，所有权交给本类（发完即 recycle）。未交出 Surface 时直接丢弃。
     */
    void dispatchTouchEvent(final android.view.MotionEvent event) {
        if (event == null) {
            return;
        }
        Handler worker = mWorker;
        if (worker == null) {
            event.recycle();
            return;
        }
        worker.post(new Runnable() {
            @Override
            public void run() {
                try {
                    if (mService != null && mDelivered) {
                        transactTouchLocked(event);
                    }
                } finally {
                    event.recycle();
                }
            }
        });
    }

    private void post(Runnable r) {
        Handler worker = mWorker;
        if (worker != null) {
            worker.post(r);
        }
    }

    // ------------------------------------------------------------------ 工作线程

    /** 标准化模式名：支持 auto / surface / widget / placeholder，非法值回落到 auto。 */
    static String normalizeMode(String raw) {
        String mode = raw == null ? MODE_AUTO : raw.trim().toLowerCase();
        if (MODE_SURFACE.equals(mode) || MODE_WIDGET.equals(mode)
                || MODE_PLACEHOLDER.equals(mode)) {
            return mode;
        }
        return MODE_AUTO;
    }

    /**
     * 决定是否隐藏占位底图（露出真实画面）：
     * <ul>
     *   <li>{@code MODE_SURFACE}：交出 Surface 即撤占位（调试用）。</li>
     *   <li>{@code legacy == true}（原车 AutoMap）：{@code isMapRunning()} 为 true 或回调 renderReady
     *       即视为有画面——因为 {@code SimpleAidlWidgetProcessor} 直接往 Surface 刷帧，可能不触发 tx2 回调。</li>
     *   <li>{@code legacy == false}（9.1 分支）：只有收到首帧或 {@code isMapRunning()} 才算有画面。</li>
     * </ul>
     */
    static boolean shouldClearPlaceholder(String mode, boolean online, boolean frameReady,
            Boolean legacy) {
        if (!online) {
            return false;
        }
        if (MODE_SURFACE.equals(mode) || frameReady) {
            return true;
        }
        return Boolean.TRUE.equals(legacy);
    }

    /** 判别 IAutoWidgetStateProvider 回调是否表示画面已就绪。 */
    static boolean isProviderReadyEvent(Boolean legacy, int code, int arg) {
        if (Boolean.TRUE.equals(legacy)) {
            return code == 2; // AutoMap notifyWidgetRenderReady
        }
        if (Boolean.FALSE.equals(legacy)) {
            return code == 1 || (code == 3 && arg == 0); // 9.1 onWidgetFirstFrameDrawn / result=0
        }
        return code == 1 || code == 2;
    }

    /**
     * 宿主回调：AppWidgetHost 绑定失败（例如非系统签名环境无 BIND_APPWIDGET 权限）时，
     * 通知 NavSource 放弃 AppWidget 路径并退回 AIDL Surface / 占位路径。
     */
    void reportAppWidgetUnavailable() {
        post(new Runnable() {
            @Override
            public void run() {
                mHasAppWidgetProvider = false;
                if (mUseAppWidget) {
                    mUseAppWidget = false;
                    mDetail = "appwidget bind refused";
                    if (mInstalled && !MODE_PLACEHOLDER.equals(mMode) && !MODE_WIDGET.equals(mMode)
                            && !mBound) {
                        bindLocked();
                    }
                    publishLocked();
                }
            }
        });
    }

    private void refreshLocked() {
        try {
            ContentResolver cr = mContext.getContentResolver();
            mMode = normalizeMode(Settings.System.getString(cr, KEY_SOURCE));
            int type = 0;
            try {
                String raw = Settings.System.getString(cr, KEY_SURFACE_TYPE);
                if (raw != null) {
                    type = Integer.parseInt(raw.trim());
                }
            } catch (NumberFormatException ignored) {
                type = 0;
            }
            mType = type;
        } catch (Throwable t) {
            Log.w(TAG, "read settings failed: " + t);
        }

        mRetried = false;
        mInstalled = resolveService();
        mHasAppWidgetProvider = NavAppWidgetHost.findAmapProvider(mContext) != null;

        if (MODE_PLACEHOLDER.equals(mMode)) {
            mUseAppWidget = false;
            if (mBound) {
                removeSurfaceLocked();
                unbindLocked();
            }
            mDetail = "forced placeholder";
            publishLocked();
            return;
        }

        // 明确要求 widget 模式，或在 auto 模式下检测到高德导出了标准 AppWidgetProvider（9.1 公众版特征；
        // 原车 S311 AutoMap 的 manifest 不包含任何 AppWidgetProvider，只导出 AutoSimilarWidgetService）：
        // 优先走 AppWidgetHost 直接渲染高德 4x3/2x3 实时卡片，避开 9.1 公众版 AutoSimilarWidgetService
        // widgetExtScreen==null 的死等黑屏。若用户显式设 cardeck_nav_source=surface，仍走 AIDL Surface。
        boolean wantWidget = mHasAppWidgetProvider
                && (MODE_WIDGET.equals(mMode) || (MODE_AUTO.equals(mMode) && !mInstalled)
                || (MODE_AUTO.equals(mMode) && mUseAppWidget));
        // 若高德同时存在 AppWidgetProvider 与 AutoSimilarWidgetService（即 9.1 公众版），在 auto 模式下
        // 直接选用 AppWidget 路径；原车 AutoMap 无 AppWidgetProvider，自然走 AIDL Surface 路径。
        if (MODE_AUTO.equals(mMode) && mHasAppWidgetProvider) {
            wantWidget = true;
        }
        if (wantWidget) {
            if (mBound) {
                removeSurfaceLocked();
                unbindLocked();
            }
            mUseAppWidget = true;
            mDetail = "amap appwidget";
            publishLocked();
            return;
        }

        mUseAppWidget = false;
        boolean wantSurface = mInstalled && !MODE_WIDGET.equals(mMode);
        if (wantSurface && !mBound) {
            bindLocked();
        } else if (!wantSurface && mBound) {
            removeSurfaceLocked();
            unbindLocked();
        }
        if (!wantSurface) {
            mDetail = MODE_WIDGET.equals(mMode)
                    ? "amap appwidget absent"
                    : "amap widget service absent";
        } else if (mDelivered && mDeliveredType != mType) {
            deliverLocked(); // type 变化：重交一次
        }
        publishLocked();
        if (mDelivered && !isOnlineLocked()) {
            schedulePollLocked();
        }
    }

    private Intent serviceIntent() {
        // action + 包名（不写死类名）：两版高德都在 AutoSimilarWidgetService 上声明此 action。
        return new Intent(WIDGET_ACTION).setPackage(CarPackages.NAVI_AMAP);
    }

    private boolean resolveService() {
        try {
            ResolveInfo info = mContext.getPackageManager().resolveService(serviceIntent(), 0);
            return info != null && info.serviceInfo != null;
        } catch (Throwable t) {
            Log.w(TAG, "resolveService failed: " + t);
            return false;
        }
    }

    private void bindLocked() {
        final ServiceConnection connection = new ServiceConnection() {
            @Override
            public void onServiceConnected(ComponentName name, final IBinder service) {
                post(new Runnable() {
                    @Override
                    public void run() {
                        if (mConnection == this_()) {
                            onConnectedLocked(service);
                        }
                    }
                });
            }

            @Override
            public void onServiceDisconnected(ComponentName name) {
                post(new Runnable() {
                    @Override
                    public void run() {
                        if (mConnection == this_()) {
                            onLostLocked("service disconnected");
                        }
                    }
                });
            }

            private ServiceConnection this_() {
                return this;
            }
        };
        boolean ok = false;
        try {
            ok = mContext.bindService(serviceIntent(), connection, Context.BIND_AUTO_CREATE);
        } catch (Throwable t) {
            Log.w(TAG, "bindService failed: " + t);
        }
        if (ok) {
            mConnection = connection;
            mBound = true;
            mDetail = "binding";
            Log.i(TAG, "binding " + WIDGET_ACTION + " @" + CarPackages.NAVI_AMAP);
            Handler worker = mWorker;
            if (worker != null) {
                worker.removeCallbacks(mBindTimeout);
                worker.postDelayed(mBindTimeout, BIND_TIMEOUT_MS);
            }
        } else {
            try {
                mContext.unbindService(connection);
            } catch (Throwable ignored) {
                // never registered
            }
            scheduleBindRetryLocked("bindService refused");
        }
    }

    private void scheduleBindRetryLocked(String reason) {
        mDetail = reason;
        if (mBindRetries < MAX_BIND_RETRIES) {
            mBindRetries++;
            Handler worker = mWorker;
            if (worker != null) {
                worker.removeCallbacks(mBindRetry);
                worker.postDelayed(mBindRetry, BIND_RETRY_MS);
            }
            mDetail = reason + ", retry " + mBindRetries;
            Log.i(TAG, reason + ", retry " + mBindRetries + "/" + MAX_BIND_RETRIES);
        } else if (MODE_AUTO.equals(mMode) && mHasAppWidgetProvider) {
            Log.i(TAG, reason + " exhausted, falling back to AppWidget");
            mUseAppWidget = true;
            mDetail = "appwidget fallback after " + reason;
        }
    }

    private void unbindLocked() {
        Handler worker = mWorker;
        if (worker != null) {
            worker.removeCallbacks(mPoll);
            worker.removeCallbacks(mBindTimeout);
            worker.removeCallbacks(mV9Fallback);
        }
        clearServiceLocked();
        if (mConnection != null) {
            try {
                mContext.unbindService(mConnection);
            } catch (Throwable t) {
                Log.w(TAG, "unbindService failed: " + t);
            }
        }
        mConnection = null;
        mBound = false;
    }

    private void clearServiceLocked() {
        if (mService != null && mDeath != null) {
            try {
                mService.unlinkToDeath(mDeath, 0);
            } catch (Throwable ignored) {
                // already dead
            }
        }
        mService = null;
        mDeath = null;
        mDelivered = false;
        mFrameReady = false;
        mPendingFrameReady = false;
        mMapRunning = false;
    }

    private void onConnectedLocked(final IBinder service) {
        if (!mBound || service == null) {
            return;
        }
        Handler worker = mWorker;
        if (worker != null) {
            worker.removeCallbacks(mBindTimeout);
            worker.removeCallbacks(mBindRetry);
        }
        mBindRetries = 0;
        clearServiceLocked();
        mService = service;
        mLegacy = null; // 高德可能升级过，重连后重新判别
        mDeath = new IBinder.DeathRecipient() {
            @Override
            public void binderDied() {
                post(new Runnable() {
                    @Override
                    public void run() {
                        if (mService == service) {
                            onLostLocked("binder died");
                        }
                    }
                });
            }
        };
        try {
            service.linkToDeath(mDeath, 0);
        } catch (Throwable t) {
            Log.w(TAG, "linkToDeath failed: " + t);
            onLostLocked("binder dead on connect");
            return;
        }
        setStateControlLocked();
        mDetail = "connected";
        Log.i(TAG, "amap widget service connected");
        deliverLocked();
        publishLocked();
    }

    /**
     * 服务断开 / 进程死亡：先置离线（卡片回占位），再主动 unbind + bind 重连一次；
     * 重连成功后 onConnectedLocked 会重交 Surface。第二次再断就只置离线，等 BIND_AUTO_CREATE
     * 的系统重连或下一次设置 / 包变化。
     */
    private void onLostLocked(String why) {
        Log.w(TAG, "amap widget service lost: " + why);
        Handler worker = mWorker;
        if (worker != null) {
            worker.removeCallbacks(mPoll);
        }
        clearServiceLocked();
        mDetail = why;
        publishLocked();
        if (!mRetried && mBound && mRunning) {
            mRetried = true;
            Log.i(TAG, "reconnecting once after: " + why);
            unbindLocked();
            bindLocked();
            publishLocked();
        }
    }

    private void transactTouchLocked(android.view.MotionEvent event) {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESCRIPTOR);
            data.writeInt(1);
            event.writeToParcel(data, 0);
            if (mService.transact(TX_DISPATCH_TOUCH, data, reply, 0)) {
                reply.readException();
            }
        } catch (Throwable t) {
            Log.w(TAG, "dispatchTouchEvent tx5 failed: " + t);
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private void setStateControlLocked() {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESCRIPTOR);
            data.writeStrongBinder(providerBinder());
            if (mService.transact(TX_SET_STATE_CONTROL, data, reply, 0)) {
                reply.readException();
            }
        } catch (Throwable t) {
            Log.w(TAG, "setWidgetStateControl tx4 failed: " + t);
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private void deliverLocked() {
        Surface surface = mSurface;
        int w = mSurfaceW;
        int h = mSurfaceH;
        if (mService == null || surface == null || w <= 0 || h <= 0) {
            return;
        }
        try {
            if (!surface.isValid()) {
                return;
            }
        } catch (Throwable t) {
            return;
        }
        if (mDelivered) {
            if (mDeliveredW == w && mDeliveredH == h && mDeliveredType == mType) {
                return;
            }
            removeSurfaceLocked(); // 尺寸 / type 变化：先撤再交
        }
        int type = mType;
        boolean ok = false;
        try {
            if (mLegacy == null || mLegacy) {
                Boolean handled = transactSurface(TX_ADD_SURFACE_WITH_SIZE, surface, type, w, h);
                if (handled == null) {
                    mDetail = "addSurfaceWithSize failed";
                } else if (handled) {
                    mLegacy = Boolean.TRUE;
                    ok = true;
                } else {
                    mLegacy = Boolean.FALSE; // 9.1：tx6 不存在
                }
            }
            if (!ok && Boolean.FALSE.equals(mLegacy)) {
                Boolean handled = transactSurface(TX_ADD_SURFACE, surface, type, -1, -1);
                ok = handled != null && handled;
                if (!ok) {
                    mDetail = "addSurface failed";
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "deliver surface failed: " + t);
            ok = false;
        }
        if (ok) {
            mDelivered = true;
            mDeliveredW = w;
            mDeliveredH = h;
            mDeliveredType = type;
            mFrameReady = mPendingFrameReady;
            mPendingFrameReady = false;
            mMapRunning = queryMapRunningLocked();
            mDetail = (Boolean.TRUE.equals(mLegacy) ? "legacy" : "v9") + " surface " + w + "x" + h;
            Log.i(TAG, "surface delivered " + w + "x" + h + " type=" + type
                    + " legacy=" + mLegacy + " frameReady=" + mFrameReady
                    + " mapRunning=" + mMapRunning);
            Handler worker = mWorker;
            if (worker != null) {
                worker.removeCallbacks(mV9Fallback);
                if (Boolean.FALSE.equals(mLegacy) && !isOnlineLocked()
                        && MODE_AUTO.equals(mMode) && mHasAppWidgetProvider) {
                    worker.postDelayed(mV9Fallback, V9_SURFACE_NO_FRAME_FALLBACK_MS);
                }
            }
            if (!isOnlineLocked()) {
                schedulePollLocked();
            }
        }
    }

    /**
     * 写 {@code (Surface, ...)} 并 transact。返回 true = 对端处理；false = 对端不认识该 tx；
     * null = 失败（远端异常 / binder 死亡）。
     */
    private Boolean transactSurface(int code, Surface surface, int type, int w, int h) {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESCRIPTOR);
            data.writeInt(1);
            surface.writeToParcel(data, 0);
            if (code == TX_ADD_SURFACE_WITH_SIZE) {
                data.writeInt(w);
                data.writeInt(h);
            }
            data.writeInt(type);
            boolean handled = mService.transact(code, data, reply, 0);
            if (handled) {
                reply.readException();
            }
            return handled;
        } catch (Throwable t) {
            Log.w(TAG, "surface tx" + code + " failed: " + t);
            return null;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private void removeSurfaceLocked() {
        Handler worker = mWorker;
        if (worker != null) {
            worker.removeCallbacks(mPoll);
            worker.removeCallbacks(mV9Fallback);
        }
        if (!mDelivered) {
            return;
        }
        mDelivered = false;
        mFrameReady = false;
        mPendingFrameReady = false;
        mMapRunning = false;
        Surface surface = mSurface;
        if (mService == null || surface == null) {
            return;
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESCRIPTOR);
            data.writeInt(1);
            surface.writeToParcel(data, 0);
            data.writeInt(mDeliveredType);
            if (mService.transact(TX_REMOVED_SURFACE, data, reply, 0)) {
                reply.readException();
            }
            Log.i(TAG, "surface removed");
        } catch (Throwable t) {
            Log.w(TAG, "removedSurface tx2 failed: " + t);
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private boolean queryMapRunningLocked() {
        if (mService == null) {
            return false;
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESCRIPTOR);
            if (!mService.transact(TX_IS_MAP_RUNNING, data, reply, 0)) {
                return false;
            }
            reply.readException();
            return reply.readInt() != 0;
        } catch (Throwable t) {
            Log.w(TAG, "isMapRunning tx3 failed: " + t);
            return false;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private void schedulePollLocked() {
        Handler worker = mWorker;
        if (worker != null) {
            worker.removeCallbacks(mPoll);
            worker.postDelayed(mPoll, POLL_MS);
        }
    }

    private void pollLocked() {
        if (!mDelivered || isOnlineLocked()) {
            return;
        }
        Surface surface = mSurface;
        boolean valid = false;
        try {
            valid = surface != null && surface.isValid();
        } catch (Throwable ignored) {
            valid = false;
        }
        if (!valid) {
            mDelivered = false;
            mFrameReady = false;
            mMapRunning = false;
            mDetail = "surface invalid";
            publishLocked();
            return;
        }
        boolean running = queryMapRunningLocked();
        if (running != mMapRunning) {
            mMapRunning = running;
            publishLocked();
        }
        if (!isOnlineLocked()) {
            schedulePollLocked();
        }
    }

    private boolean isOnlineLocked() {
        if (mUseAppWidget) {
            return true;
        }
        if (mService == null || !mDelivered) {
            return false;
        }
        return MODE_SURFACE.equals(mMode) || mFrameReady || mMapRunning;
    }

    /** IAutoWidgetStateProvider 实现：两版 tx 含义不同，按 mLegacy 解释。 */
    private IBinder providerBinder() {
        if (mProvider == null) {
            mProvider = new Binder() {
                {
                    attachInterface(null, PROVIDER_DESCRIPTOR);
                }

                @Override
                protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
                    if (code < 1 || code > 3) {
                        try {
                            return super.onTransact(code, data, reply, flags);
                        } catch (Throwable t) {
                            return false;
                        }
                    }
                    int arg = 0;
                    try {
                        data.enforceInterface(PROVIDER_DESCRIPTOR);
                        if (code == 3 && data.dataAvail() >= 4) {
                            arg = data.readInt();
                        }
                    } catch (Throwable t) {
                        Log.w(TAG, "provider tx" + code + " parse failed: " + t);
                    }
                    final int c = code;
                    final int a = arg;
                    post(new Runnable() {
                        @Override
                        public void run() {
                            onProviderEventLocked(c, a);
                        }
                    });
                    if (reply != null) {
                        reply.writeNoException();
                    }
                    return true;
                }
            };
        }
        return mProvider;
    }

    private void onProviderEventLocked(int code, int arg) {
        boolean ready = isProviderReadyEvent(mLegacy, code, arg);
        Log.i(TAG, "provider tx" + code + " arg=" + arg + " legacy=" + mLegacy
                + " delivered=" + mDelivered + " ready=" + ready);
        if (ready) {
            if (!mDelivered) {
                // 原车 AutoMap 的 setWidgetStateControl 会在 addSurface 之前立刻回调
                // notifyWidgetRenderReady（且置 j=true 不再重发）；暂存该信号，等 deliverLocked 生效。
                mPendingFrameReady = true;
            } else if (!mFrameReady) {
                mFrameReady = true;
                Handler worker = mWorker;
                if (worker != null) {
                    worker.removeCallbacks(mV9Fallback);
                }
                publishLocked();
            }
        } else if (Boolean.FALSE.equals(mLegacy) && code == 2) {
            // 9.1 onWidgetRenderPause: the map is still loaded, it just has no new frame to push
            // (user idle / navigation pause). Keep frameReady so the last valid picture stays on
            // screen; only a disconnect / surface failure may bring the placeholder back.
            Log.i(TAG, "provider render pause, keeping last frame");
        }
    }

    private void publishLocked() {
        final Snapshot snapshot = new Snapshot(mMode, mBound && !mUseAppWidget, mUseAppWidget,
                isOnlineLocked(), mFrameReady, mLegacy, mDetail);
        Diag.data(mContext, "NAV.source", "mode=" + mMode + " bound=" + mBound
                + " widget=" + mUseAppWidget
                + " delivered=" + mDelivered + " frame=" + mFrameReady
                + " running=" + mMapRunning + " online=" + snapshot.online
                + " legacy=" + mLegacy + " detail=" + mDetail);
        mMain.post(new Runnable() {
            @Override
            public void run() {
                if (mRunning) {
                    mListener.onNavSnapshot(snapshot);
                }
            }
        });
    }
}
