package com.android.systemui.carplay.media

import com.android.systemui.carplay.compat.CarPlayHardwareProfile
import com.android.systemui.carplay.compat.realSdkInt

/**
 * i.MX6 scans the buffer out as soon as MediaCodec renders it. A second render inside the same
 * refresh overwrites that buffer, which is the broken picture at 60 fps and the occasional one at
 * 30 fps (only when the decoder catches up and releases two frames back to back).
 *
 * The gate allows one shown frame per refresh. Older frames of a burst are not shown; the caller
 * passes [newerReady] for those. The newest frame is shown once the refresh has elapsed.
 *
 * On i.MX6 / KitKat (55 Hz LCD panel, 18.18 ms refresh period), [forDevice] selects
 * [REFRESH_55HZ_GAP_NS] so 30 fps video never collides inside the same 55 Hz scanout cycle.
 */
internal class ScanoutGate(
    private val minGapNs: Long = MIN_GAP_NS,
) {
    private var lastShownNs = NEVER

    fun minGapNs(): Long = minGapNs

    fun allow(nowNs: Long): Boolean {
        if (lastShownNs != NEVER && nowNs - lastShownNs < minGapNs) return false
        lastShownNs = nowNs
        return true
    }

    /** Remaining nanoseconds before the current scanout interval ends (0 when already safe to render). */
    fun remainingNs(nowNs: Long): Long {
        if (lastShownNs == NEVER) return 0L
        val elapsed = nowNs - lastShownNs
        return if (elapsed < minGapNs) minGapNs - elapsed else 0L
    }

    fun reset() {
        lastShownNs = NEVER
    }

    companion object {
        /** Keep two MediaCodec renders out of the same 60 Hz scanout interval. */
        const val MIN_GAP_NS = 16_000_000L
        /** i.MX6Q S311 55 Hz panel scanout period (1000 ms / 55 Hz = 18.1818 ms). */
        const val REFRESH_55HZ_GAP_NS = 18_181_818L
        /** Nominal 30 fps frame cadence (33.33 ms). */
        const val VIDEO_30FPS_INTERVAL_NS = 33_333_333L
        private const val NEVER = Long.MIN_VALUE

        fun forDisplayRefreshHz(hz: Int): ScanoutGate {
            val safeHz = hz.coerceIn(30, 120)
            return ScanoutGate(1_000_000_000L / safeHz)
        }

        fun forDevice(sdkInt: Int = realSdkInt()): ScanoutGate =
            if (CarPlayHardwareProfile.isLegacyVideoHardware(sdkInt)) ScanoutGate(REFRESH_55HZ_GAP_NS)
            else ScanoutGate(MIN_GAP_NS)
    }
}

internal fun showOnScanout(
    gate: ScanoutGate,
    nowNs: Long,
    toScreen: Boolean,
    catchUp: Boolean,
    newerReady: Boolean,
    collapseBursts: Boolean,
): Boolean {
    if (!toScreen || catchUp || newerReady) return false
    if (!collapseBursts) return true
    return gate.allow(nowNs)
}
