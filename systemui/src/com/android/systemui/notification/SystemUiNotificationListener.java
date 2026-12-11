package com.android.systemui.notification;

import android.app.NotificationManager;
import android.content.Intent;
import android.os.IBinder;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import android.util.Log;

/**
 * Fills {@link NotificationStack} from the platform notification listener.
 *
 * <p>Needs "notification access" for the package (Settings → 通知使用权), the same prerequisite
 * the factory SystemUI satisfies through its platform UID. The service is declared in the
 * manifest with {@code BIND_NOTIFICATION_LISTENER_SERVICE}.
 */
public class SystemUiNotificationListener extends NotificationListenerService {
    private static final String TAG = "CarDeck.NotificationListener";
    private static volatile SystemUiNotificationListener sInstance;

    /** Last connected instance, used by the drop-down panel to clear all notifications. */
    public static SystemUiNotificationListener getInstance() {
        return sInstance;
    }

    public void cancelAll() {
        try {
            // cancelAllNotifications() is API 21. Reflect so this class still verifies on 4.4.
            NotificationListenerService.class.getMethod("cancelAllNotifications").invoke(this);
            Log.i(TAG, "cancelAllNotifications issued");
        } catch (Throwable t) {
            Log.w(TAG, "cancelAllNotifications failed: " + t);
        }
    }

    /**
     * Clears one notification through the hidden manager call. This package runs as the platform
     * uid, so the signature permission is held. The listener's own cancel API is API 21.
     */
    public void cancel(NotificationRecord record) {
        if (record == null) {
            return;
        }
        if (record.sbn != null && cancelViaManager(record.sbn)) {
            return;
        }
        if (record.notification != null && record.notification.deleteIntent != null) {
            try {
                record.notification.deleteIntent.send();
                Log.i(TAG, "deleteIntent " + record.key);
            } catch (Throwable t) {
                Log.w(TAG, "deleteIntent failed: " + t);
            }
        }
    }

    private boolean cancelViaManager(StatusBarNotification sbn) {
        try {
            NotificationManager nm =
                    (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            String[] names = {"cancelNotificationWithTag", "cancelNotification"};
            for (String name : names) {
                try {
                    java.lang.reflect.Method m = NotificationManager.class.getDeclaredMethod(
                            name, String.class, String.class, int.class, int.class);
                    m.setAccessible(true);
                    m.invoke(nm, sbn.getPackageName(), sbn.getTag(), sbn.getId(),
                            sbn.getUserId());
                    Log.i(TAG, "manager." + name + " ok for " + sbn.getPackageName());
                    return true;
                } catch (NoSuchMethodException ignored) {
                    // try the next shape
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "manager cancel failed: " + t);
        }
        return false;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        sInstance = this;
        Log.i(TAG, "onCreate");
    }

    @Override
    public void onDestroy() {
        if (sInstance == this) {
            sInstance = null;
        }
        super.onDestroy();
    }

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        NotificationStack.get().onPosted(sbn);
    }

    @Override
    public void onNotificationRemoved(StatusBarNotification sbn) {
        NotificationStack.get().onRemoved(sbn);
    }

    @Override
    public IBinder onBind(Intent intent) {
        IBinder binder = super.onBind(intent);
        refreshActive();
        return binder;
    }

    /** API 18 has no {@code onListenerConnected}. Re-seed after bind instead. */
    private void refreshActive() {
        NotificationStack stack = NotificationStack.get();
        StatusBarNotification[] active = null;
        try {
            active = getActiveNotifications();
        } catch (Throwable t) {
            Log.w(TAG, "getActiveNotifications failed: " + t);
        }
        if (active == null) {
            return;
        }
        for (int i = 0; i < active.length; i++) {
            stack.onPosted(active[i]);
        }
    }
}
