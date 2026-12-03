package com.android.systemui.carplay.airplay

/**
 * Display scaling exposes the legacy 0.3x..1.0x tenths steps and the custom resolution setting,
 * whose integer percentages run from 30% up to 160% so a larger stream than the panel can be
 * negotiated and downscaled on the display.
 */
object CarPlayDisplayScale {
    const val MIN_TENTHS = 3
    const val MAX_TENTHS = 10
    const val DEFAULT_TENTHS = MAX_TENTHS

    /** Custom resolution percentages accepted by the settings screen and the in-session menu. */
    const val MIN_PERCENT = 30
    const val MAX_PERCENT = 160

    fun sanitize(tenths: Int): Int = tenths.coerceIn(MIN_TENTHS, MAX_TENTHS)

    fun label(tenths: Int): String {
        val value = sanitize(tenths)
        return "${value / 10}.${value % 10}x"
    }

    fun apply(display: AirPlayDisplayConfig, tenths: Int): AirPlayDisplayConfig {
        val value = sanitize(tenths)
        return display.copy(
            widthPixels = scalePixels(display.widthPixels, value),
            heightPixels = scalePixels(display.heightPixels, value),
        )
    }

    /** Arbitrary integer percentages align to 16-px macroblocks required by KitKat/i.MX6 VPU decoders. */
    fun applyPercent(display: AirPlayDisplayConfig, percent: Int): AirPlayDisplayConfig {
        val value = percent.coerceIn(MIN_PERCENT, MAX_PERCENT)
        return display.copy(
            widthPixels = scalePixelsAligned(display.widthPixels, value, 100),
            heightPixels = scalePixelsAligned(display.heightPixels, value, 100),
        )
    }

    private fun scalePixels(pixels: Int, tenths: Int): Int =
        scalePixelsAligned(pixels, tenths, 10)

    private fun scalePixelsAligned(pixels: Int, numerator: Int, denominator: Int): Int {
        require(pixels > 0) { "pixels must be positive" }
        // At 100% (1.0x) preserve the panel's native even dimension (e.g. 1920x720 or 1920x1080).
        if (numerator == denominator) return if (pixels % 2 == 0) pixels else pixels + 1
        val scaled = ((pixels.toLong() * numerator + denominator / 2L) / denominator).toInt().coerceAtLeast(16)
        // Align scaled dimensions to 16-pixel macroblock boundaries for i.MX6 VPU stride/crop compatibility.
        return ((scaled + 8) / 16 * 16).coerceAtLeast(16)
    }
}
