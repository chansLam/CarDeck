package com.android.systemui.bridge;

import android.content.Context;
import android.os.IBinder;
import android.util.Log;

import java.lang.reflect.Method;

/**
 * Reflective facade over the hidden {@code IStatusBarService} (binder "statusbar")
 * and {@code android.app.StatusBarManager}.
 *
 * <p>Every call is best-effort: when the hidden API is absent or the app lacks
 * {@code STATUS_BAR_SERVICE} the call logs and returns {@code false}, and callers fall back
 * to the plain-window implementation.
 */
public final class StatusBarBridge {
    private static final String TAG = "CarDeck.StatusBarBridge";

    private static final String SERVICE_NAME = "statusbar";
    private static final String STUB_CLASS = "com.android.internal.statusbar.IStatusBarService$Stub";

    private static Object sService;
    private static Object sManager;
    private static boolean sServiceResolved;

    private StatusBarBridge() {}

    /** Must be called once the SystemUI process has a Context (before any expand/collapse). */
    public static void init(Context context) {
        if (sManager != null || context == null) {
            return;
        }
        try {
            sManager = context.getSystemService("statusbar");
        } catch (Throwable t) {
            Log.w(TAG, "getSystemService(statusbar) failed: " + t);
        }
    }

    // ---------------------------------------------------------------- IStatusBarService

    private static Object service() {
        if (sServiceResolved) {
            return sService;
        }
        sServiceResolved = true;
        try {
            IBinder binder = ServiceBridge.getService(SERVICE_NAME);
            if (binder == null) {
                Log.w(TAG, "statusbar service not registered");
                return null;
            }
            Class<?> stub = Class.forName(STUB_CLASS);
            Method asInterface = stub.getMethod("asInterface", IBinder.class);
            sService = asInterface.invoke(null, binder);
        } catch (Throwable t) {
            Log.w(TAG, "IStatusBarService unavailable: " + t);
            sService = null;
        }
        return sService;
    }

    public static boolean isServiceAvailable() {
        return service() != null;
    }

    private static boolean invoke(String method) {
        Object svc = service();
        if (svc == null) {
            return false;
        }
        try {
            Method m = svc.getClass().getMethod(method);
            m.invoke(svc);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, method + " failed: " + t);
            return false;
        }
    }

    public static boolean expandNotificationsPanel() {
        return invoke("expandNotificationsPanel") || managerCall("expandNotificationsPanel");
    }

    public static boolean expandSettingsPanel() {
        return invoke("expandSettingsPanel") || managerCall("expandSettingsPanel");
    }

    public static boolean collapsePanels() {
        return invoke("collapsePanels") || managerCall("collapsePanels");
    }

    public static boolean disable(int what, IBinder token, String pkg) {
        Object svc = service();
        if (svc == null) {
            return false;
        }
        try {
            Method m = svc.getClass().getMethod("disable", int.class, IBinder.class, String.class);
            m.invoke(svc, what, token, pkg);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "disable failed: " + t);
            return false;
        }
    }

    // ---------------------------------------------------------------- StatusBarManager

    private static boolean managerCall(String name) {
        if (sManager == null) {
            return false;
        }
        try {
            Method m = sManager.getClass().getMethod(name);
            m.invoke(sManager);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "StatusBarManager." + name + " failed: " + t);
            return false;
        }
    }
}
