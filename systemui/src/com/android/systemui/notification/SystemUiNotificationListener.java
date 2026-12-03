package com.android.systemui.notification;

import android.app.Notification;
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
            cancelAllNotifications();
            Log.i(TAG, "cancelAllNotifications issued");
        } catch (Throwable t) {
            Log.w(TAG, "cancelAllNotifications failed: " + t);
        }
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
    public void onListenerConnected() {
        super.onListenerConnected();
        Log.i(TAG, "onListenerConnected");
        NotificationStack stack = NotificationStack.get();
        // Re-seed the stack after a rebind so the status bar rebuilds its icons.
        StatusBarNotification[] active = null;
        try {
            active = getActiveNotifications();
        } catch (Throwable t) {
            Log.w(TAG, "getActiveNotifications failed: " + t);
        }
        if (active != null) {
            for (StatusBarNotification sbn : active) {
                stack.onPosted(sbn);
            }
        }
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
        return super.onBind(intent);
    }
}
