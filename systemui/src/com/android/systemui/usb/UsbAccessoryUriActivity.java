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
        new AlertDialog.Builder(this)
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
                .show();
    }

    private void openUri(Uri uri) {
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW, uri);
            intent.addCategory(Intent.CATEGORY_BROWSABLE);
            intent.putExtra(UsbManager.EXTRA_ACCESSORY,
                    (UsbAccessory) getIntent().getParcelableExtra(UsbManager.EXTRA_ACCESSORY));
            startActivity(intent);
        } catch (ActivityNotFoundException e) {
            Log.w(TAG, "no browser for " + uri);
        }
    }
}
