package com.android.systemui.carplay.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CarPlayHardwareOptTest {

    @Test
    fun scanoutGateMatches55HzOnKitKatImx6() {
        val gate55 = ScanoutGate.forDevice(sdkInt = 19)
        assertEquals(ScanoutGate.REFRESH_55HZ_GAP_NS, gate55.minGapNs())
        assertTrue(gate55.allow(100_000_000L))
        // 16 ms is inside 55 Hz period (18.18 ms) -> must be gated out on i.MX6
        assertFalse(gate55.allow(116_000_000L))
        // 19 ms is past 18.18 ms -> allowed
        assertTrue(gate55.allow(119_000_000L))

        val gate60 = ScanoutGate.forDevice(sdkInt = 29)
        assertEquals(ScanoutGate.MIN_GAP_NS, gate60.minGapNs())

        val explicit55 = ScanoutGate.forDisplayRefreshHz(55)
        assertEquals(18_181_818L, explicit55.minGapNs())
    }

    @Test
    fun videoStatsEmitsCarplayFpsDropFramesAndLatencyFields() {
        var clockNs = 1_000_000_000L
        val stats = VideoStats(nanoTime = { clockNs })
        repeat(150) {
            stats.onReceived(4096)
            stats.onDecodeLatency(14_000_000L)
            if (it % 10 == 0) {
                stats.onDropped()
            } else {
                stats.onRendered()
            }
            clockNs += 33_333_333L
        }
        // Advance past 5-second window
        clockNs += 500_000_000L
        val line = stats.logIfDue()
        assertNotNull(line)
        assertTrue("Expected CARPLAY.fps in $line", line!!.contains("CARPLAY.fps="))
        assertTrue("Expected CARPLAY.dropFrames=15 in $line", line.contains("CARPLAY.dropFrames=15"))
        assertTrue("Expected CARPLAY.latency=14ms in $line", line.contains("CARPLAY.latency=14ms"))
    }
}
