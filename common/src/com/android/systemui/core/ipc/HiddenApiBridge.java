package com.android.systemui.core.ipc;

import android.os.IBinder;
import android.util.Log;

import java.lang.reflect.Method;

/**
 * Single process-wide cached reflective access to hidden Android system APIs:
 * {@code android.os.ServiceManager} and {@code android.os.SystemProperties}.
 *
 * <p>Replaces per-class {@code Class.forName("android.os.ServiceManager")} reflection caches across
 * {@code common}, {@code launcher}, {@code softsettings}, and {@code systemui}. All methods
 * degrade safely to {@code null} / default value on host JVMs or restricted environments.
 */
public final class HiddenApiBridge {

    private static final String TAG = "CarDeck.HiddenApi";

    private static volatile boolean sServiceManagerResolved;
    private static volatile Method sGetServiceMethod;
    private static volatile Method sCheckServiceMethod;
    private static volatile Method sListServicesMethod;

    private static volatile boolean sSysPropsResolved;
    private static volatile Method sSysPropGetMethod;

    private HiddenApiBridge() {
    }

    /** Calls {@code ServiceManager.getService(name)}; returns {@code null} if unavailable. */
    public static IBinder getService(String name) {
        if (name == null || name.isEmpty()) {
            return null;
        }
        resolveServiceManager();
        Method m = sGetServiceMethod;
        if (m == null) {
            return null;
        }
        try {
            return (IBinder) m.invoke(null, name);
        } catch (Throwable t) {
            Log.w(TAG, "getService(" + name + ") failed: " + t);
            return null;
        }
    }

    /**
     * Calls {@code ServiceManager.checkService(name)} (non-blocking), falling back to
     * {@link #getService(String)} if {@code checkService} is unavailable.
     */
    public static IBinder checkService(String name) {
        if (name == null || name.isEmpty()) {
            return null;
        }
        resolveServiceManager();
        Method m = sCheckServiceMethod != null ? sCheckServiceMethod : sGetServiceMethod;
        if (m == null) {
            return null;
        }
        try {
            return (IBinder) m.invoke(null, name);
        } catch (Throwable t) {
            Log.w(TAG, "checkService(" + name + ") failed: " + t);
            return null;
        }
    }

    /** Returns {@code true} if {@link #getService(String)} returns a non-null binder. */
    public static boolean hasService(String name) {
        return getService(name) != null;
    }

    /** Calls {@code ServiceManager.listServices()}; returns {@code null} if unavailable. */
    public static String[] listServices() {
        resolveServiceManager();
        Method m = sListServicesMethod;
        if (m == null) {
            return null;
        }
        try {
            return (String[]) m.invoke(null);
        } catch (Throwable t) {
            Log.w(TAG, "listServices() failed: " + t);
            return null;
        }
    }

    /** Calls {@code SystemProperties.get(key, defValue)}; returns {@code defValue} on failure. */
    public static String getSystemProperty(String key, String defValue) {
        if (key == null || key.isEmpty()) {
            return defValue;
        }
        resolveSystemProperties();
        Method m = sSysPropGetMethod;
        if (m == null) {
            return defValue;
        }
        try {
            Object v = m.invoke(null, key, defValue);
            return v instanceof String ? (String) v : defValue;
        } catch (Throwable ignored) {
            return defValue;
        }
    }

    private static void resolveServiceManager() {
        if (sServiceManagerResolved) {
            return;
        }
        synchronized (HiddenApiBridge.class) {
            if (sServiceManagerResolved) {
                return;
            }
            try {
                Class<?> sm = Class.forName("android.os.ServiceManager");
                try {
                    sGetServiceMethod = sm.getMethod("getService", String.class);
                } catch (Throwable ignored) {
                }
                try {
                    sCheckServiceMethod = sm.getMethod("checkService", String.class);
                } catch (Throwable ignored) {
                }
                try {
                    sListServicesMethod = sm.getMethod("listServices");
                } catch (Throwable ignored) {
                }
            } catch (Throwable t) {
                Log.w(TAG, "ServiceManager unavailable: " + t);
            }
            sServiceManagerResolved = true;
        }
    }

    private static void resolveSystemProperties() {
        if (sSysPropsResolved) {
            return;
        }
        synchronized (HiddenApiBridge.class) {
            if (sSysPropsResolved) {
                return;
            }
            try {
                Class<?> sp = Class.forName("android.os.SystemProperties");
                sSysPropGetMethod = sp.getMethod("get", String.class, String.class);
            } catch (Throwable ignored) {
            }
            sSysPropsResolved = true;
        }
    }
}
