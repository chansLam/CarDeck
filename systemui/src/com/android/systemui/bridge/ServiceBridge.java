package com.android.systemui.bridge;

import android.os.IBinder;

import com.android.systemui.core.ipc.HiddenApiBridge;

/**
 * Thin reflective access to {@code android.os.ServiceManager} (hidden on the public SDK).
 *
 * <p>Delegates to {@link HiddenApiBridge} so the process maintains a single cached reflection
 * lookup across all modules.
 */
public final class ServiceBridge {
    private ServiceBridge() {}

    /** Returns the binder registered as {@code name}, or {@code null} when unavailable. */
    public static IBinder getService(String name) {
        return HiddenApiBridge.getService(name);
    }

    public static boolean hasService(String name) {
        return HiddenApiBridge.hasService(name);
    }
}
