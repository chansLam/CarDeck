package com.android.systemui.statusbar.phone;

import android.content.Context;
import android.os.IBinder;
import android.os.Binder;
import android.os.Handler;
import android.os.Looper;
import android.os.Parcel;
import android.provider.Settings;
import android.util.Log;

import com.android.systemui.Diag;
import com.android.systemui.perf.CarDeckBgPool;

import java.lang.reflect.Method;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Controls the S311 head unit's hardware backlight through the {@code coagent.settings} binder
 * ({@code ISettingInterface}), matching the OEM {@code SettingManager} / {@code PhoneStatusBar}
 * implementation.
 *
 * <p>Verified transaction codes from firmware {@code ISettingInterface.Stub}:
 * <ul>
 *   <li>{@code tx 1} — {@code setBrigness(int value)}: MCU hardware range {@code 0..20} (even
 *       steps of 2 corresponding to UI SeekBar steps {@code 0..10}).</li>
 *   <li>{@code tx 22} — {@code getSettingsInfo()}: field 0 is {@code currentBrigness} (0..20),
 *       field 9 is {@code isBrignessAuto}, field 17 is {@code isOpenScreenLight}.</li>
 *   <li>{@code tx 24} — {@code setBrignessAuto(boolean auto)}</li>
 *   <li>{@code tx 52} — {@code setScreenLightSwitch(boolean on)}</li>
 * </ul>
 *
 * <p>Falls back to {@code Settings.System.SCREEN_BRIGHTNESS} (0..255) and
 * {@code IPowerManager.setTemporaryScreenBrightnessSettingOverride} when {@code coagent.settings}
 * is absent (emulator / unit tests).
 */
public final class HeadUnitBrightnessBridge {
    private static final String TAG = "CarDeck.HeadUnitBright";
    private static final String SERVICE_NAME = "coagent.settings";
    static final String IFACE_DESCRIPTOR = "com.coagent.proxy.binder.service.ISettingInterface";

    static final int TX_SET_BRIGHTNESS = 1;
    static final int TX_GET_SETTINGS_INFO = 22;
    static final int TX_SET_BRIGHTNESS_AUTO = 24;
    static final int TX_SET_SCREEN_LIGHT_SWITCH = 52;
    static final int TX_REGISTER_CALLBACK = 25;
    static final int TX_UNREGISTER_CALLBACK = 26;
    static final String CALLBACK_DESCRIPTOR =
            "com.coagent.proxy.binder.callback.ISettingCallBackInterface";

    /** OEM SeekBar scale: 0..10 (11 levels). */
    public static final int MAX_STEP = 10;
    /** OEM MCU brightness scale: 0..20 (step * 2). */
    public static final int MAX_HW_BRIGHTNESS = 20;
    /** Android Settings.System scale: 0..255. */
    public static final int MAX_SYSTEM_BRIGHTNESS = 255;

    public static final class Snapshot {
        public final int hwValue;
        public final int step;
        public final boolean auto;
        public final boolean fromHardware;

        public Snapshot(int hwValue, int step, boolean auto, boolean fromHardware) {
            this.hwValue = hwValue;
            this.step = step;
            this.auto = auto;
            this.fromHardware = fromHardware;
        }
    }

    public interface Listener {
        /** Receives the OEM MCU brightness value on the 0..20 scale. */
        void onBrightnessChanged(int hwValue);
    }

    private static HeadUnitBrightnessBridge sInstance;
    private static final Object POWER_REFLECT_LOCK = new Object();
    private static volatile Method sPowerAsInterface;
    private static volatile Method sPowerSetTempOverride;
    private static volatile boolean sPowerReflectionTried;

    private final Context mContext;
    private final Executor mAsyncExecutor = CarDeckBgPool.newSerialExecutor();
    private final AtomicInteger mAsyncStep = new AtomicInteger(-1);
    private final AtomicBoolean mAsyncPersist = new AtomicBoolean(false);
    private final AtomicBoolean mAsyncScheduled = new AtomicBoolean(false);
    private volatile IBinder mBinder;
    private boolean mBinderInjected;
    private final CopyOnWriteArrayList<Listener> mListeners =
            new CopyOnWriteArrayList<Listener>();
    private final Handler mMain = new Handler(Looper.getMainLooper());
    private Binder mCallback;
    private IBinder mCallbackService;

    public static synchronized HeadUnitBrightnessBridge get(Context context) {
        if (sInstance == null) {
            Context app = context.getApplicationContext();
            sInstance = new HeadUnitBrightnessBridge(app != null ? app : context);
        }
        return sInstance;
    }

    HeadUnitBrightnessBridge(Context context) {
        mContext = context;
    }

    /** Test hook: supply a fake binder (or null to exercise fallback path). */
    void setBinderForTest(IBinder binder) {
        mBinder = binder;
        mBinderInjected = true;
    }

    public static int stepToHw(int step) {
        int clamped = Math.max(0, Math.min(MAX_STEP, step));
        return clamped * 2;
    }

    public static int hwToStep(int hw) {
        int clamped = Math.max(0, Math.min(MAX_HW_BRIGHTNESS, hw));
        return Math.max(0, Math.min(MAX_STEP, (clamped + 1) / 2));
    }

    public static int stepToSystem(int step) {
        int clamped = Math.max(0, Math.min(MAX_STEP, step));
        return Math.round((clamped * MAX_SYSTEM_BRIGHTNESS) / (float) MAX_STEP);
    }

    public static int systemToStep(int sys) {
        int clamped = Math.max(0, Math.min(MAX_SYSTEM_BRIGHTNESS, sys));
        return Math.max(0, Math.min(MAX_STEP,
                Math.round((clamped * MAX_STEP) / (float) MAX_SYSTEM_BRIGHTNESS)));
    }

    private IBinder binder() {
        if (mBinderInjected) {
            return mBinder;
        }
        IBinder cached = mBinder;
        if (cached != null && cached.isBinderAlive()) {
            return cached;
        }
        mBinder = null;
        IBinder found = com.android.systemui.core.ipc.HiddenApiBridge.getService(SERVICE_NAME);
        mBinder = found;
        return found;
    }

    public boolean isAvailable() {
        return binder() != null;
    }

    /** Subscribes to SettingManager's brightness callback while the control is visible. */
    public void addListener(Listener listener) {
        if (listener == null || !mListeners.addIfAbsent(listener)) {
            return;
        }
        mAsyncExecutor.execute(new Runnable() {
            @Override
            public void run() {
                registerCallbackIfNeeded();
            }
        });
    }

    public void removeListener(Listener listener) {
        if (listener == null) {
            return;
        }
        mListeners.remove(listener);
        if (mListeners.isEmpty()) {
            mAsyncExecutor.execute(new Runnable() {
                @Override
                public void run() {
                    unregisterCallback();
                }
            });
        }
    }

    private void registerCallbackIfNeeded() {
        IBinder service = binder();
        if (service == null || mListeners.isEmpty() || mCallbackService == service) {
            return;
        }
        if (mCallback == null) {
            mCallback = new Binder() {
                @Override
                protected boolean onTransact(int code, Parcel data, Parcel reply, int flags)
                        throws android.os.RemoteException {
                    if (code == INTERFACE_TRANSACTION) {
                        if (reply != null) {
                            reply.writeString(CALLBACK_DESCRIPTOR);
                        }
                        return true;
                    }
                    if (code == 1) {
                        data.enforceInterface(CALLBACK_DESCRIPTOR);
                        final int value = data.readInt();
                        if (reply != null) {
                            reply.writeNoException();
                        }
                        mMain.post(new Runnable() {
                            @Override
                            public void run() {
                                for (Listener listener : mListeners) {
                                    listener.onBrightnessChanged(value);
                                }
                            }
                        });
                        return true;
                    }
                    return super.onTransact(code, data, reply, flags);
                }
            };
            mCallback.attachInterface(null, CALLBACK_DESCRIPTOR);
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(IFACE_DESCRIPTOR);
            data.writeStrongBinder(mCallback);
            if (service.transact(TX_REGISTER_CALLBACK, data, reply, 0)) {
                reply.readException();
                mCallbackService = service;
                Diag.data(mContext, "BRIGHT.cb", "registered tx25");
            }
        } catch (Throwable t) {
            Log.w(TAG, "register brightness callback failed", t);
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private void unregisterCallback() {
        if (!mListeners.isEmpty()) {
            return;
        }
        IBinder service = mCallbackService;
        if (service == null || mCallback == null) {
            return;
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(IFACE_DESCRIPTOR);
            data.writeStrongBinder(mCallback);
            service.transact(TX_UNREGISTER_CALLBACK, data, reply, 0);
            mCallbackService = null;
            Diag.data(mContext, "BRIGHT.cb", "unregistered tx26");
        } catch (Throwable t) {
            Log.w(TAG, "unregister brightness callback failed", t);
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    /** Reads current brightness & auto flag from {@code coagent.settings}, or Settings fallback. */
    public Snapshot snapshot() {
        IBinder target = binder();
        if (target != null) {
            Snapshot hw = readHardwareSnapshot(target);
            if (hw != null) {
                return hw;
            }
        }
        return readFallbackSnapshot();
    }

    private Snapshot readHardwareSnapshot(IBinder target) {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(IFACE_DESCRIPTOR);
            boolean ok = target.transact(TX_GET_SETTINGS_INFO, data, reply, 0);
            if (!ok) {
                return null;
            }
            reply.readException();
            if (reply.readInt() == 0) {
                return null;
            }
            int currentBrightness = reply.readInt(); // 0: currentBrigness (0..20)
            reply.readInt(); // 1: currentVolumeIndex
            reply.readInt(); // 2: currentVolume
            reply.readInt(); // 3: mediaVolume
            reply.readInt(); // 4: phoneVolume
            reply.readInt(); // 5: naviVolume
            reply.readInt(); // 6: beep
            reply.readInt(); // 7: radar
            reply.readString(); // 8: mcuVersion
            boolean brightnessAuto = reply.readInt() != 0; // 9: isBrignessAuto
            boolean screenLightAuto = false;
            if (reply.dataAvail() >= 32) {
                reply.readInt(); // 10: currentRTC
                reply.readInt(); // 11: muted
                reply.readInt(); // 12: beepModel
                reply.readInt(); // 13: show
                reply.readInt(); // 14
                reply.readInt(); // 15
                reply.readInt(); // 16
                screenLightAuto = reply.readInt() != 0; // 17: isOpenScreenLight
            }
            int clampedHw = Math.max(0, Math.min(MAX_HW_BRIGHTNESS, currentBrightness));
            return new Snapshot(clampedHw, hwToStep(clampedHw),
                    brightnessAuto || screenLightAuto, true);
        } catch (Throwable t) {
            Log.w(TAG, "getSettingsInfo brightness parse failed: " + t);
            return null;
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    private Snapshot readFallbackSnapshot() {
        int sys = MAX_SYSTEM_BRIGHTNESS / 2;
        boolean auto = false;
        try {
            sys = Settings.System.getInt(mContext.getContentResolver(),
                    Settings.System.SCREEN_BRIGHTNESS, sys);
            auto = Settings.System.getInt(mContext.getContentResolver(),
                    Settings.System.SCREEN_BRIGHTNESS_MODE,
                    Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
                    == Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC;
        } catch (Throwable ignored) {
            // use defaults
        }
        int step = systemToStep(sys);
        return new Snapshot(stepToHw(step), step, auto, false);
    }

    /**
     * Writes brightness immediately (UI step {@code 0..10} -> MCU {@code 0..20}).
     *
     * <p>When {@code persist} is true (seekbar release or +/- tap), also syncs
     * {@code Settings.System.SCREEN_BRIGHTNESS} so Android observers and other apps stay aligned.
     */
    public boolean setBrightnessStep(int step, boolean persist) {
        int clampedStep = Math.max(0, Math.min(MAX_STEP, step));
        int hwValue = stepToHw(clampedStep);
        int sysValue = stepToSystem(clampedStep);

        boolean hwOk = false;
        String via = "settings";
        IBinder target = binder();
        if (target != null) {
            // OEM PhoneStatusBar cancels auto-brightness / screen-light before manual writes.
            transactBool(target, TX_SET_SCREEN_LIGHT_SWITCH, false);
            transactBool(target, TX_SET_BRIGHTNESS_AUTO, false);
            hwOk = transactInt(target, TX_SET_BRIGHTNESS, hwValue);
            via = "coagent.settings";
        }

        boolean fallbackOk = false;
        if (!hwOk || persist) {
            fallbackOk = writeSystemBrightness(sysValue, persist);
            if (!hwOk) {
                applyPowerManagerOverride(sysValue);
            }
        }
        boolean ok = hwOk || fallbackOk;
        Diag.data(mContext, "BRIGHT", "value=" + hwValue + " step=" + clampedStep
                + " ok=" + ok + " via=" + via + " persist=" + persist);
        return ok;
    }

    /**
     * Coalesced off-main-thread brightness write for SeekBar dragging and +/- taps.
     * Keeps the latest step and merges {@code persist=true} so release writes are never dropped.
     */
    public void setBrightnessStepAsync(int step, boolean persist) {
        int clamped = Math.max(0, Math.min(MAX_STEP, step));
        mAsyncStep.set(clamped);
        if (persist) {
            mAsyncPersist.set(true);
        }
        if (mAsyncScheduled.compareAndSet(false, true)) {
            mAsyncExecutor.execute(mAsyncBrightnessTask);
        }
    }

    private final Runnable mAsyncBrightnessTask = new Runnable() {
        @Override
        public void run() {
            try {
                while (true) {
                    int step = mAsyncStep.getAndSet(-1);
                    if (step < 0) {
                        return;
                    }
                    boolean persist = mAsyncPersist.getAndSet(false);
                    long t0 = android.os.SystemClock.uptimeMillis();
                    boolean ok = setBrightnessStep(step, persist);
                    long elapsed = android.os.SystemClock.uptimeMillis() - t0;
                    Diag.data(mContext, "PERF.bright.async",
                            "step=" + step + " persist=" + persist + " ok=" + ok + " ms=" + elapsed);
                }
            } finally {
                mAsyncScheduled.set(false);
                if (mAsyncStep.get() >= 0 && mAsyncScheduled.compareAndSet(false, true)) {
                    mAsyncExecutor.execute(this);
                }
            }
        }
    };

    /** Toggles hardware auto-brightness (OEM tx52 + tx24) and mirrors Settings.System mode. */
    public boolean setAutoBrightness(boolean auto) {
        boolean hwOk = false;
        IBinder target = binder();
        if (target != null) {
            boolean okLight = transactBool(target, TX_SET_SCREEN_LIGHT_SWITCH, auto);
            boolean okAuto = transactBool(target, TX_SET_BRIGHTNESS_AUTO, auto);
            hwOk = okLight || okAuto;
        }
        boolean sysOk = false;
        try {
            Settings.System.putInt(mContext.getContentResolver(),
                    Settings.System.SCREEN_BRIGHTNESS_MODE,
                    auto ? Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC
                            : Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL);
            sysOk = true;
        } catch (Throwable t) {
            Log.w(TAG, "write SCREEN_BRIGHTNESS_MODE failed: " + t);
        }
        boolean ok = hwOk || sysOk;
        Diag.data(mContext, "BRIGHT", "auto=" + auto + " ok=" + ok
                + " via=" + (hwOk ? "coagent.settings" : "settings"));
        return ok;
    }

    private boolean writeSystemBrightness(int sysValue, boolean persist) {
        try {
            Settings.System.putInt(mContext.getContentResolver(),
                    Settings.System.SCREEN_BRIGHTNESS, sysValue);
            if (persist) {
                Settings.System.putInt(mContext.getContentResolver(),
                        Settings.System.SCREEN_BRIGHTNESS_MODE,
                        Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL);
            }
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "write SCREEN_BRIGHTNESS failed: " + t);
            return false;
        }
    }

    private void applyPowerManagerOverride(int sysValue) {
        try {
            IBinder pmBinder = com.android.systemui.core.ipc.HiddenApiBridge.getService("power");
            if (pmBinder == null) {
                return;
            }
            if (!sPowerReflectionTried) {
                synchronized (POWER_REFLECT_LOCK) {
                    if (!sPowerReflectionTried) {
                        Method resolvedAs = null;
                        Method resolvedSet = null;
                        try {
                            Class<?> stub = Class.forName("android.os.IPowerManager$Stub");
                            resolvedAs = stub.getMethod("asInterface", IBinder.class);
                            Object pmInit = resolvedAs.invoke(null, pmBinder);
                            if (pmInit != null) {
                                resolvedSet = pmInit.getClass().getMethod(
                                        "setTemporaryScreenBrightnessSettingOverride", int.class);
                            }
                        } catch (Throwable ignored) {
                        }
                        sPowerAsInterface = resolvedAs;
                        sPowerSetTempOverride = resolvedSet;
                        sPowerReflectionTried = true;
                    }
                }
            }
            Method asInterface = sPowerAsInterface;
            Method setTempOverride = sPowerSetTempOverride;
            if (asInterface == null || setTempOverride == null) {
                return;
            }
            Object pm = asInterface.invoke(null, pmBinder);
            if (pm != null) {
                setTempOverride.invoke(pm, sysValue);
            }
        } catch (Throwable ignored) {
            // Best-effort fallback on stock Android ROMs without coagent.settings.
        }
    }

    private boolean transactInt(IBinder target, int code, int value) {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(IFACE_DESCRIPTOR);
            data.writeInt(value);
            boolean ok = target.transact(code, data, reply, 0);
            reply.readException();
            return ok;
        } catch (Throwable t) {
            Log.w(TAG, "coagent.settings tx" + code + "(" + value + ") failed: " + t);
            return false;
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    private boolean transactBool(IBinder target, int code, boolean value) {
        return transactInt(target, code, value ? 1 : 0);
    }
}
