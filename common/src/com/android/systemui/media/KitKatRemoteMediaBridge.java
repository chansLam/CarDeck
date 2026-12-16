package com.android.systemui.media;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Bitmap;
import android.media.AudioManager;
import android.media.MediaMetadataRetriever;
import android.os.Build;
import android.os.Looper;
import android.util.Log;
import android.view.KeyEvent;

import com.android.systemui.Diag;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;

/**
 * Bridges Android 4.4 (KitKat) third-party music metadata, artwork, and authoritative play/pause
 * state into {@link MediaNoticeHub}.
 *
 * <p>{@code android.media.RemoteController} was introduced in API 19 for notification listeners
 * (delivering exact track title, artist, album art bitmap, duration, position, and playback state
 * from 酷我 / 酷狗 / 网易云 / QQ音乐), then removed from modern compile SDKs. We bind it at runtime
 * via reflection + dynamic {@link Proxy} so it compiles cleanly under SDK 37 while working
 * natively on the API 19 head unit. Standard {@code com.android.music.*} broadcasts are also
 * observed as a zero-permission complement.
 */
public final class KitKatRemoteMediaBridge {

    private static final String TAG = "CarDeck.RemoteMedia";
    private static final int ART_PX = 196;

    // android.media.RemoteControlClient playback states (stable since API 14).
    private static final int PLAYSTATE_PLAYING = 3;
    private static final int PLAYSTATE_BUFFERING = 8;
    // android.media.MediaMetadataEditor.BITMAP_KEY_ARTWORK (stable since API 19).
    private static final int BITMAP_KEY_ARTWORK = 100;

    private static final String ACTION_META_CHANGED = "com.android.music.metachanged";
    private static final String ACTION_PLAYSTATE_CHANGED = "com.android.music.playstatechanged";
    private static final String ACTION_PLAYBACK_COMPLETE = "com.android.music.playbackcomplete";

    private static final Object LOCK = new Object();
    private static boolean sBroadcastRegistered;
    private static volatile boolean sRemoteRegistered;
    private static Object sRemoteController;
    private static Method sSendMediaKeyMethod;
    private static Method sGetClientPkgMethod;
    private static volatile String sActiveClientPkg = "";

    private KitKatRemoteMediaBridge() {
    }

    /**
     * Ensures the broadcast receiver and (on KitKat / whenever supported) {@code RemoteController}
     * are registered. Safe to call repeatedly (e.g. from both {@code WidgetsPage} and
     * {@code MediaNoticeListener.onBind}).
     */
    public static void ensureStarted(Context context) {
        if (context == null) {
            return;
        }
        Context app = context.getApplicationContext() != null
                ? context.getApplicationContext() : context;
        synchronized (LOCK) {
            if (!sBroadcastRegistered) {
                registerBroadcastsLocked(app);
            }
            if (!sRemoteRegistered) {
                registerRemoteControllerLocked(app);
            }
        }
    }

    /** True when the KitKat RemoteController is registered and currently bound to {@code pkg}. */
    public static boolean isActiveClient(String pkg) {
        if (pkg == null || pkg.length() == 0) {
            return false;
        }
        String active = sActiveClientPkg;
        return sRemoteRegistered && active != null && pkg.equals(active);
    }

    /** Dispatches a media key directly through the active {@code RemoteController}, if available. */
    public static boolean sendMediaKey(int keyCode) {
        Object rc;
        Method sendMethod;
        synchronized (LOCK) {
            if (!sRemoteRegistered || sRemoteController == null || sSendMediaKeyMethod == null) {
                return false;
            }
            rc = sRemoteController;
            sendMethod = sSendMediaKeyMethod;
        }
        try {
            Object downOk = sendMethod.invoke(rc, new KeyEvent(KeyEvent.ACTION_DOWN, keyCode));
            Object upOk = sendMethod.invoke(rc, new KeyEvent(KeyEvent.ACTION_UP, keyCode));
            return Boolean.TRUE.equals(downOk) || Boolean.TRUE.equals(upOk);
        } catch (Throwable t) {
            Log.w(TAG, "RemoteController.sendMediaKeyEvent failed: " + t);
            return false;
        }
    }

    private static void registerBroadcastsLocked(Context app) {
        try {
            IntentFilter filter = new IntentFilter();
            filter.addAction(ACTION_META_CHANGED);
            filter.addAction(ACTION_PLAYSTATE_CHANGED);
            filter.addAction(ACTION_PLAYBACK_COMPLETE);
            BroadcastReceiver receiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    handleMusicBroadcast(intent, null);
                }
            };
            app.registerReceiver(receiver, filter);
            sBroadcastRegistered = true;
        } catch (Throwable t) {
            Log.w(TAG, "register music broadcast receiver failed: " + t);
        }
    }

    /** Only the framework can supply sender identity. Intent.getPackage() is the recipient. */
    static void handleMusicBroadcast(Intent intent, String sender) {
        if (intent == null) {
            return;
        }
        String action = intent.getAction();
        boolean identified = sender != null && !sender.isEmpty();
        if (ACTION_PLAYBACK_COMPLETE.equals(action)) {
            if (identified) MediaNoticeHub.onMusicBroadcast(sender, "", "", Boolean.FALSE, 0L, 0L);
            return;
        }
        if (!ACTION_META_CHANGED.equals(action) && !ACTION_PLAYSTATE_CHANGED.equals(action)) return;
        String title = firstNonEmpty(
                intent.getStringExtra("track"),
                intent.getStringExtra("title"),
                intent.getStringExtra("song"));
        String artist = firstNonEmpty(
                intent.getStringExtra("artist"),
                intent.getStringExtra("singer"),
                intent.getStringExtra("album"));
        long duration = readLongExtra(intent, "duration", 0L);
        if (!identified) {
            String hint = firstNonEmpty(intent.getStringExtra("package"),
                    intent.getStringExtra("pkg"), intent.getStringExtra("packageName"));
            MediaNoticeHub.supplementMetadata(hint, title, artist, duration);
            return;
        }
        Boolean playing = null;
        if (intent.hasExtra("playing")) {
            playing = Boolean.valueOf(intent.getBooleanExtra("playing", false));
        } else if (intent.hasExtra("isplaying")) {
            playing = Boolean.valueOf(intent.getBooleanExtra("isplaying", false));
        }
        long position = readLongExtra(intent, "position", -1L);
        MediaNoticeHub.onMusicBroadcast(sender, title, artist, playing, duration, position);
    }

    private static void registerRemoteControllerLocked(final Context app) {
        try {
            final Class<?> rcClass = Class.forName("android.media.RemoteController");
            Class<?> listenerClass = Class.forName(
                    "android.media.RemoteController$OnClientUpdateListener");
            AudioManager am = (AudioManager) app.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) {
                return;
            }
            Method regMethod = AudioManager.class.getMethod("registerRemoteController", rcClass);
            final Object[] holder = new Object[1];
            InvocationHandler handler = new InvocationHandler() {
                @Override
                public Object invoke(Object proxy, Method method, Object[] args) {
                    String name = method.getName();
                    try {
                        if ("onClientChange".equals(name) && args != null && args.length >= 1) {
                            boolean clearing = Boolean.TRUE.equals(args[0]);
                            if (clearing) {
                                sActiveClientPkg = "";
                                MediaNoticeHub.onRemoteClientCleared();
                            } else {
                                sActiveClientPkg = resolveClientPackage(holder[0]);
                            }
                        } else if ("onClientPlaybackStateUpdate".equals(name)
                                && args != null && args.length >= 1) {
                            int state = ((Integer) args[0]).intValue();
                            long pos = args.length >= 3 && args[2] instanceof Long
                                    ? ((Long) args[2]).longValue() : -1L;
                            boolean playing = isPlayingState(state);
                            String pkg = resolveClientPackage(holder[0]);
                            sActiveClientPkg = pkg;
                            MediaNoticeHub.onRemotePlaybackState(pkg, playing, pos);
                            Diag.data(app, "MEDIA.rc", "state=" + state
                                    + " playing=" + playing);
                        } else if ("onClientMetadataUpdate".equals(name)
                                && args != null && args.length >= 1 && args[0] != null) {
                            handleMetadataEditor(app, holder[0], args[0]);
                        }
                    } catch (Throwable t) {
                        Log.w(TAG, "RemoteController callback " + name + " failed: "
                                + t.getClass().getSimpleName());
                    }
                    return null;
                }
            };
            Object proxy = Proxy.newProxyInstance(
                    listenerClass.getClassLoader(),
                    new Class<?>[] {listenerClass},
                    handler);
            Object rc;
            try {
                Constructor<?> ctor = rcClass.getConstructor(
                        Context.class, listenerClass, Looper.class);
                rc = ctor.newInstance(app, proxy, Looper.getMainLooper());
            } catch (NoSuchMethodException ignored) {
                Constructor<?> ctor = rcClass.getConstructor(Context.class, listenerClass);
                rc = ctor.newInstance(app, proxy);
            }
            holder[0] = rc;
            try {
                rcClass.getMethod("setArtworkConfiguration", int.class, int.class)
                        .invoke(rc, ART_PX, ART_PX);
            } catch (Throwable ignored) {
                // Artwork config is optional; metadata still works without it.
            }
            boolean registered = Boolean.TRUE.equals(regMethod.invoke(am, rc));
            Diag.data(app, "MEDIA.rc", "register=" + registered);
            if (!registered) {
                return;
            }
            sRemoteController = rc;
            sRemoteRegistered = true;
            try {
                sSendMediaKeyMethod = rcClass.getMethod("sendMediaKeyEvent", KeyEvent.class);
            } catch (Throwable ignored) {
                sSendMediaKeyMethod = null;
            }
            try {
                sGetClientPkgMethod = rcClass.getMethod("getRemoteControlClientPackageName");
            } catch (Throwable ignored) {
                sGetClientPkgMethod = null;
            }
        } catch (ClassNotFoundException ignored) {
            // RemoteController removed on newer Android runtimes (API 21+ uses MediaSession).
        } catch (NoSuchMethodException ignored) {
            // AudioManager.registerRemoteController not present on this runtime.
        } catch (Throwable t) {
            Log.w(TAG, "RemoteController setup failed: " + t);
        }
    }

    static boolean isPlayingState(int state) {
        return state == PLAYSTATE_PLAYING || state == PLAYSTATE_BUFFERING;
    }

    private static void handleMetadataEditor(Context app, Object rc, Object editor) {
        String title = readMetaString(editor, MediaMetadataRetriever.METADATA_KEY_TITLE);
        String artist = firstNonEmpty(
                readMetaString(editor, MediaMetadataRetriever.METADATA_KEY_ARTIST),
                readMetaString(editor, MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST),
                readMetaString(editor, MediaMetadataRetriever.METADATA_KEY_ALBUM));
        long duration = readMetaLong(editor, MediaMetadataRetriever.METADATA_KEY_DURATION);
        Bitmap art = readMetaBitmap(editor, BITMAP_KEY_ARTWORK);
        String pkg = resolveClientPackage(rc);
        sActiveClientPkg = pkg;
        MediaNoticeHub.onRemoteMetadata(pkg, title, artist, duration, art);
        Diag.data(app, "MEDIA.rc", "metadata received, artwork=" + (art != null));
    }

    private static String resolveClientPackage(Object rc) {
        if (rc == null) {
            return "";
        }
        try {
            Method m = sGetClientPkgMethod;
            if (m == null) {
                m = rc.getClass().getMethod("getRemoteControlClientPackageName");
                sGetClientPkgMethod = m;
            }
            Object res = m.invoke(rc);
            if (res instanceof String && ((String) res).trim().length() > 0) {
                return ((String) res).trim();
            }
        } catch (Throwable ignored) {
            // Fall through to PendingIntent reflection below.
        }
        try {
            Field f = rc.getClass().getDeclaredField("mClientPendingIntentCurrent");
            f.setAccessible(true);
            Object pi = f.get(rc);
            if (pi instanceof PendingIntent) {
                String creator = ((PendingIntent) pi).getCreatorPackage();
                if (creator != null && creator.trim().length() > 0) {
                    return creator.trim();
                }
            }
        } catch (Throwable ignored) {
            // Package unknown on this ROM.
        }
        return "";
    }

    private static String readMetaString(Object editor, int key) {
        try {
            Method m = editor.getClass().getMethod("getString", int.class, String.class);
            Object val = m.invoke(editor, Integer.valueOf(key), "");
            return val instanceof String ? ((String) val).trim() : "";
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static long readMetaLong(Object editor, int key) {
        try {
            Method m = editor.getClass().getMethod("getLong", int.class, long.class);
            Object val = m.invoke(editor, Integer.valueOf(key), Long.valueOf(0L));
            return val instanceof Long ? Math.max(0L, ((Long) val).longValue()) : 0L;
        } catch (Throwable ignored) {
            return 0L;
        }
    }

    private static Bitmap readMetaBitmap(Object editor, int key) {
        try {
            Method m = editor.getClass().getMethod("getBitmap", int.class, Bitmap.class);
            Object val = m.invoke(editor, Integer.valueOf(key), null);
            return val instanceof Bitmap ? (Bitmap) val : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static long readLongExtra(Intent intent, String key, long def) {
        if (!intent.hasExtra(key)) {
            return def;
        }
        try {
            Object raw = intent.getExtras() == null ? null : intent.getExtras().get(key);
            if (raw instanceof Long) {
                return ((Long) raw).longValue();
            }
            if (raw instanceof Integer) {
                return ((Integer) raw).longValue();
            }
            if (raw instanceof String) {
                return Long.parseLong(((String) raw).trim());
            }
        } catch (Throwable ignored) {
        }
        return def;
    }

    private static String firstNonEmpty(String... values) {
        for (String v : values) {
            if (v != null && v.trim().length() > 0) {
                return v.trim();
            }
        }
        return "";
    }
}
