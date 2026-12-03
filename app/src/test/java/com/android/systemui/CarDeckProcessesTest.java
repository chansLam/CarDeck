package com.android.systemui;

import org.junit.Test;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class CarDeckProcessesTest {
    @Test public void packageNameIsDefault() {
        assertTrue(CarDeckProcesses.isDefaultProcess("com.android.systemui", "com.android.systemui"));
    }

    @Test public void avdPackageNameIsDefault() {
        assertTrue(CarDeckProcesses.isDefaultProcess("com.android.systemui.avd", "com.android.systemui.avd"));
    }

    @Test public void namedProcessIsNotDefault() {
        assertFalse(CarDeckProcesses.isDefaultProcess("com.android.systemui:launcher", "com.android.systemui"));
        assertFalse(CarDeckProcesses.isDefaultProcess("com.android.systemui:systemui", "com.android.systemui"));
        assertFalse(CarDeckProcesses.isDefaultProcess("com.android.systemui:softsettings", "com.android.systemui"));
        assertFalse(CarDeckProcesses.isDefaultProcess("com.android.systemui:carplay", "com.android.systemui"));
    }

    @Test public void nullProcessIsNotDefault() {
        assertFalse(CarDeckProcesses.isDefaultProcess(null, "com.android.systemui"));
    }
}