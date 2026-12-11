package com.android.systemui.net;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.os.Parcelable;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Parcel;
import android.util.Log;

import com.android.systemui.R;

/**
 * "Data disabled" dialog shown when a metered network hits its policy limit. The factory calls
 * hidden {@code INetworkPolicyManager.snoozeLimit(template)} through
 * {@code ServiceManager.getService("netpolicy")}; CarDeck reaches the same binder by reflection and
 * raw {@code transact()} so it does not depend on the hidden AIDL class.
 */
public class NetworkOverLimitActivity extends Activity {
    private static final String TAG = "CarDeck.NetworkOverLimit";
    private static final String NETPOLICY_SERVICE = "netpolicy";
    private static final String NETPOLICY_DESCRIPTOR = "android.net.INetworkPolicyManager";

    private Parcelable mTemplate;
    private AlertDialog mDialog;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        mTemplate = getIntent().getParcelableExtra("android.net.NETWORK_TEMPLATE");
        AlertDialog.Builder builder = new AlertDialog.Builder(this);
        builder.setTitle(getLimitedDialogTitleForTemplate(mTemplate));
        builder.setMessage(R.string.data_usage_disabled_dialog);
        builder.setPositiveButton(android.R.string.ok, (DialogInterface.OnClickListener) null);
        builder.setNegativeButton(R.string.data_usage_disabled_dialog_enable,
                new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        snoozePolicy(mTemplate);
                    }
                });
        mDialog = builder.create();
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

    private void snoozePolicy(Parcelable template) {
        if (template == null) {
            return;
        }
        try {
            IBinder binder = com.android.systemui.core.ipc.HiddenApiBridge.getService(NETPOLICY_SERVICE);
            if (binder == null) {
                Log.w(TAG, "netpolicy service missing");
                return;
            }
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(NETPOLICY_DESCRIPTOR);
                data.writeParcelable(template, 0);
                // Transaction 7 is snoozeLimit in the KitKat INetworkPolicyManager stub.
                binder.transact(7, data, reply, 0);
                reply.readException();
                Log.i(TAG, "snoozeLimit issued");
            } finally {
                reply.recycle();
                data.recycle();
            }
        } catch (Throwable t) {
            Log.w(TAG, "snoozeLimit failed: " + t);
        }
    }

    private int getLimitedDialogTitleForTemplate(Parcelable template) {
        if (template == null) {
            return R.string.data_usage_disabled_dialog_title;
        }
        switch (matchRule(template)) {            case 1:
                return R.string.data_usage_disabled_dialog_mobile_title;
            case 2:
                return R.string.data_usage_disabled_dialog_3g_title;
            case 3:
                return R.string.data_usage_disabled_dialog_4g_title;
            default:
                return R.string.data_usage_disabled_dialog_title;
        }
    }

    /** {@code NetworkTemplate.getMatchRule()} is hidden; read it reflectively. */
    private int matchRule(Parcelable template) {
        try {
            Object rule = template.getClass().getMethod("getMatchRule").invoke(template);
            return ((Integer) rule).intValue();
        } catch (Throwable t) {
            return 0;
        }
    }
}

