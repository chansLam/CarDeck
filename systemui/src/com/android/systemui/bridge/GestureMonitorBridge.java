package com.android.systemui.bridge;

import android.util.Log;
import android.view.InputChannel;

import java.lang.reflect.Method;

/**
 * Opens a <b>global input mirror</b> channel through the hidden {@code InputManager} — the same
 * primitive the platform's PointerLocation developer tool uses. A mirror sees every touch on the
 * display without consuming it, which is why the three-finger gesture can be detected while the
 * desktop, cards and CarPlay still receive normal input.
 *
 * <p>Two entry points are tried in order, because the API 19 / later arities differ:
 * <ol>
 *   <li>{@code monitorGestureInput(String, int)} → {@code InputMonitor.getInputChannel()}</li>
 *   <li>{@code monitorInput(String, int)} — API 21+</li>
 *   <li>{@code monitorInput(String)} — API 19</li>
 * </ol>
 *
 * <p>Requires the signature {@code MONITOR_INPUT} permission, which the platform-signed,
 * system-UID build holds. Every failure is logged and returns {@code null}; callers must fall
 * back to "no gesture" rather than pretend.
 */
public final class GestureMonitorBridge {
    private static final String TAG = "CarDeck.InputMonitor";

    private static final Object LOCK = new Object();
    private static volatile Object sInputManager;
    private static volatile Class<?> sInputManagerClass;
    private static volatile Method sGetInstanceMethod;
    private static volatile Method sMonitorGestureInput;
    private static volatile Method sGetInputChannel;
    private static volatile Method sMonitorInput2;
    private static volatile Method sMonitorInput1;
    private static volatile boolean sMethodsResolved;

    private GestureMonitorBridge() {}

    /** @return a mirror channel, or {@code null} when the platform refuses. */
    public static InputChannel open(String name, int displayId) {
        Object manager = resolveManager();
        if (manager == null) {
            return null;
        }
        InputChannel channel = tryGestureInput(manager, name, displayId);
        if (channel != null) {
            Log.i(TAG, "monitor via monitorGestureInput -> " + name);
            return channel;
        }
        channel = tryMonitorInput(manager, name, displayId, true);
        if (channel != null) {
            Log.i(TAG, "monitor via monitorInput(name, display) -> " + name);
            return channel;
        }
        channel = tryMonitorInput(manager, name, displayId, false);
        if (channel != null) {
            Log.i(TAG, "monitor via monitorInput(name) -> " + name);
            return channel;
        }
        Log.w(TAG, "no input monitor available; three-finger gesture disabled");
        return null;
    }

    private static InputChannel tryGestureInput(Object manager, String name, int displayId) {
        Method m = sMonitorGestureInput;
        if (m == null) {
            return null;
        }
        try {
            Object monitor = m.invoke(manager, name, displayId);
            if (monitor == null) {
                return null;
            }
            Method getChan = sGetInputChannel;
            if (getChan == null) {
                getChan = monitor.getClass().getMethod("getInputChannel");
                sGetInputChannel = getChan;
            }
            Object raw = getChan.invoke(monitor);
            return raw instanceof InputChannel ? (InputChannel) raw : null;
        } catch (Throwable t) {
            Log.w(TAG, "monitorGestureInput failed: " + t);
            return null;
        }
    }

    private static InputChannel tryMonitorInput(Object manager, String name, int displayId,
            boolean withDisplay) {
        Method m = withDisplay ? sMonitorInput2 : sMonitorInput1;
        if (m == null) {
            return null;
        }
        try {
            Object raw = withDisplay
                    ? m.invoke(manager, name, displayId)
                    : m.invoke(manager, name);
            return raw instanceof InputChannel ? (InputChannel) raw : null;
        } catch (Throwable t) {
            Log.w(TAG, "monitorInput(display=" + withDisplay + ") failed: " + t);
            return null;
        }
    }

    private static Object resolveManager() {
        Object mgr = sInputManager;
        if (mgr != null && sMethodsResolved) {
            return mgr;
        }
        synchronized (LOCK) {
            if (!sMethodsResolved) {
                try {
                    Class<?> cls = Class.forName("android.hardware.input.InputManager");
                    sInputManagerClass = cls;
                    sGetInstanceMethod = cls.getMethod("getInstance");
                    try {
                        sMonitorGestureInput = cls.getMethod(
                                "monitorGestureInput", String.class, int.class);
                    } catch (NoSuchMethodException ignored) {
                    }
                    try {
                        sMonitorInput2 = cls.getMethod("monitorInput", String.class, int.class);
                    } catch (NoSuchMethodException ignored) {
                    }
                    try {
                        sMonitorInput1 = cls.getMethod("monitorInput", String.class);
                    } catch (NoSuchMethodException ignored) {
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "InputManager class unavailable: " + t);
                }
                sMethodsResolved = true;
            }
            mgr = sInputManager;
            if (mgr == null && sGetInstanceMethod != null) {
                try {
                    mgr = sGetInstanceMethod.invoke(null);
                    if (mgr != null) {
                        sInputManager = mgr;
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "InputManager.getInstance() failed: " + t);
                }
            }
            return mgr;
        }
    }
}
