package com.android.systemui.statusbar.phone;

import com.android.systemui.glass.Frost;

import android.app.Dialog;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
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
import android.widget.TextView;

import com.android.systemui.R;
import com.android.systemui.car.CarPackages;
import com.android.systemui.ui.CarDeckTheme;

/**
 * "High temp, try smart ventilation" card. Factory: 112px-tall card pinned at the top (y=12),
 * taps through to the vehicle-settings activity, auto-dismisses after 3 s, shown only while the
 * CAN module reports {@code Option_SmartVentilate == ON}. v2 moves it onto the shared
 * 720 x 128 {@link HudMetrics} plate and the common baseline like every other HUD.
 *
 * <p>The live trigger is the CAN callback {@code Option_SmartVentilate=ON}
 * ({@link CanLightHeightBridge}). {@code Settings.System.smart_ventilate} remains the debug key.
 */
public class SmartVentilatePanel {
    private static final String TAG = "SmartVentilatePanel";
    private static final String ACTION_BODY_SETTING = "coagent.intent.action.BODY_SETTING";
    public static final String SETTING_KEY = "smart_ventilate";
    public static final String VEHICLE_ACTIVITY = CarPackages.VEHICLE_SETTING_MAIN;

    private static SmartVentilatePanel sInstance;

    private final Context mContext;
    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private View mRoot;
    private TextView mText;
    private Dialog mDialog;
    /** DEMO inspection: keep the card up instead of restarting the 3 s idle timeout. */
    private boolean mHoldForDebug;
    private final Runnable mTimeout = new Runnable() {
        @Override
        public void run() {
            dismiss();
        }
    };

    public static synchronized SmartVentilatePanel getInstance(Context context) {
        if (sInstance == null) {
            sInstance = new SmartVentilatePanel(context.getApplicationContext());
        }
        return sInstance;
    }

    public static synchronized void dismissIfCreated() {
        if (sInstance != null) {
            sInstance.dismiss();
        }
    }

    private SmartVentilatePanel(Context context) {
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
        mRoot = LayoutInflater.from(mContext).inflate(R.layout.smart_ventilate_panel, null);
        Frost.bindAll(mRoot);
        mText = (TextView) mRoot.findViewById(R.id.smart_ventilate_text);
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
        mRoot.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dismiss();
                openVehicleSetting();
            }
        });
    }

    private void openVehicleSetting() {
        try {
            Intent intent = new Intent();
            intent.setAction(ACTION_BODY_SETTING);
            intent.addCategory(Intent.CATEGORY_LAUNCHER);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
            intent.setComponent(new ComponentName(CarPackages.VEHICLE_SETTING, VEHICLE_ACTIVITY));
            mContext.startActivity(intent);
        } catch (Throwable t) {
            Log.w(TAG, "vehicle setting missing: " + t);
        }
    }

    public void show() {
        showInternal(false);
    }

    /** Emulator inspection: show and hold the card until dismiss() is called. */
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
        ensureBuilt();
        mHoldForDebug = holdForDebug;
        PlateGate.showOnly(PlateGate.VENTILATE);
        mHandler.removeCallbacks(mTimeout);
        CarDeckTheme.Palette palette = CarDeckTheme.current(mContext);
        Frost.applyTheme(mRoot, palette);
        if (mText != null) {
            mText.setTextColor(palette.textSecondary);
        }
        if (mDialog != null && !mDialog.isShowing()) {
            try {
                com.android.systemui.bridge.WindowTypes.show(mDialog);
                HudMetrics.animateIn(mDialog.getWindow().getDecorView());
                com.android.systemui.Diag.data(mContext, "PANEL VENTILATE",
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

    public void onConfigurationChanged() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mHandler.post(new Runnable() {
                @Override
                public void run() {
                    onConfigurationChanged();
                }
            });
            return;
        }
        if (mText != null) {
            mText.setText(R.string.smart_ventilate_text);
        }
    }

    public void onDestroy() {
        dismiss();
        synchronized (SmartVentilatePanel.class) {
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
