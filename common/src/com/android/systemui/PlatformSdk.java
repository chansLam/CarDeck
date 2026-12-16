package com.android.systemui;

import android.os.Build;

/** Maximum framework level supported by the S311 build, regardless of the reported SDK. */
public final class PlatformSdk {
    private PlatformSdk() {}

    public static int get() {
        return Math.min(Build.VERSION.SDK_INT, Build.VERSION_CODES.KITKAT);
    }
}
