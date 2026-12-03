package com.android.systemui.recent;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.ComponentName;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = {30}, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
public class ProcessPolicyAndRecentsTest {

    private static final String SELF = "com.android.systemui";

    @Test
    public void recentsIncludesAllCarDeckOnDemandModulesAndExcludesHomeAndRecents() {
        assertFalse(RecentsActivity.shouldIncludeTask(
                new ComponentName(SELF, "com.android.systemui.launcher.HomeActivity"), SELF));
        assertFalse(RecentsActivity.shouldIncludeTask(
                new ComponentName(SELF, "com.android.systemui.recent.RecentsActivity"), SELF));

        assertTrue(RecentsActivity.shouldIncludeTask(
                new ComponentName(SELF, "com.android.systemui.tv.TvActivity"), SELF));
        assertTrue(RecentsActivity.shouldIncludeTask(
                new ComponentName(SELF, "com.android.systemui.softsettings.SettingsActivity"), SELF));
        assertTrue(RecentsActivity.shouldIncludeTask(
                new ComponentName(SELF, "com.android.systemui.carplay.CarPlayHostActivity"), SELF));
        assertTrue(RecentsActivity.shouldIncludeTask(
                new ComponentName("com.autonavi.amapauto", "com.autonavi.amapauto.MainActivity"), SELF));
    }

    @Test
    public void recentsKillProcessMapsOnlyIsolatedChildProcessesNeverCore() {
        assertEquals(":tv", RecentsActivity.resolveKillableChildProcessSuffix(
                new ComponentName(SELF, "com.android.systemui.tv.TvActivity")));
        assertEquals(":softsettings", RecentsActivity.resolveKillableChildProcessSuffix(
                new ComponentName(SELF, "com.android.systemui.softsettings.SettingsActivity")));
        assertEquals(":carplay", RecentsActivity.resolveKillableChildProcessSuffix(
                new ComponentName(SELF, "com.android.systemui.carplay.CarPlayHostActivity")));

        assertNull("Core launcher must NEVER be mapped as killable child process",
                RecentsActivity.resolveKillableChildProcessSuffix(
                        new ComponentName(SELF, "com.android.systemui.launcher.HomeActivity")));
        assertNull("Core systemui/recents must NEVER be mapped as killable child process",
                RecentsActivity.resolveKillableChildProcessSuffix(
                        new ComponentName(SELF, "com.android.systemui.recent.RecentsActivity")));
    }

    @Test
    public void carPlayTaskUsesStableTitle() {
        assertTrue(RecentsActivity.isCarPlayComponent(
                new ComponentName(SELF, "com.android.systemui.carplay.CarPlayHostActivity")));
        assertFalse(RecentsActivity.isCarPlayComponent(
                new ComponentName("com.autonavi.amapauto", "com.autonavi.amapauto.MainActivity")));
    }
}
