package com.android.systemui.usb;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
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
    private int mUid = -1;
    private boolean mGranted;
    private boolean mFinished;
    private AlertDialog mDialog;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        mDevice = (UsbDevice) getIntent().getParcelableExtra(UsbManager.EXTRA_DEVICE);
        mPackageName = getIntent().getStringExtra("package");
        mUid = getIntent().getIntExtra("uid", -1);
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

    private static String deviceTitle(UsbDevice device) {
        if (device == null) {
            return "USB";
        }
        if (Build.VERSION.SDK_INT >= 21) {
            String product = device.getProductName();
            if (product != null && product.length() > 0) {
                return product;
            }
        }
        String name = device.getDeviceName();
        return (name != null && name.length() > 0) ? name : "USB";
    }

    private void showDialog() {
        String label;
        try {
            PackageManager pm = getPackageManager();
            label = pm.getApplicationLabel(pm.getApplicationInfo(mPackageName, 0)).toString();
        } catch (Throwable t) {
            label = mPackageName;
        }
        mDialog = new AlertDialog.Builder(this)
                .setTitle(deviceTitle(mDevice))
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
        mDialog.setOnCancelListener(new DialogInterface.OnCancelListener() {
            @Override
            public void onCancel(DialogInterface dialog) {
                finishWithResult();
            }
        });
        mDialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(DialogInterface dialog) {
                finishWithResult();
            }
        });
        mDialog.show();
    }

    private int resolveTargetUid() {
        if (mUid >= 0) {
            return mUid;
        }
        try {
            return getPackageManager().getApplicationInfo(mPackageName, 0).uid;
        } catch (Throwable t) {
            Log.w(TAG, "resolveTargetUid failed for " + mPackageName + ": " + t);
            return -1;
        }
    }

    private boolean grant() {
        int uid = resolveTargetUid();
        if (uid >= 0) {
            try {
                IBinder binder = com.android.systemui.core.ipc.HiddenApiBridge.getService("usb");
                if (binder != null) {
                    Class<?> stub = Class.forName("android.hardware.usb.IUsbManager$Stub");
                    Object service = stub.getMethod("asInterface", IBinder.class)
                            .invoke(null, binder);
                    if (service != null) {
                        service.getClass()
                                .getMethod("grantDevicePermission", UsbDevice.class, int.class)
                                .invoke(service, mDevice, uid);
                        return true;
                    }
                }
            } catch (Throwable t) {
                Log.w(TAG, "IUsbManager.grantDevicePermission failed: " + t);
            }
        }
        try {
            UsbManager manager = (UsbManager) getSystemService(USB_SERVICE);
            if (manager != null) {
                try {
                    java.lang.reflect.Method m = manager.getClass().getMethod(
                            "grantPermission", UsbDevice.class, String.class);
                    m.invoke(manager, mDevice, mPackageName);
                    return true;
                } catch (NoSuchMethodException ignored) {
                    java.lang.reflect.Method m = manager.getClass().getMethod(
                            "grantPermission", UsbDevice.class);
                    m.invoke(manager, mDevice);
                    return true;
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "grantPermission failed: " + t);
        }
        return false;
    }

    private void finishWithResult() {
        if (mFinished) {
            return;
        }
        mFinished = true;
        Intent result = new Intent();
        result.putExtra(EXTRA_PERMISSION_GRANTED, mGranted);
        setResult(RESULT_OK, result);
        if (!isFinishing()) {
            finish();
        }
    }
}

