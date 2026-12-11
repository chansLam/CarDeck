package com.android.systemui.launcher.home;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class NavSourcePolicyTest {

    @Test
    public void normalizeModeAcceptsKnownModesAndDefaultsToAuto() {
        assertEquals(NavSource.MODE_AUTO, NavSource.normalizeMode(null));
        assertEquals(NavSource.MODE_AUTO, NavSource.normalizeMode(""));
        assertEquals(NavSource.MODE_AUTO, NavSource.normalizeMode("unknown"));
        assertEquals(NavSource.MODE_AUTO, NavSource.normalizeMode(" AUTO "));
        assertEquals(NavSource.MODE_SURFACE, NavSource.normalizeMode("surface"));
        assertEquals(NavSource.MODE_WIDGET, NavSource.normalizeMode("WIDGET"));
        assertEquals(NavSource.MODE_PLACEHOLDER, NavSource.normalizeMode("placeholder"));
    }

    @Test
    public void legacyMapRunningClearsPlaceholderEvenWithoutTx2ReadyCallback() {
        // Factory AutoMap SimpleAidlWidgetProcessor renders frames directly via Surface.lockCanvas
        // without guaranteed tx2 callback; once isMapRunning() is true, placeholder must clear.
        assertTrue(NavSource.shouldClearPlaceholder(
                NavSource.MODE_AUTO, true, false, Boolean.TRUE));
        assertFalse(NavSource.shouldClearPlaceholder(
                NavSource.MODE_AUTO, false, true, Boolean.TRUE));
    }

    @Test
    public void v9RequiresFirstFrameUnlessForcedSurfaceMode() {
        // v9 AutoSimilarWidgetService requires explicit frameReady in auto mode so an idle black
        // surface stays hidden behind the placeholder until a frame is drawn or fallback triggers.
        assertFalse(NavSource.shouldClearPlaceholder(
                NavSource.MODE_AUTO, true, false, Boolean.FALSE));
        assertTrue(NavSource.shouldClearPlaceholder(
                NavSource.MODE_AUTO, true, true, Boolean.FALSE));
        assertTrue(NavSource.shouldClearPlaceholder(
                NavSource.MODE_SURFACE, true, false, Boolean.FALSE));
    }

    @Test
    public void providerReadyEventMatchesBothProtocolVersions() {
        // Legacy AutoMap: tx2 == notifyWidgetRenderReady
        assertFalse(NavSource.isProviderReadyEvent(Boolean.TRUE, 1, 0));
        assertTrue(NavSource.isProviderReadyEvent(Boolean.TRUE, 2, 0));
        assertFalse(NavSource.isProviderReadyEvent(Boolean.TRUE, 3, 0));

        // v9: tx1 == onWidgetFirstFrameDrawn, tx2 == onWidgetRenderPause, tx3(0) == result ok
        assertTrue(NavSource.isProviderReadyEvent(Boolean.FALSE, 1, 0));
        assertFalse(NavSource.isProviderReadyEvent(Boolean.FALSE, 2, 0));
        assertTrue(NavSource.isProviderReadyEvent(Boolean.FALSE, 3, 0));
        assertFalse(NavSource.isProviderReadyEvent(Boolean.FALSE, 3, 4));

        // Unknown version before tx6 probe: accept tx1 or tx2 (early callback before deliverLocked)
        assertTrue(NavSource.isProviderReadyEvent(null, 1, 0));
        assertTrue(NavSource.isProviderReadyEvent(null, 2, 0));
        assertFalse(NavSource.isProviderReadyEvent(null, 3, 0));
    }

    @Test
    public void amapSurfaceProbeStopsOnceExhaustedOrExplicitMode() {
        // Fresh auto mode with both AppWidget + service: probe once in background.
        assertTrue(NavSource.shouldProbeAmapSurface(
                NavSource.MODE_AUTO, true, true, false, false));
        // Once probe timed out for this Amap build, stay on pure AppWidget (no re-probe).
        assertFalse(NavSource.shouldProbeAmapSurface(
                NavSource.MODE_AUTO, true, true, false, true));
        // Already promoted to live surface: no probe needed.
        assertFalse(NavSource.shouldProbeAmapSurface(
                NavSource.MODE_AUTO, true, true, true, false));
        // Explicit widget / surface / placeholder modes never run background probe.
        assertFalse(NavSource.shouldProbeAmapSurface(
                NavSource.MODE_WIDGET, true, true, false, false));
        assertFalse(NavSource.shouldProbeAmapSurface(
                NavSource.MODE_SURFACE, true, true, false, false));
        assertFalse(NavSource.shouldProbeAmapSurface(
                NavSource.MODE_PLACEHOLDER, true, true, false, false));
    }

    @Test
    public void probeFailureStampInvalidatesWhenAmapUpdates() {
        assertTrue(NavSource.isProbeFailureValid("90100:1700000000", "90100:1700000000"));
        assertFalse(NavSource.isProbeFailureValid("90100:1700000000", "90200:1700009999"));
        assertFalse(NavSource.isProbeFailureValid(null, "90100:1700000000"));
        assertFalse(NavSource.isProbeFailureValid("", "90100:1700000000"));
        assertFalse(NavSource.isProbeFailureValid("90100:1700000000", null));
    }

    @Test
    public void amapAppWidgetSkipsOptionsPushAndResumeNudgeWhenPopulated() {
        String amap = "com.autonavi.amapauto";
        String tencent = "com.tencent.wecarnavi";

        assertFalse(NavAppWidgetHost.shouldPushWidgetOptions(amap));
        assertTrue(NavAppWidgetHost.shouldPushWidgetOptions(tencent));

        // Amap already populated: do not interrupt its RemoteViews push loop on resume.
        assertFalse(NavAppWidgetHost.shouldNudgeOnResume(amap, 1));
        // Empty Amap host view: nudge to recover.
        assertTrue(NavAppWidgetHost.shouldNudgeOnResume(amap, 0));
        // Tencent still gets nudged on resume regardless of child count.
        assertTrue(NavAppWidgetHost.shouldNudgeOnResume(tencent, 1));
    }
}
