package com.android.systemui.usb;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Bundle;
import android.os.IBinder;
import android.util.Log;
import android.widget.CheckBox;

import com.android.systemui.R;
import com.android.systemui.core.ipc.HiddenApiBridge;

/**
 * ADB 密钥授权弹窗，行为对齐 AOSP API 19 的 {@code UsbDebuggingActivity}：
 * 展示框架传入的 {@code fingerprints}（而不是原始 {@code key}），提供“一律允许”复选框，
 * 通过隐藏的 {@code IUsbManager.allowUsbDebugging/denyUsbDebugging} 回传结果，
 * 并在 USB 断开时自动关闭。
 */
public class UsbDebuggingActivity extends Activity {
    private static final String TAG = "CarDeck.UsbDebugging";
    private static final String ACTION_USB_STATE = "android.hardware.usb.action.USB_STATE";
    private static final String EXTRA_USB_CONNECTED = "connected";

    private AlertDialog mDialog;
    private CheckBox mAlwaysAllow;
    private String mKey;
    private boolean mHandled;
    private boolean mDestroyed;
    private BroadcastReceiver mDisconnectedReceiver;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setFinishOnTouchOutside(false);

        // 仅 USB 连接（非 adb tcp）时，断开后自动关闭弹窗，与 AOSP API 19 一致。
        if (readAdbTcpPort() == 0) {
            mDisconnectedReceiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    if (intent == null || !ACTION_USB_STATE.equals(intent.getAction())) {
                        return;
                    }
                    if (!intent.getBooleanExtra(EXTRA_USB_CONNECTED, false)) {
                        Log.i(TAG, "USB disconnected, dismiss dialog");
                        finish();
                    }
                }
            };
        }

        Intent intent = getIntent();
        String fingerprints = intent.getStringExtra("fingerprints");
        mKey = intent.getStringExtra("key");
        if (fingerprints == null || mKey == null) {
            Log.w(TAG, "missing fingerprints/key extras");
            finish();
            return;
        }

        mAlwaysAllow = new CheckBox(this);
        mAlwaysAllow.setText(R.string.usb_debugging_always);

        mDialog = new AlertDialog.Builder(this)
                .setTitle(R.string.usb_debugging_title)
                .setMessage(getString(R.string.usb_debugging_message, fingerprints))
                .setView(mAlwaysAllow)
                .setPositiveButton(android.R.string.ok, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        handleChoice(true);
                    }
                })
                .setNegativeButton(android.R.string.cancel, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        handleChoice(false);
                    }
                })
                .setCancelable(true)
                .create();
        mDialog.setCanceledOnTouchOutside(false);
        mDialog.setOnCancelListener(new DialogInterface.OnCancelListener() {
            @Override
            public void onCancel(DialogInterface dialog) {
                if (!mHandled) {
                    mHandled = true;
                    notifyUsbService(false, false);
                }
                if (!isFinishing()) {
                    finish();
                }
            }
        });
        mDialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(DialogInterface dialog) {
                if (!isFinishing() && !mDestroyed) {
                    finish();
                }
            }
        });
        mDialog.show();
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (mDisconnectedReceiver != null) {
            try {
                registerReceiver(mDisconnectedReceiver, new IntentFilter(ACTION_USB_STATE));
            } catch (Throwable t) {
                Log.w(TAG, "register USB state receiver failed: " + t);
            }
        }
    }

    @Override
    protected void onStop() {
        if (mDisconnectedReceiver != null) {
            try {
                unregisterReceiver(mDisconnectedReceiver);
            } catch (Throwable ignored) {
            }
        }
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        mDestroyed = true;
        if (mDialog != null) {
            try {
                if (mDialog.isShowing()) {
                    mDialog.dismiss();
                }
            } catch (Throwable ignored) {
            }
            mDialog = null;
        }
        super.onDestroy();
    }

    private void handleChoice(boolean allow) {
        if (mHandled) {
            return;
        }
        mHandled = true;
        boolean alwaysAllow = allow && mAlwaysAllow != null && mAlwaysAllow.isChecked();
        notifyUsbService(allow, alwaysAllow);
        finish();
    }

    private int readAdbTcpPort() {
        try {
            return Integer.parseInt(HiddenApiBridge.getSystemProperty(
                    "service.adb.tcp.port", "0"));
        } catch (Throwable t) {
            return 0;
        }
    }

    private void notifyUsbService(boolean allow, boolean alwaysAllow) {
        try {
            IBinder binder = HiddenApiBridge.getService("usb");
            if (binder == null) {
                Log.w(TAG, "usb service unavailable");
                return;
            }
            Class<?> stub = Class.forName("android.hardware.usb.IUsbManager$Stub");
            Object service = stub.getMethod("asInterface", IBinder.class).invoke(null, binder);
            if (service == null) {
                Log.w(TAG, "IUsbManager.asInterface returned null");
                return;
            }
            Class<?> iface = Class.forName("android.hardware.usb.IUsbManager");
            if (allow) {
                iface.getMethod("allowUsbDebugging", boolean.class, String.class)
                        .invoke(service, alwaysAllow, mKey);
                Log.i(TAG, "allowUsbDebugging(alwaysAllow=" + alwaysAllow + ") ok");
            } else {
                iface.getMethod("denyUsbDebugging").invoke(service);
                Log.i(TAG, "denyUsbDebugging() ok");
            }
        } catch (Throwable t) {
            Log.w(TAG, "notify USB service failed: " + t);
        }
    }
}
