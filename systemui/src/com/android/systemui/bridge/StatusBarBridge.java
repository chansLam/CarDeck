package com.android.systemui.bridge;

import android.content.Context;
import android.os.IBinder;
import android.util.Log;

import java.lang.reflect.Method;
import java.util.concurrent.ConcurrentHashMap;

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

    private static final Object LOCK = new Object();
    private static volatile IBinder sServiceBinder;
    private static volatile Object sService;
    private static volatile Object sManager;
    private static volatile Method sAsInterfaceMethod;
    private static volatile boolean sAsInterfaceResolved;
    private static volatile Method sDisableMethod;
    private static final ConcurrentHashMap<String, Method> sServiceMethods =
            new ConcurrentHashMap<String, Method>();
    private static final ConcurrentHashMap<String, Method> sManagerMethods =
            new ConcurrentHashMap<String, Method>();

    private StatusBarBridge() {}

    /** Must be called once the SystemUI process has a Context (before any expand/collapse). */
    // KitKat OEM service name is absent from the public SDK constants.
    @android.annotation.SuppressLint("WrongConstant")
    public static void init(Context context) {
        if (sManager != null || context == null) {
            return;
        }
        synchronized (LOCK) {
            if (sManager != null) {
                return;
            }
            try {
                sManager = context.getSystemService("statusbar");
            } catch (Throwable t) {
                Log.w(TAG, "getSystemService(statusbar) failed: " + t);
            }
        }
    }

    // ---------------------------------------------------------------- IStatusBarService

    private static Object service() {
        IBinder cachedBinder = sServiceBinder;
        Object cachedSvc = sService;
        if (cachedSvc != null && cachedBinder != null && cachedBinder.isBinderAlive()) {
            return cachedSvc;
        }
        synchronized (LOCK) {
            cachedBinder = sServiceBinder;
            cachedSvc = sService;
            if (cachedSvc != null && cachedBinder != null && cachedBinder.isBinderAlive()) {
                return cachedSvc;
            }
            if (!sAsInterfaceResolved) {
                Method resolved = null;
                try {
                    Class<?> stub = Class.forName(STUB_CLASS);
                    resolved = stub.getMethod("asInterface", IBinder.class);
                } catch (Throwable t) {
                    Log.w(TAG, "IStatusBarService$Stub unavailable: " + t);
                }
                sAsInterfaceMethod = resolved;
                sAsInterfaceResolved = true;
            }
            Method asInterface = sAsInterfaceMethod;
            if (asInterface == null) {
                return null;
            }
            try {
                IBinder binder = ServiceBridge.getService(SERVICE_NAME);
                if (binder == null) {
                    Log.w(TAG, "statusbar service not registered");
                    return null;
                }
                Object svc = asInterface.invoke(null, binder);
                if (svc != null) {
                    sServiceBinder = binder;
                    sService = svc;
                }
                return svc;
            } catch (Throwable t) {
                Log.w(TAG, "IStatusBarService unavailable: " + t);
                return null;
            }
        }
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
            Method m = sServiceMethods.get(method);
            if (m == null) {
                m = svc.getClass().getMethod(method);
                sServiceMethods.put(method, m);
            }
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
            Method m = sDisableMethod;
            if (m == null) {
                m = svc.getClass().getMethod("disable", int.class, IBinder.class, String.class);
                sDisableMethod = m;
            }
            m.invoke(svc, what, token, pkg);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "disable failed: " + t);
            return false;
        }
    }

    // ---------------------------------------------------------------- StatusBarManager

    private static boolean managerCall(String name) {
        Object mgr = sManager;
        if (mgr == null) {
            return false;
        }
        try {
            Method m = sManagerMethods.get(name);
            if (m == null) {
                m = mgr.getClass().getMethod(name);
                sManagerMethods.put(name, m);
            }
            m.invoke(mgr);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "StatusBarManager." + name + " failed: " + t);
            return false;
        }
    }
}
