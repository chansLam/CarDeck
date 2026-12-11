package com.android.systemui.launcher.home;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/** Provider selection order: Amap 4x3 &gt; Amap 2x3 &gt; other Amap &gt; any Tencent, others excluded. */
public class NavProviderRankTest {

    private static final String AMAP = "com.autonavi.amapauto";
    private static final String TENCENT = "com.tencent.wecarnavi";

    @Test
    public void amapWinsOverTencentAndWithinAmap4x3Wins() {
        int amap4x3 = NavAppWidgetHost.providerRank(AMAP, NavAppWidgetHost.PROVIDER_4X3);
        int amap2x3 = NavAppWidgetHost.providerRank(AMAP, NavAppWidgetHost.PROVIDER_2X3);
        int amapOther = NavAppWidgetHost.providerRank(AMAP, "com.autonavi.autowidget.Other");
        int tencent = NavAppWidgetHost.providerRank(TENCENT, "com.tencent.wecarnavi.SomeWidget");

        assertTrue(amap4x3 > amap2x3);
        assertTrue(amap2x3 > amapOther);
        assertTrue(amapOther > tencent);
    }

    @Test
    public void tencentIsTheFallbackAndStrangersAreExcluded() {
        int naviWidget = NavAppWidgetHost.providerRank(TENCENT, NavAppWidgetHost.PROVIDER_TENCENT_NAVI);
        int otherTencent = NavAppWidgetHost.providerRank(TENCENT, "com.tencent.wecarnavi.SomeWidget");
        assertTrue(naviWidget > 0);
        assertTrue(naviWidget > otherTencent);
        assertEquals(-1, NavAppWidgetHost.providerRank("com.baidu.BaiduMap", "x"));
        assertEquals(-1, NavAppWidgetHost.providerRank(null, null));
    }

    /** 设置页的“只用腾讯 / 只用高德”偏好要真的把对方过滤掉，auto 才两家都收。 */
    @Test
    public void providerPreferenceFiltersPackages() {
        String auto = com.android.systemui.ui.CarDeckSettings.NAV_PROVIDER_AUTO;
        assertTrue(NavAppWidgetHost.acceptsPackage(auto, AMAP));
        assertTrue(NavAppWidgetHost.acceptsPackage(auto, TENCENT));

        assertTrue(NavAppWidgetHost.acceptsPackage(
                com.android.systemui.ui.CarDeckSettings.NAV_PROVIDER_TENCENT, TENCENT));
        assertEquals(false, NavAppWidgetHost.acceptsPackage(
                com.android.systemui.ui.CarDeckSettings.NAV_PROVIDER_TENCENT, AMAP));

        assertTrue(NavAppWidgetHost.acceptsPackage(
                com.android.systemui.ui.CarDeckSettings.NAV_PROVIDER_AMAP, AMAP));
        assertEquals(false, NavAppWidgetHost.acceptsPackage(
                com.android.systemui.ui.CarDeckSettings.NAV_PROVIDER_AMAP, TENCENT));
        assertEquals(false, NavAppWidgetHost.acceptsPackage(
                com.android.systemui.ui.CarDeckSettings.NAV_PROVIDER_AMAP, "com.baidu.BaiduMap"));
    }

    /** 腾讯跨屏是新数据源：模式名要认，且“已连上即出图”（它没有首帧回调）。 */
    @Test
    public void tencentSurfaceModeIsNormalizedAndPaintsImmediately() {
        assertEquals(NavSource.MODE_SURFACE_TENCENT,
                NavSource.normalizeMode("  Surface_Tencent "));
        assertEquals(NavSource.MODE_AUTO, NavSource.normalizeMode("tencent_surface_typo"));
        assertTrue(NavSource.shouldClearPlaceholder(
                NavSource.MODE_SURFACE_TENCENT, true, false, null));
        assertEquals(false, NavSource.shouldClearPlaceholder(
                NavSource.MODE_SURFACE_TENCENT, false, false, null));
    }

    /** 默认高德，没高德才用腾讯；选了腾讯但腾讯不在这台车上时回落高德。 */
    @Test
    public void backendDefaultsToAmapAndFallsBackToTencent() {
        String amap = com.android.systemui.ui.CarDeckSettings.NAV_PROVIDER_AMAP;
        String tencent = com.android.systemui.ui.CarDeckSettings.NAV_PROVIDER_TENCENT;
        String auto = com.android.systemui.ui.CarDeckSettings.NAV_PROVIDER_AUTO;

        assertEquals(NavSource.BACKEND_AMAP,
                NavSource.chooseBackend(auto, NavSource.MODE_AUTO, true, true));
        assertEquals(NavSource.BACKEND_AMAP,
                NavSource.chooseBackend(amap, NavSource.MODE_SURFACE, true, true));
        assertEquals(NavSource.BACKEND_TENCENT,
                NavSource.chooseBackend(auto, NavSource.MODE_AUTO, false, true));
        assertEquals(NavSource.BACKEND_TENCENT,
                NavSource.chooseBackend(tencent, NavSource.MODE_AUTO, true, true));
        assertEquals(NavSource.BACKEND_AMAP,
                NavSource.chooseBackend(tencent, NavSource.MODE_AUTO, true, false));
        // 两家都没装：仍留高德，卡片按占位显示。
        assertEquals(NavSource.BACKEND_AMAP,
                NavSource.chooseBackend(auto, NavSource.MODE_AUTO, false, false));
    }
}
