package com.android.systemui.statusbar.phone;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewStub;
import android.widget.ImageView;
import android.widget.SeekBar;
import android.widget.TextView;

import com.android.systemui.Diag;
import com.android.systemui.R;
import com.android.systemui.carplay.host.CoagentAcBridge;
import com.android.systemui.glass.Frost;
import com.android.systemui.ui.CarDeckTheme;
import com.android.systemui.ui.GlassSurface;

import java.util.Locale;

/**
 * The HVAC card embedded in the pull-down panel. The factory has three variants and picks one by
 * car type ({@code getCurCarType()}): high (dual zone), medium (single zone with passenger sync)
 * and low (electric AC level). CarDeck has no model string, so the choice is capability driven:
 * electric AC present → low, otherwise dual zone when the two set temperatures differ → high,
 * else medium.
 *
 * <p>Temperatures read from {@link CoagentAcBridge}; writes go back over {@link AcSignalBridge}
 * (tx6 / tx22 / tx16), which is the same AIDL the factory {@code AirConditionManager} used.
 */
public class DropDownAirCard implements AcSignalBridge.Listener {
    private static final String TAG = "CarDeck.AirCard";

    private static final float LO_TEMP = -1f;
    private static final float HI_TEMP = -2f;
    private static final float MIN_TEMP = 18f;
    private static final float MAX_TEMP = 32f;
    private static final int ELECTRIC_STEPS = 15;

    // Same simulation channel the desktop AC card uses (AcSource) so the pull-down never shows
    // "--" while the desk card shows a temperature. Only consulted when coagent.ac has produced
    // no live value; a real car keeps using the binder.
    private static final String KEY_SIM_TEMP = "cardeck_ac_sim_temp";
    private static final String KEY_SIM_RIGHT_TEMP = "cardeck_ac_sim_right_temp";
    private static final String KEY_SIM_ON = "cardeck_ac_sim_on";
    private static final String KEY_SIM_AUTO = "cardeck_ac_sim_auto";
    private static final String KEY_SIM_ELECTRIC = "cardeck_ac_sim_electric";

    private final Context mContext;
    private final Handler mMain = new Handler(Looper.getMainLooper());
    private final kotlin.jvm.functions.Function0<kotlin.Unit> mTempListener =
            new kotlin.jvm.functions.Function0<kotlin.Unit>() {
                @Override
                public kotlin.Unit invoke() {
                    postRefresh();
                    return kotlin.Unit.INSTANCE;
                }
            };
    private final Runnable mRefreshRunnable = new Runnable() {
        @Override
        public void run() {
            mRefreshPosted = false;
            refresh();
        }
    };
    private final Runnable mNudgeRunnable = new Runnable() {
        @Override
        public void run() {
            AcSignalBridge.get().nudge();
            CoagentAcBridge.INSTANCE.nudge();
        }
    };
    private View mRoot;
    private TextView mTempL;
    private TextView mTempR;
    private TextView mTempElectric;
    private TextView mCelsiusL;
    private TextView mCelsiusR;
    private SeekBar mSeekL;
    private SeekBar mSeekR;
    private SeekBar mSeekElectric;
    private ImageView mSync;
    private ImageView mAuto;
    private AcPowerView mPower;
    private View[] mStepButtons;

    private boolean mDual;
    private boolean mElectric;
    private boolean mListening;
    private boolean mRefreshPosted;
    private boolean mDirty;
    private int mLastPaletteKey = 0;
    private int mLastAutoState = -1;
    private int mLastSyncState = -1;
    /** The stub currently inflated ("low"/"high"/"medium"); null before the first attach. */
    private String mVariant;
    /** Layout named by the factory car type; null when the model string is unavailable. */
    private String mTypeVariant;
    /** 0 = nothing known yet, 1 = electric, 2 = dual zone, 3 = single zone. */
    private int mCapability;
    private boolean mRebuildPosted;
    private final Runnable mRebuildRunnable = new Runnable() {
        @Override
        public void run() {
            mRebuildPosted = false;
            if (mRoot == null) {
                return;
            }
            ViewGroup parent = (ViewGroup) mRoot.getParent();
            if (parent == null) {
                return;
            }
            int index = parent.indexOfChild(mRoot);
            ViewGroup.LayoutParams params = mRoot.getLayoutParams();
            String want = wantVariant();
            detach();
            parent.removeView(mRoot);
            mRoot = null;
            mDual = false;
            mElectric = false;
            mListening = false;
            int layout = "low".equals(want) ? R.layout.drop_down_air_low
                    : "high".equals(want) ? R.layout.drop_down_air_high
                    : R.layout.drop_down_air_medium;
            int id = "low".equals(want) ? R.id.drop_down_air_low
                    : "high".equals(want) ? R.id.drop_down_air_high
                    : R.id.drop_down_air_medium;
            View rebuilt = LayoutInflater.from(mContext).inflate(layout, parent, false);
            rebuilt.setId(id);
            parent.addView(rebuilt, index, params);
            mRoot = rebuilt;
            mVariant = want;
            mDual = "high".equals(want);
            mElectric = "low".equals(want);
            mCapability = currentCapability();
            AcSignalBridge.get().attachContext(mContext);
            if (!mListening) {
                AcSignalBridge.get().addListener(DropDownAirCard.this);
                CoagentAcBridge.INSTANCE.addTemperatureListener(mTempListener);
                mListening = true;
            }
            bindViews();
            refresh();
            Diag.data(mContext, "AC.panel.variant", "rebuilt=" + mVariant);
        }
    };

    public DropDownAirCard(Context context) {
        mContext = context;
    }

    /** Inflates exactly one of the three factory stubs and binds it. Returns the card root. */
    public View attach(View panelRoot) {
        AcSignalBridge.get().attachContext(mContext);
        if (!mListening) {
            AcSignalBridge.get().addListener(this);
            CoagentAcBridge.INSTANCE.addTemperatureListener(mTempListener);
            mListening = true;
        }
        int stubId;
        int layoutId;
        // Factory rule first: the car model string picks the strip (see UnitConfig), exactly like
        // PhoneStatusBar.initACAndBrightness(). Only a unit that cannot answer falls back to the
        // signal heuristic — which on this fuel S401 wrongly read electric=0 as "electric AC".
        mTypeVariant = UnitConfig.airVariant(mContext);
        if ("low".equals(mTypeVariant)) {
            stubId = R.id.drop_down_air_low;
            layoutId = R.layout.drop_down_air_low;
            mElectric = true;
            mVariant = "low";
        } else if ("high".equals(mTypeVariant)) {
            stubId = R.id.drop_down_air_high;
            layoutId = R.layout.drop_down_air_high;
            mDual = true;
            mVariant = "high";
        } else if ("medium".equals(mTypeVariant)) {
            stubId = R.id.drop_down_air_medium;
            layoutId = R.layout.drop_down_air_medium;
            mVariant = "medium";
        } else if (AcSignalBridge.get().hasElectricAc()) {
            stubId = R.id.drop_down_air_low;
            layoutId = R.layout.drop_down_air_low;
            mElectric = true;
            mVariant = "low";
        } else if (isDualZone()) {
            stubId = R.id.drop_down_air_high;
            layoutId = R.layout.drop_down_air_high;
            mDual = true;
            mVariant = "high";
        } else {
            stubId = R.id.drop_down_air_medium;
            layoutId = R.layout.drop_down_air_medium;
            mVariant = "medium";
        }
        View target = panelRoot.findViewById(stubId);
        if (target instanceof ViewStub) {
            mRoot = ((ViewStub) target).inflate();
            mRoot.setId(stubId);
        } else if (target != null) {
            mRoot = target;
        } else {
            View existing = findInflatedAirRoot(panelRoot);
            if (existing != null && existing.getParent() instanceof ViewGroup) {
                ViewGroup parent = (ViewGroup) existing.getParent();
                int index = parent.indexOfChild(existing);
                ViewGroup.LayoutParams lp = existing.getLayoutParams();
                parent.removeView(existing);
                mRoot = LayoutInflater.from(mContext).inflate(layoutId, parent, false);
                mRoot.setId(stubId);
                parent.addView(mRoot, index, lp);
            } else {
                Log.w(TAG, "no air-condition stub in panel layout");
                return null;
            }
        }
        mCapability = currentCapability();
        bindViews();
        refresh();
        Diag.data(mContext, "AC.panel.variant", "pick=" + mVariant
                + " carType=" + UnitConfig.carType(mContext)
                + " electric=" + AcSignalBridge.get().hasElectricAc()
                + " left=" + leftTemp() + " right=" + rightTemp());
        return mRoot;
    }

    private static View findInflatedAirRoot(View panelRoot) {
        int[] ids = new int[] {
                R.id.drop_down_air_low,
                R.id.drop_down_air_high,
                R.id.drop_down_air_medium
        };
        for (int i = 0; i < ids.length; i++) {
            View v = panelRoot.findViewById(ids[i]);
            if (v != null && !(v instanceof ViewStub)) {
                return v;
            }
        }
        return null;
    }

    public void detach() {
        mMain.removeCallbacks(mRefreshRunnable);
        mMain.removeCallbacks(mNudgeRunnable);
        mMain.removeCallbacks(mRebuildRunnable);
        mRefreshPosted = false;
        mRebuildPosted = false;
        if (mListening) {
            AcSignalBridge.get().removeListener(this);
            CoagentAcBridge.INSTANCE.removeTemperatureListener(mTempListener);
            mListening = false;
        }
    }

    /** Electric > dual zone > single zone, the same order {@link #attach} uses. */
    private int currentCapability() {
        if (AcSignalBridge.get().hasElectricAc()) {
            return 1;
        }
        // Before coagent.ac has ever reported, two NaNs are "unknown", not "single zone".
        if (Float.isNaN(leftTemp()) && Float.isNaN(rightTemp())) {
            return 0;
        }
        return isDualZone() ? 2 : 3;
    }

    private String wantVariant() {
        if (mTypeVariant != null) {
            return mTypeVariant;
        }
        if (AcSignalBridge.get().hasElectricAc()) {
            return "low";
        }
        return isDualZone() ? "high" : "medium";
    }

    /**
     * The first shade expansion can happen before {@code coagent.ac} has delivered the electric
     * level or the passenger temperature, which would leave the medium layout stuck for the life
     * of the process. Swap the inflated stub once the capability becomes knowable.
     */
    private void maybeRebuildVariant() {
        if (mRoot == null || mRebuildPosted || mTypeVariant != null) {
            // A factory car-type layout is authoritative; live signals must not swap it.
            return;
        }
        int now = currentCapability();
        if (now == 0 || now == mCapability) {
            return;
        }
        if (wantVariant().equals(mVariant)) {
            mCapability = now; // signal clarified but the inflated layout is already right
            return;
        }
        // Layouts are ordered electric (1) < dual (2) < single (3). Always follow the live signal:
        // a late electric level upgrades medium→low, and losing electric downgrades low→medium so
        // the single-zone temperature controls come back.
        Diag.data(mContext, "AC.panel.variant", "rebuild " + mVariant + " cap " + mCapability
                + "->" + now);
        mRebuildPosted = true;
        mMain.post(mRebuildRunnable);
    }

    @Override
    public void onAcSignalsChanged() {
        postRefresh();
    }

    private void postRefresh() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            refresh();
        } else if (!mRefreshPosted) {
            mRefreshPosted = true;
            mMain.post(mRefreshRunnable);
        }
    }

    /** Forced refresh when the shade opens, flushing any updates deferred while hidden. */
    public void refreshOnShow() {
        mDirty = false;
        refreshInternal(true);
    }

    private void scheduleNudge() {
        mMain.removeCallbacks(mNudgeRunnable);
        mMain.postDelayed(mNudgeRunnable, 350L);
    }

    private boolean isDualZone() {
        // Simulation is a single-zone stand-in (the desk card shows one temperature), so never
        // grow the strip into the two-row dual layout just because the sim keys differ.
        if (simMode()) {
            return false;
        }
        float left = leftTemp();
        float right = rightTemp();
        return !Float.isNaN(left) && !Float.isNaN(right) && left != right;
    }

    /**
     * True while no binder has reported a temperature, i.e. the car's AC service is absent or has
     * not answered yet. In that state reads and writes go to the simulation keys instead of a
     * binder call that would silently do nothing.
     */
    private boolean simMode() {
        float live = CoagentAcBridge.INSTANCE.getLeftTemperature();
        if (!isRealTemp(live)) {
            live = AcSignalBridge.get().getLeftTemp();
        }
        return !isRealTemp(live);
    }

    private static boolean isRealTemp(float v) {
        if (Float.isNaN(v) || v == 0f) {
            return false;
        }
        return v < 0f || (v >= 16f && v <= 34f);
    }

    private float simGet(String key, float fallback) {
        if (mContext == null) {
            return fallback;
        }
        try {
            String raw = android.provider.Settings.System.getString(
                    mContext.getContentResolver(), key);
            if (raw == null || raw.trim().isEmpty()) {
                return fallback;
            }
            return Float.parseFloat(raw.trim());
        } catch (Throwable t) {
            return fallback;
        }
    }

    private void simPut(String key, float value) {
        if (mContext == null) {
            return;
        }
        try {
            android.provider.Settings.System.putString(
                    mContext.getContentResolver(), key, String.valueOf(value));
        } catch (Throwable t) {
            Log.w(TAG, "sim write " + key + " failed", t);
        }
    }

    /** Live driver temperature: CoagentAcBridge first, then the tx7 copy in AcSignalBridge. */
    private float leftTemp() {
        float v = CoagentAcBridge.INSTANCE.getLeftTemperature();
        if (isRealTemp(v)) {
            return v;
        }
        v = AcSignalBridge.get().getLeftTemp();
        if (isRealTemp(v)) {
            return v;
        }
        return simGet(KEY_SIM_TEMP, Float.NaN);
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
        return simGet(KEY_SIM_RIGHT_TEMP, Float.NaN);
    }

    private boolean acOn() {
        return simMode() ? simGet(KEY_SIM_ON, 0f) != 0f : AcSignalBridge.get().isAcOn();
    }

    private boolean autoOn() {
        return simMode() ? simGet(KEY_SIM_AUTO, 0f) != 0f : AcSignalBridge.get().isAutoOn();
    }

    private int electricLevel() {
        return simMode()
                ? (int) simGet(KEY_SIM_ELECTRIC, -1f)
                : AcSignalBridge.get().getElectricLevel();
    }

    private void bindViews() {
        mLastPaletteKey = 0;
        mLastAutoState = -1;
        mLastSyncState = -1;
        Frost.bindAll(mRoot);
        if (!(mRoot.getBackground() instanceof GlassSurface)) {
            Frost.bindCard(mRoot);
        }
        mTempL = (TextView) mRoot.findViewById(R.id.temp_l);
        mCelsiusL = (TextView) mRoot.findViewById(R.id.celsius_l);
        mSeekL = (SeekBar) mRoot.findViewById(R.id.seekbar_l);
        bindSide(mSeekL, mTempL, true);
        bindStep(mRoot.findViewById(R.id.reduce_l), mSeekL, -1);
        bindStep(mRoot.findViewById(R.id.plus_l), mSeekL, +1);

        if (mDual) {
            mTempR = (TextView) mRoot.findViewById(R.id.temp_r);
            mCelsiusR = (TextView) mRoot.findViewById(R.id.celsius_r);
            mSeekR = (SeekBar) mRoot.findViewById(R.id.seekbar_r);
            bindSide(mSeekR, mTempR, false);
            bindStep(mRoot.findViewById(R.id.reduce_r), mSeekR, -1);
            bindStep(mRoot.findViewById(R.id.plus_r), mSeekR, +1);
        }

        if (mElectric) {
            mTempElectric = (TextView) mRoot.findViewById(R.id.electric_temp);
            mSeekElectric = (SeekBar) mRoot.findViewById(R.id.electric_seekbar);
            if (mSeekElectric != null) {
                mSeekElectric.setMax(ELECTRIC_STEPS);
                mSeekElectric.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                    @Override
                    public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                        if (fromUser) {
                            setElectricText(progress + 1);
                        }
                    }

                    @Override
                    public void onStartTrackingTouch(SeekBar seekBar) {
                    }

                    @Override
                    public void onStopTrackingTouch(SeekBar seekBar) {
                        int level = seekBar.getProgress() + 1;
                        setElectricText(level);
                        Diag.data(mContext, "AC.panel", "req electric level=" + level);
                        AcSignalBridge.get().requestElectricAcTemp(true, level);
                        scheduleNudge();
                    }
                });
            }
            bindStep(mRoot.findViewById(R.id.electric_reduce), mSeekElectric, -1);
            bindStep(mRoot.findViewById(R.id.electric_plus), mSeekElectric, +1);
        }

        mSync = (ImageView) mRoot.findViewById(R.id.sync);
        if (mSync != null) {
            mSync.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    boolean target = !AcSignalBridge.get().isSyncOn();
                    Diag.data(mContext, "AC.panel", "click sync target=" + target);
                    AcSignalBridge.get().requestSyncMode(target);
                    scheduleNudge();
                }
            });
        }
        mAuto = (ImageView) mRoot.findViewById(R.id.auto);
        if (mAuto != null) {
            mAuto.setClickable(true);
            mAuto.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    boolean target = !autoOn();
                    Diag.data(mContext, "AC.panel", "click auto target=" + target
                            + " curOn=" + acOn() + " sim=" + simMode());
                    if (target && !acOn()) {
                        AcSignalBridge.get().requestAcPower(true, true);
                        if (simMode()) {
                            simPut(KEY_SIM_ON, 1f);
                        }
                    }
                    if (simMode()) {
                        simPut(KEY_SIM_AUTO, target ? 1f : 0f);
                    }
                    AcSignalBridge.get().requestAutoMode(true, target);
                    scheduleNudge();
                }
            });
        }

        mPower = (AcPowerView) mRoot.findViewById(R.id.ac_power);
        if (mPower != null) {
            mPower.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    boolean target = !acOn();
                    Diag.data(mContext, "AC.panel", "click power target=" + target
                            + " curOn=" + acOn() + " sim=" + simMode());
                    if (simMode()) {
                        simPut(KEY_SIM_ON, target ? 1f : 0f);
                    }
                    AcSignalBridge.get().requestAcPower(target, true);
                    mPower.setOn(target);
                    scheduleNudge();
                }
            });
        }
        mStepButtons = new View[] {
                mRoot.findViewById(R.id.reduce_l),
                mRoot.findViewById(R.id.plus_l),
                mRoot.findViewById(R.id.reduce_r),
                mRoot.findViewById(R.id.plus_r),
                mRoot.findViewById(R.id.electric_reduce),
                mRoot.findViewById(R.id.electric_plus)
        };
    }

    private void bindSide(final SeekBar seekBar, final TextView label, final boolean driver) {
        if (seekBar == null) {
            return;
        }
        seekBar.setMax(30);
        seekBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
                if (fromUser) {
                    setTempText(label, driver ? mCelsiusL : mCelsiusR, progressToTemp(progress));
                }
            }

            @Override
            public void onStartTrackingTouch(SeekBar bar) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar bar) {
                float temp = progressToTemp(bar.getProgress());
                setTempText(label, driver ? mCelsiusL : mCelsiusR, temp);
                Diag.data(mContext, "AC.panel", "req temp side=" + (driver ? 0 : 1) + " temp=" + temp
                        + " sim=" + simMode());
                if (simMode()) {
                    simPut(driver ? KEY_SIM_TEMP : KEY_SIM_RIGHT_TEMP, temp);
                }
                AcSignalBridge.get().requestAcTemp(driver ? 0 : 1, temp);
                scheduleNudge();
            }
        });
    }

    private void bindStep(View button, final SeekBar seekBar, final int delta) {
        if (button == null || seekBar == null) {
            return;
        }
        button.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                int target = Math.max(0, Math.min(seekBar.getMax(), seekBar.getProgress() + delta));
                seekBar.setProgress(target);
                boolean driver = seekBar == mSeekL;
                if (seekBar == mSeekElectric) {
                    int level = target + 1;
                    setElectricText(level);
                    Diag.data(mContext, "AC.panel", "step electric level=" + level);
                    if (simMode()) {
                        simPut(KEY_SIM_ELECTRIC, level);
                    }
                    AcSignalBridge.get().requestElectricAcTemp(true, level);
                } else {
                    float temp = progressToTemp(target);
                    setTempText(driver ? mTempL : mTempR, driver ? mCelsiusL : mCelsiusR, temp);
                    Diag.data(mContext, "AC.panel", "step temp side=" + (driver ? 0 : 1) + " temp=" + temp
                            + " sim=" + simMode());
                    if (simMode()) {
                        simPut(driver ? KEY_SIM_TEMP : KEY_SIM_RIGHT_TEMP, temp);
                    }
                    AcSignalBridge.get().requestAcTemp(driver ? 0 : 1, temp);
                }
                scheduleNudge();
            }
        });
    }

    /** Repaints both zones from the live bridge values (deferred when shade is hidden). */
    public void refresh() {
        refreshInternal(false);
    }

    private void refreshInternal(boolean force) {
        if (mRoot == null) {
            return;
        }
        if (!force && !mRoot.isShown()) {
            mDirty = true;
            return;
        }
        mDirty = false;
        CarDeckTheme.Palette palette = CarDeckTheme.current(mContext);
        int pKey = (palette.id * 37) ^ (palette.night ? 1 : 0) ^ (palette.cardFill * 17) ^ (palette.accent * 31);
        boolean themeChanged = pKey != mLastPaletteKey;
        mLastPaletteKey = pKey;
        Frost.applyTheme(mRoot, palette);
        if (themeChanged) {
            if (mTempL != null) mTempL.setTextColor(palette.textPrimary);
            if (mTempR != null) mTempR.setTextColor(palette.textPrimary);
            if (mTempElectric != null) mTempElectric.setTextColor(palette.textPrimary);
            if (mCelsiusL != null) mCelsiusL.setTextColor(palette.textSecondary);
            if (mCelsiusR != null) mCelsiusR.setTextColor(palette.textSecondary);
        }
        maybeRebuildVariant();
        float left = leftTemp();
        float right = rightTemp();
        setTempText(mTempL, mCelsiusL, left);
        if (mSeekL != null) {
            if (themeChanged) Frost.tintSeekBar(mSeekL, palette);
            mSeekL.setProgress(tempToProgress(left));
        }
        if (mDual) {
            setTempText(mTempR, mCelsiusR, right);
            if (mSeekR != null) {
                if (themeChanged) Frost.tintSeekBar(mSeekR, palette);
                mSeekR.setProgress(tempToProgress(right));
            }
        }
        if (mElectric) {
            int level = electricLevel();
            if (mSeekElectric != null) {
                if (themeChanged) Frost.tintSeekBar(mSeekElectric, palette);
                mSeekElectric.setProgress(Math.max(0, Math.min(ELECTRIC_STEPS, level) - 1));
            }
            setElectricText(level);
        }
        boolean autoOn = autoOn();
        if (mAuto != null) {
            int st = autoOn ? 1 : 0;
            if (themeChanged || mLastAutoState != st) {
                mLastAutoState = st;
                mAuto.setBackground(Frost.discDrawable(palette, autoOn));
                mAuto.setColorFilter(autoOn ? palette.accentBright : palette.textPrimary,
                        android.graphics.PorterDuff.Mode.SRC_IN);
                mAuto.setAlpha(autoOn ? 1f : 0.72f);
            }
        }
        boolean syncOn = AcSignalBridge.get().isSyncOn();
        if (mSync != null) {
            int st = syncOn ? 1 : 0;
            if (themeChanged || mLastSyncState != st) {
                mLastSyncState = st;
                mSync.setBackground(Frost.discDrawable(palette, syncOn));
                mSync.setColorFilter(syncOn ? palette.accentBright : palette.textPrimary,
                        android.graphics.PorterDuff.Mode.SRC_IN);
                mSync.setAlpha(syncOn ? 1f : 0.72f);
            }
        }
        if (mPower != null) {
            if (themeChanged) mPower.applyTheme(palette);
            mPower.setOn(acOn());
        }
        if (themeChanged && mStepButtons != null) {
            for (View v : mStepButtons) {
                if (v != null) {
                    v.setBackground(Frost.discDrawable(palette, false));
                }
            }
        }
        Diag.data(mContext, "AC.panel.state", "L=" + left + " R=" + right
                + " on=" + acOn() + " auto=" + autoOn + " sync=" + syncOn
                + " sim=" + simMode()
                + " powerView=" + (mPower != null ? (mPower.isOn() ? "on" : "off") : "absent"));
        Diag.data(mContext, "AC.panel.fan", "level=" + AcSignalBridge.get().getWindLevel()
                + " mode=" + AcSignalBridge.get().getWindMode()
                + " circle=" + AcSignalBridge.get().getCircleMode());
    }

    private static float progressToTemp(int progress) {
        if (progress <= 0) {
            return LO_TEMP;
        }
        if (progress >= 30) {
            return HI_TEMP;
        }
        return (progress / 2.0f) + 17.5f;
    }

    private static int tempToProgress(float temp) {
        if (temp == LO_TEMP || temp == MIN_TEMP - 0.5f || Float.isNaN(temp)) {
            return 0;
        }
        if (temp == HI_TEMP || temp == MAX_TEMP + 0.5f) {
            return 30;
        }
        return Math.max(0, Math.min(30, (int) ((temp - 17.5f) * 2f)));
    }

    private void setTempText(TextView label, TextView celsius, float temp) {
        if (label == null) {
            return;
        }
        if (temp == LO_TEMP || temp == MIN_TEMP - 0.5f) {
            label.setText("LOW");
            if (celsius != null) {
                celsius.setVisibility(View.GONE);
            }
            return;
        }
        if (temp == HI_TEMP || temp == MAX_TEMP + 0.5f) {
            label.setText("HIGH");
            if (celsius != null) {
                celsius.setVisibility(View.GONE);
            }
            return;
        }
        if (Float.isNaN(temp)) {
            label.setText("--");
            if (celsius != null) {
                celsius.setVisibility(View.GONE);
            }
            return;
        }
        label.setText(String.format(Locale.US, "%.1f", temp));
        if (celsius != null) {
            celsius.setVisibility(View.VISIBLE);
        }
    }

    private void setElectricText(int level) {
        if (mTempElectric == null) {
            return;
        }
        mTempElectric.setText(level <= 0
                ? "—"
                : String.format(Locale.US, "%d档", Math.min(ELECTRIC_STEPS, level)));
    }
}
