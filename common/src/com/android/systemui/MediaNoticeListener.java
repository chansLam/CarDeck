package com.android.systemui;

import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;

import com.android.systemui.media.MediaNoticeHub;

/**
 * Feeds player notifications into {@link MediaNoticeHub} so the desktop media card can show 酷我 /
 * 酷狗 / QQ音乐 car builds on the 4.4 platform, where there is no {@code MediaSession} API.
 *
 * <p>It is enabled programmatically by {@link MediaNoticeHub#ensureEnabled} through
 * {@code enabled_notification_listeners}; the user never has to open the notification-access page.
 */
public class MediaNoticeListener extends NotificationListenerService {

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        MediaNoticeHub.onPosted(sbn);
    }

    @Override
    public void onNotificationRemoved(StatusBarNotification sbn) {
        MediaNoticeHub.onRemoved(sbn);
    }
}
