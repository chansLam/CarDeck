package com.android.systemui.bridge;

import android.util.Log;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;

import java.lang.reflect.Method;

/**
 * Injects input events through the hidden {@code InputManager} (factory
 * {@code KeyButtonView.sendEvent()} path: {@code InputManager.getInstance().injectInputEvent()}).
 *
 * <p>Requires the signature {@code INJECT_EVENTS} permission, which the platform-signed,
 * system-UID build holds. Every failure is logged and returned as {@code false}.
 */
public final class InputBridge {
    private static final String TAG = "CarDeck.InputBridge";
    private static final int INJECT_ASYNC = 0;
    private static final int INJECT_WAIT_FOR_RESULT = 1;

    private static Object sInputManager;
    private static Method sInject;
    private static boolean sResolved;

    private InputBridge() {}

    public static boolean injectKeyEvent(int action, int code, int repeat, long when, int flags) {
        return injectKeyEvent(action, code, repeat, when, when, flags);
    }

    public static boolean injectKeyEvent(int action, int code, int repeat,
                                         long downTime, long eventTime, int flags) {
        try {
            return inject(keyEvent(action, code, repeat, downTime, eventTime, flags));
        } catch (Throwable t) {
            Log.w(TAG, "injectKeyEvent(" + code + ") failed: " + t);
            return false;
        }
    }

    /** Sends a complete hardware-style press. Call on a worker because permission checks wait. */
    public static boolean injectKeyPress(int code) {
        long downTime = SystemClock.uptimeMillis();
        boolean downInjected = inject(keyEvent(KeyEvent.ACTION_DOWN, code, 0,
                downTime, downTime, 0), INJECT_WAIT_FOR_RESULT);
        // Release even after a failed result so a late DOWN cannot leave a key held.
        boolean upInjected = inject(keyEvent(KeyEvent.ACTION_UP, code, 0,
                downTime, SystemClock.uptimeMillis(), 0), INJECT_WAIT_FOR_RESULT);
        return downInjected && upInjected;
    }

    private static KeyEvent keyEvent(int action, int code, int repeat,
                                    long downTime, long eventTime, int flags) {
        return new KeyEvent(downTime, eventTime, action, code, repeat, 0,
                KeyCharacterMap.VIRTUAL_KEYBOARD, 0,
                flags | KeyEvent.FLAG_FROM_SYSTEM | KeyEvent.FLAG_VIRTUAL_HARD_KEY,
                InputDevice.SOURCE_KEYBOARD);
    }

    public static boolean inject(InputEvent event) {
        return inject(event, INJECT_ASYNC);
    }

    private static boolean inject(InputEvent event, int mode) {
        resolve();
        if (sInject == null || sInputManager == null) {
            return false;
        }
        try {
            return Boolean.TRUE.equals(sInject.invoke(sInputManager, event, mode));
        } catch (Throwable t) {
            Log.w(TAG, "injectInputEvent failed: " + t);
            return false;
        }
    }

    private static synchronized void resolve() {
        if (sResolved) {
            return;
        }
        sResolved = true;
        try {
            Class<?> cls = Class.forName("android.hardware.input.InputManager");
            Method getInstance = cls.getMethod("getInstance");
            sInputManager = getInstance.invoke(null);
            sInject = cls.getMethod("injectInputEvent", InputEvent.class, int.class);
        } catch (Throwable t) {
            Log.w(TAG, "InputManager unavailable: " + t);
        }
    }
}
