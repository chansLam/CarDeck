package com.android.systemui.car;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothHeadset;
import android.bluetooth.BluetoothProfile;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.media.AudioManager;
import android.net.wifi.WifiManager;
import android.os.Handler;
import android.os.Looper;
import android.telephony.TelephonyManager;
import android.util.Log;

import com.android.systemui.carplay.compat.BluetoothCompat;
import com.android.systemui.perf.CarDeckBgPool;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executor;

/**
 * Shared view of the head-unit state the desktop top-right cluster and the SystemUI bars both
 * read: Wi-Fi, Bluetooth, mute, SIM and the car-only USB/DVR signals. One broadcast registration
 * per process instead of one per widget, and one definition of "what counts as connected".
 */
public final class CarStateHub {

    private static final String TAG = "CarDeck.CarState";
    private static final String ACTION_RINGER_MODE_CHANGED = "android.media.RINGER_MODE_CHANGED";
    private static final Executor IO_EXECUTOR = CarDeckBgPool.newSerialExecutor();

    public interface Listener {
        void onCarStateChanged();
    }

    private static CarStateHub sInstance;

    private final Context mAppContext;
    private final Handler mMain = com.android.systemui.core.perf.MainThreadAndObservers.mainHandler();
    private final List<Listener> mListeners = new ArrayList<>();

    private boolean mReceiverRegistered;
    private int mOwners;
    private volatile boolean mRefreshInFlight;
    private volatile boolean mRefreshPending;
    private volatile boolean mWifiEnabled;
    private volatile boolean mWifiConnected;
    private volatile boolean mBtAvailable;
    private volatile boolean mBtEnabled;
    private volatile boolean mBtConnected;
    private volatile boolean mMuted;
    private volatile boolean mSimAbsent;
    private volatile boolean mUsbAttached;
    private volatile boolean mDvrRecording;

    private final BroadcastReceiver mReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            refreshAsync();
        }
    };

    public static synchronized CarStateHub get(Context context) {
        if (sInstance == null) {
            Context app = context.getApplicationContext();
            sInstance = new CarStateHub(app != null ? app : context);
        }
        return sInstance;
    }

    private CarStateHub(Context appContext) {
        mAppContext = appContext;
    }

    // ---- observe --------------------------------------------------------------------------

    /** Starts the single shared broadcast registration; call from the owner's resume path. */
    public void start() {
        mOwners++;
        if (!mReceiverRegistered) {
            IntentFilter filter = new IntentFilter();
            filter.addAction(WifiManager.WIFI_STATE_CHANGED_ACTION);
            filter.addAction(WifiManager.NETWORK_STATE_CHANGED_ACTION);
            filter.addAction(BluetoothAdapter.ACTION_STATE_CHANGED);
            filter.addAction(BluetoothAdapter.ACTION_CONNECTION_STATE_CHANGED);
            filter.addAction(BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED);
            filter.addAction(ACTION_RINGER_MODE_CHANGED);
            mReceiverRegistered = com.android.systemui.core.perf.MainThreadAndObservers
                    .registerReceiverSafe(mAppContext, mReceiver, filter);
        }
        refreshAsync();
    }

    /** Drops the registration once no owner needs it (owner count is tracked by callers). */
    public void stop() {
        mOwners = Math.max(0, mOwners - 1);
        if (mOwners > 0 || !mReceiverRegistered) {
            return;
        }
        com.android.systemui.core.perf.MainThreadAndObservers
                .unregisterReceiverSafe(mAppContext, mReceiver);
        mReceiverRegistered = false;
    }

    public void addListener(Listener listener) {
        if (listener != null && !mListeners.contains(listener)) {
            mListeners.add(listener);
        }
    }

    public void removeListener(Listener listener) {
        mListeners.remove(listener);
    }

    public void refresh() {
        refreshAsync();
    }

    /** Reads Wi-Fi/BT/Audio/Telephony Binder state off the main thread, then notifies listeners. */
    public void refreshAsync() {
        if (mRefreshInFlight) {
            mRefreshPending = true;
            return;
        }
        mRefreshInFlight = true;
        mRefreshPending = false;
        try {
            IO_EXECUTOR.execute(new Runnable() {
                @Override
                public void run() {
                    boolean rerun;
                    try {
                        readState();
                    } finally {
                        rerun = mRefreshPending;
                        mRefreshPending = false;
                        mRefreshInFlight = false;
                    }
                    notifyListeners();
                    if (rerun) {
                        refreshAsync();
                    }
                }
            });
        } catch (Throwable t) {
            mRefreshInFlight = false;
            mRefreshPending = false;
        }
    }

    private void notifyListeners() {
        mMain.post(new Runnable() {
            @Override
            public void run() {
                List<Listener> copy = new ArrayList<>(mListeners);
                for (Listener listener : copy) {
                    try {
                        listener.onCarStateChanged();
                    } catch (Throwable t) {
                        Log.w(TAG, "listener failed: " + t);
                    }
                }
            }
        });
    }

    // ---- reads ----------------------------------------------------------------------------

    // KitKat uses manifest BLUETOOTH and BLUETOOTH_ADMIN for these adapter calls.
    @android.annotation.SuppressLint("MissingPermission")
    private void readState() {
        try {
            WifiManager wifi = (WifiManager) mAppContext.getSystemService(Context.WIFI_SERVICE);
            mWifiEnabled = wifi != null && wifi.isWifiEnabled();
            mWifiConnected = mWifiEnabled && wifi.getConnectionInfo() != null
                    && wifi.getConnectionInfo().getNetworkId() >= 0;
        } catch (Throwable t) {
            mWifiEnabled = false;
            mWifiConnected = false;
        }
        try {
            BluetoothAdapter adapter = BluetoothCompat.INSTANCE.getAdapter(mAppContext);
            mBtAvailable = adapter != null;
            mBtEnabled = adapter != null && adapter.isEnabled();
            // Factory BtPhoneManager: hfp state 2 == connected; HEADSET profile is the HFP AG side.
            mBtConnected = mBtEnabled && adapter.getProfileConnectionState(BluetoothProfile.HEADSET)
                    == BluetoothAdapter.STATE_CONNECTED;
        } catch (Throwable t) {
            mBtAvailable = false;
            mBtEnabled = false;
            mBtConnected = false;
        }
        try {
            AudioManager audio = (AudioManager) mAppContext.getSystemService(Context.AUDIO_SERVICE);
            mMuted = audio != null && audio.getRingerMode() == AudioManager.RINGER_MODE_SILENT;
        } catch (Throwable t) {
            mMuted = false;
        }
        try {
            TelephonyManager telephony =
                    (TelephonyManager) mAppContext.getSystemService(Context.TELEPHONY_SERVICE);
            mSimAbsent = telephony == null
                    || telephony.getSimState() == TelephonyManager.SIM_STATE_ABSENT;
        } catch (Throwable t) {
            mSimAbsent = true;
        }
    }

    public boolean isWifiEnabled() {
        return mWifiEnabled;
    }

    public boolean isWifiConnected() {
        return mWifiConnected;
    }

    public boolean isBluetoothAvailable() {
        return mBtAvailable;
    }

    public boolean isBluetoothEnabled() {
        return mBtEnabled;
    }

    /** Bluetooth powered on and a hands-free (HFP) device connected. */
    public boolean isBluetoothConnected() {
        return mBtConnected;
    }

    public boolean isMuted() {
        return mMuted;
    }

    public boolean isSimAbsent() {
        return mSimAbsent;
    }

    public boolean isUsbAttached() {
        return mUsbAttached;
    }

    public boolean isDvrRecording() {
        return mDvrRecording;
    }

    // ---- writes ---------------------------------------------------------------------------

    public void setWifiEnabled(boolean enabled) {
        try {
            WifiManager wifi = (WifiManager) mAppContext.getSystemService(Context.WIFI_SERVICE);
            if (wifi != null) {
                wifi.setWifiEnabled(enabled);
            }
        } catch (Throwable t) {
            Log.w(TAG, "setWifiEnabled failed: " + t);
        }
    }

    @android.annotation.SuppressLint("MissingPermission")
    public void setBluetoothEnabled(boolean enabled) {
        try {
            BluetoothAdapter adapter = BluetoothCompat.INSTANCE.getAdapter(mAppContext);
            if (adapter == null) {
                return;
            }
            if (enabled) {
                adapter.enable();
            } else {
                adapter.disable();
            }
        } catch (Throwable t) {
            Log.w(TAG, "setBluetoothEnabled failed: " + t);
        }
    }

    /** Fed by the USB service bridge when the head unit reports a stick. */
    public void setUsbAttached(boolean attached) {
        if (mUsbAttached != attached) {
            mUsbAttached = attached;
            notifyListeners();
        }
    }

    /** Fed by the DVR service bridge when recording starts/stops. */
    public void setDvrRecording(boolean recording) {
        if (mDvrRecording != recording) {
            mDvrRecording = recording;
            notifyListeners();
        }
    }
}
