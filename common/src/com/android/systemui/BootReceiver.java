package com.android.systemui;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

public class BootReceiver extends BroadcastReceiver {
    private static final String ACTION_QUICKBOOT_POWERON = "android.intent.action.QUICKBOOT_POWERON";
    private static final String ACTION_HTC_QUICKBOOT_POWERON = "com.htc.intent.action.QUICKBOOT_POWERON";
    private static final android.os.Handler MAIN_HANDLER =
            new android.os.Handler(android.os.Looper.getMainLooper());

    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent == null ? null : intent.getAction();
        if (!isAllowedAction(action)) {
            Log.w(CarDeckApplication.TAG, "BootReceiver ignored unexpected action: " + action);
            return;
        }
        Log.i(CarDeckApplication.TAG, "BootReceiver " + action);
        CarDeckApplication.note(context, "BootReceiver " + action);
        // Settings.System survives reboot. Check the live task instead of trusting a foreground
        // marker left behind when power was cut, and launch before any service recovery work.
        // Claim HOME before the watchdog opens the desktop, so the home key stays on this
        // app after boot for every module build.
        com.android.systemui.car.HomeRole.claimIfNeeded(context);
        boolean homeUp = DesktopWatchdogService.isDesktopForeground(context);
        if (!homeUp) {
            DesktopWatchdogService.startDesktop(context, action);
        } else {
            CarDeckApplication.note(context, "BootReceiver home already foreground, verifying");
        }
        // Always run the watchdog after boot: a factory launcher often re-fronts itself a few
        // seconds after the first desktop frame, so "already foreground" is not proof of victory.
        // It exits by itself once the desktop is stable, or after its watch window elapses.
        try {
            context.startService(new Intent(context, DesktopWatchdogService.class));
        } catch (Throwable t) {
            Log.e(CarDeckApplication.TAG, "BootReceiver start watchdog failed", t);
            CarDeckApplication.note(context, "start watchdog failed " + t);
        }
        if (BuildConfig.HAS_SYSTEMUI) {
            startSystemUiWithRetry(context);
        }
        if (BuildConfig.HAS_SYSTEMUI) {
            try {
                String eventId = Intent.ACTION_BOOT_COMPLETED.equals(action)
                        ? "System_Start" : "System_Stop";
                Class.forName("com.wt.statistics.WTClickAgent")
                        .getMethod("onEvent", Context.class, String.class)
                        .invoke(null, context, eventId);
            } catch (Throwable t) {
                Log.w(CarDeckApplication.TAG, "buried point failed", t);
            }
        }
        if (isBoot(intent)) {
            scheduleCarPlayAutoConnect(context);
        }
    }

    private static boolean isAllowedAction(String action) {
        return Intent.ACTION_BOOT_COMPLETED.equals(action)
                || Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)
                || ACTION_QUICKBOOT_POWERON.equals(action)
                || ACTION_HTC_QUICKBOOT_POWERON.equals(action);
    }

    private static boolean isBoot(Intent intent) {
        if (intent == null) {
            return false;
        }
        String action = intent.getAction();
        return Intent.ACTION_BOOT_COMPLETED.equals(action)
                || ACTION_QUICKBOOT_POWERON.equals(action)
                || ACTION_HTC_QUICKBOOT_POWERON.equals(action);
    }

    private static Runnable sCarPlayStart;

    /**
     * The settings switch lives in {@code cardeck_carplay_autoconnect}. The CarPlay process
     * receiver is disabled so boot does not start {@code :carplay} just to read a preference.
     * This process already handles boot, and starts the connect service only when the switch is on.
     */
    private static void scheduleCarPlayAutoConnect(final Context context) {
        if (sCarPlayStart != null) {
            MAIN_HANDLER.removeCallbacks(sCarPlayStart);
            sCarPlayStart = null;
        }
        if (!com.android.systemui.ui.CarDeckSettings.isCarPlayAutoConnect(context)) {
            CarDeckApplication.note(context, "BootReceiver CarPlay auto-connect off");
            return;
        }
        final Context appCtx = context.getApplicationContext() != null
                ? context.getApplicationContext() : context;
        sCarPlayStart = new Runnable() {
            @Override
            public void run() {
                sCarPlayStart = null;
                try {
                    Intent launch = new Intent();
                    launch.setClassName(appCtx, "com.android.systemui.carplay.CarPlayConnectService");
                    launch.setAction("com.android.systemui.carplay.CONNECT_START");
                    appCtx.startService(launch);
                    CarDeckApplication.note(appCtx, "BootReceiver started CarPlay auto-connect");
                } catch (Throwable t) {
                    Log.w(CarDeckApplication.TAG, "BootReceiver CarPlay auto-connect failed", t);
                    CarDeckApplication.note(appCtx, "BootReceiver CarPlay auto-connect failed " + t);
                }
            }
        };
        MAIN_HANDLER.postDelayed(sCarPlayStart, 8000L);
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
