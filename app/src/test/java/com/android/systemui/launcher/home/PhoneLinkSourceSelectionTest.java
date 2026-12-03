package com.android.systemui.launcher.home;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

public class PhoneLinkSourceSelectionTest {

    @Test
    public void prefersSavedBondedDeviceEvenWhenAnotherDeviceIsAclConnected() {
        PhoneLinkSource.Device headset = new PhoneLinkSource.Device(
                "HUAWEI FreeBuds 7i", "AA:BB:CC:DD:EE:01", true, true);
        PhoneLinkSource.Device iphone = new PhoneLinkSource.Device(
                "Chans 的iPhone", "AA:BB:CC:DD:EE:02", true, false);

        PhoneLinkSource.Device picked = PhoneLinkSource.pickPreferredBondedDevice(
                Arrays.asList(headset, iphone), "aa:bb:cc:dd:ee:02");

        assertNotNull(picked);
        assertEquals("AA:BB:CC:DD:EE:02", picked.address);
        assertEquals("Chans 的iPhone", picked.name);
    }

    @Test
    public void fallsBackToAclConnectedWhenNoSavedSelection() {
        PhoneLinkSource.Device bondedOnly = new PhoneLinkSource.Device(
                "Old iPhone", "AA:BB:CC:DD:EE:01", true, false);
        PhoneLinkSource.Device active = new PhoneLinkSource.Device(
                "Chans 的iPhone", "AA:BB:CC:DD:EE:02", true, true);

        PhoneLinkSource.Device picked = PhoneLinkSource.pickPreferredBondedDevice(
                Arrays.asList(bondedOnly, active), null);

        assertNotNull(picked);
        assertEquals("AA:BB:CC:DD:EE:02", picked.address);
    }

    @Test
    public void fallsBackToNamedBondedDeviceWhenNoneAclConnected() {
        PhoneLinkSource.Device unnamed = new PhoneLinkSource.Device(
                "AA:BB:CC:DD:EE:01", "AA:BB:CC:DD:EE:01", true, false);
        PhoneLinkSource.Device named = new PhoneLinkSource.Device(
                "Chans 的iPhone", "AA:BB:CC:DD:EE:02", true, false);

        PhoneLinkSource.Device picked = PhoneLinkSource.pickPreferredBondedDevice(
                Arrays.asList(unnamed, named), "11:22:33:44:55:66");

        assertNotNull(picked);
        assertEquals("AA:BB:CC:DD:EE:02", picked.address);
    }

    @Test
    public void returnsNullWhenNoBondedDevicesExist() {
        assertNull(PhoneLinkSource.pickPreferredBondedDevice(
                Collections.<PhoneLinkSource.Device>emptyList(), null));
    }
}
