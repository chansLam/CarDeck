package com.android.systemui.statusbar.phone;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.AttributeSet;
import android.util.Log;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.FrameLayout;

import com.android.systemui.bridge.StatusBarBridge;
import com.android.systemui.ui.CarDeckTheme;
import com.android.systemui.ui.GlassSurface;

/**
 * Root of {@code layout/status_bar.xml}.
 *
 * <p>Owns the vertical gesture that opens the notification panel: swipe up expands,
 * swipe down collapses. The whole touch stream is consumed by this view, because a
 * status bar window that lets DOWN fall through loses the rest of the gesture to the
 * window beneath it (the launcher) and the panel never opens.
 *
 * <p>Both directions go through {@link StatusBarBridge} so the app keeps working
 * when the hidden {@code IStatusBarService} is unavailable; the local listener is the
 * fallback that drives our own drop-down panel.
 */
public class PhoneStatusBarView extends FrameLayout {
    private static final String TAG = "CarDeck.PhoneStatusBarView";

    /** Local fallback used when {@code IStatusBarService} refuses the expand call. */
    public interface PanelGestureListener {
        void onExpandRequested();

        void onCollapseRequested();
    }

    private final int mTouchSlop;
    private float mDownY;
    private float mDownX;
    private boolean mGestureClaimed;
    private PanelGestureListener mPanelGestureListener;
    private GlassSurface mGlassBg;
    private CarDeckTheme.Watcher mThemeWatcher;

    public PhoneStatusBarView(Context context) {
        this(context, null);
    }

    public PhoneStatusBarView(Context context, AttributeSet attrs) {
        super(context, attrs);
        mTouchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
        // Translucent iOS glass strip with a 1 px theme-accent bottom hairline.
        mGlassBg = GlassSurface.forStrip(CarDeckTheme.current(context), GlassSurface.EDGE_BOTTOM);
        setBackground(mGlassBg);
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (mGlassBg != null) {
            mGlassBg.applyTheme(CarDeckTheme.current(getContext()));
        }
        if (mThemeWatcher == null) {
            mThemeWatcher = CarDeckTheme.watch(getContext(), new Handler(Looper.getMainLooper()),
                    new Runnable() {
                        @Override
                        public void run() {
                            if (mGlassBg != null) {
                                mGlassBg.applyTheme(CarDeckTheme.current(getContext()));
                            }
                        }
                    });
        }
        mThemeWatcher.start();
    }

    @Override
    protected void onDetachedFromWindow() {
        if (mThemeWatcher != null) {
            mThemeWatcher.stop();
        }
        super.onDetachedFromWindow();
    }

    public void setPanelGestureListener(PanelGestureListener listener) {
        mPanelGestureListener = listener;
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent ev) {
        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                mDownY = ev.getY();
                mDownX = ev.getX();
                mGestureClaimed = false;
                break;
            case MotionEvent.ACTION_MOVE:
                float dy = ev.getY() - mDownY;
                float dx = ev.getX() - mDownX;
                if (!mGestureClaimed && Math.abs(dy) > mTouchSlop && Math.abs(dy) > Math.abs(dx)) {
                    mGestureClaimed = true;
                    if (dy > 0) {
                        Log.d(TAG, "swipe down -> expand panel");
                        // The local panel is the real UI; IStatusBarService only knows about
                        // the stock panel this process replaced.
                        if (mPanelGestureListener != null) {
                            mPanelGestureListener.onExpandRequested();
                        } else {
                            StatusBarBridge.expandNotificationsPanel();
                        }
                    } else {
                        Log.d(TAG, "swipe up -> collapse panel");
                        if (mPanelGestureListener != null) {
                            mPanelGestureListener.onCollapseRequested();
                        } else {
                            StatusBarBridge.collapsePanels();
                        }
                    }
                }
                break;
            case MotionEvent.ACTION_UP:
                if (!mGestureClaimed && mClockTap != null && hitClock(ev)) {
                    mClockTap.run();
                }
                break;
            default:
                break;
        }
        // The bar is a gesture surface, not a click target: it always owns its stream.
        return true;
    }

    private Runnable mClockTap;

    /** Fired on a tap that lands on {@code R.id.clock}. Swipes still expand or collapse. */
    public void setClockTapListener(Runnable clockTap) {
        mClockTap = clockTap;
    }

    private boolean hitClock(MotionEvent ev) {
        View clock = findViewById(com.android.systemui.R.id.clock);
        if (clock == null || clock.getVisibility() != VISIBLE || clock.getWidth() <= 0) {
            return false;
        }
        int[] loc = new int[2];
        clock.getLocationOnScreen(loc);
        float x = ev.getRawX();
        float y = ev.getRawY();
        return x >= loc[0] && x <= loc[0] + clock.getWidth()
                && y >= loc[1] && y <= loc[1] + clock.getHeight();
    }
}
