package com.android.systemui.usb;

import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Environment;
import android.util.Log;

/**
 * Factory {@code StorageNotification} on the public storage broadcasts. A mounted volume posts
 * a notification that opens {@link UsbStorageActivity}; eject and bad-removal clear it.
 */
public final class StorageNotifier {
    private static final String TAG = "CarDeck.Storage";
    private static final int ID_USB = 0x53544f52;

    private static BroadcastReceiver sReceiver;

    private StorageNotifier() {}

    public static synchronized void start(final Context context) {
        if (context == null || sReceiver != null) {
            return;
        }
        BroadcastReceiver receiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context ctx, Intent intent) {
                if (intent == null || intent.getAction() == null) {
                    return;
                }
                String action = intent.getAction();
                if (Intent.ACTION_MEDIA_MOUNTED.equals(action)
                        || "android.intent.action.UMS_CONNECTED".equals(action)) {
                    if (!isPrimaryVolume(intent)) {
                        notifyMounted(ctx);
                    }
                } else if (Intent.ACTION_MEDIA_UNMOUNTED.equals(action)
                        || Intent.ACTION_MEDIA_EJECT.equals(action)
                        || Intent.ACTION_MEDIA_REMOVED.equals(action)
                        || Intent.ACTION_MEDIA_BAD_REMOVAL.equals(action)
                        || "android.intent.action.UMS_DISCONNECTED".equals(action)) {
                    clear(ctx);
                }
            }
        };
        IntentFilter media = new IntentFilter();
        media.addAction(Intent.ACTION_MEDIA_MOUNTED);
        media.addAction(Intent.ACTION_MEDIA_UNMOUNTED);
        media.addAction(Intent.ACTION_MEDIA_EJECT);
        media.addAction(Intent.ACTION_MEDIA_REMOVED);
        media.addAction(Intent.ACTION_MEDIA_BAD_REMOVAL);
        media.addDataScheme("file");
        IntentFilter ums = new IntentFilter();
        ums.addAction("android.intent.action.UMS_CONNECTED");
        ums.addAction("android.intent.action.UMS_DISCONNECTED");
        Context app = context.getApplicationContext() != null
                ? context.getApplicationContext() : context;
        boolean mediaRegistered = false;
        try {
            app.registerReceiver(receiver, media);
            mediaRegistered = true;
            app.registerReceiver(receiver, ums);
            sReceiver = receiver;
        } catch (Throwable t) {
            Log.w(TAG, "register failed: " + t);
            if (mediaRegistered) {
                try {
                    app.unregisterReceiver(receiver);
                } catch (Throwable ignored) {
                }
            }
            sReceiver = null;
        }
    }

    /** The always-mounted external storage is not a USB stick. UMS intents have no file path. */
    private static boolean isPrimaryVolume(Intent intent) {
        if (intent.getData() == null || intent.getData().getPath() == null) {
            return false;
        }
        String path = intent.getData().getPath();
        java.io.File primary = Environment.getExternalStorageDirectory();
        if (primary == null) {
            return false;
        }
        String root = primary.getPath();
        return path.equals(root) || path.startsWith(root + "/");
    }

    public static synchronized void stop(Context context) {
        if (sReceiver == null || context == null) {
            return;
        }
        try {
            Context app = context.getApplicationContext() != null
                    ? context.getApplicationContext() : context;
            for (int i = 0; i < 2; i++) {
                try {
                    app.unregisterReceiver(sReceiver);
                } catch (Throwable ignored) {
                    break;
                }
            }
        } catch (Throwable ignored) {
        }
        sReceiver = null;
    }

    private static void notifyMounted(Context context) {
        try {
            Intent open = new Intent(context, UsbStorageActivity.class);
            open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            PendingIntent pending = PendingIntent.getActivity(context, 0, open, 0);
            Notification.Builder builder = new Notification.Builder(context)
                    .setSmallIcon(android.R.drawable.stat_notify_sdcard)
                    .setContentTitle("USB 存储")
                    .setContentText("点击管理已挂载的存储")
                    .setContentIntent(pending)
                    .setOngoing(true);
            NotificationManager nm = (NotificationManager) context.getSystemService(
                    Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                nm.notify(ID_USB, builder.build());
            }
        } catch (Throwable t) {
            Log.w(TAG, "notify failed: " + t);
        }
    }

    private static void clear(Context context) {
        try {
            NotificationManager nm = (NotificationManager) context.getSystemService(
                    Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                nm.cancel(ID_USB);
            }
        } catch (Throwable ignored) {
        }
    }
}
