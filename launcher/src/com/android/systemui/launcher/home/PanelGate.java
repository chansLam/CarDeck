package com.android.systemui.launcher.home;

import android.content.Context;
import android.content.Intent;
import android.os.SystemClock;
import android.util.Log;

import com.android.systemui.BuildConfig;
import com.android.systemui.CarDeckActions;

/**
 * Opens / closes the drop-down shade from the {@code :launcher} process.
 *
 * <p>The shade lives in {@code SystemUIService}, and the desktop hides that process's status bar
 * window on HOME — the factory desktop draws its own top row — so the pull-down gesture has to be
 * forwarded as a service command rather than reaching the panel through the (missing) status bar
 * window. No-op when the optional {@code systemui} module is not compiled in.
 */
final class PanelGate {

    private static final String TAG = "CarDeck.Desktop";
    static final long DEBOUNCE_MS = 250L;

    private static final Object LOCK = new Object();
    private static boolean sInFlight;
    private static boolean sHasLast;
    private static boolean sLastShow;
    private static long sLastSentMs;

    private PanelGate() {
    }

    static void show(Context context) {
        send(context, true);
    }

    static void hide(Context context) {
        send(context, false);
    }

    static void resetForTest() {
        synchronized (LOCK) {
            sInFlight = false;
            sHasLast = false;
            sLastShow = false;
            sLastSentMs = 0L;
        }
    }

    private static void send(Context context, boolean show) {
        if (!BuildConfig.HAS_SYSTEMUI) {
            return;
        }
        long now = SystemClock.uptimeMillis();
        synchronized (LOCK) {
            if (sInFlight) {
                return;
            }
            if (sHasLast && sLastShow == show && (now - sLastSentMs) < DEBOUNCE_MS) {
                return;
            }
            sInFlight = true;
            sHasLast = true;
            sLastShow = show;
            sLastSentMs = now;
        }
        try {
            Intent intent = new Intent(CarDeckActions.ACTION_PANEL);
            intent.setClassName(context, CarDeckActions.SYSTEMUI_SERVICE_CLASS);
            intent.putExtra(CarDeckActions.EXTRA_PANEL_SHOW, show);
            context.startService(intent);
            Log.i(TAG, "panel command sent show=" + show);
        } catch (Throwable t) {
            Log.w(TAG, "panel command failed: " + t);
        } finally {
            synchronized (LOCK) {
                sInFlight = false;
            }
        }
    }
}
