package com.android.systemui.bridge;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.os.SystemClock;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;
import org.robolectric.util.ReflectionHelpers;

import java.util.ArrayList;
import java.util.List;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 30, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
public class InputBridgeTest {
    private RecordingInputManager manager;

    @Before
    public void setUp() throws Exception {
        manager = new RecordingInputManager();
        ReflectionHelpers.setStaticField(InputBridge.class, "sResolved", true);
        ReflectionHelpers.setStaticField(InputBridge.class, "sInputManager", manager);
        ReflectionHelpers.setStaticField(InputBridge.class, "sInject",
                RecordingInputManager.class.getMethod("injectInputEvent", InputEvent.class, int.class));
    }

    @After
    public void tearDown() {
        ReflectionHelpers.setStaticField(InputBridge.class, "sResolved", false);
        ReflectionHelpers.setStaticField(InputBridge.class, "sInputManager", null);
        ReflectionHelpers.setStaticField(InputBridge.class, "sInject", null);
    }

    @Test
    public void backPressWaitsForDispatchAndSendsMatchingDownAndUp() {
        assertTrue(InputBridge.injectKeyPress(KeyEvent.KEYCODE_BACK));
        assertEquals(2, manager.events.size());
        KeyEvent down = manager.events.get(0);
        KeyEvent up = manager.events.get(1);
        assertEquals(KeyEvent.ACTION_DOWN, down.getAction());
        assertEquals(KeyEvent.ACTION_UP, up.getAction());
        assertEquals(down.getDownTime(), up.getDownTime());
        assertTrue(up.getEventTime() >= down.getEventTime());
        assertTrue(up.getEventTime() <= SystemClock.uptimeMillis());
        for (int index = 0; index < manager.events.size(); index++) {
            KeyEvent event = manager.events.get(index);
            assertEquals(KeyEvent.KEYCODE_BACK, event.getKeyCode());
            assertEquals(InputDevice.SOURCE_KEYBOARD, event.getSource());
            assertEquals(KeyCharacterMap.VIRTUAL_KEYBOARD, event.getDeviceId());
            assertTrue((event.getFlags() & KeyEvent.FLAG_FROM_SYSTEM) != 0);
            assertTrue((event.getFlags() & KeyEvent.FLAG_VIRTUAL_HARD_KEY) != 0);
            assertEquals(1, (int) manager.modes.get(index));
        }
    }

    @Test
    public void failedDispatchIsReportedAndStillReleasesKey() {
        manager.accept = false;
        assertFalse(InputBridge.injectKeyPress(KeyEvent.KEYCODE_BACK));
        assertEquals(2, manager.events.size());
        assertEquals(KeyEvent.ACTION_UP, manager.events.get(1).getAction());
    }

    @Test
    public void legacyAsyncCallersReceiveActualBooleanResult() {
        manager.accept = false;
        assertFalse(InputBridge.injectKeyEvent(KeyEvent.ACTION_DOWN,
                KeyEvent.KEYCODE_BACK, 0, SystemClock.uptimeMillis(), 0));
        assertEquals(0, (int) manager.modes.get(0));
    }

    @Test
    public void permissionDenialDoesNotEscapeIntoGestureHandling() {
        manager.deny = true;
        assertFalse(InputBridge.injectKeyPress(KeyEvent.KEYCODE_BACK));
        assertEquals(2, manager.events.size());
    }

    public static class RecordingInputManager {
        final List<KeyEvent> events = new ArrayList<>();
        final List<Integer> modes = new ArrayList<>();
        boolean accept = true;
        boolean deny;

        public boolean injectInputEvent(InputEvent event, int mode) {
            events.add(new KeyEvent((KeyEvent) event));
            modes.add(mode);
            if (deny) {
                throw new SecurityException("INJECT_EVENTS denied");
            }
            return accept;
        }
    }
}
