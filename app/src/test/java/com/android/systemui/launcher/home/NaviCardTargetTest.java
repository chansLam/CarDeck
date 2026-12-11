package com.android.systemui.launcher.home;

import org.junit.Test;

import static com.android.systemui.launcher.home.WidgetsPage.NAVI_TARGET_AMAP;
import static com.android.systemui.launcher.home.WidgetsPage.NAVI_TARGET_NONE;
import static com.android.systemui.launcher.home.WidgetsPage.NAVI_TARGET_TENCENT;
import static com.android.systemui.launcher.home.WidgetsPage.naviTarget;
import static org.junit.Assert.assertEquals;

/**
 * 导航卡点击优先级：默认「装了高德就开高德」，腾讯只做兜底；导航卡设成腾讯时反过来。
 */
public class NaviCardTargetTest {

    @Test
    public void amapWinsWheneverInstalled() {
        assertEquals(NAVI_TARGET_AMAP, naviTarget(true, true));
        assertEquals(NAVI_TARGET_AMAP, naviTarget(true, false));
    }

    @Test
    public void tencentIsOnlyTheFallback() {
        assertEquals(NAVI_TARGET_TENCENT, naviTarget(false, true));
    }

    @Test
    public void nothingInstalledFallsBackToTheAmapMissingToast() {
        assertEquals(NAVI_TARGET_NONE, naviTarget(false, false));
    }

    @Test
    public void pickedTencentOpensTencentEvenWhenAmapIsInstalled() {
        assertEquals(NAVI_TARGET_TENCENT, naviTarget(false, true, true));
        assertEquals(NAVI_TARGET_TENCENT, naviTarget(false, false, true));
        // 选腾讯但腾讯不在，退高德
        assertEquals(NAVI_TARGET_AMAP, naviTarget(false, true, false));
        assertEquals(NAVI_TARGET_NONE, naviTarget(false, false, false));
    }
}
