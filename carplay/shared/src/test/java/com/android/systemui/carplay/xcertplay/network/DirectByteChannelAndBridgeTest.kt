package com.android.systemui.carplay.xcertplay.network

import com.android.systemui.carplay.shared.BuildConfig
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class DirectByteChannelAndBridgeTest {

    @Test
    fun directRingIsDefaultUsbSwitchStaysOff() {
        assertTrue(BuildConfig.CarDeck_WIRED_NCM_DIRECT)
        assertFalse(BuildConfig.CarDeck_WIRED_NCM_DIRECT_USB)
        assertTrue(DirectNcmBridge.isFeatureEnabled)
        assertFalse(DirectNcmBridge.isUsbDirectEnabled)
    }

    @Test
    fun bridgeDoesNotLoadNativeLibraryWhenSwitchIsOff() {
        val loadCalls = AtomicInteger(0)
        val bridge = DirectNcmBridge(
            onTxFrameCallback = { true },
            featureEnabled = false,
            libraryLoader = { loadCalls.incrementAndGet() },
        )

        assertFalse(bridge.create(ByteArray(6), "fe80::2"))
        assertFalse(bridge.start())
        assertEquals(0, loadCalls.get())
        assertEquals("direct uninitialized", bridge.getStats())
        bridge.close()
    }

    @Test
    fun repeatedCloseDoesNotReleaseAReusedPort() {
        val occupied = mutableSetOf(49152)
        val ring = DirectByteRingBuffer(capacity = 64)
        val stream = DirectByteChannelInputStream(ring) { occupied.remove(49152) }
        stream.close()
        assertTrue(ring.isClosed)
        assertTrue(occupied.isEmpty())
        occupied.add(49152)
        stream.close()
        assertTrue(49152 in occupied)
    }

    @Test
    fun ringBufferPreservesOrderAcrossWrapAroundAndPartialReads() {
        val ring = DirectByteRingBuffer(capacity = 64)
        val stream = DirectByteChannelInputStream(ring)

        val expected = ByteArray(200) { (it * 31 + 7).toByte() }
        val actual = ByteArrayOutputStream()

        val producer = Thread {
            var pos = 0
            val chunkSizes = intArrayOf(7, 19, 3, 25, 11, 13, 17)
            var idx = 0
            while (pos < expected.size) {
                val len = minOf(chunkSizes[idx++ % chunkSizes.size], expected.size - pos)
                while (!ring.offer(expected, pos, len)) {
                    Thread.sleep(1)
                }
                pos += len
            }
            ring.markEof()
        }
        producer.start()

        val buf = ByteArray(11)
        while (true) {
            val n = stream.read(buf, 0, buf.size)
            if (n < 0) break
            actual.write(buf, 0, n)
        }
        producer.join(2_000)

        assertArrayEquals(expected, actual.toByteArray())
        assertEquals(expected.size.toLong(), ring.offeredBytes)
        assertEquals(expected.size.toLong(), ring.consumedBytes)
    }

    @Test
    fun ringBufferAppliesBackpressureWithoutDroppingData() {
        val ring = DirectByteRingBuffer(capacity = 32)
        val first = ByteArray(24) { it.toByte() }
        val second = ByteArray(16) { (100 + it).toByte() }

        assertTrue(ring.offer(first))
        assertEquals(24, ring.availableBytes())
        assertEquals(8, ring.freeBytes())

        // 16 bytes do not fit into 8 free bytes -> must refuse cleanly without partial write or drop.
        assertFalse(ring.offer(second))
        assertEquals(1L, ring.backpressureEvents)
        assertEquals(24, ring.availableBytes())

        val drained = ByteArray(16)
        assertEquals(16, ring.read(drained, 0, drained.size))
        assertArrayEquals(first.copyOfRange(0, 16), drained)

        // Now 24 bytes free -> second chunk succeeds.
        assertTrue(ring.offer(second))
        ring.markEof()

        val tail = ByteArray(24)
        var off = 0
        while (off < tail.size) {
            val n = ring.read(tail, off, tail.size - off)
            assertTrue(n > 0)
            off += n
        }
        assertArrayEquals(first.copyOfRange(16, 24) + second, tail)
        assertEquals(-1, ring.read(ByteArray(1), 0, 1))
    }

    @Test
    fun closingRingBufferUnblocksWaitingReaderImmediately() {
        val ring = DirectByteRingBuffer(capacity = 64)
        val stream = DirectByteChannelInputStream(ring)
        val started = CountDownLatch(1)
        val result = AtomicInteger(99)

        val reader = Thread {
            started.countDown()
            result.set(stream.read(ByteArray(16), 0, 16))
        }
        reader.start()
        assertTrue(started.await(2, TimeUnit.SECONDS))
        Thread.sleep(30)

        stream.close()
        reader.join(2_000)
        assertFalse(reader.isAlive)
        assertEquals(-1, result.get())
        assertTrue(ring.isClosed)
    }

    @Test
    fun directPortAllocatorAvoidsAirPlay7000AndFallbackRange() {
        val ports = mutableSetOf<Int>()
        repeat(64) {
            val p = DirectPortAllocator.allocate(ports)
            assertTrue("port $p must be ephemeral", p in DirectPortAllocator.RANGE_START..DirectPortAllocator.RANGE_END)
            assertFalse("port $p must not overlap 7000..7010", p in 7000..7010)
            assertTrue(ports.add(p))
        }
    }

    @Test
    fun stage3UsbfsSkeletonValidatesApi19BoundsAndStaysDisabledByDefault() {
        val cfg = DirectUsbfsRxConfig(
            usbfsFd = 42,
            bulkInEndpoint = 0x82,
            usbMaxPacketSize = 512,
            readChunkBytes = DirectUsbfsRxSkeleton.API19_MAX_BULK_CHUNK_BYTES,
            readTimeoutMillis = 200,
        )
        val skeleton = DirectUsbfsRxSkeleton()
        assertFalse(skeleton.isEnabled)
        assertFalse(skeleton.tryAttach(cfg))
        assertFalse(skeleton.isActive)
        skeleton.close()
    }

    @Test(expected = IllegalArgumentException::class)
    fun stage3UsbfsConfigRejectsOversizedApi19Chunk() {
        DirectUsbfsRxConfig(
            usbfsFd = 42,
            bulkInEndpoint = 0x82,
            readChunkBytes = 32_768,
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun stage3UsbfsConfigRejectsOutEndpoint() {
        DirectUsbfsRxConfig(
            usbfsFd = 42,
            bulkInEndpoint = 0x02,
        )
    }
}
