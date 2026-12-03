package com.android.systemui.carplay.compat

import android.os.Build

/** Hardware policy shared by the CarPlay session and video decoder. */
object CarPlayHardwareProfile {
    /**
     * Returns whether the head unit needs the legacy video path used by S311/i.MX6.
     *
     * Some vendor images report a newer API level while retaining the KitKat media stack. The
     * board and product identifiers are therefore part of the decision, so a spoofed SDK cannot
     * accidentally enable a 60 fps stream or remove the scanout guard.
     */
    @JvmStatic
    fun isLegacyVideoHardware(
        sdkInt: Int = realSdkInt(),
        hardware: String = Build.HARDWARE ?: "",
        board: String = Build.BOARD ?: "",
        product: String = Build.PRODUCT ?: "",
        model: String = Build.MODEL ?: "",
    ): Boolean {
        if (sdkInt <= Build.VERSION_CODES.KITKAT) return true
        val identity = "$hardware $board $product $model".lowercase()
        return LEGACY_IDENTIFIERS.any(identity::contains)
    }

    private val LEGACY_IDENTIFIERS = setOf(
        "imx6",
        "mx6q",
        "mx6dl",
        "freescale",
        "s311",
        "os_s311",
    )
}
