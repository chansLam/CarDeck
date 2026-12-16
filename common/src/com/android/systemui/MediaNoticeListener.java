package com.android.systemui;

import android.content.Intent;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import android.util.Log;

import com.android.systemui.media.KitKatRemoteMediaBridge;
import com.android.systemui.media.MediaNoticeHub;

/**
 * Feeds player notifications into {@link MediaNoticeHub} so the desktop media card can show 酷我 /
 * 酷狗 / QQ音乐 car builds on the 4.4 platform, where there is no {@code MediaSession} API.
 *
 * <p>It is enabled programmatically by {@link MediaNoticeHub#ensureEnabled} through
 * {@code enabled_notification_listeners}; the user never has to open the notification-access page.
 */
public class MediaNoticeListener extends NotificationListenerService {

    private static final String TAG = "CarDeck.MediaNotice";
    private static final long RESEED_DELAY_MS = 400L;
    private static final long RESEED_RETRY_MS = 800L;

    private final Handler mMain = new Handler(Looper.getMainLooper());
    private volatile boolean mBound;
    private boolean mRetried;

    private final Runnable mReseed = new Runnable() {
        @Override
        public void run() {
            if (!mBound) {
                return;
            }
            KitKatRemoteMediaBridge.ensureStarted(MediaNoticeListener.this);
            if (!refreshActive() && !mRetried) {
                mRetried = true;
                mMain.postDelayed(this, RESEED_RETRY_MS);
            }
        }
    };

    @Override
    public IBinder onBind(Intent intent) {
        IBinder binder = super.onBind(intent);
        mBound = true;
        mRetried = false;
        // On API 19, NotificationManagerService registers our listener wrapper in
        // onServiceConnected() *after* onBind() returns. Calling getActiveNotifications()
        // synchronously inside onBind() throws SecurityException, so defer slightly.
        mMain.removeCallbacks(mReseed);
        mMain.postDelayed(mReseed, RESEED_DELAY_MS);
        return binder;
    }

    @Override
    public boolean onUnbind(Intent intent) {
        mBound = false;
        mMain.removeCallbacks(mReseed);
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        mBound = false;
        mMain.removeCallbacks(mReseed);
        super.onDestroy();
    }

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        MediaNoticeHub.onPosted(this, sbn);
    }

    @Override
    public void onNotificationRemoved(StatusBarNotification sbn) {
        MediaNoticeHub.onRemoved(sbn);
    }

    private boolean refreshActive() {
        StatusBarNotification[] active;
        try {
            active = getActiveNotifications();
        } catch (Throwable t) {
            Log.w(TAG, "getActiveNotifications failed: " + t);
            return false;
        }
        if (active == null) {
            return true;
        }
        for (StatusBarNotification sbn : active) {
            MediaNoticeHub.onPosted(this, sbn);
        }
        return true;
    }
}
