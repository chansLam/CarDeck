package com.android.systemui.usb;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.hardware.usb.UsbAccessory;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.os.Bundle;
import android.util.Log;
import android.widget.CheckBox;

import java.util.ArrayList;
import java.util.List;

/**
 * "Which app should open this USB device/accessory?" chooser, rebuilt as a list dialog over
 * {@link PackageManager#queryIntentActivities}. The factory version used
 * {@code com.android.internal.app.ResolverActivity}; this keeps the same intent contract:
 * {@code android.hardware.usb.extra.DEVICE}/{@code ACCESSORY}, {@code android.intent.extra.INTENT}
 * for the target intent, and returns {@code RESULT_OK} with the chosen component.
 */
public class UsbResolverActivity extends Activity {
    private static final String TAG = "CarDeck.UsbResolver";

    private List<ResolveInfo> mTargets = new ArrayList<ResolveInfo>();
    private AlertDialog mDialog;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Intent target = (Intent) getIntent().getParcelableExtra(Intent.EXTRA_INTENT);
        if (target == null) {
            Log.w(TAG, "no EXTRA_INTENT");
            finish();
            return;
        }
        PackageManager pm = getPackageManager();
        List<ResolveInfo> list = pm.queryIntentActivities(target, 0);
        if (list != null) {
            mTargets = list;
        }
        if (mTargets.isEmpty()) {
            Log.w(TAG, "no activities for " + target);
            finish();
            return;
        }
        showChooser(target);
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

    private void showChooser(final Intent target) {
        CharSequence[] labels = new CharSequence[mTargets.size()];
        PackageManager pm = getPackageManager();
        for (int i = 0; i < mTargets.size(); i++) {
            ResolveInfo info = mTargets.get(i);
            labels[i] = info.loadLabel(pm);
        }
        final CheckBox alwaysUse = new CheckBox(this);
        alwaysUse.setText("始终使用");
        mDialog = new AlertDialog.Builder(this)
                .setTitle("选择应用")
                .setItems(labels, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        startTarget(target, mTargets.get(which));
                    }
                })
                .setView(alwaysUse)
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

    private void startTarget(Intent target, ResolveInfo info) {
        try {
            target.setClassName(info.activityInfo.packageName, info.activityInfo.name);
            UsbDevice device = (UsbDevice) getIntent().getParcelableExtra(UsbManager.EXTRA_DEVICE);
            UsbAccessory accessory =
                    (UsbAccessory) getIntent().getParcelableExtra(UsbManager.EXTRA_ACCESSORY);
            target.putExtra(UsbManager.EXTRA_DEVICE, device);
            target.putExtra(UsbManager.EXTRA_ACCESSORY, accessory);
            startActivity(target);
        } catch (Throwable t) {
            Log.w(TAG, "start chosen activity failed: " + t);
        }
        finish();
    }
}
