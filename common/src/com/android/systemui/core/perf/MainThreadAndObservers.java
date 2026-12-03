package com.android.systemui.core.perf;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.IntentFilter;
import android.database.ContentObserver;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

/**
 * Shared main-thread handler accessor and defensive {@link BroadcastReceiver} /
 * {@link ContentObserver} registration helpers.
 *
 * <p>Does NOT register anything eagerly; callers keep their exact on-demand registration timing.
 */
public final class MainThreadAndObservers {

    private static final String TAG = "CarDeck.Observers";
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private MainThreadAndObservers() {
    }

    /** Returns the shared process-wide main-looper {@link Handler}. */
    public static Handler mainHandler() {
        return MAIN;
    }

    /** Posts {@code r} onto the main looper if non-null. */
    public static void postMain(Runnable r) {
        if (r != null) {
            MAIN.post(r);
        }
    }

    /** Defensively registers a {@link BroadcastReceiver}; returns {@code true} on success. */
    public static boolean registerReceiverSafe(Context ctx, BroadcastReceiver receiver,
                                               IntentFilter filter) {
        if (ctx == null || receiver == null || filter == null) {
            return false;
        }
        try {
            ctx.registerReceiver(receiver, filter);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "registerReceiver failed: " + t);
            return false;
        }
    }

    /** Defensively unregisters a {@link BroadcastReceiver}, ignoring illegal-state errors. */
    public static void unregisterReceiverSafe(Context ctx, BroadcastReceiver receiver) {
        if (ctx == null || receiver == null) {
            return;
        }
        try {
            ctx.unregisterReceiver(receiver);
        } catch (Throwable ignored) {
        }
    }

    /** Defensively registers a {@link ContentObserver}; returns {@code true} on success. */
    public static boolean registerObserverSafe(Context ctx, Uri uri, boolean notifyForDescendants,
                                               ContentObserver observer) {
        if (ctx == null || uri == null || observer == null) {
            return false;
        }
        try {
            ctx.getContentResolver().registerContentObserver(uri, notifyForDescendants, observer);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "registerContentObserver failed for " + uri + ": " + t);
            return false;
        }
    }

    /** Defensively registers a {@link ContentObserver} for one or more {@link android.provider.Settings.System} keys. */
    public static void registerSystemObserversSafe(Context ctx, ContentObserver observer, String... keys) {
        if (ctx == null || observer == null || keys == null) {
            return;
        }
        for (String key : keys) {
            if (key != null && !key.isEmpty()) {
                registerObserverSafe(ctx, android.provider.Settings.System.getUriFor(key), false, observer);
            }
        }
    }

    /** Defensively registers a {@link BroadcastReceiver} with an optional scheduler {@link Handler}. */
    public static boolean registerReceiverSafe(Context ctx, BroadcastReceiver receiver,
                                               IntentFilter filter, Handler scheduler) {
        if (ctx == null || receiver == null || filter == null) {
            return false;
        }
        try {
            ctx.registerReceiver(receiver, filter, null, scheduler);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "registerReceiver failed: " + t);
            return false;
        }
    }

    /** Defensively unregisters a {@link ContentObserver}. */
    public static void unregisterObserverSafe(Context ctx, ContentObserver observer) {
        if (ctx == null || observer == null) {
            return;
        }
        try {
            ctx.getContentResolver().unregisterContentObserver(observer);
        } catch (Throwable ignored) {
        }
    }
}
