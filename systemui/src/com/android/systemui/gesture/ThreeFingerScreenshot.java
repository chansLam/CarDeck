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
    private static final long START_SPREAD_MS = 220L;
    private static final long SWIPE_WINDOW_MS = 800L;
    private static final float DISTANCE_RATIO = 0.12f;
    private static final float RELEASE_RATIO = 0.8f;
    private static final long COOLDOWN_MS = 700L;

    private final Context mContext;
    private final Trigger mTrigger;
    private final int mDistancePx;

    private HandlerThread mThread;
    private Handler mHandler;
    private InputChannel mChannel;
    private MonitorReceiver mReceiver;
    private BroadcastReceiver mTestReceiver;
    private boolean mRunning;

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

    public void start() {
        if (mRunning) {
            return;
        }
        mThread = new HandlerThread("cardeck-three-finger");
        mThread.start();
        mHandler = new Handler(mThread.getLooper());
        mRunning = true;
        mHandler.post(new Runnable() {
            @Override
            public void run() {
                mChannel = GestureMonitorBridge.open("cardeck-three-finger", DISPLAY_ID);
                if (mChannel == null) {
                    Log.w(TAG, "mirror channel unavailable; quitting unused monitor thread");
                    HandlerThread t = mThread;
                    mThread = null;
                    mHandler = null;
                    if (t != null) {
                        t.quitSafely();
                    }
                    return;
                }
                mReceiver = new MonitorReceiver(mChannel);
                Log.i(TAG, "three-finger monitor attached");
            }
        });
        registerTestReceiver();
    }

    public void stop() {
        if (!mRunning) {
            return;
        }
        mRunning = false;
        unregisterTestReceiver();
        final Handler handler = mHandler;
        if (handler != null) {
            handler.post(new Runnable() {
                @Override
                public void run() {
                    if (mReceiver != null) {
                        mReceiver.disposeQuietly();
                        mReceiver = null;
                    }
                    if (mChannel != null) {
                        try {
                            mChannel.dispose();
                        } catch (Throwable t) {
                            Log.w(TAG, "channel dispose failed: " + t);
                        }
                        mChannel = null;
                    }
                    if (mThread != null) {
                        mThread.quitSafely();
                        mThread = null;
                    }
                }
            });
            // The handler still owns the channel teardown; do not null it out early.
            mHandler = null;
        }
        Log.i(TAG, "three-finger monitor detached");
    }

    // ------------------------------------------------------------------ recognition

    /** Reads a copy of every global touch; never consumes it. */
    private final class MonitorReceiver extends InputEventReceiver {
        MonitorReceiver(InputChannel channel) {
            super(channel, mThread.getLooper());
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
                if (event instanceof MotionEvent) {
                    inspect((MotionEvent) event);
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
                    if (now - mLastFireTime < COOLDOWN_MS) {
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
                break;
            case MotionEvent.ACTION_UP:
                if (mArmed && !mFired && mLastDy > mDistancePx * RELEASE_RATIO
                        && now - mArmTime <= SWIPE_WINDOW_MS) {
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

    private void registerTestReceiver() {
        if (mTestReceiver != null) {
            return;
        }
        mTestReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                Log.i(TAG, "test trigger received");
                if (mTrigger != null) {
                    mTrigger.onThreeFingerSwipeDown();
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
