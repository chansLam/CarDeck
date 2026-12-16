package com.android.systemui.statusbar.phone;

import com.android.systemui.glass.Frost;

import android.app.Dialog;
import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;

import com.android.systemui.R;
import com.android.systemui.ui.CarDeckTheme;

/**
 * Headlight height HUD. Factory behaviour: a 596x172 non-focusable dialog at y=494 that shows the
 * current beam height (1..11) on a {@link WTTickMarkBar} for 3 s whenever the CAN module reports
 * {@code Option_LightHeight}. v2 drops the three per-skin 9-patches: every floating plate is the
 * shared 720 x 128 {@link HudMetrics} glass, and the theme hook only recolours the tick rail.
 *
 * <p>The knob arrives as {@code coagent.can} callback tx14 {@code Option_LightHeight}
 * ({@code One}..{@code Eleven}), handled by {@link CanLightHeightBridge}.
 * {@code Settings.System.light_height} (0..10) remains the debug trigger.
 */
public class OptionLightPanel {
    public static final String TAG = "OptionLightPanel";
    public static final String SETTING_KEY = "light_height";
    public static final int MAX_STEPS = 10;

    private static OptionLightPanel sInstance;

    private final Context mContext;
    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private View mRoot;
    private WTTickMarkBar mTickBar;
    private android.widget.TextView mValue;
    private Dialog mDialog;
    /** DEMO inspection: keep the plate up instead of restarting the 3 s idle timeout. */
    private boolean mHoldForDebug;
    private final Runnable mTimeout = new Runnable() {
        @Override
        public void run() {
            dismiss();
        }
    };

    public static synchronized OptionLightPanel getInstance(Context context) {
        if (sInstance == null) {
            sInstance = new OptionLightPanel(context.getApplicationContext());
        }
        return sInstance;
    }

    public static synchronized void dismissIfCreated() {
        if (sInstance != null) {
            sInstance.dismiss();
        }
    }

    private OptionLightPanel(Context context) {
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
        mRoot = LayoutInflater.from(mContext).inflate(R.layout.option_light_panel, null);
        Frost.bindAll(mRoot);
        mTickBar = (WTTickMarkBar) mRoot.findViewById(R.id.wt_tick_mar_bar);
        mValue = (android.widget.TextView) mRoot.findViewById(R.id.option_light_value);
        if (mTickBar != null) {
            mTickBar.setMax(MAX_STEPS);
        }
        initDialog();
    }

    private void initDialog() {
        mDialog = new Dialog(mContext, R.style.wt_VolumeTheme) {
            @Override
            public boolean onTouchEvent(MotionEvent event) {
                if (!isShowing()) {
                    return false;
                }
                if (event.getAction() == MotionEvent.ACTION_OUTSIDE) {
                    dismiss();
                    return true;
                }
                if (event.getAction() == MotionEvent.ACTION_DOWN) {
                    mHandler.removeCallbacks(mTimeout);
                } else if (event.getAction() == MotionEvent.ACTION_UP
                        || event.getAction() == MotionEvent.ACTION_CANCEL) {
                    mHandler.removeCallbacks(mTimeout);
                    if (!mHoldForDebug) {
                        mHandler.postDelayed(mTimeout, 3000L);
                    }
                }
                return false;
            }
        };
        mDialog.setContentView(mRoot);
        Window window = mDialog.getWindow();
        if (window != null) {
            window.setFormat(android.graphics.PixelFormat.TRANSLUCENT);
            window.setGravity(android.view.Gravity.TOP | android.view.Gravity.CENTER_HORIZONTAL);
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            WindowManager.LayoutParams lp = window.getAttributes();
            lp.token = null;
            lp.type = WindowManager.LayoutParams.TYPE_SYSTEM_ERROR;
            lp.format = android.graphics.PixelFormat.TRANSLUCENT;
            // v2: the shared 720 x 128 plate, centred, bottom edge on the common baseline.
            lp.width = HudMetrics.HUD_WIDTH;
            lp.height = HudMetrics.HUD_HEIGHT;
            lp.x = 0;
            lp.y = HudMetrics.HUD_TOP;
            // Dialog windows need FLAG_ALT_FOCUSABLE_IM (privateFlags 0x20) so they never steal IME.
            applyPrivateFlag(lp, 0x20);
            window.setAttributes(lp);
            window.addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                    | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                    | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED);
        }
    }

    /** Records the new beam height and shows the HUD, mirroring {@code setDialogShow()}. */
    public void show(int value) {
        showInternal(value, false);
    }

    /** Emulator inspection: show and hold the plate until dismiss() is called. */
    public void showForDebug() {
        int val = android.provider.Settings.System.getInt(
                mContext.getContentResolver(), SETTING_KEY, 5);
        showInternal(val, true);
    }

    private void showInternal(final int value, final boolean holdForDebug) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mHandler.post(new Runnable() {
                @Override
                public void run() {
                    showInternal(value, holdForDebug);
                }
            });
            return;
        }
        ensureBuilt();
        mHoldForDebug = holdForDebug;
        PlateGate.showOnly(PlateGate.LIGHT);
        mHandler.removeCallbacks(mTimeout);
        CarDeckTheme.Palette palette = CarDeckTheme.current(mContext);
        Frost.applyTheme(mRoot, palette);
        int clamped = Math.max(0, Math.min(MAX_STEPS, value));
        if (mTickBar != null) {
            mTickBar.applyTheme(palette);
            mTickBar.setProgress(clamped);
        }
        if (mValue != null) {
            mValue.setTextColor(palette.textPrimary);
            mValue.setText(String.valueOf(clamped));
        }
        if (mDialog != null && !mDialog.isShowing()) {
            try {
                com.android.systemui.bridge.WindowTypes.show(mDialog);
                HudMetrics.animateIn(mDialog.getWindow().getDecorView());
                com.android.systemui.Diag.data(mContext, "PANEL LIGHT",
                        "w=" + HudMetrics.HUD_WIDTH + " h=" + HudMetrics.HUD_HEIGHT
                                + " x=" + HudMetrics.centeredX(mContext, HudMetrics.HUD_WIDTH)
                                + " y=" + HudMetrics.HUD_TOP + " radius=20 bottom="
                                + HudMetrics.HUD_BOTTOM);
            } catch (Throwable t) {
                Log.w(TAG, "show failed: " + t);
            }
        }
        if (!mHoldForDebug) {
            mHandler.postDelayed(mTimeout, 3000L);
        }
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
        if (mDialog != null && mDialog.isShowing()) {
            try {
                if (mDialog.getWindow() != null) {
                    HudMetrics.animateOut(mDialog.getWindow().getDecorView());
                }
                mDialog.dismiss();
            } catch (Throwable t) {
                Log.w(TAG, "dismiss failed: " + t);
            }
        }
    }

    /**
     * Legacy theme hook kept so the CAN path still compiles. v2 has one glass style, so the
     * background is no longer swapped; only the tick accent follows the requested skin.
     */
    public void setOptionLightTheme(final int themeFlag) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mHandler.post(new Runnable() {
                @Override
                public void run() {
                    setOptionLightTheme(themeFlag);
                }
            });
            return;
        }
        if (mRoot == null || mTickBar == null) {
            return;
        }
        int themeId = (themeFlag == 2) ? CarDeckTheme.THEME_SPORT
                : (themeFlag == 3) ? CarDeckTheme.THEME_SIMPLE
                : CarDeckTheme.THEME_CLASSIC;
        mTickBar.applyTheme(CarDeckTheme.palette(themeId, CarDeckTheme.current(mContext).night));
    }

    public void onDestroy() {
        dismiss();
        synchronized (OptionLightPanel.class) {
            if (sInstance == this) {
                sInstance = null;
            }
        }
    }

    /** Dialogs need FLAG_ALT_FOCUSABLE_IM (privateFlags 0x20); the field is hidden since SDK 30. */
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
