package com.android.systemui.usb;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.hardware.usb.UsbManager;
import android.os.Bundle;
import android.util.Log;

/**
 * ADB key authorization prompt. The factory calls hidden
 * {@code IUsbManager.allowUsbDebugging(boolean alwaysAllow, String publicKey)}; CarDeck reaches the
 * same method by reflection and falls back to {@code Settings.Global.ADB_ENABLED} only when the
 * hidden call is missing.
 */
public class UsbDebuggingActivity extends Activity {
    private static final String TAG = "CarDeck.UsbDebugging";

    private AlertDialog mDialog;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        final String key = getIntent().getStringExtra("key");
        mDialog = new AlertDialog.Builder(this)
                .setTitle("允许 USB 调试？")
                .setMessage("这台计算机的 ADB 密钥指纹：\n" + (key != null ? key : "unknown"))
                .setPositiveButton("允许", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        allowUsbDebugging(true, key);
                        finish();
                    }
                })
                .setNegativeButton("拒绝", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        finish();
                    }
                })
                .setCancelable(false)
                .create();
        mDialog.setOnCancelListener(new DialogInterface.OnCancelListener() {
            @Override
            public void onCancel(DialogInterface dialog) {
                if (!isFinishing()) {
                    finish();
                }
            }
        });
        mDialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(DialogInterface dialog) {
                if (!isFinishing()) {
                    finish();
                }
            }
        });
        mDialog.show();
    }

    @Override
    protected void onDestroy() {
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

    private void allowUsbDebugging(boolean alwaysAllow, String key) {
        try {
            UsbManager manager = (UsbManager) getSystemService(USB_SERVICE);
            java.lang.reflect.Method m = manager.getClass().getMethod(
                    "allowUsbDebugging", boolean.class, String.class);
            m.invoke(manager, alwaysAllow, key);
            Log.i(TAG, "allowUsbDebugging(" + alwaysAllow + ") ok");
        } catch (Throwable t) {
            Log.w(TAG, "allowUsbDebugging failed: " + t);
        }
    }
}
