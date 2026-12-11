package com.android.systemui.launcher.home;

import android.content.Context;
import android.content.Intent;
import android.database.ContentObserver;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.InputDevice;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;

import com.android.systemui.BuildConfig;
import com.android.systemui.CarDeckActions;
import com.android.systemui.gesture.GestureNavigation;
import com.android.systemui.ui.CarDeckSettings;
import com.android.systemui.ui.DesktopRailView;

/**
 * Edge gestures for every module build. The strips live in the launcher process, so they
 * stay up whether or not the SystemUI module is in the package.
 */
public final class DesktopGestures {
    private static final String TAG = "CarDeck.DesktopGestures";
    private static final String KEY_GESTURE = "cardeck_gesture_nav";
    private static final String KEY_HOME = "cardeck_home_foreground";
    private static final String KEY_NAV_RAIL = "cardeck_nav_rail";

    private static GestureNavigation sNav;
    private static ContentObserver sObserver;
    private static Context sContext;
    private static Object sInputManager;
    private static java.lang.reflect.Method sInjectInputEvent;

    private DesktopGestures() {}

    public static void start(Context context) {
        if (context == null) {
            return;
        }
        sContext = context.getApplicationContext() != null
                ? context.getApplicationContext() : context;
        ensureObserver();
        apply();
    }

    private static void ensureObserver() {
        if (sObserver != null || sContext == null) {
            return;
        }
        sObserver = new ContentObserver(new Handler(Looper.getMainLooper())) {
            @Override
            public void onChange(boolean selfChange) {
                apply();
            }
        };
        CarDeckSettings.registerObserver(sContext, KEY_GESTURE, sObserver);
        CarDeckSettings.registerObserver(sContext, KEY_HOME, sObserver);
        CarDeckSettings.registerObserver(sContext, KEY_NAV_RAIL, sObserver);
        CarDeckSettings.registerObserver(sContext, LauncherOnlyChrome.KEY_OEM_NAV_HIDDEN, sObserver);
    }

    private static void apply() {
        if (sContext == null) {
            return;
        }
        boolean enabled = CarDeckSettings.getInt(sContext, KEY_GESTURE, 1) != 0;
        if (!enabled) {
            if (sNav != null) {
                sNav.detach();
                sNav = null;
            }
            return;
        }
        if (sNav == null) {
            sNav = new GestureNavigation(sContext, new GestureNavigation.Callback() {
                @Override
                public void onGestureHome() {
                    injectKey(KeyEvent.KEYCODE_HOME);
                }

                @Override
                public void onGestureBack() {
                    // The desktop is the bottom of the stack and swallows KEYCODE_BACK, so on HOME
                    // the stroke has to resume the app the driver came from.
                    if (isHomeForeground() && openPreviousTask()) {
                        return;
                    }
                    injectKey(KeyEvent.KEYCODE_BACK);
                }

                @Override
                public void onGestureRecents() {
                    openRecents();
                }

                @Override
                public void onGesturePanel() {
                    openPanel();
                }
            });
        }
        sNav.setContentInsetPx(resolveContentInset());
        if (!sNav.isAttached()) {
            sNav.attach();
        }
        boolean home = CarDeckSettings.getInt(sContext, KEY_HOME, 0) != 0;
        sNav.setLeftEdgeEnabled(true);
        sNav.setTopEdgeEnabled(!home);
    }

    /**
     * Keeps gesture strips off a rail that is actually on screen. Our own rail is a child of the
     * desktop window, not a system pane, so the strips may reach x = 0: the left-edge back stroke
     * has to start at the very screen edge even while the rail is visible.
     */
    private static int resolveContentInset() {
        if (!BuildConfig.HAS_SYSTEMUI) {
            // The factory column is only reserved when the operator explicitly asked for it.
            return LauncherOnlyChrome.reserveOemNav(sContext)
                    ? LauncherOnlyChrome.OEM_NAV_PX : 0;
        }
        return 0;
    }

    private static void openRecents() {
        // Full build ships the card-style recents in the SystemUI module; a launcher-only package
        // has no such activity, so fall back to the compact list kept in this module.
        if (!startActivity("com.android.systemui.recent.RecentsActivity")) {
            startActivity("com.android.systemui.launcher.home.RecentsFallbackActivity");
        }
    }

    /** True while the desktop owns the foreground; HomeActivity keeps this setting in sync. */
    private static boolean isHomeForeground() {
        try {
            return CarDeckSettings.getInt(sContext, KEY_HOME, 0) != 0;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * Desktop back: resume the most recent task that is not ours. HOME is the bottom of the stack,
     * so a plain KEYCODE_BACK there is swallowed and the stroke would look dead.
     */
    private static boolean openPreviousTask() {
        try {
            android.app.ActivityManager am = (android.app.ActivityManager)
                    sContext.getSystemService(Context.ACTIVITY_SERVICE);
            if (am == null) {
                return false;
            }
            java.util.List<android.app.ActivityManager.RecentTaskInfo> tasks =
                    am.getRecentTasks(16, android.app.ActivityManager.RECENT_WITH_EXCLUDED);
            for (int i = 0; tasks != null && i < tasks.size(); i++) {
                android.app.ActivityManager.RecentTaskInfo info = tasks.get(i);
                if (info == null || info.baseIntent == null
                        || info.baseIntent.getComponent() == null) {
                    continue;
                }
                String pkg = info.baseIntent.getComponent().getPackageName();
                // API 19 has RecentTaskInfo.id. persistentId is API 21 and throws on this unit.
                if (sContext.getPackageName().equals(pkg) || info.id < 0) {
                    continue;
                }
                am.moveTaskToFront(info.id, 0);
                Log.i(TAG, "back on desktop -> resume "
                        + info.baseIntent.getComponent().flattenToShortString());
                return true;
            }
            // Some platforms hand back only our own tasks; the running list still names the app the
            // driver left behind, which is all this gesture needs.
            java.util.List<android.app.ActivityManager.RunningTaskInfo> running =
                    am.getRunningTasks(16);
            for (int i = 0; running != null && i < running.size(); i++) {
                android.app.ActivityManager.RunningTaskInfo info = running.get(i);
                android.content.ComponentName cn = info == null ? null
                        : (info.topActivity != null ? info.topActivity : info.baseActivity);
                if (cn == null || sContext.getPackageName().equals(cn.getPackageName())) {
                    continue;
                }
                am.moveTaskToFront(info.id, 0);
                Log.i(TAG, "back on desktop -> resume running " + cn.flattenToShortString());
                return true;
            }
            Log.i(TAG, "back on desktop: no other task to resume");
        } catch (Throwable t) {
            Log.i(TAG, "resume previous task failed: " + t.getClass().getSimpleName());
        }
        return false;
    }

    private static boolean startActivity(String className) {
        try {
            Intent intent = new Intent();
            intent.setClassName(sContext, className);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            sContext.startActivity(intent);
            return true;
        } catch (Throwable t) {
            Log.i(TAG, "open " + className + " failed: " + t.getClass().getSimpleName());
            return false;
        }
    }

    private static void openPanel() {
        try {
            Intent intent = new Intent(CarDeckActions.ACTION_PANEL);
            intent.setClassName(sContext, CarDeckActions.SYSTEMUI_SERVICE_CLASS);
            intent.putExtra(CarDeckActions.EXTRA_PANEL_SHOW, true);
            sContext.startService(intent);
        } catch (Throwable t) {
            Log.i(TAG, "shade unavailable: " + t.getClass().getSimpleName());
        }
    }

    private static void injectKey(int code) {
        try {
            Object manager = sInputManager;
            java.lang.reflect.Method inject = sInjectInputEvent;
            if (manager == null || inject == null) {
                Class<?> cls = Class.forName("android.hardware.input.InputManager");
                manager = cls.getMethod("getInstance").invoke(null);
                inject = cls.getMethod(
                        "injectInputEvent", android.view.InputEvent.class, int.class);
                sInputManager = manager;
                sInjectInputEvent = inject;
            }
            if (manager == null || inject == null) {
                return;
            }
            long now = SystemClock.uptimeMillis();
            int flags = KeyEvent.FLAG_FROM_SYSTEM | KeyEvent.FLAG_VIRTUAL_HARD_KEY;
            KeyEvent down = new KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0, 0,
                    KeyCharacterMap.VIRTUAL_KEYBOARD, 0, flags, InputDevice.SOURCE_KEYBOARD);
            KeyEvent up = new KeyEvent(now, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, code, 0, 0,
                    KeyCharacterMap.VIRTUAL_KEYBOARD, 0, flags, InputDevice.SOURCE_KEYBOARD);
            inject.invoke(manager, down, Integer.valueOf(0));
            inject.invoke(manager, up, Integer.valueOf(0));
        } catch (Throwable t) {
            Log.w(TAG, "inject key " + code + " failed: " + t.getClass().getSimpleName());
        }
    }
}
