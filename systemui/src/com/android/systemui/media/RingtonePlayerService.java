package com.android.systemui.media;

import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.Ringtone;
import android.media.RingtoneManager;
import android.net.Uri;
import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.Process;
import android.os.RemoteException;
import android.util.Log;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.HashMap;

/**
 * Factory {@code RingtonePlayer}: registers this process as {@code AudioService}'s ringtone
 * player so a phone call can play a ringtone in the system process.
 *
 * <p>The {@code IRingtonePlayer} / {@code IAudioService} types are hidden, so the binder codes
 * are read from the device's {@code IRingtonePlayer.Stub} at runtime.
 */
public final class RingtonePlayerService {
    private static final String TAG = "CarDeck.Ringtone";

    private static final class ClientEntry {
        final Ringtone ringtone;
        final IBinder.DeathRecipient deathRecipient;

        ClientEntry(Ringtone ringtone, IBinder.DeathRecipient deathRecipient) {
            this.ringtone = ringtone;
            this.deathRecipient = deathRecipient;
        }
    }

    private static final HashMap<IBinder, ClientEntry> CLIENTS =
            new HashMap<IBinder, ClientEntry>();
    private static int sPlay = 1;
    private static int sStop = 2;
    private static int sIsPlaying = 3;
    private static boolean sStarted;

    private RingtonePlayerService() {}

    public static void start(Context context) {
        if (context == null || sStarted) {
            return;
        }
        final Context app = context.getApplicationContext() != null
                ? context.getApplicationContext() : context;
        try {
            Class<?> stub = Class.forName("android.media.IRingtonePlayer$Stub");
            sPlay = code(stub, "TRANSACTION_play", 1);
            sStop = code(stub, "TRANSACTION_stop", 2);
            sIsPlaying = code(stub, "TRANSACTION_isPlaying", 3);
            final String descriptor = "android.media.IRingtonePlayer";
            Binder callback = new Binder() {
                @Override
                protected boolean onTransact(int code, Parcel data, Parcel reply, int flags)
                        throws RemoteException {
                    if (code == sPlay) {
                        data.enforceInterface(descriptor);
                        IBinder token = data.readStrongBinder();
                        Uri uri = data.readInt() != 0 ? Uri.CREATOR.createFromParcel(data) : null;
                        int stream = data.readInt();
                        int callingPid = Binder.getCallingPid();
                        int callingUid = Binder.getCallingUid();
                        if (reply != null) {
                            reply.writeNoException();
                        }
                        if (!canAccessUri(app, uri, callingPid, callingUid)) {
                            Log.w(TAG, "Rejected ringtone play from uid=" + callingUid
                                    + " uri=" + uri);
                            return true;
                        }
                        long ident = Binder.clearCallingIdentity();
                        try {
                            play(app, token, uri, stream);
                        } finally {
                            Binder.restoreCallingIdentity(ident);
                        }
                        return true;
                    }
                    if (code == sStop) {
                        data.enforceInterface(descriptor);
                        IBinder token = data.readStrongBinder();
                        if (reply != null) {
                            reply.writeNoException();
                        }
                        stop(token);
                        return true;
                    }
                    if (code == sIsPlaying) {
                        data.enforceInterface(descriptor);
                        IBinder token = data.readStrongBinder();
                        boolean playing = playing(token);
                        if (reply != null) {
                            reply.writeNoException();
                            reply.writeInt(playing ? 1 : 0);
                        }
                        return true;
                    }
                    if (code >= 1 && code <= 6) {
                        data.enforceInterface(descriptor);
                        if (reply != null) {
                            reply.writeNoException();
                        }
                        return true;
                    }
                    return super.onTransact(code, data, reply, flags);
                }
            };
            callback.attachInterface(null, descriptor);
            Class<?> audioStub = Class.forName("android.media.IAudioService$Stub");
            IBinder audioBinder = com.android.systemui.core.ipc.HiddenApiBridge.getService("audio");
            Object audio = audioStub.getMethod("asInterface", IBinder.class).invoke(null, audioBinder);
            if (audio == null) {
                Log.w(TAG, "audio service missing");
                return;
            }
            Class<?> iface = Class.forName(descriptor);
            Object player = Proxy.newProxyInstance(iface.getClassLoader(), new Class<?>[]{iface},
                    new java.lang.reflect.InvocationHandler() {
                        @Override
                        public Object invoke(Object proxy, Method method, Object[] args) {
                            if ("asBinder".equals(method.getName())) {
                                return callback;
                            }
                            return null;
                        }
                    });
            audio.getClass().getMethod("setRingtonePlayer", iface).invoke(audio, player);
            sStarted = true;
            Log.i(TAG, "ringtone player registered");
        } catch (Throwable t) {
            Log.w(TAG, "register failed: " + t);
        }
    }

    private static boolean canAccessUri(Context context, Uri uri, int callingPid, int callingUid) {
        if (uri == null) {
            return false;
        }
        if (callingUid == Process.SYSTEM_UID || callingUid == Process.myUid()) {
            return true;
        }
        String scheme = uri.getScheme();
        if (ContentResolver.SCHEME_CONTENT.equals(scheme)) {
            String authority = uri.getAuthority();
            if ("settings".equals(authority) || "media".equals(authority)) {
                return true;
            }
            try {
                return context.checkUriPermission(uri, callingPid, callingUid,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION) == PackageManager.PERMISSION_GRANTED;
            } catch (Throwable t) {
                Log.w(TAG, "checkUriPermission failed: " + t);
                return false;
            }
        }
        return false;
    }

    private static int code(Class<?> stub, String name, int fallback) {
        try {
            Field field = stub.getDeclaredField(name);
            field.setAccessible(true);
            return field.getInt(null);
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    private static void play(Context context, final IBinder token, Uri uri, int stream) {
        if (token == null || uri == null) {
            return;
        }
        Ringtone ringtone = RingtoneManager.getRingtone(context, uri);
        if (ringtone == null) {
            return;
        }
        Ringtone previousRingtone = null;
        IBinder.DeathRecipient newRecipient = null;
        synchronized (CLIENTS) {
            ClientEntry existing = CLIENTS.get(token);
            if (existing != null) {
                previousRingtone = existing.ringtone;
                CLIENTS.put(token, new ClientEntry(ringtone, existing.deathRecipient));
            } else {
                newRecipient = new IBinder.DeathRecipient() {
                    @Override
                    public void binderDied() {
                        stop(token);
                    }
                };
                try {
                    token.linkToDeath(newRecipient, 0);
                } catch (Throwable t) {
                    Log.w(TAG, "linkToDeath failed: " + t);
                    return;
                }
                CLIENTS.put(token, new ClientEntry(ringtone, newRecipient));
            }
        }
        if (previousRingtone != null && previousRingtone != ringtone) {
            try {
                previousRingtone.stop();
            } catch (Throwable ignored) {
            }
        }
        try {
            ringtone.setStreamType(stream);
            ringtone.play();
        } catch (Throwable t) {
            Log.w(TAG, "play failed: " + t);
        }
    }

    private static void stop(IBinder token) {
        if (token == null) {
            return;
        }
        ClientEntry entry;
        synchronized (CLIENTS) {
            entry = CLIENTS.remove(token);
        }
        if (entry != null) {
            if (entry.deathRecipient != null) {
                try {
                    token.unlinkToDeath(entry.deathRecipient, 0);
                } catch (Throwable ignored) {
                }
            }
            if (entry.ringtone != null) {
                try {
                    entry.ringtone.stop();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static boolean playing(IBinder token) {
        if (token == null) {
            return false;
        }
        synchronized (CLIENTS) {
            ClientEntry entry = CLIENTS.get(token);
            return entry != null && entry.ringtone != null && entry.ringtone.isPlaying();
        }
    }
}
