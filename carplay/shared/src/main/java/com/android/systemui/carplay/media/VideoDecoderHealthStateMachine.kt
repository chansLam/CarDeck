package com.android.systemui.carplay.media

import com.android.systemui.carplay.airplay.VideoCodec
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Tracks active session ownership per video surface (by identity hash) so two decoders / sessions
 * can never render into the same Surface simultaneously (which causes severe split/tearing artifacts).
 */
internal object VideoSurfaceSessionRegistry {
    private val nextId = AtomicLong(1L)
    private val surfaceOwners = ConcurrentHashMap<Int, Long>()

    fun nextSessionId(): Long = nextId.getAndIncrement()

    fun claim(surfaceKey: Int, sessionId: Long) {
        if (surfaceKey != 0) surfaceOwners[surfaceKey] = sessionId
    }

    fun isOwner(surfaceKey: Int, sessionId: Long): Boolean {
        if (surfaceKey == 0) return true
        val owner = surfaceOwners[surfaceKey] ?: return true
        return owner == sessionId
    }

    /** True only when [surfaceKey] is explicitly claimed by [sessionId]. */
    fun isExplicitlyOwned(surfaceKey: Int, sessionId: Long): Boolean {
        if (surfaceKey == 0) return false
        return surfaceOwners[surfaceKey] == sessionId
    }

    fun release(surfaceKey: Int, sessionId: Long) {
        if (surfaceKey != 0) surfaceOwners.remove(surfaceKey, sessionId)
    }

    /** Test-only helper. */
    internal fun resetForTest() {
        surfaceOwners.clear()
    }
}

/**
 * Pure-logic video decoder health & corruption-prevention state machine.
 *
 * Enforces the invariants that prevent H.264/HEVC macroblock corruption and tearing:
 * 1. Never drop encoded P-frames silently: on high render latency or stall, skip *rendering*
 *    (`releaseOutputBuffer(idx, false)`) while continuing to decode so the GOP reference chain stays
 *    intact. Only an explicit reset/overflow/decrypt-drop breaks the reference chain, and doing so
 *    ALWAYS arms SPS/PPS + requests an IDR while blocking all P-frames until a fresh IDR arrives.
 * 2. Any reset/rebuild must request an IDR and require SPS/PPS before decoding P-frames.
 * 3. Surface or output-format dimension mismatch triggers MediaCodec rebuild.
 * 4. Non-current `sessionId` output is discarded (`render = false`) and signals decoder destruction.
 * 5. Output release preserves strict dequeue order and detects PTS / renderTime regressions.
 * 6. Emits `CARPLAY.video.health` counters for diagnostic reports.
 */
internal class VideoDecoderHealthStateMachine(
    val sessionId: Long = 1L,
    private val anomalyThreshold: Int = DEFAULT_ANOMALY_THRESHOLD,
) {
    enum class OutputAction {
        /** Normal render (`releaseOutputBuffer(idx, true)`). */
        RENDER,
        /** Decode completed, skip display (`releaseOutputBuffer(idx, false)`), do NOT reset codec. */
        SKIP_RENDER,
        /** Non-current session: discard (`releaseOutputBuffer(idx, false)`) and destroy stale decoder. */
        DISCARD_AND_DESTROY,
    }

    data class OutputDecision(
        val action: OutputAction,
        val healthEvent: String? = null,
    )

    data class ResetPlan(
        val requireSpsPps: Boolean,
        val requireIdr: Boolean,
        val requestSyncFrame: Boolean,
        val healthEvent: String,
    )

    data class Snapshot(
        val sessionId: Long,
        val sizeMismatches: Int,
        val droppedEncodedFrames: Int,
        val renderSkippedFrames: Int,
        val renderTimeRegressions: Int,
        val consecutiveAnomalies: Int,
        val staleSessionDrops: Int,
        val resets: Int,
        val awaitingIdr: Boolean,
        val needsSpsPps: Boolean,
    )

    var configuredWidth: Int = 0
        private set
    var configuredHeight: Int = 0
        private set
    var awaitingIdr: Boolean = true
        private set
    var needsSpsPps: Boolean = true
        private set

    var sizeMismatches: Int = 0
        private set
    var droppedEncodedFrames: Int = 0
        private set
    var renderSkippedFrames: Int = 0
        private set
    var renderTimeRegressions: Int = 0
        private set
    var consecutiveAnomalies: Int = 0
        private set
    var staleSessionDrops: Int = 0
        private set
    var resets: Int = 0
        private set

    private var lastPresentationUs: Long = Long.MIN_VALUE
    private var lastRenderWallNs: Long = Long.MIN_VALUE

    /** Configure or reconfigure decoder dimensions; always arms SPS/PPS + IDR gate. */
    fun onConfigured(width: Int, height: Int) {
        configuredWidth = width
        configuredHeight = height
        awaitingIdr = true
        needsSpsPps = true
        lastPresentationUs = Long.MIN_VALUE
        lastRenderWallNs = Long.MIN_VALUE
        consecutiveAnomalies = 0
    }

    /**
     * Checks whether an encoded frame is allowed into MediaCodec.
     * After any reset/configure, non-IDR P-frames are rejected until a fresh IDR arrives.
     */
    fun acceptsEncodedFrame(nalus: ByteArray, codec: VideoCodec, length: Int = nalus.size): Boolean {
        val isIdr = MediaCodecSupport.isRandomAccess(nalus, codec, length)
        if (awaitingIdr) {
            if (!isIdr) return false
            awaitingIdr = false
            needsSpsPps = false
            return true
        }
        return true
    }

    /**
     * Records an unavoidable encoded frame loss (e.g. decrypt failure or hard queue overflow).
     * Always breaks the reference chain and returns a [ResetPlan] that requests an IDR + SPS/PPS.
     */
    fun onEncodedFrameDropped(reason: String): ResetPlan {
        droppedEncodedFrames++
        return onReset(reason = "encoded_drop:$reason")
    }

    /**
     * Records any decoder reset/flush/rebuild.
     * Always requires SPS/PPS + fresh IDR and requests a sync frame so P-frames are never fed
     * into a reset codec.
     */
    fun onReset(reason: String): ResetPlan {
        resets++
        awaitingIdr = true
        needsSpsPps = true
        lastPresentationUs = Long.MIN_VALUE
        lastRenderWallNs = Long.MIN_VALUE
        consecutiveAnomalies = 0
        return ResetPlan(
            requireSpsPps = true,
            requireIdr = true,
            requestSyncFrame = true,
            healthEvent = formatHealth("reset", "reason=$reason"),
        )
    }

    /**
     * Evaluates a decoded output buffer in strict dequeue order.
     * - If [activeSessionId] != [sessionId]: returns [OutputAction.DISCARD_AND_DESTROY].
     * - If output is stalled/behind ([behindSchedule] or [renderLatencyNs] > [maxRenderLatencyNs]):
     *   returns [OutputAction.SKIP_RENDER] WITHOUT resetting the codec or breaking the GOP chain.
     * - Detects render-time / PTS regression and consecutive anomalies for `CARPLAY.video.health`.
     */
    fun evaluateOutput(
        activeSessionId: Long,
        presentationUs: Long,
        renderWallNs: Long,
        renderLatencyNs: Long,
        maxRenderLatencyNs: Long,
        behindSchedule: Boolean,
        hasReplacement: Boolean = true,
    ): OutputDecision {
        if (activeSessionId != sessionId) {
            staleSessionDrops++
            return OutputDecision(
                action = OutputAction.DISCARD_AND_DESTROY,
                healthEvent = formatHealth(
                    "stale_session",
                    "decoderSession=$sessionId activeSession=$activeSessionId",
                ),
            )
        }
        var anomaly = false
        var regressionDetail: String? = null
        if (presentationUs > 0L && lastPresentationUs != Long.MIN_VALUE && presentationUs < lastPresentationUs) {
            renderTimeRegressions++
            anomaly = true
            regressionDetail = "ptsUs=$presentationUs<prevPtsUs=$lastPresentationUs"
        }
        if (renderWallNs > 0L && lastRenderWallNs != Long.MIN_VALUE && renderWallNs < lastRenderWallNs) {
            renderTimeRegressions++
            anomaly = true
            regressionDetail = "renderNs=$renderWallNs<prevRenderNs=$lastRenderWallNs"
        }
        if (presentationUs > 0L) lastPresentationUs = presentationUs
        if (renderWallNs > 0L) lastRenderWallNs = renderWallNs

        val shouldSkipRender = hasReplacement &&
            (behindSchedule || (renderLatencyNs > maxRenderLatencyNs && maxRenderLatencyNs > 0L))
        if (shouldSkipRender) {
            renderSkippedFrames++
            anomaly = true
        }
        if (anomaly) {
            consecutiveAnomalies++
        } else {
            consecutiveAnomalies = 0
        }

        val event = when {
            regressionDetail != null -> formatHealth("render_time_regression", regressionDetail)
            consecutiveAnomalies == anomalyThreshold ->
                formatHealth("consecutive_anomalies", "streak=$consecutiveAnomalies")
            else -> null
        }

        return OutputDecision(
            action = if (shouldSkipRender) OutputAction.SKIP_RENDER else OutputAction.RENDER,
            healthEvent = event,
        )
    }

    /**
     * Checks whether the decoded crop/coded size or Surface size mismatches the configured codec
     * dimensions (allowing normal 16-px H.264 macroblock alignment when crop is not reported).
     * Returns a [ResetPlan] when a MediaCodec rebuild is required, or null if compatible.
     */
    fun checkSizeMismatch(
        actualWidth: Int,
        actualHeight: Int,
        source: String,
        allowMacroblockPadding: Boolean = false,
    ): ResetPlan? {
        if (configuredWidth <= 0 || configuredHeight <= 0 || actualWidth <= 0 || actualHeight <= 0) {
            return null
        }
        val matches = if (allowMacroblockPadding) {
            val alignedW = ((configuredWidth + 15) / 16) * 16
            val alignedH = ((configuredHeight + 15) / 16) * 16
            (actualWidth == configuredWidth || actualWidth == alignedW) &&
                (actualHeight == configuredHeight || actualHeight == alignedH)
        } else {
            actualWidth == configuredWidth && actualHeight == configuredHeight
        }
        if (matches) return null
        sizeMismatches++
        consecutiveAnomalies++
        return onReset(
            reason = "size_mismatch:$source:${actualWidth}x${actualHeight}!=${configuredWidth}x${configuredHeight}",
        )
    }

    fun evaluateStallWatchdog(
        consecutiveInputWithoutOutput: Int,
        minStallFrames: Int,
        awaitingFreshIdr: Boolean,
        nowNs: Long,
        surfaceAttachedAtNs: Long,
        surfaceWarmupNs: Long,
        decoderResetAtNs: Long,
        decoderResetWarmupNs: Long,
        lastStallCheckNs: Long,
        stallCheckIntervalNs: Long,
        lastQueuedNanos: Long,
        stillGapNs: Long,
        codecEmittedOutput: Boolean,
        lastOutputRenderedNs: Long,
        minOutputStallNs: Long,
    ): Boolean {
        if (consecutiveInputWithoutOutput < minStallFrames) return false
        if (awaitingFreshIdr) return false
        if (surfaceAttachedAtNs == 0L || nowNs - surfaceAttachedAtNs < surfaceWarmupNs) return false
        if (decoderResetAtNs != 0L && nowNs - decoderResetAtNs < decoderResetWarmupNs) return false
        if (lastStallCheckNs != 0L && nowNs - lastStallCheckNs < stallCheckIntervalNs) return false
        if (lastQueuedNanos != 0L && nowNs - lastQueuedNanos > stillGapNs) return false
        val sinceOutput = if (!codecEmittedOutput || lastOutputRenderedNs == 0L) {
            nowNs - decoderResetAtNs
        } else {
            nowNs - lastOutputRenderedNs
        }
        return sinceOutput >= minOutputStallNs
    }

    fun snapshot(): Snapshot = Snapshot(
        sessionId = sessionId,
        sizeMismatches = sizeMismatches,
        droppedEncodedFrames = droppedEncodedFrames,
        renderSkippedFrames = renderSkippedFrames,
        renderTimeRegressions = renderTimeRegressions,
        consecutiveAnomalies = consecutiveAnomalies,
        staleSessionDrops = staleSessionDrops,
        resets = resets,
        awaitingIdr = awaitingIdr,
        needsSpsPps = needsSpsPps,
    )

    fun formatHealth(event: String, detail: String = ""): String {
        val extra = if (detail.isNotEmpty()) " $detail" else ""
        return "CARPLAY.video.health event=$event session=$sessionId " +
            "sizeMismatch=$sizeMismatches droppedEncoded=$droppedEncodedFrames " +
            "renderSkipped=$renderSkippedFrames renderTimeRegression=$renderTimeRegressions " +
            "consecutiveAnomalies=$consecutiveAnomalies staleSessionDrops=$staleSessionDrops " +
            "resets=$resets$extra"
    }

    companion object {
        const val DEFAULT_ANOMALY_THRESHOLD = 5
    }
}
