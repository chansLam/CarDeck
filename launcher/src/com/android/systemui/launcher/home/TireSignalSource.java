package com.android.systemui.launcher.home;

import com.android.systemui.Diag;
import com.incall.proxy.can.CarComputerInfo;
import com.incall.proxy.can.MaintainInfo;
import com.incall.proxy.can.TpmsInfo;
import com.incall.proxy.can.TpmsInfo.TyreWarningState;

import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.database.ContentObserver;
import android.os.Binder;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * TPMS + trip-computer feed for the 车辆信息 / 胎压 card.
 *
 * <h3>1. {@code coagent.can} (primary CAN proxy, verified against {@code S311WT_SystemUI})</h3>
 * <ul>
 *   <li>{@code ICanInterface} ({@value #CAN_DESCRIPTOR}):
 *       tx4 {@code getTpmsInfo()}, tx6 {@code getEcoInfo()} (cached car-computer bytes),
 *       tx9 {@code getMaintainInfo()},
 *       tx10 {@code registerCallBack(ICanCallBackInterface)},
 *       tx11 {@code unregisterCallBack},
 *       tx28 {@code getTotalOdometer()},
 *       tx29 {@code requestCanInfo(15)} to ask the proxy to push {@code CarComputerInfo}.</li>
 *   <li>{@code ICanCallBackInterface} ({@value #CAN_CALLBACK_DESCRIPTOR}):
 *       cb tx4 {@code onTpmsInfoNotify(TpmsInfo)},
 *       cb tx6 {@code onEcoInfoNotify(byte[])},
 *       cb tx9 {@code onMaintainInfoNotify(MaintainInfo)},
 *       cb tx15 {@code onCarComputerInfoNotify(CarComputerInfo)},
 *       cb tx23 {@code onTotalOdometerInfoNotify(float)}.</li>
 * </ul>
 *
 * <h3>2. {@code coagent.source} (MCU DTE trigger + protocol notify)</h3>
 * Verified against {@code WT_WeCarControl/ControlTransaction} and {@code AutoMap/VehicleManager}:
 * sending {@code sendProtocol(-78, 11, {-29, 1})} ({@code 0xB2, 0x0B, {0xE3, 0x01}}) triggers the
 * MCU to emit the remaining-range frame (both via {@code onMaintainInfoNotify} and via
 * {@code ISourceCallBackInterface.onProtocolNotify} cb tx3 where {@code bArr[3]==21 && bArr[7]==8}).
 *
 * <h3>3. {@code incall.canstatus.service} (supplemental warning/JSON channel)</h3>
 * Pushes either a {@code JSONObject} or a {@code JSONArray} of {@code CanGroup} objects on
 * {@code CarStatusListener} cb tx1. On S311 firmware this stream typically carries tire warning
 * flags ({@code *PressureWarning}, {@code 999} = unknown). Trip numbers live on
 * {@code CanData} rows ({@code name} / {@code value} / {@code factor}), not as top-level keys.
 * Warning flags are merged onto wheels without clobbering CAN pressures.
 *
 * <h3>4. Simulation / fallback channel ({@code Settings.System})</h3>
 * {@value #KEY_SOURCE} ({@code auto}/{@code can}/{@code sim}), {@value #KEY_SIM_PRESSURE},
 * {@value #KEY_SIM_STATE}, {@value #KEY_SIM_RANGE}.
 */
final class TireSignalSource {

    private static final String TAG = "CarDeck.Tpms";

    static final String KEY_SOURCE = "cardeck_tpms_source";
    static final String KEY_SIM_PRESSURE = "cardeck_tpms_sim_pressure";
    static final String KEY_SIM_STATE = "cardeck_tpms_sim_state";
    static final String KEY_SIM_RANGE = "cardeck_tpms_sim_range";
    static final String KEY_SIM_ODOMETER = "cardeck_tpms_sim_odometer";

    private static final String SERVICE_INCALL = "incall.canstatus.service";
    private static final String INCALL_DESCRIPTOR =
            "com.incall.apps.service.can.ICarStatusService";
    private static final String INCALL_LISTENER_DESCRIPTOR =
            "com.incall.apps.service.can.CarStatusListener";
    private static final int TX_INCALL_REGISTER = 1;
    private static final int TX_INCALL_UNREGISTER = 2;
    private static final int CB_INCALL_JSON = 1;
    private static final String[] PRESSURE_KEYS = {
            "lfPressure", "rfPressure", "lrPressure", "rrPressure"};
    private static final String[] PRESSURE_WARN_KEYS = {
            "lfPressureWarning", "rfPressureWarning", "lrPressureWarning", "rrPressureWarning"};

    private static final String SERVICE_CAN = "coagent.can";
    private static final String CAN_DESCRIPTOR = "com.coagent.proxy.binder.service.ICanInterface";
    private static final String CAN_CALLBACK_DESCRIPTOR =
            "com.coagent.proxy.binder.callback.ICanCallBackInterface";
    private static final int TX_GET_TPMS_INFO = 4;
    private static final int TX_GET_ECO_INFO = 6;
    private static final int TX_GET_MAINTAIN_INFO = 9;
    private static final int TX_REGISTER_CALLBACK = 10;
    private static final int TX_UNREGISTER_CALLBACK = 11;
    private static final int TX_GET_TOTAL_ODOMETER = 28;
    private static final int TX_REQUEST_CAN_INFO = 29;
    private static final int CB_TPMS_INFO = 4;
    private static final int CB_ECO_INFO = 6;
    private static final int CB_MAINTAIN_INFO = 9;
    /** {@code onCarSettingsChangeNotify(option, value)} — light height, smart ventilate, … */
    private static final int CB_CAR_SETTINGS = 14;
    private static final int CB_CAR_COMPUTER_INFO = 15;
    private static final int CB_TOTAL_ODOMETER = 23;
    /** Same relay SystemUI listens on; the launcher owns the one working callback slot. */
    static final String ACTION_CAN_CAR_SETTINGS =
            "com.android.systemui.cardeck.action.CAN_CAR_SETTINGS";
    static final String EXTRA_CAN_OPTION = "option";
    static final String EXTRA_CAN_VALUE = "value";
    private static final String SYSTEMUI_PACKAGE = "com.android.systemui";

    private static final String SERVICE_SOURCE = "coagent.source";
    private static final String SOURCE_DESCRIPTOR =
            "com.coagent.proxy.binder.service.ISourceInterface";
    private static final String SOURCE_CALLBACK_DESCRIPTOR =
            "com.coagent.proxy.binder.callback.ISourceCallBackInterface";
    private static final int TX_SOURCE_REGISTER = 13;
    private static final int TX_SOURCE_UNREGISTER = 14;
    private static final int TX_SOURCE_SEND_PROTOCOL = 15;
    private static final int CB_SOURCE_PROTOCOL = 3;

    private static final long MCU_DTE_REQUEST_INTERVAL_MS = 30000L;
    private static final long REJECT_LOG_INTERVAL_MS = 60_000L;

    /** One snapshot of everything the card renders. Pressures in bar, NaN = unknown. */
    static final class Snapshot {
        final float[] pressure = new float[CarOutlineView.WHEEL_COUNT];
        final int[] state = new int[CarOutlineView.WHEEL_COUNT];
        int rangeKm = -1;
        int odometerKm = -1;
        boolean real;

        Snapshot() {
            for (int i = 0; i < CarOutlineView.WHEEL_COUNT; i++) {
                pressure[i] = Float.NaN;
                state[i] = CarOutlineView.STATE_NO_SIGNAL;
            }
        }

        Snapshot copy() {
            Snapshot s = new Snapshot();
            System.arraycopy(pressure, 0, s.pressure, 0, pressure.length);
            System.arraycopy(state, 0, s.state, 0, state.length);
            s.rangeKm = rangeKm;
            s.odometerKm = odometerKm;
            s.real = real;
            return s;
        }
    }

    interface Listener {
        void onTireSnapshot(Snapshot snapshot);
    }

    private final Context mContext;
    private volatile Listener mListener;
    private final Handler mMain = new Handler(Looper.getMainLooper());
    private volatile Handler mWorker;
    private HandlerThread mThread;
    private ContentObserver mObserver;

    // Synchronized via mReal / mIncallReal locks (mutated from Binder callback threads & worker).
    private final Snapshot mReal = new Snapshot();
    private final Snapshot mIncallReal = new Snapshot();
    private final Snapshot mLastPressure = new Snapshot();
    private long mLastCanRejectAt = -1;
    private long mLastIncallRejectAt = -1;
    /** Standalone warning flags from incall.canstatus (-1 = unknown, 0 = normal, 1 = warn, 2 = alarm). */
    private final int[] mIncallWarn = {-1, -1, -1, -1};
    private IBinder mCan;
    private IBinder.DeathRecipient mCanDeath;
    private IBinder mCallback;
    private boolean mRegistered;
    private IBinder mSourceBinder;
    private IBinder.DeathRecipient mSourceDeath;
    private IBinder mSourceCallback;
    private boolean mSourceRegistered;
    private long mLastMcuDteRequestAt;
    private IBinder mIncallBinder;
    private IBinder.DeathRecipient mIncallDeath;
    private Binder mIncallListener;
    private boolean mIncallRegistered;
    private volatile boolean mIncallHasData;
    private volatile String mIncallReason = "not registered";
    private volatile String mCanReason = "not registered";
    private volatile String mSourceReason = "not registered";
    private String mSource = "sim";
    private String mLastTpmsDiag;
    private String mLastPublishedUiKey = "";
    private volatile String mLastIncallDiag;
    private volatile boolean mRunning;
    private volatile boolean mPaused;

    /** Re-pulls the CAN snapshot while the card is alive: callbacks only fire on change. */
    private final Runnable mPoller = new Runnable() {
        @Override
        public void run() {
            Handler worker = mWorker;
            if (!mRunning || mPaused || worker == null) {
                return;
            }
            if (!"sim".equals(mode())) {
                if (mRegistered && mCan != null && mCan.isBinderAlive()) {
                    pullTpmsLocked();
                    pullMaintainLocked();
                }
                maybeRequestMcuDteLocked(false);
                refreshLocked();
            }
            if (mRunning && !mPaused) {
                worker.postDelayed(this, 5000L);
            }
        }
    };

    TireSignalSource(Context context, Listener listener) {
        mContext = context.getApplicationContext() != null
                ? context.getApplicationContext() : context;
        mListener = listener;
        mReal.real = false;
    }

    void start() {
        if (mRunning) {
            return;
        }
        mRunning = true;
        mThread = new HandlerThread("cardeck-tpms", android.os.Process.THREAD_PRIORITY_BACKGROUND);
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
                KEY_SOURCE, KEY_SIM_PRESSURE, KEY_SIM_STATE, KEY_SIM_RANGE,
                KEY_SIM_ODOMETER);
        final Handler worker = mWorker;
        worker.post(new Runnable() {
            @Override
            public void run() {
                refreshLocked();
                if (mRunning && !mPaused) {
                    worker.postDelayed(mPoller, 5000L);
                }
            }
        });
    }

    void setPaused(boolean paused) {
        if (mPaused == paused) {
            return;
        }
        mPaused = paused;
        Handler worker = mWorker;
        if (worker == null || !mRunning) {
            return;
        }
        worker.removeCallbacks(mPoller);
        if (!paused) {
            worker.post(mPoller);
        }
    }

    void stop() {
        if (!mRunning) {
            return;
        }
        mRunning = false;
        mListener = null;
        com.android.systemui.core.perf.MainThreadAndObservers
                .unregisterObserverSafe(mContext, mObserver);
        final HandlerThread thread = mThread;
        final Handler worker = mWorker;
        mWorker = null;
        mThread = null;
        if (worker != null) {
            worker.removeCallbacksAndMessages(null);
            worker.post(new Runnable() {
                @Override
                public void run() {
                    unregisterIncallLocked();
                    unregisterSourceLocked();
                    unregisterLocked();
                    if (thread != null) {
                        thread.quit();
                    }
                }
            });
        } else if (thread != null) {
            thread.quit();
        }
    }

    // ------------------------------------------------------------------ worker thread

    private String mode() {
        String mode = Settings.System.getString(mContext.getContentResolver(), KEY_SOURCE);
        return mode == null ? "auto" : mode.trim().toLowerCase();
    }

    private void refreshLocked() {
        if (!mRunning) {
            return;
        }
        String mode = mode();
        boolean useReal = false;
        if ("sim".equals(mode)) {
            unregisterIncallLocked();
            unregisterSourceLocked();
            unregisterLocked();
            mIncallReason = "source=sim";
            mCanReason = "source=sim";
            mSourceReason = "source=sim";
        } else {
            boolean incall = registerIncallLocked();
            boolean can = registerLocked();
            boolean src = registerSourceLocked();
            useReal = incall || can || src || "can".equals(mode);
        }
        Snapshot snapshot;
        if (useReal) {
            snapshot = new Snapshot();
            boolean anyCoagent;
            boolean anyIncall;
            synchronized (mReal) {
                for (int i = 0; i < CarOutlineView.WHEEL_COUNT; i++) {
                    snapshot.state[i] = mReal.state[i];
                }
                snapshot.rangeKm = mReal.rangeKm;
                snapshot.odometerKm = mReal.odometerKm;
                anyCoagent = mReal.real;
            }
            synchronized (mIncallReal) {
                for (int i = 0; i < CarOutlineView.WHEEL_COUNT; i++) {
                    if (!Float.isNaN(mIncallReal.pressure[i])
                            && snapshot.state[i] == CarOutlineView.STATE_NO_SIGNAL) {
                        snapshot.state[i] = mIncallReal.state[i];
                    }
                    if (mIncallWarn[i] > 0) {
                        // Escalate warning from incall.canstatus when CAN hasn't already flagged
                        // a more severe alarm on this wheel.
                        if (mIncallWarn[i] >= 2) {
                            snapshot.state[i] = CarOutlineView.STATE_ALARM;
                        } else if (snapshot.state[i] != CarOutlineView.STATE_ALARM) {
                            snapshot.state[i] = CarOutlineView.STATE_WARNING;
                        }
                    }
                }
                if (mIncallReal.rangeKm > 0 && snapshot.rangeKm <= 0) {
                    snapshot.rangeKm = mIncallReal.rangeKm;
                }
                anyIncall = mIncallHasData;
            }
            snapshot.real = anyCoagent || anyIncall;
            mSource = anyCoagent && anyIncall ? "merge"
                    : anyCoagent ? "coagent"
                    : anyIncall ? "incall"
                    : mRegistered ? "wait:can"
                    : mIncallRegistered ? "wait:incall"
                    : mSourceRegistered ? "wait:mcu"
                    : "wait:none";
        } else {
            mSource = "sim";
            snapshot = readSim();
        }
        if (useReal) {
            synchronized (mLastPressure) {
                System.arraycopy(mLastPressure.pressure, 0, snapshot.pressure, 0,
                        snapshot.pressure.length);
            }
        }
        publish(snapshot);
    }

    // ------------------------------------------------------------------ incall.canstatus.service

    private boolean registerIncallLocked() {
        if (mIncallRegistered && mIncallBinder != null && mIncallBinder.isBinderAlive()) {
            return true;
        }
        mIncallRegistered = false;
        mIncallBinder = resolveService(SERVICE_INCALL);
        if (mIncallBinder == null) {
            mIncallReason = SERVICE_INCALL + " missing";
            return false;
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(INCALL_DESCRIPTOR);
            data.writeStrongBinder(incallListener());
            mIncallBinder.transact(TX_INCALL_REGISTER, data, reply, 0);
            reply.readException();
            mIncallRegistered = true;
            try {
                IBinder.DeathRecipient death = new IBinder.DeathRecipient() {
                    @Override
                    public void binderDied() {
                        Handler worker = mWorker;
                        if (worker != null) {
                            worker.post(new Runnable() {
                                @Override
                                public void run() {
                                    mIncallRegistered = false;
                                    mIncallBinder = null;
                                    mIncallDeath = null;
                                    mIncallHasData = false;
                                    synchronized (mIncallReal) {
                                        for (int i = 0; i < CarOutlineView.WHEEL_COUNT; i++) {
                                            mIncallReal.pressure[i] = Float.NaN;
                                            mIncallReal.state[i] = CarOutlineView.STATE_NO_SIGNAL;
                                            mIncallWarn[i] = -1;
                                        }
                                        mIncallReal.rangeKm = -1;
                                        mIncallReal.real = false;
                                    }
                                    mIncallReason = "binder died";
                                    refreshLocked();
                                }
                            });
                        }
                    }
                };
                mIncallBinder.linkToDeath(death, 0);
                mIncallDeath = death;
            } catch (Throwable ignored) {
                // linkToDeath is best effort; next refresh checks isBinderAlive().
            }
            Log.i(TAG, SERVICE_INCALL + " listener registered");
            mIncallReason = mIncallHasData ? "registered, data ok" : "registered, waiting json";
            return true;
        } catch (Throwable t) {
            Log.w(TAG, SERVICE_INCALL + " register tx1 failed: " + t);
            mIncallReason = "register failed: " + t.getClass().getSimpleName();
            return false;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private void unregisterIncallLocked() {
        if (mIncallBinder != null && mIncallDeath != null) {
            try {
                mIncallBinder.unlinkToDeath(mIncallDeath, 0);
            } catch (Throwable ignored) {
            }
        }
        mIncallDeath = null;
        if (mIncallRegistered && mIncallBinder != null) {
            try {
                Parcel data = Parcel.obtain();
                Parcel reply = Parcel.obtain();
                try {
                    data.writeInterfaceToken(INCALL_DESCRIPTOR);
                    data.writeStrongBinder(incallListener());
                    mIncallBinder.transact(TX_INCALL_UNREGISTER, data, reply, 0);
                } finally {
                    reply.recycle();
                    data.recycle();
                }
            } catch (Throwable t) {
                Log.w(TAG, SERVICE_INCALL + " unregister failed: " + t);
            }
        }
        mIncallRegistered = false;
        mIncallBinder = null;
    }

    private IBinder incallListener() {
        if (mIncallListener == null) {
            mIncallListener = new Binder() {
                @Override
                protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
                    if (code == INTERFACE_TRANSACTION || code > 0x00ffffff) {
                        try {
                            return super.onTransact(code, data, reply, flags);
                        } catch (Throwable t) {
                            return false;
                        }
                    }
                    if (code == CB_INCALL_JSON) {
                        String json = null;
                        try {
                            data.enforceInterface(INCALL_LISTENER_DESCRIPTOR);
                            json = data.readString();
                        } catch (Throwable t) {
                            mIncallReason = "json read failed: " + t.getClass().getSimpleName();
                        }
                        parseIncallJson(json);
                        String reason = mIncallReason;
                        if (reason != null && !reason.equals(mLastIncallDiag)) {
                            mLastIncallDiag = reason;
                            Diag.data(mContext, "TPMS.incall", reason);
                        }
                        if (reply != null) {
                            reply.writeNoException();
                        }
                        Handler worker = mWorker;
                        if (worker != null) {
                            worker.post(new Runnable() {
                                @Override
                                public void run() {
                                    refreshLocked();
                                }
                            });
                        }
                        return true;
                    }
                    if (reply != null) {
                        reply.writeNoException();
                    }
                    return true;
                }
            };
            mIncallListener.attachInterface(null, INCALL_LISTENER_DESCRIPTOR);
        }
        return mIncallListener;
    }

    /**
     * Parses one {@code ICarStatusService} payload. On S311 firmware this can be either a plain
     * {@link JSONObject} or a {@link JSONArray} of {@code CanGroup} objects.
     */
    private void parseIncallJson(String json) {
        if (json == null || json.trim().length() == 0) {
            mIncallReason = "empty json";
            return;
        }
        String raw = json.trim();
        try {
            JSONObject merged = buildFrame(raw);
            applyFrame(merged);
        } catch (Throwable t) {
            String head = raw.length() > 140 ? raw.substring(0, 140) + "..." : raw;
            try {
                JSONObject fallback = buildFrameFromKeys(raw);
                applyFrame(fallback);
                mIncallReason = "lenient ok (" + t.getClass().getSimpleName() + ")";
            } catch (Throwable t2) {
                mIncallReason = "parse failed: " + t.getClass().getSimpleName() + " head=" + head;
                Log.w(TAG, SERVICE_INCALL + " parse failed, head=" + head, t);
            }
        }
    }

    /**
     * Decodes a {@code JSONObject}, a {@code JSONArray} (merging all object elements + nested
     * objects), or a wrapped object into one flat {@link JSONObject}.
     */
    static JSONObject buildFrame(String raw) throws Exception {
        if (raw.startsWith("[")) {
            JSONArray arr = new JSONArray(raw);
            JSONObject merged = new JSONObject();
            flattenArray(arr, merged);
            return merged;
        }
        try {
            JSONObject obj = new JSONObject(raw);
            JSONObject merged = new JSONObject();
            flattenObject(obj, merged);
            return merged;
        } catch (org.json.JSONException strict) {
            int start = raw.indexOf('{');
            int end = raw.lastIndexOf('}');
            if (start >= 0 && end > start) {
                String inner = raw.substring(start, end + 1);
                try {
                    JSONObject obj = new JSONObject(inner);
                    JSONObject merged = new JSONObject();
                    flattenObject(obj, merged);
                    return merged;
                } catch (org.json.JSONException nested) {
                    if (inner.indexOf('"') < 0) {
                        JSONObject obj = new JSONObject(inner.replace('\'', '"'));
                        JSONObject merged = new JSONObject();
                        flattenObject(obj, merged);
                        return merged;
                    }
                    throw nested;
                }
            }
            throw strict;
        }
    }

    private static void flattenArray(JSONArray arr, JSONObject out) {
        for (int i = 0; i < arr.length(); i++) {
            Object item = arr.opt(i);
            if (item instanceof JSONObject) {
                flattenObject((JSONObject) item, out);
            } else if (item instanceof JSONArray) {
                flattenArray((JSONArray) item, out);
            }
        }
    }

    private static void flattenObject(JSONObject src, JSONObject out) {
        java.util.Iterator<String> keys = src.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            Object val = src.opt(key);
            if (val instanceof JSONObject) {
                flattenObject((JSONObject) val, out);
            } else if (val instanceof JSONArray) {
                flattenArray((JSONArray) val, out);
            } else if (val != null && val != JSONObject.NULL) {
                try {
                    out.put(key, val);
                } catch (Throwable ignored) {
                    // ignore
                }
            }
        }
    }

    /** Key/value scan that survives truncated or non-standard JSON shapes. */
    private static JSONObject buildFrameFromKeys(String raw) throws Exception {
        JSONObject o = new JSONObject();
        String[] keys = new String[PRESSURE_KEYS.length + PRESSURE_WARN_KEYS.length + 1];
        int n = 0;
        for (String k : PRESSURE_KEYS) {
            keys[n++] = k;
        }
        for (String k : PRESSURE_WARN_KEYS) {
            keys[n++] = k;
        }
        keys[n++] = "endurance";

        for (String key : keys) {
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("\"" + java.util.regex.Pattern.quote(key)
                            + "\"\\s*:\\s*\"?(-?\\d+(?:\\.\\d+)?)")
                    .matcher(raw);
            if (m.find()) {
                double v = Double.parseDouble(m.group(1));
                o.put(key, v);
            }
        }
        return o;
    }

    /** Applies one decoded frame to {@link #mIncallReal}; absent fields stay untouched. */
    private void applyFrame(JSONObject o) {
        boolean pressureChanged = false;
        boolean warnChanged = false;
        float[] pressure = new float[CarOutlineView.WHEEL_COUNT];
        int[] state = new int[CarOutlineView.WHEEL_COUNT];
        int[] warnOut = {-1, -1, -1, -1};
        StringBuilder rejected = new StringBuilder();

        for (int i = 0; i < CarOutlineView.WHEEL_COUNT; i++) {
            pressure[i] = Float.NaN;
            state[i] = CarOutlineView.STATE_NO_SIGNAL;

            int rawWarn = o.has(PRESSURE_WARN_KEYS[i]) && !o.isNull(PRESSURE_WARN_KEYS[i])
                    ? o.optInt(PRESSURE_WARN_KEYS[i], 999) : 999;
            // CarStatusEntity uses 999 as "unknown/unset", 0 as normal, 1/2 as warning/alarm.
            if (rawWarn >= 0 && rawWarn < 100) {
                warnOut[i] = rawWarn;
                warnChanged = true;
            }

            if (!o.has(PRESSURE_KEYS[i]) || o.isNull(PRESSURE_KEYS[i])) {
                continue;
            }
            double value = o.optDouble(PRESSURE_KEYS[i], Double.NaN);
            float bar = toBar((float) value);
            state[i] = warnOut[i] >= 2 ? CarOutlineView.STATE_ALARM
                    : warnOut[i] == 1 ? CarOutlineView.STATE_WARNING
                    : warnOut[i] == 0 ? CarOutlineView.STATE_NORMAL
                    : CarOutlineView.STATE_NO_SIGNAL;
            String reason = pressureRejection(bar, state[i]);
            if (reason != null) {
                appendRejection(rejected, i, value, bar, state[i], reason);
                continue;
            }
            pressure[i] = bar;
            pressureChanged = true;
        }

        boolean hasTrip = false;
        float endurance = Float.NaN;
        if (o.has("endurance")) {
            double v = o.optDouble("endurance", Double.NaN);
            if (!Double.isNaN(v) && v > 0 && v <= MaintainInfo.MAX_PLAUSIBLE_RANGE_KM) {
                endurance = (float) v;
                hasTrip = true;
            }
        }
        synchronized (mIncallReal) {
            if (pressureChanged) {
                for (int i = 0; i < CarOutlineView.WHEEL_COUNT; i++) {
                    if (!Float.isNaN(pressure[i])) {
                        rememberPressure(i, pressure[i]);
                        mIncallReal.pressure[i] = pressure[i];
                        mIncallReal.state[i] = state[i];
                    }
                }
            }
            if (warnChanged) {
                for (int i = 0; i < CarOutlineView.WHEEL_COUNT; i++) {
                    if (warnOut[i] >= 0) {
                        mIncallWarn[i] = warnOut[i];
                    }
                }
            }
            if (!Float.isNaN(endurance)) {
                mIncallReal.rangeKm = Math.round(endurance);
            }
            mIncallReal.real = pressureChanged || hasTrip || warnChanged;
        }
        logRejectedPressure(false, rejected);
        if (pressureChanged || hasTrip || warnChanged) {
            mIncallHasData = true;
            mIncallReason = "json ok p=" + (pressureChanged ? "yes" : "no")
                    + " warn=" + warnOut[0] + "/" + warnOut[1] + "/" + warnOut[2] + "/" + warnOut[3]
                    + " trip=" + hasTrip;
        } else {
            mIncallReason = "json keys=" + o.length() + " (no tpms/range fields)";
        }
    }

    // ------------------------------------------------------------------ simulation channel

    private Snapshot readSim() {
        ContentResolver cr = mContext.getContentResolver();
        Snapshot s = new Snapshot();
        float[] p = parseFloats(Settings.System.getString(cr, KEY_SIM_PRESSURE),
                new float[]{2.4f, 2.4f, 2.3f, 2.3f});
        float[] st = parseFloats(Settings.System.getString(cr, KEY_SIM_STATE),
                new float[]{0, 0, 0, 0});
        for (int i = 0; i < CarOutlineView.WHEEL_COUNT; i++) {
            s.pressure[i] = p[i];
            int state = (int) st[i];
            s.state[i] = state < CarOutlineView.STATE_NORMAL || state > CarOutlineView.STATE_NO_SIGNAL
                    ? CarOutlineView.STATE_NORMAL : state;
            if (s.state[i] == CarOutlineView.STATE_NO_SIGNAL) {
                s.pressure[i] = Float.NaN;
            }
        }
        s.rangeKm = (int) parseFloats(Settings.System.getString(cr, KEY_SIM_RANGE), new float[]{480})[0];
        s.odometerKm = (int) parseFloats(Settings.System.getString(cr, KEY_SIM_ODOMETER), new float[]{73120})[0];
        s.real = false;
        return s;
    }

    private static float[] parseFloats(String raw, float[] defaults) {
        float[] out = defaults.clone();
        if (raw == null) {
            return out;
        }
        String[] parts = raw.split(",");
        for (int i = 0; i < out.length && i < parts.length; i++) {
            try {
                out[i] = Float.parseFloat(parts[i].trim());
            } catch (NumberFormatException ignored) {
                // keep default
            }
        }
        return out;
    }

    // ------------------------------------------------------------------ coagent.can

    private boolean registerLocked() {
        if (mRegistered && mCan != null && mCan.isBinderAlive()) {
            return true;
        }
        mRegistered = false;
        mCan = resolveService(SERVICE_CAN);
        if (mCan == null) {
            mCanReason = SERVICE_CAN + " missing";
            return false;
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(CAN_DESCRIPTOR);
            data.writeStrongBinder(callbackBinder());
            mCan.transact(TX_REGISTER_CALLBACK, data, reply, 0);
            reply.readException();
            mRegistered = true;
            IBinder.DeathRecipient canDeath = new IBinder.DeathRecipient() {
                @Override
                public void binderDied() {
                    Handler worker = mWorker;
                    if (worker != null) {
                        worker.post(new Runnable() {
                            @Override
                            public void run() {
                                mRegistered = false;
                                mCan = null;
                                mCanDeath = null;
                                synchronized (mReal) {
                                    for (int i = 0; i < CarOutlineView.WHEEL_COUNT; i++) {
                                        mReal.state[i] = CarOutlineView.STATE_NO_SIGNAL;
                                        mReal.pressure[i] = Float.NaN;
                                    }
                                    mReal.rangeKm = -1;
                                    mReal.odometerKm = -1;
                                    mReal.real = false;
                                }
                                mCanReason = "binder died";
                                refreshLocked();
                            }
                        });
                    }
                }
            };
            mCan.linkToDeath(canDeath, 0);
            mCanDeath = canDeath;
            Log.i(TAG, "coagent.can callback registered");
            mCanReason = "registered";
        } catch (Throwable t) {
            Log.w(TAG, "coagent.can registerCallBack failed: " + t);
            mCanReason = "register failed: " + t.getClass().getSimpleName();
            return false;
        } finally {
            reply.recycle();
            data.recycle();
        }
        pullTpmsLocked();
        pullMaintainLocked();
        pullTotalOdometerLocked();
        pullEcoLocked();
        requestCarComputerLocked();
        return true;
    }

    private void unregisterLocked() {
        if (mCan != null && mCanDeath != null) {
            try {
                mCan.unlinkToDeath(mCanDeath, 0);
            } catch (Throwable ignored) {
            }
        }
        mCanDeath = null;
        if (!mRegistered || mCan == null) {
            mRegistered = false;
            mCan = null;
            return;
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(CAN_DESCRIPTOR);
            data.writeStrongBinder(callbackBinder());
            mCan.transact(TX_UNREGISTER_CALLBACK, data, reply, 0);
            reply.readException();
        } catch (Throwable t) {
            Log.w(TAG, "coagent.can unregisterCallBack failed: " + t);
        } finally {
            reply.recycle();
            data.recycle();
            mRegistered = false;
            mCan = null;
        }
    }

    private void pullTpmsLocked() {
        IBinder can = mCan;
        if (can == null || !can.isBinderAlive()) {
            return;
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(CAN_DESCRIPTOR);
            can.transact(TX_GET_TPMS_INFO, data, reply, 0);
            reply.readException();
            if (reply.readInt() != 0) {
                parseTpms(reply);
            }
        } catch (Throwable t) {
            Log.w(TAG, "getTpmsInfo tx4 failed: " + t);
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private void pullMaintainLocked() {
        IBinder can = mCan;
        if (can == null || !can.isBinderAlive()) {
            return;
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(CAN_DESCRIPTOR);
            can.transact(TX_GET_MAINTAIN_INFO, data, reply, 0);
            reply.readException();
            if (reply.readInt() != 0) {
                parseMaintainInfo(reply);
            }
        } catch (Throwable t) {
            Log.w(TAG, "getMaintainInfo tx9 failed: " + t);
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private void pullTotalOdometerLocked() {
        IBinder can = mCan;
        if (can == null || !can.isBinderAlive()) {
            return;
        }
        int currentOdo;
        synchronized (mReal) {
            currentOdo = mReal.odometerKm;
        }
        if (currentOdo > 0) {
            return;
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(CAN_DESCRIPTOR);
            can.transact(TX_GET_TOTAL_ODOMETER, data, reply, 0);
            reply.readException();
            applyTotalOdometerFloat(reply.readFloat());
        } catch (Throwable t) {
            Log.w(TAG, "getTotalOdometer tx28 failed: " + t);
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    /**
     * {@code ICanInterface.getEcoInfo} (tx6) returns the cached car-computer byte array. The
     * notify (cb tx15) only fires on change. The range bytes are retained when available.
     */
    private void pullEcoLocked() {
        IBinder can = mCan;
        if (can == null || !can.isBinderAlive()) {
            return;
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(CAN_DESCRIPTOR);
            can.transact(TX_GET_ECO_INFO, data, reply, 0);
            reply.readException();
            byte[] eco = reply.createByteArray();
            String reason;
            synchronized (mReal) {
                reason = applyEcoBytes(mReal, eco);
            }
            mCanReason = reason;
            Diag.data(mContext, "TPMS.can", mCanReason);
        } catch (Throwable t) {
            Log.w(TAG, "getEcoInfo tx6 failed: " + t);
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    /** {@code ICanInterface.requestCanInfo(15)} asks the proxy to push {@code CarComputerInfo}. */
    private void requestCarComputerLocked() {
        IBinder can = mCan;
        if (can == null || !can.isBinderAlive()) {
            return;
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(CAN_DESCRIPTOR);
            data.writeInt(CB_CAR_COMPUTER_INFO);
            can.transact(TX_REQUEST_CAN_INFO, data, reply, 0);
            reply.readException();
        } catch (Throwable t) {
            Log.w(TAG, "requestCanInfo tx29 failed: " + t);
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
                        if (code == CB_ECO_INFO) {
                            data.enforceInterface(CAN_CALLBACK_DESCRIPTOR);
                            byte[] eco = data.createByteArray();
                            synchronized (mReal) {
                                mCanReason = applyEcoBytes(mReal, eco);
                            }
                            Diag.data(mContext, "TPMS.can", mCanReason);
                            Handler worker = mWorker;
                            if (worker != null) {
                                worker.post(new Runnable() {
                                    @Override
                                    public void run() {
                                        refreshLocked();
                                    }
                                });
                            }
                        } else if (code == CB_TPMS_INFO || code == CB_MAINTAIN_INFO
                                || code == CB_CAR_COMPUTER_INFO) {
                            data.enforceInterface(CAN_CALLBACK_DESCRIPTOR);
                            if (data.readInt() != 0) {
                                if (code == CB_TPMS_INFO) {
                                    parseTpms(data);
                                } else if (code == CB_MAINTAIN_INFO) {
                                    parseMaintainInfo(data);
                                } else {
                                    parseCarComputer(data);
                                }
                                Handler worker = mWorker;
                                if (worker != null) {
                                    worker.post(new Runnable() {
                                        @Override
                                        public void run() {
                                            refreshLocked();
                                        }
                                    });
                                }
                            }
                        } else if (code == CB_CAR_SETTINGS) {
                            data.enforceInterface(CAN_CALLBACK_DESCRIPTOR);
                            String option = data.readString();
                            String value = data.readString();
                            relayCarSetting(option, value);
                        } else if (code == CB_TOTAL_ODOMETER) {
                            data.enforceInterface(CAN_CALLBACK_DESCRIPTOR);
                            if (applyTotalOdometerFloat(data.readFloat())) {
                                Handler worker = mWorker;
                                if (worker != null) {
                                    worker.post(new Runnable() {
                                        @Override
                                        public void run() {
                                            refreshLocked();
                                        }
                                    });
                                }
                            }
                        }
                    } catch (Throwable t) {
                        Log.w(TAG, "can callback tx" + code + " parse failed: " + t);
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

    /**
     * Relays {@code onCarSettingsChangeNotify} to SystemUI.
     *
     * <p>{@code coagent.can} behaves like a single-slot callback proxy: the launcher is the client
     * whose binder keeps receiving (TPMS keeps refreshing), while a second registration from
     * SystemUI can silently replace or be replaced. Car settings therefore never reach SystemUI on
     * its own, which is why the headlight-height plate never came up. Every option/value pair is
     * forwarded and SystemUI decides what to display.
     */
    private void relayCarSetting(String option, String value) {
        if (option == null) {
            return;
        }
        Diag.data(mContext, "CAN.setting", option + "=" + value);
        try {
            Intent intent = new Intent(ACTION_CAN_CAR_SETTINGS);
            intent.setPackage(SYSTEMUI_PACKAGE);
            intent.putExtra(EXTRA_CAN_OPTION, option);
            intent.putExtra(EXTRA_CAN_VALUE, value);
            mContext.sendBroadcast(intent);
        } catch (Throwable t) {
            Log.w(TAG, "car setting relay failed: " + t);
        }
    }

    /**
     * Decodes {@link TpmsInfo} from {@code coagent.can}.
     *
     * <p>Wheel status drives the display colours independently of pressure acceptance.
     */
    private void parseTpms(Parcel in) {
        TpmsInfo info = TpmsInfo.CREATOR.createFromParcel(in);
        StringBuilder rejected = new StringBuilder();
        synchronized (mReal) {
            float[] raw = {info.pressureFL, info.pressureFR, info.pressureRL, info.pressureRR};
            TyreWarningState[] warn = {info.warningFL, info.warningFR, info.warningRL, info.warningRR};
            boolean[] tempWarn = {info.isFLT_warning, info.isFRT_warning,
                    info.isRLT_warning, info.isRRT_warning};
            boolean anyUsable = false;
            for (int i = 0; i < CarOutlineView.WHEEL_COUNT; i++) {
                int state = mapWarning(warn[i], tempWarn[i]);
                float value = raw[i];
                float bar = Float.isNaN(value) ? Float.NaN : toBar(value);
                String reason = pressureRejection(bar, state);
                if (reason == null) {
                    anyUsable = true;
                    rememberPressure(i, bar);
                } else {
                    appendRejection(rejected, i, value, bar, state, reason);
                }
                mReal.state[i] = state;
            }
            mReal.real = anyUsable || mReal.rangeKm > 0 || mReal.odometerKm > 0;
        }
        logRejectedPressure(true, rejected);
        mCanReason = (mReal.real ? "tpms ok" : "tpms unusable")
                + " fl=" + info.pressureFL + " fr=" + info.pressureFR
                + " rl=" + info.pressureRL + " rr=" + info.pressureRR
                + " status=" + info.mStatus + " sys=" + info.systemFlag
                + " online=" + info.tpmsOnlineStatus + " reliable=" + info.signalReliable
                + " warn=" + info.warningFL + "/" + info.warningFR + "/"
                + info.warningRL + "/" + info.warningRR;
        Diag.data(mContext, "TPMS.can.tpms", mCanReason);
    }

    /** {@code MaintainInfo}: Bundle{"mParam"} — 24-bit odometer & remaining range (DTE) in km. */
    private void parseMaintainInfo(Parcel in) {
        MaintainInfo info = MaintainInfo.CREATOR.createFromParcel(in);
        String reason;
        synchronized (mReal) {
            reason = applyMaintainInfo(mReal, info);
        }
        if (reason != null) {
            mCanReason = reason;
            Diag.data(mContext, "TPMS.can.maintain", mCanReason);
        }
    }

    /** Applies one decoded {@link MaintainInfo} into {@code target}; caller holds {@code target} lock. */
    static String applyMaintainInfo(Snapshot target, MaintainInfo info) {
        if (target == null || info == null || info.mParam == null) {
            return null;
        }
        int raw = info.getRemainderMileageInformation();
        int range = info.getValidRangeKm();
        int rawOdo = info.getTotalityMileageInformation();
        int odo = sanitizeOdometerKm(rawOdo);
        if (range > 0) {
            target.rangeKm = range;
            target.real = true;
        }
        if (odo > 0) {
            target.odometerKm = odo;
            target.real = true;
        } else if (info.mParam.length >= 9) {
            target.odometerKm = -1;
        }
        return "maintain rawDte=" + raw + " range=" + range + " odo=" + odo;
    }

    private boolean applyTotalOdometerFloat(float odometer) {
        synchronized (mReal) {
            return applyTotalOdometerFloat(mReal, odometer);
        }
    }

    static boolean applyTotalOdometerFloat(Snapshot target, float odometer) {
        if (target == null) {
            return false;
        }
        int odo = sanitizeOdometerKm(Float.isNaN(odometer) || Float.isInfinite(odometer)
                ? -1 : Math.round(odometer));
        if (odo <= 0) {
            return false;
        }
        target.odometerKm = odo;
        target.real = true;
        return true;
    }

    /** Validates odometer km: rejects <=0, CAN 24-bit invalid sentinel, and implausible values. */
    static int sanitizeOdometerKm(int km) {
        if (km <= 0 || km == MaintainInfo.INVALID_DTE_24
                || km > MaintainInfo.MAX_PLAUSIBLE_ODOMETER_KM) {
            return -1;
        }
        return km;
    }

    /** {@code CarComputerInfo}: Bundle{"mParam"} — range bytes are usable when present. */
    private void parseCarComputer(Parcel in) {
        CarComputerInfo info = CarComputerInfo.CREATOR.createFromParcel(in);
        String reason;
        synchronized (mReal) {
            reason = applyCarComputer(mReal, info);
        }
        mCanReason = reason;
        if (info != null && info.isValid()) {
            Diag.data(mContext, "TPMS.can", mCanReason);
        }
    }

    /** Applies one decoded {@link CarComputerInfo} into {@code target}; caller holds {@code target} lock. */
    static String applyCarComputer(Snapshot target, CarComputerInfo info) {
        if (target == null || info == null || !info.isValid()) {
            return "carComputer frame unusable";
        }
        int range = info.getIpDte();
        if (range > 0) {
            target.rangeKm = range;
            target.real = true;
        }
        return "carComputer range=" + range
                + " raw=[" + (info.mParam[0] & 0xFF) + "," + (info.mParam[1] & 0xFF) + ","
                + (((info.mParam[2] & 0xFF) << 8) | (info.mParam[3] & 0xFF)) + "]";
    }

    /**
     * Same layout as {@link CarComputerInfo}, using only its range bytes.
     */
    static String applyEcoBytes(Snapshot target, byte[] eco) {
        if (target == null || eco == null || eco.length < 4) {
            return "eco short len=" + (eco == null ? 0 : eco.length);
        }
        CarComputerInfo info = new CarComputerInfo(eco);
        int range = info.getIpDte();
        if (range > 0) {
            target.rangeKm = range;
            target.real = true;
        }
        return "eco range=" + range + " len=" + eco.length;
    }

    // ------------------------------------------------------------------ coagent.source (MCU DTE)

    private boolean registerSourceLocked() {
        if (mSourceRegistered && mSourceBinder != null && mSourceBinder.isBinderAlive()) {
            return true;
        }
        mSourceRegistered = false;
        mSourceBinder = resolveService(SERVICE_SOURCE);
        if (mSourceBinder == null) {
            mSourceReason = SERVICE_SOURCE + " missing";
            return false;
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(SOURCE_DESCRIPTOR);
            data.writeStrongBinder(sourceCallbackBinder());
            mSourceBinder.transact(TX_SOURCE_REGISTER, data, reply, 0);
            reply.readException();
            mSourceRegistered = true;
            try {
                IBinder.DeathRecipient srcDeath = new IBinder.DeathRecipient() {
                    @Override
                    public void binderDied() {
                        Handler worker = mWorker;
                        if (worker != null) {
                            worker.post(new Runnable() {
                                @Override
                                public void run() {
                                    mSourceRegistered = false;
                                    mSourceBinder = null;
                                    mSourceDeath = null;
                                    mSourceReason = "binder died";
                                }
                            });
                        }
                    }
                };
                mSourceBinder.linkToDeath(srcDeath, 0);
                mSourceDeath = srcDeath;
            } catch (Throwable ignored) {
                // best effort
            }
            mSourceReason = "registered";
            maybeRequestMcuDteLocked(true);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, SERVICE_SOURCE + " register failed: " + t);
            mSourceReason = "register failed: " + t.getClass().getSimpleName();
            return false;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private void unregisterSourceLocked() {
        if (mSourceBinder != null && mSourceDeath != null) {
            try {
                mSourceBinder.unlinkToDeath(mSourceDeath, 0);
            } catch (Throwable ignored) {
            }
        }
        mSourceDeath = null;
        if (mSourceRegistered && mSourceBinder != null) {
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(SOURCE_DESCRIPTOR);
                data.writeStrongBinder(sourceCallbackBinder());
                mSourceBinder.transact(TX_SOURCE_UNREGISTER, data, reply, 0);
            } catch (Throwable t) {
                Log.w(TAG, SERVICE_SOURCE + " unregister failed: " + t);
            } finally {
                reply.recycle();
                data.recycle();
            }
        }
        mSourceRegistered = false;
        mSourceBinder = null;
    }

    /**
     * Prompts the MCU to publish the remaining-range frame ({@code 0xB2, 0x0B, {0xE3, 0x01}}).
     * Sent once on connect, and re-sent at most every 30 s while range is still unknown.
     */
    private void maybeRequestMcuDteLocked(boolean force) {
        IBinder src = mSourceBinder;
        if (!mSourceRegistered || src == null || !src.isBinderAlive()) {
            return;
        }
        int currentRange;
        synchronized (mReal) {
            currentRange = mReal.rangeKm;
        }
        if (!force && currentRange > 0) {
            return;
        }
        long now = SystemClock.elapsedRealtime();
        if (!force && now - mLastMcuDteRequestAt < MCU_DTE_REQUEST_INTERVAL_MS) {
            return;
        }
        mLastMcuDteRequestAt = now;
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(SOURCE_DESCRIPTOR);
            data.writeByte((byte) -78);
            data.writeByte((byte) 11);
            data.writeByteArray(new byte[]{(byte) -29, (byte) 1});
            src.transact(TX_SOURCE_SEND_PROTOCOL, data, reply, 0);
            reply.readException();
            mSourceReason = "dte requested";
        } catch (Throwable t) {
            Log.w(TAG, "MCU DTE request failed: " + t);
            mSourceReason = "dte req failed: " + t.getClass().getSimpleName();
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private IBinder sourceCallbackBinder() {
        if (mSourceCallback == null) {
            mSourceCallback = new Binder() {
                @Override
                protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
                    if (code == INTERFACE_TRANSACTION || code > 0x00ffffff) {
                        try {
                            return super.onTransact(code, data, reply, flags);
                        } catch (Throwable t) {
                            return false;
                        }
                    }
                    if (code == CB_SOURCE_PROTOCOL) {
                        try {
                            data.enforceInterface(SOURCE_CALLBACK_DESCRIPTOR);
                            byte[] protocol = data.createByteArray();
                            if (parseMcuProtocolDte(protocol)) {
                                Handler worker = mWorker;
                                if (worker != null) {
                                    worker.post(new Runnable() {
                                        @Override
                                        public void run() {
                                            refreshLocked();
                                        }
                                    });
                                }
                            }
                        } catch (Throwable t) {
                            Log.w(TAG, "source protocol parse failed: " + t);
                        }
                    }
                    if (reply != null) {
                        reply.writeNoException();
                    }
                    return true;
                }
            };
        }
        return mSourceCallback;
    }

    /**
     * Parses MCU protocol DTE packet verified in {@code AutoMap/VehicleManager.java}:
     * {@code bArr.length >= 20 && bArr[3] == 21 && bArr[7] == 8} →
     * {@code (bArr[17]&0xFF) | ((bArr[18]&0xFF)<<8) | ((bArr[19]&0xFF)<<16)} km.
     */
    private boolean parseMcuProtocolDte(byte[] protocol) {
        int dte = extractMcuProtocolDte(protocol);
        if (dte <= 0) {
            return false;
        }
        synchronized (mReal) {
            mReal.rangeKm = dte;
            mReal.real = true;
        }
        mSourceReason = "mcu dte=" + dte;
        Diag.data(mContext, "TPMS.mcu", "protocol dte=" + dte);
        return true;
    }

    static int extractMcuProtocolDte(byte[] protocol) {
        if (protocol == null || protocol.length < 20) {
            return -1;
        }
        if (protocol[3] != 21 || protocol[7] != 8) {
            return -1;
        }
        int dte = (protocol[17] & 0xFF)
                | ((protocol[18] & 0xFF) << 8)
                | ((protocol[19] & 0xFF) << 16);
        if (dte <= 0 || dte == MaintainInfo.INVALID_DTE_24 || dte > MaintainInfo.MAX_PLAUSIBLE_RANGE_KM) {
            return -1;
        }
        return dte;
    }

    private static IBinder resolveService(String name) {
        return com.android.systemui.core.ipc.HiddenApiBridge.getService(name);
    }

    private static int mapWarning(TyreWarningState state, boolean tempWarn) {
        if (state == null || state == TyreWarningState.NO_WARN) {
            return tempWarn ? CarOutlineView.STATE_WARNING : CarOutlineView.STATE_NORMAL;
        }
        if (state == TyreWarningState.QUICK_LEAK_WARN) {
            return CarOutlineView.STATE_ALARM;
        }
        if (state == TyreWarningState.LOST_SENSOR_WARN
                || state == TyreWarningState.SENSOR_FAILURE) {
            return CarOutlineView.STATE_NO_SIGNAL;
        }
        // HIGH_PRESSURE_WARN, LOW_PRESSURE_WARN, BATTERY_LOW_WARN
        return CarOutlineView.STATE_WARNING;
    }

    /** Each wheel rejects non-physical values, including a sentinel repeated on all four. */
    static String pressureRejection(float bar, int state) {
        if (Float.isNaN(bar) || Float.isInfinite(bar)) return "non-finite";
        // 0.8–3.2 bar covers every road-car tyre; 350 kPa (3.5 bar) and 0 sentinels fall outside.
        if (bar < 0.8f || bar > 3.2f) return "out-of-range";
        // A real low/high reading must still be shown (the colour carries the warning), so only
        // "sensor lost / no signal" discards the number.
        return state == CarOutlineView.STATE_NO_SIGNAL ? "wheel-status" : null;
    }

    private void rememberPressure(int wheel, float bar) {
        synchronized (mLastPressure) {
            mLastPressure.pressure[wheel] = bar;
        }
    }

    private static void appendRejection(StringBuilder rejected, int wheel, double raw,
            float bar, int state, String reason) {
        rejected.append(" wheel=").append(wheel).append(" raw=").append(raw)
                .append(" bar=").append(bar).append(" state=").append(state)
                .append(" reason=").append(reason);
    }

    private void logRejectedPressure(boolean can, StringBuilder rejected) {
        if (rejected.length() == 0) return;
        synchronized (mLastPressure) {
            long now = SystemClock.elapsedRealtime();
            long last = can ? mLastCanRejectAt : mLastIncallRejectAt;
            if (last >= 0 && now - last < REJECT_LOG_INTERVAL_MS) return;
            if (can) mLastCanRejectAt = now;
            else mLastIncallRejectAt = now;
        }
        Diag.data(mContext, "TPMS.reject", "source=" + (can ? "can" : "incall") + rejected);
    }

    /** The proxy reports either bar or kPa depending on the vehicle; normalise to bar. */
    static float toBar(float value) {
        return value > 20f ? value / 100f : value;
    }

    private void publish(final Snapshot snapshot) {
        StringBuilder sb = new StringBuilder("src=")
                .append(mSource)
                .append(" real=").append(snapshot.real).append(" p=");
        for (int i = 0; i < snapshot.pressure.length; i++) {
            if (i > 0) {
                sb.append('/');
            }
            sb.append(snapshot.pressure[i]);
        }
        sb.append(" state=");
        for (int i = 0; i < snapshot.state.length; i++) {
            if (i > 0) {
                sb.append('/');
            }
            sb.append(snapshot.state[i]);
        }
        sb.append(" range=").append(snapshot.rangeKm)
                .append(" odo=").append(snapshot.odometerKm);
        sb.append(" incall=").append(mIncallReason);
        sb.append(" can=").append(mCanReason);
        sb.append(" mcu=").append(mSourceReason);
        String msg = sb.toString();
        if (!msg.equals(mLastTpmsDiag)) {
            mLastTpmsDiag = msg;
            Diag.data(mContext, "TPMS", msg);
        }
        StringBuilder uiKey = new StringBuilder()
                .append(snapshot.real).append('|');
        for (int i = 0; i < snapshot.pressure.length; i++) {
            uiKey.append(Float.isNaN(snapshot.pressure[i]) ? "NaN" : snapshot.pressure[i]).append(',');
        }
        uiKey.append('|');
        for (int i = 0; i < snapshot.state.length; i++) {
            uiKey.append(snapshot.state[i]).append(',');
        }
        uiKey.append('|').append(snapshot.rangeKm).append('|').append(snapshot.odometerKm);
        String nextUiKey = uiKey.toString();
        if (nextUiKey.equals(mLastPublishedUiKey)) {
            return;
        }
        mLastPublishedUiKey = nextUiKey;
        mMain.post(new Runnable() {
            @Override
            public void run() {
                Listener listener = mListener;
                if (mRunning && listener != null) {
                    listener.onTireSnapshot(snapshot);
                }
            }
        });
    }
}
