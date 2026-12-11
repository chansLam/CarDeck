package com.android.systemui.statusbar.phone;

import android.content.Context;
import android.content.Intent;
import android.graphics.PixelFormat;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;

import com.android.systemui.CarDeckActions;
import com.android.systemui.bridge.WindowTypes;

/**
 * Invisible swipe band along the top edge, live on every surface.
 *
 * <p>The factory status bar owned this strip: a downward drag anywhere along the top opened the
 * notification panel, and the same was true over third-party apps, navigation and CarPlay. We
 * removed that bar (1204l), so this class keeps the gesture without painting anything: a
 * transparent window, {@value #BAND_PX} px tall, at the very top. A finger that starts there and
 * travels down opens the shade; the window cannot hand a tap back to the app below it, so the
 * band stays short and the status cluster underneath remains tappable.
 *
 * <p>The band never shows a view, never grabs focus and never animates; opening the shade is done
 * through the same {@code ACTION_PANEL} command the desktop uses, so both entries share one path.
 */
public final class ShadeSwipeStrip {
    private static final String TAG = "CarDeck.ShadeStrip";
    /** Top-edge grab. Taller than this and the transparent window eats taps meant for the status cluster. */
    private static final int BAND_PX = 16;
    /** Vertical travel before a touch counts as a pull-down. */
    private static final int OPEN_DY_PX = 14;

    private static ShadeSwipeStrip sInstance;

    private final Context mContext;
    private final WindowManager mWindowManager;
    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private View mStrip;
    private boolean mAdded;

    private ShadeSwipeStrip(Context context) {
        mContext = context.getApplicationContext() != null
                ? context.getApplicationContext() : context;
        mWindowManager = (WindowManager) mContext.getSystemService(Context.WINDOW_SERVICE);
    }

    public static void start(Context context) {
        if (context == null) {
            return;
        }
        if (sInstance == null) {
            sInstance = new ShadeSwipeStrip(context);
        }
        sInstance.ensure();
    }

    public static void stop() {
        if (sInstance != null) {
            sInstance.detach();
        }
    }

    private void ensure() {
        mHandler.removeCallbacks(mAttach);
        mHandler.post(mAttach);
    }

    private final Runnable mAttach = new Runnable() {
        @Override
        public void run() {
            attach();
        }
    };

    private void attach() {
        if (mAdded || mWindowManager == null) {
            return;
        }
        View strip = new View(mContext) {
            private float mDownY;
            private boolean mOpened;

            @Override
            public boolean onTouchEvent(MotionEvent event) {
                switch (event.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        mDownY = event.getRawY();
                        mOpened = false;
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        if (!mOpened && event.getRawY() - mDownY > OPEN_DY_PX) {
                            mOpened = true;
                            openShade((int) (event.getRawY() - mDownY));
                        }
                        return true;
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        mOpened = false;
                        return true;
                    default:
                        return false;
                }
            }
        };
        strip.setBackgroundColor(0x00000000);
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT, BAND_PX, WindowTypes.TYPE_SYSTEM_ERROR,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP;
        lp.setTitle("CarDeckShadeStrip");
        for (int i = 0; i < WindowTypes.OVERLAY_TYPE_CHAIN.length; i++) {
            lp.type = WindowTypes.OVERLAY_TYPE_CHAIN[i];
            if (add(strip, lp)) {
                mStrip = strip;
                mAdded = true;
                Log.i(TAG, "shade swipe band ready type=" + lp.type);
                return;
            }
        }
        Log.w(TAG, "shade swipe band rejected on every window type");
    }

    private boolean add(View view, WindowManager.LayoutParams lp) {
        try {
            mWindowManager.addView(view, lp);
            return true;
        } catch (Throwable t) {
            try {
                mWindowManager.removeViewImmediate(view);
            } catch (Throwable ignored) {
            }
            return false;
        }
    }

    private void detach() {
        mHandler.removeCallbacks(mAttach);
        if (mStrip != null) {
            try {
                mWindowManager.removeViewImmediate(mStrip);
            } catch (Throwable ignored) {
            }
        }
        mStrip = null;
        mAdded = false;
    }

    private void openShade(int dragPx) {
        Log.i(TAG, "pull-down open dragPx=" + dragPx);
        try {
            Intent intent = new Intent(CarDeckActions.ACTION_PANEL);
            // Explicit component: the service is not exported and has no intent filter, so a
            // package-scoped implicit intent resolves to nothing ("Unable to start service").
            intent.setClassName(mContext, "com.android.systemui.SystemUIService");
            intent.putExtra(CarDeckActions.EXTRA_PANEL_SHOW, true);
            mContext.startService(intent);
        } catch (Throwable t) {
            Log.w(TAG, "open shade failed: " + t);
        }
    }
}
