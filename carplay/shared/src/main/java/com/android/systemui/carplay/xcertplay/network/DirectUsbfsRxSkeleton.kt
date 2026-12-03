package com.android.systemui.carplay.xcertplay.network

import com.android.systemui.carplay.shared.BuildConfig
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Stage 3 skeleton: native usbfs bulk-IN receiver contract (`CarDeck_WIRED_NCM_DIRECT_USB`).
 *
 * Intentionally delivered as an opt-in, compile-time-OFF skeleton without altering
 * [com.android.systemui.carplay.xcertplay.transport.NcmUsbBridge]'s public contract or
 * its API 19 bulk-OUT/NDP/mDNS/watchdog state machine.
 *
 * Why Stage 3 is gated as design + skeleton in this delivery:
 * 1. On API 19 (i.MX6Quad / KitKat 3.0.35), `NcmUsbBridge` shares one framework usbfs fd
 *    with `Iap2UsbSession` (USBMUX), `statusThread` (`NETWORK_CONNECTION`), `writeWatchdog`,
 *    and `readWatchdog` (`inboundFrameSeen` / `lastFrameReceivedNs`). Moving bulk-IN into
 *    native requires feeding control frames (NS/RS/mDNS) back to `LwipNcmBridge` and keeping
 *    `NcmUsbBridge`'s watchdog/resync/abort invariants synchronized without changing its API.
 * 2. Async `USBDEVFS_SUBMITURB`/`REAPURB` on KitKat shares the process-wide fd completion queue
 *    with `SharedUsbDeviceConnection` (USBMUX). Using `REAPURB` on the shared fd without
 *    demultiplexing USBMUX URBs would steal USBMUX completions; therefore the safe API 19 design
 *    uses bounded synchronous `USBDEVFS_BULK` (<=16384 B, 200 ms timeout) or a dedicated
 *    ep-scoped demuxer coordinated with `SharedUsbConnection`.
 * 3. Endpoint halt recovery (`USBDEVFS_CLEAR_HALT` / alt 0->1 bounce) and fd-close interrupt
 *    semantics must be verified on real i.MX6 hardware before enabling by default.
 */
data class DirectUsbfsRxConfig(
    val usbfsFd: Int,
    val bulkInEndpoint: Int,
    val usbMaxPacketSize: Int = 512,
    val readChunkBytes: Int = 16_384,
    val readTimeoutMillis: Int = 200,
) {
    init {
        require(usbfsFd >= 0) { "usbfsFd must be non-negative" }
        require((bulkInEndpoint and 0x80) != 0) {
            "bulkInEndpoint must be an IN endpoint (bit 7 set), was 0x${bulkInEndpoint.toString(16)}"
        }
        require(usbMaxPacketSize > 0) { "usbMaxPacketSize must be positive" }
        require(readChunkBytes in 512..16_384) {
            "API 19 usbfs rejects single bulk transfers > 16384 bytes (was $readChunkBytes)"
        }
        require(readTimeoutMillis in 10..2_000) {
            "readTimeoutMillis must stay bounded for deterministic teardown (was $readTimeoutMillis)"
        }
    }
}

/**
 * Pure control-plane state skeleton for future Stage 3 native usbfs RX activation.
 * Never starts native threads or touches usbfs when [BuildConfig.CarDeck_WIRED_NCM_DIRECT_USB] is false.
 */
class DirectUsbfsRxSkeleton(
    private val featureEnabled: Boolean = BuildConfig.CarDeck_WIRED_NCM_DIRECT_USB,
) : Closeable {
    private val active = AtomicBoolean(false)

    val isEnabled: Boolean get() = featureEnabled
    val isActive: Boolean get() = active.get()

    /**
     * Skeleton entry point: validates API 19 constraints and returns false (causing automatic
     * retention of `NcmUsbBridge.recv()` path) until native usbfs NTB16 + control-frame demux
     * is verified on target hardware.
     */
    fun tryAttach(config: DirectUsbfsRxConfig): Boolean {
        if (!featureEnabled) return false
        // Explicitly do not claim the shared usbfs fd yet; keep NcmUsbBridge as authoritative reader.
        return false
    }

    override fun close() {
        active.set(false)
    }

    companion object {
        const val API19_MAX_BULK_CHUNK_BYTES = 16_384
    }
}
