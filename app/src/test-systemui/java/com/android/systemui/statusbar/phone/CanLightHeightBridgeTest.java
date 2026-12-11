package com.android.systemui.statusbar.phone;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class CanLightHeightBridgeTest {
    @Test
    public void factoryEnumNamesMapToTickProgress() {
        assertEquals(Integer.valueOf(0), CanLightHeightBridge.stepFor("One"));
        assertEquals(Integer.valueOf(4), CanLightHeightBridge.stepFor("Five"));
        assertEquals(Integer.valueOf(10), CanLightHeightBridge.stepFor("Eleven"));
        assertEquals(Integer.valueOf(3), CanLightHeightBridge.stepFor("3"));
        assertNull(CanLightHeightBridge.stepFor("Invalid"));
        assertNull(CanLightHeightBridge.stepFor("Option_LightHeight"));
        assertTrue(CanLightHeightBridge.ventilateOn("ON"));
        assertFalse(CanLightHeightBridge.ventilateOn("OFF"));
        assertFalse(CanLightHeightBridge.ventilateOn("Inactive"));
    }
}
