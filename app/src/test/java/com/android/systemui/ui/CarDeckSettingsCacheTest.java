package com.android.systemui.ui;

import android.content.Context;
import android.os.Looper;
import android.provider.Settings;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 30, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
public class CarDeckSettingsCacheTest {

    private Context context;

    @Before
    public void setUp() {
        context = RuntimeEnvironment.getApplication();
        CarDeckSettings.setReadCacheEnabledForTest(true);
    }

    @After
    public void tearDown() {
        CarDeckSettings.setReadCacheEnabledForTest(false);
    }

    @Test
    public void absentKeyKeepsEachCallerDefault() {
        assertEquals(1, CarDeckSettings.getInt(context, "cardeck_cache_missing", 1));
        assertEquals(0, CarDeckSettings.getInt(context, "cardeck_cache_missing", 0));
        assertNull(CarDeckSettings.getString(context, "cardeck_cache_missing_text"));
    }

    @Test
    public void systemWriteAndLocalWriteBothInvalidate() {
        assertEquals(7, CarDeckSettings.getInt(context, "cardeck_cache_probe", 7));
        Settings.System.putInt(context.getContentResolver(), "cardeck_cache_probe", 3);
        // Robolectric does not always deliver Settings provider notifications.
        context.getContentResolver().notifyChange(
                Settings.System.getUriFor("cardeck_cache_probe"), null);
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertEquals(3, CarDeckSettings.getInt(context, "cardeck_cache_probe", 7));

        CarDeckSettings.putInt(context, "cardeck_cache_probe", 5);
        assertEquals(5, CarDeckSettings.getInt(context, "cardeck_cache_probe", 7));
        assertEquals("5", CarDeckSettings.getString(context, "cardeck_cache_probe"));

        CarDeckSettings.putString(context, "cardeck_cache_label", "桌面");
        assertEquals("桌面", CarDeckSettings.getString(context, "cardeck_cache_label"));
        Settings.System.putString(context.getContentResolver(), "cardeck_cache_label", "rail");
        context.getContentResolver().notifyChange(
                Settings.System.getUriFor("cardeck_cache_label"), null);
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertEquals("rail", CarDeckSettings.getString(context, "cardeck_cache_label"));
    }
}
