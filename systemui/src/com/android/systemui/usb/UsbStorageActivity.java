package com.android.systemui.usb;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.os.Bundle;
import android.os.storage.StorageManager;
import android.util.Log;

/**
 * USB mass-storage switch. The factory screen toggles
 * {@code StorageManager.enableUsbMassStorage(boolean)} (hidden) and watches the storage state
 * broadcast to update the button; CarDeck keeps the same toggle and reports the resulting state in
 * the dialog text, closing after the call.
 */
public class UsbStorageActivity extends Activity {
    private static final String TAG = "CarDeck.UsbStorage";

    private AlertDialog mDialog;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        mDialog = new AlertDialog.Builder(this)
                .setTitle("USB 大容量存储")
                .setMessage("连接 USB 后，可将内部存储作为 U 盘共享给主机。")
                .setPositiveButton("开启", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        setMassStorage(true);
                        finish();
                    }
                })
                .setNegativeButton("关闭", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        setMassStorage(false);
                        finish();
                    }
                })
                .setCancelable(true)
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

    private void setMassStorage(boolean enable) {
        StorageManager sm = (StorageManager) getSystemService(STORAGE_SERVICE);
        if (sm == null) {
            return;
        }
        // KitKat (API 19) exposes 0-arg enableUsbMassStorage() / disableUsbMassStorage().
        try {
            java.lang.reflect.Method m = sm.getClass().getMethod(
                    enable ? "enableUsbMassStorage" : "disableUsbMassStorage");
            m.invoke(sm);
            Log.i(TAG, (enable ? "enable" : "disable") + "UsbMassStorage() ok");
            return;
        } catch (NoSuchMethodException ignored) {
            // Fall through to boolean overload on OEM variants.
        } catch (Throwable t) {
            Log.w(TAG, "0-arg UsbMassStorage failed: " + t);
        }
        try {
            java.lang.reflect.Method m = sm.getClass().getMethod(
                    "enableUsbMassStorage", boolean.class);
            m.invoke(sm, enable);
            Log.i(TAG, "enableUsbMassStorage(" + enable + ") ok");
        } catch (Throwable t) {
            Log.w(TAG, "enableUsbMassStorage(boolean) failed: " + t);
        }
    }
}
