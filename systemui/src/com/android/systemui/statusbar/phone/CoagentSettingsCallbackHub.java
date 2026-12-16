package com.android.systemui.statusbar.phone;

import android.os.Binder;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.util.Log;

import com.android.systemui.perf.CarDeckBgPool;

import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;

/**
 * Single process-wide {@code ISettingCallBackInterface} registration on {@code coagent.settings}.
 *
 * <p>Some S311 ROMs keep exactly one callback slot per client: when the volume path and the
 * brightness path each registered their own binder (tx25), the second registration silently
 * displaced the first, so either the steering-wheel volume HUD or the brightness slider stopped
 * following the MCU. This hub owns one callback binder for the whole SystemUI process and fans
 * the notifications out:
 * <ul>
 *   <li>{@code code 1} — {@code onBrightnessNotify(int hw)} (MCU 0..20)</li>
 *   <li>{@code code 2} — {@code onCurrentVolumeNotify(int index, int volume, boolean needShow)}</li>
 * </ul>
 * Listeners are always invoked on the main thread, after the binder reply was written, so they
 * may transact back into {@code coagent.settings} without re-entering the callback thread.
 *
 * <p>A {@link IBinder.DeathRecipient} re-registers the callback once coagent restarts; a missing
 * service is retried with a capped back-off while at least one listener is subscribed.
 */
public final class CoagentSettingsCallbackHub {
    private static final String TAG = "CarDeck.CoagentSetCb";
    static final String SERVICE_NAME = "coagent.settings";
    static final String IFACE_DESCRIPTOR = "com.coagent.proxy.binder.service.ISettingInterface";
    static final String CALLBACK_DESCRIPTOR =
            "com.coagent.proxy.binder.callback.ISettingCallBackInterface";
    static final int TX_REGISTER_CALLBACK = 25;
    static final int TX_UNREGISTER_CALLBACK = 26;
    static final int CB_BRIGHTNESS = 1;
    static final int CB_VOLUME = 2;
    static final long RETRY_MIN_MS = 1000L;
    static final long RETRY_MAX_MS = 30000L;

    public interface BrightnessListener {
        /** MCU brightness on the 0..20 scale. Main thread. */
        void onBrightnessNotify(int hwValue);
    }

    public interface VolumeListener {
        /** {@code onCurrentVolumeNotify}. Main thread. */
        void onVolumeNotify(int index, int volume, boolean needShow);
    }

    /** Service lookup seam for unit tests. */
    interface ServiceLocator {
        IBinder find();
    }

    private static CoagentSettingsCallbackHub sInstance;

    private final CopyOnWriteArrayList<BrightnessListener> mBrightnessListeners =
            new CopyOnWriteArrayList<BrightnessListener>();
    private final CopyOnWriteArrayList<VolumeListener> mVolumeListeners =
            new CopyOnWriteArrayList<VolumeListener>();
    private final Handler mMain;
    private final Executor mExecutor;
    private final ServiceLocator mLocator;
    private final Binder mCallback;

    /** Guarded by {@code this}; written only from {@link #mExecutor}. */
    private IBinder mRegisteredService;
    private IBinder.DeathRecipient mDeathRecipient;
    private long mRetryDelayMs = RETRY_MIN_MS;
    private boolean mRetryScheduled;

    public static synchronized CoagentSettingsCallbackHub get() {
        if (sInstance == null) {
            sInstance = new CoagentSettingsCallbackHub(
                    new Handler(Looper.getMainLooper()),
                    CarDeckBgPool.newSerialExecutor(),
                    new ServiceLocator() {
                        @Override
                        public IBinder find() {
                            return com.android.systemui.core.ipc.HiddenApiBridge
                                    .getService(SERVICE_NAME);
                        }
                    });
        }
        return sInstance;
    }

    CoagentSettingsCallbackHub(Handler main, Executor executor, ServiceLocator locator) {
        mMain = main;
        mExecutor = executor;
        mLocator = locator;
        mCallback = new Binder() {
            @Override
            protected boolean onTransact(int code, Parcel data, Parcel reply, int flags)
                    throws android.os.RemoteException {
                return handleTransact(code, data, reply, flags)
                        || super.onTransact(code, data, reply, flags);
            }
        };
        mCallback.attachInterface(null, CALLBACK_DESCRIPTOR);
    }

    /** Visible for tests: the callback binder handed to {@code coagent.settings}. */
    Binder callbackBinder() {
        return mCallback;
    }

    boolean handleTransact(int code, Parcel data, Parcel reply, int flags) {
        if (code == IBinder.INTERFACE_TRANSACTION) {
            if (reply != null) {
                reply.writeString(CALLBACK_DESCRIPTOR);
            }
            return true;
        }
        if (code == CB_BRIGHTNESS) {
            data.enforceInterface(CALLBACK_DESCRIPTOR);
            final int value = data.readInt();
            if (reply != null) {
                reply.writeNoException();
            }
            dispatchBrightness(value);
            return true;
        }
        if (code == CB_VOLUME) {
            data.enforceInterface(CALLBACK_DESCRIPTOR);
            final int index = data.readInt();
            final int volume = data.readInt();
            final boolean needShow = data.readInt() != 0;
            if (reply != null) {
                reply.writeNoException();
            }
            dispatchVolume(index, volume, needShow);
            return true;
        }
        if (code > 0 && code <= 10) {
            // Other ISettingCallBackInterface notifications: acknowledge so the ROM never sees a
            // failed transaction (some firmwares drop the callback after one failure).
            data.enforceInterface(CALLBACK_DESCRIPTOR);
            if (reply != null) {
                reply.writeNoException();
            }
            return true;
        }
        return false;
    }

    private void dispatchBrightness(final int value) {
        if (mBrightnessListeners.isEmpty()) {
            return;
        }
        mMain.post(new Runnable() {
            @Override
            public void run() {
                for (BrightnessListener l : mBrightnessListeners) {
                    try {
                        l.onBrightnessNotify(value);
                    } catch (Throwable t) {
                        Log.w(TAG, "brightness listener failed", t);
                    }
                }
            }
        });
    }

    private void dispatchVolume(final int index, final int volume, final boolean needShow) {
        if (mVolumeListeners.isEmpty()) {
            return;
        }
        mMain.post(new Runnable() {
            @Override
            public void run() {
                for (VolumeListener l : mVolumeListeners) {
                    try {
                        l.onVolumeNotify(index, volume, needShow);
                    } catch (Throwable t) {
                        Log.w(TAG, "volume listener failed", t);
                    }
                }
            }
        });
    }

    public void addBrightnessListener(BrightnessListener listener) {
        if (listener != null && mBrightnessListeners.addIfAbsent(listener)) {
            requestRegister();
        }
    }

    public void removeBrightnessListener(BrightnessListener listener) {
        if (listener != null && mBrightnessListeners.remove(listener)) {
            requestUnregisterIfIdle();
        }
    }

    public void addVolumeListener(VolumeListener listener) {
        if (listener != null && mVolumeListeners.addIfAbsent(listener)) {
            requestRegister();
        }
    }

    public void removeVolumeListener(VolumeListener listener) {
        if (listener != null && mVolumeListeners.remove(listener)) {
            requestUnregisterIfIdle();
        }
    }

    boolean hasListeners() {
        return !mBrightnessListeners.isEmpty() || !mVolumeListeners.isEmpty();
    }

    synchronized boolean isRegisteredForTest() {
        return mRegisteredService != null;
    }

    private void requestRegister() {
        mExecutor.execute(new Runnable() {
            @Override
            public void run() {
                registerIfNeeded();
            }
        });
    }

    private void requestUnregisterIfIdle() {
        mExecutor.execute(new Runnable() {
            @Override
            public void run() {
                if (!hasListeners()) {
                    unregister();
                }
            }
        });
    }

    /** Runs on {@link #mExecutor}. Idempotent. */
    void registerIfNeeded() {
        if (!hasListeners()) {
            return;
        }
        synchronized (this) {
            IBinder current = mRegisteredService;
            if (current != null && current.isBinderAlive()) {
                return;
            }
        }
        IBinder svc;
        try {
            svc = mLocator.find();
        } catch (Throwable t) {
            svc = null;
        }
        if (svc == null) {
            scheduleRetry();
            return;
        }
        final IBinder service = svc;
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(IFACE_DESCRIPTOR);
            data.writeStrongBinder(mCallback);
            if (!service.transact(TX_REGISTER_CALLBACK, data, reply, 0)) {
                scheduleRetry();
                return;
            }
            reply.readException();
        } catch (Throwable t) {
            Log.w(TAG, "register coagent.settings callback failed: " + t);
            scheduleRetry();
            return;
        } finally {
            reply.recycle();
            data.recycle();
        }
        IBinder.DeathRecipient death = new IBinder.DeathRecipient() {
            @Override
            public void binderDied() {
                synchronized (CoagentSettingsCallbackHub.this) {
                    if (mRegisteredService != service || mDeathRecipient != this) {
                        return;
                    }
                    mRegisteredService = null;
                    mDeathRecipient = null;
                    mRetryDelayMs = RETRY_MIN_MS;
                }
                Log.w(TAG, "coagent.settings died; re-registering callback");
                scheduleRetry();
            }
        };
        // Publish the recipient before linking. A death can arrive during linkToDeath.
        synchronized (this) {
            mRegisteredService = service;
            mDeathRecipient = death;
        }
        try {
            service.linkToDeath(death, 0);
        } catch (Throwable t) {
            synchronized (this) {
                if (mDeathRecipient == death) {
                    mRegisteredService = null;
                    mDeathRecipient = null;
                }
            }
            Log.w(TAG, "coagent.settings linkToDeath failed: " + t);
            scheduleRetry();
            return;
        }
        synchronized (this) {
            if (mDeathRecipient != death) return;
            mRetryDelayMs = RETRY_MIN_MS;
        }
        Log.i(TAG, "coagent.settings callback registered (brightness="
                + mBrightnessListeners.size() + " volume=" + mVolumeListeners.size() + ")");
    }

    /** Runs on {@link #mExecutor}. */
    void unregister() {
        IBinder service;
        IBinder.DeathRecipient death;
        synchronized (this) {
            service = mRegisteredService;
            death = mDeathRecipient;
            mRegisteredService = null;
            mDeathRecipient = null;
        }
        if (service == null) {
            return;
        }
        if (death != null) {
            try {
                service.unlinkToDeath(death, 0);
            } catch (Throwable ignored) {
            }
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(IFACE_DESCRIPTOR);
            data.writeStrongBinder(mCallback);
            service.transact(TX_UNREGISTER_CALLBACK, data, reply, 0);
        } catch (Throwable ignored) {
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private void scheduleRetry() {
        final long delay;
        synchronized (this) {
            if (mRetryScheduled || !hasListeners()) {
                return;
            }
            mRetryScheduled = true;
            delay = mRetryDelayMs;
            mRetryDelayMs = Math.min(RETRY_MAX_MS, mRetryDelayMs * 2);
        }
        mMain.postDelayed(new Runnable() {
            @Override
            public void run() {
                synchronized (CoagentSettingsCallbackHub.this) {
                    mRetryScheduled = false;
                }
                requestRegister();
            }
        }, delay);
    }
}
