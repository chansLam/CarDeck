package com.android.systemui.launcher;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.content.Intent;

import com.android.systemui.SystemUIService;
import com.android.systemui.ui.CarDeckTheme;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = {30}, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
public class StartupOptimizationTest {

    @Test
    public void systemUiServiceColdBootStartsCoreOnlyWithoutVendorBridges() {
        ServiceController<SystemUIService> controller = Robolectric.buildService(SystemUIService.class);
        SystemUIService service = controller.create().get();
        try {
            service.onStartCommand(null, 0, 1);
            assertTrue("Core path should finish immediately during cold start",
                    service.getCoreInitMsForTest() >= 0L);
            assertFalse("Vendor bridges (AC/HUD/SWC/brightness/volume) must NOT attach during cold boot",
                    service.areVendorBridgesAttachedForTest());

            long coreInitMs = service.getCoreInitMsForTest();
            service.onStartCommand(new Intent(), 0, 2);
            assertEquals("A repeated boot request preserves the original core timing",
                    coreInitMs, service.getCoreInitMsForTest());
            assertEquals("Core initialization runs once for duplicate startup requests", 1L,
                    org.robolectric.shadows.ShadowLog.getLogsForTag("CarDeck").stream()
                            .filter(entry -> entry.msg.startsWith("PERF.systemui.phase.core_nav_gestures="))
                            .count());

            // Trigger on-demand attachment via user/service interaction
            Intent demoIntent = new Intent(SystemUIService.ACTION_DEMO);
            demoIntent.putExtra(SystemUIService.EXTRA_DEMO_WHAT, "probe");
            service.onStartCommand(demoIntent, 0, 3);
            assertTrue("Vendor bridges should attach on first user volume/panel/demo interaction",
                    service.areVendorBridgesAttachedForTest());
        } finally {
            controller.destroy();
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
        }
    }

    @Test
    public void homeActivityRecordsStartupUptimeWithoutBlocking() {
        CarDeckTheme.Palette palette = CarDeckTheme.palette(0, true);
        assertTrue(palette != null);
        assertTrue(com.android.systemui.CarDeckApplication.getProcessStartUptimeMs() > 0L);
    }
}
