package com.android.systemui.usb;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.Intent;
import android.hardware.usb.UsbAccessory;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.os.Build;
import android.os.Bundle;
import android.util.Log;

/**
 * Second-stage USB confirmation: shows the target app and the device/accessory, then launches the
 * resolve activity with the {@code UsbManager} extras. Mirrors the factory
 * {@code UsbConfirmActivity} flow without the hidden {@code IUsbManager}/AlertActivity classes.
 */
public class UsbConfirmActivity extends Activity {
    private static final String TAG = "CarDeck.UsbConfirm";

    private UsbDevice mDevice;
    private UsbAccessory mAccessory;
    private String mPackageName;
    private AlertDialog mDialog;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        mDevice = (UsbDevice) getIntent().getParcelableExtra(UsbManager.EXTRA_DEVICE);
        mAccessory = (UsbAccessory) getIntent().getParcelableExtra(UsbManager.EXTRA_ACCESSORY);
        mPackageName = getIntent().getStringExtra("package");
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

    private static String deviceLabel(UsbDevice device) {
        if (device == null) {
            return "USB 配件";
        }
        if (Build.VERSION.SDK_INT >= 21) {
            String product = device.getProductName();
            if (product != null && product.length() > 0) {
                return product;
            }
        }
        String name = device.getDeviceName();
        return (name != null && name.length() > 0) ? name : "USB 设备";
    }

    private void showDialog() {
        String message = mPackageName + " 请求使用 " + deviceLabel(mDevice);
        mDialog = new AlertDialog.Builder(this)
                .setTitle("USB")
                .setMessage(message)
                .setPositiveButton("确定", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        launchTarget();
                    }
                })
                .setNegativeButton("取消", new DialogInterface.OnClickListener() {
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

    private void launchTarget() {
        Intent resolve = (Intent) getIntent().getParcelableExtra("resolve_activity");
        try {
            if (resolve == null) {
                Log.w(TAG, "no resolve_activity extra");
                finish();
                return;
            }
            resolve.putExtra(UsbManager.EXTRA_DEVICE, mDevice);
            resolve.putExtra(UsbManager.EXTRA_ACCESSORY, mAccessory);
            resolve.putExtra(UsbManager.EXTRA_PERMISSION_GRANTED, true);
            startActivity(resolve);
        } catch (Throwable t) {
            Log.w(TAG, "launch target failed: " + t);
        }
        finish();
    }
}

