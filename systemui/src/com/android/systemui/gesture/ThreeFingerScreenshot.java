package com.android.systemui.gesture;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.util.Log;
import android.view.InputChannel;
import android.view.InputEvent;
import android.view.InputEventReceiver;
import android.view.MotionEvent;

import com.android.systemui.BuildConfig;
import com.android.systemui.bridge.GestureMonitorBridge;

/**
 * Global three-finger swipe-down → screenshot.
 *
 * <p>Runs entirely on a mirror input channel ({@link GestureMonitorBridge}) so it works above the
 * launcher, the cards, CarPlay's full-screen host and any third-party app, while never consuming
 * the touch: the mirror gets a copy, the app underneath keeps its own event stream.
 *
 * <p>Recognition: the third finger must land within {@code START_SPREAD_MS} of the first, and the
 * three-finger centroid has to travel {@code DISTANCE_RATIO} of the screen <em>height</em> downward
 * within {@code SWIPE_WINDOW_MS}. Width is irrelevant on a 1920×720 panel, so the threshold is
 * height-based. One shot per gesture, then a cooldown.
 */
public final class ThreeFingerScreenshot {
    private static final String TAG = "CarDeck.ThreeFinger";
    private static final boolean DEBUG = false;

    /** Fired once per recognised gesture; the callback runs on the monitor thread. */
    public interface Trigger {
        void onThreeFingerSwipeDown();
    }

    /** Test hook: {@code adb shell am broadcast -a com.android.systemui.cardeck.TRIGGER_SCREENSHOT}. */
    public static final String ACTION_TRIGGER = "com.android.systemui.cardeck.TRIGGER_SCREENSHOT";

    private static final int DISPLAY_ID = 0;
    private static final long START_SPREAD_MS = 400L;
    private static final long SWIPE_WINDOW_MS = 800L;
    private static final float DISTANCE_RATIO = 0.12f;
    private static final float RELEASE_RATIO = 0.8f;
    private static final long COOLDOWN_MS = 700L;

    private final Context mContext;
    private final Trigger mTrigger;
    private final int mDistancePx;

    private MonitorSession mMonitor;
    private BroadcastReceiver mTestReceiver;
    private volatile boolean mRunning;
    private int mOpenAttempts;
    /** Bumped by {@link #stop()} so a failed-open retry cannot revive a detached monitor. */
    private volatile int mSession;

    private long mFirstDownTime;
    private long mArmTime;
    private long mLastFireTime;
    private float mStartAvgY;
    private float mLastDy;
    private boolean mArmed;
    private boolean mFired;

    public ThreeFingerScreenshot(Context context, Trigger trigger) {
        mContext = context.getApplicationContext();
        mTrigger = trigger;
        float density = 1f; // 设计基准=物理像素, 不再乘 density
        int heightPx = context.getResources().getDisplayMetrics().heightPixels;
        mDistancePx = Math.max((int) (48 * density), (int) (heightPx * DISTANCE_RATIO));
        Log.i(TAG, "ready distance=" + mDistancePx + "px of " + heightPx + "px height");
    }

    public boolean isRunning() {
        return mRunning;
    }

    public synchronized void start() {
        if (mRunning) {
            return;
        }
        int session = ++mSession;
        mOpenAttempts = 0;
        resetGesture();
        mFirstDownTime = 0;
        openMonitor(session);
        registerTestReceiver(session);
    }

    private void openMonitor(int session) {
        MonitorSession monitor = new MonitorSession(session);
        mMonitor = monitor;
        mRunning = true;
        monitor.handler.post(monitor::open);
    }

    private void scheduleReopen(final int session) {
        if (++mOpenAttempts > 3) {
            return;
        }
        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            synchronized (ThreeFingerScreenshot.this) {
                if (session != mSession || mRunning) {
                    return;
                }
                Log.i(TAG, "retrying three-finger monitor, attempt " + mOpenAttempts);
                openMonitor(session);
            }
        }, 3000L);
    }

    public synchronized void stop() {
        mSession++;
        MonitorSession monitor = mMonitor;
        mMonitor = null;
        mRunning = false;
        unregisterTestReceiver();
        if (monitor != null) {
            monitor.handler.post(monitor::close);
            Log.i(TAG, "three-finger monitor detached");
        }
    }

    // Receiver and channel are accessed only on this monitor's handler.
    private final class MonitorSession {
        final int session;
        final HandlerThread thread = new HandlerThread("cardeck-three-finger");
        final Handler handler;
        InputChannel channel;
        MonitorReceiver receiver;

        MonitorSession(int session) {
            this.session = session;
            thread.start();
            handler = new Handler(thread.getLooper());
        }

        void open() {
            if (session != mSession) {
                return;
            }
            try {
                channel = GestureMonitorBridge.open("cardeck-three-finger", DISPLAY_ID);
                synchronized (ThreeFingerScreenshot.this) {
                    if (session != mSession) {
                        return;
                    }
                    if (channel != null) {
                        receiver = new MonitorReceiver(channel, handler.getLooper(), session);
                        mOpenAttempts = 0;
                        Log.i(TAG, "three-finger monitor attached");
                        return;
                    }
                }
                Log.w(TAG, "mirror channel unavailable");
            } catch (Throwable t) {
                Log.w(TAG, "mirror monitor open failed: " + t);
            }
            synchronized (ThreeFingerScreenshot.this) {
                if (session == mSession) {
                    close();
                    mMonitor = null;
                    mRunning = false;
                    scheduleReopen(session);
                }
            }
        }

        void close() {
            if (receiver != null) {
                receiver.disposeQuietly();
            }
            if (channel != null) {
                try {
                    channel.dispose();
                } catch (Throwable t) {
                    Log.w(TAG, "channel dispose failed: " + t);
                }
            }
            thread.quitSafely();
        }
    }

    // ------------------------------------------------------------------ recognition

    /** Reads a copy of every global touch; never consumes it. */
    private final class MonitorReceiver extends InputEventReceiver {
        private final int mReceiverSession;

        MonitorReceiver(InputChannel channel, Looper looper, int session) {
            super(channel, looper);
            mReceiverSession = session;
        }

        @Override
        public void onInputEvent(InputEvent event, int flags) {
            handle(event);
        }

        @Override
        public void onInputEvent(InputEvent event) {
            handle(event);
        }

        private void handle(InputEvent event) {
            try {
                synchronized (ThreeFingerScreenshot.this) {
                    if (mReceiverSession == mSession && event instanceof MotionEvent) {
                        inspect((MotionEvent) event);
                    }
                }
            } catch (Throwable t) {
                Log.w(TAG, "gesture handling failed: " + t);
            } finally {
                try {
                    finishInputEvent(event, false);
                } catch (Throwable ignored) {
                    // channel already disposed
                }
            }
        }

        void disposeQuietly() {
            try {
                dispose();
            } catch (Throwable t) {
                Log.w(TAG, "receiver dispose failed: " + t);
            }
        }
    }

    private void inspect(MotionEvent ev) {
        int action = ev.getActionMasked();
        long now = ev.getEventTime();
        switch (action) {
            case MotionEvent.ACTION_DOWN:
                resetGesture();
                mFirstDownTime = now;
                break;
            case MotionEvent.ACTION_POINTER_DOWN:
                if (ev.getPointerCount() == 3) {
                    if (now - mFirstDownTime <= START_SPREAD_MS) {
                        mArmed = true;
                        mArmTime = now;
                        mStartAvgY = averageY(ev);
                        mLastDy = 0f;
                        if (DEBUG) {
                            Log.d(TAG, "armed: 3 pointers, spread=" + (now - mFirstDownTime) + "ms"
                                    + " startY=" + mStartAvgY);
                        }
                    } else if (DEBUG) {
                        Log.d(TAG, "ignored: fingers landed " + (now - mFirstDownTime) + "ms apart");
                    }
                } else if (ev.getPointerCount() > 3) {
                    mArmed = false;
                }
                break;
            case MotionEvent.ACTION_MOVE:
                if (mArmed && !mFired) {
                    if (now - mArmTime > SWIPE_WINDOW_MS) {
                        mArmed = false;
                        Log.d(TAG, "ignored: swipe took " + (now - mArmTime) + "ms");
                        break;
                    }
                    if (mLastFireTime > 0L && now - mLastFireTime < COOLDOWN_MS) {
                        break;
                    }
                    float dy = averageY(ev) - mStartAvgY;
                    if (dy > mLastDy) {
                        mLastDy = dy;
                    }
                    if (mLastDy > mDistancePx) {
                        fire(now, "move dy=" + mLastDy);
                    }
                }
                break;
            case MotionEvent.ACTION_POINTER_UP:
                // Three fingers down together and lifted without a long swipe is the
                // head-unit screenshot gesture. A downward swipe is still recognised above.
                if (mArmed && !mFired && ev.getPointerCount() == 3
                        && now - mArmTime <= SWIPE_WINDOW_MS
                        && mLastDy < mDistancePx
                        && (mLastFireTime == 0L || now - mLastFireTime >= COOLDOWN_MS)) {
                    fire(now, "three-finger tap");
                }
                break;
            case MotionEvent.ACTION_UP:
                if (mArmed && !mFired && mLastDy > mDistancePx * RELEASE_RATIO
                        && now - mArmTime <= SWIPE_WINDOW_MS
                        && (mLastFireTime == 0L || now - mLastFireTime >= COOLDOWN_MS)) {
                    fire(now, "release dy=" + mLastDy);
                }
                resetGesture();
                break;
            case MotionEvent.ACTION_CANCEL:
                if (now - mArmTime < 40) {
                    Log.d(TAG, "gesture cancelled");
                }
                resetGesture();
                break;
            default:
                break;
        }
    }

    private void fire(long when, String why) {
        mFired = true;
        mArmed = false;
        mLastFireTime = when;
        Log.i(TAG, "three-finger swipe-down -> screenshot (" + why + ")");
        if (mTrigger != null) {
            mTrigger.onThreeFingerSwipeDown();
        }
    }

    private void resetGesture() {
        mArmed = false;
        mFired = false;
        mLastDy = 0f;
    }

    private static float averageY(MotionEvent ev) {
        int count = ev.getPointerCount();
        if (count <= 0) {
            return 0f;
        }
        int capped = Math.min(3, count);
        float sum = 0f;
        for (int i = 0; i < capped; i++) {
            sum += ev.getY(i);
        }
        return sum / capped;
    }

    // ------------------------------------------------------------------ test hook

    private void registerTestReceiver(final int session) {
        unregisterTestReceiver();
        if (!BuildConfig.DEBUG) {
            return;
        }
        mTestReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                synchronized (ThreeFingerScreenshot.this) {
                    if (session == mSession && mTrigger != null) {
                        Log.i(TAG, "test trigger received");
                        mTrigger.onThreeFingerSwipeDown();
                    }
                }
            }
        };
        if (!com.android.systemui.core.perf.MainThreadAndObservers.registerReceiverSafe(
                mContext, mTestReceiver, new IntentFilter(ACTION_TRIGGER))) {
            mTestReceiver = null;
        }
    }

    private void unregisterTestReceiver() {
        if (mTestReceiver == null) {
            return;
        }
        com.android.systemui.core.perf.MainThreadAndObservers.unregisterReceiverSafe(
                mContext, mTestReceiver);
        mTestReceiver = null;
    }
}
