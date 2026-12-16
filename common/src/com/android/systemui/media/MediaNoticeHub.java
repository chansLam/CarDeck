package com.android.systemui.media;

import android.app.Notification;
import android.content.ComponentName;
import android.content.Context;
import android.graphics.Bitmap;
import android.os.Bundle;
import android.os.Parcelable;
import android.os.SystemClock;
import android.provider.Settings;
import android.service.notification.StatusBarNotification;
import android.util.Log;
import android.widget.RemoteViews;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;

/**
 * Metadata hub for third-party players on the 4.4 platform.
 *
 * <p>{@code android.media.session} is API 21+, and {@code RemoteController} was removed from recent
 * compile SDKs (though still live at runtime on API 19). This hub merges signals from:
 * <ol>
 *   <li>{@link com.android.systemui.MediaNoticeListener} (standard extras + KitKat custom
 *       {@link RemoteViews} notifications);</li>
 *   <li>{@link KitKatRemoteMediaBridge} (runtime API 19 {@code RemoteController} callbacks and
 *       standard {@code com.android.music.*} broadcasts).</li>
 * </ol>
 */
public final class MediaNoticeHub {

    private static final String TAG = "CarDeck.MediaNotice";
    private static final Object LOCK = new Object();
    /** Package → latest state (newest at the end; bounded so a stray app cannot grow it). */
    private static final List<State> STATES = new ArrayList<State>();
    private static final int MAX_STATES = 8;
    private static final List<Runnable> LISTENERS = new ArrayList<Runnable>();
    /**
     * Packages that have ever posted a media notification or remote control session, even if gone
     * now. Used as one of the signals that a package really is a player (see {@code MusicApps}).
     */
    private static final List<String> SEEN = new ArrayList<String>();
    private static final int MAX_SEEN = 16;
    /** Anonymous remote-control/broadcast state when the sender did not expose a package name. */
    private static State sAnonymousRemote;

    private MediaNoticeHub() {
    }

    /** One player's current state (notification + KitKat RemoteController / music broadcast). */
    public static final class State {
        public String pkg = "";
        public String title = "";
        public String artist = "";
        public Bitmap art;
        public boolean playing;
        public long postedAt;
        public long durationMs;
        public long positionMs;
        public long sampledAt;
        /** True when {@link #playing} came from RemoteController, playstate broadcast, or mediaSession. */
        public boolean playingAuthoritative;
        /** True when updated by KitKat RemoteController (active MediaFocusControl session). */
        public boolean fromRemoteControl;

        public boolean hasTrack() {
            return title != null && title.length() > 0;
        }

        State copy() {
            State c = new State();
            c.pkg = pkg;
            c.title = title;
            c.artist = artist;
            c.art = art;
            c.playing = playing;
            c.postedAt = postedAt;
            c.durationMs = durationMs;
            c.positionMs = positionMs;
            c.sampledAt = sampledAt;
            c.playingAuthoritative = playingAuthoritative;
            c.fromRemoteControl = fromRemoteControl;
            return c;
        }
    }

    /** Clears all hub state (for unit tests). */
    public static void resetForTest() {
        synchronized (LOCK) {
            STATES.clear();
            SEEN.clear();
            LISTENERS.clear();
            sAnonymousRemote = null;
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

    /** Latest state for one package, or null when it has no known media state. */
    public static State stateFor(String pkg) {
        if (pkg == null || pkg.length() == 0) {
            return null;
        }
        synchronized (LOCK) {
            for (int i = STATES.size() - 1; i >= 0; i--) {
                State s = STATES.get(i);
                if (pkg.equals(s.pkg)) {
                    return s.copy();
                }
            }
        }
        return null;
    }

    /** Latest anonymous RemoteController / music-broadcast state (when package name was unknown). */
    public static State anonymousRemoteState() {
        synchronized (LOCK) {
            return sAnonymousRemote == null ? null : sAnonymousRemote.copy();
        }
    }

    /** Latest playing state across all packages (newest first), or null. */
    public static State anyPlaying() {
        synchronized (LOCK) {
            for (int i = STATES.size() - 1; i >= 0; i--) {
                State s = STATES.get(i);
                if (s.playing && s.hasTrack()) {
                    return s.copy();
                }
            }
            if (sAnonymousRemote != null && sAnonymousRemote.playing && sAnonymousRemote.hasTrack()) {
                return sAnonymousRemote.copy();
            }
        }
        return null;
    }

    /**
     * Most recently updated actively-playing third-party state (excluding {@code excludePkg}, e.g.
     * {@code com.wt.music}), preferring an active {@code RemoteController} client.
     */
    public static State latestPlayingThirdParty(String excludePkg) {
        synchronized (LOCK) {
            State fallback = null;
            for (int i = STATES.size() - 1; i >= 0; i--) {
                State s = STATES.get(i);
                if (!s.playing || !s.hasTrack()) {
                    continue;
                }
                if (excludePkg != null && excludePkg.equals(s.pkg)) {
                    continue;
                }
                if (s.fromRemoteControl) {
                    return s.copy();
                }
                if (fallback == null) {
                    fallback = s;
                }
            }
            if (fallback != null) {
                return fallback.copy();
            }
            if (sAnonymousRemote != null && sAnonymousRemote.playing && sAnonymousRemote.hasTrack()) {
                return sAnonymousRemote.copy();
            }
        }
        return null;
    }

    /**
     * Most recently updated third-party state with track metadata (playing or paused), excluding
     * {@code excludePkg}. Prefers {@code RemoteController} sessions over plain notifications.
     */
    public static State latestThirdParty(String excludePkg) {
        synchronized (LOCK) {
            State fallback = null;
            for (int i = STATES.size() - 1; i >= 0; i--) {
                State s = STATES.get(i);
                if (!s.hasTrack()) {
                    continue;
                }
                if (excludePkg != null && excludePkg.equals(s.pkg)) {
                    continue;
                }
                if (s.fromRemoteControl) {
                    return s.copy();
                }
                if (fallback == null) {
                    fallback = s;
                }
            }
            if (fallback != null) {
                return fallback.copy();
            }
            if (sAnonymousRemote != null && sAnonymousRemote.hasTrack()) {
                return sAnonymousRemote.copy();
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
        onPosted(null, sbn);
    }

    public static void onPosted(Context context, StatusBarNotification sbn) {
        if (sbn == null) {
            return;
        }
        State parsed = parse(context, sbn.getPackageName(), sbn.getNotification());
        if (parsed == null) {
            return;
        }
        boolean changed;
        synchronized (LOCK) {
            State existing = findByPackageLocked(parsed.pkg);
            if (existing != null) {
                // Preserve richer RemoteController metadata (artwork, duration, authoritative
                // playback state) when a plain notification reposts the same track without them.
                boolean sameTrack = parsed.title.equals(existing.title);
                if (parsed.art == null && sameTrack && existing.art != null) {
                    parsed.art = existing.art;
                }
                if (parsed.artist.length() == 0 && sameTrack && existing.artist.length() > 0) {
                    parsed.artist = existing.artist;
                }
                if (sameTrack) {
                    parsed.durationMs = existing.durationMs;
                    parsed.positionMs = existing.positionMs;
                    parsed.sampledAt = existing.sampledAt;
                }
                if (existing.playingAuthoritative && !parsed.playingAuthoritative) {
                    parsed.playing = existing.playing;
                    parsed.playingAuthoritative = true;
                }
                if (existing.fromRemoteControl) {
                    parsed.fromRemoteControl = true;
                }
            }
            changed = existing == null || isDifferent(existing, parsed);
            upsertLocked(existing, parsed);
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
        if (pkg == null || pkg.length() == 0) {
            return;
        }
        boolean changed = false;
        synchronized (LOCK) {
            for (int i = STATES.size() - 1; i >= 0; i--) {
                State s = STATES.get(i);
                if (pkg.equals(s.pkg)) {
                    if (s.fromRemoteControl && s.playing) {
                        // RemoteController still reports active playback; don't drop it just
                        // because the player dismissed or rebuilt its notification.
                        continue;
                    }
                    STATES.remove(i);
                    changed = true;
                }
            }
        }
        if (changed) {
            notifyListeners();
        }
    }

    /** Ingests metadata delivered by KitKat {@code RemoteController.onClientMetadataUpdate}. */
    public static void onRemoteMetadata(String pkg, String title, String artist,
            long durationMs, Bitmap art) {
        String cleanPkg = pkg == null ? "" : pkg.trim();
        String cleanTitle = title == null ? "" : title.trim();
        String cleanArtist = artist == null ? "" : artist.trim();
        if (cleanTitle.length() == 0 && art == null && durationMs <= 0) {
            return;
        }
        boolean changed;
        synchronized (LOCK) {
            State existing = cleanPkg.length() > 0 ? findByPackageLocked(cleanPkg) : sAnonymousRemote;
            State next = existing == null ? new State() : existing.copy();
            next.pkg = cleanPkg;
            updateTitle(next, cleanTitle);
            if (art != null) {
                next.art = art;
            }
            if (cleanArtist.length() > 0) {
                next.artist = cleanArtist;
            }
            if (durationMs > 0) {
                next.durationMs = durationMs;
            }
            next.fromRemoteControl = true;
            next.postedAt = System.currentTimeMillis();
            if (next.sampledAt == 0) {
                next.sampledAt = SystemClock.elapsedRealtime();
            }
            changed = existing == null || isDifferent(existing, next);
            if (cleanPkg.length() > 0) {
                // Demote any older RemoteController client so only the active one stays marked.
                clearOtherRemoteFlagsLocked(cleanPkg);
                upsertLocked(existing, next);
            } else {
                sAnonymousRemote = next;
            }
        }
        if (changed) {
            notifyListeners();
        }
    }

    /** Ingests playback state delivered by KitKat {@code RemoteController.onClientPlaybackStateUpdate}. */
    public static void onRemotePlaybackState(String pkg, boolean playing, long positionMs) {
        String cleanPkg = pkg == null ? "" : pkg.trim();
        boolean changed;
        synchronized (LOCK) {
            State existing = cleanPkg.length() > 0 ? findByPackageLocked(cleanPkg) : sAnonymousRemote;
            State next = existing == null ? new State() : existing.copy();
            next.pkg = cleanPkg;
            updatePlayback(next, playing, positionMs);
            next.fromRemoteControl = true;
            next.postedAt = System.currentTimeMillis();
            changed = existing == null || isDifferent(existing, next);
            if (cleanPkg.length() > 0) {
                if (playing) {
                    clearOtherRemoteFlagsLocked(cleanPkg);
                }
                upsertLocked(existing, next);
            } else {
                sAnonymousRemote = next;
            }
        }
        if (changed) {
            notifyListeners();
        }
    }

    /** Called when KitKat {@code RemoteController.onClientChange(true)} clears the active client. */
    public static void onRemoteClientCleared() {
        boolean changed = false;
        synchronized (LOCK) {
            for (State s : STATES) {
                if (s.fromRemoteControl) {
                    s.playing = false;
                    s.fromRemoteControl = false;
                    s.playingAuthoritative = false;
                    changed = true;
                }
            }
            if (sAnonymousRemote != null && sAnonymousRemote.playing) {
                sAnonymousRemote.playing = false;
                changed = true;
            }
        }
        if (changed) {
            notifyListeners();
        }
    }

    /** Unverified legacy metadata cannot select a player, reorder it or change playback. */
    static void supplementMetadata(String pkg, String title, String artist, long durationMs) {
        if (pkg.isEmpty() || title.isEmpty()) return;
        boolean changed = false;
        synchronized (LOCK) {
            State state = findByPackageLocked(pkg);
            if (state == null || state.fromRemoteControl || !title.equals(state.title)) return;
            if (state.artist.isEmpty() && !artist.isEmpty() && artist.length() <= 256) {
                state.artist = artist;
                changed = true;
            }
            if (state.durationMs == 0 && durationMs > 0 && durationMs <= 86400000L) {
                state.durationMs = durationMs;
                changed = true;
            }
        }
        if (changed) notifyListeners();
    }

    /** Only for broadcasts with a framework-identified sender. */
    static void onMusicBroadcast(String pkg, String title, String artist,
            Boolean playing, long durationMs, long positionMs) {
        if (pkg == null || pkg.trim().isEmpty()) return;
        String cleanPkg = pkg.trim();
        String cleanTitle = title == null ? "" : title.trim();
        String cleanArtist = artist == null ? "" : artist.trim();
        if (cleanTitle.length() == 0 && playing == null && positionMs < 0) {
            return;
        }
        boolean changed;
        synchronized (LOCK) {
            State existing = findByPackageLocked(cleanPkg);
            if (existing != null && existing.fromRemoteControl) return;
            if (existing == null && cleanTitle.isEmpty() && playing == null) return;
            State next = existing == null ? new State() : existing.copy();
            next.pkg = cleanPkg;
            updateTitle(next, cleanTitle);
            if (cleanArtist.length() > 0) {
                next.artist = cleanArtist;
            }
            updatePlayback(next, playing, positionMs);
            if (durationMs > 0) {
                next.durationMs = durationMs;
            }
            next.postedAt = System.currentTimeMillis();
            changed = existing == null || isDifferent(existing, next);
            upsertLocked(existing, next);
        }
        if (changed) {
            notifyListeners();
        }
    }

    private static State findByPackageLocked(String pkg) {
        for (int i = STATES.size() - 1; i >= 0; i--) {
            State s = STATES.get(i);
            if (pkg.equals(s.pkg)) {
                return s;
            }
        }
        return null;
    }

    private static void clearOtherRemoteFlagsLocked(String activePkg) {
        for (State s : STATES) {
            if (!activePkg.equals(s.pkg) && s.fromRemoteControl) {
                s.fromRemoteControl = false;
                s.playingAuthoritative = false;
                s.playing = false;
            }
        }
        if (sAnonymousRemote != null) {
            sAnonymousRemote = null;
        }
    }

    private static void upsertLocked(State existing, State parsed) {
        if (existing != null) {
            STATES.remove(existing);
        } else if (STATES.size() >= MAX_STATES) {
            STATES.remove(0);
        }
        STATES.add(parsed);
        if (parsed.pkg.length() > 0 && !SEEN.contains(parsed.pkg)) {
            if (SEEN.size() >= MAX_SEEN) {
                SEEN.remove(0);
            }
            SEEN.add(parsed.pkg);
        }
    }

    private static void updateTitle(State state, String title) {
        if (title.isEmpty() || title.equals(state.title)) return;
        // A playback sample may arrive before the very first title.
        if (state.hasTrack()) {
            state.artist = "";
            state.art = null;
            state.durationMs = 0;
            state.positionMs = 0;
            state.sampledAt = SystemClock.elapsedRealtime();
        }
        state.title = title;
    }

    private static void updatePlayback(State state, Boolean playing, long positionMs) {
        long now = SystemClock.elapsedRealtime();
        if (positionMs >= 0) {
            state.positionMs = positionMs;
            state.sampledAt = now;
        } else if (state.sampledAt == 0 || (playing != null && playing != state.playing)) {
            // Freeze the elapsed part on pause. Metadata alone must not restart the clock.
            if (state.playing && state.sampledAt > 0) {
                state.positionMs += Math.max(0L, now - state.sampledAt);
            }
            state.sampledAt = now;
        }
        if (playing != null) {
            state.playing = playing;
            state.playingAuthoritative = true;
        }
    }

    private static boolean isDifferent(State a, State b) {
        return !a.title.equals(b.title)
                || !a.artist.equals(b.artist)
                || a.playing != b.playing
                || a.playingAuthoritative != b.playingAuthoritative
                || a.fromRemoteControl != b.fromRemoteControl
                || a.durationMs != b.durationMs
                || a.positionMs != b.positionMs
                || a.art != b.art;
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

    static State parse(String pkg, Notification n) {
        return parse(null, pkg, n);
    }

    private static State parse(Context context, String pkg, Notification n) {
        if (pkg == null || pkg.length() == 0 || n == null) {
            return null;
        }
        Bundle extras = n.extras;
        CharSequence title = null;
        CharSequence artist = null;
        Object mediaSession = null;
        Bitmap art = n.largeIcon;
        if (extras != null) {
            title = extras.getCharSequence("android.title");
            artist = extras.getCharSequence("android.text");
            CharSequence sub = extras.getCharSequence("android.subText");
            CharSequence big = extras.getCharSequence("android.bigText");
            mediaSession = extras.get("android.mediaSession");
            if (isBlank(artist) && !isBlank(sub)) {
                artist = sub;
            }
            if (isBlank(artist) && !isBlank(big) && !isBlank(title)) {
                artist = big;
            }
            if (art == null) {
                Parcelable extraIcon = extras.getParcelable("android.largeIcon");
                if (extraIcon instanceof Bitmap) {
                    art = (Bitmap) extraIcon;
                }
            }
        }

        // Media notifications on KitKat carry either the session token or an ongoing / no-clear
        // flag; without one of those a chat/match notification would masquerade as music.
        boolean looking = mediaSession != null
                || (n.flags & Notification.FLAG_ONGOING_EVENT) != 0
                || (n.flags & Notification.FLAG_NO_CLEAR) != 0;
        if (!looking) {
            return null;
        }

        // Navigation and download notifications are also ongoing on KitKat.
        if (mediaSession == null && MusicApps.nameScore(pkg, null) == 0) {
            boolean known;
            synchronized (LOCK) {
                known = SEEN.contains(pkg);
            }
            if (!known && (context == null || !pkg.equals(
                    com.android.systemui.ui.CarDeckSettings.getMediaApp(context)))) {
                return null;
            }
        }

        // KitKat third-party players (酷我 / 酷狗 / 网易云) often build custom RemoteViews without
        // populating Notification.extras. Extract text and artwork from RemoteViews actions.
        if (isBlank(title) || art == null) {
            RemoteViewsData rv = extractRemoteViews(n.bigContentView, n.contentView);
            if (isBlank(title) && rv.title.length() > 0) {
                title = rv.title;
            }
            if (isBlank(artist) && rv.artist.length() > 0) {
                artist = rv.artist;
            }
            if (art == null && rv.art != null) {
                art = rv.art;
            }
        }
        if (isBlank(title) && !isBlank(n.tickerText)) {
            title = n.tickerText;
        }
        if (isBlank(title)) {
            return null;
        }
        State s = new State();
        s.pkg = pkg;
        s.title = title.toString().trim();
        s.artist = artist == null ? "" : artist.toString().trim();
        s.art = art;
        s.playing = (n.flags & Notification.FLAG_ONGOING_EVENT) != 0 || mediaSession != null;
        s.playingAuthoritative = mediaSession != null;
        s.postedAt = System.currentTimeMillis();
        return s;
    }

    private static boolean isBlank(CharSequence cs) {
        return cs == null || cs.toString().trim().length() == 0;
    }

    private static final class RemoteViewsData {
        String title = "";
        String artist = "";
        Bitmap art;
    }

    /**
     * Reads {@code setText} / {@code setImageBitmap} actions recorded inside KitKat custom
     * {@link RemoteViews} without inflating third-party layouts.
     */
    private static RemoteViewsData extractRemoteViews(RemoteViews... views) {
        RemoteViewsData out = new RemoteViewsData();
        if (views == null) {
            return out;
        }
        ArrayList<String> texts = new ArrayList<String>();
        int bestArtArea = 0;
        for (RemoteViews rv : views) {
            if (rv == null) {
                continue;
            }
            try {
                Field actionsField = RemoteViews.class.getDeclaredField("mActions");
                actionsField.setAccessible(true);
                Object raw = actionsField.get(rv);
                if (!(raw instanceof List<?>)) {
                    continue;
                }
                List<?> actions = (List<?>) raw;
                for (Object action : actions) {
                    if (action == null) {
                        continue;
                    }
                    String methodName = readStringField(action, "methodName");
                    if ("setText".equals(methodName)) {
                        Object val = readObjectField(action, "value");
                        if (val instanceof CharSequence) {
                            String text = val.toString().trim();
                            if (text.length() > 0 && !isTimeLike(text) && !texts.contains(text)) {
                                texts.add(text);
                            }
                        }
                    } else if ("setImageBitmap".equals(methodName)) {
                        Object val = readObjectField(action, "value");
                        if (val instanceof Bitmap) {
                            Bitmap bmp = (Bitmap) val;
                            int w = bmp.getWidth();
                            int h = bmp.getHeight();
                            int area = w * h;
                            if (!bmp.isRecycled() && w >= 48 && h >= 48 && area > bestArtArea) {
                                bestArtArea = area;
                                out.art = bmp;
                            }
                        }
                    }
                }
            } catch (Throwable ignored) {
                // Reflection on RemoteViews.mActions is best-effort across Android versions.
            }
        }
        if (texts.size() >= 1) {
            out.title = texts.get(0);
        }
        if (texts.size() >= 2) {
            out.artist = texts.get(1);
        }
        return out;
    }

    private static String readStringField(Object obj, String fieldName) {
        Object val = readObjectField(obj, fieldName);
        return val instanceof String ? (String) val : null;
    }

    private static Object readObjectField(Object obj, String fieldName) {
        Class<?> cls = obj.getClass();
        while (cls != null && cls != Object.class) {
            try {
                Field f = cls.getDeclaredField(fieldName);
                f.setAccessible(true);
                return f.get(obj);
            } catch (NoSuchFieldException ignored) {
                cls = cls.getSuperclass();
            } catch (Throwable ignored) {
                return null;
            }
        }
        return null;
    }

    private static boolean isTimeLike(String text) {
        int len = text.length();
        if (len < 3 || len > 13) {
            return false;
        }
        boolean hasColon = false;
        for (int i = 0; i < len; i++) {
            char c = text.charAt(i);
            if (c == ':') {
                hasColon = true;
            } else if (!Character.isDigit(c) && c != '/' && c != ' ' && c != '-') {
                return false;
            }
        }
        return hasColon;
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
