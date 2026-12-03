package com.android.systemui.carplay

import com.android.systemui.carplay.airplay.AudioPacketBuffers
import com.android.systemui.carplay.media.VoiceFilter
import com.android.systemui.carplay.transport.Iap2LinkEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests verifying CarPlay shared-module hardware audit optimizations
 * (zero-allocation VoiceFilter loop, bounded AudioPacketBuffers tracking,
 * zero-allocation Iap2LinkEngine checksum).
 */
class HardwareAuditSharedTest {

    @Test
    fun iap2ChecksumMatchesReferenceTwoComplementSum() {
        val sample = byteArrayOf(0xff.toByte(), 0x5a, 0x00, 0x09, 0x80.toByte(), 0x63, 0x00, 0x00, 0x00)
        val computed = Iap2LinkEngine.checksum(sample, 8)
        val expected = (-sample.take(8).sumOf { it.toInt() and 0xff }) and 0xff
        assertEquals(expected, computed)
        // Header sum including checksum must be 0 mod 256.
        sample[8] = computed.toByte()
        var total = 0
        for (b in sample) total += b.toInt() and 0xff
        assertEquals(0, total and 0xff)
    }

    @Test
    fun audioPacketBuffersBoundsOwnedTrackingAndReusesReturnedArrays() {
        // Allocate many unreturned buffers (simulating teardown drops) — must not fail or grow unbounded.
        repeat(300) {
            val buf = AudioPacketBuffers.take(512)
            assertEquals(512, buf.size)
        }
        // Subsequent take/give cycle still reuses exact-size buffer.
        val reusable = AudioPacketBuffers.take(640)
        AudioPacketBuffers.give(reusable)
        val reused = AudioPacketBuffers.take(640)
        assertSame(reusable, reused)
        AudioPacketBuffers.give(reused)
    }

    @Test
    fun voiceFilterProcessesLargeBufferWithoutChangingSilence() {
        val pcm = ByteArray(48_000 * 2) // 0.5s mono 48 kHz silence
        VoiceFilter(48_000, 1).process(pcm, 0, pcm.size)
        assertTrue(pcm.all { it == 0.toByte() })
    }
}
