package com.android.systemui.carplay.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScanoutGateTest {
    @Test fun steady60FpsShowsEveryFrame() {
        val gate = ScanoutGate()
        var now = 1_000_000_000L
        repeat(8) {
            assertTrue(showOnScanout(gate, now, toScreen = true, catchUp = false, newerReady = false, collapseBursts = true))
            now += 16_666_666L
        }
    }

    @Test fun aSecondReleaseInsideOneRefreshIsNotShown() {
        val gate = ScanoutGate()
        assertTrue(showOnScanout(gate, 0, toScreen = true, catchUp = false, newerReady = false, collapseBursts = true))
        assertFalse(showOnScanout(gate, 2_000_000L, toScreen = true, catchUp = false, newerReady = false, collapseBursts = true))
        assertTrue(showOnScanout(gate, 16_000_000L, toScreen = true, catchUp = false, newerReady = false, collapseBursts = true))
    }

    @Test fun aReleaseAtTwelveMillisecondsIsStillInsideTheRefreshInterval() {
        val gate = ScanoutGate()
        assertTrue(showOnScanout(gate, 0, toScreen = true, catchUp = false, newerReady = false, collapseBursts = true))
        assertEquals(4_000_000L, gate.remainingNs(12_000_000L))
        assertEquals(0L, gate.remainingNs(16_000_000L))
        assertFalse(showOnScanout(gate, 12_000_000L, toScreen = true, catchUp = false, newerReady = false, collapseBursts = true))
    }

    @Test fun burstShowsTheNewestFrameAndDropsTheOneAlreadyWaiting() {
        val gate = ScanoutGate()
        assertTrue(showOnScanout(gate, 0, toScreen = true, catchUp = false, newerReady = false, collapseBursts = true))
        assertFalse(
            "the older frame of a pair must not reach the scanout",
            showOnScanout(gate, 20_000_000L, toScreen = true, catchUp = false, newerReady = true, collapseBursts = true),
        )
        assertTrue(
            "the newer frame is the one that should be shown",
            showOnScanout(gate, 20_000_000L, toScreen = true, catchUp = false, newerReady = false, collapseBursts = true),
        )
    }

    @Test fun droppingAnOlderFrameDoesNotConsumeTheRefresh() {
        val gate = ScanoutGate()
        assertFalse(showOnScanout(gate, 0, toScreen = true, catchUp = false, newerReady = true, collapseBursts = true))
        assertTrue(showOnScanout(gate, 1_000_000L, toScreen = true, catchUp = false, newerReady = false, collapseBursts = true))
    }

    @Test fun catchUpAndOffScreenFramesAreNotShown() {
        val gate = ScanoutGate()
        assertFalse(showOnScanout(gate, 0, toScreen = true, catchUp = true, newerReady = false, collapseBursts = true))
        assertFalse(showOnScanout(gate, 0, toScreen = false, catchUp = false, newerReady = false, collapseBursts = true))
        assertTrue(showOnScanout(gate, 0, toScreen = true, catchUp = false, newerReady = false, collapseBursts = true))
    }

    @Test fun devicesThatDoNotCollapseBurstsShowEveryFrame() {
        val gate = ScanoutGate()
        assertTrue(showOnScanout(gate, 0, toScreen = true, catchUp = false, newerReady = false, collapseBursts = false))
        assertTrue(showOnScanout(gate, 1_000_000L, toScreen = true, catchUp = false, newerReady = false, collapseBursts = false))
    }

    @Test fun latencyRejectedFrameDoesNotConsumeScanoutSlotForNextFrame() {
        val gate = ScanoutGate.forDevice(sdkInt = 19)
        // Frame 1 is rejected by latency check -> toScreen=false must not consume the 18.18 ms slot
        assertFalse(showOnScanout(gate, 100_000_000L, toScreen = false, catchUp = false, newerReady = false, collapseBursts = true))
        // Frame 2 arrives 2 ms later and is healthy -> must be allowed to render immediately
        assertTrue(showOnScanout(gate, 102_000_000L, toScreen = true, catchUp = false, newerReady = false, collapseBursts = true))
        // Frame 3 arrives 5 ms after Frame 2 (inside 18.18 ms 55 Hz scanout window) -> must be gated out
        assertFalse(showOnScanout(gate, 107_000_000L, toScreen = true, catchUp = false, newerReady = false, collapseBursts = true))
        // Frame 4 arrives 19 ms after Frame 2 -> allowed
        assertTrue(showOnScanout(gate, 121_000_000L, toScreen = true, catchUp = false, newerReady = false, collapseBursts = true))
    }
}
