package com.android.systemui.statusbar.phone;

import android.os.Binder;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.util.Log;

import com.android.systemui.Diag;

import java.lang.reflect.Method;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Live air-condition signals beyond temperature: wind level (tx5), wind mode (tx6), circle mode
 * (tx10) and the electric-AC level (tx0x13 / tx0x14), pushed by {@code coagent.ac}.
 *
 * <p>Temperatures stay in {@code CoagentAcBridge}; this class only owns the callback binder for
 * the remaining fields so the air-condition dialog can render everything the factory
 * {@code AirConditionManager} exposed. The transaction codes come from the head unit's
 * {@code IAirConditionCallback.Stub}: 0x5 wind level, 0x6 wind mode, 0x7 temp, 0xa circle mode,
 * 0x13/0x14 electric level.
 */
public final class AcSignalBridge {
    private static final String TAG = "CarDeck.AcSignal";
    private static final String SERVICE_NAME = "coagent.ac";
    private static final String IFACE_DESCRIPTOR = "com.incall.proxy.ac.IAirConditionInterface";
    private static final String CALLBACK_DESCRIPTOR = "com.incall.proxy.ac.IAirConditionCallback";
    private static final int TX_REGISTER_CALLBACK = 19;
    private static final int TX_UNREGISTER_CALLBACK = 20;
    private static final long RETRY_MS = 2000L;
    private static final int MAX_RETRY = 30;

    // WindMode ordinals: FACE 0, FACE_FEET 1, FEET 2, FEET_DEFROSTER 3, DEFROSTER 4.
    public static final int WIND_MODE_FACE = 0;
    public static final int WIND_MODE_FACE_FEET = 1;
    public static final int WIND_MODE_FEET = 2;
    public static final int WIND_MODE_FEET_DEFROSTER = 3;
    public static final int WIND_MODE_DEFROSTER = 4;
    // CircleStatus ordinals: INSIDE 0, OUTSIDE 1, AUTOIN 2, AUTOOUT 3, INVALID 4.
    public static final int CIRCLE_INSIDE = 0;
    public static final int CIRCLE_OUTSIDE = 1;
    public static final int CIRCLE_AUTOIN = 2;
    public static final int CIRCLE_AUTOOUT = 3;

    public interface Listener {
        void onAcSignalsChanged();

        default void onAcSignalsChanged(boolean fanEvent, boolean modeEvent) {
            onAcSignalsChanged();
        }
    }

    private static AcSignalBridge sInstance;

    private volatile int mWindLevel = -1;
    private volatile int mWindMode = -1;
    private volatile int mCircleMode = -1;
    private volatile int mElectricLevel = -1;
    /** Latched once the HVAC ever reports a level above zero (see {@link #hasElectricAc()}). */
    private volatile boolean mElectricSeen;
    private volatile boolean mAcOn;
    private volatile boolean mCompressorOn;
    private volatile boolean mAutoOn;
    private volatile boolean mSyncOn;
    // Temperatures seen on this binder. Some ROMs keep a single coagent.ac callback slot, so the
    // separate CoagentAcBridge registration can be displaced; handling tx7 here too keeps the
    // pull-down showing live values.
    private static final long INVALID_TEMP_LOG_INTERVAL_MS = 30_000L;
    private long mNextInvalidTempLogAt;

    private volatile float mLeftTemp = Float.NaN;
    private volatile float mRightTemp = Float.NaN;
    private volatile float mInsideTemp = Float.NaN;
    private volatile float mOutsideTemp = Float.NaN;
    private volatile Listener mListener;
    private final CopyOnWriteArrayList<Listener> mListeners = new CopyOnWriteArrayList<Listener>();

    private android.content.Context mContext;
    private final HandlerThread mThread;
    private final Handler mWorker;
    private final Handler mMain = com.android.systemui.core.perf.MainThreadAndObservers.mainHandler();
    private final AtomicBoolean mNotifyPending = new AtomicBoolean(false);
    // Keep the reason for a coalesced update even when another status arrives before main runs.
    private final AtomicBoolean mFanPending = new AtomicBoolean();
    private final AtomicBoolean mModePending = new AtomicBoolean();
    private final Runnable mNotifyRunnable = new Runnable() {
        @Override
        public void run() {
            mNotifyPending.set(false);
            boolean fan = mFanPending.getAndSet(false);
            boolean mode = mModePending.getAndSet(false);
            if (!mListeners.isEmpty()) {
                for (Listener l : mListeners) {
                    l.onAcSignalsChanged(fan, mode);
                }
            } else {
                Listener l = mListener;
                if (l != null) {
                    l.onAcSignalsChanged(fan, mode);
                }
            }
        }
    };
    private volatile IBinder mServiceBinder;
    private volatile IBinder mCallbackBinder;
    private volatile IBinder.DeathRecipient mDeathRecipient;
    private volatile boolean mStopped;
    private boolean mRegistered;
    private int mRetryCount;
    private final Runnable mRetryRunnable = new Runnable() {
        @Override
        public void run() {
            registerLocked();
        }
    };

    public static synchronized AcSignalBridge get() {
        if (sInstance == null) {
            sInstance = new AcSignalBridge();
        }
        return sInstance;
    }

    private AcSignalBridge() {
        mThread = new HandlerThread("cardeck-ac-signal", android.os.Process.THREAD_PRIORITY_BACKGROUND);
        mThread.start();
        mWorker = new Handler(mThread.getLooper());
    }

    public void attachContext(android.content.Context context) {
        if (context != null && mContext == null) {
            android.content.Context app = context.getApplicationContext();
            mContext = app != null ? app : context;
        }
    }

    public int getWindLevel() {
        return mWindLevel;
    }

    public int getWindMode() {
        return mWindMode;
    }

    public int getCircleMode() {
        return mCircleMode;
    }

    /** Electric AC level, {@code -1} when the car has no electric AC signal. */
    public int getElectricLevel() {
        return mElectricLevel;
    }

    /**
     * True only for a unit that actually reports an electric-AC level. {@code 0} is what a fuel
     * car's HVAC answers on the electric channel when it is off — the factory never reads that as
     * "this car has electric AC", so the level is latched once it is ever seen above zero instead
     * of promoting every {@code electric=0} answer into the electric layout (which drew "0档").
     */
    public boolean hasElectricAc() {
        return electricSupported(mElectricLevel, mElectricSeen);
    }

    /** The rule behind {@link #hasElectricAc()}, kept pure so it can be verified off-device. */
    static boolean electricSupported(int level, boolean seenAboveZero) {
        return seenAboveZero || level > 0;
    }

    /** Field-diagnostic view of the latch behind {@link #hasElectricAc()}. */
    public boolean isElectricSupported() {
        return mElectricSeen;
    }

    public boolean isAcOn() {
        return mAcOn;
    }

    /** A/C cooling compressor state (tx8 onACStateChanged), distinct from HVAC main power. */
    public boolean isCompressorOn() {
        return mCompressorOn;
    }

    public boolean isAutoOn() {
        return mAutoOn;
    }

    public boolean isSyncOn() {
        return mSyncOn;
    }

    public float getLeftTemp() {
        return mLeftTemp;
    }

    public float getRightTemp() {
        return mRightTemp;
    }

    public float getInsideTemp() {
        return mInsideTemp;
    }

    public float getOutsideTemp() {
        return mOutsideTemp;
    }

    public void setListener(Listener listener, boolean mainThreadCallback) {
        mListener = listener;
        addListener(listener);
    }

    public void addListener(Listener listener) {
        if (listener != null) {
            mListeners.addIfAbsent(listener);
        }
    }

    public void removeListener(Listener listener) {
        if (listener != null) {
            mListeners.remove(listener);
            if (mListener == listener) {
                mListener = null;
            }
        }
    }

    /**
     * Sets the driver/passenger target temperature. Factory path:
     * {@code AirConditionManager.requestACTemp(type, temp)} → tx6 {@code (int type, float temp)},
     * type 0 = driver, 1 = passenger.
     */
    public void requestAcTemp(final int type, final float temp) {
        diag("AC.req", "requestACTemp type=" + type + " temp=" + temp);
        mWorker.post(new Runnable() {
            @Override
            public void run() {
                transactVoidLocked(6, new Payload() {
                    @Override
                    public void write(Parcel data) {
                        data.writeInt(type);
                        data.writeFloat(temp);
                    }
                }, "requestACTemp");
            }
        });
    }

    /**
     * Sets the electric-AC level (1..15). Factory path:
     * {@code requestElectricACTemp(boolean isFront, int level)} → tx23
     * {@code (boolean isFront, int level)}.
     *
     * <p>The two electric overloads are easy to mix up: tx22 is
     * {@code requestElectricACTemp2(int type, int level)} (type 0/1), tx23 is the panel's
     * {@code (isFront, level)} variant. A boolean and an int both occupy one 4-byte Parcel int, so
     * the wrong transaction does not fail loudly; the HVAC simply ignores the request.
     */
    public void requestElectricAcTemp(final boolean isFront, final int level) {
        mWorker.post(new Runnable() {
            @Override
            public void run() {
                diag("AC.req", "requestElectricACTemp isFront=" + isFront + " level=" + level);
                transactVoidLocked(23, new Payload() {
                    @Override
                    public void write(Parcel data) {
                        data.writeInt(isFront ? 1 : 0);
                        data.writeInt(level);
                    }
                }, "requestElectricACTemp");
            }
        });
    }

    /** Toggles front/rear AUTO mode; factory tx11 {@code (boolean isFront, boolean on)}. */
    public void requestAutoMode(final boolean isFront, final boolean on) {
        diag("AC.req", "requestAutoMode isFront=" + isFront + " on=" + on);
        mWorker.post(new Runnable() {
            @Override
            public void run() {
                transactVoidLocked(11, new Payload() {
                    @Override
                    public void write(Parcel data) {
                        data.writeInt(isFront ? 1 : 0);
                        data.writeInt(on ? 1 : 0);
                    }
                }, "requestAutoMode");
            }
        });
    }

    /** Toggles AC state; factory tx7 {@code (boolean on)}. */
    public void requestAcState(final boolean on) {
        diag("AC.req", "requestACState on=" + on);
        mWorker.post(new Runnable() {
            @Override
            public void run() {
                transactVoidLocked(7, new Payload() {
                    @Override
                    public void write(Parcel data) {
                        data.writeInt(on ? 1 : 0);
                    }
                }, "requestACState");
            }
        });
    }

    /**
     * HVAC main power ON/OFF via factory {@code IAirConditionInterface.requestACOnOff} (tx32):
     * {@code (boolean isFront=true, boolean on, boolean isFromSpeech)}.
     *
     * <p>Verified against firmware {@code WT_WeCarControl/ControlTransaction.java:740-749}:
     * S311 uses ONLY tx32 with {@code isFront=true, isFromSpeech=true} for HVAC power ON/OFF.
     * tx7 ({@code requestACState}) toggles the A/C cooling compressor rather than main power and
     * must NOT be piggybacked onto power writes. After writing, schedules a 400 ms readback via
     * tx27 ({@code getAirConditionInfo}) and logs {@code AC.power.verify} so failures never hide.
     */
    public void requestAcPower(final boolean on, final boolean fromSpeech) {
        final boolean speechFlag = true;
        diag("AC.req", "requestACOnOff tx32 isFront=true on=" + on + " fromSpeech=" + speechFlag);
        mWorker.post(new Runnable() {
            @Override
            public void run() {
                boolean txOk = transactVoidLocked(32, new Payload() {
                    @Override
                    public void write(Parcel data) {
                        writePowerParcel(data, true, on, speechFlag);
                    }
                }, "requestACOnOff");
                if (!txOk) {
                    diag("AC.power.verify", "expected=" + on + " actual=" + mAcOn
                            + " match=false reason=tx32_failed");
                    notifyListener();
                    return;
                }
                mWorker.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        verifyPowerReadbackLocked(on);
                    }
                }, 400L);
            }
        });
    }

    /** Package-visible for unit testing the exact tx32 parcel format. */
    static void writePowerParcel(Parcel data, boolean isFront, boolean on, boolean fromSpeech) {
        data.writeInt(isFront ? 1 : 0);
        data.writeInt(on ? 1 : 0);
        data.writeInt(fromSpeech ? 1 : 0);
    }

    private void verifyPowerReadbackLocked(boolean expectedOn) {
        IBinder binder = mServiceBinder;
        if (binder == null || !binder.isBinderAlive()) {
            binder = resolveService();
            mServiceBinder = binder;
        }
        if (binder == null) {
            diag("AC.power.verify", "expected=" + expectedOn + " actual=" + mAcOn
                    + " match=false reason=binder_null");
            notifyListener();
            return;
        }
        pullInfoLocked();
        boolean actual = mAcOn;
        boolean match = actual == expectedOn;
        diag("AC.power.verify", "expected=" + expectedOn + " actual=" + actual + " match=" + match);
        notifyListener();
    }

    /** Toggles driver/passenger temperature sync; factory tx16 {@code (boolean on)}. */
    public void requestSyncMode(final boolean on) {
        diag("AC.req", "requestSYNCMode on=" + on);
        mWorker.post(new Runnable() {
            @Override
            public void run() {
                transactVoidLocked(16, new Payload() {
                    @Override
                    public void write(Parcel data) {
                        data.writeInt(on ? 1 : 0);
                    }
                }, "requestSYNCMode");
            }
        });
    }

    private interface Payload {
        void write(Parcel data);
    }

    private boolean transactVoidLocked(int code, Payload payload, String name) {
        IBinder binder = mServiceBinder;
        if (binder == null || !binder.isBinderAlive()) {
            binder = resolveService();
            mServiceBinder = binder;
        }
        if (binder == null) {
            Log.w(TAG, name + " skipped: coagent.ac unavailable");
            diag("AC.req", name + " tx" + code + " skipped: coagent.ac null");
            return false;
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(IFACE_DESCRIPTOR);
            payload.write(data);
            boolean ok = binder.transact(code, data, reply, 0);
            reply.readException();
            Log.d(TAG, name + " tx" + code + " ok=" + ok);
            diag("AC.req", name + " tx" + code + " ok=" + ok);
            return ok;
        } catch (Throwable t) {
            Log.w(TAG, name + " tx" + code + " failed: " + t);
            diag("AC.req", name + " tx" + code + " failed: " + t.getClass().getSimpleName());
            return false;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    public void start() {
        mWorker.post(new Runnable() {
            @Override
            public void run() {
                mRetryCount = 0;
                registerLocked();
            }
        });
    }

    public void nudge() {
        mWorker.post(new Runnable() {
            @Override
            public void run() {
                registerLocked();
                pullInfoLocked();
            }
        });
    }

    public void stop() {
        mStopped = true;
        mWorker.removeCallbacksAndMessages(null);
        mMain.removeCallbacks(mNotifyRunnable);
        mNotifyPending.set(false);
        mFanPending.set(false);
        mModePending.set(false);
        mListener = null;
        mListeners.clear();
        final IBinder svc = mServiceBinder;
        final IBinder cb = mCallbackBinder;
        final IBinder.DeathRecipient death = mDeathRecipient;
        mServiceBinder = null;
        mDeathRecipient = null;
        mRegistered = false;
        if (svc != null && death != null) {
            try {
                svc.unlinkToDeath(death, 0);
            } catch (Throwable ignored) {
            }
        }
        if (svc != null && cb != null) {
            com.android.systemui.perf.CarDeckBgPool.execute(new Runnable() {
                @Override
                public void run() {
                    Parcel data = Parcel.obtain();
                    Parcel reply = Parcel.obtain();
                    try {
                        data.writeInterfaceToken(IFACE_DESCRIPTOR);
                        data.writeStrongBinder(cb);
                        svc.transact(TX_UNREGISTER_CALLBACK, data, reply, 0);
                    } catch (Throwable ignored) {
                    } finally {
                        reply.recycle();
                        data.recycle();
                    }
                }
            });
        }
        mThread.quit();
        synchronized (AcSignalBridge.class) {
            if (sInstance == this) {
                sInstance = null;
            }
        }
    }

    private void registerLocked() {
        if (mStopped) {
            return;
        }
        if (mRegistered && mServiceBinder != null && mServiceBinder.isBinderAlive()) {
            return;
        }
        mRegistered = false;
        IBinder binder = resolveService();
        if (binder == null) {
            Log.w(TAG, "coagent.ac binder unavailable; AC signals stay at defaults");
            diag("AC.svc", "coagent.ac unavailable retry=" + mRetryCount);
            scheduleRetryLocked();
            return;
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(IFACE_DESCRIPTOR);
            data.writeStrongBinder(callbackBinder());
            binder.transact(TX_REGISTER_CALLBACK, data, reply, 0);
            reply.readException();
            IBinder prevBinder = mServiceBinder;
            IBinder.DeathRecipient prevDeath = mDeathRecipient;
            if (prevBinder != null && prevDeath != null) {
                try {
                    prevBinder.unlinkToDeath(prevDeath, 0);
                } catch (Throwable ignored) {
                }
            }
            IBinder.DeathRecipient death = new IBinder.DeathRecipient() {
                @Override
                public void binderDied() {
                    if (mStopped) {
                        return;
                    }
                    mWorker.post(new Runnable() {
                        @Override
                        public void run() {
                            if (mStopped) {
                                return;
                            }
                            mRegistered = false;
                            mServiceBinder = null;
                            mDeathRecipient = null;
                            mRetryCount = 0;
                            scheduleRetryLocked();
                        }
                    });
                }
            };
            binder.linkToDeath(death, 0);
            mDeathRecipient = death;
            mServiceBinder = binder;
            mRegistered = true;
            mRetryCount = 0;
            mWorker.removeCallbacks(mRetryRunnable);
            diag("AC.svc", "coagent.ac registered");
            Log.i(TAG, "AC signal callback registered");
            pullInfoLocked();
        } catch (Throwable t) {
            Log.w(TAG, "AC signal callback registration failed: " + t);
            diag("AC.svc", "coagent.ac register failed: " + t.getClass().getSimpleName());
            scheduleRetryLocked();
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private void scheduleRetryLocked() {
        if (mRetryCount >= MAX_RETRY) {
            return;
        }
        mRetryCount++;
        mWorker.removeCallbacks(mRetryRunnable);
        mWorker.postDelayed(mRetryRunnable, RETRY_MS);
    }

    private void pullInfoLocked() {
        IBinder binder = mServiceBinder;
        if (binder == null || !binder.isBinderAlive()) {
            return;
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(IFACE_DESCRIPTOR);
            binder.transact(27, data, reply, 0); // getAirConditionInfo
            reply.readException();
            if (reply.readInt() == 0) {
                return;
            }
            String frontMain = readEnumName(reply);
            readEnumName(reply); // refrigeration
            String circle = readEnumName(reply);
            readEnumName(reply); // subregion
            reply.readByte();    // compressor
            readEnumName(reply); // frontSwitch
            readEnumName(reply); // tempRegionMode
            String windMode = readEnumName(reply);
            float outside = reply.readFloat();
            float inside = reply.readFloat();
            readEnumName(reply); // frontDefrost
            readEnumName(reply); // rearDefrost
            String autoMode = readEnumName(reply);
            float leftTemp = reply.readFloat();
            float rightTemp = reply.readFloat();
            int wind = reply.readInt();
            readEnumName(reply); // acMaxAc
            readEnumName(reply); // acRcpState
            readEnumName(reply); // acRearKeyLock
            readEnumName(reply); // acIonizerState
            readEnumName(reply); // acAqsState
            reply.readInt();     // pm25Inside
            reply.readInt();     // pm25Outside
            readEnumName(reply); // rearWindMode
            reply.readInt();     // rearWindLevel
            reply.readFloat();   // rearTemp
            readEnumName(reply); // autoModeSwitch
            readEnumName(reply); // rearAutoModeSwitch
            readEnumName(reply); // mainSeatHeat
            readEnumName(reply); // seatHeat
            readEnumName(reply); // mainSeatVentilate
            readEnumName(reply); // seatVentilate
            readEnumName(reply); // rearPanelStatus
            readEnumName(reply); // dualStatus
            String syncStatus = readEnumName(reply);
            int electric = -1;
            if (reply.dataAvail() >= 4) {
                electric = reply.readInt();
            }

            mAcOn = "ON".equals(frontMain);
            mAutoOn = autoMode != null && !"OFF".equals(autoMode);
            mSyncOn = "ON".equals(syncStatus);
            if (isValidTemperature(0, leftTemp)) {
                mLeftTemp = leftTemp;
            }
            if (isValidTemperature(1, rightTemp)) {
                mRightTemp = rightTemp;
            }
            if (isValidTemperature(4, inside)) {
                mInsideTemp = inside;
            }
            if (isValidTemperature(3, outside)) {
                mOutsideTemp = outside;
            }
            if (wind >= 0 && wind <= 8) {
                mWindLevel = wind;
            }
            int parsedWind = mapWindMode(windMode);
            if (parsedWind >= 0) {
                mWindMode = parsedWind;
            }
            int parsedCircle = mapCircleMode(circle);
            if (parsedCircle >= 0) {
                mCircleMode = parsedCircle;
            }
            if (electric >= 0) {
                mElectricLevel = electric;
                if (electric > 0) {
                    mElectricSeen = true;
                }
            }
            diag("AC.cb", "pull on=" + mAcOn + " auto=" + mAutoOn + " sync=" + mSyncOn
                    + " wind=" + mWindLevel + " mode=" + mWindMode + " elec=" + mElectricLevel
                    + " L=" + mLeftTemp + " R=" + mRightTemp);
            notifyListener();
        } catch (Throwable t) {
            Log.w(TAG, "getAirConditionInfo tx27 failed: " + t);
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private static int mapWindMode(String name) {
        if ("FACE".equals(name)) {
            return WIND_MODE_FACE;
        }
        if ("FACE_FEET".equals(name)) {
            return WIND_MODE_FACE_FEET;
        }
        if ("FEET".equals(name)) {
            return WIND_MODE_FEET;
        }
        if ("FEET_DEFROSTER".equals(name)) {
            return WIND_MODE_FEET_DEFROSTER;
        }
        if ("DEFROSTER".equals(name)) {
            return WIND_MODE_DEFROSTER;
        }
        return -1;
    }

    private static int mapCircleMode(String name) {
        if ("INSIDE".equals(name)) {
            return CIRCLE_INSIDE;
        }
        if ("OUTSIDE".equals(name)) {
            return CIRCLE_OUTSIDE;
        }
        if ("AUTOIN".equals(name)) {
            return CIRCLE_AUTOIN;
        }
        if ("AUTOOUT".equals(name)) {
            return CIRCLE_AUTOOUT;
        }
        return -1;
    }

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
                    } catch (Exception ignored) {
                        return null;
                    }
                }
            }
        }
        return null;
    }

    private boolean isValidTemperature(int seat, float temp) {
        boolean target = seat == 0 || seat == 1;
        boolean valid = target
                ? temp == AirConditionPanel.LO_TEMP || temp == AirConditionPanel.HI_TEMP
                        || (temp >= 16f && temp <= 34f)
                : temp >= -60f && temp <= 85f;
        // Ordered range comparisons reject both NaN and infinities.
        if (!valid) {
            logInvalidTemperature(seat, temp);
        }
        return valid;
    }

    private synchronized void logInvalidTemperature(int seat, float temp) {
        long now = SystemClock.elapsedRealtime();
        if (now >= mNextInvalidTempLogAt) {
            mNextInvalidTempLogAt = now + INVALID_TEMP_LOG_INTERVAL_MS;
            Log.w(TAG, "Ignoring invalid temperature seat=" + seat + " value=" + temp);
        }
    }

    private void applyTemp(int seat, float temp) {
        if (!isValidTemperature(seat, temp)) {
            return;
        }
        float old;
        switch (seat) {
            case 0:
                old = mLeftTemp;
                mLeftTemp = temp;
                break;
            case 1:
                old = mRightTemp;
                mRightTemp = temp;
                break;
            case 3:
                old = mOutsideTemp;
                mOutsideTemp = temp;
                break;
            case 4:
                old = mInsideTemp;
                mInsideTemp = temp;
                break;
            default:
                diag("AC.cb.temp", "seat=" + seat + " temp=" + temp + " ignored");
                return;
        }
        if (old != temp) {
            diag("AC.cb.temp", "seat=" + seat + " temp=" + temp);
            notifyListener();
        }
    }

    private IBinder resolveService() {
        return com.android.systemui.core.ipc.HiddenApiBridge.getService(SERVICE_NAME);
    }

    /** Package-visible for unit testing callback handling (0x15 power vs 0x8 compressor). */
    IBinder callbackBinder() {
        if (mCallbackBinder != null) {
            return mCallbackBinder;
        }
        mCallbackBinder = new Binder() {
            @Override
            protected boolean onTransact(int code, Parcel data, Parcel reply, int flags)
                    throws android.os.RemoteException {
                if (code == 0x7) {
                    try {
                        data.enforceInterface(CALLBACK_DESCRIPTOR);
                        int seat = data.readInt();
                        float temp = data.readFloat();
                        data.readInt(); // displayFloatWindow
                        applyTemp(seat, temp);
                        if (reply != null) {
                            reply.writeNoException();
                        }
                    } catch (Throwable t) {
                        Log.w(TAG, "AC temp callback parse failed: " + t);
                    }
                    return true;
                }
                if (code != 0x5 && code != 0x6 && code != 0x8 && code != 0xa
                        && code != 0xc && code != 0x11 && code != 0x13 && code != 0x14
                        && code != 0x15) {
                    return super.onTransact(code, data, reply, flags);
                }
                try {
                    data.enforceInterface(CALLBACK_DESCRIPTOR);
                    switch (code) {
                        case 0x5: {
                            data.readInt();      // isFront
                            int level = data.readInt();
                            data.readInt();      // display
                            mWindLevel = level < 0 || level > 8 ? 0 : level;
                            mFanPending.set(true);
                            diag("AC.cb", "windLevel=" + mWindLevel);
                            break;
                        }
                        case 0x6: {
                            data.readInt();      // isFront
                            int mode = data.readInt();
                            data.readInt();      // display
                            if (mode >= 0 && mode <= WIND_MODE_DEFROSTER) {
                                mWindMode = mode;
                            }
                            mModePending.set(true);
                            diag("AC.cb", "windMode=" + mWindMode);
                            break;
                        }
                        case 0x8: {
                            // onACStateChanged(boolean on, boolean display): A/C cooling compressor,
                            // NOT HVAC main power (main power is 0x15 onPowerStateChanged).
                            boolean on = data.readInt() != 0;
                            data.readInt();      // display
                            mCompressorOn = on;
                            diag("AC.cb", "compressorState=" + mCompressorOn);
                            break;
                        }
                        case 0x15: {
                            // onPowerStateChanged(boolean isFront, boolean on, boolean display)
                            boolean isFront = data.readInt() != 0;
                            boolean on = data.readInt() != 0;
                            data.readInt();      // display
                            if (isFront) {
                                mAcOn = on;
                                diag("AC.cb", "powerState=" + mAcOn);
                            }
                            break;
                        }
                        case 0xa: {
                            int mode = data.readInt();
                            data.readInt();      // display
                            if (mode >= 0 && mode <= CIRCLE_AUTOOUT) {
                                mCircleMode = mode;
                            }
                            diag("AC.cb", "circleMode=" + mCircleMode);
                            break;
                        }
                        case 0xc: {
                            boolean isFront = data.readInt() != 0;
                            boolean on = data.readInt() != 0;
                            data.readInt();      // display
                            if (isFront) {
                                mAutoOn = on;
                                diag("AC.cb", "autoMode=" + mAutoOn);
                            }
                            break;
                        }
                        case 0x11: {
                            boolean on = data.readInt() != 0;
                            data.readInt();      // display
                            mSyncOn = on;
                            diag("AC.cb", "syncMode=" + mSyncOn);
                            break;
                        }
                        case 0x14: {
                            boolean front = data.readInt() != 0;
                            int level = data.readInt();
                            data.readInt();      // display
                            if (front) {
                                mElectricLevel = level;
                                if (level > 0) {
                                    mElectricSeen = true;
                                }
                            }
                            diag("AC.cb.electric", "front=" + front + " level=" + level);
                            break;
                        }
                        case 0x13: {
                            int type = data.readInt();
                            int level = data.readInt();
                            data.readInt();      // display
                            if (type == 0) {
                                mElectricLevel = level;
                                if (level > 0) {
                                    mElectricSeen = true;
                                }
                            }
                            diag("AC.cb.electric", "type=" + type + " level=" + level);
                            break;
                        }
                        default:
                            break;
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "AC callback parse failed: " + t);
                }
                if (reply != null) {
                    reply.writeNoException();
                }
                notifyListener();
                return true;
            }
        };
        return mCallbackBinder;
    }

    private void diag(String tag, String msg) {
        if (mContext != null) {
            Diag.data(mContext, tag, msg);
        }
    }

    private void notifyListener() {
        if (mListeners.isEmpty() && mListener == null) {
            return;
        }
        if (mNotifyPending.compareAndSet(false, true)) {
            mMain.post(mNotifyRunnable);
        }
    }
}
