package com.android.systemui.notification;

import android.content.Intent;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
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
    private static final String TAG = "CarDeck.NotifListener";
    private static volatile SystemUiNotificationListener sInstance;

    /** Last connected instance, used by the drop-down panel to clear all notifications. */
    public static SystemUiNotificationListener getInstance() {
        return sInstance;
    }

    public void cancelAll() {
        try {
            // cancelAllNotifications() is public since API 18 (only the key-based overload is 21).
            cancelAllNotifications();
            Log.i(TAG, "cancelAllNotifications issued");
        } catch (Throwable t) {
            Log.w(TAG, "cancelAllNotifications failed: " + t);
        }
    }

    /**
     * Clears one notification through the listener's public API 18 call
     * {@link NotificationListenerService#cancelNotification(String, String, int)}; only the
     * key-based overload is API 21. Falls back to the app's deleteIntent.
     */
    public void cancel(NotificationRecord record) {
        if (record == null) {
            return;
        }
        if (record.sbn != null && cancelViaListener(record.sbn)) {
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

    @SuppressWarnings("deprecation")
    private boolean cancelViaListener(StatusBarNotification sbn) {
        try {
            cancelNotification(sbn.getPackageName(), sbn.getTag(), sbn.getId());
            Log.i(TAG, "listener cancel ok for " + sbn.getPackageName() + " id=" + sbn.getId());
            return true;
        } catch (Throwable t) {
            // SecurityException until the listener is registered (or access revoked).
            Log.w(TAG, "listener cancel failed: " + t);
            return false;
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
        mMainHandler.removeCallbacks(mDelayedRefresh);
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
        // On 4.4 the manager registers this listener only after onBind() returns (in its
        // onServiceConnected), so an immediate getActiveNotifications() throws SecurityException.
        // Seed again shortly after binding; onPosted() is keyed, so a double seed is harmless.
        refreshActive();
        mMainHandler.removeCallbacks(mDelayedRefresh);
        mMainHandler.postDelayed(mDelayedRefresh, ACTIVE_REFRESH_DELAY_MS);
        return binder;
    }

    private static final long ACTIVE_REFRESH_DELAY_MS = 400L;
    private final Handler mMainHandler = new Handler(Looper.getMainLooper());
    private final Runnable mDelayedRefresh = new Runnable() {
        @Override
        public void run() {
            if (sInstance == SystemUiNotificationListener.this) {
                refreshActive();
            }
        }
    };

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
        // Silent seed: these were posted before we bound, so no heads-up for them.
        stack.onSeed(active);
    }
}
