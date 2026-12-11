package com.android.systemui.notification;

import android.app.Notification;
import android.service.notification.StatusBarNotification;

/**
 * One live notification in the stack. Mirrors the fields the factory
 * {@code StatusBarNotification} keeps for ranking and icon rendering.
 */
public class NotificationRecord {
    public final String key;
    public final String pkg;
    public final int id;
    public final long postTime;
    public final StatusBarNotification sbn;
    public final Notification notification;

    public NotificationRecord(StatusBarNotification sbn) {
        this.sbn = sbn;
        this.notification = sbn.getNotification();
        this.pkg = sbn.getPackageName();
        this.id = sbn.getId();
        this.key = pkg + "|" + id + "|" + (sbn.getTag() == null ? "" : sbn.getTag());
        this.postTime = sbn.getPostTime();
    }

    /** Synthetic record for emulator demos, where nothing posts a real SBN into this process. */
    public NotificationRecord(String pkg, int id, Notification notification) {
        this.sbn = null;
        this.notification = notification;
        this.pkg = pkg;
        this.id = id;
        this.key = pkg + "|" + id + "|";
        this.postTime = System.currentTimeMillis();
    }

    public CharSequence title() {
        if (notification == null || notification.extras == null) {
            return null;
        }
        return notification.extras.getCharSequence(Notification.EXTRA_TITLE);
    }

    public CharSequence text() {
        if (notification == null || notification.extras == null) {
            return null;
        }
        return notification.extras.getCharSequence(Notification.EXTRA_TEXT);
    }
}
