package com.android.systemui.launcher.home;

import android.content.Context;

import com.android.systemui.BuildConfig;
import com.android.systemui.car.CarApp;
import com.android.systemui.car.DesktopApps;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = {30}, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
public class DesktopAppsModuleTest {

    private Context context;

    @Before
    public void setUp() {
        context = RuntimeEnvironment.getApplication();
    }

    @Test
    public void optionalModuleTilesMatchBuildConfigFlags() {
        List<CarApp> tiles = DesktopApps.load(context);
        Set<String> ids = new HashSet<>();
        for (CarApp app : tiles) {
            ids.add(app.id);
        }

        assertTrue("Desktop settings tile must always be present", ids.contains("act:desktop_settings"));
        assertTrue("Built-in browser tile must never be present", !ids.contains("act:cardeck_browser"));
        assertEquals("TV tile visibility must match BuildConfig.HAS_TV",
                BuildConfig.HAS_TV, ids.contains("act:cardeck_tv"));
    }
}
