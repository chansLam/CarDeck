package com.android.systemui.launcher.home;

import android.content.ContentResolver;
import android.content.Context;
import android.database.ContentObserver;
import android.os.Binder;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.provider.Settings;
import android.util.Log;

import com.android.systemui.Diag;
import com.android.systemui.R;

import java.util.Locale;

/**
 * Air-conditioner feed for the 空调 card (same shape as {@link TireSignalSource}: worker thread,
 * Settings observer, main-thread {@link Listener}; every binder call is wrapped in
 * {@code catch (Throwable)} and never reaches the UI).
 *
 * <h3>Real source (factory-verified, S311WT_SystemUI jadx)</h3>
 * {@code com.incall.proxy.ac.AirConditionManager}: {@code SERVICE_NAME_AC = "coagent.ac"} resolved by
 * {@code ServiceManager.getService}. Only the wire protocol is reproduced with raw {@code transact()}:
 * <ul>
 *   <li>{@code IAirConditionInterface} ({@value #AC_DESCRIPTOR}): tx4 {@code requestACFanLevel(boolean
 *       isFront, int level)}, tx5 {@code requestACMode(boolean isFront, int mode)}, tx6
 *       {@code requestACTemp(int type, float temp)}, tx19 {@code registerCallback(IAirConditionCallback)},
 *       tx27 {@code getAirConditionInfo()}. The interface has no unregister transaction.</li>
 *   <li>{@code IAirConditionCallback} ({@value #CB_DESCRIPTOR}): tx1..tx25 (temp tx7, wind level tx5,
 *       wind mode tx6, state tx8, AUTO tx12, float window tx22 ...). Any notify triggers a re-pull of
 *       tx27, which is what the factory UI does too ({@code AirCondition.getTemp()} etc. always call
 *       {@code getAirConditionInfo()}).</li>
 *   <li>{@code AirConditionInfo} parcel (createFromParcel order): Switch frontMain, Switch
 *       refrigeration, CircleStatus, Switch subregion, byte isCompressorActive, FrontSwitch,
 *       TempRegionMode, WindMode windMode, float outsideTemperature, float insideTemperature, Switch
 *       frontDefrost, Switch rearDefrost, AutoMode autoMode, float leftTemperature, float
 *       rightTemperature, int windLevel, 5 × Switch, int pm25Inside, int pm25Outside, WindMode
 *       rearWindMode, int rearWindLevel, float rearTemperature, Switch autoModeSwitch, Switch
 *       rearAutoModeSwitch, 4 × SeatLevel, 3 × Switch, int electricTemperature, int
 *       rearElectricTemperature, int displayFloatWindow, ... (we stop there: the factory reader and
 *       writer disagree after {@code rearMain}).</li>
 * </ul>
 *
 * <h3>Factory display / step rules (see {@link #tempText}, {@link #stepUp}, {@link #stepDown})</h3>
 * {@code PhoneStatusBar}: {@code HI_TEMP=-2.0f}, {@code LO_TEMP=-1.0f}, {@code MAX_TEMP=32.0f},
 * {@code MIN_TEMP=18.0f}; {@code setTempLText}: LO or {@code MIN-0.5} → "LOW", HI or {@code MAX+0.5}
 * → "HIGH", otherwise the number; {@code setPlusClick}: LO → MIN, HI → no-op, else +0.5;
 * {@code setReduceClick}: LO → no-op, HI → MAX, else −0.5; seek bar {@code 17.5 + progress/2},
 * {@code max=30}. WeCarControl {@code com.tencent.wecarcontrol.a.a(float)} clamps requests to
 * [17.5, 32.5]. {@code AirConditionPanel.setWindOrCircle}: windLevel {@code <0 || >8} → 0,
 * {@code WTFanSpeedBar} max 8. {@code AirCondition.isAuto}: {@code autoMode != AutoMode.OFF}.
 *
 * <h3>Simulation channel (used only while coagent.ac is unavailable)</h3>
 * {@code Settings.System}: {@value #KEY_SIM_TEMP} (factory encoding: 17.5..32.5, {@code -1}=LOW,
 * {@code -2}=HIGH; default 25.0), {@value #KEY_SIM_WIND} (0..8, default 3), {@value #KEY_SIM_MODE}
 * (WindMode index 0..4/7 or name, default 1 = FACE_FEET), {@value #KEY_SIM_ON} (1/0, default 1);
 * optional extras {@value #KEY_SIM_INSIDE} (车内温度, unset = hidden) and {@value #KEY_SIM_AUTO}
 * (AutoMode index, default 0 = OFF). All observed live.
 */
final class AcSource {

    private static final String TAG = "CarDeck.Ac";

    static final String KEY_SIM_TEMP = "cardeck_ac_sim_temp";
    static final String KEY_SIM_WIND = "cardeck_ac_sim_wind";
    static final String KEY_SIM_MODE = "cardeck_ac_sim_mode";
    static final String KEY_SIM_ON = "cardeck_ac_sim_on";
    static final String KEY_SIM_INSIDE = "cardeck_ac_sim_inside";
    static final String KEY_SIM_AUTO = "cardeck_ac_sim_auto";
    /** Optional: right-zone temperature (default = {@link #KEY_SIM_TEMP}). */
    static final String KEY_SIM_RIGHT_TEMP = "cardeck_ac_sim_right_temp";
    /** Optional: electricTemperature level (default 0). */
    static final String KEY_SIM_ELECTRIC = "cardeck_ac_sim_electric";
    /** Optional: acIonizerState 1/0 (default 0). */
    static final String KEY_SIM_IONIZER = "cardeck_ac_sim_ionizer";
    /**
     * Optional: CircleStatus for the emulator card — index 0..3 (INSIDE / OUTSIDE / AUTOIN /
     * AUTOOUT) or the constant name (default unset = no 内/外循环 text).
     */
    static final String KEY_SIM_CIRCLE = "cardeck_ac_sim_circle";

    private static final String SERVICE_AC = "coagent.ac";
    private static final String AC_DESCRIPTOR = "com.incall.proxy.ac.IAirConditionInterface";
    private static final String CB_DESCRIPTOR = "com.incall.proxy.ac.IAirConditionCallback";
    private static final int TX_REQUEST_FAN_LEVEL = 4;
    private static final int TX_REQUEST_MODE = 5;
    private static final int TX_REQUEST_TEMP = 6;
    private static final int TX_REGISTER_CALLBACK = 19;
    private static final int TX_GET_INFO = 27;
    private static final int CB_FLOAT_WINDOW = 22;
    private static final int CB_LAST = 25;

    /** {@code IAirConditionListener.TYPE_FRONT_LEFT} — the card drives the driver zone. */
    static final int TYPE_FRONT_LEFT = 0;

    // ---- factory constants (PhoneStatusBar / WeCarControl), see class doc
    static final float HI_TEMP = -2.0f;
    static final float LO_TEMP = -1.0f;
    static final float MAX_TEMP = 32.0f;
    static final float MIN_TEMP = 18.0f;
    static final float STEP = 0.5f;
    static final float CLAMP_LOW = 17.5f;
    static final float CLAMP_HIGH = 32.5f;
    static final int WIND_MAX = 8;

    private static final long RETRY_MS = 10000L;

    /** One snapshot of everything the card renders. */
    static final class Snapshot {
        /** An {@code AirConditionInfo} (or the simulated equivalent) is available. */
        boolean valid;
        boolean real;
        float leftTemp = LO_TEMP;
        int windLevel;
        /** {@code AirConditionInfo.WindMode} constant name; null = unknown. */
        String windMode;
        /** {@code frontMain == Switch.ON}. */
        boolean on;
        /** {@code autoMode} constant name; null = unknown. */
        String autoMode;
        float insideTemp = Float.NaN;
        float outsideTemp = Float.NaN;
        int displayFloatWindow;
        /** {@code AirConditionInfo.rightTemperature} (factory encoding, -1 LOW / -2 HIGH). */
        float rightTemp = LO_TEMP;
        /** {@code AirConditionInfo.electricTemperature} — 电控空调档位. */
        int electricTemperature;
        /** {@code AirConditionInfo.CircleStatus} constant name (INSIDE / OUTSIDE / AUTOIN / AUTOOUT). */
        String circleStatus;
        /** {@code acIonizerState == Switch.ON} — factory {@code isPurifierOpen}. */
        boolean ionizerOn;

        Snapshot copy() {
            Snapshot s = new Snapshot();
            s.valid = valid;
            s.real = real;
            s.leftTemp = leftTemp;
            s.rightTemp = rightTemp;
            s.electricTemperature = electricTemperature;
            s.ionizerOn = ionizerOn;
            s.windLevel = windLevel;
            s.windMode = windMode;
            s.circleStatus = circleStatus;
            s.on = on;
            s.autoMode = autoMode;
            s.insideTemp = insideTemp;
            s.outsideTemp = outsideTemp;
            s.displayFloatWindow = displayFloatWindow;
            return s;
        }
    }

    interface Listener {
        void onAcSnapshot(Snapshot snapshot);
    }

    private final Context mContext;
    private volatile Listener mListener;
    private final Handler mMain = new Handler(Looper.getMainLooper());
    private volatile Handler mWorker;
    private HandlerThread mThread;
    private ContentObserver mObserver;
    private volatile boolean mRunning;

    // Worker-thread state.
    private final Snapshot mReal = new Snapshot();
    private IBinder mAc;
    private IBinder.DeathRecipient mAcDeath;
    private IBinder mRegisteredOn;
    private IBinder mCallback;
    private boolean mLoggedMissing;

    private final Runnable mRetry = new Runnable() {
        @Override
        public void run() {
            refreshLocked();
        }
    };
    private final Runnable mPull = new Runnable() {
        @Override
        public void run() {
            if (mAc != null) {
                pullInfoLocked();
            }
            refreshLocked();
        }
    };

    AcSource(Context context, Listener listener) {
        mContext = context.getApplicationContext() != null
                ? context.getApplicationContext() : context;
        mListener = listener;
        mReal.real = true;
    }

    void start() {
        if (mRunning) {
            return;
        }
        mRunning = true;
        mThread = new HandlerThread("cardeck-ac", android.os.Process.THREAD_PRIORITY_BACKGROUND);
        mThread.start();
        mWorker = new Handler(mThread.getLooper());
        mObserver = new ContentObserver(mWorker) {
            @Override
            public void onChange(boolean selfChange) {
                refreshLocked();
            }
        };
        com.android.systemui.core.perf.MainThreadAndObservers.registerSystemObserversSafe(
                mContext, mObserver,
                KEY_SIM_TEMP, KEY_SIM_WIND, KEY_SIM_MODE, KEY_SIM_ON,
                KEY_SIM_INSIDE, KEY_SIM_AUTO, KEY_SIM_RIGHT_TEMP, KEY_SIM_ELECTRIC,
                KEY_SIM_IONIZER, KEY_SIM_CIRCLE);
        mWorker.post(mPull);
    }

    void stop() {
        if (!mRunning) {
            return;
        }
        mRunning = false;
        mListener = null;
        com.android.systemui.core.perf.MainThreadAndObservers
                .unregisterObserverSafe(mContext, mObserver);
        final Handler worker = mWorker;
        final HandlerThread thread = mThread;
        mWorker = null;
        mThread = null;
        if (worker != null) {
            worker.removeCallbacksAndMessages(null);
            worker.post(new Runnable() {
                @Override
                public void run() {
                    if (mAc != null && mAcDeath != null) {
                        try {
                            mAc.unlinkToDeath(mAcDeath, 0);
                        } catch (Throwable ignored) {
                        }
                    }
                    mAcDeath = null;
                    mAc = null;
                    mRegisteredOn = null;
                    if (thread != null) {
                        thread.quit();
                    }
                }
            });
        } else if (thread != null) {
            thread.quit();
        }
    }

    /** {@code −} / {@code +}: applies the factory step rule to the current value and requests it. */
    void adjustTemp(final boolean up) {
        final Handler worker = mWorker;
        if (worker == null) {
            return;
        }
        worker.post(new Runnable() {
            @Override
            public void run() {
                if (!mRunning) {
                    return;
                }
                Snapshot s = currentLocked();
                if (!s.valid) {
                    return;
                }
                float next = up ? stepUp(s.leftTemp) : stepDown(s.leftTemp);
                if (Float.isNaN(next)) {
                    return; // factory no-op (HI on +, LO on −)
                }
                if (mAc != null && requestTempLocked(TYPE_FRONT_LEFT, next)) {
                    // The service answers with onACTempChanged; pull again in case it does not.
                    Handler w = mWorker;
                    if (w != null) {
                        w.removeCallbacks(mPull);
                        w.postDelayed(mPull, 400);
                    }
                } else {
                    // No binder: write the simulated value; the observer reads it back.
                    Settings.System.putString(mContext.getContentResolver(), KEY_SIM_TEMP,
                            String.format(Locale.US, "%.1f", next));
                }
            }
        });
    }

    // ------------------------------------------------------------------ factory rules

    /** Factory {@code setTempLText}: LOW / HIGH / number; anything outside the range → "--". */
    static String tempText(Snapshot s) {
        if (s == null || !s.valid) {
            return "--";
        }
        float t = s.leftTemp;
        if (t == LO_TEMP || t == MIN_TEMP - 0.5f) {
            return "LOW";
        }
        if (t == HI_TEMP || t == MAX_TEMP + 0.5f) {
            return "HIGH";
        }
        if (Float.isNaN(t) || t < MIN_TEMP || t > MAX_TEMP) {
            return "--";
        }
        return String.format(Locale.US, "%.1f°", t);
    }

    /** Factory {@code setPlusClick} + WeCarControl clamp; NaN = no-op. */
    static float stepUp(float t) {
        if (t == LO_TEMP) {
            return MIN_TEMP;
        }
        if (t == HI_TEMP || !inRange(t) || t >= CLAMP_HIGH) {
            return Float.NaN;
        }
        return Math.min(CLAMP_HIGH, t + STEP);
    }

    /** Factory {@code setReduceClick} + WeCarControl clamp; NaN = no-op. */
    static float stepDown(float t) {
        if (t == HI_TEMP) {
            return MAX_TEMP;
        }
        if (t == LO_TEMP || !inRange(t) || t <= CLAMP_LOW) {
            return Float.NaN;
        }
        return Math.max(CLAMP_LOW, t - STEP);
    }

    static boolean canIncrease(Snapshot s) {
        return s != null && s.valid && !Float.isNaN(stepUp(s.leftTemp));
    }

    static boolean canDecrease(Snapshot s) {
        return s != null && s.valid && !Float.isNaN(stepDown(s.leftTemp));
    }

    private static boolean inRange(float t) {
        return !Float.isNaN(t) && t >= CLAMP_LOW && t <= CLAMP_HIGH;
    }

    /** {@code AirConditionPanel.setWindOrCircle}: {@code <0 || >8} → 0. */
    static int windLevel(Snapshot s) {
        if (s == null || !s.valid) {
            return 0;
        }
        return s.windLevel < 0 || s.windLevel > WIND_MAX ? 0 : s.windLevel;
    }

    /** {@code AirConditionInfo.WindMode} → 中文; ERROR / unknown → null (not shown). */
    static String windModeLabel(Snapshot s) {
        if (s == null || !s.valid || s.windMode == null) {
            return null;
        }
        if ("FACE".equals(s.windMode)) {
            return "吹面";
        }
        if ("FACE_FEET".equals(s.windMode)) {
            return "吹面+脚";
        }
        if ("FEET".equals(s.windMode)) {
            return "吹脚";
        }
        if ("FEET_DEFROSTER".equals(s.windMode)) {
            return "吹脚+除霜";
        }
        if ("DEFROSTER".equals(s.windMode)) {
            return "除霜";
        }
        return null;
    }

    /**
     * Factory {@code AirConditionPanel.setWindOrCircle()} icon mapping: FACE / FEET / FACE_FEET /
     * FEET_DEFROSTER → {@code R.drawable.wind_mode_*}. DEFROSTER has no factory case (no icon),
     * so it — like ERROR / unknown / invalid snapshots — returns 0 (hidden).
     */
    static int windModeIcon(Snapshot s) {
        if (s == null || !s.valid || s.windMode == null) {
            return 0;
        }
        if ("FACE".equals(s.windMode)) {
            return R.drawable.cardeck_wind_mode_face;
        }
        if ("FEET".equals(s.windMode)) {
            return R.drawable.cardeck_wind_mode_feet;
        }
        if ("FACE_FEET".equals(s.windMode)) {
            return R.drawable.cardeck_wind_mode_face_feet;
        }
        if ("FEET_DEFROSTER".equals(s.windMode)) {
            return R.drawable.cardeck_wind_mode_feet_defroster;
        }
        return 0;
    }

    /** {@code AirCondition.isAuto()}: {@code autoMode != AutoMode.OFF}. */
    static boolean isAuto(Snapshot s) {
        return s != null && s.valid && s.autoMode != null && !"OFF".equals(s.autoMode);
    }

    /**
     * {@code AirConditionInfo.CircleStatus} → 中文, using the factory pairing from
     * {@code AirConditionPanel.setWindOrCircle()}: AUTOIN / INSIDE draw {@code air_circle_inside},
     * AUTOOUT / OUTSIDE draw {@code air_circle_outside}. INVALID / unknown → null (not shown).
     */
    static String circleLabel(Snapshot s) {
        if (s == null || !s.valid || s.circleStatus == null) {
            return null;
        }
        if ("INSIDE".equals(s.circleStatus) || "AUTOIN".equals(s.circleStatus)) {
            return "内循环";
        }
        if ("OUTSIDE".equals(s.circleStatus) || "AUTOOUT".equals(s.circleStatus)) {
            return "外循环";
        }
        return null;
    }

    /**
     * Factory {@code AirConditionPanel.setWindOrCircle()} drawables for the same CircleStatus
     * pairing; 0 = unknown, so the card hides the slot instead of showing a guessed icon.
     */
    static int circleIcon(Snapshot s) {
        String label = circleLabel(s);
        if ("内循环".equals(label)) {
            return R.drawable.cardeck_circle_inside;
        }
        if ("外循环".equals(label)) {
            return R.drawable.cardeck_circle_outside;
        }
        return 0;
    }

    /**
     * CarDeck rule (the factory SystemUI never shows the cabin temperature): shown only when reported,
     * i.e. not the parcel default {@code 0.0f}, not {@code -1}, and within −40..80 °C.
     */
    static boolean hasInside(Snapshot s) {
        return s != null && s.valid && !Float.isNaN(s.insideTemp) && s.insideTemp != 0f
                && s.insideTemp != -1f && s.insideTemp >= -40f && s.insideTemp <= 80f;
    }

    // ------------------------------------------------------------------ worker thread

    private Snapshot currentLocked() {
        if (mAc != null && mAc.isBinderAlive()) {
            synchronized (mReal) {
                return mReal.copy();
            }
        }
        return readSim();
    }

    private void refreshLocked() {
        Handler worker = mWorker;
        if (!mRunning || worker == null) {
            return;
        }
        boolean ok = connectLocked();
        if (!ok) {
            worker.removeCallbacks(mRetry);
            worker.postDelayed(mRetry, RETRY_MS);
        }
        publish(currentLocked());
    }

    private Snapshot readSim() {
        ContentResolver cr = mContext.getContentResolver();
        Snapshot s = new Snapshot();
        String rawTemp = Settings.System.getString(cr, KEY_SIM_TEMP);
        String rawWind = Settings.System.getString(cr, KEY_SIM_WIND);
        String rawMode = Settings.System.getString(cr, KEY_SIM_MODE);
        String rawOn = Settings.System.getString(cr, KEY_SIM_ON);
        String rawAuto = Settings.System.getString(cr, KEY_SIM_AUTO);
        String rawRight = Settings.System.getString(cr, KEY_SIM_RIGHT_TEMP);
        String rawElectric = Settings.System.getString(cr, KEY_SIM_ELECTRIC);
        String rawCircle = Settings.System.getString(cr, KEY_SIM_CIRCLE);
        s.valid = rawTemp != null || rawWind != null || rawMode != null || rawOn != null
                || rawAuto != null || rawRight != null || rawElectric != null
                || rawCircle != null;
        s.real = false;
        s.leftTemp = parseFloat(rawTemp, Float.NaN);
        s.windLevel = (int) parseFloat(rawWind, -1);
        s.windMode = windModeName(rawMode, null);
        s.on = parseFloat(rawOn, 0) != 0f;
        s.insideTemp = parseFloat(Settings.System.getString(cr, KEY_SIM_INSIDE), Float.NaN);
        int auto = (int) parseFloat(rawAuto, -1);
        s.autoMode = auto < 0 ? null : auto == 0 ? "OFF" : auto == 1 ? "SMALL" : auto == 2 ? "BIG" : "INVALID";
        s.rightTemp = parseFloat(rawRight, Float.NaN);
        s.electricTemperature = (int) parseFloat(rawElectric, -1);
        s.ionizerOn = parseFloat(Settings.System.getString(cr, KEY_SIM_IONIZER), 0) != 0f;
        s.circleStatus = circleStatusName(rawCircle);
        return s;
    }

    /** CircleStatus by index (0..3) or by constant name; anything else → null. */
    private static String circleStatusName(String raw) {
        if (raw == null || raw.trim().length() == 0) {
            return null;
        }
        String v = raw.trim().toUpperCase(Locale.US);
        String[] names = {"INSIDE", "OUTSIDE", "AUTOIN", "AUTOOUT"};
        for (String n : names) {
            if (n.equals(v)) {
                return n;
            }
        }
        int index = (int) parseFloat(v, -1);
        return index >= 0 && index < names.length ? names[index] : null;
    }

    /** WindMode by index ({@code WindMode.getByIndex}, unknown → ERROR) or by name. */
    private static String windModeName(String raw, String def) {
        if (raw == null || raw.trim().length() == 0) {
            return def;
        }
        String v = raw.trim().toUpperCase(Locale.US);
        String[] names = {"FACE", "FACE_FEET", "FEET", "FEET_DEFROSTER", "DEFROSTER"};
        for (String n : names) {
            if (n.equals(v)) {
                return n;
            }
        }
        try {
            int idx = Integer.parseInt(v);
            return idx >= 0 && idx < names.length ? names[idx] : "ERROR";
        } catch (NumberFormatException e) {
            return "ERROR";
        }
    }

    private static float parseFloat(String raw, float def) {
        if (raw == null) {
            return def;
        }
        try {
            return Float.parseFloat(raw.trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private boolean connectLocked() {
        if (mAc != null && mAc.isBinderAlive()) {
            return true;
        }
        IBinder ac = resolve();
        if (ac == null || !ac.isBinderAlive()) {
            mAc = null;
            if (!mLoggedMissing) {
                mLoggedMissing = true;
                Log.i(TAG, SERVICE_AC + " not available, using simulation channel");
                Diag.data(mContext, "AC.svc", SERVICE_AC + " MISSING → simulation channel");
            }
            return false;
        }
        mLoggedMissing = false;
        try {
            IBinder.DeathRecipient death = new IBinder.DeathRecipient() {
                @Override
                public void binderDied() {
                    Handler worker = mWorker;
                    if (worker != null) {
                        worker.post(new Runnable() {
                            @Override
                            public void run() {
                                Log.w(TAG, SERVICE_AC + " died");
                                mAc = null;
                                mAcDeath = null;
                                mRegisteredOn = null;
                                synchronized (mReal) {
                                    mReal.valid = false;
                                }
                                refreshLocked();
                            }
                        });
                    }
                }
            };
            ac.linkToDeath(death, 0);
            mAcDeath = death;
        } catch (Throwable t) {
            Log.w(TAG, "linkToDeath failed: " + t);
            return false;
        }
        mAc = ac;
        if (mRegisteredOn != ac) {
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(AC_DESCRIPTOR);
                data.writeStrongBinder(callbackBinder());
                ac.transact(TX_REGISTER_CALLBACK, data, reply, 0);
                reply.readException();
                mRegisteredOn = ac;
                Log.i(TAG, SERVICE_AC + " callback registered");
            } catch (Throwable t) {
                Log.w(TAG, "registerCallback tx19 failed: " + t);
            } finally {
                reply.recycle();
                data.recycle();
            }
        }
        pullInfoLocked();
        return true;
    }

    private static IBinder resolve() {
        return com.android.systemui.core.ipc.HiddenApiBridge.getService(SERVICE_AC);
    }

    private void pullInfoLocked() {
        IBinder ac = mAc;
        if (ac == null) {
            return;
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(AC_DESCRIPTOR);
            ac.transact(TX_GET_INFO, data, reply, 0);
            reply.readException();
            if (reply.readInt() != 0) {
                parseInfo(reply);
            } else {
                synchronized (mReal) {
                    mReal.valid = false; // getAirConditionInfo() == null → factory shows defaults
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "getAirConditionInfo tx27 failed: " + t);
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private boolean requestTempLocked(int type, float temp) {
        return transactSimple(TX_REQUEST_TEMP, type, temp);
    }

    /** {@code requestACFanLevel(isFront, level)} tx4 — exposed for completeness. */
    void requestFanLevel(final int level) {
        postRequest(new Runnable() {
            @Override
            public void run() {
                if (mAc == null || !transactBoolInt(TX_REQUEST_FAN_LEVEL, true, level)) {
                    Settings.System.putString(mContext.getContentResolver(), KEY_SIM_WIND,
                            String.valueOf(level));
                }
            }
        });
    }

    /** {@code requestACMode(isFront, mode)} tx5 — exposed for completeness. */
    void requestMode(final int mode) {
        postRequest(new Runnable() {
            @Override
            public void run() {
                if (mAc == null || !transactBoolInt(TX_REQUEST_MODE, true, mode)) {
                    Settings.System.putString(mContext.getContentResolver(), KEY_SIM_MODE,
                            String.valueOf(mode));
                }
            }
        });
    }

    private void postRequest(Runnable r) {
        Handler worker = mWorker;
        if (worker != null) {
            worker.post(r);
        }
    }

    private boolean transactSimple(int code, int type, float value) {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(AC_DESCRIPTOR);
            data.writeInt(type);
            data.writeFloat(value);
            mAc.transact(code, data, reply, 0);
            reply.readException();
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "tx" + code + " failed: " + t);
            return false;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private boolean transactBoolInt(int code, boolean b, int value) {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(AC_DESCRIPTOR);
            data.writeInt(b ? 1 : 0);
            data.writeInt(value);
            mAc.transact(code, data, reply, 0);
            reply.readException();
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "tx" + code + " failed: " + t);
            return false;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private IBinder callbackBinder() {
        if (mCallback == null) {
            mCallback = new Binder() {
                @Override
                protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
                    if (code == INTERFACE_TRANSACTION || code > 0x00ffffff) {
                        try {
                            return super.onTransact(code, data, reply, flags);
                        } catch (Throwable t) {
                            return false;
                        }
                    }
                    try {
                        if (code >= 1 && code <= CB_LAST) {
                            data.enforceInterface(CB_DESCRIPTOR);
                            if (code == CB_FLOAT_WINDOW) {
                                // Factory listeners leave onACFloatWindowChanged empty; recorded only.
                                boolean display = data.readInt() != 0;
                                synchronized (mReal) {
                                    mReal.displayFloatWindow = display ? 1 : 0;
                                }
                            }
                            Handler worker = mWorker;
                            if (worker != null) {
                                worker.removeCallbacks(mPull);
                                worker.postDelayed(mPull, 80);
                            }
                        }
                    } catch (Throwable t) {
                        Log.w(TAG, "ac callback tx" + code + " failed: " + t);
                    }
                    if (reply != null) {
                        reply.writeNoException();
                    }
                    return true;
                }
            };
        }
        return mCallback;
    }

    /** Decodes {@code AirConditionInfo.CREATOR.createFromParcel} up to displayFloatWindow. */
    private void parseInfo(Parcel in) {
        String frontMain = readEnumName(in);
        readEnumName(in); // refrigeration
        String circleStatus = readEnumName(in);
        readEnumName(in); // subregion
        in.readByte();    // isCompressorActive
        readEnumName(in); // frontSwitch
        readEnumName(in); // tempRegionMode
        String windMode = readEnumName(in);
        float outside = in.readFloat();
        float inside = in.readFloat();
        readEnumName(in); // frontDefrost
        readEnumName(in); // rearDefrost
        String autoMode = readEnumName(in);
        float left = in.readFloat();
        float right = in.readFloat(); // rightTemperature
        int windLevel = in.readInt();
        String ionizer = null;
        for (int i = 0; i < 5; i++) {
            // acMaxAc, acRcpState, acRearKeyLock, acIonizerState, acAqsState
            String v = readEnumName(in);
            if (i == 3) {
                ionizer = v;
            }
        }
        int floatWindow = -1;
        int electric = 0;
        try {
            in.readInt();     // pm25Inside
            in.readInt();     // pm25Outside
            readEnumName(in); // rearWindMode
            in.readInt();     // rearWindLevel
            in.readFloat();   // rearTemperature
            readEnumName(in); // autoModeSwitch
            readEnumName(in); // rearAutoModeSwitch
            for (int i = 0; i < 4; i++) {
                readEnumName(in); // seat heat / ventilate
            }
            for (int i = 0; i < 3; i++) {
                readEnumName(in); // rearPanelStatus, dualStatus, syncStatus
            }
            electric = in.readInt(); // electricTemperature
            in.readInt(); // rearElectricTemperature
            floatWindow = in.readInt();
        } catch (Throwable t) {
            // Older service builds stop earlier; the card does not depend on the tail.
        }
        synchronized (mReal) {
            mReal.valid = true;
            mReal.on = "ON".equals(frontMain);
            mReal.windMode = windMode;
            mReal.circleStatus = circleStatus;
            mReal.outsideTemp = outside;
            mReal.insideTemp = inside;
            mReal.autoMode = autoMode;
            mReal.leftTemp = left;
            mReal.rightTemp = right;
            mReal.ionizerOn = "ON".equals(ionizer);
            mReal.electricTemperature = electric;
            mReal.windLevel = windLevel;
            if (floatWindow >= 0) {
                mReal.displayFloatWindow = floatWindow;
            }
        }
    }

    /** Same enum-name reader as {@link TireSignalSource} ({@code Parcel.writeSerializable(Enum)}). */
    private static String readEnumName(Parcel in) {
        String cls = in.readString();
        if (cls == null) {
            return null;
        }
        byte[] ser = in.createByteArray();
        if (ser == null) {
            return null;
        }
        for (int i = ser.length - 3; i >= 0; i--) {
            if (ser[i] == 0x74) {
                int len = ((ser[i + 1] & 0xFF) << 8) | (ser[i + 2] & 0xFF);
                if (i + 3 + len == ser.length) {
                    try {
                        return new String(ser, i + 3, len, "UTF-8");
                    } catch (Exception e) {
                        return null;
                    }
                }
            }
        }
        return null;
    }

    private void publish(final Snapshot snapshot) {
        Diag.data(mContext, "AC", "real=" + snapshot.real + " valid=" + snapshot.valid
                + " on=" + snapshot.on + " left=" + snapshot.leftTemp + " right="
                + snapshot.rightTemp + " inside=" + snapshot.insideTemp + " outside="
                + snapshot.outsideTemp + " wind=" + snapshot.windLevel + " windMode="
                + snapshot.windMode + " auto=" + snapshot.autoMode
                + " circle=" + snapshot.circleStatus
                + " floatWin=" + snapshot.displayFloatWindow
                + " electric=" + snapshot.electricTemperature);
        mMain.post(new Runnable() {
            @Override
            public void run() {
                Listener listener = mListener;
                if (mRunning && listener != null) {
                    listener.onAcSnapshot(snapshot);
                }
            }
        });
    }
}
