package com.android.systemui.statusbar.phone;

import android.app.Dialog;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.Parcel;

import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;
import org.robolectric.shadows.ShadowLooper;

import org.robolectric.util.ReflectionHelpers;

import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = {30}, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
public class AirConditionPanelAutoPopupTest {

    @After
    public void tearDown() {
        AirConditionPanel.destroyIfCreated();
        AcHudPolicy.setShadeOpen(false);
        ReflectionHelpers.setStaticField(AcHudPolicy.class, "sAsyncExecutor", null);
        ReflectionHelpers.setStaticField(AcHudPolicy.class, "sMain", null);
        AcSignalBridge.get().stop();
    }

    private AirConditionPanel createPanel() {
        Context context = RuntimeEnvironment.getApplication();
        AirConditionPanel panel = new AirConditionPanel(context, false) {
            @Override public void refresh() { /* No OEM layouts in this test. */ }
        };
        panel.setDialogForTest(new Dialog(context));
        ReflectionHelpers.setStaticField(AirConditionPanel.class, "sInstance", panel);
        ReflectionHelpers.setStaticField(AcHudPolicy.class, "sAsyncExecutor", (Executor) Runnable::run);
        ReflectionHelpers.setStaticField(AcHudPolicy.class, "sMain", new Handler(Looper.getMainLooper()));
        return panel;
    }

    private void windCallback(int code, int value) throws Exception {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken("com.incall.proxy.ac.IAirConditionCallback");
            data.writeInt(1); // front
            data.writeInt(value);
            data.writeInt(0); // factory ignores display
            assertTrue(AcSignalBridge.get().callbackBinder().transact(code, data, reply, 0));
            reply.readException();
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    @Test
    public void firstAndRepeatedFanCallbacksShowAndExtendTimeout() throws Exception {
        AirConditionPanel panel = createPanel();
        windCallback(5, 3);
        ShadowLooper.idleMainLooper();
        assertTrue(panel.isShowing());
        ShadowLooper.idleMainLooper(2, TimeUnit.SECONDS);
        windCallback(5, 3);
        ShadowLooper.idleMainLooper(2, TimeUnit.SECONDS);
        assertTrue(panel.isShowing());
        ShadowLooper.idleMainLooper(2, TimeUnit.SECONDS);
        assertFalse(panel.isShowing());
        windCallback(5, 3);
        ShadowLooper.idleMainLooper();
        assertTrue(panel.isShowing());
    }

    @Test
    public void shadeSuppressesWindAndModeAloneCanReopen() throws Exception {
        AirConditionPanel panel = createPanel();
        AcHudPolicy.setShadeOpen(true);
        windCallback(5, 3);
        ShadowLooper.idleMainLooper();
        assertFalse(panel.isShowing());
        AcHudPolicy.setShadeOpen(false);
        panel.onAcSignalsChanged();
        assertFalse(panel.isShowing());
        windCallback(6, 2);
        ShadowLooper.idleMainLooper();
        assertTrue(panel.isShowing());
    }

    @Test
    public void unchangedSnapshotsStayQuiet() throws Exception {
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

        // A snapshot without a wind event only establishes the baseline.
        panel.onAcSignalsChanged();
        panel.onTemperatureChanged();
        ShadowLooper.idleMainLooper();
        assertFalse("no baseline popup", panel.isShowing());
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
        assertFalse("off-thread callbacks land on main and stay quiet too", panel.isShowing());
        assertEquals("unchanged state stays quiet", 0, showCalls.get());
    }
}

