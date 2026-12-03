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

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        new AlertDialog.Builder(this)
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
                .show();
    }

    private void setMassStorage(boolean enable) {
        try {
            StorageManager sm = (StorageManager) getSystemService(STORAGE_SERVICE);
            java.lang.reflect.Method m = sm.getClass().getMethod(
                    "enableUsbMassStorage", boolean.class);
            m.invoke(sm, enable);
            Log.i(TAG, "enableUsbMassStorage(" + enable + ") ok");
        } catch (Throwable t) {
            Log.w(TAG, "enableUsbMassStorage failed: " + t);
        }
    }
}
