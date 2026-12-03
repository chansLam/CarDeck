package com.android.systemui;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent == null ? "null" : intent.getAction();
        Log.i(CarDeckApplication.TAG, "BootReceiver " + action);
        CarDeckApplication.note(context, "BootReceiver " + action);
        // Settings.System survives reboot. Check the live task instead of trusting a foreground
        // marker left behind when power was cut, and launch before any service recovery work.
        boolean homeUp = DesktopWatchdogService.isDesktopForeground(context);
        if (!homeUp) {
            DesktopWatchdogService.startDesktop(context, action);
            try {
                context.startService(new Intent(context, DesktopWatchdogService.class));
            } catch (Throwable t) {
                Log.e(CarDeckApplication.TAG, "BootReceiver start watchdog failed", t);
                CarDeckApplication.note(context, "start watchdog failed " + t);
            }
        } else {
            CarDeckApplication.note(context, "BootReceiver skip watchdog (home already foreground)");
        }
        if (BuildConfig.HAS_SYSTEMUI) {
            startSystemUiWithRetry(context);
        }
        if (BuildConfig.HAS_SYSTEMUI) {
            try {
                String eventId = (intent != null && Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction()))
                        ? "System_Start" : "System_Stop";
                Class.forName("com.wt.statistics.WTClickAgent")
                        .getMethod("onEvent", Context.class, String.class)
                        .invoke(null, context, eventId);
            } catch (Throwable t) {
                Log.w(CarDeckApplication.TAG, "buried point failed", t);
            }
        }
    }

    private static void startSystemUiWithRetry(final Context context) {
        final Context appCtx = context.getApplicationContext() != null
                ? context.getApplicationContext() : context;
        try {
            // Application may already have started the persistent service. An ordinary start
            // preserves that instance. Clear crash backoff only if the delayed health check fails.
            appCtx.startService(SystemUiRecovery.serviceIntent(appCtx));
        } catch (Throwable t) {
            Log.e(CarDeckApplication.TAG, "BootReceiver start SystemUIService failed", t);
            CarDeckApplication.note(appCtx, "start SystemUIService failed " + t);
        }
        // If SystemUIService crashed or its process pid is 0 shortly after boot, retry once.
        com.android.systemui.perf.CarDeckBgPool.scheduleDelayed(new Runnable() {
            @Override
            public void run() {
                try {
                    if (!isSystemUiAlive(appCtx)) {
                        SystemUiRecovery.resetAndStart(appCtx, "boot-retry");
                        CarDeckApplication.note(appCtx, "BootReceiver retried SystemUIService (pid=0)");
                        if (!isSystemUiAlive(appCtx)) {
                            SystemUiRecovery.captureStartFailure(appCtx, "boot-retry-failed");
                        }
                    }
                } catch (Throwable t) {
                    CarDeckApplication.note(appCtx, "BootReceiver retry SystemUIService failed " + t);
                }
            }
        }, 8000L);
    }

    private static boolean isSystemUiAlive(Context ctx) {
        try {
            android.app.ActivityManager am = (android.app.ActivityManager)
                    ctx.getSystemService(Context.ACTIVITY_SERVICE);
            if (am == null) return false;
            java.util.List<android.app.ActivityManager.RunningServiceInfo> list =
                    am.getRunningServices(100);
            if (list == null) return false;
            String pkg = ctx.getPackageName();
            for (android.app.ActivityManager.RunningServiceInfo s : list) {
                if (s != null && s.service != null
                        && pkg.equals(s.service.getPackageName())
                        && s.service.getClassName().contains("SystemUIService")) {
                    return s.pid != 0;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }
}
