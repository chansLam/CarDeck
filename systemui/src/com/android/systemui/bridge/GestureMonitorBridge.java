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

    private static Object sInputManager;
    private static Class<?> sInputManagerClass;
    private static boolean sResolved;

    private GestureMonitorBridge() {}

    /** @return a mirror channel, or {@code null} when the platform refuses. */
    public static InputChannel open(String name, int displayId) {
        if (!resolve()) {
            return null;
        }
        InputChannel channel = tryGestureInput(name, displayId);
        if (channel != null) {
            Log.i(TAG, "monitor via monitorGestureInput -> " + name);
            return channel;
        }
        channel = tryMonitorInput(name, displayId, true);
        if (channel != null) {
            Log.i(TAG, "monitor via monitorInput(name, display) -> " + name);
            return channel;
        }
        channel = tryMonitorInput(name, displayId, false);
        if (channel != null) {
            Log.i(TAG, "monitor via monitorInput(name) -> " + name);
            return channel;
        }
        Log.w(TAG, "no input monitor available; three-finger gesture disabled");
        return null;
    }

    private static InputChannel tryGestureInput(String name, int displayId) {
        try {
            Method m = sInputManagerClass.getMethod("monitorGestureInput", String.class, int.class);
            Object monitor = m.invoke(sInputManager, name, displayId);
            if (monitor == null) {
                return null;
            }
            Object raw = monitor.getClass().getMethod("getInputChannel").invoke(monitor);
            return raw instanceof InputChannel ? (InputChannel) raw : null;
        } catch (NoSuchMethodException e) {
            Log.d(TAG, "monitorGestureInput absent on this build");
            return null;
        } catch (Throwable t) {
            Log.w(TAG, "monitorGestureInput failed: " + t);
            return null;
        }
    }

    private static InputChannel tryMonitorInput(String name, int displayId, boolean withDisplay) {
        try {
            Object raw;
            if (withDisplay) {
                Method m = sInputManagerClass.getMethod("monitorInput", String.class, int.class);
                raw = m.invoke(sInputManager, name, displayId);
            } else {
                Method m = sInputManagerClass.getMethod("monitorInput", String.class);
                raw = m.invoke(sInputManager, name);
            }
            return raw instanceof InputChannel ? (InputChannel) raw : null;
        } catch (NoSuchMethodException e) {
            return null;
        } catch (Throwable t) {
            Log.w(TAG, "monitorInput(display=" + withDisplay + ") failed: " + t);
            return null;
        }
    }

    private static boolean resolve() {
        if (sResolved) {
            return sInputManager != null;
        }
        sResolved = true;
        try {
            sInputManagerClass = Class.forName("android.hardware.input.InputManager");
            sInputManager = sInputManagerClass.getMethod("getInstance").invoke(null);
        } catch (Throwable t) {
            Log.w(TAG, "InputManager unavailable: " + t);
        }
        return sInputManager != null;
    }
}
