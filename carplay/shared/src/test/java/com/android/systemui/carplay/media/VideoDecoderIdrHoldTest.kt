package com.android.systemui.carplay.media

import android.graphics.SurfaceTexture
import android.media.MediaCrypto
import android.media.MediaFormat
import android.view.Surface
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowMediaCodec
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Verifies the explicit IDR hold gate in [VideoDecoder]:
 *  1. After surface detach + recreate (codec rebuild), live P-frames arriving before a fresh IDR
 *     are dropped/held and never queued into MediaCodec, while a keyframe is requested.
 *  2. Once a fresh IDR arrives, the hold gate releases and subsequent P-frames decode normally.
 *  3. If no fresh IDR arrives within [VideoDecoder.idrHoldTimeoutNs], the decoder rebuilds itself
 *     and re-requests a keyframe.
 *  4. Decrypt/auth failure ([VideoDecoder.onFrameDropped]) clears pending frames, re-enters the
 *     IDR hold gate (blocking P-frames), and rate-limits keyframe requests.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
class VideoDecoderIdrHoldTest {
    private val sps = byteArrayOf(0x67, 0x42, 0xC0.toByte(), 0x1E)
    private val pps = byteArrayOf(0x68, 0xCE.toByte())
    private val avcC = byteArrayOf(1, 0x42, 0xC0.toByte(), 0x1E, 0xFF.toByte(), 0xE1.toByte(), 0, sps.size.toByte()) +
        sps + byteArrayOf(1, 0, pps.size.toByte()) + pps
    // Annex-B IDR (NAL type 5) and non-IDR P-frame (NAL type 1).
    private val idrFrame = byteArrayOf(0, 0, 0, 1, 0x65, 0x88.toByte(), 0x84.toByte(), 0x21)
    private val pFrame = byteArrayOf(0, 0, 0, 1, 0x41, 0x9A.toByte(), 0x22, 0x11)

    private lateinit var fakeCodec: RecordingCodec
    private val sinks = ArrayList<AndroidMediaSink>()

    private class RecordingCodec : ShadowMediaCodec.CodecConfig.Codec {
        val configuredSurfaces = CopyOnWriteArrayList<Surface?>()
        val processedNalHeaders = CopyOnWriteArrayList<Int>()

        override fun process(input: ByteBuffer, output: ByteBuffer) {
            val bytes = ByteArray(input.remaining())
            input.get(bytes)
            // Find the last NAL start code header byte (after optional in-band SPS/PPS).
            var lastNalType = -1
            var i = 0
            while (i + 4 < bytes.size) {
                if (bytes[i] == 0.toByte() && bytes[i + 1] == 0.toByte() &&
                    bytes[i + 2] == 0.toByte() && bytes[i + 3] == 1.toByte()
                ) {
                    lastNalType = bytes[i + 4].toInt() and 0x1F
                    i += 4
                } else {
                    i++
                }
            }
            if (lastNalType >= 0) processedNalHeaders += lastNalType
            output.put(0x01)
        }

        override fun onConfigured(format: MediaFormat?, surface: Surface?, crypto: MediaCrypto?, flags: Int) {
            configuredSurfaces += surface
        }
    }

    @Before fun setUp() {
        fakeCodec = RecordingCodec()
        ShadowMediaCodec.addDecoder(
            MediaFormat.MIMETYPE_VIDEO_AVC,
            ShadowMediaCodec.CodecConfig(64 * 1024, 64 * 1024, fakeCodec),
        )
    }

    @After fun tearDown() {
        sinks.forEach { sink ->
            sink.close()
            sink.awaitVideoReleased(5_000)
        }
        ShadowMediaCodec.clearCodecs()
    }

    @Test fun livePFramesBeforeFreshIdrAreBlockedAfterSurfaceRebuild() {
        val a = newSurface()
        val b = newSurface()
        val keyFrameRequests = AtomicInteger(0)
        val sink = AndroidMediaSink(surface = a, videoWidth = 1920, videoHeight = 720).also { sinks += it }
        sink.setVideoRecoveryHandler(110) { keyFrameRequests.incrementAndGet() }

        // Initial stream establishes on surface A with an IDR + P-frame.
        sink.onVideoConfig(110, avcC)
        sink.onVideoFrame(110, idrFrame)
        sink.onVideoFrame(110, pFrame)
        assertTrue(barrier(sink))
        assertEquals(listOf(5, 1), fakeCodec.processedNalHeaders.toList())

        // Detach without parking (mimics KitKat where setOutputSurface is unavailable and codec is released).
        val detach = sink.beginSurfaceDetach(a, parkMain = false)
        assertTrue(detach.await())
        assertEquals(DetachOutcome.RELEASED, detach.requests.single().outcome)

        fakeCodec.processedNalHeaders.clear()
        keyFrameRequests.set(0)

        // Attach recreated surface B: decoder rebuilds and enters the IDR hold gate.
        // Live P-frames arriving before iOS sends a fresh IDR must NOT reach the VPU.
        sink.setSurface(110, b)
        sink.onVideoFrame(110, pFrame)
        sink.onVideoFrame(110, pFrame)
        assertTrue(barrier(sink))

        assertTrue("rebuilt decoder must stay in IDR hold gate until fresh IDR", mainDecoder(sink).awaitingFreshIdr)
        assertTrue("no pre-detach or P-frames may be fed into freshly rebuilt VPU", fakeCodec.processedNalHeaders.isEmpty())
        assertTrue("keyframe must be requested immediately on returning surface", awaitUntil { keyFrameRequests.get() >= 1 })

        // Fresh IDR arrives -> hold gate opens, then P-frame decodes normally.
        sink.onVideoFrame(110, idrFrame)
        sink.onVideoFrame(110, pFrame)
        assertTrue(barrier(sink))

        assertFalse("IDR hold gate must clear once fresh IDR is queued", mainDecoder(sink).awaitingFreshIdr)
        assertEquals(listOf(5, 1), fakeCodec.processedNalHeaders.toList())
    }

    @Test fun idrHoldTimeoutRebuildsDecoderAndRequestsKeyframe() {
        val a = newSurface()
        val b = newSurface()
        val keyFrameRequests = AtomicInteger(0)
        val diagnostics = CopyOnWriteArrayList<String>()
        val sink = AndroidMediaSink(surface = a, videoWidth = 1920, videoHeight = 720).also { sinks += it }
        sink.setVideoRecoveryHandler(110) { keyFrameRequests.incrementAndGet() }
        sink.setVideoDiagnosticHandler(110) { diagnostics += it }

        sink.onVideoConfig(110, avcC)
        sink.onVideoFrame(110, idrFrame)
        assertTrue(barrier(sink))
        val decoder = mainDecoder(sink)
        decoder.idrHoldTimeoutNs = 120_000_000L // 120 ms for fast deterministic test
        decoder.keyFrameCooldownNs = 50_000_000L

        // Release on detach, then attach surface B without sending any IDR.
        assertTrue(sink.beginSurfaceDetach(a, parkMain = false).await())
        val configsBefore = fakeCodec.configuredSurfaces.size
        keyFrameRequests.set(0)

        sink.setSurface(110, b)
        // onConfigured runs inside configureDecoder, before the worker requests the next IDR.
        // Keep the original deadline and wait for both observable effects of recovery.
        awaitUntil(timeoutMs = 3_000L) {
            fakeCodec.configuredSurfaces.size >= configsBefore + 2 && keyFrameRequests.get() >= 2
        }

        assertTrue(
            "IDR hold timeout should rebuild MediaCodec (configured=${fakeCodec.configuredSurfaces.size}, before=$configsBefore)",
            fakeCodec.configuredSurfaces.size >= configsBefore + 2,
        )
        assertTrue(
            "IDR hold timeout should log recovery diagnostic",
            diagnostics.any { "IDR hold timed out" in it },
        )
        assertTrue("timeout should re-request keyframe", keyFrameRequests.get() >= 2)
    }

    @Test fun frameDroppedEntersIdrHoldGateAndRateLimitsKeyframeRequests() {
        val a = newSurface()
        val keyFrameRequests = AtomicInteger(0)
        val sink = AndroidMediaSink(surface = a, videoWidth = 1920, videoHeight = 720).also { sinks += it }
        sink.setVideoRecoveryHandler(110) { keyFrameRequests.incrementAndGet() }

        sink.onVideoConfig(110, avcC)
        sink.onVideoFrame(110, idrFrame)
        assertTrue(barrier(sink))
        fakeCodec.processedNalHeaders.clear()
        keyFrameRequests.set(0)

        // Simulate decrypt/auth failure burst from ScreenStream -> CarPlayMediaEngine -> AndroidMediaSink.
        sink.onVideoFrameDropped(110)
        sink.onVideoFrameDropped(110)
        sink.onVideoFrame(110, pFrame)
        sink.onVideoFrame(110, pFrame)
        assertTrue(barrier(sink))

        assertTrue("onVideoFrameDropped must enter IDR hold gate", mainDecoder(sink).awaitingFreshIdr)
        assertTrue("P-frames after decrypt drop must not reach decoder", fakeCodec.processedNalHeaders.isEmpty())
        assertTrue("drop must trigger keyframe request", awaitUntil { keyFrameRequests.get() >= 1 })
        Thread.sleep(60)
        assertEquals("burst of drops within cooldown must send at most 1 keyframe request", 1, keyFrameRequests.get())

        // Fresh IDR recovers cleanly.
        sink.onVideoFrame(110, idrFrame)
        assertTrue(barrier(sink))
        assertFalse(mainDecoder(sink).awaitingFreshIdr)
        assertEquals(listOf(5), fakeCodec.processedNalHeaders.toList())
    }

    private fun newSurface(): Surface = Surface(SurfaceTexture(0))

    private fun awaitUntil(timeoutMs: Long = 2_000L, condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < deadline) {
            if (condition()) return true
            Thread.sleep(10)
        }
        return condition()
    }

    @Suppress("UNCHECKED_CAST")
    private fun mainDecoder(sink: AndroidMediaSink): VideoDecoder {
        val f = AndroidMediaSink::class.java.getDeclaredField("videoDecoders").apply { isAccessible = true }
        return (f.get(sink) as Map<Int, VideoDecoder>).getValue(110)
    }

    private fun barrier(sink: AndroidMediaSink): Boolean {
        val marker = newSurface()
        val done = CountDownLatch(1)
        val req = mainDecoder(sink).requestDetach(marker, park = false)
        Thread {
            if (mainDecoder(sink).awaitDetach(req, System.nanoTime() + TimeUnit.SECONDS.toNanos(5))) {
                done.countDown()
            }
        }.start()
        return done.await(5, TimeUnit.SECONDS)
    }
}
