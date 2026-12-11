package com.android.systemui;


import android.app.Notification;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.res.Configuration;
import android.database.ContentObserver;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.LayerDrawable;
import android.net.Uri;
import android.media.AudioManager;
import android.os.Binder;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.WindowManager;

import com.android.systemui.bridge.StatusBarBridge;
import com.android.systemui.bridge.WindowTypes;
import com.android.systemui.carplay.host.CoagentAcBridge;
import com.android.systemui.gesture.GestureNavigation;
import com.android.systemui.gesture.ThreeFingerScreenshot;
import com.android.systemui.screenshot.ScreenshotTaker;
import com.android.systemui.notification.NotificationRecord;
import com.android.systemui.notification.NotificationStack;
import com.android.systemui.perf.CarDeckBgPool;
import com.android.systemui.perf.MemoryBudgetMonitor;
import com.android.systemui.statusbar.phone.AcHudPolicy;
import com.android.systemui.statusbar.phone.AcSignalBridge;
import com.android.systemui.statusbar.phone.AirConditionPanel;
import com.android.systemui.statusbar.phone.BrightnessHud;
import com.android.systemui.statusbar.phone.CanLightHeightBridge;
import com.android.systemui.statusbar.phone.CarStatusBar;
import com.android.systemui.statusbar.phone.HudMetrics;
import com.android.systemui.statusbar.phone.OptionLightPanel;
import com.android.systemui.statusbar.phone.PlateGate;
import com.android.systemui.statusbar.phone.SmartVentilatePanel;
import com.android.systemui.statusbar.phone.PhoneStatusBarView;
import com.android.systemui.statusbar.phone.DropDownMenuView;
import com.android.systemui.statusbar.phone.HeadUnitVolumeBridge;
import com.android.systemui.statusbar.phone.SettingVolumeContract;
import com.android.systemui.statusbar.phone.SettingsPanelView;
import com.android.systemui.statusbar.phone.UnitConfig;
import com.android.systemui.statusbar.phone.WTVolumePanel;
import com.android.systemui.statusbar.policy.HeadsUpNotificationView;
import com.android.systemui.ui.CarDeckTheme;


/**
 * Hosts the SystemUI overlay windows.
 *
 * <p>The navigation rail is not a {@code TYPE_NAVIGATION_BAR} window: the launcher owns
 * {@code DesktopRailView}, so {@code PhoneWindowManager} reserves zero navigation inset.
 * A status-bar strip is added only while the desktop is not the foreground activity, so it
 * does not cover the launcher's own cluster. The pull-down shade, HUDs and heads-up banner stay
 * here. Edge gesture strips live in the launcher process.
 */
public class SystemUIService extends Service implements PhoneStatusBarView.PanelGestureListener {
    private static final String TAG = "CarDeck.SystemUIService";
    private static final long PANEL_TIMEOUT_MS = 8000L;
    /** Drop-down panel command, used by the desktop process (the bar exists only outside HOME). */
    public static final String ACTION_PANEL = CarDeckActions.ACTION_PANEL;
    public static final String EXTRA_PANEL_SHOW = CarDeckActions.EXTRA_PANEL_SHOW;
    /**
     * Package-scoped broadcast notifying the {@code :launcher} process that {@code cardeck_nav_rail}
     * changed, supplementing its own {@code Settings.System} observer.
     */
    public static final String ACTION_RAIL_CHANGED = CarDeckActions.ACTION_RAIL_CHANGED;
    public static final String EXTRA_RAIL_ENABLED = CarDeckActions.EXTRA_RAIL_ENABLED;
    /**
     * Demo hooks used on the emulator where the CAN / incall bridges are missing: post a sample
     * notification, pop the volume HUD, etc. {@code --es what notify|volume}.
     */
    public static final String ACTION_DEMO = "com.android.systemui.cardeck.action.DEMO";
    public static final String EXTRA_DEMO_WHAT = "what";
    /**
     * Volume step requested by the desktop when a hardware / steering-wheel volume key arrives.
     * The desktop consumes the key so the platform's own volume dialog never appears; this
     * command applies the step and pops our HUD instead. {@code --ei dir 1|-1|0}.
     */
    public static final String ACTION_VOLUME = CarDeckActions.ACTION_VOLUME;
    public static final String EXTRA_VOLUME_DIR = CarDeckActions.EXTRA_VOLUME_DIR;
    /** Steering-wheel / hardware keys are broadcast by the MCU, not delivered as KeyEvents. */
    private static final String ACTION_SWC_KEY = "com.coagent.intent.action.KEY_CHANGED";
    private static final String ACTION_SWC_KEY_TEST =
            "com.coagent.intent.action.KEY_CHANGED_TEST_MODE";
    private static final String ACTION_SWC_C3 = "android.intent.action.C3_HARDKEY";
    private static final String ACTION_SWC_OKL = "com.okl.android.MCU_KEY_IND_ACTION";
    private static final String ACTION_SWC_ADAYO = "com.adayo.android.MCU_KEY_IND_ACTION";
    private static final String ACTION_SWC_NWD = "com.nwd.action.ACTION_KEY_VALUE";
    private static final String ACTION_SWC_CLICK = "IKeyClick.KEY_CLICK";
    private static final String ACTION_SWC_SPD = "com.spd.system.key";
    private static final String EXTRA_SWC_CODE = "Key_code";
    private static final String EXTRA_SWC_STATE = "Key_state";

    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private DropDownMenuView mSettingsPanel;
    private boolean mPanelVisible;

    private boolean mVendorBridgesAttached;
    private boolean mCoreLogged;
    private long mCoreInitMs = -1L;

    private boolean mWindowDiagScheduled;
    private final Runnable mWindowDiagRunnable = new Runnable() {
        @Override
        public void run() {
            try {
                boolean home = isHomeForeground();
                android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
                Diag.section(SystemUIService.this, "WINDOWS (SystemUIService)");
                Diag.write(SystemUIService.this, "navRail=none-window"
                        + " windowPresent=false"
                        + " home_foreground=" + (home ? 1 : 0)
                        + " navRailEnabled=" + isNavRailEnabled()
                        + " display metrics=" + dm.widthPixels + "x" + dm.heightPixels);
                Diag.write(SystemUIService.this, "cardeck_nav_rail="
                        + Settings.System.getInt(getContentResolver(), "cardeck_nav_rail", 1)
                        + " cardeck_home_foreground=" + (home ? 1 : 0));
            } catch (Throwable t) {
                CarDeckApplication.note(SystemUIService.this, "window diag failed " + t);
            }
        }
    };

    private final Runnable mPanelTimeout = new Runnable() {
        @Override
        public void run() {
            hideSettingsPanel();
        }
    };
    private final Runnable mHideSettingsCommit = new Runnable() {
        @Override
        public void run() {
            DropDownMenuView panel = mSettingsPanel;
            if (!mPanelVisible && panel != null) {
                panel.setVisibility(View.GONE);
                panel.setAlpha(1f);
                panel.setTranslationY(0f);
            }
        }
    };

    private WindowManager mWindowManager;
    private ColorDrawable mShadeScrimDrawable;
    private volatile boolean mDestroyed;
    /** Emits {@code RAIL.nonhome} once on the first non-HOME reconciliation to confirm inset = 0. */
    private boolean mNonHomeDiagLogged;
    private HeadsUpNotificationView mHeadsUpView;
    private ContentObserver mVolumeObserver;
    private BroadcastReceiver mVolumeReceiver;
    private BroadcastReceiver mProtocolReceiver;
    private volatile IBinder mSettingService;
    private volatile IBinder mSettingCallback;
    private volatile IBinder.DeathRecipient mSettingDeathRecipient;
    private static final long VOLUME_CALLBACK_RETRY_MS = 1000L;
    private boolean mVolumeCallbackRetryScheduled;
    private final Runnable mVolumeCallbackRetry = new Runnable() {
        @Override
        public void run() {
            mVolumeCallbackRetryScheduled = false;
            if (!mDestroyed) {
                attachCoagentSettingVolumeCallback();
            }
        }
    };
    private ContentObserver mCarHudObserver;
    private ContentObserver mNavModeObserver;
    private ThreeFingerScreenshot mThreeFingerScreenshot;
    private ContentObserver mThreeFingerObserver;
    private BroadcastReceiver mSwcVolumeReceiver;
    private AirConditionPanel mAirConditionPanel;
    private final NotificationStack.Listener mNotificationListener =
            new NotificationStack.Listener() {
                @Override
                public void onNotificationsChanged(NotificationRecord added,
                                                  NotificationRecord removed) {
                    if (added != null) {
                        showHeadsUp(added);
                    } else if (removed != null && mHeadsUpView != null
                            && removed == mHeadsUpView.getRecord()) {
                        mHeadsUpView.hide();
                    }
                }
            };

    /** Lightweight self-healing watchdog interval (30s, never < 10s). */
    static final long WATCHDOG_INTERVAL_MS = 30_000L;
    /** Factory HUD silence window after boot: {@code WTVolumePanel.mIsValidated} is 2000 ms. */
    private static final long HUD_READY_DELAY_MS = 2000L;
    private boolean mWatchdogScheduled;
    private boolean mWatchdogRebuildFailed;
    private final Runnable mWatchdogRunnable = new Runnable() {
        @Override
        public void run() {
            try {
                runWatchdogCheck();
            } catch (Throwable t) {
                Log.w(TAG, "watchdog check failed: " + t);
            } finally {
                if (mWatchdogScheduled) {
                    mHandler.postDelayed(this, WATCHDOG_INTERVAL_MS);
                }
            }
        }
    };

    private void runWatchdogCheck() {
        boolean panelDetached = mSettingsPanel != null && mSettingsPanel.getParent() == null;
        if (!panelDetached) {
            mWatchdogRebuildFailed = false;
            return;
        }
        if (mWatchdogRebuildFailed) {
            // One-shot failure guard: avoid tight rebuild failure spam.
            return;
        }
        boolean rebuiltAny = false;
        boolean failedAny = false;
        if (panelDetached) {
            Log.w(TAG, "watchdog: settings panel detached, resetting anchor");
            try {
                detachQuietly(mSettingsPanel);
                mSettingsPanel = null;
                mPanelVisible = false;
                rebuiltAny = true;
            } catch (Throwable t) {
                failedAny = true;
                Log.w(TAG, "watchdog: reset settings panel failed: " + t);
            }
        }
        try {
            reconcileRailState(false);
        } catch (Throwable t) {
            Log.w(TAG, "watchdog: reconcileRailState failed: " + t);
        }
        if (failedAny) {
            mWatchdogRebuildFailed = true;
            CarDeckApplication.note(this, "SystemUIService watchdog rebuild failed (paused)");
        } else if (rebuiltAny) {
            CarDeckApplication.note(this, "SystemUIService watchdog rebuilt missing overlays");
        }
    }

    @Override
    public void onCreate() {
        // Install process-level crash log handler as the very first statement so any startup crash
        // in SystemUI is captured to getExternalFilesDir(null)/systemui-crash.log.
        ProcessCrashLog.install(this, ProcessCrashLog.FILE_SYSTEMUI);
        long createStartMs = SystemClock.uptimeMillis();
        super.onCreate();
        mDestroyed = false;
        logStartupPhase("super", SystemClock.uptimeMillis() - createStartMs);
        CarDeckApplication.clearMultiDexBlockedMarkerOnSystemUiAlive();
        Log.i(CarDeckApplication.TAG, "SystemUIService onCreate multidex="
                + CarDeckApplication.getLastMultiDexSource());
        CarDeckApplication.note(this, "SystemUIService onCreate multidex="
                + CarDeckApplication.getLastMultiDexSource());
        try {
            long phaseStartMs = SystemClock.uptimeMillis();
            StatusBarBridge.init(this);
            logStartupPhase("status_bridge", SystemClock.uptimeMillis() - phaseStartMs);
        } catch (Throwable t) {
            Log.w(TAG, "StatusBarBridge.init failed: " + t);
        }
        try {
            long phaseStartMs = SystemClock.uptimeMillis();
            mWindowManager = (WindowManager) getSystemService(WINDOW_SERVICE);
            logStartupPhase("window_manager", SystemClock.uptimeMillis() - phaseStartMs);
        } catch (Throwable t) {
            Log.w(TAG, "getSystemService(WINDOW_SERVICE) failed: " + t);
        }
        try {
            long phaseStartMs = SystemClock.uptimeMillis();
            NotificationStack.get().addListener(mNotificationListener);
            logStartupPhase("notification_listener", SystemClock.uptimeMillis() - phaseStartMs);
        } catch (Throwable t) {
            Log.w(TAG, "NotificationStack.addListener failed: " + t);
        }
        logStartupPhase("on_create_total", SystemClock.uptimeMillis() - createStartMs);
        try {
            sendBroadcast(new Intent(CarDeckActions.ACTION_SYSTEMUI_READY)
                    .setPackage(getPackageName()));
        } catch (Throwable t) {
            Log.w(TAG, "SystemUI ready broadcast failed: " + t);
        }
    }

    private void logStartupPhase(String name, long elapsedMs) {
        long value = Math.max(0L, elapsedMs);
        Log.i(CarDeckApplication.TAG, "PERF.systemui.phase." + name + "=" + value + "ms");
        Diag.data(this, "PERF.systemui.phase." + name, String.valueOf(value));
        CarDeckApplication.note(this, "SystemUIService phase " + name + " (" + value + "ms)");
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        try {
            super.onConfigurationChanged(newConfig);
            // Day/night swap: token values live in values-night, so the bar and nav windows have to
            // re-inflate to pick up the new palette (inflated views keep their resolved colours).
            Log.i(CarDeckApplication.TAG, "config changed uiMode="
                    + (newConfig != null ? (newConfig.uiMode & Configuration.UI_MODE_NIGHT_MASK) : -1));
            hideSettingsPanel();
            detachHeadsUp();
            reconcileRailState(false);
        } catch (Throwable t) {
            Log.w(TAG, "onConfigurationChanged failed: " + t);
        }
    }

    /** Lazily attaches vehicle bridges (volume/AC/HUD/SWC/3-finger) on first demand (2.3). */
    private void ensureVendorBridgesAttached(String trigger) {
        if (mVendorBridgesAttached) {
            return;
        }
        mVendorBridgesAttached = true;
        long t = SystemClock.uptimeMillis();
        try {
            attachSwcVolume();
        } catch (Throwable tr) {
            Log.w(TAG, "attachSwcVolume failed", tr);
        }
        try {
            attachVolumeObserver();
        } catch (Throwable tr) {
            Log.w(TAG, "attachVolumeObserver failed", tr);
        }
        try {
            attachCarHudObservers();
        } catch (Throwable tr) {
            Log.w(TAG, "attachCarHudObservers failed", tr);
        }
        try {
            attachAirConditionPanel();
        } catch (Throwable tr) {
            Log.w(TAG, "attachAirConditionPanel failed", tr);
        }
        try {
            attachThreeFingerScreenshot();
        } catch (Throwable tr) {
            Log.w(TAG, "attachThreeFingerScreenshot failed", tr);
        }
        UnitConfig.prefetchAsync(this);
        Log.i(TAG, "SystemUIService vendor bridges attached on-demand trigger=" + trigger
                + " ms=" + (SystemClock.uptimeMillis() - t));
        CarDeckApplication.note(this, "SystemUIService vendor bridges attached on-demand (" + trigger + ")");
    }

    /** Exposed for unit tests to verify vehicle bridges stay dormant during cold core init. */
    public boolean areVendorBridgesAttachedForTest() {
        return mVendorBridgesAttached;
    }

    /** Exposed for unit tests to verify PERF.systemui.core measurement. */
    public long getCoreInitMsForTest() {
        return mCoreInitMs;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_DEMO.equals(intent.getAction())) {
            ensureCoreNavAndGestures();
            ensureVendorBridgesAttached("demo");
            String what = intent.getStringExtra(EXTRA_DEMO_WHAT);
            if ("notify".equals(what)) {
                postDemoNotification();
            } else if ("volume".equals(what)) {
                WTVolumePanel.getInstance(this).showForDebug();
            } else if ("air".equals(what)) {
                AirConditionPanel.getInstance(this).showForDebug();
            } else if ("brightness".equals(what)) {
                PlateGate.showOnly(PlateGate.BRIGHTNESS);
                BrightnessHud.getInstance(this).showForDebug();
            } else if ("light".equals(what)) {
                PlateGate.showOnly(PlateGate.LIGHT);
                OptionLightPanel.getInstance(this).showForDebug();
            } else if ("ventilate".equals(what)) {
                PlateGate.showOnly(PlateGate.VENTILATE);
                SmartVentilatePanel.getInstance(this).showForDebug();
            } else if ("home".equals(what)) {
                // Field diagnostic: re-run the HOME takeover without rebooting, and report what
                // the platform resolves for the home key afterwards.
                boolean ok = com.android.systemui.car.HomeRole.takeOver(this);
                android.util.Log.i(TAG, "demo HomeRole.takeOver ok=" + ok);
            }
            return START_STICKY;
        }
        if (intent != null && ACTION_VOLUME.equals(intent.getAction())) {
            ensureCoreNavAndGestures();
            ensureVendorBridgesAttached("volume");
            applyVolumeStep(intent.getIntExtra(EXTRA_VOLUME_DIR, 0), "service");
            return START_STICKY;
        }
        if (intent != null && ACTION_PANEL.equals(intent.getAction())) {
            ensureCoreNavAndGestures();
            // The desktop hides our status bar window, so it owns the pull-down gesture and asks
            // for the shade through this command instead of touching a 30 px strip of its own.
            if (intent.getBooleanExtra(EXTRA_PANEL_SHOW, true)) {
                ensureVendorBridgesAttached("panel");
                showSettingsPanel();
            } else {
                hideSettingsPanel();
            }
            return START_STICKY;
        }
        // Application and boot recovery can both start the same live service. Its observers
        // already track settings and foreground changes, and the watchdog repairs lost windows.
        if (mCoreLogged) {
            return START_STICKY;
        }
        long t0 = SystemClock.uptimeMillis();
        // Core path ONLY: status/notification bridge, nav mode observer, gesture nav.
        // Vehicle/vendor bridges (AC, CAN HUD, coagent volume callback, SWC, 3-finger mirror)
        // stay dormant until first panel open, volume key, or demo command (2.3).
        ensureCoreNavAndGestures();
        logStartupPhase("core_nav_gestures", SystemClock.uptimeMillis() - t0);
        // Volume is the one vendor path that must be live before the first key event.  The
        // desktop may hand the key to the MCU source, which only reports through coagent.settings
        // and never sends ACTION_VOLUME back to this service.
        try {
            attachVolumeObserver();
        } catch (Throwable t) {
            Log.w(TAG, "attach volume bridge during core init failed", t);
        }
        CarDeckApplication.note(this, "SystemUIService navRail none-window reconciled +"
                + (SystemClock.uptimeMillis() - t0));
        long coreMs = Math.max(0L, SystemClock.uptimeMillis() - t0);
        mCoreInitMs = coreMs;
        if (!mCoreLogged) {
            mCoreLogged = true;
            Log.i(TAG, "PERF.systemui.core=" + coreMs);
            Diag.data(this, "PERF.systemui.core", String.valueOf(coreMs));
            // Secondary telemetry only: a failure here (e.g. a class that needs a JNI library or a
            // desugared API unavailable in degraded primary-dex mode) must never take the core
            // SystemUI down with it. The field handset reported FATAL
            // NoClassDefFoundError: j$.util.DesugarCollections raised from this exact call.
            try {
                MemoryBudgetMonitor.checkAsync(this, MemoryBudgetMonitor.MODULE_SYSTEMUI, 2500L);
            } catch (Throwable t) {
                Log.w(TAG, "memory budget telemetry unavailable: " + t);
                CarDeckApplication.note(this, "SystemUIService memory telemetry skipped " + t);
            }
        }
        CarDeckApplication.note(this, "SystemUIService core UI up (" + coreMs + "ms)");
        if (!mWindowDiagScheduled) {
            mWindowDiagScheduled = true;
            mHandler.postDelayed(mWindowDiagRunnable, WINDOW_DIAG_DELAY_MS);
        }
        if (!mWatchdogScheduled) {
            mWatchdogScheduled = true;
            mWatchdogRebuildFailed = false;
            mHandler.postDelayed(mWatchdogRunnable, WATCHDOG_INTERVAL_MS);
        }
        // Factory {@code mIsValidated = true} 2000 ms after the HUD is built: no volume/AC plate
        // may pop during boot. The same delay now guards every panel that honours AcHudPolicy.
        mHandler.postDelayed(mReadyRunnable, HUD_READY_DELAY_MS);
        return START_STICKY;
    }

    private final Runnable mReadyRunnable = new Runnable() {
        @Override
        public void run() {
            try {
                AcHudPolicy.markReady(SystemUIService.this);
            } catch (Throwable t) {
                Log.w(TAG, "markReady failed: " + t);
            }
        }
    };

    /** Ensures the nav-mode observer and rail state are registered. Edge strips belong to the launcher. */
    private void ensureCoreNavAndGestures() {
        try {
            attachNavModeObserver();
        } catch (Throwable t) {
            Log.w(TAG, "attachNavModeObserver failed: " + t);
        }
        try {
            reconcileRailState(false);
        } catch (Throwable t) {
            Log.w(TAG, "reconcileRailState failed: " + t);
        }
        // The systemui status bar strip is gone by design: the desktop paints its own top-right
        // cluster, and every other surface is meant to be full-bleed. Never create the window; if a
        // previous build left one behind, tear it down here.
        try {
            CarStatusBar.stop();
        } catch (Throwable t) {
            Log.w(TAG, "CarStatusBar.stop failed: " + t);
        }
        // ...but the factory pull-down gesture lived on that strip, so keep it as an invisible
        // top-edge band that works over any surface (apps, navigation, CarPlay).
        try {
            com.android.systemui.statusbar.phone.ShadeSwipeStrip.start(this);
        } catch (Throwable t) {
            Log.w(TAG, "ShadeSwipeStrip.start failed: " + t);
        }
        try {
            attachFactoryProtocol();
        } catch (Throwable t) {
            Log.w(TAG, "attachFactoryProtocol failed: " + t);
        }
        try {
            com.android.systemui.usb.StorageNotifier.start(this);
        } catch (Throwable t) {
            Log.w(TAG, "StorageNotifier.start failed: " + t);
        }
        try {
            com.android.systemui.media.RingtonePlayerService.start(this);
        } catch (Throwable t) {
            Log.w(TAG, "RingtonePlayerService.start failed: " + t);
        }
        try {
            startMossApplets();
        } catch (Throwable t) {
            Log.w(TAG, "startMossApplets failed: " + t);
        }
    }

    /**
     * Factory {@code PhoneStatusBar} broadcasts: speech retracts the shade, and
     * {@code com.coagent.intent.action.READY} rebuilds the air-conditioner and brightness path
     * once coagent is up.
     */
    private void attachFactoryProtocol() {
        if (mProtocolReceiver != null) {
            return;
        }
        mProtocolReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (intent == null || intent.getAction() == null) {
                    return;
                }
                String action = intent.getAction();
                if ("com.android.ciryosphantom.RETRACT_STATUS_BAR".equals(action)) {
                    hideSettingsPanel();
                } else if ("com.coagent.intent.action.READY".equals(action)) {
                    Log.i(TAG, "coagent ready");
                    UnitConfig.invalidate();
                    UnitConfig.prefetchAsync(SystemUIService.this);
                    ensureVendorBridgesAttached("coagent-ready");
                    AcSignalBridge.get().nudge();
                }
            }
        };
        IntentFilter filter = new IntentFilter();
        filter.addAction("com.android.ciryosphantom.RETRACT_STATUS_BAR");
        filter.addAction("com.coagent.intent.action.READY");
        com.android.systemui.core.perf.MainThreadAndObservers
                .registerReceiverSafe(this, mProtocolReceiver, filter);
    }

    /** Factory {@code SystemUIApplication.startApplets}: bring up Tencent Moss. */
    private void startMossApplets() {
        String[] packages = new String[] {
                "com.tencent.moss",
                com.autopai.apps.launcher2x_apps.model.config.AppsConfig.APPS_TENCENT_APPLET
        };
        for (int i = 0; i < packages.length; i++) {
            try {
                Intent intent = new Intent();
                intent.setClassName(packages[i], "com.tencent.moss.shell.service.MossService");
                intent.putExtra("MossIntent", "MossInit");
                intent.putExtra("MossSpeechRegister", true);
                startService(intent);
                Log.i(TAG, "moss start " + packages[i]);
            } catch (Throwable t) {
                Log.i(TAG, "moss skipped " + packages[i] + ": " + t.getClass().getSimpleName());
            }
        }
    }

    /**
     * Steering-wheel volume / mute arrives as {@code com.coagent.intent.action.KEY_CHANGED}
     * ("Key_code"=VOLUP/VOLDOWN/MUTE), never as a KeyEvent, so the launcher's dispatchKeyEvent
     * swallow never sees it. Mirror the ACTION_VOLUME path here while the desktop owns the screen;
     * CarPlay / other foreground apps keep their own handler.
     *
     * <p>Key-state semantics on this firmware: {@code NONE} and {@code DOWN} are the one-shot
     * press, {@code LONG_EVENT} is the auto-repeat tick, and {@code UP} / {@code LONG_UP} are the
     * release. The shipping CarPlay key reader treats NONE as a press, and an on-car capture of
     * VOLUP reports {@code Key_state=NONE}; only accepting DOWN/LONG silently dropped every press.
     * When the MCU emits NONE and then DOWN for one physical press, the second notice arrives with
     * a <em>different</em> state within {@link #SWC_REPEAT_GUARD_MS}; that pair is merged. Repeats
     * that carry the same state (a held key's LONG_EVENT ticks) are kept, so hold-to-change works.
     */
    private static final long SWC_REPEAT_GUARD_MS = 150L;

    /**
     * Minimum spacing between two accepted volume steps. One physical press is broadcast as a
     * burst of identical KEY_CHANGED notices; every notice used to call the MCU, so a single
     * press moved two or three steps. See {@link #attachSwcVolume()}.
     */
    private static final long SWC_STEP_MIN_MS = 800L;

    /** Delay for non-core input hooks (SWC receiver, three-finger screenshot mirror). */
    private static final long SECONDARY_ATTACH_DELAY_MS = 2500L;

    /**
     * How long the cold-boot path waits before binding the vendor service bridges (volume / AC /
     * CAN). They block while {@code coagent.*} is still starting, and none of them is needed for
     * the status bar or the desktop's first frame.
     */
    private static final long VENDOR_ATTACH_DELAY_MS = 4000L;

    /** Delay for diagnostic window state dump after SystemUI and Launcher settle. */
    private static final long WINDOW_DIAG_DELAY_MS = 10000L;

    private void attachSwcVolume() {
        if (mSwcVolumeReceiver != null) {
            return;
        }
        final String[] lastCode = new String[]{null};
        final String[] lastState = new String[]{null};
        final long[] lastAt = new long[]{0L};
        final long[] lastStepAt = new long[]{0L};
        mSwcVolumeReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (intent == null) {
                    return;
                }
                String action = intent.getAction();
                String code = intent.getStringExtra(EXTRA_SWC_CODE);
                String state = intent.getStringExtra(EXTRA_SWC_STATE);
                if (code == null && ACTION_SWC_C3.equals(action)) {
                    code = swcC3Code(intent.getIntExtra("android.intent.extra.c3_hardkey_keycode", -1));
                }
                if (code == null && ACTION_SWC_OKL.equals(action)) {
                    code = intent.getStringExtra("key_value");
                }
                if (code == null && ACTION_SWC_ADAYO.equals(action)) {
                    code = intent.getStringExtra("key_value");
                }
                if (code == null && ACTION_SWC_NWD.equals(action)) {
                    code = intent.getStringExtra("value");
                }
                if (code == null && ACTION_SWC_CLICK.equals(action)) {
                    code = swcClickCode(intent.getIntExtra("CLICK_KEY", -1));
                }
                if (code == null && ACTION_SWC_SPD.equals(action)) {
                    code = intent.getStringExtra("extra_key_value");
                    if (code == null) {
                        code = swcClickCode(intent.getIntExtra("extra_key_value", -1));
                    }
                }
                if (code == null) {
                    return;
                }
                String normalized = state == null ? null
                        : state.trim().toUpperCase(java.util.Locale.US);
                boolean down = normalized == null || normalized.length() == 0
                        || "NONE".equals(normalized)
                        || "DOWN".equals(normalized)
                        || "PRESS_DOWN".equals(normalized)
                        || "LONG".equals(normalized)
                        || "LONG_EVENT".equals(normalized);
                if (!down) {
                    // Release re-arms the guard for the next physical press.
                    lastCode[0] = null;
                    lastState[0] = null;
                    return;
                }
                String upper = code.toUpperCase(java.util.Locale.US);
                int dir;
                if ("VOLUP".equals(upper) || "KEY_SWC_VOL_INC".equals(upper)) {
                    dir = 1;
                } else if ("VOLDOWN".equals(upper) || "KEY_SWC_VOL_DEC".equals(upper)) {
                    dir = -1;
                } else if ("MUTE".equals(upper)) {
                    dir = 0;
                } else {
                    return;
                }
                boolean home = com.android.systemui.ui.CarDeckSettings.getInt(SystemUIService.this,
                        "cardeck_home_foreground", 0) != 0;
                Diag.data(SystemUIService.this, "VOLUME.swc", "code=" + code + " state=" + state
                        + " action=" + action + " dir=" + dir + " home=" + home);
                if (!home) {
                    return; // CarPlay / other apps bring their own volume handling
                }
                long now = android.os.SystemClock.elapsedRealtime();
                boolean sameKeyRepeated = upper.equals(lastCode[0]);
                boolean sameState = normalized == null
                        ? lastState[0] == null
                        : normalized.equals(lastState[0]);
                if (sameKeyRepeated && !sameState && now - lastAt[0] < SWC_REPEAT_GUARD_MS) {
                    lastState[0] = normalized; // NONE then DOWN for one press: keep the first
                    lastAt[0] = now;
                    return;
                }
                lastCode[0] = upper;
                lastState[0] = normalized;
                lastAt[0] = now;
                // The MCU repeats KEY_CHANGED several times for one physical press (identical
                // payloads, 0.3-0.5 s apart), and a queued repeat of the *previous* direction can
                // land after the current one — which is how "减" sometimes raised the level. Only
                // one step per burst is accepted; a held key still walks because the gap between
                // bursts grows past this window.
                if (now - lastStepAt[0] < SWC_STEP_MIN_MS) {
                    Diag.data(SystemUIService.this, "VOLUME.swc.drop",
                            "dir=" + dir + " gap=" + (now - lastStepAt[0]));
                    return;
                }
                lastStepAt[0] = now;
                applyVolumeStep(dir, "swc");
            }
        };
        IntentFilter filter = new IntentFilter(ACTION_SWC_KEY);
        filter.addAction(ACTION_SWC_KEY_TEST);
        filter.addAction(ACTION_SWC_C3);
        filter.addAction(ACTION_SWC_OKL);
        filter.addAction(ACTION_SWC_ADAYO);
        filter.addAction(ACTION_SWC_NWD);
        filter.addAction(ACTION_SWC_CLICK);
        filter.addAction(ACTION_SWC_SPD);
        if (!com.android.systemui.core.perf.MainThreadAndObservers
                .registerReceiverSafe(this, mSwcVolumeReceiver, filter)) {
            mSwcVolumeReceiver = null;
        }
    }

    /** C3 hard-key codes that name a volume key; everything else is not ours. */
    private static String swcC3Code(int keyCode) {
        switch (keyCode) {
            case 24:
                return "VOLUP";
            case 25:
                return "VOLDOWN";
            case 164:
                return "MUTE";
            default:
                return null;
        }
    }

    /** KeyClick key ids (Android key codes in the factory listener). */
    private static String swcClickCode(int clickKey) {
        switch (clickKey) {
            case 24:
                return "VOLUP";
            case 25:
                return "VOLDOWN";
            case 164:
                return "MUTE";
            default:
                return null;
        }
    }

    /**
     * Applies one volume-key step. The audible level on this head unit is the MCU 0..40 channel
     * behind {@code coagent.settings}, not Android's 0..15 STREAM_MUSIC: writing STREAM_MUSIC only
     * attenuates what the amp already plays, and {@code adjustStreamVolume()} alone never moved the
     * factory volume window. So we call the settings service exactly like the firmware, keep the
     * Android stream at max so the MCU channel is the only attenuation, then show our own HUD.
     */
    private void applyVolumeStep(int dir, String from) {
        android.media.AudioManager am =
                (android.media.AudioManager) getSystemService(AUDIO_SERVICE);
        HeadUnitVolumeBridge hw = HeadUnitVolumeBridge.get(this);
        HeadUnitVolumeBridge.Snapshot snap = null;
        boolean handled = false;
        if (hw.isAvailable()) {
            if (dir == 0) {
                snap = hw.toggleMute();
            } else {
                snap = hw.stepBy(dir > 0 ? 1 : -1);
            }
            handled = snap != null;
            // Deliberately no setVolumeShow(true): that opens the factory WTVolumePanel window on
            // top of ours. We own the HUD (task 13), the MCU step alone changes the audio.
        }
        if (handled) {
            try {
                if (am != null) {
                    int max = am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC);
                    if (am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC) != max) {
                        am.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, max, 0);
                    }
                }
            } catch (Throwable t) {
                Log.w(TAG, "pin stream volume failed: " + t);
            }
        } else if (am != null) {
            // No coagent.settings (AVD / foreign ROM): keep a working local fallback.
            try {
                if (dir == 0) {
                    boolean nextMute = !am.isStreamMute(android.media.AudioManager.STREAM_MUSIC);
                    am.setStreamMute(android.media.AudioManager.STREAM_MUSIC, nextMute);
                } else {
                    am.adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC,
                            dir > 0 ? android.media.AudioManager.ADJUST_RAISE
                                    : android.media.AudioManager.ADJUST_LOWER, 0);
                }
            } catch (Throwable t) {
                Diag.write(this, "VOLUME adjust failed " + t);
            }
        }
        Diag.data(this, "VOLUME", "from=" + from + " dir=" + dir + " hw=" + handled
                + " mcu=" + (snap == null ? -1 : snap.media)
                + " level=" + (am == null ? -1
                : am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC)));
        // Show the level we asked for: a snapshot read back within the same millisecond still
        // carries the MCU's previous value and would flash the previous number.
        WTVolumePanel panel = WTVolumePanel.getInstance(this);
        if (snap != null) {
            panel.showLevel(snap.media, snap.muted);
        } else {
            panel.onVolumeChanged();
        }
    }

    /** AC dialog: register the signal callback binder and the temperature bridge on first start. */
    private void attachAirConditionPanel() {
        if (mAirConditionPanel != null) {
            return;
        }
        AcSignalBridge.get().start();
        CoagentAcBridge.INSTANCE.startRetries();
        mAirConditionPanel = AirConditionPanel.getInstance(this);
        Log.i(TAG, "air-condition panel ready");
    }

    /**
     * The factory panel is driven by the incall SettingManager volume listener; without that
     * we watch {@code Settings.System.volume_music}, which the platform rewrites on every
     * hardware volume key event.
     */
    private void attachVolumeObserver() {
        if (mVolumeObserver == null) {
            mVolumeObserver = new ContentObserver(mHandler) {
                @Override
                public void onChange(boolean selfChange) {
                    // Pinning STREAM_MUSIC to max rewrites this setting. Re-reading the MCU
                    // here flashes the previous level over the value showLevel() just drew.
                    if (HeadUnitVolumeBridge.get(SystemUIService.this).isAvailable()) {
                        return;
                    }
                    Diag.data(SystemUIService.this, "VOLUME.obs", "volume_music changed");
                    WTVolumePanel.getInstance(SystemUIService.this).onVolumeChanged();
                }
            };
            com.android.systemui.core.perf.MainThreadAndObservers
                    .registerSystemObserversSafe(this, mVolumeObserver, "volume_music");
        }
        if (mVolumeReceiver == null) {
            mVolumeReceiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    String action = intent == null ? null : intent.getAction();
                    if ("android.media.VOLUME_CHANGED_ACTION".equals(action)) {
                        int stream = intent.getIntExtra("android.media.EXTRA_VOLUME_STREAM_TYPE", -1);
                        if (stream == AudioManager.STREAM_MUSIC
                                && !HeadUnitVolumeBridge.get(SystemUIService.this).isAvailable()) {
                            Diag.data(SystemUIService.this, "VOLUME.bcast",
                                    "stream=" + stream + " val="
                                            + intent.getIntExtra("android.media.EXTRA_VOLUME_STREAM_VALUE", -1));
                            WTVolumePanel.getInstance(SystemUIService.this).onVolumeChanged();
                        }
                    } else if ("com.coagent.intent.action.NAVI_VOLUME_CHANGE".equals(action)
                            || SettingVolumeContract.ACTION_HEAD_UNIT_VOLUME.equals(action)) {
                        int index = intent.getIntExtra(SettingVolumeContract.EXTRA_INDEX,
                                SettingVolumeContract.INDEX_NAVI);
                        int volume = intent.getIntExtra(SettingVolumeContract.EXTRA_VOLUME, -1);
                        if (volume < 0) {
                            volume = intent.getIntExtra("naviVolume", -1);
                        }
                        HeadUnitVolumeBridge.Snapshot snap =
                                HeadUnitVolumeBridge.get(SystemUIService.this).snapshot();
                        int channel = snap == null ? -1
                                : (index == SettingVolumeContract.INDEX_PHONE ? snap.phone
                                : index == SettingVolumeContract.INDEX_NAVI ? snap.navi
                                : snap.media);
                        volume = SettingVolumeContract.displayVolume(index, volume, channel);
                        WTVolumePanel panel = WTVolumePanel.getInstance(SystemUIService.this);
                        if (snap != null || volume >= 0) {
                            panel.onExternalVolumeChanged(index, volume, true);
                        } else {
                            panel.onVolumeChanged();
                        }
                    }
                }
            };
            IntentFilter filter = new IntentFilter("android.media.VOLUME_CHANGED_ACTION");
            filter.addAction("com.coagent.intent.action.NAVI_VOLUME_CHANGE");
            filter.addAction(SettingVolumeContract.ACTION_HEAD_UNIT_VOLUME);
            com.android.systemui.core.perf.MainThreadAndObservers
                    .registerReceiverSafe(this, mVolumeReceiver, filter);
        }
        attachCoagentSettingVolumeCallback();
    }

    private void attachCoagentSettingVolumeCallback() {
        if (mDestroyed) {
            return;
        }
        IBinder current = mSettingService;
        if (current != null && current.isBinderAlive()) {
            return;
        }
        CarDeckBgPool.execute(new Runnable() {
            @Override
            public void run() {
                if (mDestroyed) {
                    return;
                }
                try {
                    final IBinder svc = com.android.systemui.core.ipc.HiddenApiBridge.getService("coagent.settings");
                    if (svc == null) {
                        scheduleVolumeCallbackRetry();
                        return;
                    }
                    if (mDestroyed) {
                        return;
                    }
                    final String ifaceDesc = "com.coagent.proxy.binder.service.ISettingInterface";
                    final String cbDesc = "com.coagent.proxy.binder.callback.ISettingCallBackInterface";
                    final Binder cb = new Binder() {
                        @Override
                        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags)
                                throws android.os.RemoteException {
                            if (code == 2) { // onCurrentVolumeNotify(int index, int volume, boolean needShow)
                                data.enforceInterface(cbDesc);
                                final int index = data.readInt();
                                final int volume = data.readInt();
                                final boolean needShow = data.readInt() != 0;
                                if (reply != null) {
                                    reply.writeNoException();
                                }
                                if (mDestroyed) {
                                    return true;
                                }
                                // Reply before any further binder call. snapshot() transacts back
                                // into coagent.settings, and this callback is already on that thread.
                                mHandler.post(new Runnable() {
                                    @Override
                                    public void run() {
                                        if (mDestroyed) {
                                            return;
                                        }
                                        int shown = volume;
                                        if (index == SettingVolumeContract.INDEX_NAVI && volume < 0) {
                                            HeadUnitVolumeBridge.Snapshot snap =
                                                    HeadUnitVolumeBridge.get(SystemUIService.this).snapshot();
                                            shown = SettingVolumeContract.displayVolume(index, volume,
                                                    snap == null ? -1 : snap.navi);
                                        }
                                        Diag.data(SystemUIService.this, "VOLUME.coagent",
                                                "idx=" + index + " vol=" + volume + " show=" + needShow);
                                        WTVolumePanel.getInstance(SystemUIService.this)
                                                .onExternalVolumeChanged(index, shown, needShow);
                                    }
                                });
                                return true;
                            }
                            if (code >= 1 && code <= 10) {
                                data.enforceInterface(cbDesc);
                                if (reply != null) {
                                    reply.writeNoException();
                                }
                                return true;
                            }
                            return super.onTransact(code, data, reply, flags);
                        }
                    };
                    cb.attachInterface(null, cbDesc);
                    Parcel data = Parcel.obtain();
                    Parcel reply = Parcel.obtain();
                    try {
                        data.writeInterfaceToken(ifaceDesc);
                        data.writeStrongBinder(cb);
                        svc.transact(25, data, reply, 0); // registerCallBack
                        reply.readException();
                    } finally {
                        reply.recycle();
                        data.recycle();
                    }
                    if (mDestroyed) {
                        unregisterCoagentSettingCallback(svc, cb);
                        return;
                    }
                    final IBinder.DeathRecipient death = new IBinder.DeathRecipient() {
                        @Override
                        public void binderDied() {
                            if (mSettingService == svc) {
                                mSettingService = null;
                                mSettingCallback = null;
                                mSettingDeathRecipient = null;
                            }
                            Log.w(TAG, "coagent.settings binder died; scheduling reconnect");
                            scheduleVolumeCallbackRetry();
                        }
                    };
                    try {
                        svc.linkToDeath(death, 0);
                    } catch (Throwable linkErr) {
                        Log.w(TAG, "coagent.settings linkToDeath failed: " + linkErr);
                        unregisterCoagentSettingCallback(svc, cb);
                        scheduleVolumeCallbackRetry();
                        return;
                    }
                    IBinder prevSvc = mSettingService;
                    IBinder.DeathRecipient prevDeath = mSettingDeathRecipient;
                    if (prevSvc != null && prevDeath != null) {
                        try {
                            prevSvc.unlinkToDeath(prevDeath, 0);
                        } catch (Throwable ignored) {
                        }
                    }
                    mSettingService = svc;
                    mSettingCallback = cb;
                    mSettingDeathRecipient = death;
                    Diag.data(SystemUIService.this, "VOLUME.svc", "coagent.settings registered");
                } catch (Throwable t) {
                    Log.w(TAG, "coagent.settings volume callback failed: " + t);
                    scheduleVolumeCallbackRetry();
                }
            }
        });
    }

    private static void unregisterCoagentSettingCallback(IBinder svc, IBinder cb) {
        if (svc == null || cb == null) {
            return;
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken("com.coagent.proxy.binder.service.ISettingInterface");
            data.writeStrongBinder(cb);
            svc.transact(26, data, reply, 0); // unregisterCallBack
        } catch (Throwable ignored) {
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private void scheduleVolumeCallbackRetry() {
        if (mDestroyed) {
            return;
        }
        mHandler.post(new Runnable() {
            @Override
            public void run() {
                if (mDestroyed || mVolumeCallbackRetryScheduled) {
                    return;
                }
                mVolumeCallbackRetryScheduled = true;
                mHandler.postDelayed(mVolumeCallbackRetry, VOLUME_CALLBACK_RETRY_MS);
            }
        });
    }

    private void detachVolumeObserver() {
        mHandler.removeCallbacks(mVolumeCallbackRetry);
        mVolumeCallbackRetryScheduled = false;
        if (mVolumeObserver != null) {
            com.android.systemui.core.perf.MainThreadAndObservers
                    .unregisterObserverSafe(this, mVolumeObserver);
            mVolumeObserver = null;
        }
        if (mVolumeReceiver != null) {
            com.android.systemui.core.perf.MainThreadAndObservers
                    .unregisterReceiverSafe(this, mVolumeReceiver);
            mVolumeReceiver = null;
        }
        final IBinder svc = mSettingService;
        final IBinder cb = mSettingCallback;
        final IBinder.DeathRecipient death = mSettingDeathRecipient;
        mSettingService = null;
        mSettingCallback = null;
        mSettingDeathRecipient = null;
        if (svc != null && death != null) {
            try {
                svc.unlinkToDeath(death, 0);
            } catch (Throwable ignored) {
            }
        }
        if (svc != null && cb != null) {
            CarDeckBgPool.execute(new Runnable() {
                @Override
                public void run() {
                    unregisterCoagentSettingCallback(svc, cb);
                }
            });
        }
        try {
            WTVolumePanel.dismissIfCreated();
        } catch (Throwable ignored) {
            // service teardown
        }
    }

    /**
     * Car HUD panels (headlight height / smart ventilation). The factory feeds them from the
     * coagent CAN callback; CarDeck mirrors the same payload into Settings.System keys so a future
     * CAN bridge only has to write those values.
     */
    private void attachCarHudObservers() {
        if (mCarHudObserver != null) {
            return;
        }
        mCarHudObserver = new ContentObserver(mHandler) {
            @Override
            public void onChange(boolean selfChange, android.net.Uri uri) {
                if (uri == null) {
                    return;
                }
                String key = uri.getLastPathSegment();
                if (OptionLightPanel.SETTING_KEY.equals(key)) {
                    int height = Settings.System.getInt(getContentResolver(),
                            OptionLightPanel.SETTING_KEY, -1);
                    if (height >= 0) {
                        OptionLightPanel.getInstance(SystemUIService.this).show(height);
                    }
                } else if (SmartVentilatePanel.SETTING_KEY.equals(key)) {
                    int on = Settings.System.getInt(getContentResolver(),
                            SmartVentilatePanel.SETTING_KEY, 0);
                    if (on == 1) {
                        SmartVentilatePanel.getInstance(SystemUIService.this).show();
                    }
                }
            }
        };
        com.android.systemui.core.perf.MainThreadAndObservers.registerSystemObserversSafe(
                this, mCarHudObserver,
                OptionLightPanel.SETTING_KEY, SmartVentilatePanel.SETTING_KEY);
        CanLightHeightBridge.start(this);
    }

    private void detachCarHudObservers() {
        if (mCarHudObserver == null) {
            return;
        }
        com.android.systemui.core.perf.MainThreadAndObservers
                .unregisterObserverSafe(this, mCarHudObserver);
        mCarHudObserver = null;
        CanLightHeightBridge.stop();
        try {
            OptionLightPanel.dismissIfCreated();
        } catch (Throwable ignored) {
        }
        try {
            SmartVentilatePanel.dismissIfCreated();
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void onDestroy() {
        mDestroyed = true;
        mHandler.removeCallbacks(mPanelTimeout);
        mHandler.removeCallbacks(mHideSettingsCommit);
        mHandler.removeCallbacks(mWindowDiagRunnable);
        mHandler.removeCallbacks(mWatchdogRunnable);
        mHandler.removeCallbacks(mReadyRunnable);
        mVendorBridgesAttached = false;
        mWindowDiagScheduled = false;
        mWatchdogScheduled = false;
        detachVolumeObserver();
        detachCarHudObservers();
        try {
            BrightnessHud.dismissIfCreated();
        } catch (Throwable ignored) {
        }
        if (mAirConditionPanel != null) {
            AirConditionPanel.destroyIfCreated();
            AcSignalBridge.get().stop();
            mAirConditionPanel = null;
        }
        NotificationStack.get().removeListener(mNotificationListener);
        CarStatusBar.stop();
        com.android.systemui.statusbar.phone.ShadeSwipeStrip.stop();
        com.android.systemui.usb.StorageNotifier.stop(this);
        if (mProtocolReceiver != null) {
            com.android.systemui.core.perf.MainThreadAndObservers
                    .unregisterReceiverSafe(this, mProtocolReceiver);
            mProtocolReceiver = null;
        }
        detachHeadsUp();
        detachSettingsPanel();
        detachThreeFingerScreenshot();
        if (mSwcVolumeReceiver != null) {
            com.android.systemui.core.perf.MainThreadAndObservers
                    .unregisterReceiverSafe(this, mSwcVolumeReceiver);
            mSwcVolumeReceiver = null;
        }
        if (mNavModeObserver != null) {
            com.android.systemui.core.perf.MainThreadAndObservers
                    .unregisterObserverSafe(this, mNavModeObserver);
            mNavModeObserver = null;
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private String describeWindow(View view, WindowManager.LayoutParams lp) {
        if (view == null) {
            return "none";
        }
        StringBuilder sb = new StringBuilder();
        sb.append(view.getClass().getSimpleName());
        sb.append(" w=").append(view.getWidth()).append(" h=").append(view.getHeight());
        if (lp != null) {
            sb.append(" type=").append(lp.type).append(" lp=").append(lp.width).append('x')
                    .append(lp.height).append(" @").append(lp.x).append(',').append(lp.y);
        }
        return sb.toString();
    }

    // ---------------------------------------------------------------- heads up

    /**
     * Feeds a synthetic notification into the stack so the row / heads-up redesign can be
     * verified on the emulator, where nothing else posts notifications into this process.
     */
    private void postDemoNotification() {
        try {
            Notification n = new Notification.Builder(this)
                    .setSmallIcon(android.R.drawable.ic_dialog_email)
                    .setContentTitle(getString(R.string.cardeck_v2_demo_notify_title))
                    .setContentText(getString(R.string.cardeck_v2_demo_notify_text))
                    .setWhen(System.currentTimeMillis())
                    .build();
            NotificationStack.get().onDemoPosted(getPackageName(), 1001, n);
            Log.i(TAG, "demo notification posted");
        } catch (Throwable t) {
            Log.e(TAG, "demo notification failed", t);
        }
    }

    private void showHeadsUp(NotificationRecord record) {
        if (mWindowManager == null || record == null) {
            return;
        }
        if (mHeadsUpView == null) {
            HeadsUpNotificationView view = (HeadsUpNotificationView) LayoutInflater.from(this)
                    .inflate(R.layout.heads_up, null, false);
            WindowManager.LayoutParams lp = buildHeadsUpParams(WindowTypes.TYPE_STATUS_BAR_SUB_PANEL);
            try {
                mWindowManager.addView(view, lp);
            } catch (Throwable t) {
                Log.e(TAG, "addView heads up failed, retry as system alert", t);
                detachQuietly(view);
                if (!addViewWithType(view, buildHeadsUpParams(WindowTypes.TYPE_SYSTEM_ALERT))
                        && !addViewWithType(view, buildHeadsUpParams(WindowTypes.TYPE_APPLICATION_OVERLAY))) {
                    Log.e(TAG, "addView heads up fallback failed, give up");
                    return;
                }
            }
            mHeadsUpView = view;
        }
        mHeadsUpView.setVisibility(android.view.View.VISIBLE);
        mHeadsUpView.show(record);
        mHeadsUpView.post(new Runnable() {
            @Override
            public void run() {
                HeadsUpNotificationView v = mHeadsUpView;
                if (v == null) {
                    return;
                }
                Diag.data(SystemUIService.this, "PANEL HEADSUP",
                        "w=" + v.getWidth() + " h=" + v.getHeight()
                                + " radius=16 card=760");
            }
        });
        Log.i(TAG, "heads up shown: " + record.key);
    }

    private void detachHeadsUp() {
        if (mWindowManager == null || mHeadsUpView == null) {
            return;
        }
        try {
            mWindowManager.removeView(mHeadsUpView);
        } catch (Throwable t) {
            Log.w(TAG, "removeView heads up failed: " + t);
        }
        mHeadsUpView = null;
    }

    private WindowManager.LayoutParams buildHeadsUpParams(int type) {
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams();
        lp.type = type;
        // v2: a compact card in the upper third, clear of the desktop's left rail and the
        // top-right status cluster, instead of the factory full-width banner.
        lp.width = 760;
        lp.height = WindowManager.LayoutParams.WRAP_CONTENT;
        lp.format = PixelFormat.TRANSLUCENT;
        lp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        lp.y = 46;
        // Factory: (-1, -2, 2014, 8520488, -3) — not focusable, watch-outside, in-screen.
        lp.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                | WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED;
        lp.setTitle("Heads Up");
        return lp;
    }

    // ---------------------------------------------------------------- quick settings panel

    @Override
    public void onExpandRequested() {
        showSettingsPanel();
    }

    @Override
    public void onCollapseRequested() {
        hideSettingsPanel();
    }

    private void attachSettingsPanel() {
        if (mWindowManager == null || mSettingsPanel != null) {
            return;
        }
        final DropDownMenuView panel = new DropDownMenuView(this);
        panel.setOnCollapse(new Runnable() {
            @Override
            public void run() {
                hideSettingsPanel();
            }
        });
        WindowManager.LayoutParams lp = buildPanelParams(WindowTypes.TYPE_STATUS_BAR_PANEL);
        try {
            mWindowManager.addView(panel, lp);
        } catch (Throwable t) {
            // A rejected addView can leave the view half-registered, and the retry would then die
            // with "has already been added"; detach it before trying the next window type.
            Log.e(TAG, "addView TYPE_STATUS_BAR_PANEL failed, retry as system alert", t);
            detachQuietly(panel);
            lp = buildPanelParams(WindowTypes.TYPE_SYSTEM_ALERT);
            if (!addViewWithType(panel, lp)) {
                detachQuietly(panel);
                lp = buildPanelParams(WindowTypes.TYPE_APPLICATION_OVERLAY);
                if (!addViewWithType(panel, lp)) {
                    Log.e(TAG, "addView settings panel fallback failed, give up");
                    detachQuietly(panel);
                    return;
                }
            }
        }
        panel.setVisibility(View.GONE);
        mSettingsPanel = panel;
        Log.i(TAG, "quick settings panel attached type=" + lp.type);
    }

    private void showSettingsPanel() {
        PlateGate.dismissAll();
        attachSettingsPanel();
        if (mSettingsPanel == null || mPanelVisible) {
            return;
        }
        mPanelVisible = true;
        mHandler.removeCallbacks(mHideSettingsCommit);
        final DropDownMenuView panel = mSettingsPanel;
        // iOS-style backdrop dimming: the shade's two cards stay translucent glass, but the desktop
        // underneath is pressed down first. Without it (API 19 has no real blur) the widget cards'
        // own text ghosted through the plates and collided with the Control Center labels.
        CarDeckTheme.Palette shadePalette = CarDeckTheme.current(this);
        int scrimColor = shadePalette != null && shadePalette.night ? 0x40000000 : 0x4D000000;
        if (mShadeScrimDrawable == null) {
            mShadeScrimDrawable = new ColorDrawable(scrimColor);
        } else {
            mShadeScrimDrawable.setColor(scrimColor);
        }
        if (panel.getBackground() != mShadeScrimDrawable) {
            panel.setBackground(mShadeScrimDrawable);
        }
        panel.setVisibility(View.VISIBLE);
        panel.refreshOnShow();
        panel.post(new Runnable() {
            @Override
            public void run() {
                // Same fade + short slide as every HUD (HudMetrics.animateIn), from above.
                panel.setAlpha(0f);
                panel.setTranslationY(-24f);
                panel.animate().alpha(1f).translationY(0f)
                        .setDuration(HudMetrics.ANIM_MS).start();
            }
        });
        mHandler.removeCallbacks(mPanelTimeout);
        mHandler.postDelayed(mPanelTimeout, PANEL_TIMEOUT_MS);
        Log.i(TAG, "quick settings panel shown");
    }

    private boolean addViewWithType(View view, WindowManager.LayoutParams lp) {
        if (mWindowManager == null || view == null || lp == null) {
            return false;
        }
        try {
            mWindowManager.addView(view, lp);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "addView type=" + lp.type + " failed: " + t);
            detachQuietly(view);
            return false;
        }
    }

    /** Removes a view that may or may not have been registered with the window manager. */
    private void detachQuietly(View view) {
        if (mWindowManager == null || view == null) {
            return;
        }
        try {
            mWindowManager.removeViewImmediate(view);
        } catch (Throwable ignored) {
            // Not attached (or already detached): nothing left to clean up.
        }
    }

    private void hideSettingsPanel() {
        mHandler.removeCallbacks(mPanelTimeout);
        if (mSettingsPanel == null || !mPanelVisible) {
            return;
        }
        mPanelVisible = false;
        final DropDownMenuView panel = mSettingsPanel;
        panel.animate().alpha(0f).translationY(-24f)
                .setDuration(HudMetrics.ANIM_MS).start();
        mHandler.removeCallbacks(mHideSettingsCommit);
        mHandler.postDelayed(mHideSettingsCommit, 200);
        Log.i(TAG, "quick settings panel hidden");
    }

    private void detachSettingsPanel() {
        if (mWindowManager == null || mSettingsPanel == null) {
            return;
        }
        try {
            mWindowManager.removeView(mSettingsPanel);
        } catch (Throwable t) {
            Log.w(TAG, "removeView settings panel failed: " + t);
        }
        mSettingsPanel = null;
    }

    private WindowManager.LayoutParams buildPanelParams(int type) {
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams();
        lp.type = type;
        int screenH = getResources().getDisplayMetrics().heightPixels;
        // Full-bleed on purpose: the shade sits above the desktop (and its embedded left rail),
        // while its cards are inset by 144 px on HOME when cardeck_nav_rail != 0 so they stay clear
        // of the rail. A tap outside the cards collapses the shade.
        lp.width = WindowManager.LayoutParams.MATCH_PARENT;
        // The factory shade is a fixed-height band between the bars; WRAP_CONTENT would
        // collapse it, because the layout's columns are fill_parent. There is no status bar
        // window any more, so the shade now starts at the very top of the screen.
        lp.height = Math.max(320, screenH - resolveNavigationBarHeight());
        lp.format = PixelFormat.TRANSLUCENT;
        lp.gravity = Gravity.TOP;
        lp.y = 0;
        lp.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                | WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED;
        lp.setTitle("CarDeck QuickSettings");
        return lp;
    }

    // ---------------------------------------------------------------- desktop rail coordination

    /**
     * Pure visibility policy for the desktop-embedded left rail:
     * <ul>
     *   <li>{@code homeForeground && navRailEnabled} -> launcher displays its embedded
     *       {@code DesktopRailView} ({@code 144 px}) and SystemUI keeps left-edge back disabled;</li>
     *   <li>Any other state (third-party app, CarPlay, Settings, Recents, or toggle off) -> no
     *       rail is shown and left-edge swipe-right back is active.</li>
     * </ul>
     * <p>SystemUI NEVER creates or attaches a {@code TYPE_NAVIGATION_BAR} window, so KitKat
     * {@code PhoneWindowManager} reserves zero navigation inset and every process receives the
     * full 1920x720 display metrics.
     */
    static boolean shouldShowNavRail(boolean homeForeground, boolean navRailEnabled) {
        return homeForeground && navRailEnabled;
    }

    static int resolveRailWidthForState(boolean homeForeground, boolean navRailEnabled) {
        return shouldShowNavRail(homeForeground, navRailEnabled) ? OEM_NAV_RAIL_WIDTH_PX : 0;
    }

    /** Package-private helper for unit tests: reconciles windowless rail state now. */
    void reconcileNavRailForTest() {
        reconcileRailState(false);
    }

    /** Package-private helper for unit tests: injects a test WindowManager. */
    void setWindowManagerForTest(WindowManager wm) {
        mWindowManager = wm;
    }

    /** Package-private helper for unit tests: always false under the windowless rail architecture. */
    boolean hasNavigationBarWindowForTest() {
        return false;
    }

    /** Package-private helper for unit tests: inspects whether first non-HOME diag has been logged. */
    boolean isNonHomeDiagLoggedForTest() {
        return mNonHomeDiagLogged;
    }

    /**
     * Reconciles SystemUI-side state for the desktop-embedded rail without ever creating or
     * touching a {@code TYPE_NAVIGATION_BAR} window:
     * <ol>
     *   <li>Optionally broadcasts {@link #ACTION_RAIL_CHANGED} to {@code :launcher} when
     *       {@code cardeck_nav_rail} toggles.</li>
     *   <li>Emits {@code RAIL none-window windowPresent=false display metrics=...} diagnostics,
     *       plus a one-shot {@code RAIL.nonhome} sample on the first non-HOME state.</li>
     * </ol>
     */
    private void reconcileRailState(boolean notifyLauncher) {
        try {
            boolean home = isHomeForeground();
            boolean railPref = isNavRailEnabled();
            if (notifyLauncher) {
                notifyLauncherRailChanged(railPref);
            }
            android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
            Diag.data(this, "RAIL", "none-window windowPresent=false"
                    + " home_foreground=" + (home ? 1 : 0)
                    + " navRailEnabled=" + railPref
                    + " display metrics=" + dm.widthPixels + "x" + dm.heightPixels);
            if (!home && !mNonHomeDiagLogged) {
                mNonHomeDiagLogged = true;
                Diag.data(this, "RAIL.nonhome", "none-window windowPresent=false home_foreground=0"
                        + " display metrics=" + dm.widthPixels + "x" + dm.heightPixels
                        + " dm.widthPixels=" + dm.widthPixels);
            }
        } catch (Throwable t) {
            Log.w(TAG, "reconcileRailState failed: " + t);
        }
    }

    private void notifyLauncherRailChanged(boolean enabled) {
        try {
            Intent intent = new Intent(ACTION_RAIL_CHANGED);
            intent.setPackage(getPackageName());
            intent.putExtra(EXTRA_RAIL_ENABLED, enabled);
            sendBroadcast(intent);
        } catch (Throwable t) {
            Log.w(TAG, "broadcast rail changed failed: " + t);
        }
    }

    /** Edge strips live in the launcher process. This stays for tests that assert SystemUI does not add a second set. */
    public GestureNavigation getGestureNavigationForTest() {
        return null;
    }

    /** Exposed for unit tests to trigger one watchdog health-check pass deterministically. */
    void runWatchdogCheckForTest() {
        runWatchdogCheck();
    }

    // ---------------------------------------------------------- three-finger screenshot

    /**
     * Global three-finger swipe-down → screenshot.
     *
     * <p>The gesture comes from an input <em>mirror</em> channel registered here in the SystemUI
     * process, not from an overlay window: a full-screen window would swallow every touch meant
     * for the desktop, the cards or CarPlay. Because the mirror sees events above every window,
     * this keeps working on the launcher, in third-party apps and inside CarPlay's host activity.
     *
     * <p>{@code cardeck_three_finger=0} turns it off (an observer restarts it live).
     */
    private void attachThreeFingerScreenshot() {
        if (mThreeFingerObserver == null) {
            mThreeFingerObserver = new ContentObserver(mHandler) {
                @Override
                public void onChange(boolean selfChange) {
                    Log.i(TAG, "cardeck_three_finger changed");
                    applyThreeFingerEnabled();
                }
            };
            com.android.systemui.core.perf.MainThreadAndObservers.registerSystemObserversSafe(
                    this, mThreeFingerObserver, "cardeck_three_finger");
        }
        applyThreeFingerEnabled();
    }

    /** Starts or stops the monitor without dropping the setting observer. */
    private void applyThreeFingerEnabled() {
        boolean enabled = true;
        try {
            enabled = Settings.System.getInt(getContentResolver(), "cardeck_three_finger", 1) != 0;
        } catch (Throwable ignored) {
            enabled = true;
        }
        if (!enabled) {
            if (mThreeFingerScreenshot != null) {
                mThreeFingerScreenshot.stop();
                mThreeFingerScreenshot = null;
            }
            Log.i(TAG, "three-finger screenshot disabled (cardeck_three_finger=0)");
            return;
        }
        if (mThreeFingerScreenshot != null && mThreeFingerScreenshot.isRunning()) {
            return;
        }
        if (mThreeFingerScreenshot != null) {
            mThreeFingerScreenshot.stop();
            mThreeFingerScreenshot = null;
        }
        mThreeFingerScreenshot = new ThreeFingerScreenshot(this,
                new ThreeFingerScreenshot.Trigger() {
                    @Override
                    public void onThreeFingerSwipeDown() {
                        ScreenshotTaker.capture(SystemUIService.this);
                    }
                });
        mThreeFingerScreenshot.start();
    }

    private void detachThreeFingerScreenshot() {
        if (mThreeFingerObserver != null) {
            com.android.systemui.core.perf.MainThreadAndObservers
                    .unregisterObserverSafe(this, mThreeFingerObserver);
            mThreeFingerObserver = null;
        }
        if (mThreeFingerScreenshot == null) {
            return;
        }
        mThreeFingerScreenshot.stop();
        mThreeFingerScreenshot = null;
    }

    /** {@code cardeck_nav_rail}/{@code cardeck_gesture_nav} can be flipped at runtime with settings put. */
    private void attachNavModeObserver() {
        if (mNavModeObserver != null) {
            return;
        }
        mNavModeObserver = new ContentObserver(mHandler) {
            @Override
            public void onChange(boolean selfChange) {
                onChange(selfChange, null);
            }

            @Override
            public void onChange(boolean selfChange, Uri uri) {
                String key = uri == null ? null : uri.getLastPathSegment();
                if ("cardeck_home_foreground".equals(key)) {
                    // Desktop in/out of the foreground: sync left-edge gesture and log metrics.
                    reconcileRailState(false);
                    return;
                }
                if ("cardeck_nav_rail".equals(key)) {
                    // Launcher owns the rail view; notify it and sync left-edge gesture only.
                    Log.i(TAG, "cardeck_nav_rail changed -> notifying launcher (none-window)");
                    reconcileRailState(true);
                    return;
                }
                Log.i(TAG, "nav mode setting changed (" + key + ") -> launcher owns gesture strips");
                reconcileRailState(true);
            }
        };
        com.android.systemui.ui.CarDeckSettings.registerObserver(this, "cardeck_nav_rail", mNavModeObserver);
        com.android.systemui.ui.CarDeckSettings.registerObserver(this, "cardeck_gesture_nav", mNavModeObserver);
        com.android.systemui.ui.CarDeckSettings.registerObserver(this, "cardeck_home_foreground", mNavModeObserver);
    }

    /**
     * Width of the OEM S311 vertical navigation rail: 96 dp at 240 dpi = 144 px
     * ({@code 144 (desktop rail) + 1776 (desktop content) = 1920 px}). Verified against OEM
     * {@code S311WT_SystemUI/res/layout-land/navigation_bar.xml} and {@code BlurryBackground.java:51}.
     */
    static final int OEM_NAV_RAIL_WIDTH_PX = 144;

    /** Whether the desktop-embedded left rail is enabled in Settings.System. */
    private boolean isNavRailEnabled() {
        return com.android.systemui.ui.CarDeckSettings.getInt(this, "cardeck_nav_rail", 1) != 0;
    }

    /** True while CarDeck HomeActivity is in the foreground. */
    private boolean isHomeForeground() {
        return com.android.systemui.ui.CarDeckSettings.getInt(this, "cardeck_home_foreground", 0) != 0;
    }

    private int resolveNavigationBarHeight() {
        int id = getResources().getIdentifier("navigation_bar_size", "dimen", "com.android.systemui");
        if (id <= 0) {
            id = getResources().getIdentifier("navigation_bar_size", "dimen", getPackageName());
        }
        if (id > 0) {
            try {
                int px = getResources().getDimensionPixelSize(id);
                if (px > 0) {
                    return px;
                }
            } catch (Throwable ignored) {
                // fall through to the default below
            }
        }
        return 48;
    }
}





