package com.android.systemui;

import android.app.Activity;
import android.content.ComponentName;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.util.Log;

/**
 * Factory "DessertCase" preview activity: enables the dream component and runs the grid full
 * screen. Kept for parity with the shortcut the factory package exposes.
 */
public class DessertCase extends Activity {
    private static final String TAG = "DessertCase";
    private DessertCaseView mView;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        PackageManager pm = getPackageManager();
        ComponentName cn = new ComponentName(this, DessertCaseDream.class);
        if (pm.getComponentEnabledSetting(cn) != PackageManager.COMPONENT_ENABLED_STATE_ENABLED) {
            Log.v(TAG, "ACHIEVEMENT UNLOCKED");
            pm.setComponentEnabledSetting(cn,
                    PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                    PackageManager.DONT_KILL_APP);
        }
        mView = new DessertCaseView(this);
        DessertCaseView.RescalingContainer container = new DessertCaseView.RescalingContainer(this);
        container.setView(mView);
        setContentView(container);
    }

    @Override
    protected void onResume() {
        super.onResume();
        mView.postDelayed(new Runnable() {
            @Override
            public void run() {
                mView.start();
            }
        }, 1000L);
    }

    @Override
    protected void onPause() {
        super.onPause();
        mView.stop();
    }
}
