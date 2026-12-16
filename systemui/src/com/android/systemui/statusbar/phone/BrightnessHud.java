package com.android.systemui.statusbar.phone;

import com.android.systemui.glass.Frost;

import android.app.Dialog;
import android.content.Context;
import android.graphics.drawable.ColorDrawable;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;

import com.android.systemui.Diag;
import com.android.systemui.R;
import com.android.systemui.ui.CarDeckTheme;

/**
 * Floating brightness HUD. The shade already carries the same brightness row inside the control
 * card; this plate exists so a hardware brightness key can show the value on the shared
 * {@link HudMetrics} plate (720 x 128, centred, bottom edge 630) instead of the factory band.
 */
public final class BrightnessHud {
    private static final String TAG = "CarDeck.BrightnessHud";
    private static final long TIMEOUT_MS = 2000L;

    private static BrightnessHud sInstance;

    private final Context mContext;
    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private View mRoot;
    private BrightnessController mController;
    private Dialog mDialog;
    /** DEMO inspection: keep the plate up instead of restarting the 2 s idle timeout. */
    private boolean mHoldForDebug;
    private final Runnable mTimeout = new Runnable() {
        @Override
        public void run() {
            dismiss();
        }
    };

    public static synchronized BrightnessHud getInstance(Context context) {
        if (sInstance == null) {
            sInstance = new BrightnessHud(context.getApplicationContext());
        }
        return sInstance;
    }

    /** Dismisses and detaches the HUD if it was ever instantiated (safe for service teardown). */
    public static synchronized void dismissIfCreated() {
        if (sInstance != null) {
            sInstance.onDestroy();
        }
    }

    private BrightnessHud(Context context) {
        mContext = context;
        if (Looper.myLooper() == Looper.getMainLooper()) {
            ensureBuilt();
        } else {
            mHandler.post(new Runnable() {
                @Override
                public void run() {
                    ensureBuilt();
                }
            });
        }
    }

    private void ensureBuilt() {
        if (mDialog != null) {
            return;
        }
        mRoot = LayoutInflater.from(mContext).inflate(R.layout.brightness_hud_panel, null);
        Frost.bindAll(mRoot);
        mController = new BrightnessController(mContext, mRoot);
        mRoot.setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, MotionEvent event) {
                resetTimeout();
                return false;
            }
        });
        mDialog = new Dialog(mContext, R.style.wt_VolumeTheme) {
            @Override
            public boolean onTouchEvent(MotionEvent event) {
                if (isShowing() && event.getAction() == MotionEvent.ACTION_OUTSIDE) {
                    dismiss();
                    return true;
                }
                return false;
            }
        };
        mDialog.setContentView(mRoot);
        Window window = mDialog.getWindow();
        window.setFormat(android.graphics.PixelFormat.TRANSLUCENT);
        window.setGravity(Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        window.setBackgroundDrawable(new ColorDrawable(android.graphics.Color.TRANSPARENT));
        window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        WindowManager.LayoutParams lp = window.getAttributes();
        lp.token = null;
        lp.type = WindowManager.LayoutParams.TYPE_SYSTEM_ERROR;
        lp.format = android.graphics.PixelFormat.TRANSLUCENT;
        lp.width = HudMetrics.HUD_WIDTH;
        lp.height = HudMetrics.HUD_HEIGHT;
        lp.x = 0;
        lp.y = HudMetrics.HUD_TOP;
        applyPrivateFlag(lp, 0x20);
        window.setAttributes(lp);
        window.addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED);
    }

    /** Shows the plate and leaves it up for the idle timeout. */
    public void show() {
        showInternal(false);
    }

    /** Emulator inspection: show and hold the plate until dismiss() is called. */
    public void showForDebug() {
        showInternal(true);
    }

    private void showInternal(final boolean holdForDebug) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mHandler.post(new Runnable() {
                @Override
                public void run() {
                    showInternal(holdForDebug);
                }
            });
            return;
        }
        mHoldForDebug = holdForDebug;
        ensureBuilt();
        PlateGate.showOnly(PlateGate.BRIGHTNESS);
        CarDeckTheme.Palette palette = CarDeckTheme.current(mContext);
        Frost.applyTheme(mRoot, palette);
        if (mController != null) {
            mController.enableHudGauge(palette);
            mController.applyTheme(palette);
            mController.attach();
            mController.refresh();
        }
        resetTimeout();
        if (mDialog != null && !mDialog.isShowing()) {
            try {
                com.android.systemui.bridge.WindowTypes.show(mDialog);
                HudMetrics.animateIn(mDialog.getWindow().getDecorView());
            } catch (Throwable t) {
                Log.e(TAG, "show brightness HUD failed", t);
            }
        }
        Diag.data(mContext, "PANEL BRIGHTNESS", "w=" + HudMetrics.HUD_WIDTH
                + " h=" + HudMetrics.HUD_HEIGHT + " x="
                + HudMetrics.centeredX(mContext, HudMetrics.HUD_WIDTH)
                + " y=" + HudMetrics.HUD_TOP + " radius=20 bottom="
                + HudMetrics.HUD_BOTTOM);
    }

    public void dismiss() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mHandler.post(new Runnable() {
                @Override
                public void run() {
                    dismiss();
                }
            });
            return;
        }
        mHoldForDebug = false;
        mHandler.removeCallbacks(mTimeout);
        if (mController != null) {
            mController.detach();
        }
        if (mDialog != null && mDialog.isShowing()) {
            try {
                if (mDialog.getWindow() != null) {
                    HudMetrics.animateOut(mDialog.getWindow().getDecorView());
                }
                mDialog.dismiss();
            } catch (Throwable t) {
                Log.w(TAG, "dismiss brightness HUD failed: " + t);
            }
        }
    }

    public void onDestroy() {
        dismiss();
        synchronized (BrightnessHud.class) {
            if (sInstance == this) {
                sInstance = null;
            }
        }
    }

    private void resetTimeout() {
        mHandler.removeCallbacks(mTimeout);
        if (mHoldForDebug) {
            return;
        }
        mHandler.postDelayed(mTimeout, TIMEOUT_MS);
    }

    private static void applyPrivateFlag(WindowManager.LayoutParams lp, int flag) {
        try {
            java.lang.reflect.Field f =
                    WindowManager.LayoutParams.class.getDeclaredField("privateFlags");
            f.setAccessible(true);
            f.setInt(lp, f.getInt(lp) | flag);
        } catch (Throwable t) {
            Log.w(TAG, "privateFlags reflection failed: " + t);
        }
    }
}
