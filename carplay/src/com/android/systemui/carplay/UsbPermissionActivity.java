package com.android.systemui.carplay;

import android.app.Activity;
import android.content.Intent;
import android.hardware.usb.UsbManager;
import android.os.Bundle;

/** No-display USB attach entry. Connects the USB transport and leaves. */
public class UsbPermissionActivity extends Activity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        setTheme(android.R.style.Theme_NoDisplay);
        super.onCreate(savedInstanceState);
        Intent intent = getIntent();
        if (intent != null && intent.hasExtra(UsbManager.EXTRA_DEVICE)) {
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
        }
        if (com.android.systemui.ui.CarDeckSettings.isCarPlayUsbAuto(this)) {
            CarPlayCore.connect(this, CarPlayTransport.Mode.USB);
        }
        finish();
    }
}
