package com.android.systemui.carplay;

import org.junit.Test;
import static org.junit.Assert.*;

public class CarPlayTransportTest {
    @Test public void usbDisablesWireless() {
        assertFalse(CarPlayTransport.wirelessEnabled(CarPlayTransport.Mode.USB));
        assertNull(CarPlayTransport.homeTab(CarPlayTransport.Mode.USB));
        assertEquals("usb", CarPlayTransport.wireName(CarPlayTransport.Mode.USB));
    }

    @Test public void directHotspotLanEnableWireless() {
        assertTrue(CarPlayTransport.wirelessEnabled(CarPlayTransport.Mode.DIRECT));
        assertEquals("direct", CarPlayTransport.homeTab(CarPlayTransport.Mode.DIRECT));
        assertEquals("hotspot", CarPlayTransport.homeTab(CarPlayTransport.Mode.HOTSPOT));
        assertEquals("lan", CarPlayTransport.homeTab(CarPlayTransport.Mode.LAN));
        assertEquals("direct", CarPlayTransport.wireName(CarPlayTransport.Mode.DIRECT));
        assertEquals("hotspot", CarPlayTransport.wireName(CarPlayTransport.Mode.HOTSPOT));
        assertEquals("lan", CarPlayTransport.wireName(CarPlayTransport.Mode.LAN));
    }
}
