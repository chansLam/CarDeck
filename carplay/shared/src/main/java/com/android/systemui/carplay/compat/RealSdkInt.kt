package com.android.systemui.carplay.compat

import android.os.Build

/** Effective API for all CarPlay behavior, even on ROMs reporting a newer SDK. */
fun realSdkInt(): Int = minOf(Build.VERSION.SDK_INT, Build.VERSION_CODES.KITKAT)
