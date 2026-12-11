package com.android.systemui;

import android.app.Service;
import android.app.ActivityManager;
import android.content.Context;
import android.content.Intent;
import android.os.IBinder;
import android.os.SystemClock;
import android.util.Log;

/**
 * Runs the desktop bring-up outside the SystemUI process.
 *
 * <p>A head unit that boots to a black screen usually means the framework resolved no HOME at
 * all (stale preferred activity from the previous package, or the factory launcher was removed),
 * so nothing is ever started. This watchdog lives in {@code :watchdog}, retries after boot and
 * starts {@code HomeActivity} explicitly — it also survives a crash loop of the main process,
 * which is when the desktop matters most.</p>
 *
 * <p>On a factory head unit the factory launcher can re-front itself once, right after boot. While a
 * competing home is on top, this process keeps trying until {@link #WATCH_END_MS}. Once our own
 * desktop has stayed in front for {@link #STABLE_TICKS} polls it exits, so a later app the driver
 * opened is not pulled back to home. A non-home screen (an app, or one of our own activities)
 * also ends the watch: the desktop already answers HOME, and stealing focus back would be wrong.</p>
 */
public class DesktopWatchdogService extends Service {
    /** Stop re-fronting after this long; the desktop is expected to stay up by itself after that. */
    private static final long WATCH_END_MS = 60000L;
    /** Spaced bring-up attempts: a factory launcher usually re-fronts once right after boot. */
    private static final long[] START_AT_MS = { 0L, 6000L, 15000L, 30000L, 45000L };
    private static final long POLL_MS = 1500L;
    /** Consecutive ticks with our HomeActivity on top before the watch ends. */
    private static final int STABLE_TICKS = 2;

    private final android.os.Handler handler = new android.os.Handler();
    private int starts;
    private int stableTicks;
    private long startedAtMs;
    private boolean claimed;
    /** True once our HomeActivity was seen on top during this watch window. */
    private boolean sawDesktop;

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (isDesktopForeground(DesktopWatchdogService.this)) {
                sawDesktop = true;
                stableTicks++;
                if (stableTicks >= STABLE_TICKS) {
                    CarDeckApplication.note(DesktopWatchdogService.this, "watchdog: desktop is up");
                    finishAndExitWatchdogProcess();
                    return;
                }
                handler.postDelayed(this, POLL_MS);
                return;
            }
            stableTicks = 0;
            long elapsed = SystemClock.uptimeMillis() - startedAtMs;
            String top = topComponent(DesktopWatchdogService.this);
            String topPkg = topPackage(DesktopWatchdogService.this);
            if (topPkg == null) {
                // Nothing on top yet: the unit is still booting, keep the spaced attempts going.
            } else if (topPkg.equals(getPackageName()) || !isCompetingHome(DesktopWatchdogService.this, topPkg)) {
                // Either one of our own screens (recents) or a normal app the driver just opened:
                // the desktop is installed and answers HOME, so never steal focus back.
                CarDeckApplication.note(DesktopWatchdogService.this,
                        "watchdog: standing down, top=" + top);
                finishAndExitWatchdogProcess();
                return;
            }
            if (!claimed) {
                // Claim as soon as the first tick runs, so the home key resolves here as well; on a
                // firmware that keeps resolving HOME to the factory launcher this also disables
                // that launcher's home component (restored below if the desktop never stays up).
                claimed = true;
                com.android.systemui.car.HomeRole.takeOver(DesktopWatchdogService.this);
            }
            if (starts < START_AT_MS.length && elapsed >= START_AT_MS[starts]) {
                startDesktop(DesktopWatchdogService.this, "attempt " + (starts + 1)
                        + " top=" + topComponent(DesktopWatchdogService.this));
                starts++;
            }
            if (elapsed >= WATCH_END_MS) {
                CarDeckApplication.note(DesktopWatchdogService.this,
                        "watchdog: giving up after " + starts + " starts in " + elapsed + "ms, top="
                                + topComponent(DesktopWatchdogService.this));
                if (!sawDesktop) {
                    // The desktop never came up: hand the home role back to the factory launcher
                    // instead of leaving the unit without any desktop at all.
                    com.android.systemui.car.HomeRole.restoreCompetingHomes(DesktopWatchdogService.this);
                } else {
                    // The desktop did come up earlier, so the takeover stands; re-enabling the
                    // factory launcher here is what used to send the home key back to it.
                    CarDeckApplication.note(DesktopWatchdogService.this,
                            "watchdog: desktop seen earlier, keep takeover");
                }
                finishAndExitWatchdogProcess();
                return;
            }
            handler.postDelayed(this, POLL_MS);
        }
    };

    private void finishAndExitWatchdogProcess() {
        stopSelf();
        // Release :watchdog process once bring-up is complete so only launcher + systemui remain resident.
        handler.postDelayed(new Runnable() {
            @Override
            public void run() {
                String proc = CarDeckApplication.resolveProcessName(DesktopWatchdogService.this);
                if (proc != null && proc.endsWith(":watchdog")) {
                    android.os.Process.killProcess(android.os.Process.myPid());
                }
            }
        }, 500L);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        starts = 0;
        stableTicks = 0;
        claimed = false;
        sawDesktop = false;
        startedAtMs = SystemClock.uptimeMillis();
        CarDeckApplication.note(this, "watchdog: start");
        // Take the home role before looking at what is on top: the desktop can already be
        // foreground on the first tick, and the old code then never touched PackageManager at
        // all, leaving the home key pointed at the factory launcher.
        try {
            com.android.systemui.car.HomeRole.takeOver(this);
        } catch (Throwable t) {
            CarDeckApplication.note(this, "watchdog: takeOver failed " + t);
        }
        handler.removeCallbacks(tick);
        handler.post(tick);
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onDestroy() {
        handler.removeCallbacks(tick);
        super.onDestroy();
    }

    /** Desktop entry points: the module class, plus the factory-launcher name used by -PoemHome. */
    private static final String[] DESKTOP_CLASSES = {
            "com.android.launcherWT.MainActivity",
            "com.android.systemui.launcher.HomeActivity"
    };

    static boolean isDesktopForeground(Context context) {
        try {
            ActivityManager am = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
            if (am == null) return false;
            java.util.List<ActivityManager.RunningTaskInfo> tasks = am.getRunningTasks(1);
            if (tasks == null || tasks.isEmpty()) return false;
            ActivityManager.RunningTaskInfo task = tasks.get(0);
            if (task == null || task.numRunning <= 0 || task.topActivity == null) return false;
            if (!context.getPackageName().equals(task.topActivity.getPackageName())) return false;
            String cls = task.topActivity.getClassName();
            for (int i = 0; i < DESKTOP_CLASSES.length; i++) {
                if (DESKTOP_CLASSES[i].equals(cls)) return true;
            }
            return false;
        } catch (Throwable t) {
            return false;
        }
    }

    /** Foreground component for the boot log, so a failed takeover names the package that won. */
    static String topComponent(Context context) {
        try {
            ActivityManager am = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
            if (am == null) return "?";
            java.util.List<ActivityManager.RunningTaskInfo> tasks = am.getRunningTasks(1);
            if (tasks == null || tasks.isEmpty() || tasks.get(0).topActivity == null) return "?";
            return tasks.get(0).topActivity.flattenToShortString();
        } catch (Throwable t) {
            return "?";
        }
    }

    /** Foreground package, or null while nothing is resumed yet. */
    static String topPackage(Context context) {
        try {
            ActivityManager am = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
            if (am == null) return null;
            java.util.List<ActivityManager.RunningTaskInfo> tasks = am.getRunningTasks(1);
            if (tasks == null || tasks.isEmpty() || tasks.get(0) == null
                    || tasks.get(0).topActivity == null) {
                return null;
            }
            return tasks.get(0).topActivity.getPackageName();
        } catch (Throwable t) {
            return null;
        }
    }

    /** True when {@code pkg} declares a HOME activity, i.e. it can steal the desktop job from us. */
    static boolean isCompetingHome(Context context, String pkg) {
        if (pkg == null || pkg.length() == 0) return false;
        try {
            android.content.pm.PackageManager pm = context.getPackageManager();
            Intent home = new Intent(Intent.ACTION_MAIN);
            home.addCategory(Intent.CATEGORY_HOME);
            java.util.List<android.content.pm.ResolveInfo> list =
                    pm.queryIntentActivities(home, 0);
            for (int i = 0; list != null && i < list.size(); i++) {
                android.content.pm.ActivityInfo ai = list.get(i).activityInfo;
                if (ai != null && pkg.equals(ai.packageName)) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
            // Treat an unreadable package as a normal app rather than fighting it.
        }
        return false;
    }

    static void startDesktop(Context context, String why) {
        for (int i = 0; i < DESKTOP_CLASSES.length; i++) {
            if (startDesktopClass(context, DESKTOP_CLASSES[i], why)) {
                return;
            }
        }
        CarDeckApplication.note(context, "watchdog: no desktop entry point could be started");
    }

    private static boolean startDesktopClass(Context context, String className, String why) {
        try {
            Intent home = new Intent(Intent.ACTION_MAIN);
            home.addCategory(Intent.CATEGORY_HOME);
            home.setClassName(context, className);
            home.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(home);
            CarDeckApplication.note(context, "watchdog: started " + className + " (" + why + ")");
            return true;
        } catch (Throwable t) {
            Log.w(CarDeckApplication.TAG, "watchdog start " + className + " failed", t);
            return false;
        }
    }
}
