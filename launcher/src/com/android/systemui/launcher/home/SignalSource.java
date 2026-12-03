package com.android.systemui.launcher.home;

import android.os.Binder;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.SystemClock;
import android.util.Log;

/**
 * Mobile-signal feed for the top-right {@code SignalView} slot.
 *
 * <h3>Real source (factory-verified)</h3>
 * Factory {@code S311SignalImpl} goes through {@code com.incall.proxy.tbox.TboxManager}
 * ({@code SERVICE_NAME_TBOX = "coagent.tbox"}). We reproduce only the wire protocol:
 * <ul>
 *   <li>{@code ITboxHostInterface} ({@code com.coagent.proxy.binder.service.ITboxHostInterface}):
 *       tx1 {@code getTboxServiceClient()} → client IBinder ({@code reply.readStrongBinder()}).</li>
 *   <li>{@code ITboxInterface} ({@code com.incall.proxy.binder.service.ITboxInterface}):
 *       tx1 {@code registerCallBack(ITboxCallBackInterface)}, tx2 {@code unregisterCallBack},
 *       tx4 {@code getWanInfo}, tx5 {@code getMobileState}, tx45 {@code getMobileNetworkState}
 *       (each takes one {@code INetworkSettingCallBackInterface} binder; result is async).
 *       Note: tx46/47 {@code registerTboxCallBack} take a different interface
 *       ({@code com.incall.proxy.tbox.TboxCallBackBinderInterface}, switch = tx3); the factory
 *       signal path ({@code addTBoxChangedListener}) uses tx1, so we do too.</li>
 *   <li>{@code ITboxCallBackInterface} ({@code com.incall.proxy.binder.callback.ITboxCallBackInterface}):
 *       tx2 {@code onTboxMobileSignalChanged(type, level, value)},
 *       tx4 {@code onTboxMobileSwitchStateChanged(status)}.</li>
 *   <li>{@code INetworkSettingCallBackInterface}
 *       ({@code com.incall.proxy.binder.callback.INetworkSettingCallBackInterface}):
 *       tx1 {@code onFinsh(int, String)}, tx2 {@code onFail(int, String)}.</li>
 * </ul>
 * Reported values follow {@code S311SignalImpl} exactly; {@code (-1, 4)} = mobile data off,
 * {@code (-1, 0)} = failure. Default (no service, e.g. AVD) stays {@code (0, 0)}.
 */
final class SignalSource {

    private static final String TAG = "CarDeck.Signal";

    private static final String SERVICE_TBOX = "coagent.tbox";
    private static final String HOST_DESCRIPTOR = "com.coagent.proxy.binder.service.ITboxHostInterface";
    private static final String CLIENT_DESCRIPTOR = "com.incall.proxy.binder.service.ITboxInterface";
    private static final String CALLBACK_DESCRIPTOR =
            "com.incall.proxy.binder.callback.ITboxCallBackInterface";
    private static final String NET_CALLBACK_DESCRIPTOR =
            "com.incall.proxy.binder.callback.INetworkSettingCallBackInterface";

    private static final int TX_GET_CLIENT = 1;          // ITboxHostInterface
    private static final int TX_REGISTER_CALLBACK = 1;   // ITboxInterface
    private static final int TX_UNREGISTER_CALLBACK = 2;
    private static final int TX_GET_WAN_INFO = 4;
    private static final int TX_GET_MOBILE_STATE = 5;
    private static final int TX_GET_MOBILE_NETWORK_STATE = 45;
    private static final int CB_SIGNAL_CHANGED = 2;      // ITboxCallBackInterface
    private static final int CB_SWITCH_CHANGED = 4;
    private static final int NET_ON_FINISH = 1;          // INetworkSettingCallBackInterface
    private static final int NET_ON_FAIL = 2;

    private static final long CONNECT_TIMEOUT_MS = 5_000L;
    private static final long CONNECT_RETRY_MS = 1_000L;

    private static final int KIND_WAN = 0;
    private static final int KIND_MOBILE_STATE = 1;
    private static final int KIND_MOBILE_NET = 2;

    /** Logged once per process so a missing service never floods logcat. */
    private static boolean sMissingLogged;

    interface Listener {
        /** Main thread. {@code type}: -1 off / 0 none / 1 edge / 2 3G / 3 4G; {@code level} 0..4. */
        void onSignal(int type, int level);
    }

    private final Listener mListener;
    private final Handler mMain = new Handler(Looper.getMainLooper());
    private Handler mWorker;
    private HandlerThread mThread;
    private boolean mRunning;
    /** True while a coagent.tbox client binder is held (read from the main thread). */
    private volatile boolean mConnected;

    // Worker-thread state (mirrors S311SignalImpl fields).
    private IBinder mHost;
    private IBinder mClient;
    private boolean mRegistered;
    private boolean mReconnectUsed;
    private long mDeadline;
    private int mCurType;
    private int mCurLevel;
    private boolean mOpen = true;
    private IBinder.DeathRecipient mDeath;
    private final IBinder mCallback = new TboxCallback();
    private final IBinder[] mNetCallbacks = {
            new NetCallback(KIND_WAN), new NetCallback(KIND_MOBILE_STATE), new NetCallback(KIND_MOBILE_NET)};

    private final Runnable mConnect = new Runnable() {
        @Override
        public void run() {
            connectLocked();
        }
    };

    SignalSource(Listener listener) {
        mListener = listener;
    }

    boolean isConnected() {
        return mConnected;
    }

    void start() {
        if (mRunning) {
            return;
        }
        mRunning = true;
        mThread = new HandlerThread("cardeck-signal", android.os.Process.THREAD_PRIORITY_BACKGROUND);
        mThread.start();
        mWorker = new Handler(mThread.getLooper());
        mDeadline = SystemClock.uptimeMillis() + CONNECT_TIMEOUT_MS;
        mReconnectUsed = false;
        mWorker.post(mConnect);
    }

    void stop() {
        if (!mRunning) {
            return;
        }
        mRunning = false;
        final HandlerThread thread = mThread;
        final Handler worker = mWorker;
        worker.removeCallbacks(mConnect);
        worker.post(new Runnable() {
            @Override
            public void run() {
                disconnectLocked();
                thread.quit();
            }
        });
        mWorker = null;
        mThread = null;
    }

    // ------------------------------------------------------------------ worker thread

    private void connectLocked() {
        if (!mRunning || mClient != null) {
            return;
        }
        IBinder host = resolveService();
        if (host == null) {
            Handler worker = mWorker;
            if (worker != null && SystemClock.uptimeMillis() < mDeadline) {
                worker.postDelayed(mConnect, CONNECT_RETRY_MS);
            } else if (!sMissingLogged) {
                sMissingLogged = true;
                Log.i(TAG, "no " + SERVICE_TBOX + " service, degrade (signal stays 0,0 / sim key)");
            }
            return;
        }
        IBinder client = getClient(host);
        if (client == null || !client.isBinderAlive()) {
            Log.w(TAG, "TboxServiceHost connected, but TboxServiceClient missing");
            Handler worker = mWorker;
            if (worker != null && SystemClock.uptimeMillis() < mDeadline) {
                worker.postDelayed(mConnect, CONNECT_RETRY_MS);
            }
            return;
        }
        mHost = host;
        mClient = client;
        mConnected = true;
        try {
            mDeath = new IBinder.DeathRecipient() {
                @Override
                public void binderDied() {
                    Handler worker = mWorker;
                    if (worker != null) {
                        worker.post(new Runnable() {
                            @Override
                            public void run() {
                                onDiedLocked();
                            }
                        });
                    }
                }
            };
            client.linkToDeath(mDeath, 0);
        } catch (Throwable t) {
            Log.w(TAG, "linkToDeath failed: " + t);
        }
        mRegistered = sendBinder(TX_REGISTER_CALLBACK, mCallback, "registerCallBack");
        Log.i(TAG, "coagent.tbox connected, callback registered=" + mRegistered);
        // Initial values, same three requests as S311SignalImpl's constructor.
        sendBinder(TX_GET_MOBILE_STATE, mNetCallbacks[KIND_MOBILE_STATE], "getMobileState");
        sendBinder(TX_GET_WAN_INFO, mNetCallbacks[KIND_WAN], "getWanInfo");
        sendBinder(TX_GET_MOBILE_NETWORK_STATE, mNetCallbacks[KIND_MOBILE_NET], "getMobileNetworkState");
    }

    private void onDiedLocked() {
        Log.w(TAG, "coagent.tbox died");
        mClient = null;
        mConnected = false;
        mHost = null;
        mRegistered = false;
        mDeath = null;
        if (mRunning && !mReconnectUsed) {
            mReconnectUsed = true;
            mDeadline = SystemClock.uptimeMillis() + CONNECT_TIMEOUT_MS;
            Handler worker = mWorker;
            if (worker != null) {
                worker.postDelayed(mConnect, CONNECT_RETRY_MS);
            }
        }
    }

    private void disconnectLocked() {
        IBinder client = mClient;
        if (client != null) {
            if (mRegistered) {
                sendBinder(TX_UNREGISTER_CALLBACK, mCallback, "unregisterCallBack");
            }
            if (mDeath != null) {
                try {
                    client.unlinkToDeath(mDeath, 0);
                } catch (Throwable ignored) {
                    // already dead
                }
            }
        }
        mClient = null;
        mConnected = false;
        mHost = null;
        mRegistered = false;
        mDeath = null;
    }

    private boolean sendBinder(int code, IBinder arg, String what) {
        IBinder client = mClient;
        if (client == null) {
            return false;
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(CLIENT_DESCRIPTOR);
            data.writeStrongBinder(arg);
            client.transact(code, data, reply, 0);
            reply.readException();
            return true;
        } catch (Throwable t) {
            Log.w(TAG, what + " tx" + code + " failed: " + t);
            return false;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private static IBinder getClient(IBinder host) {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(HOST_DESCRIPTOR);
            host.transact(TX_GET_CLIENT, data, reply, 0);
            reply.readException();
            return reply.readStrongBinder();
        } catch (Throwable t) {
            Log.w(TAG, "getTboxServiceClient tx1 failed: " + t);
            return null;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    /** {@code checkService} does not block (getService retries for ~5s natively). */
    private static IBinder resolveService() {
        return com.android.systemui.core.ipc.HiddenApiBridge.checkService(SERVICE_TBOX);
    }

    private void post(Runnable r) {
        Handler worker = mWorker;
        if (worker != null) {
            worker.post(r);
        }
    }

    private void publish(final int type, final int level) {
        mMain.post(new Runnable() {
            @Override
            public void run() {
                if (mRunning) {
                    mListener.onSignal(type, level);
                }
            }
        });
    }

    // ------------------------------------------------------------------ S311SignalImpl semantics

    /** mTboxChangedListener.onTboxMobileSignalChanged. */
    private void onSignalChangedLocked(int type, int level, int value) {
        Log.d(TAG, "onTboxMobileSignalChanged type=" + type + " level=" + level + " value=" + value
                + " open=" + mOpen);
        mCurType = type;
        mCurLevel = level;
        if (mOpen) {
            publish(type, level);
        }
        sendBinder(TX_GET_MOBILE_STATE, mNetCallbacks[KIND_MOBILE_STATE], "getMobileState");
    }

    /** mTboxChangedListener.onTboxMobileSwitchStateChanged. */
    private void onSwitchChangedLocked(int status) {
        Log.d(TAG, "onTboxMobileSwitchStateChanged status=" + status);
        if (status == 2) {
            mOpen = false;
            publish(-1, 4);
        } else if (status == 1) {
            mOpen = true;
            publish(3, 4);
        }
    }

    private void onNetFinishLocked(int kind, int e, String result) {
        Log.d(TAG, "onFinsh kind=" + kind + " e=" + e + " result=" + result);
        switch (kind) {
            case KIND_WAN: // mNetCallbackListener.onCompleted(type, level)
                if (mOpen) {
                    int level = 0;
                    try {
                        level = Integer.parseInt(result == null ? "" : result.trim());
                    } catch (NumberFormatException ignored) {
                        // factory keeps 0
                    }
                    publish(e, level);
                }
                break;
            case KIND_MOBILE_STATE: // mMobileStateCallbackListener.onCompleted
                if (e == 0) {
                    mOpen = false;
                    publish(-1, 4);
                } else {
                    mOpen = true;
                    publish(mCurType, mCurLevel);
                }
                break;
            case KIND_MOBILE_NET: // mMobileNetCallbackListener.onCompleted
                if (e == 1) {
                    mOpen = true;
                } else if (e == 2) {
                    mOpen = false;
                    publish(-1, 4);
                }
                break;
            default:
                break;
        }
    }

    private void onNetFailLocked(int kind, int e, String response) {
        Log.d(TAG, "onFail kind=" + kind + " e=" + e + " response=" + response);
        if (kind == KIND_MOBILE_STATE) {
            mOpen = false;
        }
        publish(-1, 0);
    }

    // ------------------------------------------------------------------ binder stubs

    /** ITboxCallBackInterface.Stub: only tx2 / tx4 matter, every other notify is acked. */
    private final class TboxCallback extends Binder {
        TboxCallback() {
            attachInterface(null, CALLBACK_DESCRIPTOR);
        }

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
                data.enforceInterface(CALLBACK_DESCRIPTOR);
                if (code == CB_SIGNAL_CHANGED) {
                    final int type = data.readInt();
                    final int level = data.readInt();
                    final int value = data.readInt();
                    post(new Runnable() {
                        @Override
                        public void run() {
                            onSignalChangedLocked(type, level, value);
                        }
                    });
                } else if (code == CB_SWITCH_CHANGED) {
                    final int status = data.readInt();
                    post(new Runnable() {
                        @Override
                        public void run() {
                            onSwitchChangedLocked(status);
                        }
                    });
                }
            } catch (Throwable t) {
                Log.w(TAG, "tbox callback tx" + code + " failed: " + t);
            }
            if (reply != null) {
                reply.writeNoException();
            }
            return true;
        }
    }

    /** INetworkSettingCallBackInterface.Stub: tx1 onFinsh(int, String), tx2 onFail(int, String). */
    private final class NetCallback extends Binder {
        private final int mKind;

        NetCallback(int kind) {
            mKind = kind;
            attachInterface(null, NET_CALLBACK_DESCRIPTOR);
        }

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
                data.enforceInterface(NET_CALLBACK_DESCRIPTOR);
                final int e = data.readInt();
                final String s = data.readString();
                if (code == NET_ON_FINISH) {
                    post(new Runnable() {
                        @Override
                        public void run() {
                            onNetFinishLocked(mKind, e, s);
                        }
                    });
                } else if (code == NET_ON_FAIL) {
                    post(new Runnable() {
                        @Override
                        public void run() {
                            onNetFailLocked(mKind, e, s);
                        }
                    });
                }
            } catch (Throwable t) {
                Log.w(TAG, "net callback tx" + code + " failed: " + t);
            }
            if (reply != null) {
                reply.writeNoException();
            }
            return true;
        }
    }
}
