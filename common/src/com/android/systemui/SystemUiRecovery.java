package com.android.systemui;

import android.content.Context;
import android.content.Intent;
import android.util.Log;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileWriter;
import java.io.InputStreamReader;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * CarDeck: brings {@code SystemUIService} back after it died in a crash/restart loop.
 *
 * <p>On KitKat {@code ActiveServices} stops restarting a crashed service after 4 attempts
 * ({@code crashCount>=4}). At that point plain {@code startService()} is silently ignored, so
 * every later launch leaves {@code pid=0} with no new boot-log lines. Dropping the service
 * record with {@code stopService()} first clears that counter and lets the next start go through.
 *
 * <p>When the retries still fail, {@link #captureStartFailure} persists the last logcat buffer
 * (the crash stack has usually rotated out of the 500-line tail by the time a report is exported)
 * into {@code /sdcard/CarDeck/systemui-start-fail.log}, which the diagnostic report bundles.
 */
public final class SystemUiRecovery {

    private static final String TAG = "CarDeck.SystemUI";
    public static final String FAILURE_LOG = "systemui-start-fail.log";

    private SystemUiRecovery() {
    }

    public static Intent serviceIntent(Context context) {
        return new Intent().setClassName(context, CarDeckActions.SYSTEMUI_SERVICE_CLASS);
    }

    /** Clears AMS crash backoff (if any) and starts the service again. */
    public static void resetAndStart(Context context, String trigger) {
        if (context == null) return;
        Context appCtx = context.getApplicationContext() != null
                ? context.getApplicationContext() : context;
        if (CarDeckApplication.isMultiDexBlockedThisBoot()) {
            Log.w(TAG, "skip SystemUIService restart (" + trigger
                    + "): MultiDex blocked this boot; see /sdcard/CarDeck/" + FAILURE_LOG);
            CarDeckApplication.note(appCtx, "SystemUIService restart skipped (" + trigger
                    + "): multidex-blocked-this-boot");
            return;
        }
        Intent intent = serviceIntent(appCtx);
        try {
            // Only meaningful when the service record is stuck in "gave up restarting" state.
            appCtx.stopService(intent);
        } catch (Throwable t) {
            Log.w(TAG, "stopService before restart failed (" + trigger + ")", t);
        }
        try {
            appCtx.startService(intent);
            CarDeckApplication.note(appCtx, "SystemUIService restart requested (" + trigger + ")");
        } catch (Throwable t) {
            Log.e(TAG, "startService failed (" + trigger + ")", t);
            CarDeckApplication.note(appCtx, "SystemUIService start failed (" + trigger + ") " + t);
        }
    }

    /** Dumps logcat + dumpsys service state so the next diagnostic report contains the crash. */
    public static void captureStartFailure(Context context, String reason) {
        if (context == null) return;
        Context appCtx = context.getApplicationContext() != null
                ? context.getApplicationContext() : context;
        File dir = new File(android.os.Environment.getExternalStorageDirectory(), "CarDeck");
        if (!dir.isDirectory() && !dir.mkdirs()) {
            Log.w(TAG, "cannot create " + dir);
            return;
        }
        File out = new File(dir, FAILURE_LOG);
        StringBuilder sb = new StringBuilder(64 * 1024);
        sb.append("\n=== SystemUI start failure ===\n");
        sb.append("time=").append(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
                .format(new Date()))
                .append(" reason=").append(reason)
                .append(" pid=").append(android.os.Process.myPid())
                .append('\n');
        sb.append("--- dumpsys activity services com.android.systemui ---\n");
        sb.append(exec(new String[]{"dumpsys", "activity", "services", "com.android.systemui"}, 4000));
        sb.append("--- logcat main+system (last 600) ---\n");
        sb.append(exec(new String[]{"logcat", "-v", "threadtime", "-d", "-b", "main", "-b", "system",
                "-t", "600"}, 8000));
        FileWriter writer = null;
        try {
            writer = new FileWriter(out, true);
            writer.write(sb.toString());
            writer.flush();
        } catch (Throwable t) {
            Log.w(TAG, "write " + out + " failed", t);
        } finally {
            if (writer != null) {
                try { writer.close(); } catch (Throwable ignored) {}
            }
        }
        CarDeckApplication.note(appCtx, "SystemUI start failure captured -> " + out);
    }

    private static String exec(String[] cmd, long timeoutMs) {
        Process proc = null;
        BufferedReader reader = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectErrorStream(true);
            proc = pb.start();
            reader = new BufferedReader(new InputStreamReader(proc.getInputStream(), "UTF-8"));
            StringBuilder sb = new StringBuilder(16 * 1024);
            String line;
            long deadline = System.currentTimeMillis() + timeoutMs;
            while ((line = reader.readLine()) != null) {
                sb.append(line).append('\n');
                if (System.currentTimeMillis() > deadline) break;
            }
            return sb.toString();
        } catch (Throwable t) {
            return "[" + cmd[0] + " failed: " + t + "]\n";
        } finally {
            if (reader != null) {
                try { reader.close(); } catch (Throwable ignored) {}
            }
            if (proc != null) {
                try { proc.getOutputStream().close(); } catch (Throwable ignored) {}
                try { proc.getErrorStream().close(); } catch (Throwable ignored) {}
                try { proc.getInputStream().close(); } catch (Throwable ignored) {}
                try { proc.destroy(); } catch (Throwable ignored) {}
            }
        }
    }
}
