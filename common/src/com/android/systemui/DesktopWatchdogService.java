package com.android.systemui;

import android.app.Service;
import android.app.ActivityManager;
import android.content.Context;
import android.content.Intent;
import android.os.IBinder;
import android.util.Log;

/**
 * Runs the desktop bring-up outside the SystemUI process.
 *
 * <p>A head unit that boots to a black screen usually means the framework resolved no HOME at
 * all (stale preferred activity from the previous package, or the factory launcher was removed),
 * so nothing is ever started. This watchdog lives in {@code :watchdog}, retries for a minute
 * after boot and starts {@code HomeActivity} explicitly — it also survives a crash loop of the
 * main process, which is when the desktop matters most.
 */
public class DesktopWatchdogService extends Service {
    private static final int ATTEMPTS = 8;
    private static final long INTERVAL = 4000L;
    private final android.os.Handler handler = new android.os.Handler();
    private int attempts;

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (isDesktopForeground(DesktopWatchdogService.this)) {
                CarDeckApplication.note(DesktopWatchdogService.this, "watchdog: desktop is up");
                finishAndExitWatchdogProcess();
                return;
            }
            startDesktop(DesktopWatchdogService.this, "attempt " + (attempts + 1));
            attempts++;
            if (attempts >= ATTEMPTS) {
                CarDeckApplication.note(DesktopWatchdogService.this,
                        "watchdog: giving up after " + attempts + " attempts");
                finishAndExitWatchdogProcess();
                return;
            }
            handler.postDelayed(this, INTERVAL);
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
        attempts = 0;
        CarDeckApplication.note(this, "watchdog: start");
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

    static boolean isDesktopForeground(Context context) {
        try {
            ActivityManager am = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
            if (am == null) return false;
            java.util.List<ActivityManager.RunningTaskInfo> tasks = am.getRunningTasks(1);
            if (tasks == null || tasks.isEmpty()) return false;
            ActivityManager.RunningTaskInfo task = tasks.get(0);
            return task != null && task.numRunning > 0 && task.topActivity != null
                    && context.getPackageName().equals(task.topActivity.getPackageName())
                    && "com.android.systemui.launcher.HomeActivity".equals(
                            task.topActivity.getClassName());
        } catch (Throwable t) {
            return false;
        }
    }

    static void startDesktop(Context context, String why) {
        try {
            Intent home = new Intent(Intent.ACTION_MAIN);
            home.addCategory(Intent.CATEGORY_HOME);
            home.setClassName(context, "com.android.systemui.launcher.HomeActivity");
            home.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(home);
            CarDeckApplication.note(context, "watchdog: started HomeActivity (" + why + ")");
        } catch (Throwable t) {
            Log.w(CarDeckApplication.TAG, "watchdog start failed", t);
            CarDeckApplication.note(context, "watchdog: start failed " + t);
        }
    }
}
