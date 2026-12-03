package com.android.systemui.statusbar.phone;

import android.os.IBinder;
import android.os.Parcel;

import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = {30}, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
public class AcSignalBridgePowerTest {

    private static final String CALLBACK_DESCRIPTOR = "com.incall.proxy.ac.IAirConditionCallback";

    @After
    public void tearDown() {
        AcSignalBridge.get().stop();
    }

    @Test
    public void writePowerParcelEncodesFrontOnAndFromSpeechFlags() {
        Parcel onParcel = Parcel.obtain();
        try {
            AcSignalBridge.writePowerParcel(onParcel, true, true, true);
            onParcel.setDataPosition(0);
            assertEquals(1, onParcel.readInt()); // isFront=true
            assertEquals(1, onParcel.readInt()); // on=true
            assertEquals(1, onParcel.readInt()); // fromSpeech=true
        } finally {
            onParcel.recycle();
        }

        Parcel offParcel = Parcel.obtain();
        try {
            AcSignalBridge.writePowerParcel(offParcel, true, false, true);
            offParcel.setDataPosition(0);
            assertEquals(1, offParcel.readInt()); // isFront=true
            assertEquals(0, offParcel.readInt()); // on=false
            assertEquals(1, offParcel.readInt()); // fromSpeech=true
        } finally {
            offParcel.recycle();
        }
    }

    @Test
    public void powerCallback0x15UpdatesMainPowerWithoutCompressor0x8Clobbering() throws Exception {
        AcSignalBridge bridge = AcSignalBridge.get();
        IBinder cb = bridge.callbackBinder();

        // 0x15 onPowerStateChanged(isFront=true, on=true, display=0) -> isAcOn() = true
        sendCallback(cb, 0x15, new int[]{1, 1, 0});
        assertTrue(bridge.isAcOn());

        // 0x8 onACStateChanged(on=false, display=0) -> compressor off, main HVAC power stays ON
        sendCallback(cb, 0x8, new int[]{0, 0});
        assertFalse(bridge.isCompressorOn());
        assertTrue("tx8 compressor state must not overwrite HVAC main power", bridge.isAcOn());

        // 0x8 onACStateChanged(on=true, display=0) -> compressor on
        sendCallback(cb, 0x8, new int[]{1, 0});
        assertTrue(bridge.isCompressorOn());

        // 0x15 onPowerStateChanged(isFront=true, on=false, display=0) -> main power OFF
        sendCallback(cb, 0x15, new int[]{1, 0, 0});
        assertFalse(bridge.isAcOn());
    }

    private static void sendCallback(IBinder cb, int code, int[] args) throws Exception {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(CALLBACK_DESCRIPTOR);
            for (int v : args) {
                data.writeInt(v);
            }
            assertTrue(cb.transact(code, data, reply, 0));
            reply.readException();
        } finally {
            data.recycle();
            reply.recycle();
        }
    }
}
