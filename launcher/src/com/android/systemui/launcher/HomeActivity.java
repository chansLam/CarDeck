package com.android.systemui.launcher;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Intent;
import android.os.Bundle;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;
import android.view.View;
import android.view.ViewTreeObserver;
import android.view.WindowManager;
import com.android.systemui.BuildConfig;
import com.android.systemui.CarDeckActions;
import com.android.systemui.CarDeckApplication;
import com.android.systemui.Diag;
import com.android.systemui.car.CarPackages;
import com.android.systemui.launcher.home.DesktopView;
import com.android.systemui.perf.MemoryBudgetMonitor;
import com.android.systemui.perf.WarmCache;
import com.android.systemui.ui.WallpaperView;

/**
 * Factory desktop parity: {@code com.android.launcherWT.MainActivity} only inflates
 * {@code AppsContentView}; everything else lives in {@code com.autopai.applist}.
 * This is the CarDeck rebuild of that surface, kept in the {@code :launcher} process.
 */
public class HomeActivity extends Activity {
    private static final String TAG = CarDeckApplication.TAG;
    private static boolean speechInitSent;
    /** Written on resume/pause so SystemUI knows when HOME is foreground (shade offset & edge back). */
    private static final String KEY_HOME_FOREGROUND = "cardeck_home_foreground";
    /**
     * Pause and resume must land in order. The shared pool has several threads, so a later
     * {@code 1} can be overwritten by an earlier {@code 0} and the edge gesture stays wrong.
     */
    private static final java.util.concurrent.Executor HOME_FOREGROUND_WRITER =
            com.android.systemui.perf.CarDeckBgPool.newSerialExecutor();

    private DesktopView mDesktop;
    private WallpaperView mStartupWallpaper;
    private ViewTreeObserver.OnPreDrawListener mStartupDrawListener;
    private boolean mResumed;
    private boolean mDestroyed;
    private long mBackgroundFrameElapsedMs = -1L;
    private final Runnable mBuildDesktop = new Runnable() {
        @Override
        public void run() {
            if (!mDestroyed && !isFinishing() && mDesktop == null) {
                mBackgroundFrameElapsedMs = SystemClock.uptimeMillis() - mCreateStartMs;
                logStartupPhase("background_frame", mBackgroundFrameElapsedMs);
                Log.i(TAG, "PERF.home.backgroundBootUptime=" + SystemClock.uptimeMillis());
                buildDesktop();
            }
        }
    };
    private final android.os.Handler mDiagHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    private int mRailSettleTries;
    private final Runnable mSettleRail = new Runnable() {
        @Override
        public void run() {
            if (mDestroyed || isFinishing()) {
                return;
            }
            if (mDesktop != null) {
                mDesktop.applyRailVisibility();
                com.android.systemui.launcher.home.DesktopGestures.start(HomeActivity.this);
            }
            if (mRailSettleTries++ < 4) {
                mDiagHandler.postDelayed(this, 700L);
            }
        }
    };
    private final BroadcastReceiver mSystemUiReadyReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(android.content.Context context, Intent intent) {
            mSystemUiEnsureAttempts = 0;
            mDiagHandler.removeCallbacks(mSystemUiEnsureRunnable);
            CarDeckApplication.note(HomeActivity.this, "HomeActivity SystemUIService ready");
        }
    };
    private boolean mDiagScheduled;
    private long mCreateStartMs;
    private long mOnCreateElapsedMs = -1L;
    private long mFirstFrameElapsedMs = -1L;
    private long mInteractiveElapsedMs = -1L;
    private boolean mInteractiveLogged;
    private final Runnable mDiagResume = new Runnable() {
        @Override
        public void run() {
            if (mDesktop != null) {
                Diag.desktop(HomeActivity.this, mDesktop, "resume");
            }
        }
    };
    private final Runnable mDiagAfter6s = new Runnable() {
        @Override
        public void run() {
            if (mDesktop != null) {
                Diag.desktop(HomeActivity.this, mDesktop, "after 6s");
            }
        }
    };
    private final Runnable mDiagAfter15s = new Runnable() {
        @Override
        public void run() {
            if (mDesktop != null) {
                Diag.desktop(HomeActivity.this, mDesktop, "after 15s");
            }
        }
    };

    @Override
    protected void attachBaseContext(android.content.Context newBase) {
        super.attachBaseContext(newBase);
        com.android.systemui.ProcessCrashLog.install(this,
                com.android.systemui.ProcessCrashLog.FILE_LAUNCHER);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        final long createStartMs = SystemClock.uptimeMillis();
        mCreateStartMs = createStartMs;
        long procStartDeltaMs = Math.max(0L, createStartMs - CarDeckApplication.getProcessStartUptimeMs());
        Log.i(TAG, "PERF.home.procStart=" + procStartDeltaMs);
        Diag.data(this, "PERF.home.procStart", String.valueOf(procStartDeltaMs));

        super.onCreate(savedInstanceState);
        Log.i(TAG, "HomeActivity onCreate");
        CarDeckApplication.note(this, "HomeActivity onCreate");
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                | WindowManager.LayoutParams.FLAG_FULLSCREEN);
        hidePlatformBars();
        // onResume schedules the single throttled HOME probe for this launch.
        WarmCache.start(this);
        com.android.systemui.launcher.home.DesktopGestures.start(this);
        if (!BuildConfig.HAS_SYSTEMUI) {
            com.android.systemui.launcher.home.LauncherOnlyChrome.start(this);
            // Disabling the factory rail happens on the SystemUI thread, so the usable display
            // width only settles a moment later. Re-evaluate a few times: a single 900 ms pass
            // misses the desktop when the first frame is still the wallpaper.
            mDiagHandler.postDelayed(mSettleRail, 900L);
        }
        try {
            CarDeckActions.registerInternalReceiver(this, mSystemUiReadyReceiver,
                    CarDeckActions.ACTION_SYSTEMUI_READY);
        } catch (Throwable t) {
            Log.w(TAG, "register SystemUI ready receiver failed: " + t);
        }
        if (BuildConfig.HAS_SYSTEMUI) {
            // Start the other process in parallel without placing service Binder IPC ahead of draw.
            final android.content.Context appContext = getApplicationContext();
            com.android.systemui.perf.CarDeckBgPool.execute(new Runnable() {
                @Override
                public void run() {
                    try {
                        appContext.startService(new Intent().setClassName(
                                appContext, CarDeckActions.SYSTEMUI_SERVICE_CLASS));
                        CarDeckApplication.note(appContext, "HomeActivity asked for SystemUIService");
                    } catch (Throwable t) {
                        CarDeckApplication.note(appContext, "HomeActivity start SystemUIService failed " + t);
                    }
                }
            });
        }
        preloadDesktopClasses();
        // Submit the real wallpaper before verifying and constructing the card hierarchy on
        // Dalvik. Keep that same bitmap/view for the desktop to avoid a second decode/upload.
        mStartupWallpaper = new WallpaperView(this);
        setContentView(mStartupWallpaper);
        mStartupDrawListener = new ViewTreeObserver.OnPreDrawListener() {
            @Override
            public boolean onPreDraw() {
                mStartupWallpaper.getViewTreeObserver().removeOnPreDrawListener(this);
                mStartupDrawListener = null;
                // A Handler message runs after this traversal has submitted the background.
                // KitKat merges pre-draw listeners when a floating observer attaches, but
                // loses draw listeners registered before attachment.
                mDiagHandler.post(mBuildDesktop);
                return true;
            }
        };
        mStartupWallpaper.getViewTreeObserver().addOnPreDrawListener(mStartupDrawListener);
        mOnCreateElapsedMs = SystemClock.uptimeMillis() - createStartMs;
        Log.i(TAG, "PERF.home.onCreate=" + mOnCreateElapsedMs);
        Diag.data(this, "PERF.home.onCreate", String.valueOf(mOnCreateElapsedMs));
    }

    private void buildDesktop() {
        if (mStartupWallpaper != null && mStartupDrawListener != null) {
            mStartupWallpaper.getViewTreeObserver().removeOnPreDrawListener(mStartupDrawListener);
            mStartupDrawListener = null;
        }
        try {
            long inflateStartMs = SystemClock.uptimeMillis();
            mDesktop = new DesktopView(this, new DesktopView.StartupTiming() {
                @Override
                public void phase(String name, long elapsedMs) {
                    logStartupPhase(name, elapsedMs);
                }
            }, mStartupWallpaper);
            mStartupWallpaper = null;
            setContentView(mDesktop);
            long shellMs = SystemClock.uptimeMillis() - inflateStartMs;
            Log.i(TAG, "PERF.desktop.shell=" + shellMs);
            Diag.data(this, "PERF.desktop.shell", String.valueOf(shellMs));
            CarDeckApplication.note(this, "HomeActivity desktop shell (" + shellMs + "ms)");
            mChromeStartedMs = inflateStartMs;
            if (mResumed) {
                resumeDesktop();
            }
            // Draw useful controls on the shell's first traversal instead of drawing only
            // the wallpaper a second time.
            mountChromeUntil(inflateStartMs + STARTUP_SLICE_BUDGET_MS);
        } catch (Throwable t) {
            CarDeckApplication.note(this, "HomeActivity desktop FAILED " + t);
            throw t instanceof RuntimeException ? (RuntimeException) t : new RuntimeException(t);
        }
    }

    private static final long STARTUP_SLICE_BUDGET_MS = 6L;
    private long mChromeStartedMs;
    private final Runnable mMountChrome = () ->
            mountChromeUntil(SystemClock.uptimeMillis() + STARTUP_SLICE_BUDGET_MS);

    private void mountChromeUntil(long deadline) {
        if (mDestroyed || isFinishing() || mDesktop == null) return;
        // Each piece is indivisible. Only start another one while we have frame time left.
        try {
            while (mDesktop.mountNextStartupSlice()) {
                if (SystemClock.uptimeMillis() >= deadline) {
                    scheduleAfterDesktopFrame(mMountChrome);
                    return;
                }
            }
        } catch (Throwable t) {
            CarDeckApplication.note(this, "HomeActivity desktop slice FAILED " + t);
            throw t instanceof RuntimeException ? (RuntimeException) t : new RuntimeException(t);
        }
        long inflateMs = SystemClock.uptimeMillis() - mChromeStartedMs;
        Log.i(TAG, "PERF.desktop.inflate=" + inflateMs);
        Diag.data(this, "PERF.desktop.inflate", String.valueOf(inflateMs));
        CarDeckApplication.note(this, "HomeActivity desktop inflated (" + inflateMs + "ms)");
        watchDesktopFirstFrame();
        mDesktop.invalidate();
    }

    /** Runs {@code next} after the desktop's current frame has been submitted. */
    private void scheduleAfterDesktopFrame(final Runnable next) {
        if (mDesktop == null) {
            return;
        }
        final ViewTreeObserver vto = mDesktop.getViewTreeObserver();
        if (vto == null || !vto.isAlive()) {
            mDiagHandler.post(next);
            return;
        }
        vto.addOnPreDrawListener(new ViewTreeObserver.OnPreDrawListener() {
            @Override
            public boolean onPreDraw() {
                ViewTreeObserver current = mDesktop != null ? mDesktop.getViewTreeObserver() : null;
                if (current != null && current.isAlive()) {
                    current.removeOnPreDrawListener(this);
                }
                if (!mDestroyed && !isFinishing()) {
                    mDiagHandler.post(next);
                }
                return true;
            }
        });
    }

    private void watchDesktopFirstFrame() {
        if (mDesktop == null) {
            return;
        }
        final long createStartMs = mCreateStartMs;
        final ViewTreeObserver vto = mDesktop.getViewTreeObserver();
        if (vto == null || !vto.isAlive()) {
            markInteractiveIfNeeded();
            return;
        }
        vto.addOnPreDrawListener(new ViewTreeObserver.OnPreDrawListener() {
            @Override
            public boolean onPreDraw() {
                ViewTreeObserver current = mDesktop.getViewTreeObserver();
                if (current != null && current.isAlive()) {
                    current.removeOnPreDrawListener(this);
                }
                long firstFrameMs = Math.max(0L, SystemClock.uptimeMillis() - createStartMs);
                mFirstFrameElapsedMs = firstFrameMs;
                Log.i(TAG, "PERF.desktop.firstFrame=" + firstFrameMs);
                Diag.data(HomeActivity.this, "PERF.desktop.firstFrame", String.valueOf(firstFrameMs));
                Log.i(TAG, "PERF.home.firstFrame=" + firstFrameMs);
                Diag.data(HomeActivity.this, "PERF.home.firstFrame", String.valueOf(firstFrameMs));
                mDiagHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        markInteractiveIfNeeded();
                    }
                });
                return true;
            }
        });
    }

    /** Verify the desktop classes on a background thread before the main thread has to build them. */
    private void preloadDesktopClasses() {
        final ClassLoader loader = getClassLoader();
        com.android.systemui.perf.CarDeckBgPool.execute(new Runnable() {
            @Override
            public void run() {
                String[] names = {
                        "com.android.systemui.launcher.home.StatusClusterView",
                        "com.android.systemui.launcher.home.WidgetsPage",
                        "com.android.systemui.launcher.home.CarOutlineView",
                        "com.android.systemui.ui.DesktopRailView",
                        "com.android.systemui.statusbar.phone.RailController",
                        "com.android.systemui.ui.GlassSurface"
                };
                for (int i = 0; i < names.length; i++) {
                    try {
                        Class.forName(names[i], true, loader);
                    } catch (Throwable ignored) {
                    }
                }
            }
        });
    }

    private void markInteractiveIfNeeded() {
        if (mInteractiveLogged || mDestroyed || isFinishing()) {
            return;
        }
        mInteractiveLogged = true;
        mInteractiveElapsedMs = Math.max(0L, SystemClock.uptimeMillis() - mCreateStartMs);
        Log.i(TAG, "PERF.home.interactive=" + mInteractiveElapsedMs);
        Diag.data(this, "PERF.home.interactive", String.valueOf(mInteractiveElapsedMs));
        CarDeckApplication.note(this, "HomeActivity desktop ready (" + mInteractiveElapsedMs
                + "ms) bootUptime=" + SystemClock.uptimeMillis());
        try {
            reportFullyDrawn();
        } catch (Throwable ignored) {
            // Some KitKat ROMs require UPDATE_DEVICE_STATS for the framework report.
        }
        if (mDesktop != null) {
            mDesktop.onFirstFramePainted();
            logStartupPhase("wallpaper_decode", mDesktop.getWallpaperRebuildMsForStartup());
            logStartupPhase("glass_shader_compile",
                    com.android.systemui.ui.GlassSurface.getStartupDrawMs());
        }
        MemoryBudgetMonitor.checkAsync(this, MemoryBudgetMonitor.MODULE_LAUNCHER, 2500L);
    }

    private void logStartupPhase(String name, long elapsedMs) {
        long value = Math.max(0L, elapsedMs);
        Log.i(TAG, "PERF.home.phase." + name + "=" + value + "ms");
        Diag.data(this, "PERF.home.phase." + name, String.valueOf(value));
        CarDeckApplication.note(this, "HomeActivity phase " + name + " (" + value + "ms)");
    }

    /** Exposed for unit tests to verify 4-stage cold-start telemetry (2.3). */
    public long getOnCreateElapsedMsForTest() {
        return mOnCreateElapsedMs;
    }

    public long getFirstFrameElapsedMsForTest() {
        return mFirstFrameElapsedMs;
    }

    public long getInteractiveElapsedMsForTest() {
        return mInteractiveElapsedMs;
    }

    private static final long[] SYSTEMUI_ENSURE_RETRY_MS = {2000L, 4000L, 8000L};
    private int mSystemUiEnsureAttempts;
    private final Runnable mSystemUiEnsureRunnable = new Runnable() {
        @Override
        public void run() {
            if (isFinishing() || !BuildConfig.HAS_SYSTEMUI) {
                return;
            }
            ensureSystemUiServiceAlive("retry#" + mSystemUiEnsureAttempts);
        }
    };

    private boolean isSystemUiServiceAlive() {
        try {
            android.app.ActivityManager am = (android.app.ActivityManager)
                    getSystemService(ACTIVITY_SERVICE);
            if (am == null) {
                return false;
            }
            java.util.List<android.app.ActivityManager.RunningServiceInfo> services =
                    am.getRunningServices(100);
            if (services == null) {
                return false;
            }
            String pkg = getPackageName();
            for (android.app.ActivityManager.RunningServiceInfo s : services) {
                if (s != null && s.service != null
                        && pkg.equals(s.service.getPackageName())
                        && s.service.getClassName().contains("SystemUIService")) {
                    return s.pid != 0;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private void ensureSystemUiServiceAlive(String trigger) {
        if (!BuildConfig.HAS_SYSTEMUI || isFinishing()) {
            return;
        }
        if (isSystemUiServiceAlive()) {
            mSystemUiEnsureAttempts = 0;
            return;
        }
        if (CarDeckApplication.isMultiDexBlockedThisBoot()) {
            CarDeckApplication.note(HomeActivity.this,
                    "HomeActivity stopped SystemUIService retries (" + trigger
                            + "): multidex blocked this boot");
            mDiagHandler.removeCallbacks(mSystemUiEnsureRunnable);
            return;
        }
        try {
            // stopService first clears the KitKat "gave up after 4 crashes" service record;
            // without it startService is silently ignored and SystemUI never comes back.
            com.android.systemui.SystemUiRecovery.resetAndStart(HomeActivity.this, trigger);
        } catch (Throwable t) {
            CarDeckApplication.note(HomeActivity.this,
                    "HomeActivity start SystemUIService failed (" + trigger + ") " + t);
        }
        if (mSystemUiEnsureAttempts + 1 < SYSTEMUI_ENSURE_RETRY_MS.length) {
            mSystemUiEnsureAttempts++;
            mDiagHandler.removeCallbacks(mSystemUiEnsureRunnable);
            mDiagHandler.postDelayed(mSystemUiEnsureRunnable,
                    SYSTEMUI_ENSURE_RETRY_MS[mSystemUiEnsureAttempts]);
        } else {
            mSystemUiEnsureAttempts++;
            // All retries spent: persist the logcat buffer while the crash stack is still hot.
            CarDeckApplication.note(HomeActivity.this,
                    "HomeActivity SystemUIService still dead after retries (" + trigger + ")");
            com.android.systemui.perf.CarDeckBgPool.execute(new Runnable() {
                @Override
                public void run() {
                    com.android.systemui.SystemUiRecovery.captureStartFailure(
                            getApplicationContext(), "home-retry-exhausted");
                }
            });
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (!speechInitSent && SystemClock.elapsedRealtime() < 40_000L) {
            try {
                sendBroadcast(new Intent(CarPackages.SPEECH + ".engine_init_broadcast")
                        .setPackage(CarPackages.SPEECH));
                speechInitSent = true;
            } catch (RuntimeException unavailable) {
                Log.w(TAG, "Speech engine init unavailable", unavailable);
            }
        }
        mResumed = true;
        hidePlatformBars();
        CarDeckApplication.note(this, "HomeActivity onResume");
        setHomeForeground(true);
        // A factory launcher running as system uid can rewrite the preferred HOME record at any
        // time; re-assert it here (throttled, and only when the probe no longer resolves here).
        com.android.systemui.car.HomeRole.ensureClaimed(this);
        if (mDesktop != null) {
            resumeDesktop();
        }
        if (BuildConfig.HAS_SYSTEMUI) {
            mSystemUiEnsureAttempts = 0;
            mDiagHandler.removeCallbacks(mSystemUiEnsureRunnable);
            mDiagHandler.postDelayed(mSystemUiEnsureRunnable, SYSTEMUI_ENSURE_RETRY_MS[0]);
        }
        // Run the field view-tree snapshots once per cold start well after the desktop has settled,
        // rather than stacking duplicate walks on every resume.
        if (!mDiagScheduled) {
            mDiagScheduled = true;
            mDiagHandler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    if (!isFinishing()) {
                        com.android.systemui.softsettings.UpdatePrompt.maybeOffer(HomeActivity.this);
                    }
                }
            }, 8000L);
            mDiagHandler.postDelayed(mDiagResume, 10000L);
            mDiagHandler.postDelayed(mDiagAfter6s, 20000L);
            mDiagHandler.postDelayed(mDiagAfter15s, 35000L);
        }
    }

    private void resumeDesktop() {
        long dataStartMs = SystemClock.uptimeMillis();
        mDesktop.onResume();
        logStartupPhase("data_ingest", SystemClock.uptimeMillis() - dataStartMs);
    }

    @Override
    protected void onPause() {
        mResumed = false;
        mDiagHandler.removeCallbacks(mSystemUiEnsureRunnable);
        if (mDesktop != null) {
            mDesktop.onPause();
        }
        setHomeForeground(false);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        mDestroyed = true;
        mDiagHandler.removeCallbacksAndMessages(null);
        if (mStartupWallpaper != null) {
            if (mStartupDrawListener != null) {
                mStartupWallpaper.getViewTreeObserver().removeOnPreDrawListener(mStartupDrawListener);
            }
            mStartupWallpaper.release();
            mStartupWallpaper = null;
        }
        if (mDesktop != null) {
            mDesktop.onDestroy();
        }
        try {
            unregisterReceiver(mSystemUiReadyReceiver);
        } catch (Throwable ignored) {
        }
        super.onDestroy();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            hidePlatformBars();
        }
    }

    /** The emulator keeps its own status and gesture bars; the car UI is the system UI here. */
    private void hidePlatformBars() {
        View decor = getWindow().getDecorView();
        decor.setSystemUiVisibility(View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                | View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
    }

    @Override
    public void onBackPressed() {
        // Factory MainActivity swallows BACK: the desktop is the bottom of the stack.
    }

    /**
     * Hardware and steering-wheel volume keys land on the desktop because it owns the focus.
     * Consume them and hand the step to SystemUI so our own HUD appears instead of the platform's
       * AOSP {@code Volume control} dialog (which this ROM never feeds from {@code volume_music}).
       * SystemUI then drives the MCU 0..40 channel over {@code coagent.settings} — the same path
       * the firmware's own volume keys use — rather than only Android's quieter STREAM_MUSIC.
     */
    @Override
    public boolean dispatchKeyEvent(android.view.KeyEvent event) {
        if (!BuildConfig.HAS_SYSTEMUI) {
            return super.dispatchKeyEvent(event);
        }
        int code = event.getKeyCode();
        if (code == android.view.KeyEvent.KEYCODE_VOLUME_UP
                || code == android.view.KeyEvent.KEYCODE_VOLUME_DOWN
                || code == android.view.KeyEvent.KEYCODE_VOLUME_MUTE) {
            if (event.getAction() == android.view.KeyEvent.ACTION_DOWN) {
                int dir = code == android.view.KeyEvent.KEYCODE_VOLUME_UP ? 1
                        : code == android.view.KeyEvent.KEYCODE_VOLUME_DOWN ? -1 : 0;
                try {
                    Intent i = new Intent(CarDeckActions.ACTION_VOLUME);
                    i.setClassName(this, CarDeckActions.SYSTEMUI_SERVICE_CLASS);
                    i.putExtra(CarDeckActions.EXTRA_VOLUME_DIR, dir);
                    startService(i);
                } catch (Throwable t) {
                    Log.w(TAG, "volume command failed: " + t);
                }
            }
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    private void setHomeForeground(boolean foreground) {
        final int value = foreground ? 1 : 0;
        final android.content.Context appCtx = getApplicationContext();
        final android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
        final int w = dm.widthPixels;
        final int h = dm.heightPixels;
        HOME_FOREGROUND_WRITER.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    com.android.systemui.ui.CarDeckSettings.putInt(appCtx, KEY_HOME_FOREGROUND, value);
                    Diag.data(appCtx, "RAIL.home", "home_foreground=" + value
                            + " display metrics=" + w + "x" + h);
                } catch (Throwable t) {
                    Log.w(TAG, "home foreground flag failed: " + t);
                }
            }
        });
    }
}
