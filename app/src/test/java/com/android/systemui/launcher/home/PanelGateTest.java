package com.android.systemui.launcher.home;

import android.app.Application;
import android.content.Intent;
import android.os.SystemClock;

import com.android.systemui.BuildConfig;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;
import org.robolectric.shadows.ShadowApplication;

import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.shadows.ShadowLooper.idleMainLooper;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = {30}, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
public class PanelGateTest {

    private Application app;
    private ShadowApplication shadowApp;

    @Before
    public void setUp() {
        app = RuntimeEnvironment.getApplication();
        shadowApp = Shadows.shadowOf(app);
        shadowApp.clearStartedServices();
        PanelGate.resetForTest();
    }

    @Test
    public void duplicateShowWithinDebounceWindowIsDropped() {
        PanelGate.show(app);
        PanelGate.show(app);
        PanelGate.show(app);

        if (!BuildConfig.HAS_SYSTEMUI) {
            assertNull("PanelGate must be a no-op when SystemUI is excluded",
                    shadowApp.getNextStartedService());
            PanelGate.hide(app);
            assertNull("PanelGate.hide must also be a no-op when SystemUI is excluded",
                    shadowApp.getNextStartedService());
            return;
        }

        Intent first = shadowApp.getNextStartedService();
        assertNotNull(first);
        assertTrue(first.getBooleanExtra("show", false));
        assertNull("duplicate show within 250ms must be debounced", shadowApp.getNextStartedService());

        // Switching direction (hide) is allowed immediately.
        PanelGate.hide(app);
        Intent hide = shadowApp.getNextStartedService();
        assertNotNull(hide);
        assertEquals(false, hide.getBooleanExtra("show", true));

        // After advancing past debounce window, same direction is allowed again.
        idleMainLooper(PanelGate.DEBOUNCE_MS + 50L, TimeUnit.MILLISECONDS);
        PanelGate.hide(app);
        assertNotNull(shadowApp.getNextStartedService());
    }
}
