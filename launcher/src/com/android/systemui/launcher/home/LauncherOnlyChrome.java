package com.android.systemui.launcher.home;

import android.content.Context;
import android.graphics.Point;
import android.provider.Settings;
import android.util.Log;
import android.view.Display;
import android.view.WindowManager;

/**
 * Desktop-only install (no CarDeck SystemUI).
 *
 * <p>The firmware keeps a 144 px navigation rail on the left. This class asks the platform to hide
 * that rail; whether the request is honoured depends on the unit, so the desktop must not blindly
 * reserve the 144 px column. If the factory rail really is gone, reserving it would leave a hole
 * and no navigation at all. {@link #reserveOemNav(Context)} therefore measures the display and only
 * reserves the column while a rail still occupies those pixels; otherwise the desktop shows its own
 * embedded {@code DesktopRailView} there.</p>
 *
 * <p>Edge gestures live in {@link DesktopGestures} for every module build.</p>
 */
public final class LauncherOnlyChrome {
    private static final String TAG = "CarDeck.LauncherOnly";
    public static final int OEM_NAV_PX = 144;
    /** {@code StatusBarManager.DISABLE_NAVIGATION} on KitKat. */
    private static final int DISABLE_NAVIGATION = 0x00020000;
    /**
     * Manual override for {@link #reserveOemNav(Context)}: {@code 1} = never reserve (use our rail),
     * {@code 0} = always reserve (factory rail). Absent / {@code -1} = measure at runtime.
     */
    static final String KEY_OEM_NAV_HIDDEN = "cardeck_oem_nav_hidden";
    private static final int OVERRIDE_AUTO = -1;
    /** Anything narrower than this is rounding noise rather than a real 144 px column. */
    private static final int RAIL_MIN_PX = OEM_NAV_PX - 8;
    /** Last probe decision, so the layout-time re-checks do not flood the boot log. */
    private static Boolean sLastRailOnScreen;

    private LauncherOnlyChrome() {}

    public static void start(Context context) {
        hideOemNavigation(context);
    }

    /** True when the desktop should leave the left 144 px for the factory rail. */
    public static boolean reserveOemNav(Context context) {
        int override = OVERRIDE_AUTO;
        try {
            override = Settings.System.getInt(context.getContentResolver(), KEY_OEM_NAV_HIDDEN,
                    OVERRIDE_AUTO);
        } catch (Throwable ignored) {
            // Treat an unreadable setting as auto.
        }
        // The desktop now always owns its own rail, whether or not the firmware still shows one;
        // two rails would overlap and the gesture strip would sit on the factory column. Only an
        // explicit 0 keeps the factory column free.
        if (override == 0) {
            return true;
        }
        // Diagnostic only: report which case we are in without changing the decision.
        factoryNavRailOnScreen(context);
        return false;
    }

    /**
     * Measures the width the system is currently holding back for a left navigation rail: the
     * display's real width minus the app-usable width is exactly that column while the rail is up,
     * and zero once {@code DISABLE_NAVIGATION} took effect.
     */
    static boolean factoryNavRailOnScreen(Context context) {
        try {
            WindowManager wm = (WindowManager) context.getSystemService(Context.WINDOW_SERVICE);
            if (wm == null) {
                return true;
            }
            Display display = wm.getDefaultDisplay();
            Point real = new Point();
            Point usable = new Point();
            display.getRealSize(real);
            display.getSize(usable);
            int gap = real.x - usable.x;
            boolean onScreen = gap >= RAIL_MIN_PX;
            if (sLastRailOnScreen == null || sLastRailOnScreen.booleanValue() != onScreen) {
                sLastRailOnScreen = Boolean.valueOf(onScreen);
                Log.i(TAG, "nav rail probe realW=" + real.x + " usableW=" + usable.x
                        + " gap=" + gap + " factoryRail=" + onScreen);
                com.android.systemui.Diag.data(context, "LAUNCHER_NAV_PROBE",
                        "realW=" + real.x + " usableW=" + usable.x + " gap=" + gap
                                + " factoryRail=" + onScreen);
            }
            return onScreen;
        } catch (Throwable t) {
            // Unknown: keep the historical behaviour of leaving room for the factory rail.
            Log.i(TAG, "nav rail probe failed: " + t.getClass().getSimpleName());
            return true;
        }
    }

    // KitKat OEM service name is absent from the public SDK constants.
    @android.annotation.SuppressLint("WrongConstant")
    private static boolean hideOemNavigation(Context context) {
        try {
            Object statusBar = context.getSystemService("statusbar");
            if (statusBar == null) {
                return false;
            }
            statusBar.getClass().getMethod("disable", int.class)
                    .invoke(statusBar, Integer.valueOf(DISABLE_NAVIGATION));
            Log.i(TAG, "asked StatusBarManager to hide the factory navigation rail");
            return true;
        } catch (Throwable t) {
            Log.i(TAG, "factory navigation rail stays visible: " + t.getClass().getSimpleName());
            return false;
        }
    }
}
