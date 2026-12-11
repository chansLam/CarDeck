package com.android.systemui.statusbar.phone;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** The electric-AC detection that decides between the low (gear) and temperature plates. */
public class AcSignalBridgeTest {
    @Test
    public void aZeroLevelIsNotAnElectricAc() {
        // A fuel car answers 0 on the electric channel; the factory never calls that "electric AC".
        assertFalse(AcSignalBridge.electricSupported(0, false));
        assertFalse(AcSignalBridge.electricSupported(-1, false));
    }

    @Test
    public void aRealGearLightsTheLatchAndSurvivesSwitchingOff() {
        assertTrue(AcSignalBridge.electricSupported(7, false));
        // Once seen above zero the variant stays electric even when the HVAC reports 0 after off.
        assertTrue(AcSignalBridge.electricSupported(0, true));
    }
}
