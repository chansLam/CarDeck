package com.android.systemui.statusbar.phone;

import android.app.ActivityManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.PixelFormat;
import android.graphics.drawable.Drawable;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.android.systemui.R;
import com.android.systemui.bridge.WindowTypes;
import com.android.systemui.notification.NotificationRecord;
import com.android.systemui.notification.NotificationStack;
import com.android.systemui.statusbar.StatusBarIconView;

import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The factory status-bar strip, shown whenever the desktop's own cluster is not on screen.
 *
 * <p>Notification icons and the ticker come from {@link NotificationStack}. A tap on the clock
 * sends {@code android.intent.action.QUICK_CLOCK}, the same intent the factory clock uses.
 * On {@code HomeActivity} the window is removed so it does not cover the desktop cluster.
 */
public final class CarStatusBar implements NotificationStack.Listener {
    private static final String TAG = "CarDeck.StatusBar";
    private static final int HEIGHT_PX = 48;
    private static final int MAX_ICONS = 8;
    private static final long TICKER_MS = 3000L;
    private static final long POLL_MS = 1000L;

    private static CarStatusBar sInstance;

    private final Context mContext;
    private final WindowManager mWindowManager;
    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private PhoneStatusBarView mBar;
    private IconMerger mIcons;
    private TextView mTicker;
    private boolean mAdded;
    private boolean mHome;
    private int mProbeGeneration;
    private final ExecutorService mProbe = Executors.newSingleThreadExecutor(new java.util.concurrent.ThreadFactory() {
        @Override
        public Thread newThread(Runnable runnable) {
            Thread thread = new Thread(runnable, "cardeck-statusbar");
            thread.setDaemon(true);
            return thread;
        }
    });

    private final Runnable mPoll = new Runnable() {
        @Override
        public void run() {
            final int generation = mProbeGeneration;
            if (mProbe.isShutdown()) {
                return;
            }
            try {
                mProbe.execute(new Runnable() {
                    @Override
                    public void run() {
                        final boolean home = isHome();
                        mHandler.post(new Runnable() {
                            @Override
                            public void run() {
                                if (generation != mProbeGeneration) {
                                    return;
                                }
                                if (home != mHome) {
                                    mHome = home;
                                    if (home) {
                                        detach();
                                    } else {
                                        attach();
                                    }
                                }
                                mHandler.postDelayed(mPoll, POLL_MS);
                            }
                        });
                    }
                });
            } catch (java.util.concurrent.RejectedExecutionException ignored) {
            }
        }
    };

    private final Runnable mHideTicker = new Runnable() {
        @Override
        public void run() {
            if (mTicker != null) {
                mTicker.setVisibility(View.GONE);
            }
            if (mIcons != null) {
                mIcons.setVisibility(View.VISIBLE);
            }
        }
    };

    private CarStatusBar(Context context) {
        mContext = context.getApplicationContext() != null
                ? context.getApplicationContext() : context;
        mWindowManager = (WindowManager) mContext.getSystemService(Context.WINDOW_SERVICE);
    }

    public static synchronized void start(Context context) {
        if (context == null) {
            return;
        }
        if (sInstance == null) {
            sInstance = new CarStatusBar(context);
        }
        sInstance.ensure();
    }

    public static synchronized void stop() {
        if (sInstance != null) {
            CarStatusBar bar = sInstance;
            sInstance = null;
            bar.shutdown();
        }
    }

    private void ensure() {
        NotificationStack.get().addListener(this);
        mHandler.removeCallbacks(mPoll);
        mProbeGeneration++;
        mHandler.post(mPoll);
    }

    private void shutdown() {
        mProbeGeneration++;
        NotificationStack.get().removeListener(this);
        mHandler.removeCallbacks(mPoll);
        mHandler.removeCallbacks(mHideTicker);
        mProbe.shutdownNow();
        detach();
    }

    private void attach() {
        if (mAdded || mWindowManager == null) {
            return;
        }
        PhoneStatusBarView bar = (PhoneStatusBarView) android.view.LayoutInflater.from(mContext)
                .inflate(R.layout.status_bar, null);
        bar.setPanelGestureListener(new PhoneStatusBarView.PanelGestureListener() {
            @Override
            public void onExpandRequested() {
                openShade();
            }

            @Override
            public void onCollapseRequested() {
                collapseShade();
            }
        });
        bar.setClockTapListener(new Runnable() {
            @Override
            public void run() {
                openClock();
            }
        });
        View icons = bar.findViewById(R.id.notificationIcons);
        View more = bar.findViewById(R.id.moreIcon);
        View signal = bar.findViewById(R.id.signal_cluster);
        View clock = bar.findViewById(R.id.clock);
        if (icons != null) {
            icons.setVisibility(View.VISIBLE);
        }
        if (signal != null) {
            signal.setVisibility(View.VISIBLE);
        }
        if (clock != null) {
            clock.setVisibility(View.VISIBLE);
        }
        if (icons instanceof IconMerger) {
            mIcons = (IconMerger) icons;
            mIcons.setMoreView(more);
            mIcons.setMaxIcons(MAX_ICONS);
        }
        TextView ticker = new TextView(mContext);
        ticker.setVisibility(View.GONE);
        ticker.setSingleLine(true);
        ticker.setTextColor(0xFFFFFFFF);
        ticker.setTextSize(14);
        ticker.setGravity(Gravity.CENTER_VERTICAL);
        bar.addView(ticker, new android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT));
        mTicker = ticker;
        mBar = bar;
        rebuildIcons();
        WindowManager.LayoutParams lp = params(WindowTypes.TYPE_STATUS_BAR);
        if (!add(bar, lp)) {
            lp = params(WindowTypes.TYPE_SYSTEM_OVERLAY);
            if (!add(bar, lp)) {
                lp = params(WindowTypes.TYPE_APPLICATION_OVERLAY);
                if (!add(bar, lp)) {
                    Log.w(TAG, "status bar window rejected");
                    mBar = null;
                    return;
                }
            }
        }
        mAdded = true;
        Log.i(TAG, "status bar shown");
    }

    private boolean add(View view, WindowManager.LayoutParams lp) {
        try {
            mWindowManager.addView(view, lp);
            return true;
        } catch (Throwable t) {
            try {
                mWindowManager.removeView(view);
            } catch (Throwable ignored) {
            }
            return false;
        }
    }

    private void detach() {
        mHandler.removeCallbacks(mHideTicker);
        if (mBar != null && mWindowManager != null) {
            try {
                mWindowManager.removeView(mBar);
            } catch (Throwable ignored) {
            }
        }
        mBar = null;
        mIcons = null;
        mTicker = null;
        mAdded = false;
    }

    private WindowManager.LayoutParams params(int type) {
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT, HEIGHT_PX, type,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP;
        lp.setTitle("CarDeckStatusBar");
        return lp;
    }

    private void rebuildIcons() {
        if (mIcons == null) {
            return;
        }
        mIcons.removeAllViews();
        List<NotificationRecord> active = NotificationStack.get().getActive();
        int shown = 0;
        for (int i = 0; i < active.size() && shown < MAX_ICONS; i++) {
            NotificationRecord record = active.get(i);
            if (record.notification == null || record.notification.icon == 0) {
                continue;
            }
            Drawable icon = loadIcon(record);
            if (icon == null) {
                continue;
            }
            StatusBarIconView view = new StatusBarIconView(mContext);
            view.setIcon(icon);
            int size = HEIGHT_PX;
            mIcons.addView(view, new LinearLayout.LayoutParams(size, LinearLayout.LayoutParams.MATCH_PARENT));
            shown++;
        }
    }

    private Drawable loadIcon(NotificationRecord record) {
        try {
            return mContext.getPackageManager().getDrawable(
                    record.pkg, record.notification.icon, null);
        } catch (Throwable t) {
            return null;
        }
    }

    private void showTicker(NotificationRecord record) {
        if (mTicker == null || record == null || record.notification == null) {
            return;
        }
        CharSequence text = record.notification.tickerText;
        if (text == null || text.length() == 0) {
            text = record.title();
        }
        if (text == null || text.length() == 0) {
            return;
        }
        mTicker.setText(text);
        mTicker.setVisibility(View.VISIBLE);
        if (mIcons != null) {
            mIcons.setVisibility(View.INVISIBLE);
        }
        mHandler.removeCallbacks(mHideTicker);
        mHandler.postDelayed(mHideTicker, TICKER_MS);
    }

    private void openClock() {
        try {
            Intent intent = new Intent("android.intent.action.QUICK_CLOCK");
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            mContext.startActivity(intent);
        } catch (Throwable t) {
            Log.w(TAG, "QUICK_CLOCK failed: " + t);
            openShade();
        }
    }

    private void openShade() {
        try {
            Intent intent = new Intent(com.android.systemui.CarDeckActions.ACTION_PANEL);
            intent.setPackage(mContext.getPackageName());
            intent.putExtra(com.android.systemui.CarDeckActions.EXTRA_PANEL_SHOW, true);
            mContext.startService(intent);
        } catch (Throwable t) {
            Log.w(TAG, "expand failed: " + t);
        }
    }

    private void collapseShade() {
        try {
            Intent intent = new Intent(com.android.systemui.CarDeckActions.ACTION_PANEL);
            intent.setPackage(mContext.getPackageName());
            intent.putExtra(com.android.systemui.CarDeckActions.EXTRA_PANEL_SHOW, false);
            mContext.startService(intent);
        } catch (Throwable t) {
            Log.w(TAG, "collapse failed: " + t);
        }
    }

    private boolean isHome() {
        try {
            ActivityManager am = (ActivityManager) mContext.getSystemService(Context.ACTIVITY_SERVICE);
            if (am == null) {
                return true;
            }
            List<ActivityManager.RunningTaskInfo> tasks = am.getRunningTasks(1);
            if (tasks == null || tasks.isEmpty() || tasks.get(0).topActivity == null) {
                return true;
            }
            String cls = tasks.get(0).topActivity.getClassName();
            return cls != null && cls.endsWith("HomeActivity");
        } catch (Throwable t) {
            return true;
        }
    }

    @Override
    public void onNotificationsChanged(NotificationRecord added, NotificationRecord removed) {
        mHandler.post(new Runnable() {
            @Override
            public void run() {
                rebuildIcons();
                if (added != null) {
                    showTicker(added);
                }
            }
        });
    }
}
