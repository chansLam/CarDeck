package com.android.systemui.carplay.media

import com.android.systemui.carplay.airplay.VideoCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-logic tests for [VideoDecoderHealthStateMachine] and [VideoSurfaceSessionRegistry]:
 * 1. Output stall / high render latency skips rendering (`SKIP_RENDER`) without resetting the codec
 *    or breaking the GOP reference chain.
 * 2. Any reset or encoded frame drop always requires SPS/PPS + fresh IDR, blocks P-frames, and
 *    requests a sync frame.
 * 3. Non-current `sessionId` output is discarded (`DISCARD_AND_DESTROY`) so two decoders never
 *    render onto the same Surface.
 * 4. Surface / output-format size mismatch triggers rebuild and records `CARPLAY.video.health`.
 * 5. PTS / renderTime regression is flagged without reordering output.
 */
class VideoDecoderHealthStateMachineTest {
    @Test fun lateFinalPictureIsShownAndEndsTheSkipStreak() {
        val sm = VideoDecoderHealthStateMachine(sessionId = 10L)
        repeat(100) { index ->
            sm.evaluateOutput(10, index * 2L, 1, 800, 550, true, hasReplacement = true)
            val last = sm.evaluateOutput(10, index * 2L + 1, 2, 800, 550, true, hasReplacement = false)
            assertEquals(VideoDecoderHealthStateMachine.OutputAction.RENDER, last.action)
            assertEquals(0, sm.consecutiveAnomalies)
        }
        assertEquals(100, sm.renderSkippedFrames)
        assertEquals(0, sm.resets)
    }

    private val idrFrame = byteArrayOf(0, 0, 0, 1, 0x65, 0x88.toByte(), 0x84.toByte())
    private val pFrame = byteArrayOf(0, 0, 0, 1, 0x41, 0x9A.toByte(), 0x22)

    @Test
    fun stallSkipsRenderOnlyWithoutResettingCodecOrBreakingReferenceChain() {
        val sm = VideoDecoderHealthStateMachine(sessionId = 10L)
        sm.onConfigured(1920, 720)
        assertTrue(sm.acceptsEncodedFrame(idrFrame, VideoCodec.H264))
        assertFalse(sm.awaitingIdr)
        assertTrue(sm.acceptsEncodedFrame(pFrame, VideoCodec.H264))

        // Render latency exceeds 250 ms -> SKIP_RENDER, NOT codec reset.
        val decision = sm.evaluateOutput(
            activeSessionId = 10L,
            presentationUs = 1_000_000L,
            renderWallNs = 10_000_000_000L,
            renderLatencyNs = 320_000_000L,
            maxRenderLatencyNs = 250_000_000L,
            behindSchedule = true,
        )
        assertEquals(VideoDecoderHealthStateMachine.OutputAction.SKIP_RENDER, decision.action)
        assertEquals(0, sm.resets)
        assertEquals(0, sm.droppedEncodedFrames)
        assertEquals(1, sm.renderSkippedFrames)
        assertFalse("skipping render must not break GOP reference chain", sm.awaitingIdr)
        assertTrue("subsequent P-frame still decodes cleanly", sm.acceptsEncodedFrame(pFrame, VideoCodec.H264))
    }

    @Test
    fun resetAndEncodedDropAlwaysRequireSpsPpsAndFreshIdrAndRequestSyncFrame() {
        val sm = VideoDecoderHealthStateMachine(sessionId = 11L)
        sm.onConfigured(1920, 720)
        assertTrue(sm.acceptsEncodedFrame(idrFrame, VideoCodec.H264))
        assertTrue(sm.acceptsEncodedFrame(pFrame, VideoCodec.H264))

        val resetPlan = sm.onReset("codec_flush")
        assertTrue(resetPlan.requireSpsPps)
        assertTrue(resetPlan.requireIdr)
        assertTrue(resetPlan.requestSyncFrame)
        assertTrue(resetPlan.healthEvent.startsWith("CARPLAY.video.health"))
        assertTrue(sm.awaitingIdr)
        assertTrue(sm.needsSpsPps)
        assertFalse("P-frame must be rejected immediately after reset", sm.acceptsEncodedFrame(pFrame, VideoCodec.H264))
        assertTrue("IDR releases gate after reset", sm.acceptsEncodedFrame(idrFrame, VideoCodec.H264))
        assertFalse(sm.awaitingIdr)
        assertTrue(sm.acceptsEncodedFrame(pFrame, VideoCodec.H264))

        val dropPlan = sm.onEncodedFrameDropped("decrypt_auth")
        assertTrue(dropPlan.requestSyncFrame)
        assertEquals(1, sm.droppedEncodedFrames)
        assertTrue(sm.awaitingIdr)
        assertFalse(sm.acceptsEncodedFrame(pFrame, VideoCodec.H264))
    }

    @Test
    fun staleSessionOutputIsDiscardedAndSignalsDestroy() {
        VideoSurfaceSessionRegistry.resetForTest()
        val surfaceKey = 12345
        val oldSession = VideoSurfaceSessionRegistry.nextSessionId()
        val newSession = VideoSurfaceSessionRegistry.nextSessionId()
        VideoSurfaceSessionRegistry.claim(surfaceKey, oldSession)
        assertTrue(VideoSurfaceSessionRegistry.isOwner(surfaceKey, oldSession))

        // New session claims the same Surface -> old session loses ownership immediately.
        VideoSurfaceSessionRegistry.claim(surfaceKey, newSession)
        assertFalse(VideoSurfaceSessionRegistry.isOwner(surfaceKey, oldSession))
        assertTrue(VideoSurfaceSessionRegistry.isOwner(surfaceKey, newSession))

        val staleSm = VideoDecoderHealthStateMachine(sessionId = oldSession)
        val decision = staleSm.evaluateOutput(
            activeSessionId = newSession,
            presentationUs = 2_000_000L,
            renderWallNs = 20_000_000_000L,
            renderLatencyNs = 20_000_000L,
            maxRenderLatencyNs = 250_000_000L,
            behindSchedule = false,
        )
        assertEquals(VideoDecoderHealthStateMachine.OutputAction.DISCARD_AND_DESTROY, decision.action)
        assertEquals(1, staleSm.staleSessionDrops)
        assertNotNull(decision.healthEvent)
        assertTrue(decision.healthEvent!!.contains("CARPLAY.video.health"))
        assertTrue(decision.healthEvent!!.contains("stale_session"))
    }

    @Test
    fun sizeMismatchTriggersRebuildAndMacroblockAlignmentDoesNot() {
        val sm = VideoDecoderHealthStateMachine(sessionId = 12L)
        sm.onConfigured(1920, 720)
        // Exact match -> no rebuild
        assertNull(sm.checkSizeMismatch(1920, 720, "output_format", allowMacroblockPadding = false))
        // 16px padded coded height (720 -> 720; e.g. 1080 -> 1088) when crop absent -> ok
        sm.onConfigured(1920, 1080)
        assertNull(sm.checkSizeMismatch(1920, 1088, "output_format", allowMacroblockPadding = true))
        // Real mismatch -> rebuild plan + health telemetry
        val plan = sm.checkSizeMismatch(1280, 720, "output_format", allowMacroblockPadding = false)
        assertNotNull(plan)
        assertTrue(plan!!.requireIdr)
        assertTrue(plan.requestSyncFrame)
        assertEquals(1, sm.sizeMismatches)
        assertTrue(plan.healthEvent.contains("sizeMismatch=1"))
    }

    @Test
    fun renderTimeRegressionAndConsecutiveAnomaliesEmitHealthTelemetry() {
        val sm = VideoDecoderHealthStateMachine(sessionId = 13L, anomalyThreshold = 3)
        sm.onConfigured(1920, 720)
        val ok = sm.evaluateOutput(13L, 1000L, 10_000L, 10L, 250L, behindSchedule = false)
        assertEquals(VideoDecoderHealthStateMachine.OutputAction.RENDER, ok.action)
        assertNull(ok.healthEvent)

        // PTS regression
        val reg = sm.evaluateOutput(13L, 900L, 20_000L, 10L, 250L, behindSchedule = false)
        assertEquals(VideoDecoderHealthStateMachine.OutputAction.RENDER, reg.action)
        assertEquals(1, sm.renderTimeRegressions)
        assertNotNull(reg.healthEvent)
        assertTrue(reg.healthEvent!!.contains("render_time_regression"))

        // 2 more skips reach consecutive anomaly threshold = 3
        sm.evaluateOutput(13L, 1100L, 30_000L, 300L, 250L, behindSchedule = true)
        val third = sm.evaluateOutput(13L, 1200L, 40_000L, 300L, 250L, behindSchedule = true)
        assertEquals(VideoDecoderHealthStateMachine.OutputAction.SKIP_RENDER, third.action)
        assertNotNull(third.healthEvent)
        assertTrue(third.healthEvent!!.contains("consecutive_anomalies"))
    }

    @Test
    fun surfaceRegistryReleaseClearsExplicitOwnershipAndAllowsReclaim() {
        VideoSurfaceSessionRegistry.resetForTest()
        val surfaceKey = 54321
        val sessionA = VideoSurfaceSessionRegistry.nextSessionId()
        val sessionB = VideoSurfaceSessionRegistry.nextSessionId()
        VideoSurfaceSessionRegistry.claim(surfaceKey, sessionA)
        assertTrue(VideoSurfaceSessionRegistry.isExplicitlyOwned(surfaceKey, sessionA))
        assertTrue(VideoSurfaceSessionRegistry.isOwner(surfaceKey, sessionA))
        assertFalse(VideoSurfaceSessionRegistry.isOwner(surfaceKey, sessionB))

        VideoSurfaceSessionRegistry.release(surfaceKey, sessionA)
        assertFalse(VideoSurfaceSessionRegistry.isExplicitlyOwned(surfaceKey, sessionA))

        VideoSurfaceSessionRegistry.claim(surfaceKey, sessionB)
        assertFalse(
            "once session B claims the surface, session A must lose ownership immediately",
            VideoSurfaceSessionRegistry.isOwner(surfaceKey, sessionA),
        )
        assertTrue(VideoSurfaceSessionRegistry.isOwner(surfaceKey, sessionB))
    }

    @Test
    fun stallWatchdogRespectsWarmupIdleGapIdrGateAndCooldown() {
        val sm = VideoDecoderHealthStateMachine(sessionId = 14L)
        val baseNs = 100_000_000_000L
        val surfaceAttached = baseNs - 10_000_000_000L
        val resetAt = baseNs - 5_000_000_000L
        val lastQueued = baseNs - 100_000_000L

        // Below MIN_STALL_FRAMES (2 frames like old 1128 log) -> never stalls.
        assertFalse(
            sm.evaluateStallWatchdog(
                consecutiveInputWithoutOutput = 2,
                minStallFrames = 6,
                awaitingFreshIdr = false,
                nowNs = baseNs,
                surfaceAttachedAtNs = surfaceAttached,
                surfaceWarmupNs = 3_500_000_000L,
                decoderResetAtNs = resetAt,
                decoderResetWarmupNs = 2_500_000_000L,
                lastStallCheckNs = 0L,
                stallCheckIntervalNs = 1_500_000_000L,
                lastQueuedNanos = lastQueued,
                stillGapNs = 500_000_000L,
                codecEmittedOutput = false,
                lastOutputRenderedNs = 0L,
                minOutputStallNs = 2_500_000_000L,
            ),
        )

        // While awaiting fresh IDR -> never stalls.
        assertFalse(
            sm.evaluateStallWatchdog(
                consecutiveInputWithoutOutput = 8,
                minStallFrames = 6,
                awaitingFreshIdr = true,
                nowNs = baseNs,
                surfaceAttachedAtNs = surfaceAttached,
                surfaceWarmupNs = 3_500_000_000L,
                decoderResetAtNs = resetAt,
                decoderResetWarmupNs = 2_500_000_000L,
                lastStallCheckNs = 0L,
                stallCheckIntervalNs = 1_500_000_000L,
                lastQueuedNanos = lastQueued,
                stillGapNs = 500_000_000L,
                codecEmittedOutput = false,
                lastOutputRenderedNs = 0L,
                minOutputStallNs = 2_500_000_000L,
            ),
        )

        // Within post-reset warmup (< 2.5s) even when lastOutputRenderedNs==0 -> never stalls.
        assertFalse(
            sm.evaluateStallWatchdog(
                consecutiveInputWithoutOutput = 8,
                minStallFrames = 6,
                awaitingFreshIdr = false,
                nowNs = baseNs,
                surfaceAttachedAtNs = surfaceAttached,
                surfaceWarmupNs = 3_500_000_000L,
                decoderResetAtNs = baseNs - 1_000_000_000L,
                decoderResetWarmupNs = 2_500_000_000L,
                lastStallCheckNs = 0L,
                stallCheckIntervalNs = 1_500_000_000L,
                lastQueuedNanos = lastQueued,
                stillGapNs = 500_000_000L,
                codecEmittedOutput = false,
                lastOutputRenderedNs = 0L,
                minOutputStallNs = 2_500_000_000L,
            ),
        )

        // Cooldown suppresses back-to-back stall escalations.
        assertFalse(
            sm.evaluateStallWatchdog(
                consecutiveInputWithoutOutput = 8,
                minStallFrames = 6,
                awaitingFreshIdr = false,
                nowNs = baseNs,
                surfaceAttachedAtNs = surfaceAttached,
                surfaceWarmupNs = 3_500_000_000L,
                decoderResetAtNs = resetAt,
                decoderResetWarmupNs = 2_500_000_000L,
                lastStallCheckNs = baseNs - 500_000_000L,
                stallCheckIntervalNs = 1_500_000_000L,
                lastQueuedNanos = lastQueued,
                stillGapNs = 500_000_000L,
                codecEmittedOutput = false,
                lastOutputRenderedNs = 0L,
                minOutputStallNs = 2_500_000_000L,
            ),
        )

        // True wedged decoder: >=6 frames, active stream, past warmup + stall window -> triggers.
        assertTrue(
            sm.evaluateStallWatchdog(
                consecutiveInputWithoutOutput = 6,
                minStallFrames = 6,
                awaitingFreshIdr = false,
                nowNs = baseNs,
                surfaceAttachedAtNs = surfaceAttached,
                surfaceWarmupNs = 3_500_000_000L,
                decoderResetAtNs = resetAt,
                decoderResetWarmupNs = 2_500_000_000L,
                lastStallCheckNs = 0L,
                stallCheckIntervalNs = 1_500_000_000L,
                lastQueuedNanos = lastQueued,
                stillGapNs = 500_000_000L,
                codecEmittedOutput = false,
                lastOutputRenderedNs = 0L,
                minOutputStallNs = 2_500_000_000L,
            ),
        )
    }
}
