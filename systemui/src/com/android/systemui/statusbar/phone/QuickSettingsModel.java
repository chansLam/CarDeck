package com.android.systemui.statusbar.phone;


import android.bluetooth.BluetoothAdapter;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.media.AudioManager;
import android.net.wifi.WifiManager;
import android.os.BatteryManager;
import android.provider.Settings;
import android.telephony.TelephonyManager;
import android.util.Log;

import com.android.systemui.R;
import com.android.systemui.car.CarStateHub;
import com.android.systemui.perf.CarDeckBgPool;



/**
 * Data layer for the quick settings grid (factory {@code QuickSettingsModel}).
 *
 * <p>P3 registers the tiles the factory exposes — Wi-Fi, Bluetooth, airplane, battery,
 * brightness, IME, media, alarm, user — and binds live state for Wi-Fi / Bluetooth /
 * airplane / battery / alarm. Brightness uses the slider added in the next pass; its tile
 * currently opens the display settings page.
 */
public class QuickSettingsModel {
    private static final String TAG = "CarDeck.QuickSettings";

    private final Context mContext;
    private final QuickSettingsContainerView mContainer;
    private final TelephonyManager mTelephonyManager;
    private boolean mAttached;

    private QuickSettingsBasicTile mWifiTile;
    private QuickSettingsBasicTile mBluetoothTile;
    private QuickSettingsBasicTile mAirplaneTile;
    private QuickSettingsBasicTile mBatteryTile;
    private QuickSettingsBasicTile mBrightnessTile;
    private QuickSettingsBasicTile mImeTile;
    private QuickSettingsBasicTile mMediaTile;
    private QuickSettingsBasicTile mAlarmTile;
    private QuickSettingsBasicTile mUserTile;

    private int mBatteryLevel = -1;
    private boolean mBatteryCharging;

    private final BroadcastReceiver mReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null) {
                refresh();
                return;
            }
            String action = intent.getAction();
            if (Intent.ACTION_BATTERY_CHANGED.equals(action)) {
                applyBatteryIntent(intent);
                updateBattery();
            } else if (WifiManager.WIFI_STATE_CHANGED_ACTION.equals(action)) {
                updateWifi(true);
            } else if (BluetoothAdapter.ACTION_STATE_CHANGED.equals(action)) {
                updateBluetooth(true);
            } else if (Intent.ACTION_AIRPLANE_MODE_CHANGED.equals(action)) {
                updateAirplane();
                updateNetwork();
            } else if (Intent.ACTION_TIME_TICK.equals(action)) {
                updateAlarm();
            } else {
                refresh();
            }
        }
    };

    public QuickSettingsModel(Context context, QuickSettingsContainerView container) {
        mContext = context;
        mContainer = container;
        mTelephonyManager = (TelephonyManager) context.getSystemService(Context.TELEPHONY_SERVICE);
        buildTiles();
    }

    private void buildTiles() {
        mWifiTile = addTile("Wi-Fi", R.drawable.stat_sys_wifi_signal_4_fully);
        mBluetoothTile = addTile("蓝牙", R.drawable.ic_qs_bluetooth_off);
        mAirplaneTile = addTile("飞行模式", R.drawable.ic_qs_airplane_off);
        mBatteryTile = addTile("电量", R.drawable.ic_qs_settings);
        mBrightnessTile = addTile("亮度", R.drawable.ic_qs_brightness_auto_off);
        mImeTile = addTile("输入法", R.drawable.ic_qs_ime);
        mMediaTile = addTile("媒体", R.drawable.ic_qs_settings);
        mAlarmTile = addTile("闹钟", R.drawable.ic_qs_alarm_on);
        mUserTile = addTile("用户", R.drawable.ic_qs_default_user);

        mWifiTile.setOnClickListener(new android.view.View.OnClickListener() {
            @Override
            public void onClick(android.view.View v) {
                toggleWifi();
            }
        });
        mBluetoothTile.setOnClickListener(new android.view.View.OnClickListener() {
            @Override
            public void onClick(android.view.View v) {
                toggleBluetooth();
            }
        });
        mAirplaneTile.setOnClickListener(new android.view.View.OnClickListener() {
            @Override
            public void onClick(android.view.View v) {
                toggleAirplane();
            }
        });
        mBrightnessTile.setTileClickIntent(new Intent(Settings.ACTION_DISPLAY_SETTINGS));
        mImeTile.setTileClickIntent(new Intent(Settings.ACTION_INPUT_METHOD_SETTINGS));
        mUserTile.setTileClickIntent(new Intent(Settings.ACTION_SECURITY_SETTINGS));
        mMediaTile.setTileClickIntent(new Intent(Settings.ACTION_SOUND_SETTINGS));
    }

    private QuickSettingsBasicTile addTile(String label, int iconRes) {
        QuickSettingsBasicTile tile = QuickSettingsBasicTile.create(mContext);
        tile.setLabel(label);
        tile.setImageResource(iconRes);
        tile.applyTileState(false, com.android.systemui.ui.CarDeckTheme.current(mContext));
        mContainer.addView(tile);
        return tile;
    }

    public void attach() {
        if (mAttached) {
            return;
        }
        mAttached = true;
        IntentFilter filter = new IntentFilter();
        filter.addAction(WifiManager.WIFI_STATE_CHANGED_ACTION);
        filter.addAction(BluetoothAdapter.ACTION_STATE_CHANGED);
        filter.addAction(Intent.ACTION_AIRPLANE_MODE_CHANGED);
        filter.addAction(Intent.ACTION_BATTERY_CHANGED);
        filter.addAction(Intent.ACTION_TIME_TICK);
        Intent sticky = mContext.registerReceiver(mReceiver, filter);
        if (sticky != null) {
            applyBatteryIntent(sticky);
        }
        refresh();
    }

    public void detach() {
        if (!mAttached) {
            return;
        }
        mAttached = false;
        com.android.systemui.core.perf.MainThreadAndObservers.unregisterReceiverSafe(
                mContext, mReceiver);
    }

    public void refresh() {
        CarStateHub.get(mContext).refresh();
        com.android.systemui.ui.CarDeckTheme.Palette palette =
                com.android.systemui.ui.CarDeckTheme.current(mContext);
        if (mBatteryTile != null) mBatteryTile.applyTileState(mBatteryCharging, palette);
        if (mBrightnessTile != null) mBrightnessTile.applyTileState(false, palette);
        if (mImeTile != null) mImeTile.applyTileState(false, palette);
        if (mMediaTile != null) mMediaTile.applyTileState(false, palette);
        if (mAlarmTile != null) mAlarmTile.applyTileState(false, palette);
        if (mUserTile != null) mUserTile.applyTileState(false, palette);
        updateWifi(false);
        updateBluetooth(false);
        updateAirplane();
        updateBattery();
        updateAlarm();
        updateNetwork();
    }

    private void updateWifi(boolean refreshHub) {
        CarStateHub hub = CarStateHub.get(mContext);
        if (refreshHub) {
            hub.refresh();
        }
        boolean on = hub.isWifiEnabled();
        mWifiTile.setImageResource(on
                ? R.drawable.stat_sys_wifi_signal_4_fully
                : R.drawable.stat_sys_wifi_signal_null);
        mWifiTile.setLabel(on ? "Wi-Fi 开" : "Wi-Fi 关");
        mWifiTile.applyTileState(on, com.android.systemui.ui.CarDeckTheme.current(mContext));
    }

    private void toggleWifi() {
        CarStateHub hub = CarStateHub.get(mContext);
        hub.refresh();
        hub.setWifiEnabled(!hub.isWifiEnabled());
    }

    private void updateBluetooth(boolean refreshHub) {
        CarStateHub hub = CarStateHub.get(mContext);
        if (refreshHub) {
            hub.refresh();
        }
        if (!hub.isBluetoothAvailable()) {
            mBluetoothTile.setLabel("蓝牙不可用");
            mBluetoothTile.applyTileState(false, com.android.systemui.ui.CarDeckTheme.current(mContext));
            return;
        }
        boolean on = hub.isBluetoothEnabled();
        mBluetoothTile.setImageResource(on
                ? R.drawable.ic_qs_bluetooth_on
                : R.drawable.ic_qs_bluetooth_off);
        mBluetoothTile.setLabel(on ? "蓝牙 开" : "蓝牙 关");
        mBluetoothTile.applyTileState(on, com.android.systemui.ui.CarDeckTheme.current(mContext));
    }

    private void toggleBluetooth() {
        CarStateHub hub = CarStateHub.get(mContext);
        hub.refresh();
        if (!hub.isBluetoothAvailable()) {
            return;
        }
        hub.setBluetoothEnabled(!hub.isBluetoothEnabled());
    }

    private void updateAirplane() {
        boolean on = readAirplane();
        mAirplaneTile.setImageResource(on
                ? R.drawable.ic_qs_airplane_on
                : R.drawable.ic_qs_airplane_off);
        mAirplaneTile.setLabel(on ? "飞行模式 开" : "飞行模式 关");
        mAirplaneTile.applyTileState(on, com.android.systemui.ui.CarDeckTheme.current(mContext));
    }

    private boolean readAirplane() {
        try {
            return Settings.Global.getInt(mContext.getContentResolver(),
                    Settings.Global.AIRPLANE_MODE_ON, 0) != 0;
        } catch (Throwable t) {
            return false;
        }
    }

    private void toggleAirplane() {
        final boolean on = !readAirplane();
        final Context appCtx = mContext.getApplicationContext() != null
                ? mContext.getApplicationContext() : mContext;
        CarDeckBgPool.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    Settings.Global.putInt(appCtx.getContentResolver(),
                            Settings.Global.AIRPLANE_MODE_ON, on ? 1 : 0);
                    appCtx.sendBroadcast(new Intent(Intent.ACTION_AIRPLANE_MODE_CHANGED)
                            .putExtra("state", on));
                } catch (Throwable t) {
                    Log.w(TAG, "toggle airplane failed: " + t);
                }
            }
        });
    }

    /** API 19 path: BatteryManager.BATTERY_PROPERTY_CAPACITY only exists from API 21. */
    private void applyBatteryIntent(Intent intent) {
        int level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
        int scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
        if (level >= 0 && scale > 0) {
            mBatteryLevel = (int) (level * 100f / scale);
        }
        int status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
        mBatteryCharging = status == BatteryManager.BATTERY_STATUS_CHARGING
                || status == BatteryManager.BATTERY_STATUS_FULL;
    }

    private void updateBattery() {
        if (mBatteryLevel >= 0) {
            mBatteryTile.setLabel("电量 " + mBatteryLevel + "%" + (mBatteryCharging ? " ⚡" : ""));
        }
    }

    private void updateAlarm() {
        String next = null;
        try {
            next = Settings.System.getString(mContext.getContentResolver(),
                    Settings.System.NEXT_ALARM_FORMATTED);
        } catch (Throwable t) {
            // provider unavailable
        }
        mAlarmTile.setLabel(next == null || next.length() == 0 ? "无闹钟" : next);
    }

    private void updateNetwork() {
        if (mTelephonyManager == null) {
            return;
        }
        try {
            String operator = mTelephonyManager.getNetworkOperatorName();
            if (operator != null && operator.length() > 0 && mUserTile != null) {
                mUserTile.setLabel(operator);
            }
        } catch (Throwable t) {
            Log.w(TAG, "operator failed: " + t);
        }
    }

    /** Exposed for the brightness slider pass. */
    public QuickSettingsBasicTile getBrightnessTile() {
        return mBrightnessTile;
    }
}
