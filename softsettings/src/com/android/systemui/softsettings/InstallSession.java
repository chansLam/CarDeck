package com.android.systemui.softsettings;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageInstaller;
import android.os.Build;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.OutputStream;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Installs an APK through a {@link PackageInstaller} session, i.e. the bytes are streamed into a
 * staged copy that system_server owns. This is the only path that works when the source file lives
 * in app-private storage or on the FUSE-mounted sd card, which system_server is not allowed to read
 * (Android 5+ SELinux).
 *
 * <p>Only referenced from {@link UpdateInstaller} on API 21+, so the class is never loaded on the
 * 4.4.2 car build that has no sessions at all.
 */
final class InstallSession {
    private static final String TAG = "CarDeck.Update";
    private static final String ACTION_RESULT =
            "com.android.systemui.softsettings.INSTALL_RESULT";
    private static final int INSTALL_REPLACE_EXISTING = 0x00000002;
    private static final int INSTALL_ALLOW_DOWNGRADE = 0x00000080;

    private InstallSession() {}

    /** @return true when the platform reported {@code STATUS_SUCCESS}, false otherwise. */
    static boolean install(Context context, File apk, boolean allowDowngrade) {
        if (Build.VERSION.SDK_INT < 21) {
            return false;
        }
        PackageInstaller installer = context.getPackageManager().getPackageInstaller();
        int sessionId = -1;
        try {
            PackageInstaller.SessionParams params =
                    new PackageInstaller.SessionParams(
                            PackageInstaller.SessionParams.MODE_FULL_INSTALL);
            int flags = INSTALL_REPLACE_EXISTING | (allowDowngrade ? INSTALL_ALLOW_DOWNGRADE : 0);
            setInstallFlags(params, flags);
            sessionId = installer.createSession(params);

            PackageInstaller.Session session = installer.openSession(sessionId);
            try {
                OutputStream out = session.openWrite(apk.getName(), 0, apk.length());
                FileInputStream in = new FileInputStream(apk);
                try {
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        out.write(buf, 0, n);
                    }
                    out.flush();
                    session.fsync(out);
                } finally {
                    in.close();
                    out.close();
                }
            } finally {
                session.close();
            }

            ResultReceiver receiver = new ResultReceiver();
            IntentFilter filter = new IntentFilter(ACTION_RESULT);
            context.registerReceiver(receiver, filter);
            try {
                Intent result = new Intent(ACTION_RESULT);
                result.setPackage(context.getPackageName());
                android.app.PendingIntent pending = android.app.PendingIntent.getBroadcast(
                        context, sessionId, result,
                        android.app.PendingIntent.FLAG_UPDATE_CURRENT
                                | (Build.VERSION.SDK_INT >= 31
                                ? android.app.PendingIntent.FLAG_MUTABLE : 0));
                sessionCommit(installer, sessionId, pending);
                if (!receiver.await(120)) {
                    Log.w(TAG, "install session " + sessionId + " timed out");
                    return false;
                }
                Log.i(TAG, "install session " + sessionId + " status=" + receiver.status
                        + " msg=" + receiver.message);
                return receiver.status == PackageInstaller.STATUS_SUCCESS;
            } finally {
                try {
                    context.unregisterReceiver(receiver);
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "install session failed: " + t);
            if (sessionId >= 0) {
                try {
                    context.getPackageManager().getPackageInstaller()
                            .abandonSession(sessionId);
                } catch (Throwable ignored) {
                }
            }
            return false;
        }
    }

    private static void sessionCommit(PackageInstaller installer, int sessionId,
            android.app.PendingIntent pending) throws Exception {
        PackageInstaller.Session session = installer.openSession(sessionId);
        try {
            session.commit(pending.getIntentSender());
        } finally {
            session.close();
        }
    }

    /** {@code SessionParams.setInstallFlags} is hidden; reflect it so the downgrade flag sticks. */
    private static void setInstallFlags(PackageInstaller.SessionParams params, int flags) {
        try {
            java.lang.reflect.Method method =
                    params.getClass().getMethod("setInstallFlags", int.class);
            method.invoke(params, flags);
            return;
        } catch (Throwable t) {
            Log.w(TAG, "setInstallFlags(" + Integer.toHexString(flags) + ") unavailable: " + t);
        }
        try {
            java.lang.reflect.Field field = params.getClass().getDeclaredField("installFlags");
            field.setAccessible(true);
            field.setInt(params, flags);
            Log.i(TAG, "installFlags set through the hidden field: 0x"
                    + Integer.toHexString(flags));
        } catch (Throwable t) {
            Log.w(TAG, "installFlags field unavailable: " + t);
        }
    }

    private static final class ResultReceiver extends BroadcastReceiver {
        final CountDownLatch latch = new CountDownLatch(1);
        int status = PackageInstaller.STATUS_FAILURE;
        String message;

        boolean await(int seconds) throws InterruptedException {
            return latch.await(seconds, TimeUnit.SECONDS);
        }

        @Override
        public void onReceive(Context context, Intent intent) {
            status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, status);
            message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
            if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                // Standard (non system) installers still get the platform confirmation dialog;
                // show it instead of reporting a failure.
                Intent confirm = intent.getParcelableExtra(Intent.EXTRA_INTENT);
                if (confirm != null) {
                    confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    Log.i(TAG, "install needs user confirmation, showing " + confirm);
                    try {
                        context.startActivity(confirm);
                    } catch (Throwable t) {
                        Log.w(TAG, "cannot show install confirmation: " + t);
                    }
                    return;
                }
            }
            Log.i(TAG, "install result status=" + status + " message=" + message);
            latch.countDown();
        }
    }
}
