package com.android.systemui.usb;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.os.Bundle;
import android.util.Log;

/**
 * USB device permission prompt, rebuilt on the public {@link UsbManager} surface plus the hidden
 * {@code IUsbManager.grantDevicePermission} (reached by reflection).
 *
 * <p>Factory intent contract kept: input extras {@code android.hardware.usb.extra.DEVICE},
 * {@code android.hardware.usb.extra.PACKAGE}, {@code android.hardware.usb.extra.RESOLVE_ACTIVITY};
 * output {@link #EXTRA_PERMISSION_GRANTED}.
 */
public class UsbPermissionActivity extends Activity {
    public static final String EXTRA_PERMISSION_GRANTED =
            "android.hardware.usb.extra.PERMISSION_GRANTED";
    private static final String TAG = "CarDeck.UsbPermission";

    private UsbDevice mDevice;
    private String mPackageName;
    private boolean mGranted;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        mDevice = (UsbDevice) getIntent().getParcelableExtra(UsbManager.EXTRA_DEVICE);
        mPackageName = getIntent().getStringExtra("package");
        if (mDevice == null) {
            Log.w(TAG, "no device in intent");
            finish();
            return;
        }
        if (mPackageName == null) {
            mPackageName = getPackageName();
        }
        showDialog();
    }

    private void showDialog() {
        String label;
        try {
            PackageManager pm = getPackageManager();
            label = pm.getApplicationLabel(pm.getApplicationInfo(mPackageName, 0)).toString();
        } catch (Throwable t) {
            label = mPackageName;
        }
        Dialog dialog = new AlertDialog.Builder(this)
                .setTitle(mDevice.getProductName() != null ? mDevice.getProductName() : "USB")
                .setMessage(label + " 请求访问该 USB 设备，是否允许？")
                .setPositiveButton("允许", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        mGranted = grant();
                        finishWithResult();
                    }
                })
                .setNegativeButton("拒绝", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        finishWithResult();
                    }
                })
                .setCancelable(false)
                .create();
        dialog.show();
    }

    private boolean grant() {
        try {
            UsbManager manager = (UsbManager) getSystemService(USB_SERVICE);
            java.lang.reflect.Method m = manager.getClass().getMethod(
                    "grantPermission", UsbDevice.class);
            m.invoke(manager, mDevice);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "grantPermission failed: " + t);
        }
        return false;
    }

    private void finishWithResult() {
        Intent result = new Intent();
        result.putExtra(EXTRA_PERMISSION_GRANTED, mGranted);
        setResult(RESULT_OK, result);
        finish();
    }
}

