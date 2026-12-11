package com.android.systemui.usb;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.DialogInterface;
import android.content.Intent;
import android.hardware.usb.UsbAccessory;
import android.hardware.usb.UsbManager;
import android.net.Uri;
import android.os.Bundle;
import android.util.Log;

/**
 * Asks whether to open the URI advertised by a USB accessory, then hands it to a browser.
 * Same intent contract as the factory {@code UsbAccessoryUriActivity}.
 */
public class UsbAccessoryUriActivity extends Activity {
    private static final String TAG = "CarDeck.UsbAccessoryUri";

    private AlertDialog mDialog;

    private static boolean isAllowedScheme(Uri uri) {
        if (uri == null) {
            return false;
        }
        String scheme = uri.getScheme();
        return "http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        UsbAccessory accessory =
                (UsbAccessory) getIntent().getParcelableExtra(UsbManager.EXTRA_ACCESSORY);
        String uriString = getIntent().getStringExtra("uri");
        if (accessory == null || uriString == null) {
            Log.w(TAG, "missing accessory or uri");
            finish();
            return;
        }
        final Uri uri = Uri.parse(uriString);
        if (!isAllowedScheme(uri)) {
            Log.w(TAG, "blocked non-http(s) accessory uri scheme: " + uri.getScheme());
            finish();
            return;
        }
        mDialog = new AlertDialog.Builder(this)
                .setTitle(accessory.getDescription() != null
                        ? accessory.getDescription() : accessory.getModel())
                .setMessage("在浏览器中打开 " + uri + " ?")
                .setPositiveButton("打开", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        openUri(uri);
                        finish();
                    }
                })
                .setNegativeButton("取消", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        finish();
                    }
                })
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

    private void openUri(Uri uri) {
        if (!isAllowedScheme(uri)) {
            Log.w(TAG, "refusing to open non-http(s) uri: " + uri);
            return;
        }
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW, uri);
            intent.addCategory(Intent.CATEGORY_BROWSABLE);
            intent.putExtra(UsbManager.EXTRA_ACCESSORY,
                    (UsbAccessory) getIntent().getParcelableExtra(UsbManager.EXTRA_ACCESSORY));
            startActivity(intent);
        } catch (ActivityNotFoundException e) {
            Log.w(TAG, "no browser for " + uri);
        } catch (Throwable t) {
            Log.w(TAG, "openUri failed for " + uri + ": " + t);
        }
    }
}
