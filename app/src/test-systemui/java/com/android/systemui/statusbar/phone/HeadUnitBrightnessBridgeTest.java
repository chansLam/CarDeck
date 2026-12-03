package com.android.systemui.statusbar.phone;

import android.content.Context;
import android.os.Binder;
import android.os.Parcel;
import android.provider.Settings;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = {30}, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
public class HeadUnitBrightnessBridgeTest {

    private Context context;

    @Before
    public void setUp() {
        context = RuntimeEnvironment.getApplication();
    }

    @Test
    public void scaleConversionsMatchOemRange() {
        assertEquals(0, HeadUnitBrightnessBridge.stepToHw(0));
        assertEquals(10, HeadUnitBrightnessBridge.stepToHw(5));
        assertEquals(20, HeadUnitBrightnessBridge.stepToHw(10));
        assertEquals(20, HeadUnitBrightnessBridge.stepToHw(99));
        assertEquals(0, HeadUnitBrightnessBridge.stepToHw(-5));

        assertEquals(0, HeadUnitBrightnessBridge.hwToStep(0));
        assertEquals(5, HeadUnitBrightnessBridge.hwToStep(10));
        assertEquals(10, HeadUnitBrightnessBridge.hwToStep(20));

        assertEquals(0, HeadUnitBrightnessBridge.stepToSystem(0));
        assertEquals(255, HeadUnitBrightnessBridge.stepToSystem(10));
        assertEquals(10, HeadUnitBrightnessBridge.systemToStep(255));
        assertEquals(0, HeadUnitBrightnessBridge.systemToStep(0));
    }

    @Test
    public void setBrightnessCancelsAutoModesAndWritesTx1ToCoagentSettings() {
        final List<int[]> calls = new ArrayList<int[]>();
        Binder fakeBinder = new Binder() {
            @Override
            protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
                data.enforceInterface(HeadUnitBrightnessBridge.IFACE_DESCRIPTOR);
                int arg = data.readInt();
                calls.add(new int[]{code, arg});
                if (reply != null) {
                    reply.writeNoException();
                }
                return true;
            }
        };

        HeadUnitBrightnessBridge bridge = new HeadUnitBrightnessBridge(context);
        bridge.setBinderForTest(fakeBinder);

        boolean ok = bridge.setBrightnessStep(7, true);
        assertTrue(ok);
        assertEquals(3, calls.size());
        // OEM sequence: tx52(false) -> tx24(false) -> tx1(step*2 = 14)
        assertEquals(HeadUnitBrightnessBridge.TX_SET_SCREEN_LIGHT_SWITCH, calls.get(0)[0]);
        assertEquals(0, calls.get(0)[1]);
        assertEquals(HeadUnitBrightnessBridge.TX_SET_BRIGHTNESS_AUTO, calls.get(1)[0]);
        assertEquals(0, calls.get(1)[1]);
        assertEquals(HeadUnitBrightnessBridge.TX_SET_BRIGHTNESS, calls.get(2)[0]);
        assertEquals(14, calls.get(2)[1]);
    }

    @Test
    public void snapshotParsesGetSettingsInfoFromCoagentSettings() {
        Binder fakeBinder = new Binder() {
            @Override
            protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
                data.enforceInterface(HeadUnitBrightnessBridge.IFACE_DESCRIPTOR);
                assertEquals(HeadUnitBrightnessBridge.TX_GET_SETTINGS_INFO, code);
                reply.writeNoException();
                reply.writeInt(1);  // non-null parcelable
                reply.writeInt(16); // 0: currentBrigness = 16 -> step 8
                for (int i = 1; i <= 7; i++) {
                    reply.writeInt(0);
                }
                reply.writeString("MCU-1"); // 8
                reply.writeInt(1); // 9: isBrignessAuto = true
                return true;
            }
        };

        HeadUnitBrightnessBridge bridge = new HeadUnitBrightnessBridge(context);
        bridge.setBinderForTest(fakeBinder);

        HeadUnitBrightnessBridge.Snapshot snap = bridge.snapshot();
        assertTrue(snap.fromHardware);
        assertEquals(16, snap.hwValue);
        assertEquals(8, snap.step);
        assertTrue(snap.auto);
    }

    @Test
    public void nullBinderFallsBackToSettingsSystem() {
        HeadUnitBrightnessBridge bridge = new HeadUnitBrightnessBridge(context);
        bridge.setBinderForTest(null);

        boolean ok = bridge.setBrightnessStep(6, true);
        assertTrue(ok);
        int stored = Settings.System.getInt(context.getContentResolver(),
                Settings.System.SCREEN_BRIGHTNESS, -1);
        assertEquals(HeadUnitBrightnessBridge.stepToSystem(6), stored);

        HeadUnitBrightnessBridge.Snapshot snap = bridge.snapshot();
        assertFalse(snap.fromHardware);
        assertEquals(6, snap.step);
    }
}
