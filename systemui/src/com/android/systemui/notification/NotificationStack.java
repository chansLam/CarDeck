package com.android.systemui.notification;

import android.app.Notification;
import android.service.notification.StatusBarNotification;
import android.util.Log;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Process-wide notification store.
 *
 * <p>The factory keeps its stack inside {@code PhoneStatusBar}; because this build splits the
 * pieces across modules, the store is a singleton that the listener service fills and the
 * status bar / heads-up controllers observe.
 */
public final class NotificationStack {
    private static final String TAG = "CarDeck.NotifStack";

    public interface Listener {
        /** @param added {@code null} when the change was a removal. */
        void onNotificationsChanged(NotificationRecord added, NotificationRecord removed);
    }

    private static final NotificationStack INSTANCE = new NotificationStack();
    private static final Comparator<NotificationRecord> BY_POST_TIME_DESC =
            new Comparator<NotificationRecord>() {
                @Override
                public int compare(NotificationRecord a, NotificationRecord b) {
                    return a.postTime == b.postTime ? 0 : (a.postTime < b.postTime ? 1 : -1);
                }
            };

    private final List<NotificationRecord> mRecords = new ArrayList<>();
    private final List<Listener> mListeners = new CopyOnWriteArrayList<>();
    private final android.os.Handler mMain = new android.os.Handler(android.os.Looper.getMainLooper());

    private NotificationStack() {}

    public static NotificationStack get() {
        return INSTANCE;
    }

    public void addListener(Listener listener) {
        if (listener != null && !mListeners.contains(listener)) {
            mListeners.add(listener);
        }
    }

    public void removeListener(Listener listener) {
        mListeners.remove(listener);
    }

    public synchronized List<NotificationRecord> getActive() {
        return new ArrayList<>(mRecords);
    }

    public synchronized NotificationRecord getLatest() {
        return mRecords.isEmpty() ? null : mRecords.get(0);
    }

    public void onPosted(StatusBarNotification sbn) {
        if (sbn == null || sbn.getNotification() == null) {
            return;
        }
        final NotificationRecord record = new NotificationRecord(sbn);
        NotificationRecord removed = null;
        int total;
        synchronized (this) {
            for (int i = 0; i < mRecords.size(); i++) {
                if (mRecords.get(i).key.equals(record.key)) {
                    removed = mRecords.remove(i);
                    break;
                }
            }
            mRecords.add(record);
            Collections.sort(mRecords, BY_POST_TIME_DESC);
            total = mRecords.size();
        }
        Log.i(TAG, "posted " + record.key + " total=" + total);
        dispatch(record, removed != null && removed.key.equals(record.key) ? removed : null);
    }

    /** Emulator demo path: no SBN available, the record is built straight from a Notification. */
    public void onDemoPosted(String pkg, int id, Notification notification) {
        if (notification == null) {
            return;
        }
        final NotificationRecord record = new NotificationRecord(pkg, id, notification);
        int total;
        synchronized (this) {
            mRecords.add(record);
            Collections.sort(mRecords, BY_POST_TIME_DESC);
            total = mRecords.size();
        }
        Log.i(TAG, "demo posted " + record.key + " total=" + total);
        dispatch(record, null);
    }

    /**
     * Bulk-seeds already-active notifications (listener (re)bind). Records replace existing ones
     * by key and a single {@code (null, null)} change is dispatched, so observers refresh their
     * lists but no heads-up banner fires for notifications the user has already seen.
     */
    public void onSeed(StatusBarNotification[] active) {
        if (active == null || active.length == 0) {
            return;
        }
        int seeded = 0;
        int total;
        synchronized (this) {
            for (int a = 0; a < active.length; a++) {
                StatusBarNotification sbn = active[a];
                if (sbn == null || sbn.getNotification() == null) {
                    continue;
                }
                NotificationRecord record = new NotificationRecord(sbn);
                for (int i = 0; i < mRecords.size(); i++) {
                    if (mRecords.get(i).key.equals(record.key)) {
                        mRecords.remove(i);
                        break;
                    }
                }
                mRecords.add(record);
                seeded++;
            }
            Collections.sort(mRecords, BY_POST_TIME_DESC);
            total = mRecords.size();
        }
        if (seeded > 0) {
            Log.i(TAG, "seeded " + seeded + " total=" + total);
            dispatch(null, null);
        }
    }

    /**
     * True when a change is an in-place update of an already-listed notification (same key):
     * the row is refreshed but no new heads-up banner should pop.
     */
    public static boolean isInPlaceUpdate(NotificationRecord added, NotificationRecord removed) {
        return added != null && removed != null && added.key != null
                && added.key.equals(removed.key);
    }

    public void onRemoved(StatusBarNotification sbn) {
        if (sbn == null) {
            return;
        }
        String key = sbn.getPackageName() + "|" + sbn.getId() + "|"
                + (sbn.getTag() == null ? "" : sbn.getTag());
        NotificationRecord removed = null;
        int total;
        synchronized (this) {
            for (int i = 0; i < mRecords.size(); i++) {
                if (mRecords.get(i).key.equals(key)) {
                    removed = mRecords.remove(i);
                    break;
                }
            }
            total = mRecords.size();
        }
        if (removed != null) {
            Log.i(TAG, "removed " + key + " total=" + total);
            dispatch(null, removed);
        }
    }

    /**
     * Drops one row optimistically, the way the factory hides a swiped/vetoed row before the
     * platform confirms the removal through {@link #onRemoved}.
     */
    public void remove(String key) {
        if (key == null) {
            return;
        }
        NotificationRecord removed = null;
        int total;
        synchronized (this) {
            for (int i = 0; i < mRecords.size(); i++) {
                if (mRecords.get(i).key.equals(key)) {
                    removed = mRecords.remove(i);
                    break;
                }
            }
            total = mRecords.size();
        }
        if (removed != null) {
            Log.i(TAG, "dropped " + key + " total=" + total);
            dispatch(null, removed);
        }
    }

    /**
     * Drops every clearable record the way the factory's clear-all does; ongoing and user-locked
     * notifications stay. The platform call still runs on top of this, this only makes the rows
     * disappear without waiting for the removal callbacks (and without a bound listener service).
     */
    public int clearClearable() {
        int cleared = 0;
        synchronized (this) {
            for (int i = mRecords.size() - 1; i >= 0; i--) {
                NotificationRecord r = mRecords.get(i);
                int flags = r.notification == null ? 0 : r.notification.flags;
                if ((flags & Notification.FLAG_ONGOING_EVENT) == 0
                        && (flags & Notification.FLAG_NO_CLEAR) == 0) {
                    mRecords.remove(i);
                    cleared++;
                }
            }
        }
        if (cleared > 0) {
            Log.i(TAG, "cleared " + cleared + " clearable notifications");
            dispatch(null, null);
        }
        return cleared;
    }

    private void dispatch(final NotificationRecord added, final NotificationRecord removed) {
        if (mListeners.isEmpty()) {
            return;
        }
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            deliverToListeners(added, removed);
        } else {
            mMain.post(new Runnable() {
                @Override
                public void run() {
                    deliverToListeners(added, removed);
                }
            });
        }
    }

    private void deliverToListeners(NotificationRecord added, NotificationRecord removed) {
        for (Listener listener : mListeners) {
            try {
                listener.onNotificationsChanged(added, removed);
            } catch (Throwable t) {
                Log.w(TAG, "listener failed: " + t);
            }
        }
    }
}
