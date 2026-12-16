package com.android.systemui.launcher.home;

import android.appwidget.AppWidgetProviderInfo;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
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
import com.android.systemui.ui.CarDeckSettings;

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
 *   <li>{@value #KEY_SOURCE}：{@code auto}（默认：有高德就接 Surface，首帧/地图运行后才算在线，否则占位；
 *       高德若没导出 AppWidgetProvider 且 Surface 无帧，则退到腾讯车机版的 AppWidget，再不行才占位）、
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
    /** 腾讯地图车机版跨屏：把 Surface 交给 {@link CarPackages#NAVI_TENCENT_WIDGET_SERVICE} 渲染实时地图。 */
    static final String MODE_SURFACE_TENCENT = "surface_tencent";
    static final String MODE_WIDGET = "widget";
    static final String MODE_PLACEHOLDER = "placeholder";

    static final String WIDGET_SERVICE =
            "com.autonavi.amapauto.adapter.internal.widget.AutoSimilarWidgetService";
    static final String WIDGET_ACTION = "com.similar.widget.view.service";
    private static final String DESCRIPTOR =
            "com.autosimilarwidget.view.IAutoSimilarWidgetViewService";
    private static final String PROVIDER_DESCRIPTOR =
            "com.autosimilarwidget.view.IAutoWidgetStateProvider";

    // ---- 腾讯车机版跨屏（反编译 3.1.0.50.release 查证）------------------------------------
    private static final String TENCENT_DESCRIPTOR =
            "com.tencent.wecarnavi.navisdk.business.widget.IMapAutoWidgetViewService";
    /** 触发腾讯地图初始化；它初始化完成后会广播 {@link #TENCENT_INIT_DONE}。 */
    static final String TENCENT_INIT_ACTION = "com.tencent.mapwidget.action.INIT_MAPAPP";
    static final String TENCENT_INIT_DONE = "com.tencent.mapwidget.action.INIT_FINISHED";
    /** 原厂 WT_Launcher 用它通知腾讯 AppWidget 重绘，不发这张卡基本不出图。 */
    static final String TENCENT_WIDGETS_SHOW_STATE =
            "com.android.launcherWT.intent.action.WIDGETS_SHOW_STATE";
    /** 腾讯跨屏的地图视图 id，服务端 detach 只用这个值（AppWidget 也占着 id=1，二者互斥）。 */
    private static final int TENCENT_VIEW_ID = 1;
    private static final int TENCENT_TX_ATTACH = 1;
    private static final int TENCENT_TX_DETACH = 2;
    private static final int TENCENT_TX_MAP_RUNNING = 3;
    private static final long TENCENT_INIT_RETRY_MS = 2000;
    /** 腾讯跨屏在线后按此节拍复查 isMapRunning（它没有状态回调）。 */
    private static final long TENCENT_WATCH_MS = 3000;
    /**
     * 腾讯地图引擎冷启动在 i.MX6 上很慢（现场首次要一两分钟才出画面）。前 24 次（约 48s）按
     * {@link #TENCENT_INIT_RETRY_MS} 催；之后改成 {@link #TENCENT_WAIT_RETRY_MS} 慢速等，最多再等
     * {@link #TENCENT_WAIT_MAX} 轮（约 5min）。等不到才退卡片——它的卡片本来就没有实时画面，
     * 早退不如等着。
     */
    private static final int TENCENT_INIT_MAX_RETRIES = 24;
    private static final long TENCENT_WAIT_RETRY_MS = 10000;
    private static final int TENCENT_WAIT_MAX = 30;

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
    static final long V9_SURFACE_NO_FRAME_FALLBACK_MS = 45000;
    /**
     * 高德跨屏交了 Surface 却迟迟不出首帧：服务端内部 startRender 会被 「撤/交间隔 < 1s」 的去抖
     * （c(5)/c(6)）或启动早期的一次异常吞掉，之后不会再自己重来。这里隔 {@value #AMAP_RESET_GAP_MS}
     * 做一次「撤 Surface → 1.2s 后重交」的复位，最多 {@value #AMAP_RESET_MAX} 次。
     */
    private static final long AMAP_RESET_GAP_MS = 8000;
    private static final long AMAP_RESET_REDELIVER_MS = 1200;
    private static final int AMAP_RESET_MAX = 4;
    /** 「先出卡片、后台探测跨屏」的探测窗口：这么长时间没首帧就认定这台车不给跨屏。 */
    private static final long PROBE_TIMEOUT_MS = 60000;
    private static final String PREFS_PROBE = "cardeck_nav_probe";
    private static final String KEY_AMAP_PROBE_FAILED_VER = "amap_probe_failed_ver";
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
        /** 这一帧该挂哪家的卡片：amap / tencent（跟随后端，不跟设置里的首选）。 */
        final String providerPref;
        final String detail;

        Snapshot(String mode, boolean hostSurface, boolean hostAppWidget, boolean online,
                boolean frameReady, Boolean legacy, String providerPref, String detail) {
            this.mode = mode;
            this.hostSurface = hostSurface;
            this.hostAppWidget = hostAppWidget;
            this.online = online;
            this.frameReady = frameReady;
            this.legacy = legacy;
            this.providerPref = providerPref;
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
    private BroadcastReceiver mSettingReceiver;
    private volatile boolean mRunning;
    private volatile boolean mPaused;

    // ---- 工作线程状态
    /** 当前实际使用的导航后端：默认高德，没装高德（或用户选腾讯）时走腾讯。 */
    static final int BACKEND_AMAP = 0;
    static final int BACKEND_TENCENT = 1;
    private int mBackend = BACKEND_AMAP;

    private boolean isTencentBackend() {
        return mBackend == BACKEND_TENCENT;
    }

    private String mMode = MODE_AUTO;
    /** 上一次读到的 (cardeck_nav_source|cardeck_nav_provider)：变化时清掉兜底标记。 */
    private String mLastRouteKey;
    private int mType;
    private boolean mInstalled;
    private boolean mHasAppWidgetProvider;
    /** Package that actually exports the AppWidget we would bind (Amap or Tencent), or null. */
    private String mProviderPackage;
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
    /** 腾讯跨屏：已催 INIT_MAPAPP 的次数，连不上就退卡片。 */
    private int mTencentInitRetries;
    /** 腾讯跨屏：快速重试用完后的慢速等待轮数（每轮 10s，最多 {@link #TENCENT_WAIT_MAX} 轮）。 */
    private int mTencentWaitRounds;
    /** bindService 被系统拒绝 / 超时的重试次数，连接成功后归零。 */
    private int mBindRetries;
    /** 高德跨屏「撤→重交」复位次数，首帧到达 / 重连 / 换后端时归零。 */
    private int mAmapResets;
    /**
     * 高德已确认跨屏可用（出过首帧）。false 时走「先出卡片、后台探测跨屏」；true 后直接用 Surface，
     * 不再挂 AppWidget。
     */
    private boolean mAmapPromoted;
    /**
     * 当前已安装版本的高德已确认跨屏探测失败（例如 9.1 公众版 widgetType=0）：
     * 停留在纯 AppWidget，不再于每次回桌面或重启后重复 bindService / 挂 TextureView 探测。
     */
    private boolean mAmapProbeExhausted;
    private final Runnable mProbeTimeout = new Runnable() {
        @Override
        public void run() {
            if (!mRunning || isTencentBackend() || mAmapPromoted || mFrameReady || !mUseAppWidget) {
                return;
            }
            // 卡片还在、跨屏一直没首帧：停掉探测并按高德版本记住，避免回桌面/重启反复折腾。
            Log.i(TAG, "surface probe timed out, keeping appwidget");
            Diag.data(mContext, "NAV.amap.probe", "result=timeout");
            mAmapProbeExhausted = true;
            persistAmapProbeFailureLocked();
            removeSurfaceLocked();
            unbindLocked();
            mDetail = "appwidget (surface probe timed out)";
            publishLocked();
        }
    };
    private final Runnable mAmapReset = new Runnable() {
        @Override
        public void run() {
            if (!mRunning || isTencentBackend() || !mDelivered || mFrameReady || mMapRunning) {
                return;
            }
            if (mAmapResets >= AMAP_RESET_MAX) {
                mDetail = "no frame after " + mAmapResets + " resets";
                publishLocked();
                return;
            }
            mAmapResets++;
            Log.i(TAG, "no first frame, reset surface " + mAmapResets + "/" + AMAP_RESET_MAX);
            Diag.data(mContext, "NAV.amap.reset", "n=" + mAmapResets);
            removeSurfaceLocked();
            mDetail = "reset surface " + mAmapResets;
            Handler worker = mWorker;
            if (worker != null) {
                worker.removeCallbacks(mAmapRedeliver);
                worker.postDelayed(mAmapRedeliver, AMAP_RESET_REDELIVER_MS);
            }
            publishLocked();
        }
    };
    private final Runnable mAmapRedeliver = new Runnable() {
        @Override
        public void run() {
            if (!mRunning || isTencentBackend()) {
                return;
            }
            deliverLocked();
            publishLocked();
        }
    };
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
            if (Boolean.FALSE.equals(mLegacy) && (MODE_AUTO.equals(mMode) || MODE_SURFACE.equals(mMode))
                    && mHasAppWidgetProvider) {
                Log.i(TAG, "v9 AutoSimilarWidgetService produced no frame, falling back to AppWidget");
                if (MODE_AUTO.equals(mMode)) {
                    mAmapProbeExhausted = true;
                    persistAmapProbeFailureLocked();
                }
                removeSurfaceLocked();
                unbindLocked();
                mUseAppWidget = true;
                mDetail = "v9 appwidget fallback";
                publishLocked();
            }
        }
    };
    private final Runnable mTencentInit = new Runnable() {
        @Override
        public void run() {
            if (!mRunning || !isTencentBackend()) {
                return;
            }
            deliverLocked();
            publishLocked();
        }
    };
    /**
     * 腾讯跨屏没有“首帧/暂停”回调，只能自己按节拍查 isMapRunning。地图被关掉时保留 Surface
     * （腾讯的 map view 还在，重新打开导航就会继续往同一 Surface 刷帧），只把卡片切回占位；
     * 之后走 pollLocked 每 2s 复查，地图一回来就自动恢复在线。
     */
    private final Runnable mTencentWatch = new Runnable() {
        @Override
        public void run() {
            if (!mRunning || mPaused || !isTencentBackend() || !mDelivered) {
                return;
            }
            boolean running = queryTencentMapRunningLocked();
            if (running != mMapRunning) {
                mMapRunning = running;
                publishLocked();
            }
            Handler worker = mWorker;
            if (!running) {
                Log.i(TAG, "tencent map stopped, keeping surface for resume");
                schedulePollLocked();
                return;
            }
            if (worker != null && !mPaused) {
                worker.postDelayed(this, TENCENT_WATCH_MS);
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
                mContext, mObserver, KEY_SOURCE, KEY_SURFACE_TYPE,
                CarDeckSettings.KEY_NAV_PROVIDER);
        mPackageReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                Uri data = intent == null ? null : intent.getData();
                if (data == null) {
                    return;
                }
                String pkg = data.getSchemeSpecificPart();
                if (CarPackages.NAVI_AMAP.equals(pkg)) {
                    mAmapPromoted = false;
                    mAmapProbeExhausted = false;
                    clearAmapProbeFailureLocked();
                    refreshLocked();
                } else if (CarPackages.NAVI_TENCENT.equals(pkg)) {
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
        // 设置页改「导航卡数据源」时立即重选路（不依赖 Settings.System 观察者是否能收到）。 */
        if (mSettingReceiver == null) {
            mSettingReceiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    String action = intent == null ? null : intent.getAction();
                    if (TENCENT_INIT_DONE.equals(action)) {
                        // 腾讯地图刚初始化完，立刻重试 attach（不等下一次重试节拍）。
                        post(new Runnable() {
                            @Override
                            public void run() {
                                if (!mRunning || !isTencentBackend()) {
                                    return;
                                }
                                mTencentInitRetries = 0;
                                mTencentWaitRounds = 0;
                                deliverLocked();
                                publishLocked();
                            }
                        });
                        return;
                    }
                    refresh();
                }
            };
            IntentFilter settingFilter = new IntentFilter(
                    com.android.systemui.CarDeckActions.ACTION_NAV_SOURCE_CHANGED);
            settingFilter.addAction(TENCENT_INIT_DONE);
            if (!com.android.systemui.core.perf.MainThreadAndObservers
                    .registerReceiverSafe(mContext, mSettingReceiver, settingFilter, worker)) {
                mSettingReceiver = null;
            }
        }
        worker.post(new Runnable() {
            @Override
            public void run() {
                refreshLocked();
            }
        });
    }

    /** @return true when the worker will release the current surface after the remove transaction. */
    boolean stop() {
        if (!mRunning) {
            return false;
        }
        mRunning = false;
        com.android.systemui.core.perf.MainThreadAndObservers
                .unregisterObserverSafe(mContext, mObserver);
        if (mPackageReceiver != null) {
            com.android.systemui.core.perf.MainThreadAndObservers
                    .unregisterReceiverSafe(mContext, mPackageReceiver);
            mPackageReceiver = null;
        }
        if (mSettingReceiver != null) {
            com.android.systemui.core.perf.MainThreadAndObservers
                    .unregisterReceiverSafe(mContext, mSettingReceiver);
            mSettingReceiver = null;
        }
        final HandlerThread thread = mThread;
        final Handler worker = mWorker;
        mWorker = null;
        mThread = null;
        if (worker == null) {
            return false;
        }
        worker.removeCallbacksAndMessages(null);
        worker.post(new Runnable() {
            @Override
            public void run() {
                Surface surface = mSurface;
                removeSurfaceLocked();
                mSurface = null;
                releaseSurface(surface);
                unbindLocked();
                thread.quit();
            }
        });
        return true;
    }

    void setPaused(boolean paused) {
        if (mPaused == paused) {
            return;
        }
        mPaused = paused;
        final Handler worker = mWorker;
        if (worker == null || !mRunning) {
            return;
        }
        if (paused) {
            worker.post(new Runnable() {
                @Override
                public void run() {
                    worker.removeCallbacks(mPoll);
                    worker.removeCallbacks(mTencentWatch);
                    worker.removeCallbacks(mBindRetry);
                    worker.removeCallbacks(mAmapReset);
                    worker.removeCallbacks(mAmapRedeliver);
                    worker.removeCallbacks(mTencentInit);
                    worker.removeCallbacks(mProbeTimeout);
                    worker.removeCallbacks(mV9Fallback);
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

    /**
     * 桌面重新回到前台：腾讯跨屏重新 attach 一次。腾讯不回调首帧，桌面被后台化后它的地图视图
     * 可能已经 detach 或暂停，重挂一次能让服务端重走 surfaceCreated/surfaceChanged，画面不必等
     * 下一轮 watch/poll 才回来。
     */
    void onDesktopResume() {
        Handler worker = mWorker;
        if (worker == null) {
            return;
        }
        worker.post(new Runnable() {
            @Override
            public void run() {
                if (!mRunning || !isTencentBackend() || !mDelivered) {
                    if (mRunning && !isTencentBackend() && mUseAppWidget && !mBound
                            && mAmapProbeExhausted) {
                        // 高德已确认纯 AppWidget 模式：回到桌面不再重扫 PM / 重启探测 / 重发快照。
                        return;
                    }
                    if (mRunning && mDelivered && !isOnlineLocked()) {
                        // 高德：回到前台还没画面，撤一次再重交，别等下一轮 8s 复位。
                        Log.i(TAG, "amap still blank on desktop resume, reset surface");
                        removeSurfaceLocked();
                        Handler worker = mWorker;
                        if (worker != null) {
                            worker.removeCallbacks(mAmapRedeliver);
                            worker.postDelayed(mAmapRedeliver, AMAP_RESET_REDELIVER_MS);
                        }
                    }
                    mBindRetries = 0;
                    refreshLocked();
                    return;
                }
                Surface surface = mSurface;
                if (surface != null) {
                    try {
                        if (surface.isValid()) {
                            transactTencentDetach(surface);
                            mDelivered = false;
                        }
                    } catch (Throwable ignored) {
                        mDelivered = false;
                    }
                }
                mTencentInitRetries = 0;
                mTencentWaitRounds = 0;
                deliverLocked();
                publishLocked();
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

    /**
     * SurfaceHolder.Callback#surfaceDestroyed：先通知高德停画，再在同一线程释放 Surface。
     *
     * @return {@code true} when a live worker accepted ownership of releasing the Surface
     */
    boolean surfaceDestroyed() {
        Handler worker = mWorker;
        if (worker == null || !mRunning) {
            return false;
        }
        return worker.post(new Runnable() {
            @Override
            public void run() {
                Surface surface = mSurface;
                removeSurfaceLocked();
                mSurface = null;
                mSurfaceW = 0;
                mSurfaceH = 0;
                releaseSurface(surface);
                publishLocked();
            }
        });
    }

    /**
     * Drops a surface the card no longer shows. The release happens on the worker after the
     * remove transaction, so the main thread never frees a Surface still being parcelled.
     *
     * @return false when this source is already stopped and the caller must release {@code surface}
     */
    boolean retireSurface(final Surface surface) {
        Handler worker = mWorker;
        if (worker == null || surface == null) {
            return false;
        }
        worker.post(new Runnable() {
            @Override
            public void run() {
                if (mSurface == surface) {
                    removeSurfaceLocked();
                    mSurface = null;
                }
                releaseSurface(surface);
            }
        });
        return true;
    }

    private static void releaseSurface(Surface surface) {
        if (surface == null) {
            return;
        }
        try {
            surface.release();
        } catch (Throwable ignored) {
            // already released
        }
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

    /** 标准化模式名：支持 auto / surface / surface_tencent / widget / placeholder，非法值回落到 auto。 */
    static String normalizeMode(String raw) {
        String mode = raw == null ? MODE_AUTO : raw.trim().toLowerCase();
        if (MODE_SURFACE.equals(mode) || MODE_SURFACE_TENCENT.equals(mode)
                || MODE_WIDGET.equals(mode) || MODE_PLACEHOLDER.equals(mode)) {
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
        if (MODE_SURFACE.equals(mode) || MODE_SURFACE_TENCENT.equals(mode) || frameReady) {
            return true;
        }
        return Boolean.TRUE.equals(legacy);
    }

    /**
     * 选后端：默认高德；设了腾讯或旧配置明确指腾讯时选腾讯。首选那家在这台车上既没有跨屏服务
     * 也没有卡片时，改用另一家；两家都没有则仍留在高德（占位提示更直观）。
     */
    static int chooseBackend(String providerPref, String rawMode,
            boolean amapUsable, boolean tencentUsable) {
        int preferred = (CarDeckSettings.NAV_PROVIDER_TENCENT.equals(providerPref)
                || MODE_SURFACE_TENCENT.equals(rawMode)) ? BACKEND_TENCENT : BACKEND_AMAP;
        if (preferred == BACKEND_TENCENT && !tencentUsable && amapUsable) {
            return BACKEND_AMAP;
        }
        if (preferred == BACKEND_AMAP && !amapUsable && tencentUsable) {
            return BACKEND_TENCENT;
        }
        return preferred;
    }

    /**
     * 判断高德是否需要在后台探测跨屏服务。仅在 auto 模式、存在跨屏服务且尚未确认不支持时探测一次；
     * 一旦该版本高德探测超时或显式选了 widget / surface / placeholder，均不再后台探测。
     */
    static boolean shouldProbeAmapSurface(String rawMode, boolean hasAppWidget,
            boolean serviceInstalled, boolean promoted, boolean probeExhausted) {
        if (MODE_WIDGET.equals(rawMode) || MODE_PLACEHOLDER.equals(rawMode)
                || MODE_SURFACE.equals(rawMode)) {
            return false;
        }
        return hasAppWidget && serviceInstalled && !promoted && !probeExhausted;
    }

    /** 校验持久化的跨屏探测失败标记是否仍对应当前安装的高德版本。 */
    static boolean isProbeFailureValid(String savedStamp, String currentStamp) {
        return savedStamp != null && !savedStamp.isEmpty() && savedStamp.equals(currentStamp);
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
        String rawSource = null;
        String rawMode = MODE_AUTO;
        try {
            ContentResolver cr = mContext.getContentResolver();
            rawSource = CarDeckSettings.getString(mContext, CarDeckSettings.KEY_NAV_SOURCE);
            rawMode = normalizeMode(rawSource);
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

        String providerPref = CarDeckSettings.getNavProvider(mContext);
        // 用户换过数据源 / 换过导航应用：清掉上一次的兜底状态，让新路线重新起一遍。
        String routeKey = (rawSource == null ? "" : rawSource) + "|" + providerPref;
        if (mLastRouteKey != null && !mLastRouteKey.equals(routeKey)) {
            mUseAppWidget = false;
            mTencentInitRetries = 0;
            mTencentWaitRounds = 0;
            mAmapResets = 0;
            if (MODE_SURFACE.equals(rawMode)) {
                mAmapProbeExhausted = false;
            }
        }
        mLastRouteKey = routeKey;

        mRetried = false;
        boolean amapService = resolveService(amapIntent());
        boolean tencentService = resolveService(tencentIntent());
        AppWidgetProviderInfo amapWidget =
                NavAppWidgetHost.findProvider(mContext, CarDeckSettings.NAV_PROVIDER_AMAP);
        AppWidgetProviderInfo tencentWidget =
                NavAppWidgetHost.findProvider(mContext, CarDeckSettings.NAV_PROVIDER_TENCENT);

        // 默认高德；高德既没有跨屏服务、也没有卡片时才切腾讯。设置里选腾讯则反过来。
        boolean amapUsable = amapService || amapWidget != null;
        boolean tencentUsable = tencentService || tencentWidget != null;
        int nextBackend = chooseBackend(providerPref, rawMode, amapUsable, tencentUsable);
        if (nextBackend != mBackend && mBound) {
            // Unbind the previous backend BEFORE switching mBackend so removeSurfaceLocked()
            // and unbindLocked() talk to the old service with its matching AIDL descriptor.
            removeSurfaceLocked();
            unbindLocked();
        }
        mBackend = nextBackend;
        mInstalled = mBackend == BACKEND_TENCENT ? tencentService : amapService;
        AppWidgetProviderInfo provider = mBackend == BACKEND_TENCENT ? tencentWidget : amapWidget;
        mHasAppWidgetProvider = provider != null;
        mProviderPackage = provider == null ? null : provider.provider.getPackageName();
        boolean amapProvider = CarPackages.NAVI_AMAP.equals(mProviderPackage);

        if (MODE_PLACEHOLDER.equals(rawMode)) {
            mMode = MODE_PLACEHOLDER;
            mUseAppWidget = false;
            if (mBound) {
                removeSurfaceLocked();
                unbindLocked();
            }
            mDetail = "forced placeholder";
            publishLocked();
            return;
        }

        // 默认路线是跨屏（实时画面）；跨屏服务不在，或上次已判定画不出来（mUseAppWidget），才用卡片。
        // 高德沿用 auto 的判定（等首帧 / 原车 legacy 直接算就绪），9.1 画不出来时由 mV9Fallback 退卡片。
        mMode = isTencentBackend() ? MODE_SURFACE_TENCENT : MODE_AUTO;

        // 高德：先把卡片挂出来（立刻有画面），跨屏仅对未探测过的新版本后台探测一次。
        // 真出首帧就换实时 Surface；探测不到（9.1 公众版 widgetType=0）按版本号记住，
        // 后续回桌面与重启直接走纯 AppWidget，不再反复 bindService / 挂 TextureView 抢资源。
        if (!isTencentBackend() && mHasAppWidgetProvider && mInstalled && !mAmapPromoted
                && !MODE_SURFACE.equals(rawMode)) {
            boolean probeExhausted = mAmapProbeExhausted || isAmapProbeFailedForInstalledVersionLocked();
            if (probeExhausted) {
                mAmapProbeExhausted = true;
            }
            if (!shouldProbeAmapSurface(rawMode, mHasAppWidgetProvider, mInstalled,
                    mAmapPromoted, probeExhausted)) {
                mUseAppWidget = true;
                mMode = MODE_WIDGET;
                if (mBound) {
                    removeSurfaceLocked();
                    unbindLocked();
                }
                mDetail = probeExhausted ? "amap appwidget (surface unsupported)" : "amap appwidget";
                publishLocked();
                return;
            }
            mUseAppWidget = true;
            mMode = MODE_WIDGET;
            if (!mBound) {
                bindLocked();
                Handler worker = mWorker;
                if (worker != null) {
                    worker.removeCallbacks(mProbeTimeout);
                    worker.postDelayed(mProbeTimeout, PROBE_TIMEOUT_MS);
                }
            }
            mDetail = mBound ? "appwidget, probing surface" : "appwidget";
            publishLocked();
            return;
        }

        boolean wantSurface = !MODE_WIDGET.equals(rawMode) && !mUseAppWidget && mInstalled;
        if (!wantSurface && mHasAppWidgetProvider) {
            if (mBound) {
                removeSurfaceLocked();
                unbindLocked();
            }
            mUseAppWidget = true;
            mMode = MODE_WIDGET;
            mDetail = (amapProvider ? "amap" : "tencent") + " appwidget";
            publishLocked();
            return;
        }

        mUseAppWidget = false;
        if (wantSurface && !mBound) {
            bindLocked();
        } else if (!wantSurface && mBound) {
            removeSurfaceLocked();
            unbindLocked();
        }
        if (!wantSurface) {
            mDetail = (isTencentBackend() ? "tencent" : "amap") + " widget service absent";
        } else if (mDelivered && (isTencentBackend()
                ? (mDeliveredW != mSurfaceW || mDeliveredH != mSurfaceH)
                : (mDeliveredType != mType))) {
            deliverLocked(); // 尺寸 / type 变化：重交一次
        }
        publishLocked();
        if (mDelivered && !isOnlineLocked()) {
            schedulePollLocked();
        }
    }

    private Intent amapIntent() {
        // action + 包名（不写死类名）：两版高德都在 AutoSimilarWidgetService 上声明此 action。
        return new Intent(WIDGET_ACTION).setPackage(CarPackages.NAVI_AMAP);
    }

    private Intent tencentIntent() {
        return new Intent(CarPackages.NAVI_TENCENT_WIDGET_ACTION)
                .setPackage(CarPackages.NAVI_TENCENT);
    }

    private Intent serviceIntent() {
        return isTencentBackend() ? tencentIntent() : amapIntent();
    }

    private boolean resolveService(Intent intent) {
        try {
            ResolveInfo info = mContext.getPackageManager().resolveService(intent, 0);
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
            Log.i(TAG, "binding " + serviceIntent().getAction()
                    + " @" + serviceIntent().getPackage());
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
        } else if (mHasAppWidgetProvider) {
            // 同一家的跨屏服务始终绑不上：退回它自己的卡片，别一直空等。
            Log.i(TAG, reason + " exhausted, falling back to AppWidget");
            mUseAppWidget = true;
            if (MODE_SURFACE_TENCENT.equals(mMode)) {
                mMode = MODE_WIDGET;
            }
            mDetail = "appwidget fallback after " + reason;
        }
    }

    private void unbindLocked() {
        Handler worker = mWorker;
        if (worker != null) {
            worker.removeCallbacks(mPoll);
            worker.removeCallbacks(mBindTimeout);
            worker.removeCallbacks(mV9Fallback);
            worker.removeCallbacks(mProbeTimeout);
            worker.removeCallbacks(mAmapReset);
            worker.removeCallbacks(mAmapRedeliver);
            worker.removeCallbacks(mTencentInit);
            worker.removeCallbacks(mTencentWatch);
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
        mAmapResets = 0;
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
        if (isTencentBackend()) {
            // 腾讯的接口没有状态回调通道（只有 attach/detach/isMapRunning），跳过高德的 tx4。
            mDetail = "connected";
            Log.i(TAG, "tencent widget service connected");
            deliverLocked();
            publishLocked();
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
        if (isTencentBackend()) {
            return; // 腾讯跨屏没有触摸透传接口
        }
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
        if (isTencentBackend()) {
            deliverTencentLocked();
            return;
        }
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
                worker.removeCallbacks(mAmapReset);
                worker.removeCallbacks(mAmapRedeliver);
                // 跨屏（或后台探测）还没首帧：先等 45s，期间每 8s 复位一次。
                boolean amapWaiting = !mFrameReady && !Boolean.TRUE.equals(mLegacy)
                        && (mUseAppWidget || MODE_AUTO.equals(mMode) || MODE_SURFACE.equals(mMode));
                if (amapWaiting) {
                    if (!mUseAppWidget && mHasAppWidgetProvider) {
                        worker.postDelayed(mV9Fallback, V9_SURFACE_NO_FRAME_FALLBACK_MS);
                    }
                    if (mAmapResets < AMAP_RESET_MAX) {
                        worker.postDelayed(mAmapReset, AMAP_RESET_GAP_MS);
                    }
                }
            }
            if (mFrameReady) {
                mAmapResets = 0;
                promoteAmapProbeLocked();
            } else {
                schedulePollLocked();
            }
        }
    }

    /**
     * 腾讯跨屏交付：服务端 attach 前置条件是 {@code isMapRunning()}（地图引擎已初始化）。
     * 未初始化时先发 {@value #TENCENT_INIT_ACTION} 催它起来，等 {@value #TENCENT_INIT_DONE} 或按
     * {@value #TENCENT_INIT_RETRY_MS} 节奏重查；超过 {@value #TENCENT_INIT_MAX_RETRIES} 次仍不行就退卡片。
     */
    private void deliverTencentLocked() {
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
        Handler worker = mWorker;
        if (mDelivered) {
            if (mDeliveredW == w && mDeliveredH == h) {
                return;
            }
            removeSurfaceLocked();
        }
        if (!queryMapRunningLocked()) {
            if (mTencentInitRetries >= TENCENT_INIT_MAX_RETRIES) {
                mTencentInitRetries = 0;
                if (mTencentWaitRounds < TENCENT_WAIT_MAX) {
                    mTencentWaitRounds++;
                    mDetail = "tencent waiting for map " + mTencentWaitRounds + "/" + TENCENT_WAIT_MAX;
                    if (worker != null) {
                        worker.removeCallbacks(mTencentInit);
                        worker.postDelayed(mTencentInit, TENCENT_WAIT_RETRY_MS);
                    }
                    publishLocked();
                    return;
                }
                mDetail = "tencent map still not running, appwidget fallback";
                Log.w(TAG, mDetail);
                if (worker != null) {
                    worker.removeCallbacks(mTencentInit);
                    worker.removeCallbacks(mTencentWatch);
                }
                if (mHasAppWidgetProvider) {
                    unsubscribeTencentLocked();
                    mUseAppWidget = true;
                    mDetail = "tencent appwidget (map idle)";
                    publishLocked();
                } else {
                    publishLocked();
                }
                return;
            }
            mTencentInitRetries++;
            sendTencentInit();
            mDetail = "tencent init " + mTencentInitRetries + "/" + TENCENT_INIT_MAX_RETRIES;
            if (worker != null) {
                worker.removeCallbacks(mTencentInit);
                worker.postDelayed(mTencentInit, TENCENT_INIT_RETRY_MS);
            }
            publishLocked();
            return;
        }
        boolean ok = transactTencentAttach(surface, w, h);
        if (!ok) {
            mDetail = "tencent attach failed";
            Log.w(TAG, mDetail);
            if (worker != null) {
                worker.removeCallbacks(mTencentInit);
                worker.postDelayed(mTencentInit, TENCENT_INIT_RETRY_MS);
            }
            return;
        }
        mTencentInitRetries = 0;
        mTencentWaitRounds = 0;
        mDelivered = true;
        mDeliveredW = w;
        mDeliveredH = h;
        mDeliveredType = TENCENT_VIEW_ID;
        mMapRunning = true;
        mDetail = "tencent surface " + w + "x" + h;
        Log.i(TAG, "tencent surface attached " + w + "x" + h);
        if (worker != null) {
            worker.removeCallbacks(mTencentInit);
            worker.removeCallbacks(mTencentWatch);
            worker.postDelayed(mTencentWatch, TENCENT_WATCH_MS);
        }
        Diag.data(mContext, "NAV.tencent.attach", "size=" + w + "x" + h);
        publishLocked();
    }

    /** 催腾讯初始化（它只在自进程里响应，所以必须 setPackage）。 */
    private void sendTencentInit() {
        try {
            Intent intent = new Intent(TENCENT_INIT_ACTION).setPackage(CarPackages.NAVI_TENCENT);
            mContext.sendBroadcast(intent);
            Diag.data(mContext, "NAV.tencent.init", "sent=true try=" + mTencentInitRetries);
        } catch (Throwable t) {
            Log.w(TAG, "send INIT_MAPAPP failed: " + t);
        }
    }

    /** attach(Surface,w,h,type)：type 服务端只打日志，固定 1。 */
    private boolean transactTencentAttach(Surface surface, int w, int h) {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(TENCENT_DESCRIPTOR);
            data.writeInt(1);
            surface.writeToParcel(data, 0);
            data.writeInt(w);
            data.writeInt(h);
            data.writeInt(TENCENT_VIEW_ID);
            if (!mService.transact(TENCENT_TX_ATTACH, data, reply, 0)) {
                return false;
            }
            reply.readException();
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "tencent attach tx1 failed: " + t);
            return false;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    /** detach(Surface,viewId)：服务端忽略 surface 参数，只用 viewId。 */
    private void transactTencentDetach(Surface surface) {
        if (mService == null) {
            return;
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(TENCENT_DESCRIPTOR);
            data.writeInt(1);
            surface.writeToParcel(data, 0);
            data.writeInt(TENCENT_VIEW_ID);
            if (mService.transact(TENCENT_TX_DETACH, data, reply, 0)) {
                reply.readException();
            }
            Log.i(TAG, "tencent surface detached");
        } catch (Throwable t) {
            Log.w(TAG, "tencent detach tx2 failed: " + t);
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private boolean queryTencentMapRunningLocked() {
        if (mService == null) {
            return false;
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(TENCENT_DESCRIPTOR);
            if (!mService.transact(TENCENT_TX_MAP_RUNNING, data, reply, 0)) {
                return false;
            }
            reply.readException();
            return reply.readInt() != 0;
        } catch (Throwable t) {
            Log.w(TAG, "tencent isMapRunning tx3 failed: " + t);
            return false;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private void unsubscribeTencentLocked() {
        if (mBound) {
            unbindLocked();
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
            worker.removeCallbacks(mProbeTimeout);
            worker.removeCallbacks(mAmapReset);
            worker.removeCallbacks(mAmapRedeliver);
            worker.removeCallbacks(mTencentInit);
            worker.removeCallbacks(mTencentWatch);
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
        if (isTencentBackend()) {
            mTencentInitRetries = 0;
            mTencentWaitRounds = 0;
            transactTencentDetach(surface);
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
        if (isTencentBackend()) {
            return queryTencentMapRunningLocked();
        }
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
        if (worker != null && mRunning && !mPaused) {
            worker.removeCallbacks(mPoll);
            worker.postDelayed(mPoll, POLL_MS);
        }
    }

    private void pollLocked() {
        if (!mRunning || mPaused || !mDelivered || isOnlineLocked()) {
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
        if (isTencentBackend() && running) {
            // 腾讯地图重新起来：换回复查节拍（poll 只负责“停掉→占位”这一段）。
            Handler worker = mWorker;
            if (worker != null) {
                worker.removeCallbacks(mTencentWatch);
                worker.postDelayed(mTencentWatch, TENCENT_WATCH_MS);
            }
            return;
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
        if (isTencentBackend()) {
            // 腾讯没有 render-ready 回调，attach 成功即视为在渲染；地图停掉才算离线。
            return mMapRunning;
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
                promoteAmapProbeLocked();
                publishLocked();
            }
        } else if (Boolean.FALSE.equals(mLegacy) && code == 2) {
            // 9.1 onWidgetRenderPause: the map is still loaded, it just has no new frame to push
            // (user idle / navigation pause). Keep frameReady so the last valid picture stays on
            // screen; only a disconnect / surface failure may bring the placeholder back.
            Log.i(TAG, "provider render pause, keeping last frame");
        }
    }

    /**
     * 后台探测到首帧：撤掉 AppWidget，换成实时 Surface。之后这台车一直走跨屏，不再先挂卡片。
     */
    private void promoteAmapProbeLocked() {
        if (isTencentBackend() || mAmapPromoted || !mUseAppWidget || !mHasAppWidgetProvider) {
            return;
        }
        Log.i(TAG, "amap surface probe succeeded, switch appwidget -> surface");
        Diag.data(mContext, "NAV.amap.probe", "result=live");
        mAmapPromoted = true;
        mAmapProbeExhausted = false;
        clearAmapProbeFailureLocked();
        mUseAppWidget = false;
        mMode = MODE_AUTO;
        Handler worker = mWorker;
        if (worker != null) {
            worker.removeCallbacks(mProbeTimeout);
            worker.removeCallbacks(mV9Fallback);
            worker.removeCallbacks(mAmapReset);
        }
        mAmapResets = 0;
        mDetail = "surface promoted " + mSurfaceW + "x" + mSurfaceH;
    }

    private void publishLocked() {
        final Snapshot snapshot = new Snapshot(mMode, mBound, mUseAppWidget,
                isOnlineLocked(), mFrameReady, mLegacy,
                isTencentBackend()
                        ? CarDeckSettings.NAV_PROVIDER_TENCENT : CarDeckSettings.NAV_PROVIDER_AMAP,
                mDetail);
        Diag.data(mContext, "NAV.source", "mode=" + mMode + " bound=" + mBound
                + " backend=" + (isTencentBackend() ? "tencent" : "amap")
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

    private String currentAmapVersionStampLocked() {
        try {
            PackageInfo info = mContext.getPackageManager().getPackageInfo(CarPackages.NAVI_AMAP, 0);
            if (info == null) {
                return null;
            }
            return info.versionCode + ":" + info.lastUpdateTime;
        } catch (Throwable t) {
            return null;
        }
    }

    private boolean isAmapProbeFailedForInstalledVersionLocked() {
        String current = currentAmapVersionStampLocked();
        if (current == null) {
            return false;
        }
        try {
            SharedPreferences sp = mContext.getSharedPreferences(PREFS_PROBE, Context.MODE_PRIVATE);
            String saved = sp.getString(KEY_AMAP_PROBE_FAILED_VER, null);
            return isProbeFailureValid(saved, current);
        } catch (Throwable t) {
            return false;
        }
    }

    private void persistAmapProbeFailureLocked() {
        String current = currentAmapVersionStampLocked();
        if (current == null) {
            return;
        }
        try {
            mContext.getSharedPreferences(PREFS_PROBE, Context.MODE_PRIVATE)
                    .edit()
                    .putString(KEY_AMAP_PROBE_FAILED_VER, current)
                    .apply();
        } catch (Throwable t) {
            Log.w(TAG, "persistAmapProbeFailure failed: " + t);
        }
    }

    private void clearAmapProbeFailureLocked() {
        try {
            mContext.getSharedPreferences(PREFS_PROBE, Context.MODE_PRIVATE)
                    .edit()
                    .remove(KEY_AMAP_PROBE_FAILED_VER)
                    .apply();
        } catch (Throwable t) {
            Log.w(TAG, "clearAmapProbeFailure failed: " + t);
        }
    }
}
