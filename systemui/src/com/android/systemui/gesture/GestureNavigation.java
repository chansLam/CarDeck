package com.android.systemui.gesture;

import android.content.Context;
import android.graphics.PixelFormat;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;

import com.android.systemui.bridge.WindowTypes;

/**
 * Full-screen gesture navigation for the car panel (1920x720@240dpi, KitKat API 19).
 *
 * <p>Uses {@code TYPE_SYSTEM_ERROR}, then {@code TYPE_SYSTEM_ALERT}, {@code TYPE_PHONE}, and
 * finally {@code TYPE_APPLICATION_OVERLAY} so the strips still attach on an emulator that
 * rejects privileged window types:
 * <ul>
 *   <li>bottom strip (24 px): swipe up & release → Home; swipe up & hold ≥320 ms → Recents;</li>
 *   <li>left edge strip (32 px): inward swipe right ≥64 px → Back ({@code KEYCODE_BACK}).</li>
 * </ul>
 *
 * <p>The right edge intentionally has NO back strip so normal right-edge app touches never
 * false-trigger Back.
 */
public final class GestureNavigation {
    private static final String TAG = "CarDeck.GestureNav";

    public interface Callback {
        void onGestureHome();
        void onGestureBack();
        void onGestureRecents();
        void onGesturePanel();
    }

    private static final int MODE_HOME = 1;
    private static final int MODE_BACK_LEFT = 3;
    private static final int MODE_PANEL_TOP = 4;
    private static final int BOTTOM_EDGE_PX = 24;
    /** Car grab zone; keep it beside the 144 px desktop rail without blocking rail taps. */
    public static final int LEFT_EDGE_PX = 32;
    private static final int HOME_MIN_PX = 48;
    /** Horizontal inward swipe threshold tuned for the head-unit touch panel. */
    public static final int BACK_MIN_PX = 48;
    public static final int TOP_EDGE_PX = 24;
    public static final int PANEL_MIN_PX = 48;
    private static final long HOLD_MS = 320L;

    private final Context mContext;
    private final WindowManager mWindowManager;
    private final Callback mCallback;
    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private final int mBottomEdgePx;
    private final int mLeftEdgePx;
    private final int mHomeMinPx;
    private final int mBackMinPx;
    private final int mPanelMinPx;

    private View mBottomStrip;
    private View mLeftStrip;
    private View mTopStrip;
    private boolean mAttached;
    private boolean mLeftEdgeEnabled = true;
    private boolean mTopEdgeEnabled;
    /** TYPE_SYSTEM_ERROR → TYPE_SYSTEM_ALERT → TYPE_PHONE → TYPE_APPLICATION_OVERLAY. */
    private static final int[] WINDOW_TYPE_CHAIN = WindowTypes.OVERLAY_TYPE_CHAIN;
    private int mCurrentWindowTypeIndex = 0;
    private int mCurrentWindowType = WINDOW_TYPE_CHAIN[0];
    private boolean mAttachFailedLogged;

    private float mDownY;
    private float mDownX;
    private int mHomePointerId = MotionEvent.INVALID_POINTER_ID;
    private boolean mArmed;
    private boolean mFired;
    private float mPanelDownRawX;
    private float mPanelDownRawY;
    private boolean mPanelFired;

    private final Runnable mRecentsRunnable = new Runnable() {
        @Override
        public void run() {
            try {
                if (mArmed && !mFired) {
                    mFired = true;
                    Log.d(TAG, "swipe-up hold -> recents");
                    if (mCallback != null) {
                        mCallback.onGestureRecents();
                    }
                }
            } catch (Throwable t) {
                Log.w(TAG, "onGestureRecents failed: " + t);
            }
        }
    };

    public GestureNavigation(Context context, Callback callback) {
        this(context, (WindowManager) context.getSystemService(Context.WINDOW_SERVICE), callback);
    }

    public GestureNavigation(Context context, WindowManager windowManager, Callback callback) {
        mContext = context;
        mWindowManager = windowManager;
        mCallback = callback;
        mBottomEdgePx = BOTTOM_EDGE_PX;
        mLeftEdgePx = LEFT_EDGE_PX;
        mHomeMinPx = HOME_MIN_PX;
        mBackMinPx = BACK_MIN_PX;
        mPanelMinPx = PANEL_MIN_PX;
    }

    public boolean isAttached() {
        return mAttached && (mBottomStrip != null || mLeftStrip != null);
    }

    public boolean isLeftStripAttached() {
        return mLeftStrip != null;
    }

    /** Alias for {@link #isLeftStripAttached()}. */
    public boolean isLeftEdgeAttached() {
        return isLeftStripAttached();
    }

    /** Right-edge back strip is intentionally disabled to prevent false-triggering. */
    public boolean hasRightStrip() {
        return false;
    }

    public boolean isTopStripAttached() {
        return mTopStrip != null;
    }

    public int getLeftEdgeWidthPx() {
        return mLeftEdgePx;
    }

    /** Alias for {@link #getLeftEdgeWidthPx()}. */
    public int getEdgeWidthPx() {
        return getLeftEdgeWidthPx();
    }

    /** Exposed for unit tests to dispatch synthetic MotionEvents to the left-edge strip. */
    public View getLeftStripViewForTest() {
        return mLeftStrip;
    }

    /** Alias for {@link #getLeftStripViewForTest()}. */
    public View getLeftStripForTest() {
        return getLeftStripViewForTest();
    }

    /** Returns the currently selected window type in the fallback chain. */
    public int getCurrentWindowType() {
        return mCurrentWindowType;
    }

    public void attach() {
        if (mWindowManager == null || mAttached) {
            return;
        }
        try {
            mAttached = true;
            if (mBottomStrip == null) {
                StripView bottom = new StripView(MODE_HOME);
                bottom.setBackground(null);
                if (addStripView(bottom,
                        WindowManager.LayoutParams.MATCH_PARENT, mBottomEdgePx,
                        Gravity.BOTTOM | Gravity.FILL_HORIZONTAL, "CarDeck.GestureHome")) {
                    mBottomStrip = bottom;
                }
            }
            if (mLeftEdgeEnabled) {
                addLeftStrip();
            }
            if (mTopEdgeEnabled) {
                addTopStrip();
            }
            if (mBottomStrip == null && mLeftStrip == null) {
                mAttached = false;
                if (!mAttachFailedLogged) {
                    mAttachFailedLogged = true;
                    Log.e(TAG, "gesture strips failed to attach on all window types");
                }
                return;
            }
            mAttachFailedLogged = false;
            Log.i(TAG, "gesture strips attached type=" + mCurrentWindowType
                    + " bottom=" + mBottomEdgePx + "px left=" + mLeftEdgePx
                    + "px leftBack=" + mLeftEdgeEnabled + " leftAttached=" + (mLeftStrip != null));
        } catch (Throwable t) {
            Log.e(TAG, "attach gesture navigation failed: " + t);
            mAttached = (mBottomStrip != null || mLeftStrip != null);
        }
    }

    public void detach() {
        try {
            mHandler.removeCallbacks(mRecentsRunnable);
            remove(mBottomStrip);
            remove(mLeftStrip);
            remove(mTopStrip);
        } catch (Throwable t) {
            Log.w(TAG, "detach gesture navigation failed: " + t);
        } finally {
            mBottomStrip = null;
            mLeftStrip = null;
            mTopStrip = null;
            mAttached = false;
        }
    }

    /** Left-edge swipe-right back: active whenever the desktop rail is not occupying x=0..144. */
    public void setLeftEdgeEnabled(boolean enabled) {
        try {
            if (mLeftEdgeEnabled == enabled && (!enabled || mLeftStrip != null || !mAttached)) {
                return;
            }
            mLeftEdgeEnabled = enabled;
            if (!mAttached) {
                return;
            }
            if (enabled) {
                addLeftStrip();
            } else {
                remove(mLeftStrip);
                mLeftStrip = null;
            }
            Log.i(TAG, "left-edge back " + (enabled ? "enabled" : "disabled")
                    + " attached=" + (mLeftStrip != null));
        } catch (Throwable t) {
            Log.w(TAG, "setLeftEdgeEnabled(" + enabled + ") failed: " + t);
        }
    }

    /** Enables the top-edge shade gesture while a third-party full-screen app owns the display. */
    public void setTopEdgeEnabled(boolean enabled) {
        try {
            if (mTopEdgeEnabled == enabled && (!enabled || mTopStrip != null || !mAttached)) {
                return;
            }
            mTopEdgeEnabled = enabled;
            if (!mAttached) {
                return;
            }
            if (enabled) {
                addTopStrip();
            } else {
                remove(mTopStrip);
                mTopStrip = null;
            }
            Log.i(TAG, "top-edge panel " + (enabled ? "enabled" : "disabled")
                    + " attached=" + (mTopStrip != null));
        } catch (Throwable t) {
            Log.w(TAG, "setTopEdgeEnabled(" + enabled + ") failed: " + t);
        }
    }

    private void addLeftStrip() {
        if (mLeftStrip != null || mWindowManager == null || !mAttached) {
            return;
        }
        try {
            StripView left = new StripView(MODE_BACK_LEFT);
            left.setBackground(null);
            if (addStripView(left,
                    mLeftEdgePx, WindowManager.LayoutParams.MATCH_PARENT,
                    Gravity.LEFT | Gravity.TOP, "CarDeck.GestureBackLeft")) {
                mLeftStrip = left;
            }
        } catch (Throwable t) {
            Log.w(TAG, "addLeftStrip failed: " + t);
            mLeftStrip = null;
        }
    }

    private void addTopStrip() {
        if (mTopStrip != null || mWindowManager == null || !mAttached) {
            return;
        }
        try {
            StripView top = new StripView(MODE_PANEL_TOP);
            top.setBackground(null);
            if (addStripView(top,
                    WindowManager.LayoutParams.MATCH_PARENT, TOP_EDGE_PX,
                    Gravity.TOP | Gravity.FILL_HORIZONTAL, "CarDeck.GesturePanelTop")) {
                mTopStrip = top;
            }
        } catch (Throwable t) {
            Log.w(TAG, "addTopStrip failed: " + t);
            mTopStrip = null;
        }
    }

    /**
     * Adds an invisible edge touch strip starting from {@link #mCurrentWindowType}, advancing
     * through the overlay type chain inside catch blocks so
     * {@code BadTokenException}, {@code InvalidDisplayException}, or duplicate-add failures never
     * escape to the main thread.
     */
    private boolean addStripView(View view, int width, int height, int gravity, String title) {
        if (view == null || mWindowManager == null) {
            return false;
        }
        if (view.getParent() != null) {
            remove(view);
        }
        int startIdx = Math.max(0, Math.min(mCurrentWindowTypeIndex, WINDOW_TYPE_CHAIN.length - 1));
        for (int idx = startIdx; idx < WINDOW_TYPE_CHAIN.length; idx++) {
            int type = WINDOW_TYPE_CHAIN[idx];
            try {
                mWindowManager.addView(view, buildParams(type, width, height, gravity, title));
                mCurrentWindowTypeIndex = idx;
                mCurrentWindowType = type;
                return true;
            } catch (Throwable t) {
                Log.w(TAG, "add gesture strip " + title + " type=" + type + " failed: " + t);
                try {
                    mWindowManager.removeViewImmediate(view);
                } catch (Throwable ignored) {
                    // View was not added or already removed.
                }
                if (idx + 1 < WINDOW_TYPE_CHAIN.length) {
                    mCurrentWindowTypeIndex = idx + 1;
                    mCurrentWindowType = WINDOW_TYPE_CHAIN[idx + 1];
                    Log.i(TAG, "downgrading gesture strip window type to " + mCurrentWindowType);
                }
            }
        }
        return false;
    }

    private void remove(View view) {
        if (view == null || mWindowManager == null) {
            return;
        }
        try {
            mWindowManager.removeView(view);
        } catch (Throwable t) {
            Log.w(TAG, "remove gesture strip failed: " + t);
        }
    }

    private WindowManager.LayoutParams buildParams(int type, int width, int height,
                                                   int gravity, String title) {
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams();
        lp.type = type;
        lp.width = width;
        lp.height = height;
        lp.x = 0;
        lp.y = 0;
        lp.gravity = gravity;
        lp.format = PixelFormat.TRANSLUCENT;
        lp.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS;
        lp.setTitle(title);
        lp.windowAnimations = 0;
        return lp;
    }

    /** A transparent strip that only exists to read the edge gesture using raw screen coordinates. */
    private final class StripView extends View {
        private final int mMode;
        private int mBackPointerId = MotionEvent.INVALID_POINTER_ID;
        private float mBackDownRawX;
        private float mBackDownRawY;
        private boolean mBackFired;

        StripView(int mode) {
            super(mContext);
            mMode = mode;
            setClickable(true);
            setFocusable(false);
        }

        @Override
        public boolean onTouchEvent(MotionEvent ev) {
            if (ev == null) {
                return false;
            }
            try {
            switch (ev.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    if (mMode == MODE_HOME) {
                        mHomePointerId = ev.getPointerId(0);
                        mDownX = ev.getRawX();
                        mDownY = ev.getRawY();
                        mArmed = false;
                        mFired = false;
                        mHandler.removeCallbacks(mRecentsRunnable);
                    } else {
                if (mMode == MODE_PANEL_TOP) {
                    mPanelDownRawX = ev.getRawX();
                    mPanelDownRawY = ev.getRawY();
                    mPanelFired = false;
                    return true;
                }
                        mBackPointerId = ev.getPointerId(0);
                        mBackDownRawX = ev.getRawX();
                        mBackDownRawY = ev.getRawY();
                        mBackFired = false;
                    }
                    return true;
                case MotionEvent.ACTION_MOVE:
                    if (mMode == MODE_HOME) {
                        if (mHomePointerId != MotionEvent.INVALID_POINTER_ID
                                && ev.findPointerIndex(mHomePointerId) < 0) {
                            return true;
                        }
                        float dy = ev.getRawY() - mDownY;
                        float dx = ev.getRawX() - mDownX;
                        if (!mArmed && -dy >= mHomeMinPx && Math.abs(dy) > Math.abs(dx) * 1.5f) {
                            mArmed = true;
                            mHandler.postDelayed(mRecentsRunnable, HOLD_MS);
                            Log.d(TAG, "home stroke armed dy=" + dy);
                        }
                    } else if (mMode == MODE_PANEL_TOP) {
                        float dx = ev.getRawX() - mPanelDownRawX;
                        float dy = ev.getRawY() - mPanelDownRawY;
                        if (!mPanelFired && dy >= mPanelMinPx
                                && dy > Math.abs(dx) * 1.2f) {
                            mPanelFired = true;
                            Log.d(TAG, "top panel stroke dy=" + dy + " dx=" + dx);
                            if (mCallback != null) {
                                mCallback.onGesturePanel();
                            }
                        }
                    } else {
                        if (mBackPointerId != MotionEvent.INVALID_POINTER_ID
                                && ev.findPointerIndex(mBackPointerId) < 0) {
                            return true;
                        }
                        float dx = ev.getRawX() - mBackDownRawX;
                        float dy = ev.getRawY() - mBackDownRawY;
                        if (!mBackFired && dx >= mBackMinPx && dx > Math.abs(dy) * 1.2f) {
                            mBackFired = true;
                            Log.d(TAG, "left back stroke dx=" + dx + " dy=" + dy);
                            if (mCallback != null) {
                                mCallback.onGestureBack();
                            }
                        }
                    }
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    if (mMode == MODE_HOME) {
                        mHandler.removeCallbacks(mRecentsRunnable);
                        if (mArmed && !mFired
                                && ev.getActionMasked() == MotionEvent.ACTION_UP) {
                            Log.d(TAG, "swipe-up -> home");
                            if (mCallback != null) {
                                mCallback.onGestureHome();
                            }
                        }
                        mArmed = false;
                        mFired = false;
                        mHomePointerId = MotionEvent.INVALID_POINTER_ID;
                    } else if (mMode == MODE_PANEL_TOP) {
                        mPanelFired = false;
                    } else {
                        if (!mBackFired && ev.getActionMasked() == MotionEvent.ACTION_UP) {
                            float dx = ev.getRawX() - mBackDownRawX;
                            float dy = ev.getRawY() - mBackDownRawY;
                            if (dx >= mBackMinPx && dx > Math.abs(dy) * 1.2f) {
                                mBackFired = true;
                                Log.d(TAG, "left back stroke on UP dx=" + dx + " dy=" + dy);
                                if (mCallback != null) {
                                    mCallback.onGestureBack();
                                }
                            }
                        }
                        mBackFired = false;
                        mBackPointerId = MotionEvent.INVALID_POINTER_ID;
                    }
                    return true;
                default:
                    return false;
            }
            } catch (Throwable t) {
                Log.w(TAG, "gesture strip onTouchEvent failed: " + t);
                return false;
            }
        }
    }
}
