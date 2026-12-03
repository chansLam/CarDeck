package com.android.systemui.car;

import com.android.systemui.R;

import java.util.ArrayList;
import java.util.List;

/**
 * The factory desktop does not scan PackageManager: {@code AppsConfig.favoritesAppList} is a
 * fixed classic-theme list rendered as 5 x 2 pages. The rail (SystemUI) launches its own set of
 * targets, so both live here instead of being copied into each module.
 */
public final class CarApps {

    // ---- classic desktop tiles (factory order) --------------------------------------------
    public static final CarApp TILE_MAP = new CarApp("tile_map", "腾讯地图",
            CarPackages.DESKTOP_MAP, null, R.drawable.classic_icon_map);
    public static final CarApp TILE_MUSIC = new CarApp("tile_music", "QQ音乐",
            CarPackages.MUSIC_WT, null, R.drawable.classic_icon_music);
    public static final CarApp TILE_RADIO = new CarApp("tile_radio", "腾讯车载电台",
            CarPackages.DESKTOP_RADIO, null, R.drawable.classic_icon_radio);
    public static final CarApp TILE_LINK = new CarApp("tile_link", "智慧互联",
            CarPackages.ERYANET_LINK, null, R.drawable.classic_icon_eryanet_link);
    public static final CarApp TILE_AC = new CarApp("tile_ac", "空调",
            CarPackages.AIR_CONDITIONER, null, R.drawable.classic_icon_airconditioner);
    public static final CarApp TILE_AMAP = new CarApp("tile_amap", "高德地图",
            CarPackages.NAVI_AMAP, null, R.drawable.icon_amap);
    public static final CarApp TILE_PHONE = new CarApp("tile_phone", "电话",
            CarPackages.PHONE, null, R.drawable.classic_icon_phone);
    public static final CarApp TILE_DVR = new CarApp("tile_dvr", "环视记录仪",
            CarPackages.CAR_DVR, null, R.drawable.classic_icon_car_dvr_360);
    public static final CarApp TILE_VEHICLE = new CarApp("tile_vehicle", "车辆设置",
            CarPackages.VEHICLE_SETTING, null, R.drawable.classic_icon_vehicle_setting);
    public static final CarApp TILE_SETTINGS = new CarApp("tile_settings", "系统设置",
            CarPackages.SYSTEM_SETTING, null, R.drawable.classic_icon_system_settings);
    public static final CarApp TILE_COMFORT = new CarApp("tile_comfort", "舒适氛围",
            CarPackages.COMFORT_COCKPIT, null, R.drawable.classic_icon_comfort_cockpit);
    public static final CarApp TILE_UPGRADE = new CarApp("tile_upgrade", "系统升级",
            CarPackages.SOFT_MANAGER, null, R.drawable.classic_icon_soft_manager);
    public static final CarApp TILE_FILES = new CarApp("tile_files", "文件管理",
            CarPackages.FILE_MANAGER, null, R.drawable.classic_icon_file_manager);
    public static final CarApp TILE_CALL = new CarApp("tile_call", "一点通",
            CarPackages.CALL_CENTER, null, R.drawable.ic_apps_icon_call_center);
    public static final CarApp TILE_SPEECH = new CarApp("tile_speech", "语音设置",
            CarPackages.SPEECH, CarPackages.SPEECH_MORE, R.drawable.classic_icon_speech);

    private static final List<CarApp> CLASSIC = CarApp.list(
            TILE_MAP, TILE_MUSIC, TILE_RADIO, TILE_LINK, TILE_AC,
            TILE_AMAP, TILE_PHONE, TILE_DVR, TILE_VEHICLE, TILE_SETTINGS,
            TILE_COMFORT, TILE_UPGRADE, TILE_FILES, TILE_CALL, TILE_SPEECH);

    // ---- SystemUI rail slots --------------------------------------------------------------
    public static final CarApp RAIL_NAVI_TENCENT = new CarApp("rail_navi_tencent", "导航",
            CarPackages.NAVI_TENCENT, CarPackages.NAVI_TENCENT_MAIN, 0);
    public static final CarApp RAIL_NAVI_AMAP = new CarApp("rail_navi_amap", "高德地图",
            CarPackages.NAVI_AMAP, CarPackages.NAVI_AMAP_FILL, 0);
    public static final CarApp RAIL_MUSIC = new CarApp("rail_music", "音乐",
            CarPackages.MUSIC_WT, CarPackages.MUSIC_WT_MAIN, 0);
    public static final CarApp RAIL_RADIO = new CarApp("rail_radio", "车载电台",
            CarPackages.RADIO_TENCENT, CarPackages.RADIO_TENCENT_MAIN, 0);
    public static final CarApp RAIL_VEHICLE = new CarApp("rail_vehicle", "车辆设置",
            CarPackages.VEHICLE_SETTING, CarPackages.VEHICLE_SETTING_MAIN, 0);

    private CarApps() {
    }

    /**
     * Factory classic desktop order: {@code AppsConfig.mClassicConfigAppMap} insertion order, top
     * to bottom. The desktop grid is PackageManager-driven now, so this table supplies the default
     * order instead of the hard-coded 15-tile list; apps outside it keep their label order behind.
     */
    public static final List<String> FACTORY_ORDER = java.util.Collections.unmodifiableList(
            java.util.Arrays.asList(
                    CarPackages.NAVI_TENCENT,      // 腾讯地图
                    CarPackages.MUSIC_WT,          // QQ音乐
                    CarPackages.RADIO_TENCENT,     // 腾讯车载电台
                    CarPackages.ERYANET_LINK,      // 智慧互联
                    CarPackages.AIR_CONDITIONER,   // 空调
                    CarPackages.NAVI_AMAP,         // 高德地图
                    CarPackages.PHONE,             // 电话
                    CarPackages.CAR_DVR,           // 环视记录仪
                    CarPackages.VEHICLE_SETTING,   // 车辆设置
                    CarPackages.SYSTEM_SETTING,    // 系统设置
                    CarPackages.COMFORT_COCKPIT,   // 舒适氛围
                    CarPackages.SOFT_MANAGER,      // 系统升级
                    CarPackages.FILE_MANAGER,      // 文件管理
                    CarPackages.CALL_CENTER,       // 一点通
                    CarPackages.SPEECH));          // 语音设置

    /** Position in {@link #FACTORY_ORDER}; {@link Integer#MAX_VALUE} for apps the factory does not list. */
    public static int factoryRank(String pkg) {
        if (pkg == null) {
            return Integer.MAX_VALUE;
        }
        int index = FACTORY_ORDER.indexOf(pkg);
        return index < 0 ? Integer.MAX_VALUE : index;
    }

    /** Stable sort into factory order; unlisted apps keep the order they came in with. */
    public static void sortByFactoryOrder(List<CarApp> apps) {
        if (apps == null || apps.size() < 2) {
            return;
        }
        java.util.Collections.sort(apps, new java.util.Comparator<CarApp>() {
            @Override
            public int compare(CarApp left, CarApp right) {
                int a = factoryRank(left.pkg);
                int b = factoryRank(right.pkg);
                if (a == b) {
                    return 0;
                }
                return a < b ? -1 : 1;
            }
        });
    }

    /** Fixed classic desktop order, 15 tiles. */
    public static List<CarApp> classicTiles() {
        return new ArrayList<>(CLASSIC);
    }

    public static CarApp byPackage(String pkg) {
        for (CarApp app : CLASSIC) {
            if (app.pkg.equals(pkg)) {
                return app;
            }
        }
        return null;
    }
}
