package com.android.systemui.media;

import android.app.Notification;
import android.content.ComponentName;
import android.content.Context;
import android.graphics.Bitmap;
import android.os.Bundle;
import android.provider.Settings;
import android.service.notification.StatusBarNotification;
import android.util.Log;

import java.util.ArrayList;
import java.util.List;

/**
 * Metadata hub for third-party players on the 4.4 platform.
 *
 * <p>{@code android.media.session} and {@code RemoteController}'s publish API are not usable here
 * (session is API 21, RemoteController is gone from the SDK), so the media card reads the player's
 * own status-bar notification, which is how 酷我 / 酷狗 / QQ音乐 car builds expose title, artist and
 * artwork on KitKat. A notification listener service feeds this hub; the desktop reads the latest
 * state for the package the user picked in the settings tab.
 */
public final class MediaNoticeHub {

    private static final String TAG = "CarDeck.MediaNotice";
    private static final Object LOCK = new Object();
    /** Package → latest notification-derived state (bounded so a stray app cannot grow it). */
    private static final List<State> STATES = new ArrayList<State>();
    private static final int MAX_STATES = 8;
    private static final List<Runnable> LISTENERS = new ArrayList<Runnable>();
    /**
     * Packages that have ever posted a media notification, even if the notification is gone now.
     * Used as one of the signals that a package really is a player (see {@code MusicApps}).
     */
    private static final List<String> SEEN = new ArrayList<String>();
    private static final int MAX_SEEN = 16;

    private MediaNoticeHub() {
    }

    /** One player's current notification state. */
    public static final class State {
        public String pkg = "";
        public String title = "";
        public String artist = "";
        public Bitmap art;
        public boolean playing;
        public long postedAt;

        public boolean hasTrack() {
            return title != null && title.length() > 0;
        }
    }

    public static void addListener(Runnable listener) {
        if (listener == null) {
            return;
        }
        synchronized (LOCK) {
            if (!LISTENERS.contains(listener)) {
                LISTENERS.add(listener);
            }
        }
    }

    public static void removeListener(Runnable listener) {
        synchronized (LOCK) {
            LISTENERS.remove(listener);
        }
    }

    /** Latest state for one package, or null when it has no media notification. */
    public static State stateFor(String pkg) {
        if (pkg == null || pkg.length() == 0) {
            return null;
        }
        synchronized (LOCK) {
            for (State s : STATES) {
                if (pkg.equals(s.pkg)) {
                    return s;
                }
            }
        }
        return null;
    }

    /** True when some player (any package) reports a playing media notification. */
    public static State anyPlaying() {
        synchronized (LOCK) {
            for (State s : STATES) {
                if (s.playing && s.hasTrack()) {
                    return s;
                }
            }
        }
        return null;
    }

    /** Packages that have ever posted a media notification (used as a "this is a player" hint). */
    public static List<String> seenPackages() {
        synchronized (LOCK) {
            return new ArrayList<String>(SEEN);
        }
    }

    public static void onPosted(StatusBarNotification sbn) {
        if (sbn == null) {
            return;
        }
        State parsed = parse(sbn);
        if (parsed == null) {
            return;
        }
        boolean changed;
        synchronized (LOCK) {
            State existing = null;
            for (State s : STATES) {
                if (parsed.pkg.equals(s.pkg)) {
                    existing = s;
                    break;
                }
            }
            changed = existing == null
                    || !parsed.title.equals(existing.title)
                    || !parsed.artist.equals(existing.artist)
                    || parsed.playing != existing.playing
                    || parsed.art != existing.art;
            if (existing != null) {
                STATES.remove(existing);
            } else if (STATES.size() >= MAX_STATES) {
                STATES.remove(0);
            }
            STATES.add(parsed);
            if (!SEEN.contains(parsed.pkg)) {
                if (SEEN.size() >= MAX_SEEN) {
                    SEEN.remove(0);
                }
                SEEN.add(parsed.pkg);
            }
        }
        if (changed) {
            notifyListeners();
        }
    }

    public static void onRemoved(StatusBarNotification sbn) {
        if (sbn == null) {
            return;
        }
        String pkg = sbn.getPackageName();
        boolean changed = false;
        synchronized (LOCK) {
            for (int i = STATES.size() - 1; i >= 0; i--) {
                if (pkg.equals(STATES.get(i).pkg)) {
                    STATES.remove(i);
                    changed = true;
                }
            }
        }
        if (changed) {
            notifyListeners();
        }
    }

    private static void notifyListeners() {
        List<Runnable> copy;
        synchronized (LOCK) {
            copy = new ArrayList<Runnable>(LISTENERS);
        }
        for (Runnable r : copy) {
            try {
                r.run();
            } catch (Throwable t) {
                Log.w(TAG, "media listener failed", t);
            }
        }
    }

    /**
     * Extracts a media state from a notification. Returns null for notifications that are clearly
     * not music (no title from a media-ish notification, no {@code android.mediaSession} token).
     */
    private static State parse(StatusBarNotification sbn) {
        if (sbn == null) {
            return null;
        }
        return parse(sbn.getPackageName(), sbn.getNotification());
    }

    /**
     * Extracts a media state from a notification. Returns null for notifications that are clearly
     * not music (no title from a media-ish notification, no {@code android.mediaSession} token).
     * Package-visible so the JVM unit tests can feed it plain {@link Notification} objects.
     */
    static State parse(String pkg, Notification n) {
        if (pkg == null || pkg.length() == 0 || n == null) {
            return null;
        }
        Bundle extras = n.extras;
        CharSequence title = null;
        CharSequence artist = null;
        CharSequence mediaSession = null;
        if (extras != null) {
            title = extras.getCharSequence("android.title");
            artist = extras.getCharSequence("android.text");
            CharSequence big = extras.getCharSequence("android.bigText");
            mediaSession = extras.getCharSequence("android.mediaSession");
            if (artist == null && big != null && title != null) {
                artist = big;
            }
        }
        if (title == null && n.tickerText != null) {
            title = n.tickerText;
        }
        if (title == null || title.length() == 0) {
            return null;
        }
        // Media notifications on KitKat carry either the session token or an ongoing flag while
        // playing; without one of those a chat/match notification would masquerade as music.
        boolean looking = mediaSession != null
                || (n.flags & Notification.FLAG_ONGOING_EVENT) != 0
                || (n.flags & Notification.FLAG_NO_CLEAR) != 0;
        if (!looking) {
            return null;
        }
        State s = new State();
        s.pkg = pkg;
        s.title = title.toString().trim();
        s.artist = artist == null ? "" : artist.toString().trim();
        s.art = n.largeIcon;
        s.playing = (n.flags & Notification.FLAG_ONGOING_EVENT) != 0 || mediaSession != null;
        s.postedAt = System.currentTimeMillis();
        return s;
    }

    /**
     * Adds our listener component to {@code enabled_notification_listeners} so the platform binds
     * {@link com.android.systemui.MediaNoticeListener}. Requires WRITE_SECURE_SETTINGS, which the
     * platform signature grants; a failure is silent and only costs the third-party metadata.
     */
    public static boolean ensureEnabled(Context context) {
        if (context == null) {
            return false;
        }
        String component = context.getPackageName()
                + "/com.android.systemui.MediaNoticeListener";
        try {
            String current = Settings.Secure.getString(context.getContentResolver(),
                    "enabled_notification_listeners");
            if (current != null && current.contains(component)) {
                return true;
            }
            String next = current == null || current.length() == 0
                    ? component : current + ":" + component;
            Settings.Secure.putString(context.getContentResolver(),
                    "enabled_notification_listeners", next);
            Log.i(TAG, "notification listener enabled -> " + next);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "cannot enable notification listener: " + t);
            return false;
        }
    }

    /** Component name of the listener service, for diagnostics. */
    public static ComponentName listenerComponent(Context context) {
        return new ComponentName(context.getPackageName(),
                "com.android.systemui.MediaNoticeListener");
    }
}
