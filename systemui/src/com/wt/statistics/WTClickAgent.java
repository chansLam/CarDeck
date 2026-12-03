package com.wt.statistics;

import android.content.Context;
import android.util.Log;

import com.wt.common.WTConfigure;

import java.util.Map;

/**
 * Buried-point facade with the exact factory signature set. The factory forwards events to
 * {@code StatisticsManager} (network + SQLite pipeline); CarDeck intentionally keeps only the
 * local log so no telemetry leaves the device.
 */
public class WTClickAgent {
    private static final String TAG = "WTClickAgent";

    public static void getToken(Context cxt) {
        log("getToken ignored (local only)");
    }

    public static void getServerConfig(Context cxt) {
        log("getServerConfig ignored (local only)");
    }

    public static void refreshToken(Context cxt) {
        log("refreshToken ignored (local only)");
    }

    public static void onResume(Context cxt) {
        if (cxt != null) {
            log("onResume " + cxt.getClass().getName());
        }
    }

    public static void onPause(Context cxt) {
        if (cxt != null) {
            log("onPause " + cxt.getClass().getName());
        }
    }

    public static void onPageStart(String viewName) {
        log("onPageStart " + viewName);
    }

    public static void onPageEnd(String viewName) {
        log("onPageEnd " + viewName);
    }

    public static void onEvent(Context cxt, String eventId) {
        onEvent(cxt, eventId, "");
    }

    public static void onEvent(Context cxt, String eventId, String eventLabel) {
        onEvent(cxt, eventId, eventLabel, (Map<String, String>) null);
    }

    public static void onEvent(Context cxt, String eventId, Map<String, String> properties) {
        onEvent(cxt, eventId, "", properties);
    }

    public static void onEvent(Context cxt, String eventId, String eventLabel,
            Map<String, String> properties) {
        if (cxt == null) {
            return;
        }
        StringBuilder sb = new StringBuilder("event=").append(eventId);
        if (eventLabel != null && eventLabel.length() > 0) {
            sb.append(" label=").append(eventLabel);
        }
        if (properties != null && !properties.isEmpty()) {
            sb.append(" props=").append(properties);
        }
        log(sb.toString());
    }

    public static void onReportError(Context cxt, Throwable e) {
        if (e != null) {
            Log.w(TAG, "reportError", e);
        }
    }

    public static void onReportError(Context cxt, String error) {
        log("reportError " + error);
    }

    public static void setReportUncaughtExceptions(boolean enable) {
        log("setReportUncaughtExceptions " + enable);
    }

    public static void onKillProcess(Context cxt) {
        log("onKillProcess");
    }

    private static void log(String message) {
        if (!WTConfigure.isSdkDisabled() || WTConfigure.isLogEnabled()) {
            Log.d(TAG, message);
        }
    }
}
