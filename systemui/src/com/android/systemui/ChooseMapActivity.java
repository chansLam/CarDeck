package com.android.systemui;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ComponentName;
import android.content.Intent;
import android.os.Bundle;
import android.provider.Settings;
import android.util.Log;
import android.view.View;
import android.widget.ImageView;
import com.android.systemui.car.CarPackages;
import com.android.systemui.glass.Frost;

/**
 * Navigation-bar map picker: tapping a map brand starts that navigation app and records the
 * choice in {@code Settings.System.navi_app} (0 = AMap, 1 = Tencent), as the factory does.
 */
public class ChooseMapActivity extends Activity implements View.OnClickListener {
    private static final String TAG = "CarDeck.ChooseMap";
    private static final String AMAP_PKG = CarPackages.NAVI_AMAP;
    private static final String AMAP_ACTIVITY = CarPackages.NAVI_AMAP_FILL;
    private static final String TENCENT_PKG = CarPackages.NAVI_TENCENT;
    private static final String TENCENT_ACTIVITY = CarPackages.NAVI_TENCENT_MAIN;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.choose_map);
        Frost.bindAll(findViewById(android.R.id.content));
        ImageView amap = (ImageView) findViewById(R.id.a_map);
        ImageView tencent = (ImageView) findViewById(R.id.tecent_Map);
        if (amap != null) {
            amap.setOnClickListener(this);
        }
        if (tencent != null) {
            tencent.setOnClickListener(this);
        }
    }

    @Override
    public void onClick(View v) {
        int id = v.getId();
        if (id == R.id.a_map) {
            launch(new ComponentName(AMAP_PKG, AMAP_ACTIVITY), new Intent(), 0);
        } else if (id == R.id.tecent_Map) {
            Intent intent = new Intent(Intent.ACTION_MAIN);
            intent.addCategory(Intent.CATEGORY_LAUNCHER);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
            intent.putExtra("fromNavigationbar", "true");
            intent.putExtra("launchSource", "navigationbar");
            launch(new ComponentName(TENCENT_PKG, TENCENT_ACTIVITY), intent, 1);
        }
    }

    private void launch(ComponentName component, Intent intent, int naviApp) {
        intent.setComponent(component);
        try {
            startActivity(intent);
            Settings.System.putInt(getContentResolver(), "navi_app", naviApp);
            finish();
        } catch (ActivityNotFoundException e) {
            Log.w(TAG, "navigation app missing: " + component.flattenToShortString());
        }
    }
}
