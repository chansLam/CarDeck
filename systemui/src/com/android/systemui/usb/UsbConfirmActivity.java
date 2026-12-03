package com.android.systemui.usb;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.Intent;
import android.hardware.usb.UsbAccessory;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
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

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        mDevice = (UsbDevice) getIntent().getParcelableExtra(UsbManager.EXTRA_DEVICE);
        mAccessory = (UsbAccessory) getIntent().getParcelableExtra(UsbManager.EXTRA_ACCESSORY);
        mPackageName = getIntent().getStringExtra("package");
        showDialog();
    }

    private void showDialog() {
        String message = mPackageName + " 请求使用 "
                + (mDevice != null ? (mDevice.getProductName() != null
                ? mDevice.getProductName() : "USB 设备") : "USB 配件");
        new AlertDialog.Builder(this)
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
                .show();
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

