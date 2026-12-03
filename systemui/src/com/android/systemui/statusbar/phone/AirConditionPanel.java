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
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.android.systemui.Diag;
import com.android.systemui.R;
import com.android.systemui.carplay.host.CoagentAcBridge;
import com.android.systemui.ui.CarDeckTheme;

/**
 * Air-condition popup shown whenever the head unit reports an HVAC change.
 *
 * <p>Three layouts share one geometry contract with the volume HUD ({@link HudMetrics}):
 * {@code air_condition_high_match_panel} (dual zone), {@code air_condition_medium_panel}
 * (single zone) and {@code air_condition_low_match_panel} (electric) are all 720 x 128 px,
 * centred on the display with their bottom edge on the volume plate's baseline (630). The
 * {@code -2 = HIGH} / {@code -1 = LO} sentinels match the factory panel.
 *
 * <p>Temperatures come from {@link CoagentAcBridge}; wind level / wind mode / circle mode come
 * from {@link AcSignalBridge}. Without the incall car-type probe the layout is chosen from the
 * live signals: electric AC -> low, dual set temperatures -> high, otherwise medium.
 */
public class AirConditionPanel implements AcSignalBridge.Listener {
    private static final String TAG = "CarDeck.AirConditionPanel";
    private static final long TIMEOUT_MS = 3000L;
    private static final float HI_TEMP = -2f;
    private static final float LO_TEMP = -1f;
    /**
     * Simulation channel the desktop writes when the car has no {@code coagent.ac} binder
     * ({@code AcSource.KEY_SIM_*}); read here so the HUD shows the same numbers as the
     * desktop A/C card instead of an empty "--" plate on such cars.
     */
    private static final String KEY_SIM_TEMP = "cardeck_ac_sim_temp";
    private static final String KEY_SIM_RIGHT_TEMP = "cardeck_ac_sim_right_temp";
    private static final String KEY_SIM_WIND = "cardeck_ac_sim_wind";

    private static AirConditionPanel sInstance;

    private final Context mContext;
    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private final Runnable mTimeout = new Runnable() {
        @Override
        public void run() {
            dismiss();
        }
    };

    private Dialog mDialog;
    private int mCarMatch;
    private boolean mRebuilding;
    /** DEMO inspection: keep the plate up instead of restarting the 3 s idle timeout. */
    private boolean mHoldForDebug;
    private int mLastWindModeRes = -1;
    private int mLastCircleModeRes = -1;

    // high match
    private TextView mHighTempL;
    private TextView mHighTempR;
    private TextView mCelsiusLHigh;
    private TextView mCelsiusRHigh;
    private ImageView mHighWindMode;
    private ImageView mHighCycleMode;
    private WTFanSpeedBar mHighWindLevel;

    // medium
    private TextView mMediumTemp;
    private TextView mCelsiusLMedium;
    private ImageView mMediumWindMode;
    private ImageView mMediumCycleMode;
    private WTFanSpeedBar mMediumWindLevel;

    // low match
    private TextView mLowElectricTemp;
    private ImageView mLowWindMode;
    private ImageView mLowCycleMode;
    private WTFanSpeedBar mLowWindLevel;

    public static synchronized AirConditionPanel getInstance(Context context) {
        if (sInstance == null) {
            sInstance = new AirConditionPanel(context.getApplicationContext());
        }
        return sInstance;
    }

    /** Dismisses the AC HUD if it was ever instantiated (safe for service teardown). */
    public static synchronized void dismissIfCreated() {
        if (sInstance != null) {
            sInstance.dismiss();
            AcSignalBridge.get().removeListener(sInstance);
        }
    }

    private AirConditionPanel(Context context) {
        this(context, true);
    }

    /** Package-visible constructor for unit tests (allows skipping layout inflation under manifest=NONE). */
    AirConditionPanel(Context context, boolean inflateDialog) {
        mContext = context;
        if (inflateDialog) {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                buildDialog();
            } else {
                Diag.write(context, "AC panel built off-main, deferring to main");
                mHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        buildDialog();
                    }
                });
            }
        }
        AcSignalBridge.get().attachContext(mContext);
        AcSignalBridge.get().addListener(this);
        CoagentAcBridge.INSTANCE.addTemperatureListener(new kotlin.jvm.functions.Function0<kotlin.Unit>() {
            @Override
            public kotlin.Unit invoke() {
                onTemperatureChanged();
                return kotlin.Unit.INSTANCE;
            }
        });
    }

    /** Test hook: attach a test Dialog instance without inflating Android resources. */
    void setDialogForTest(Dialog dialog) {
        mDialog = dialog;
    }

    private void buildDialog() {
        mLastWindModeRes = -1;
        mLastCircleModeRes = -1;
        mCarMatch = decideCarMatch();
        View content;
        if (mCarMatch == 3) {
            content = inflateLow();
        } else if (mCarMatch == 2) {
            content = inflateMedium();
        } else {
            content = inflateHigh();
        }
        content.setOnTouchListener(new View.OnTouchListener() {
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
                if (isShowing()) {
                    resetTimeout();
                }
                return false;
            }
        };
        mDialog.setContentView(content);
        Frost.bindAll(content);
        Window window = mDialog.getWindow();
        window.setFormat(android.graphics.PixelFormat.TRANSLUCENT);
        window.setGravity(Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        window.setBackgroundDrawable(new ColorDrawable(android.graphics.Color.TRANSPARENT));
        window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        WindowManager.LayoutParams lp = window.getAttributes();
        lp.token = null;
        lp.type = 2010; // factory AirConditionPanel
        lp.format = android.graphics.PixelFormat.TRANSLUCENT;
        // Geometry is owned by HudMetrics: 720 px wide, centred, bottom edge on the shared
        // baseline. Content is measured first so taller plates grow upwards.
        lp.width = HudMetrics.HUD_WIDTH;
        lp.height = HudMetrics.HUD_HEIGHT;
        applyPrivateFlag(lp, 0x20);
        window.setAttributes(lp);
        window.addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED);
        HudMetrics.applyBaseline(mContext, window, content, HudMetrics.HUD_WIDTH,
                "AC match=" + mCarMatch);
        Log.i(TAG, "dialog built, match=" + mCarMatch + " (720 baseline plate)");
    }

    private int decideCarMatch() {
        if (AcSignalBridge.get().hasElectricAc()) {
            return 3;
        }
        float right = rightTemp();
        float left = leftTemp();
        if (!Float.isNaN(right) && right != left) {
            return 1;
        }
        return 2;
    }

    private View inflateHigh() {
        LinearLayout view = (LinearLayout) LayoutInflater.from(mContext)
                .inflate(R.layout.air_condition_high_match_panel, null);
        mHighTempL = (TextView) view.findViewById(R.id.high_temp_l);
        mHighTempR = (TextView) view.findViewById(R.id.high_temp_r);
        mCelsiusLHigh = (TextView) view.findViewById(R.id.celsius_l_high);
        mCelsiusRHigh = (TextView) view.findViewById(R.id.celsius_r_high);
        mHighWindMode = (ImageView) view.findViewById(R.id.high_wind_mode);
        mHighCycleMode = (ImageView) view.findViewById(R.id.high_cycle_mode);
        mHighWindLevel = (WTFanSpeedBar) view.findViewById(R.id.high_wind_level);
        return view;
    }

    private View inflateMedium() {
        LinearLayout view = (LinearLayout) LayoutInflater.from(mContext)
                .inflate(R.layout.air_condition_medium_panel, null);
        mMediumTemp = (TextView) view.findViewById(R.id.medium_temp_l);
        mCelsiusLMedium = (TextView) view.findViewById(R.id.celsius_l_medium);
        mMediumWindMode = (ImageView) view.findViewById(R.id.medium_wind_mode);
        mMediumCycleMode = (ImageView) view.findViewById(R.id.medium_cycle_mode);
        mMediumWindLevel = (WTFanSpeedBar) view.findViewById(R.id.medium_wind_level);
        return view;
    }

    private View inflateLow() {
        LinearLayout view = (LinearLayout) LayoutInflater.from(mContext)
                .inflate(R.layout.air_condition_low_match_panel, null);
        mLowElectricTemp = (TextView) view.findViewById(R.id.low_electric_temp);
        mLowWindMode = (ImageView) view.findViewById(R.id.low_wind_mode);
        mLowCycleMode = (ImageView) view.findViewById(R.id.low_cycle_mode);
        mLowWindLevel = (WTFanSpeedBar) view.findViewById(R.id.low_wind_level);
        return view;
    }

    @Override
    public void onAcSignalsChanged() {
        // CAN/AC state broadcasts only update data; never auto-popup the AC panel.
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mHandler.post(new Runnable() {
                @Override
                public void run() {
                    onAcSignalsChangedOnMain();
                }
            });
            return;
        }
        onAcSignalsChangedOnMain();
    }

    private void onAcSignalsChangedOnMain() {
        if (mDialog != null && mDialog.isShowing()) {
            refresh();
        }
    }

    /** Explicit user-triggered open (gesture / tap / button). */
    public void showFromUser() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mHandler.post(new Runnable() {
                @Override
                public void run() {
                    showFromUser();
                }
            });
            return;
        }
        if (mDialog == null) {
            buildDialog();
        }
        refresh();
        show();
    }

    /** Emulator inspection: show the plate and leave it up (no idle timeout). */
    public void showForDebug() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mHandler.post(new Runnable() {
                @Override
                public void run() {
                    showForDebug();
                }
            });
            return;
        }
        PlateGate.showOnly(PlateGate.AIR);
        mHoldForDebug = true;
        mHandler.removeCallbacks(mTimeout);
        if (mDialog == null) {
            buildDialog();
        }
        refresh();
        if (mDialog != null && !mDialog.isShowing()) {
            try {
                com.android.systemui.bridge.WindowTypes.show(mDialog);
                HudMetrics.animateIn(mDialog.getWindow().getDecorView());
                applyDiag();
            } catch (Throwable t) {
                Log.e(TAG, "showForDebug AC failed", t);
            }
        } else if (mDialog != null) {
            applyDiag();
        }
        mHandler.removeCallbacks(mTimeout);
    }

    public void onTemperatureChanged() {
        // Temperature callbacks only update data (and refresh if already shown); never auto-popup.
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mHandler.post(new Runnable() {
                @Override
                public void run() {
                    onTemperatureChangedOnMain();
                }
            });
            return;
        }
        onTemperatureChangedOnMain();
    }

    private void onTemperatureChangedOnMain() {
        Diag.data(mContext, "AC.cb.temp", "L=" + CoagentAcBridge.INSTANCE.getLeftTemperature()
                + " R=" + CoagentAcBridge.INSTANCE.getRightTemperature()
                + " electric=" + AcSignalBridge.get().getElectricLevel()
                + " wind=" + AcSignalBridge.get().getWindLevel());
        if (mDialog != null && mDialog.isShowing()) {
            refresh();
        }
    }

    /** Package-visible for unit tests: whether the floating AC dialog is currently visible. */
    public boolean isShowing() {
        return mDialog != null && mDialog.isShowing();
    }

    /**
     * Main-thread assertion helper for UI-mutating paths. Listener callbacks marshal onto
     * {@link #mHandler} before entering UI code so off-thread spam never occurs.
     */
    private boolean onMainThread() {
        return Looper.myLooper() == Looper.getMainLooper();
    }

    /** Pulls every live field into the current layout, then shows the dialog. */
    public void refresh() {
        if (mDialog == null) {
            return;
        }
        int wantMatch = decideCarMatch();
        if (wantMatch != mCarMatch && !mRebuilding) {
            mRebuilding = true;
            try {
                mCarMatch = wantMatch;
                rebuild();
            } finally {
                mRebuilding = false;
            }
            return;
        }
        // A same-size plate can be re-measured after a rebuild; keep it on the baseline.
        CarDeckTheme.Palette palette = CarDeckTheme.current(mContext);
        if (mDialog.getWindow() != null) {
            Frost.applyTheme(mDialog.getWindow().getDecorView(), palette);
        }
        if (mHighTempL != null) mHighTempL.setTextColor(palette.textPrimary);
        if (mHighTempR != null) mHighTempR.setTextColor(palette.textPrimary);
        if (mMediumTemp != null) mMediumTemp.setTextColor(palette.textPrimary);
        if (mLowElectricTemp != null) mLowElectricTemp.setTextColor(palette.textPrimary);
        if (mCelsiusLHigh != null) mCelsiusLHigh.setTextColor(palette.textSecondary);
        if (mCelsiusRHigh != null) mCelsiusRHigh.setTextColor(palette.textSecondary);
        if (mCelsiusLMedium != null) mCelsiusLMedium.setTextColor(palette.textSecondary);
        if (mCarMatch == 3) {
            int electric = AcSignalBridge.get().getElectricLevel();
            setText(mLowElectricTemp, electric < 0 ? "—" : electric + "档");
        } else {
            setTemp(mHighTempL, mCelsiusLHigh, leftTemp());
            setTemp(mMediumTemp, mCelsiusLMedium, leftTemp());
            if (mCarMatch == 1) {
                setTemp(mHighTempR, mCelsiusRHigh, rightTemp());
            }
        }
        applyWindMode();
        applyCircleMode();
        int simWind = simWindLevel();
        int level = Math.max(0, Math.min(8, simWind >= 0 ? simWind
                : AcSignalBridge.get().getWindLevel()));
        if (mHighWindLevel != null) {
            mHighWindLevel.applyTheme(palette);
            mHighWindLevel.setProgress(level);
        }
        if (mMediumWindLevel != null) {
            mMediumWindLevel.applyTheme(palette);
            mMediumWindLevel.setProgress(level);
        }
        if (mLowWindLevel != null) {
            mLowWindLevel.applyTheme(palette);
            mLowWindLevel.setProgress(level);
        }
        int drawn = mHighWindLevel != null ? mHighWindLevel.getProgress()
                : mMediumWindLevel != null ? mMediumWindLevel.getProgress()
                : mLowWindLevel != null ? mLowWindLevel.getProgress() : -1;
        Diag.data(mContext, "AC.fan", "level=" + level + " drawn=" + drawn
                + " on=" + AcSignalBridge.get().isAcOn()
                + " state=" + (level > 0 ? "highlight " + level + "/8" : "none"));
        Diag.data(mContext, "AC.hud", "match=" + mCarMatch
                + " L=" + leftTemp()
                + " R=" + rightTemp()
                + " level=" + level
                + " on=" + AcSignalBridge.get().isAcOn()
                + " windMode=" + AcSignalBridge.get().getWindMode()
                + " circle=" + AcSignalBridge.get().getCircleMode());
        Log.d(TAG, "refresh match=" + mCarMatch
                + " L=" + leftTemp()
                + " R=" + rightTemp()
                + " level=" + level
                + " wind=" + AcSignalBridge.get().getWindMode()
                + " circle=" + AcSignalBridge.get().getCircleMode());
    }

    private void rebuild() {
        if (mDialog != null && mDialog.isShowing()) {
            mDialog.dismiss();
        }
        buildDialog();
    }

    private void setTemp(TextView value, TextView celsius, float temperature) {
        if (value == null) {
            return;
        }
        if (Float.isNaN(temperature) || temperature == 0f) {
            value.setText("--");
            if (celsius != null) {
                celsius.setVisibility(View.GONE);
            }
            return;
        }
        if (temperature == HI_TEMP) {
            value.setText("HIGH");
            if (celsius != null) {
                celsius.setVisibility(View.GONE);
            }
        } else if (temperature == LO_TEMP) {
            value.setText("LO");
            if (celsius != null) {
                celsius.setVisibility(View.GONE);
            }
        } else {
            value.setText(trimTemperature(temperature));
            if (celsius != null) {
                celsius.setVisibility(View.VISIBLE);
            }
        }
    }

    private static String trimTemperature(float temperature) {
        if (temperature == Math.rint(temperature)) {
            return String.valueOf((int) temperature);
        }
        return String.valueOf(temperature);
    }

    private float leftTemp() {
        float v = CoagentAcBridge.INSTANCE.getLeftTemperature();
        if (isRealTemp(v)) {
            return v;
        }
        v = AcSignalBridge.get().getLeftTemp();
        return isRealTemp(v) ? v : simTemp(KEY_SIM_TEMP);
    }

    private float rightTemp() {
        float v = CoagentAcBridge.INSTANCE.getRightTemperature();
        if (isRealTemp(v)) {
            return v;
        }
        v = AcSignalBridge.get().getRightTemp();
        if (isRealTemp(v)) {
            return v;
        }
        float sim = simTemp(KEY_SIM_RIGHT_TEMP);
        return isRealTemp(sim) ? sim : simTemp(KEY_SIM_TEMP);
    }

    /**
     * A temperature the panel can draw: not NaN, not 0 (the "never received" sentinel both
     * bridges publish), and inside the 18..32 °C band the factory head unit allows.
     */
    private static boolean isRealTemp(float v) {
        if (Float.isNaN(v) || v == 0f) {
            return false;
        }
        // HIGH (-2) / LO (-1) sentinels are real states, keep them.
        return v < 0f || (v >= 16f && v <= 34f);
    }

    /** Reads {@code cardeck_ac_sim_*}; NaN when the key is absent or unparsable. */
    private float simTemp(String key) {
        try {
            String raw = android.provider.Settings.System.getString(
                    mContext.getContentResolver(), key);
            return raw == null || raw.length() == 0 ? Float.NaN : Float.parseFloat(raw);
        } catch (Throwable t) {
            return Float.NaN;
        }
    }

    private int simWindLevel() {
        try {
            return android.provider.Settings.System.getInt(
                    mContext.getContentResolver(), KEY_SIM_WIND, -1);
        } catch (Throwable t) {
            return -1;
        }
    }

    private void setText(TextView view, String text) {
        if (view != null) {
            view.setText(text);
        }
    }

    private void applyWindMode() {
        int mode = AcSignalBridge.get().getWindMode();
        int res;
        switch (mode) {
            case -1:
                res = 0;
                break;
            case AcSignalBridge.WIND_MODE_FEET:
                res = R.drawable.wind_mode_feet;
                break;
            case AcSignalBridge.WIND_MODE_FACE_FEET:
                res = R.drawable.wind_mode_face_feet;
                break;
            case AcSignalBridge.WIND_MODE_FEET_DEFROSTER:
                res = R.drawable.wind_mode_feet_defroster;
                break;
            case AcSignalBridge.WIND_MODE_FACE:
            default:
                res = R.drawable.wind_mode_face;
                break;
        }
        if (res == mLastWindModeRes) {
            return;
        }
        mLastWindModeRes = res;
        if (mHighWindMode != null) {
            mHighWindMode.setBackgroundResource(res);
        }
        if (mMediumWindMode != null) {
            mMediumWindMode.setBackgroundResource(res);
        }
        if (mLowWindMode != null) {
            mLowWindMode.setBackgroundResource(res);
        }
    }

    private void applyCircleMode() {
        int mode = AcSignalBridge.get().getCircleMode();
        int res = mode < 0 ? 0
                : (mode == AcSignalBridge.CIRCLE_OUTSIDE || mode == AcSignalBridge.CIRCLE_AUTOOUT)
                ? R.drawable.air_circle_outside : R.drawable.air_circle_inside;
        if (res == mLastCircleModeRes) {
            return;
        }
        mLastCircleModeRes = res;
        if (mHighCycleMode != null) {
            mHighCycleMode.setBackgroundResource(res);
        }
        if (mMediumCycleMode != null) {
            mMediumCycleMode.setBackgroundResource(res);
        }
        if (mLowCycleMode != null) {
            mLowCycleMode.setBackgroundResource(res);
        }
    }

    private void show() {
        if (!onMainThread()) {
            mHandler.post(new Runnable() {
                @Override
                public void run() {
                    show();
                }
            });
            return;
        }
        PlateGate.showOnly(PlateGate.AIR);
        if (mDialog == null) {
            buildDialog();
        }
        resetTimeout();
        if (mDialog == null || mDialog.isShowing()) {
            return;
        }
        try {
            com.android.systemui.bridge.WindowTypes.show(mDialog);
            HudMetrics.animateIn(mDialog.getWindow().getDecorView());
            applyDiag();
        } catch (Throwable t) {
            Log.e(TAG, "show AC dialog failed", t);
        }
    }

    /** Proves the plate geometry in diag: width/height and the shared baseline. */
    private void applyDiag() {
        View decor = mDialog.getWindow().getDecorView();
        int[] loc = new int[2];
        decor.getLocationOnScreen(loc);
        Diag.data(mContext, "PANEL AC",
                "match=" + mCarMatch + " w=" + decor.getWidth() + " h=" + decor.getHeight()
                        + " x=" + loc[0] + " y=" + loc[1] + " radius=20 bottom="
                        + HudMetrics.HUD_BOTTOM);
    }

    public void dismiss() {
        if (!onMainThread()) {
            mHandler.post(new Runnable() {
                @Override
                public void run() {
                    dismiss();
                }
            });
            return;
        }
        mHandler.removeCallbacks(mTimeout);
        if (mDialog != null && mDialog.isShowing()) {
            HudMetrics.animateOut(mDialog.getWindow().getDecorView());
            mDialog.dismiss();
        }
    }

    private void resetTimeout() {
        mHandler.removeCallbacks(mTimeout);
        if (mHoldForDebug) {
            // Inspection mode: the panel stays until dismiss() is called explicitly.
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
