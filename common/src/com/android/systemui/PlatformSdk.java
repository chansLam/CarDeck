package com.android.systemui;

import android.os.Build;

/**
 * API level for behavior branches. Some head units report {@code SDK_INT} 27 while
 * {@code RELEASE} is still 4.4, and a branch on the reported value calls methods the
 * framework does not have.
 */
public final class PlatformSdk {
    private PlatformSdk() {}

    public static int get() {
        int reported = Build.VERSION.SDK_INT;
        String release = Build.VERSION.RELEASE;
        if (release != null && release.startsWith("4.4") && reported > 19) {
            return 19;
        }
        return reported;
    }
}
