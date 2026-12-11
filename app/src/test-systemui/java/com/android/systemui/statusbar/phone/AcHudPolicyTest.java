package com.android.systemui.statusbar.phone;

import com.android.systemui.car.CarPackages;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class AcHudPolicyTest {
    @Test
    public void factoryGatesHoldThePlate() {
        // Factory AirConditionPanel.setDialogShow never draws before IS_OPENED_STATUS is set.
        assertFalse(AcHudPolicy.allow(null, "MUSIC", 0, 1, false, "high", false));
        assertTrue(AcHudPolicy.allow(null, "MUSIC", 0, 1, true, "high", false));
        assertFalse(AcHudPolicy.allow(CarPackages.AIR_CONDITIONER, "MUSIC", 0, 1, true, "high", false));
        assertFalse(AcHudPolicy.allow("com.android.systemui", "BTPHONE", 0, 1, true, "high", false));
        assertFalse(AcHudPolicy.allow("com.android.systemui", "TBOX", 0, 1, true, "low", false));
        assertFalse(AcHudPolicy.allow("com.android.systemui", "MUSIC", AcHudPolicy.ACC_OFF_BIT, 1, true, "high", false));
        assertFalse(AcHudPolicy.allow("com.android.systemui", "MUSIC", 0, 0, true, "high", false));
        assertFalse(AcHudPolicy.allow("com.android.systemui", "MUSIC", 0, 1, true, "high", true));
        assertFalse(AcHudPolicy.allow("com.android.systemui", "MUSIC", 0, 1, true, "medium", true));
        assertTrue(AcHudPolicy.allow("com.android.systemui", "MUSIC", 0, 1, true, "low", true));
    }

    @Test
    public void manualFanChangeEscapesTheAutoMuteOnly() {
        // Turning the fan by hand leaves AUTO, so the high/medium AUTO mute must not hide the plate.
        assertTrue(AcHudPolicy.allow("com.android.systemui", "MUSIC", 0, 1, true, "medium", true, true));
        assertTrue(AcHudPolicy.allow("com.android.systemui", "MUSIC", 0, 1, true, "high", true, true));
        // Every other factory gate still wins over the manual-fan escape.
        assertFalse(AcHudPolicy.allow("com.android.systemui", "MUSIC", 0, 1, false, "high", true, true));
        assertFalse(AcHudPolicy.allow(CarPackages.AIR_CONDITIONER, "MUSIC", 0, 1, true, "high", false, true));
        assertFalse(AcHudPolicy.allow("com.android.systemui", "BTPHONE", 0, 1, true, "high", false, true));
        assertFalse(AcHudPolicy.allow("com.android.systemui", "MUSIC", AcHudPolicy.ACC_OFF_BIT, 1,
                true, "high", false, true));
        assertFalse(AcHudPolicy.allow("com.android.systemui", "MUSIC", 0, 0, true, "high", false, true));
    }
}
