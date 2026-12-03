package com.autopai.apps.launcher2x_apps.model.config;

import com.android.systemui.car.CarPackages;

import java.util.ArrayList;

/**
 * Factory launcher config class SystemUI reads. Package names now come from the shared
 * {@link CarPackages} table so a rename only happens once; the constants are kept because other
 * factory-shaped code refers to them by the original names.
 */
public class AppsConfig {
    public static final String APPS_AIR_CONDITIONER = CarPackages.AIR_CONDITIONER;
    public static final String APPS_CALL_CENTER = CarPackages.CALL_CENTER;
    public static final String APPS_CAR_3D_CONTROL = "com.tencent.wecarcontrol";
    public static final String APPS_CAR_DVR_360 = CarPackages.CAR_DVR;
    public static final String APPS_CAR_SETTING = CarPackages.VEHICLE_SETTING;
    public static final String APPS_FILE_MANAGER = CarPackages.FILE_MANAGER;
    public static final String APPS_INSTRUCTIONS = CarPackages.INSTRUCTIONS;
    public static final String APPS_MAINTAIN = "cn.com.changan.maintain";
    public static final String APPS_MUSIC = CarPackages.MUSIC_WT;
    public static final String APPS_NAVI = CarPackages.NAVI_TENCENT;
    public static final String APPS_PHONE = CarPackages.PHONE;
    public static final String APPS_RADIO = CarPackages.RADIO_TENCENT;
    public static final String APPS_SOFT_MANAGER = CarPackages.SOFT_MANAGER;
    public static final String APPS_SYSTEM_SETTING = CarPackages.SYSTEM_SETTING;
    public static final String APPS_TENCENT_APPLET = "com.tencent.wecarmas";
    public static final String APPS_TENCENT_WECARSPEECH = CarPackages.SPEECH;
    public static final String APPS_USER_CENTER = CarPackages.USER_CENTER;

    public static final int APPS_LIST_COLUMNS = 5;
    public static final int APPS_LIST_ROWS = 2;
    public static final int APP_DRAWABLE_PADDING = 20;
    public static final int APP_ICON_SIZE = 136;
    public static final int APP_TEXT_SIZE = 32;
    public static final float ICON_BITMAP_SIZE = 138.0f;

    public static final String TAG = "AppsConfig";

    public static final ArrayList<String> favoritesAppList = new ArrayList<String>() {
        {
            add(APPS_NAVI);
            add(APPS_MUSIC);
            add(APPS_RADIO);
            add(APPS_PHONE);
            add(APPS_TENCENT_APPLET);
            add(APPS_AIR_CONDITIONER);
            add(APPS_SYSTEM_SETTING);
            add(APPS_CAR_SETTING);
            add(APPS_SOFT_MANAGER);
            add(APPS_USER_CENTER);
            add(APPS_FILE_MANAGER);
            add(APPS_CAR_DVR_360);
        }
    };
}
