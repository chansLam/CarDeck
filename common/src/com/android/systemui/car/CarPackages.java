package com.android.systemui.car;

/**
 * Single source of truth for every head-unit package/component CarDeck touches. The factory keeps
 * these in {@code AppsConfig}; SystemUI and the desktop both used to hard-code their own copies,
 * so a package rename had to be patched in several places.
 */
public final class CarPackages {

    private CarPackages() {
    }

    // ---- launcher / map slots -------------------------------------------------------------
    public static final String NAVI_TENCENT = "com.tencent.wecarnavi";
    public static final String NAVI_TENCENT_MAIN = "com.tencent.wecarnavi.MainActivity";

    public static final String NAVI_AMAP = "com.autonavi.amapauto";
    public static final String NAVI_AMAP_FILL = "com.autonavi.auto.remote.fill.UsbFillActivity";

    /**
     * 腾讯地图车机版把地图画面渲染进宿主 Surface 的 AIDL 服务（实时跨屏路线）。
     * 反编译 3.1.0.50.release：exported、无 permission，接口
     * {@code com.tencent.wecarnavi.navisdk.business.widget.IMapAutoWidgetViewService}。
     */
    public static final String NAVI_TENCENT_WIDGET_SERVICE =
            "com.tencent.wecarnavi.appwidget.MapAutoWidgetViewService";
    public static final String NAVI_TENCENT_WIDGET_ACTION =
            "com.tencent.wecarnavi.MapAutoWidgetViewService";

    /** Classic-theme desktop map tile of the factory launcher. */
    public static final String DESKTOP_MAP = NAVI_TENCENT;

    // ---- media ----------------------------------------------------------------------------
    public static final String MUSIC_WT = "com.wt.music";
    public static final String MUSIC_WT_MAIN = "com.wt.music.activity.MainActivity";

    public static final String RADIO_TENCENT = "com.tencent.wecarnews";
    public static final String RADIO_TENCENT_MAIN = "com.tencent.wecarnews.UI.home.NewsMainTab";

    /** Factory radio tile on the classic desktop. */
    public static final String DESKTOP_RADIO = RADIO_TENCENT;

    // ---- phone / call ---------------------------------------------------------------------
    public static final String PHONE = "com.incall.apps.btphone";
    public static final String CALL_CENTER = "com.incall.apps.callcenter";

    // ---- vehicle --------------------------------------------------------------------------
    public static final String AIR_CONDITIONER = "com.incall.apps.airconditioner";
    public static final String VEHICLE_SETTING = "com.incall.apps.vehiclesetting";
    public static final String VEHICLE_SETTING_MAIN = "com.incall.apps.vehiclesetting.VehicleActivity";
    public static final String COMFORT_COCKPIT = "com.incall.apps.comfortcockpit";
    public static final String CAR_DVR = "com.coagent.dvr";
    public static final String ERYANET_LINK = "com.eryanet.vlink";

    // ---- system ---------------------------------------------------------------------------
    public static final String SYSTEM_SETTING = "com.incall.apps.setting";
    public static final String SOFT_MANAGER = "com.incall.apps.softmanager";
    public static final String FILE_MANAGER = "com.incall.apps.filemanager";
    public static final String USER_CENTER = "com.incall.apps.usercenter";
    public static final String INSTRUCTIONS = "com.incall.apps.instructions";

    // ---- voice ----------------------------------------------------------------------------
    public static final String SPEECH = "com.tencent.wecarspeech";
    public static final String SPEECH_MORE = "com.tencent.wecarspeech.app.MoreActivity";

    // ---- factory launcher -----------------------------------------------------------------
    public static final String LAUNCHER_WT = "com.android.launcherWT";
    public static final String LAUNCHER_WT_ACTIVITY = "com.android.launcherWT.Launcher";

    // ---- car services ---------------------------------------------------------------------
    public static final String SERVICE_AC = "coagent.ac";
}
