package com.android.systemui.statusbar;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.wifi.WifiManager;
import android.provider.Settings;
import android.telephony.PhoneStateListener;
import android.telephony.SignalStrength;
import android.telephony.TelephonyManager;
import android.util.AttributeSet;
import android.util.Log;
import android.widget.ImageView;
import android.widget.LinearLayout;

import com.android.systemui.R;

/**
 * Wi-Fi / mobile signal cluster in the status bar.
 *
 * <p>P1 implements the data binding the factory performs through
 * {@code NetworkController}: Wi-Fi RSSI buckets, mobile signal buckets (GSM ASU), and the
 * airplane-mode icon. Carrier text and data-activity arrows follow in a later pass.
 */
public class SignalClusterView extends LinearLayout {
    private static final String TAG = "CarDeck.SignalCluster";

    private ImageView mWifiSignal;
    private ImageView mMobileSignal;
    private ImageView mAirplane;

    private WifiManager mWifiManager;
    private TelephonyManager mTelephonyManager;
    private boolean mAttached;
    private int mMobileLevel = -1;
    private boolean mAirplaneMode;
    private int mWifiState = WifiManager.WIFI_STATE_UNKNOWN;
    private int mLastWifiRes = -1;
    private int mLastMobileRes = -1;
    private boolean mLastWifiVisible;
    private boolean mLastMobileVisible;
    private boolean mLastAirplaneVisible;
    private boolean mAirplaneIconApplied;

    private final BroadcastReceiver mReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null) {
                refresh();
                return;
            }
            String action = intent.getAction();
            if (WifiManager.RSSI_CHANGED_ACTION.equals(action)) {
                int rssi = intent.getIntExtra(WifiManager.EXTRA_NEW_RSSI, -200);
                if (mWifiState == WifiManager.WIFI_STATE_ENABLED
                        || mWifiState == WifiManager.WIFI_STATE_ENABLING) {
                    applyWifiRssi(rssi);
                } else {
                    applyWifi();
                }
            } else if (WifiManager.WIFI_STATE_CHANGED_ACTION.equals(action)) {
                mWifiState = intent.getIntExtra(WifiManager.EXTRA_WIFI_STATE,
                        WifiManager.WIFI_STATE_UNKNOWN);
                applyWifi();
            } else if (Intent.ACTION_AIRPLANE_MODE_CHANGED.equals(action)) {
                mAirplaneMode = intent.getBooleanExtra("state", readAirplaneMode());
                applyAirplane();
                applyWifi();
                applyMobile();
            } else {
                refresh();
            }
        }
    };

    private final PhoneStateListener mPhoneListener = new PhoneStateListener() {
        @Override
        public void onSignalStrengthsChanged(SignalStrength signalStrength) {
            mMobileLevel = gsmLevel(signalStrength);
            applyMobile();
        }
    };

    public SignalClusterView(Context context) {
        this(context, null);
    }

    public SignalClusterView(Context context, AttributeSet attrs) {
        super(context, attrs);
        setOrientation(HORIZONTAL);
    }

    @Override
    protected void onFinishInflate() {
        super.onFinishInflate();
        mWifiSignal = (ImageView) findViewById(R.id.wifi_signal);
        mMobileSignal = (ImageView) findViewById(R.id.mobile_signal);
        mAirplane = (ImageView) findViewById(R.id.airplane);
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (mAttached) {
            return;
        }
        mAttached = true;
        Context context = getContext();
        try {
            mWifiManager = (WifiManager) context.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            mTelephonyManager = (TelephonyManager) context.getSystemService(Context.TELEPHONY_SERVICE);
        } catch (Throwable t) {
            Log.w(TAG, "system services unavailable: " + t);
        }
        IntentFilter filter = new IntentFilter();
        filter.addAction(WifiManager.RSSI_CHANGED_ACTION);
        filter.addAction(WifiManager.WIFI_STATE_CHANGED_ACTION);
        filter.addAction(Intent.ACTION_AIRPLANE_MODE_CHANGED);
        context.registerReceiver(mReceiver, filter);
        if (mTelephonyManager != null) {
            try {
                mTelephonyManager.listen(mPhoneListener, PhoneStateListener.LISTEN_SIGNAL_STRENGTHS);
            } catch (Throwable t) {
                Log.w(TAG, "listen signal strengths failed: " + t);
            }
        }
        refresh();
    }

    @Override
    protected void onDetachedFromWindow() {
        if (mAttached) {
            com.android.systemui.core.perf.MainThreadAndObservers.unregisterReceiverSafe(
                    getContext(), mReceiver);
            if (mTelephonyManager != null) {
                try {
                    mTelephonyManager.listen(mPhoneListener, PhoneStateListener.LISTEN_NONE);
                } catch (Throwable ignored) {
                    // ignore
                }
            }
            mAttached = false;
        }
        super.onDetachedFromWindow();
    }

    private void refresh() {
        mAirplaneMode = readAirplaneMode();
        applyAirplane();
        applyWifi();
        applyMobile();
    }

    private void applyAirplane() {
        if (mAirplane == null) {
            return;
        }
        if (mLastAirplaneVisible != mAirplaneMode || !mAirplaneIconApplied) {
            mLastAirplaneVisible = mAirplaneMode;
            mAirplane.setVisibility(mAirplaneMode ? VISIBLE : GONE);
            if (mAirplaneMode && !mAirplaneIconApplied) {
                mAirplane.setImageResource(R.drawable.stat_sys_signal_flightmode);
                mAirplaneIconApplied = true;
            }
        }
    }

    private boolean readAirplaneMode() {
        try {
            return Settings.Global.getInt(getContext().getContentResolver(),
                    Settings.Global.AIRPLANE_MODE_ON, 0) != 0;
        } catch (Throwable t) {
            return false;
        }
    }

    private void applyWifi() {
        if (mWifiSignal == null) {
            return;
        }
        if (mWifiManager == null || mAirplaneMode) {
            setWifiVisible(false);
            return;
        }
        int state = mWifiState;
        if (state == WifiManager.WIFI_STATE_UNKNOWN) {
            try {
                state = mWifiManager.getWifiState();
                mWifiState = state;
            } catch (Throwable t) {
                setWifiVisible(false);
                return;
            }
        }
        if (state != WifiManager.WIFI_STATE_ENABLED && state != WifiManager.WIFI_STATE_ENABLING) {
            setWifiVisible(false);
            return;
        }
        int rssi;
        try {
            android.net.wifi.WifiInfo info = mWifiManager.getConnectionInfo();
            if (info == null) {
                setWifiVisible(false);
                return;
            }
            rssi = info.getRssi();
        } catch (Throwable t) {
            setWifiVisible(false);
            return;
        }
        applyWifiRssi(rssi);
    }

    private void applyWifiRssi(int rssi) {
        if (mWifiSignal == null || mAirplaneMode) {
            setWifiVisible(false);
            return;
        }
        int level = WifiManager.calculateSignalLevel(rssi, 5);
        int resId = wifiIcon(level);
        if (mLastWifiRes != resId) {
            mLastWifiRes = resId;
            mWifiSignal.setImageResource(resId);
        }
        setWifiVisible(true);
    }

    private void applyMobile() {
        if (mMobileSignal == null) {
            return;
        }
        if (mAirplaneMode) {
            if (mLastMobileVisible || mMobileSignal.getVisibility() != GONE) {
                mLastMobileVisible = false;
                mMobileSignal.setVisibility(GONE);
            }
            return;
        }
        int resId = mMobileLevel < 0
                ? R.drawable.stat_sys_signal_null
                : mobileIcon(mMobileLevel);
        if (mLastMobileRes != resId) {
            mLastMobileRes = resId;
            mMobileSignal.setImageResource(resId);
        }
        if (!mLastMobileVisible || mMobileSignal.getVisibility() != VISIBLE) {
            mLastMobileVisible = true;
            mMobileSignal.setVisibility(VISIBLE);
        }
    }

    private void setWifiVisible(boolean visible) {
        if (mWifiSignal != null && (mLastWifiVisible != visible
                || mWifiSignal.getVisibility() != (visible ? VISIBLE : GONE))) {
            mLastWifiVisible = visible;
            mWifiSignal.setVisibility(visible ? VISIBLE : GONE);
        }
    }

    private static int wifiIcon(int level) {
        switch (level) {
            case 0:
                return R.drawable.stat_sys_wifi_signal_0;
            case 1:
                return R.drawable.stat_sys_wifi_signal_1_fully;
            case 2:
                return R.drawable.stat_sys_wifi_signal_2_fully;
            case 3:
                return R.drawable.stat_sys_wifi_signal_3_fully;
            default:
                return R.drawable.stat_sys_wifi_signal_4_fully;
        }
    }

    private static int mobileIcon(int level) {
        switch (level) {
            case 0:
                return R.drawable.stat_sys_signal_0;
            case 1:
                return R.drawable.stat_sys_signal_1_fully;
            case 2:
                return R.drawable.stat_sys_signal_2_fully;
            case 3:
                return R.drawable.stat_sys_signal_3_fully;
            default:
                return R.drawable.stat_sys_signal_4_fully;
        }
    }

    /** GSM ASU (0..31) mapped to the five factory buckets; -1 when unknown. */
    private static int gsmLevel(SignalStrength strength) {
        if (strength == null) {
            return -1;
        }
        int asu = strength.getGsmSignalStrength();
        if (asu == 99 || asu < 0) {
            return -1;
        }
        if (asu <= 2) return 0;
        if (asu <= 6) return 1;
        if (asu <= 10) return 2;
        if (asu <= 14) return 3;
        return 4;
    }
}

