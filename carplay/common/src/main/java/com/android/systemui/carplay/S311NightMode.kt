package com.android.systemui.carplay

import android.content.Context
import android.provider.Settings

/** External appearance contract published by the S311 system app. */
internal object S311NightMode {
    const val ACTION = "com.s311.carplay.action.NIGHT_MODE"
    private const val GLOBAL_NIGHT = "s311_theme_night"

    /**
     * The Global value is authoritative. Broadcast extras are deliberately ignored so a
     * normal third-party app cannot spoof CarPlay appearance without secure-settings access.
     */
    fun read(context: Context): Boolean? = runCatching {
        when (Settings.Global.getInt(context.contentResolver, GLOBAL_NIGHT)) {
            0 -> false
            1 -> true
            else -> null
        }
    }.getOrNull()
}
