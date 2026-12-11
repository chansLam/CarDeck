package com.android.systemui.carplay.airplay

import com.android.systemui.carplay.media.AndroidMediaSink
import com.android.systemui.carplay.xcertplay.network.DirectByteChannelInputStream
import com.android.systemui.carplay.xcertplay.network.DirectByteRingBuffer
import com.android.systemui.carplay.xcertplay.transport.IphoneUsbException
import com.android.systemui.carplay.xcertplay.transport.UsbMuxFrameBuffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ProtocolException
import java.net.Socket
import java.net.SocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
class AirPlaySecurityHardeningTest {

    @Test
    fun unauthenticatedSessionAllowsOnlyPairAndGetInfoAndRejectsRestWith401() {
        var sessionActiveCalls = 0
        var commandCalls = 0
        var setupCalls = 0
        var feedbackCalls = 0
        var bufferedControlCalls = 0
        val session = newSession(
            listener = object : AirPlaySessionListener {
                override fun onSessionActive(session: AirPlaySession) { sessionActiveCalls++ }
                override fun onCommand(session: AirPlaySession, type: String, params: Map<String, Any?>) { commandCalls++ }
            },
            media = object : AirPlayMediaHandler {
                override fun onScreen(session: AirPlaySession, type: Int, stream: Map<String, Any?>): Int? {
                    setupCalls++
                    return 1234
                }
                override fun onFeedback(session: AirPlaySession): Map<String, Any?>? {
                    feedbackCalls++
                    return emptyMap()
                }
                override fun onBufferedAudioControl(session: AirPlaySession, method: String, body: Map<String, Any?>): Map<String, Any?>? {
                    bufferedControlCalls++
                    return null
                }
            },
        )
        try {
            // Allowed pre-auth endpoints
            val infoResp = invokeHandle(session, "GET", "/info")
            assertEquals(null, infoResp.status)
            assertTrue(infoResp.body.isNotEmpty())

            val pairSetupResp = invokeHandle(
                session,
                "POST",
                "/pair-setup",
                Tlv8Codec.encode(listOf(Tlv8Item(0x06, byteArrayOf(1)))),
            )
            assertEquals(null, pairSetupResp.status)
            assertTrue(pairSetupResp.body.isNotEmpty())

            val pairVerifyResp = invokeHandle(
                session,
                "POST",
                "/pair-verify",
                Tlv8Codec.encode(listOf(Tlv8Item(0x06, byteArrayOf(1)))),
            )
            assertEquals(null, pairVerifyResp.status)
            assertTrue(pairVerifyResp.body.isNotEmpty())

            // Disallowed pre-auth endpoints must all return 401
            val rejected = listOf(
                Triple("SETUP", "rtsp://host/1", BplistCodec.encode(mapOf("streams" to listOf(mapOf("type" to 110))))),
                Triple("RECORD", "rtsp://host/1", ByteArray(0)),
                Triple("TEARDOWN", "rtsp://host/1", ByteArray(0)),
                Triple("POST", "/auth-setup", byteArrayOf(0x01)),
                Triple("POST", "/command", BplistCodec.encode(mapOf("type" to "requestUI"))),
                Triple("POST", "/feedback", ByteArray(0)),
                Triple("POST", "/info", ByteArray(0)),
                Triple("SETRATE", "rtsp://host/1", BplistCodec.encode(mapOf("rate" to 1))),
                Triple("SETRATEANCHORTIME", "rtsp://host/1", BplistCodec.encode(mapOf("rate" to 1))),
                Triple("GETANCHOR", "rtsp://host/1", ByteArray(0)),
                Triple("FLUSHBUFFERED", "rtsp://host/1", BplistCodec.encode(mapOf("flushUntilTS" to 0))),
            )
            for ((method, path, body) in rejected) {
                val resp = invokeHandle(session, method, path, body)
                assertEquals("Expected 401 for unauthenticated $method $path", 401, resp.status)
            }
            assertEquals(0, sessionActiveCalls)
            assertEquals(0, commandCalls)
            assertEquals(0, setupCalls)
            assertEquals(0, feedbackCalls)
            assertEquals(0, bufferedControlCalls)
        } finally {
            session.close()
        }
    }

    @Test
    fun screenCodecRejectsFrameShorterThanAeadTag() {
        assertThrows(IllegalArgumentException::class.java) {
            ScreenCodec.decryptFrameInto(
                key = ByteArray(32),
                counter = 0L,
                header = ByteArray(128),
                body = byteArrayOf(0, 0, 0, 1, 0x65),
                bodyLength = 5,
            )
        }
    }

    @Test
    fun screenStreamDropsShortUnauthenticatedFramesAndClosesAfterLimit() {
        val ring = DirectByteRingBuffer(capacity = 64 * 1024)
        val input = DirectByteChannelInputStream(ring)
        val stream = ScreenStream(
            key = ByteArray(32),
            expectedPeer = InetAddress.getByName("127.0.0.1"),
        )
        val frames = AtomicInteger(0)
        val dropped = AtomicInteger(0)
        val closedCause = AtomicReference<Throwable?>()
        val closedLatch = CountDownLatch(1)

        stream.listenDirect(
            input,
            object : ScreenStream.Listener {
                override fun onFrame(naluBytes: ByteArray) { frames.incrementAndGet() }
                override fun onFrameDropped() { dropped.incrementAndGet() }
                override fun onClosed(cause: Throwable?) {
                    closedCause.set(cause)
                    closedLatch.countDown()
                }
            },
        )

        val shortBody = byteArrayOf(0, 0, 0, 1, 0x65)
        val header = ByteArray(128)
        header[0] = shortBody.size.toByte()
        header[4] = 0 // OP_VIDEO_FRAME
        val packet = header + shortBody
        repeat(30) {
            assertTrue(ring.offer(packet, 0, packet.size))
        }
        ring.markEof()

        assertTrue(closedLatch.await(3, TimeUnit.SECONDS))
        assertEquals(0, frames.get())
        assertEquals(30, dropped.get())
        assertTrue(closedCause.get() is IllegalArgumentException)
        stream.close()
    }

    @Test
    fun streamBufferEnforcesHardCapacityCap() {
        val buffer = StreamBuffer(initialCapacity = 16, maxCapacity = 64)
        buffer.append(ByteArray(32), 32)
        assertEquals(32, buffer.size)
        assertThrows(ProtocolException::class.java) {
            buffer.append(ByteArray(33), 33)
        }
        assertEquals(32, buffer.size)
    }

    @Test
    fun usbMuxFrameBufferEnforcesHardCapacityCap() {
        val buffer = UsbMuxFrameBuffer()
        val chunk = ByteArray(64 * 1024)
        repeat(4) { buffer.append(chunk) }
        assertEquals(256 * 1024, buffer.bufferedBytes)
        assertThrows(IphoneUsbException.Protocol::class.java) {
            buffer.append(byteArrayOf(1))
        }
        assertEquals(0, buffer.bufferedBytes)
    }

    @Test
    fun pairVerifyRejectsWrongKeyLengthAndAllZeroClientKey() {
        val pv1 = PairVerify(AirPlayIdentity.generate(), PairingStore())
        val shortResp = Tlv8Codec.decode(
            pv1.handle(
                Tlv8Codec.encode(
                    listOf(
                        Tlv8Item(0x06, byteArrayOf(1)),
                        Tlv8Item(0x03, ByteArray(16) { 1 }),
                    ),
                ),
            ),
        )
        assertEquals(2, shortResp[0x07]?.firstOrNull()?.toInt()?.and(0xff))
        assertNull(pv1.shared)

        val pv2 = PairVerify(AirPlayIdentity.generate(), PairingStore())
        val zeroResp = Tlv8Codec.decode(
            pv2.handle(
                Tlv8Codec.encode(
                    listOf(
                        Tlv8Item(0x06, byteArrayOf(1)),
                        Tlv8Item(0x03, ByteArray(32)),
                    ),
                ),
            ),
        )
        assertEquals(2, zeroResp[0x07]?.firstOrNull()?.toInt()?.and(0xff))
        assertNull(pv2.shared)
    }

    @Test
    fun bplistRejectsInlineCountExceedingDataWithoutIndexOutOfBounds() {
        // Minimal bplist with one 0x4f-free inline data object (marker 0x45 = data of length 5)
        // placed at the end of a truncated buffer so position + 5 > bytes.size.
        val valid = BplistCodec.encode(byteArrayOf(1, 2, 3, 4, 5))
        // Corrupt the object offset to point to byte (bytes.size - 33) -> still < offsetTable?
        // Actually craft a minimal 41-byte bplist where object at offset 8 has marker 0x4e (14 bytes data)
        // while total buffer is only 41 bytes, wait: 8 + 1 + 14 = 23 <= 41, so use marker 0x4e at offset (offsetTable - 1)
        // when trailer is right after offsetTable (size 42: 8 magic + 1 marker + 1 offset + 32 trailer):
        // Better: construct a 41-byte bplist where object is at offset 8, offsetTable is at 9, trailer is 9..41 (Wait: 9+1+32=42).
        // Marker 0x6f? For UTF-16BE (type 0x6) with nibble 0x0e (14 chars = 28 bytes): 9 + 28 = 37 <= 42.
        // Use marker 0x4e (14 bytes data) in a 42-byte buffer where offset is at index 8? No, 9+14=23<=42.
        // We need bytes.size - position < nibble: since trailer is 32 bytes, offset < offsetTable <= bytes.size - 32,
        // bytes.size - position is always >= 32! Wait: what about type 0x4/0x5 with extended count, OR position == bytes.size?
        // Verify extended count missing / invalid marker throws IllegalArgumentException (not ArrayIndexOutOfBounds).
        val encoded = BplistCodec.encode("abcdefghijklmno") // length 15 -> uses extended count 0x5f 0x10 0x0f
        val markerIdx = 8
        // Corrupt sizeMarker from 0x10 (int) to 0x20 (real, not int)
        encoded[markerIdx + 1] = 0x20
        assertThrows(IllegalArgumentException::class.java) {
            BplistCodec.decode(encoded)
        }
        // Corrupt extended count byte to 0xff (larger than data)
        val encoded2 = BplistCodec.encode("abcdefghijklmno")
        encoded2[markerIdx + 2] = 0xff.toByte()
        assertThrows(IllegalArgumentException::class.java) {
            BplistCodec.decode(encoded2)
        }
        assertTrue(valid.isNotEmpty())
    }

    @Test
    fun androidMediaSinkIgnoresLateAudioAndMicrophoneCallbacksAfterClose() {
        val sink = AndroidMediaSink()
        sink.close()

        val id = AudioStreamId(100, "media")
        val format = AudioFormat(AudioCodecKind.AAC_LC, 48_000, 2, 100, "media")
        sink.onAudioStarted(id, format, 0)
        sink.onAudioRtp(id, format, ByteArray(32), 1024)
        sink.onMicrophoneStarted(
            AudioStreamId(100, "telephony"),
            MicrophoneConfig(
                audioType = "telephony",
                sampleRate = 16_000,
                channels = 1,
                payloadType = 100,
                frameMillis = 20,
                host = InetAddress.getLoopbackAddress(),
                port = 49152,
                key = ByteArray(32),
            ),
        )

        val renderers = AndroidMediaSink::class.java.getDeclaredField("audioRenderers")
            .apply { isAccessible = true }.get(sink) as Map<*, *>
        val uplinks = AndroidMediaSink::class.java.getDeclaredField("microphoneUplinks")
            .apply { isAccessible = true }.get(sink) as Map<*, *>
        assertTrue("Late audio callback leaked an AudioRenderer after close()", renderers.isEmpty())
        assertTrue("Late mic callback leaked a MicrophoneUplink after close()", uplinks.isEmpty())
    }

    private fun invokeHandle(
        session: AirPlaySession,
        method: String,
        path: String,
        body: ByteArray = ByteArray(0),
    ): RtspMessage.Response =
        AirPlaySession::class.java.getDeclaredMethod("handle", RtspMessage.Request::class.java)
            .apply { isAccessible = true }
            .invoke(session, RtspMessage.Request(method, path, "RTSP/1.0", emptyMap(), body)) as RtspMessage.Response

    private fun newSession(
        listener: AirPlaySessionListener = object : AirPlaySessionListener {},
        media: AirPlayMediaHandler = object : AirPlayMediaHandler {},
    ): AirPlaySession = AirPlaySession(
        socket = object : Socket() {
            override fun getRemoteSocketAddress(): SocketAddress =
                InetSocketAddress(InetAddress.getLoopbackAddress(), 1234)
        },
        config = AirPlayConfig(
            deviceName = "test",
            deviceId = "02:00:00:00:00:02",
            btMac = "02:00:00:00:00:01",
            sourceVersion = "1.0",
            main = AirPlayDisplayConfig(widthPixels = 800, heightPixels = 480),
            mainBufferedAudio = true,
        ),
        identity = AirPlayIdentity.generate(),
        pairings = PairingStore(),
        mfi = null,
        listener = listener,
        media = media,
    )
}
