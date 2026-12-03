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
