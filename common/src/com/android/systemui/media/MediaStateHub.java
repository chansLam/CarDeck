package com.android.systemui.media;

import android.content.Context;
import android.graphics.Bitmap;
import android.media.AudioManager;
import android.view.KeyEvent;

import java.util.concurrent.CopyOnWriteArrayList;

/** Process-local media state shared by launcher and SystemUI controls. */
public final class MediaStateHub {
    public static final class State {
        public final String title;
        public final String artist;
        public final long positionMs;
        public final long durationMs;
        public final boolean playing;
        public final Bitmap art;
        private final long sampledAt = android.os.SystemClock.elapsedRealtime();

        State(String title, String artist, long positionMs, long durationMs,
                boolean playing, Bitmap art) {
            this.title = title == null ? "" : title;
            this.artist = artist == null ? "" : artist;
            this.positionMs = Math.max(0L, positionMs);
            this.durationMs = Math.max(0L, durationMs);
            this.playing = playing;
            this.art = art;
        }

        public boolean hasTrack() {
            return title.length() > 0;
        }

        public long positionAt(long now) {
            return playbackPosition(positionMs, durationMs, playing, sampledAt, now);
        }
    }

    public interface Listener {
        void onMediaStateChanged(State state);
    }

    private static final CopyOnWriteArrayList<Listener> LISTENERS =
            new CopyOnWriteArrayList<Listener>();
    private static volatile State sState = new State("", "", 0L, 0L, false, null);

    private MediaStateHub() {
    }

    /** Both processes project a sample locally instead of sending periodic progress broadcasts. */
    public static long playbackPosition(long position, long duration, boolean playing,
            long sampledAt, long now) {
        long base = Math.max(0L, position);
        if (duration <= 0) return base;
        if (base >= duration) return duration;
        long elapsed = playing && sampledAt > 0 ? Math.max(0L, now - sampledAt) : 0L;
        return base + Math.min(duration - base, elapsed);
    }

    public static State current() {
        return sState;
    }

    public static void update(String title, String artist, long positionMs, long durationMs,
            boolean playing, Bitmap art) {
        sState = new State(title, artist, positionMs, durationMs, playing, art);
        for (Listener listener : LISTENERS) {
            listener.onMediaStateChanged(sState);
        }
    }

    public static void addListener(Listener listener) {
        if (listener != null) {
            LISTENERS.addIfAbsent(listener);
            listener.onMediaStateChanged(sState);
        }
    }

    public static void removeListener(Listener listener) {
        if (listener != null) {
            LISTENERS.remove(listener);
        }
    }

    public static void dispatchKey(Context context, int keyCode) {
        AudioManager audio = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        if (audio == null) {
            return;
        }
        long now = android.os.SystemClock.uptimeMillis();
        audio.dispatchMediaKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0));
        audio.dispatchMediaKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0));
    }
}
