package com.android.systemui.carplay.airplay

import com.android.systemui.carplay.xcertplay.network.DirectByteChannelInputStream
import com.android.systemui.carplay.xcertplay.network.DirectByteRingBuffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
class ScreenStreamDirectInputTest {
    @Test fun corruptFrameConsumesOneNonceAndNextIdrIsDelivered() {
        val key = ByteArray(32) { it.toByte() }
        val plain = byteArrayOf(0, 0, 0, 2, 0x65, 7)
        val header = ByteArray(128).apply { this[0] = (plain.size + ScreenCodec.TAG_SIZE).toByte() }
        fun packet(counter: Long) = header + AirPlayCrypto.chachaSeal(key, AirPlayCrypto.nonce64(counter), plain, header)
        val corrupt = packet(0).apply { this[lastIndex] = (last().toInt() xor 1).toByte() }
        val done = CountDownLatch(1)
        val events = mutableListOf<String>()
        var frame: ByteArray? = null
        ScreenStream(key, InetAddress.getByName("127.0.0.1")).use { stream ->
            stream.listenDirect((corrupt + packet(1)).inputStream(), object : ScreenStream.Listener {
                override fun onFrameDropped() { events.add("drop") }
                override fun onFrame(naluBytes: ByteArray) {
                    frame = naluBytes
                    events.add("frame")
                }
                override fun onClosed(cause: Throwable?) {
                    events.add(cause?.toString() ?: "eof")
                    done.countDown()
                }
            })
            assertTrue(done.await(5, TimeUnit.SECONDS))
        }
        assertEquals(listOf("drop", "frame", "eof"), events)
        assertArrayEquals(byteArrayOf(0, 0, 0, 1, 0x65, 7), frame)
    }

    @Test fun onlyEofBetweenMessagesIsClean() {
        fun read(wire: ByteArray): Throwable? {
            val done = CountDownLatch(1)
            var failure: Throwable? = null
            ScreenStream(ByteArray(32), InetAddress.getByName("127.0.0.1")).use { stream ->
                stream.listenDirect(wire.inputStream(), object : ScreenStream.Listener {
                    override fun onClosed(cause: Throwable?) {
                        failure = cause
                        done.countDown()
                    }
                })
                assertTrue(done.await(2, TimeUnit.SECONDS))
            }
            return failure
        }
        assertNull(read(ByteArray(0)))
        assertTrue(read(ByteArray(127)) is java.io.EOFException)
        assertTrue(read(ByteArray(129).apply { this[0] = 2 }) is java.io.EOFException)
        assertTrue(read(ByteArray(128).apply { this[3] = 1 }) is IllegalArgumentException)
    }


    @Test
    fun listenDirectParsesVideoConfigAndSignalsCleanEof() {
        val ring = DirectByteRingBuffer(capacity = 4096)
        val input = DirectByteChannelInputStream(ring)
        val stream = ScreenStream(
            key = ByteArray(32),
            expectedPeer = InetAddress.getByName("127.0.0.1"),
        )

        val codecRef = AtomicReference<VideoCodec>()
        val configRef = AtomicReference<ByteArray>()
        val closedCause = AtomicReference<Throwable?>()
        val configLatch = CountDownLatch(1)
        val closedLatch = CountDownLatch(1)

        stream.listenDirect(
            input,
            object : ScreenStream.Listener {
                override fun onCodec(codec: VideoCodec) {
                    codecRef.set(codec)
                }

                override fun onConfig(codecData: ByteArray) {
                    configRef.set(codecData)
                    configLatch.countDown()
                }

                override fun onClosed(cause: Throwable?) {
                    closedCause.set(cause)
                    closedLatch.countDown()
                }
            },
        )

        // Build an OP_VIDEO_CONFIG (opcode=1) AirPlay screen message:
        // 128-byte header (bytes 0..3 = bodySize LE, byte 4 = opcode 1) + body containing "avcC" + config bytes.
        val expectedAvcc = byteArrayOf(0x01, 0x64, 0x00, 0x28, 0x55, 0x66)
        val body = byteArrayOf(0, 0, 0, 0, 'a'.code.toByte(), 'v'.code.toByte(), 'c'.code.toByte(), 'C'.code.toByte()) + expectedAvcc
        val header = ByteArray(128)
        header[0] = (body.size and 0xff).toByte()
        header[1] = ((body.size ushr 8) and 0xff).toByte()
        header[2] = ((body.size ushr 16) and 0xff).toByte()
        header[3] = ((body.size ushr 24) and 0xff).toByte()
        header[4] = 1 // OP_VIDEO_CONFIG

        // Feed in small fragmented chunks to exercise partial-read reassembly across the ring.
        val wire = header + body
        var pos = 0
        while (pos < wire.size) {
            val chunk = minOf(19, wire.size - pos)
            assertTrue(ring.offer(wire, pos, chunk))
            pos += chunk
        }
        ring.markEof()

        assertTrue(configLatch.await(2, TimeUnit.SECONDS))
        assertEquals(VideoCodec.H264, codecRef.get())
        assertArrayEquals(expectedAvcc, configRef.get())

        assertTrue(closedLatch.await(2, TimeUnit.SECONDS))
        assertNull(closedCause.get())
        stream.close()
    }

    @Test
    fun defaultAirPlaySessionDoesNotProvideDirectStream() {
        val session = AirPlaySession(
            socket = Socket(),
            config = AirPlayConfig(
                deviceName = "test",
                deviceId = "02:00:00:00:00:02",
                btMac = "02:00:00:00:00:01",
                sourceVersion = "1.0",
                main = AirPlayDisplayConfig(widthPixels = 1920, heightPixels = 720),
            ),
            identity = AirPlayIdentity.generate(),
            pairings = PairingStore(),
            mfi = null,
            listener = object : AirPlaySessionListener {},
            media = object : AirPlayMediaHandler {},
        )
        try {
            assertNull(session.openDirectTcpStreamIfAvailable())
        } finally {
            session.close()
        }
    }
}
