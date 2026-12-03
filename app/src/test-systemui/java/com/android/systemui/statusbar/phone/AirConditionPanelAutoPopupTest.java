package com.android.systemui.statusbar.phone;

import android.app.Dialog;
import android.content.Context;

import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;
import org.robolectric.shadows.ShadowLooper;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = {30}, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
public class AirConditionPanelAutoPopupTest {

    @After
    public void tearDown() {
        AcSignalBridge.get().stop();
    }

    @Test
    public void canAndTemperatureCallbacksNeverAutoPopupPanel() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        final AtomicInteger showCalls = new AtomicInteger(0);
        Dialog spyDialog = new Dialog(context) {
            @Override
            public void show() {
                showCalls.incrementAndGet();
                super.show();
            }
        };

        final AirConditionPanel panel = new AirConditionPanel(context, false);
        panel.setDialogForTest(spyDialog);
        ShadowLooper.idleMainLooper();
        assertFalse("panel must not show on init", panel.isShowing());
        assertEquals(0, showCalls.get());

        // Main-thread CAN signal & temperature updates must not open the dialog.
        panel.onAcSignalsChanged();
        panel.onTemperatureChanged();
        ShadowLooper.idleMainLooper();
        assertFalse("main-thread AC callbacks must never auto-popup", panel.isShowing());
        assertEquals(0, showCalls.get());

        // Off-thread callbacks (e.g. coagent-ac binder thread) marshal to main and still do not show.
        Thread bg = new Thread(new Runnable() {
            @Override
            public void run() {
                panel.onAcSignalsChanged();
                panel.onTemperatureChanged();
            }
        }, "coagent-ac");
        bg.start();
        bg.join(2000L);
        ShadowLooper.idleMainLooper();
        assertFalse("off-thread AC callbacks must never auto-popup", panel.isShowing());
        assertEquals("Dialog.show() must never be called by CAN/temp broadcasts", 0, showCalls.get());
    }
}
