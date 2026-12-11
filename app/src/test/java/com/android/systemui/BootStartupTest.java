package com.android.systemui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.app.ActivityManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.Looper;
import android.provider.Settings;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;
import org.robolectric.annotation.LooperMode;
import org.robolectric.shadows.ShadowApplication;

import java.util.Collections;
import java.util.concurrent.TimeUnit;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 30, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
@LooperMode(LooperMode.Mode.PAUSED)
public class BootStartupTest {
    private Context context;
    private ActivityManager activityManager;
    private ShadowApplication application;

    @Before
    public void setUp() {
        context = RuntimeEnvironment.getApplication();
        activityManager = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
        application = Shadows.shadowOf(RuntimeEnvironment.getApplication());
        Shadows.shadowOf(activityManager).setTasks(Collections.emptyList());
    }

    @Test
    public void bootImmediatelyLaunchesHomeDespiteForegroundMarkerFromPreviousBoot() {
        Settings.System.putInt(context.getContentResolver(), "cardeck_home_foreground", 1);

        new BootReceiver().onReceive(context, new Intent(Intent.ACTION_BOOT_COMPLETED));

        Intent home = application.getNextStartedActivity();
        assertNotNull(home);
        // Since 1204k the boot takeover aims at the factory launcher, which still owns HOME.
        assertEquals("com.android.launcherWT.MainActivity", home.getComponent().getClassName());
        assertEquals(Intent.ACTION_MAIN, home.getAction());
        assertTrue(home.hasCategory(Intent.CATEGORY_HOME));
        assertTrue((home.getFlags() & Intent.FLAG_ACTIVITY_NEW_TASK) != 0);
        assertEquals(DesktopWatchdogService.class.getName(),
                application.getNextStartedService().getComponent().getClassName());
        assertNull("A healthy persistent SystemUI must survive the boot broadcast",
                application.getNextStoppedService());
    }

    @Test
    public void bootStartsCarPlayWhenAutoConnectIsOn() {
        Settings.System.putInt(context.getContentResolver(),
                com.android.systemui.ui.CarDeckSettings.KEY_CARPLAY_AUTOCONNECT, 1);
        new BootReceiver().onReceive(context, new Intent(Intent.ACTION_BOOT_COMPLETED));
        assertNull(startedCarPlay());
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(8, TimeUnit.SECONDS);
        Intent carplay = startedCarPlay();
        assertNotNull(carplay);
        assertEquals("com.android.systemui.carplay.CONNECT_START", carplay.getAction());
        assertEquals("com.android.systemui.carplay.CarPlayConnectService",
                carplay.getComponent().getClassName());
    }

    @Test
    public void bootSkipsCarPlayWhenAutoConnectIsOff() {
        Settings.System.putInt(context.getContentResolver(),
                com.android.systemui.ui.CarDeckSettings.KEY_CARPLAY_AUTOCONNECT, 0);
        new BootReceiver().onReceive(context, new Intent(Intent.ACTION_BOOT_COMPLETED));
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(8, TimeUnit.SECONDS);
        assertNull(startedCarPlay());
    }

    private Intent startedCarPlay() {
        Intent intent;
        while ((intent = application.getNextStartedService()) != null) {
            if (intent.getComponent() != null
                    && "com.android.systemui.carplay.CarPlayConnectService"
                    .equals(intent.getComponent().getClassName())) {
                return intent;
            }
        }
        return null;
    }

    @Test
    public void liveHomeTaskSkipsRecoveryEvenIfPersistedFlagIsZero() {
        Settings.System.putInt(context.getContentResolver(), "cardeck_home_foreground", 0);
        setTopActivity("com.android.systemui.launcher.HomeActivity", 1);

        new BootReceiver().onReceive(context, new Intent(Intent.ACTION_BOOT_COMPLETED));

        assertTrue(DesktopWatchdogService.isDesktopForeground(context));
        // A live desktop task means no recovery launch. The watchdog service is still started —
        // since 1204k it always claims the role — but it must not steal focus back on its own.
        assertNull(application.getNextStartedActivity());
    }

    @Test
    public void stoppedHomeTaskAndOtherActivitiesDoNotSuppressRecovery() {
        setTopActivity("com.android.systemui.launcher.HomeActivity", 0);
        assertFalse(DesktopWatchdogService.isDesktopForeground(context));
        setTopActivity("com.android.systemui.softsettings.SettingsActivity", 1);
        assertFalse(DesktopWatchdogService.isDesktopForeground(context));
    }

    @Test
    public void watchdogStartsWithoutInitialFourSecondDelayAndStopsRetryingWhenHomeIsUp() {
        ServiceController<DesktopWatchdogService> controller =
                Robolectric.buildService(DesktopWatchdogService.class).create();
        try {
            controller.get().onStartCommand(new Intent(), 0, 1);
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            assertNotNull("First launch must run without advancing the clock",
                    application.getNextStartedActivity());

            setTopActivity("com.android.systemui.launcher.HomeActivity", 1);
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(4, TimeUnit.SECONDS);
            assertNull(application.getNextStartedActivity());
            assertTrue(Shadows.shadowOf(controller.get()).isStoppedBySelf());
        } finally {
            controller.destroy();
        }
    }

    private void setTopActivity(String className, int running) {
        ActivityManager.RunningTaskInfo task = new ActivityManager.RunningTaskInfo();
        task.numRunning = running;
        task.topActivity = new ComponentName(context.getPackageName(), className);
        Shadows.shadowOf(activityManager).setTasks(Collections.singletonList(task));
    }
}
