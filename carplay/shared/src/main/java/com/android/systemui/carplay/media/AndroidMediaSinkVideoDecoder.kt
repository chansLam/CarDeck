package com.android.systemui.carplay.media

import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Process
import android.os.Build
import android.view.Surface
import com.android.systemui.carplay.airplay.VideoCodec
import com.android.systemui.carplay.airplay.VideoFrameBuffers
import com.android.systemui.carplay.compat.CarPlayHardwareProfile
import com.android.systemui.carplay.compat.clearBufferCacheCompat
import com.android.systemui.carplay.compat.inputBufferCompat
import com.android.systemui.carplay.compat.invalidateOutputBuffersCompat
import com.android.systemui.carplay.compat.realSdkInt
import java.io.Closeable
import java.nio.ByteBuffer
import com.android.systemui.carplay.util.AppLog

/** Serial MediaCodec video decoder: one worker owns configure and frame feeding. */
internal class VideoDecoder(
    streamType: Int,
    surface: Surface?,
    private val width: Int,
    private val height: Int,
    private val preferSoftwareHevcDecoder: Boolean,
    private val requestKeyFrame: () -> Unit,
    private val report: (String) -> Unit,
    statsLabel: String? = null,
    pacingDelayNanos: Long = 0L,
    /** Called on the worker as its last step, after it has released its codec. */
    private val onExit: (VideoDecoder) -> Unit = {},
    private val sessionId: Long = VideoSurfaceSessionRegistry.nextSessionId(),
    private val isCurrentSession: (Surface?) -> Boolean = { true },
    /** Called whenever a decoded frame is actually rendered to the screen surface. */
    private val onFrameRendered: () -> Unit = {},
) : Closeable {
    private val pacer = FramePacer()
    private val pacingDelay = if (pacingDelayNanos > 0) PacingDelay(pacingDelayNanos) else null
    // Per queued presentation time (decode thread only): when it was queued, and whether it is a paced
    // frame's local time rather than the queue time.
    private val queuedPresentationUs = LongArray(64)
    private val queuedAtNanos = LongArray(64)
    private val queuedPaced = BooleanArray(64)
    // Set on the paced frames queued just before a pause in the iPhone's frames: the decoder releases a
    // frame only once about two more are queued, so they waited for that pause, which no display delay
    // can hide.
    private val queuedBeforePause = BooleanArray(64)
    private val recentPacedSlots = IntArray(PAUSE_HELD_FRAMES) { -1 }
    private var queuedSlot = 0
    // The decoder releases a frame only once later input arrives, so a frame queued before a still-screen
    // gap waits for the next one; such waits are not decode time and are left out of the stats.
    private var lastQueuedNanos = 0L
    private var resumedAtNanos = 0L
    private var lastQueuedLocalNanos = 0L
        // KitKat / i.MX6 OMX.Freescale.std.video_decoder.avc.v3.hw-based:
        // The hardware VPU requires ~115-215ms to decode 1920x720 frames, so a 24-frame queue
        // builds multi-second lag and floods renderSkipped when a burst arrives. Use a tighter
        // queue depth (12 frames / 2 MB) on API <= 19 so bursts trim cleanly to the latest IDR
        // or trigger a clean IDR resync instead of piling up stale frames.
    private val queue = VideoDecodeQueue.forDevice()
    private val lifecycleLock = Any()
    @Volatile private var running = true
    @Volatile private var decoder: MediaCodec? = null
    @Volatile private var outputSurface: Surface? = surface
    private var parking: ParkingOutput? = null
    private var lastConfig: VideoJob.Config? = null
    private var renderedFrameLogged = false
    private var submittedFrameLogged = false
    private var duplicateConfigLogged = false
    private var failureReports = 0
    // Explicit IDR hold gate: after codec configure/rebuild, surface reattach, or frame drop,
    // block all live non-IDR frames before they can reach the VPU, and rebuild on timeout.
    @Volatile internal var awaitingFreshIdr = false
        private set
    private var idrHoldStartedNs = 0L
    internal var idrHoldTimeoutNs = IDR_HOLD_TIMEOUT_NS
    internal var keyFrameCooldownNs = KEYFRAME_COOLDOWN_NS
    // KitKat (API 19) i.MX6 decoders often ignore csd-0/csd-1; the first frame after configure or
    // resync must carry SPS/PPS in-band or it can fail/glitch. Keep cached copy for resyncs.
    private var cachedInBandSpsPps: ByteArray? = null
    private var inBandSpsPps: ByteArray? = null
    // Reused on the decoder thread. A fresh BufferInfo per drain is a Dalvik GC hitch at 30 fps.
    private val outputInfo = MediaCodec.BufferInfo()
    // Reused Annex-B conversion + optional in-band SPS/PPS prepend (decoder thread only).
    private var annexScratch = ByteArray(0)
    private var feedScratch = ByteArray(0)
    private val referenceChain = VideoReferenceChain()
    // KitKat / i.MX6 scanout & hold policy:
    // Re-enable burst collapsing on API <= 19 (55 Hz LCD panel, 18.18 ms scanout period).
    // Forcing collapseScanoutBursts=false bypassed ScanoutGate.allow(), allowing back-to-back
    // releaseOutputBuffer(index, true) calls inside a single 18.18 ms i.MX6 scanout window
    // (direct hardware overlay tearing / block corruption) while also losing burst collapsing.
    // On API <= 19, we still never hold two output buffers checked out across dequeueOutputBuffer
    // (avoiding VPU pool starvation); instead each dequeued buffer is immediately gated by
    // ScanoutGate (18.18 ms) and dropped via releaseOutputBuffer(index, false) if inside the
    // active scanout window, without sleeping while holding a checked-out buffer.
    private val collapseScanoutBursts = CarPlayHardwareProfile.isLegacyVideoHardware()
    private val scanout = ScanoutGate.forDevice()
    private var lastKeyFrameRequestNs = 0L
    // Self-heal cursor for sustained renderSkipped growth within a single session:
    // tracks continuous renderSkipped delta since the last clean recovery so persistent
    // macroblocking/tearing triggers codec flush + IDR request instead of staying corrupted.
    private var renderSkippedAtLastSelfHeal = 0
    private var lastRenderSkippedSelfHealNs = 0L
    /**
     * A new surface reconfigures the codec before the iPhone's opening IDR arrives.
     * Requesting a keyframe in that gap makes iOS reset the encoder; the IDR already on the
     * wire is the picture, and everything after it trickles in. Hold the request so a fresh
     * SETUP can play, and let a reused mid-GOP ask once this window passes.
     */
    @Volatile private var holdInitialKeyFrameUntilNs = 0L
    private var consecutiveInputWithoutOutput = 0
    private val stallRebuildTracker = DecoderStallRebuildTracker()
    private val health = VideoDecoderHealthStateMachine(sessionId = sessionId)
    private var lastSurfaceWidth = 0
    private var lastSurfaceHeight = 0
    private var lastOutputRenderedNs = 0L
    private var loggedNoSurfaceConfigure = false
    private var loggedNoSurfaceFrames = false
    private var surfaceAttachedAtNs = if (surface != null) System.nanoTime() else 0L
    // Timestamp of the last codec configure/flush/surface-change so stall detection allows VPU warmup.
    private var decoderResetAtNs = surfaceAttachedAtNs
    // True once the current MediaCodec instance has produced at least one output buffer.
    private var codecEmittedOutput = false
    // Track how many frames were submitted since the last stall escalation so a slow/idle stream
    // cannot re-trigger stall recovery without fresh input progress.
    private var lastStallCheckNs = 0L
    // Low-frequency (>=5s) health telemetry cursor.
    private var lastHealthSummaryNs = System.nanoTime()
    // A real detach means the next surface belongs to an established stream. Unlike initial SETUP,
    // there is no opening IDR still in flight, so its keyframe request must not wait out the grace.
    private var surfaceReattachNeedsKeyFrame = false
    /** Frames that arrived before the host had a surface. Worker thread only. */
    private val openingHold = OpeningPictureHold()
    /** Latest complete GOP retained for fast local paint after a host SurfaceView is recreated. */
    private val surfaceReplay = SurfacePictureReplay()
    private var replayingHold = false
    // The main screen keeps the historical log format; other screens are labelled.
    private val stats = VideoStats(statsLabel ?: if (streamType == MAIN_SCREEN_TYPE) "" else " stream=$streamType")
    private val thread = Thread(::run, "carplay-video").apply { isDaemon = true }

    fun start() { thread.start() }

    fun configure(codec: VideoCodec, codecData: ByteArray) {
        queue.offer(VideoJob.Config(codec, codecData))
    }

    fun submit(nalus: ByteArray, byteCount: Int = nalus.size, senderNanos: Long = 0L, arrivalNanos: Long = 0L) {
        val count = byteCount.coerceIn(0, nalus.size)
        synchronized(lifecycleLock) {
            if (!running) {
                VideoFrameBuffers.give(nalus)
                return
            }
            stats.onReceived(count)
            queue.offer(VideoJob.Frame.obtain(
                nalus,
                senderNanos = senderNanos,
                arrivalNanos = arrivalNanos,
                length = count,
            ))
        }
    }

    fun setSurface(surface: Surface?, surfaceWidth: Int = 0, surfaceHeight: Int = 0) {
        // Replacing a surface that is already showing: arm the grace before the worker runs,
        // so a keyframe ask queued in the same turn cannot reset an opening IDR. The first
        // surface is different — the picture may already have been missed — and the worker
        // decides after it looks at what was held.
        if (surface != null && outputSurface != null) {
            holdInitialKeyFrameUntilNs = System.nanoTime() + INITIAL_PICTURE_GRACE_NS
        }
        queue.offer(VideoJob.SurfaceChanged(surface, surfaceWidth, surfaceHeight))
    }

    /** Asks the worker to stop rendering to [surface], parking the codec when [park]. */
    fun requestDetach(surface: Surface, park: Boolean): SurfaceDetachRequest {
        check(Thread.currentThread() !== thread) { "detach from the decoder worker" }
        return SurfaceDetachRequest(surface, park).also { queue.offer(VideoJob.DetachSurface(it)) }
    }

    /** True once [request] is confirmed or the worker has exited; false when [deadlineNanos] passed first. */
    fun awaitDetach(request: SurfaceDetachRequest, deadlineNanos: Long): Boolean =
        request.await(deadlineNanos - System.nanoTime(), workerAlive = thread::isAlive)

    /** True once the worker has exited, so its codec is released. */
    val exited: Boolean get() = !thread.isAlive

    /**
     * After [close], waits until [deadlineNanos] for the worker to release its codec and exit. An
     * interrupt does not end the wait early; it is restored before returning.
     */
    fun awaitExitUntil(deadlineNanos: Long): Boolean {
        var interrupted = false
        try {
            while (thread.isAlive) {
                val leftMillis = (deadlineNanos - System.nanoTime()) / 1_000_000L
                if (leftMillis <= 0) break
                try { thread.join(leftMillis) } catch (_: InterruptedException) { interrupted = true }
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
        return !thread.isAlive
    }

    fun refreshPicture(force: Boolean = false) {
        queue.offer(if (force) VideoJob.RefreshPictureImmediate else VideoJob.RefreshPicture)
    }

    fun onFrameDropped() {
        queue.offer(VideoJob.FrameDropped)
    }

    override fun close() {
        synchronized(lifecycleLock) { running = false }
        thread.interrupt()
    }

    private fun run() {
        // Elevate decoder worker to real-time audio/video priority (-16, falling back to
        // THREAD_PRIORITY_URGENT_DISPLAY = -8) so i.MX6 Dalvik GC / launcher work never starves it.
        runCatching { Process.setThreadPriority(-16) }
            .onFailure { runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY) } }
        try {
            while (running) {
                val job = queue.poll(5)
                try {
                    when (job) {
                        is VideoJob.Config -> configureDecoder(job)
                        is VideoJob.Frame -> {
                            try {
                                if (outputSurface == null) {
                                    // Wireless SETUP delivers the opening IDR before the host
                                    // surface exists. Dropping it leaves a still screen black.
                                    holdWithoutSurface(job)
                                } else {
                                    rememberSurfaceReplay(job)
                                    val now = System.nanoTime()
                                    val rendering = lastOutputRenderedNs != 0L &&
                                        now - lastOutputRenderedNs < MIN_OUTPUT_STALL_NS
                                    if (discardUnrenderedBacklog(
                                            renderedOnce = lastOutputRenderedNs != 0L,
                                            renderingNow = rendering,
                                            ageNs = now - job.receivedNs,
                                            maxAgeNs = MAX_FRAME_AGE_NS,
                                        )
                                    ) {
                                        // Never silently drop encoded P-frames: discard only with
                                        // immediate IDR hold + sync-frame request + health record.
                                        queue.discardFrames()
                                        emitHealth(health.onEncodedFrameDropped("backlog_800ms").healthEvent)
                                        recover("video backlog exceeded 800 ms")
                                    } else {
                                        // A late frame is still fed. Skipping it breaks every following
                                        // predicted frame and the picture freezes until the next keyframe.
                                        feed(job.nalus, job.length, localTimeOf(job))
                                    }
                                }
                            } finally {
                                VideoFrameBuffers.give(job.nalus)
                                job.recycle()
                            }
                        }
                        is VideoJob.SurfaceChanged -> changeSurface(job.surface, job.width, job.height)
                        is VideoJob.DetachSurface -> detach(job.request)
                        // Honor the 1s cooldown so back-to-back surfaceCreated / onResume /
                        // onWindowFocusChanged calls do not bombard iOS with duplicate forceKeyFrame
                        // commands (which resets the encoder and causes brief flash/corrupt frames).
                        is VideoJob.RefreshPicture -> requestKeyFrameIfDue()
                        // Foreground resume / forced refresh: bypass cooldown, request IDR, and
                        // rebuild if decoder is missing or in anomaly state so stale frames clear.
                        is VideoJob.RefreshPictureImmediate -> {
                            holdInitialKeyFrameUntilNs = 0L
                            lastKeyFrameRequestNs = 0L
                            if (decoder != null && outputSurface != null &&
                                (consecutiveInputWithoutOutput >= MIN_STALL_FRAMES || health.consecutiveAnomalies >= VideoDecoderHealthStateMachine.DEFAULT_ANOMALY_THRESHOLD)
                            ) {
                                recover("forced picture refresh on stalled decoder")
                            } else {
                                inBandSpsPps = cachedInBandSpsPps
                                requestKeyFrameIfDue()
                            }
                        }
                        is VideoJob.FrameDropped -> {
                            queue.discardFrames()
                            emitHealth(health.onEncodedFrameDropped("decrypt_auth").healthEvent)
                            recoverBacklog("video frame auth/decrypt failure", flushCodec = true)
                        }
                        is VideoJob.Resync -> {
                            emitHealth(health.onEncodedFrameDropped("queue_overflow").healthEvent)
                            recoverBacklog("video queue overflow", flushCodec = true)
                        }
                        null -> Unit
                    }
                    decoder?.let(::drainOutput)
                    maybeSelfHealRenderSkipped()
                    maybeRebuildAfterIdrHoldTimeout()
                    maybeRebuildAfterOutputStall()
                    stats.logIfDue()?.let(report)
                    maybeEmitHealthSummary()
                    if ((awaitingFreshIdr || referenceChain.needsKeyFrame) && lastConfig != null && outputSurface != null) {
                        requestKeyFrameIfDue()
                    }
                } catch (error: Exception) {
                    if (running) AppLog.e(TAG, "video decoder job failed: ${job?.javaClass?.simpleName}", error)
                    if (running) reportFailure("stage=${job?.javaClass?.simpleName ?: "drain"}", error)
                    releaseDecoder()
                    referenceChain.reset()
                    requestKeyFrameIfDue()
                } catch (error: LinkageError) {
                    if (running) reportFailure("stage=${job?.javaClass?.simpleName ?: "drain"}", error)
                    throw error
                }
            }
        } catch (t: InterruptedException) {
            // Worker shut down.
            AppLog.w(TAG, "video decoder worker interrupted", t)
        } finally {
            releaseDecoder()
            surfaceReplay.clear()
            // A silent worker exit leaves the host cover up with no further stats; say it once.
            if (running) report("decoder worker exited unexpectedly")
            else report("decoder worker exited")
            // The codec is gone, so nothing renders to any surface or to the parking consumer any more.
            parking?.close()
            parking = null
            queue.drain().forEach { job ->
                when (job) {
                    is VideoJob.DetachSurface -> job.request.complete(DetachOutcome.RELEASED)
                    is VideoJob.Frame -> {
                        VideoFrameBuffers.give(job.nalus)
                        job.recycle()
                    }
                    else -> Unit
                }
            }
            runCatching { onExit(this) }
        }
    }

    private fun configureDecoder(config: VideoJob.Config) {
        val previous = lastConfig
        if (
            decoder != null &&
            previous?.codec == config.codec &&
            previous.codecData.contentEquals(config.codecData)
        ) {
            if (!duplicateConfigLogged) {
                duplicateConfigLogged = true
                AppLog.i(TAG, "video decoder config unchanged; keeping existing decoder")
            }
            return
        }
        lastConfig = config
        duplicateConfigLogged = false
        val previousCodec = decoder
        releaseDecoder()
        enterIdrHoldGate(askNow = false)
        // Reset health state cleanly on fresh codec creation.
        if (previousCodec != null) emitHealth(health.onReset("reconfigure").healthEvent)
        val surface = outputSurface
        if (surface == null) {
            if (!loggedNoSurfaceConfigure) {
                loggedNoSurfaceConfigure = true
                report("configure deferred: no surface")
            }
            return
        }
        if (!surface.isValid) {
            report("configure deferred: surface invalid")
            outputSurface = null
            return
        }
        loggedNoSurfaceConfigure = false
        val codec = config.codec
        val codecData = config.codecData
        val mime = if (codec == VideoCodec.H265) VIDEO_HEVC_MIME else VIDEO_AVC_MIME
        val csd = if (codec == VideoCodec.H265) {
            MediaCodecSupport.hevcCodecSpecificData(codecData).takeIf { it.isNotEmpty() }
                ?.let { listOf(it) } ?: emptyList()
        } else {
            val (sps, pps) = MediaCodecSupport.avcParameterSets(codecData)
            listOfNotNull(
                sps.takeIf { it.isNotEmpty() }?.let { START_CODE + it },
                pps.takeIf { it.isNotEmpty() }?.let { START_CODE + it },
            )
        }
        // Old KitKat (API 19) decoders often ignore csd-0/csd-1; prepend SPS/PPS
        // in-band to the first frame (and again after resync/flush) so it decodes cleanly.
        cachedInBandSpsPps = if (codec != VideoCodec.H265 && realSdkInt() <= Build.VERSION_CODES.KITKAT) {
            val (sps, pps) = MediaCodecSupport.avcParameterSets(codecData)
            if (sps.isNotEmpty() && pps.isNotEmpty()) {
                START_CODE + sps + START_CODE + pps
            } else null
        } else null
        inBandSpsPps = cachedInBandSpsPps
        // Some vendor decoders (e.g. MediaTek c2.mtk.avc.decoder) reject the tuned
        // parameters with BAD_VALUE. Fall back to a minimal format, then to software.
        val attempts = listOf(
            DecoderAttempt(codecName = null, tuned = true),
            DecoderAttempt(codecName = null, tuned = false),
        ) + softwareDecoderName(mime)?.let { listOf(DecoderAttempt(it, tuned = false)) }.orEmpty()
        var next: MediaCodec? = null
        for (attempt in attempts) {
            next = tryConfigure(mime, csd, surface, attempt)
            if (next != null) break
        }
        if (next == null) {
            report("decoder configuration failed mime=$mime size=${width}x$height")
        }
        decoder = next
        renderedFrameLogged = false
        submittedFrameLogged = false
        if (next != null) {
            decoderResetAtNs = System.nanoTime()
            codecEmittedOutput = false
            lastStallCheckNs = 0L
            consecutiveInputWithoutOutput = 0
            health.onConfigured(width, height)
            val decoderName = safeDecoderName(next)
            val hwDecoder = !decoderName.startsWith("OMX.google.")
            report("decoder=$decoderName mime=$mime size=${width}x$height directSurface=true hwDecoder=$hwDecoder session=$sessionId")
            AppLog.i(
                TAG,
                "video decoder configured name=$decoderName mime=$mime size=${width}x$height " +
                    "directSurface=true hwDecoder=$hwDecoder scanoutGapNs=${scanout.minGapNs()} session=$sessionId",
            )
            replayOpeningHold()
        }
    }

    /** MediaCodec.getName() is optional and reached through an API-19-safe reflection helper. */
    private fun safeDecoderName(codec: MediaCodec): String =
        runCatching {
            platformMediaCodec("decoderName", arrayOf(MediaCodec::class.java), codec) as String
        }.getOrDefault("unknown")

    private data class DecoderAttempt(val codecName: String?, val tuned: Boolean)

    private fun buildFormat(mime: String, csd: List<ByteArray>, tuned: Boolean): MediaFormat =
        MediaFormat.createVideoFormat(mime, width, height).apply {
            if (tuned) {
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, MAX_INPUT_SIZE)
                runCatching {
                    platformMediaCodec("setRealtimePriority", arrayOf(MediaFormat::class.java), this)
                }
            }
            csd.forEachIndexed { index, bytes -> setByteBuffer("csd-$index", ByteBuffer.wrap(bytes)) }
        }

    private fun tryConfigure(
        mime: String,
        csd: List<ByteArray>,
        surface: Surface,
        attempt: DecoderAttempt,
    ): MediaCodec? {
        var candidate: MediaCodec? = null
        return try {
            val format = buildFormat(mime, csd, attempt.tuned)
            val codec = attempt.codecName?.let { MediaCodec.createByCodecName(it) } ?: createDecoder(mime)
            candidate = codec
            if (attempt.tuned) {
                runCatching {
                    platformMediaCodec(
                        "enableLowLatency",
                        arrayOf(MediaCodec::class.java, MediaFormat::class.java, String::class.java),
                        codec,
                        format,
                        mime,
                    )
                }
            }
            codec.configure(format, surface, null, 0)
            codec.start()
            codec
        } catch (error: Exception) {
            runCatching { candidate?.release() }
            reportFailure("stage=configure tuned=${attempt.tuned} mime=$mime", error)
            AppLog.w(
                TAG,
                "video decoder configure failed name=${attempt.codecName ?: "default"} " +
                    "tuned=${attempt.tuned} mime=$mime size=${width}x$height",
                error,
            )
            null
        }
    }

    /**
     * Software fallback uses the API 16 codec list and the standard `OMX.google.` prefix.
     */
    private fun softwareDecoderName(mime: String): String? = runCatching {
        platformMediaCodec("softwareDecoderName", arrayOf(String::class.java), mime) as String?
    }.getOrNull()

    private fun createDecoder(mime: String): MediaCodec {
        if (mime == VIDEO_HEVC_MIME && preferSoftwareHevcDecoder) {
            val software = runCatching {
                platformMediaCodec("softwareDecoderName", arrayOf(String::class.java), mime) as String?
            }.getOrNull()
            if (software != null) {
                try {
                    return MediaCodec.createByCodecName(software)
                } catch (error: Exception) {
                    AppLog.w(TAG, "software HEVC decoder unavailable name=$software", error)
                }
            }
        }
        return MediaCodec.createDecoderByType(mime)
    }

    private fun localTimeOf(frame: VideoJob.Frame): Long =
        if (pacingDelay != null && frame.senderNanos > 0 && frame.arrivalNanos > 0) {
            pacer.localTime(frame.senderNanos, frame.arrivalNanos)
        } else 0L

    /** Completes [request] once the codec no longer renders to its surface, whatever happens here. */
    private fun detach(request: SurfaceDetachRequest) {
        var outcome = DetachOutcome.RELEASED
        try {
            outcome = detachAction(outputSurface, request.surface, request.park, decoder != null)
            when (outcome) {
                DetachOutcome.NOT_RENDERING -> Unit
                DetachOutcome.PARKED -> {
                    // KitKat ImageReader rejects the codec color format (getNumPlanesFromFormat).
                    // Building a parking surface there throws and leaves the picture black on return.
                    // Release the decoder; the rebuilt SurfaceView asks for a keyframe.
                    val codec = checkNotNull(decoder)
                    val canMoveSurface = runCatching {
                        platformMediaCodec(
                            "supportsOutputSurface",
                            arrayOf(MediaCodec::class.java),
                            codec,
                        ) as Boolean
                    }.getOrDefault(false)
                    if (!canMoveSurface) {
                        outcome = DetachOutcome.RELEASED
                        outputSurface = null
                        releaseDecoder()
                        AppLog.i(TAG, "video decoder released on surface detach")
                    } else {
                        val consumer = parking ?: ParkingOutput(width, height).also { parking = it }
                        try {
                            platformMediaCodec(
                                "setOutputSurface",
                                arrayOf(MediaCodec::class.java, Surface::class.java),
                                codec,
                                consumer.surface,
                            )
                            outputSurface = consumer.surface
                            AppLog.i(TAG, "video decoder parked off screen")
                        } catch (error: Exception) {
                            AppLog.w(TAG, "video decoder could not park; releasing it", error)
                            outcome = DetachOutcome.RELEASED
                            outputSurface = null
                            releaseDecoder()
                        }
                    }
                }
                DetachOutcome.RELEASED -> {
                    outputSurface = null
                    releaseDecoder()
                    AppLog.i(TAG, "video decoder detached from surface")
                }
            }
        } catch (error: Exception) {
            outcome = DetachOutcome.RELEASED
            outputSurface = null
            releaseDecoder()
            throw error
        } finally {
            if (outcome == DetachOutcome.PARKED || outcome == DetachOutcome.RELEASED) {
                surfaceReattachNeedsKeyFrame = true
            }
            request.complete(outcome)
        }
    }

    private fun changeSurface(surface: Surface?, surfaceWidth: Int = 0, surfaceHeight: Int = 0) {
        val surfaceSizeChanged = surface != null && surfaceWidth > 0 && surfaceHeight > 0 &&
            lastSurfaceWidth > 0 && lastSurfaceHeight > 0 &&
            (surfaceWidth != lastSurfaceWidth || surfaceHeight != lastSurfaceHeight)
        if (surface != null && surfaceWidth > 0 && surfaceHeight > 0) {
            lastSurfaceWidth = surfaceWidth
            lastSurfaceHeight = surfaceHeight
        } else if (surface == null) {
            lastSurfaceWidth = 0
            lastSurfaceHeight = 0
        }
        if (outputSurface === surface) {
            // Only rebuild on actual geometry changes when enabled and not a transient layout
            // mismatch; KitKat i.MX6 SurfaceView scales the hardware overlay without VPU rebuild.
            if (REBUILD_ON_SURFACE_SIZE_CHANGE && surfaceSizeChanged && decoder != null && lastConfig != null) {
                emitHealth(
                    health.onReset(
                        "surface_size_changed:${surfaceWidth}x${surfaceHeight}",
                    ).healthEvent,
                )
                recover("output surface size changed to ${surfaceWidth}x${surfaceHeight}")
            }
            return
        }
        val returningAfterDetach = surface != null && surfaceReattachNeedsKeyFrame
        if (surface != null) surfaceReattachNeedsKeyFrame = false
        // Session-log the handoff itself: a recreated SurfaceView whose attach never reaches the
        // worker shows up as a black screen with no decoder lines at all.
        report(if (surface == null) "output surface detached" else "output surface attached valid=${surface.isValid}")
        outputSurface = surface
        surfaceAttachedAtNs = if (surface != null) System.nanoTime() else 0L
        decoderResetAtNs = surfaceAttachedAtNs
        if (surface != null) {
            loggedNoSurfaceConfigure = false
            loggedNoSurfaceFrames = false
        }
        stallRebuildTracker.reset()
        consecutiveInputWithoutOutput = 0
        // A picture that was already missed must ask now. Waiting out the grace assumes the
        // opening IDR is still on the wire; after it was held or lost, that wait is a black screen.
        val askNow = surface != null && needsImmediateKeyFrameOnAttach(
            returningAfterDetach = returningAfterDetach,
            openingPictureMissed = openingHold.needsKeyframeNow(),
        )
        if (returningAfterDetach) report("returning surface needs an immediate keyframe")
        if (surface != null && !askNow) {
            holdInitialKeyFrameUntilNs = System.nanoTime() + INITIAL_PICTURE_GRACE_NS
        } else if (askNow) {
            holdInitialKeyFrameUntilNs = 0L
        }
        if (surface == null) {
            releaseDecoder()
            AppLog.i(TAG, "video decoder detached from surface")
            return
        }
        // configureDecoder replays the opening hold internally. Prefer frames that arrived while
        // no surface existed; otherwise paint the persistent pre-detach GOP.
        val openingChainPending = openingHold.hasCompleteChain()
        val codec = decoder
        if (codec != null) {
            try {
                platformMediaCodec(
                    "setOutputSurface",
                    arrayOf(MediaCodec::class.java, Surface::class.java),
                    codec,
                    surface,
                )
                // A new surface is a new picture. Report the next shown frame again so the host
                // can uncover; setOutputSurface itself does not reset the codec.
                renderedFrameLogged = false
                AppLog.i(TAG, "video decoder output surface updated")
                replayOpeningHold()
                if (!openingChainPending) replaySurfacePicture()
                if (askNow) requestKeyFrameIfDue()
                return
            } catch (error: Exception) {
                AppLog.w(TAG, "video decoder output surface update failed; reconfiguring", error)
            }
        }
        releaseDecoder()
        // When rebuilding a fresh decoder on a returning surface (e.g. KitKat after surfaceDestroyed),
        // never feed stale pre-detach frames into the brand-new VPU: clear surfaceReplay, hold all
        // live non-IDR frames behind the IDR gate, and request a fresh keyframe immediately.
        if (returningAfterDetach) {
            surfaceReplay.clear()
        }
        val pending = lastConfig
        if (pending != null) {
            configureDecoder(pending)
            // A freshly configured codec has no reference frames. A reused stream is mid-GOP and
            // needs a keyframe, but a stream that just started is already sending one. Asking in
            // this gap resets the iPhone encoder and the picture sticks on that first frame.
            // A chain that was already missed asks inside replayOpeningHold instead.
            if (decoder != null && !askNow) {
                holdInitialKeyFrameUntilNs = System.nanoTime() + INITIAL_PICTURE_GRACE_NS
            }
        }
        if (returningAfterDetach) {
            // Only replay frames that arrived AFTER detach with a complete IDR chain; otherwise
            // stay strictly in the IDR hold gate until iOS delivers a fresh IDR.
            if (openingChainPending) {
                replayOpeningHold()
            } else {
                openingHold.snapshot() // discard incomplete pre-surface P-frames
                enterIdrHoldGate(askNow = true)
            }
        } else {
            replayOpeningHold()
            if (!openingChainPending) replaySurfacePicture()
            if (askNow) requestKeyFrameIfDue()
        }
    }

    private fun isRandomAccess(job: VideoJob.Frame): Boolean {
        val count = job.length.coerceIn(0, job.nalus.size)
        return MediaCodecSupport.isRandomAccessForStream(job.nalus, lastConfig?.codec, count)
    }

    private fun rememberSurfaceReplay(job: VideoJob.Frame) {
        surfaceReplay.accept(isRandomAccess(job), job.nalus, job.length)
    }

    private fun holdWithoutSurface(job: VideoJob.Frame) {
        val count = job.length.coerceIn(0, job.nalus.size)
        openingHold.accept(isRandomAccess(job), job.nalus.copyOf(count), localTimeOf(job))
        if (!loggedNoSurfaceFrames) {
            loggedNoSurfaceFrames = true
            report("frames held: waiting for the video surface")
        }
    }

    /** Feed what arrived before the surface, then ask only when that chain cannot be shown. */
    private fun replayOpeningHold() {
        if (replayingHold || outputSurface == null || lastConfig == null || !openingHold.hasPending()) return
        val replay = openingHold.snapshot()
        if (replay.frames.isNotEmpty()) {
            report("replaying ${replay.frames.size} frames held before the video surface")
        }
        replayingHold = true
        try {
            for (frame in replay.frames) {
                feed(frame.bytes, frame.bytes.size, frame.presentNs)
                // Also retain the opening chain for a second quick leave/re-enter before the
                // iPhone sends another live frame.
                lastConfig?.let { config ->
                    surfaceReplay.accept(
                        MediaCodecSupport.isRandomAccess(frame.bytes, config.codec),
                        frame.bytes,
                        frame.bytes.size,
                    )
                }
            }
            if (replay.askKeyframe) {
                // The held keyframe can paint the screen, but the frames after it were not a
                // contiguous chain. Reject live predicted frames until the new IDR arrives.
                enterIdrHoldGate(askNow = false)
                holdInitialKeyFrameUntilNs = 0L
                requestKeyFrameIfDue()
                // One request is enough. A second one in this turn (the surface refresh) resets
                // the encoder and the new IDR never becomes the picture.
                holdInitialKeyFrameUntilNs = System.nanoTime() + INITIAL_PICTURE_GRACE_NS
                report("opening picture missed; requested a keyframe")
            } else if (replay.frames.isNotEmpty() && !referenceChain.needsKeyFrame) {
                // A complete opening chain starting with a real IDR was just fed into the freshly
                // configured decoder: release the IDR hold gate so following live P-frames continue
                // seamlessly instead of being dropped behind awaitingFreshIdr=true.
                awaitingFreshIdr = false
                idrHoldStartedNs = 0L
            }
        } finally {
            replayingHold = false
        }
    }

    /** Paint the cached IDR immediately, then reset the reference chain so live P-frames wait for a fresh IDR. */
    private fun replaySurfacePicture() {
        if (replayingHold || outputSurface == null || lastConfig == null) return
        val replay = surfaceReplay.snapshot()
        if (replay.isEmpty()) return
        report("replaying ${replay.size} cached frames on the returning surface")
        replayingHold = true
        // If the returning surface is recreated on KitKat (no setOutputSurface), never feed
        // stale pre-detach frames into a fresh VPU; only allow replay when setOutputSurface kept
        // the existing codec alive.
        try {
            // Cached sender timestamps belong to the old surface. Present now instead of treating
            // them as late on a paced SurfaceView.
            for (frame in replay) feed(frame.bytes, frame.length, presentNs = 0L)
        } finally {
            replayingHold = false
            // Crucial: feeding the cached pre-detach IDR cleared referenceChain.needsKeyFrame.
            // Re-arm the IDR hold gate immediately so live predicted frames arriving before iOS's
            // fresh IDR are rejected instead of decoding against a stale reference frame.
            enterIdrHoldGate(askNow = false)
        }
    }

    /**
     * Keep decoding while the host view does not exist only when the runtime exposes the optional
     * surface-switch method. KitKat returns false and waits for the view's own surface.
     */
    private fun ensureParkingSurface(): Boolean {
        val codec = decoder ?: return false
        val canMoveSurface = runCatching {
            platformMediaCodec(
                "supportsOutputSurface",
                arrayOf(MediaCodec::class.java),
                codec,
            ) as Boolean
        }.getOrDefault(false)
        if (!canMoveSurface) return false
        return try {
            val consumer = parking ?: ParkingOutput(width, height).also { parking = it }
            outputSurface = consumer.surface
            true
        } catch (error: Exception) {
            AppLog.w(TAG, "video decoder could not start on a parking surface", error)
            false
        }
    }

    private fun feed(nalus: ByteArray, length: Int, presentNs: Long = 0L) {
        val count = length.coerceIn(0, nalus.size)
        val annex = MediaCodecSupport.toAnnexBFrame(nalus, count, annexScratch)
        if (annex.bytes !== nalus && annex.bytes !== annexScratch && annex.length > 0) {
            annexScratch = annex.bytes
        }
        val annexB = annex.bytes
        val annexLength = annex.length
        val config = lastConfig ?: return
        if (outputSurface == null) {
            if (!loggedNoSurfaceFrames) {
                loggedNoSurfaceFrames = true
                report("frames dropped: no surface")
            }
            return
        }
        if (annex.isEmpty()) { recover("invalid video access unit"); return }
        if (awaitingFreshIdr && !replayingHold) {
            if (!MediaCodecSupport.isRandomAccess(annexB, config.codec, annexLength)) {
                requestKeyFrameIfDue()
                maybeRebuildAfterIdrHoldTimeout()
                return
            }
            awaitingFreshIdr = false
            idrHoldStartedNs = 0L
            // Guarantee in-band SPS/PPS precedes every post-reset IDR on KitKat i.MX6 VPU.
            if (inBandSpsPps == null) inBandSpsPps = cachedInBandSpsPps
        }
        if (!referenceChain.accepts(annexB, config.codec, annexLength)) {
            requestKeyFrameIfDue()
            return
        }
        if (outputSurface?.isValid == false) {
            outputSurface = null
            releaseDecoder()
            return
        }
        val wasAwaitingIdr = !replayingHold && (referenceChain.needsKeyFrame || health.awaitingIdr)
        if (decoder == null) {
            // Reconfiguring a freshly released codec enters awaitingFreshIdr=true. When we are
            // already feeding the verified IDR that opened the gate, clear the gate again so this
            // IDR and its following P-frames are accepted cleanly.
            val isIdr = MediaCodecSupport.isRandomAccess(annexB, config.codec, annexLength)
            configureDecoder(config)
            if (isIdr && !replayingHold) {
                awaitingFreshIdr = false
                idrHoldStartedNs = 0L
                if (inBandSpsPps == null) inBandSpsPps = cachedInBandSpsPps
            }
        }
        // Keep the health state machine in sync with the accepted frame.
        if (wasAwaitingIdr || health.awaitingIdr) {
            health.acceptsEncodedFrame(annexB, config.codec, annexLength)
        }
        if (outputSurface != null && !isCurrentSession(outputSurface)) {
            val staleEvent = health.evaluateOutput(
                activeSessionId = sessionId + 1L,
                presentationUs = 0L,
                renderWallNs = System.nanoTime(),
                renderLatencyNs = 0L,
                maxRenderLatencyNs = MAX_RENDER_LATENCY_NS,
                behindSchedule = false,
            ).healthEvent
            emitHealth(staleEvent)
            running = false
            releaseDecoder()
            return
        }
        val codec = decoder ?: return
        if (!submittedFrameLogged) {
            submittedFrameLogged = true
            AppLog.i(
                TAG,
                "video decoder first input avcc=$count annexB=$annexLength",
            )
        }
        val index = VideoInputPump.acquire(
            running = { running }, drain = { drainOutput(codec) },
            dequeue = { codec.dequeueInputBuffer(INPUT_TIMEOUT_US) },
        )
        if (index < 0) {
            // "No input buffer for a whole acquire window" is normal on this VPU when decode runs at
            // p50 107-291 ms / p90 217-577 ms: all output buffers are legitimately checked out.
            // Escalating straight to recover() released the codec, which costs another 0.4-1.1 s of
            // corrupted picture (field log 20:30:39.633 and 20:31:47.949 both did exactly this).
            // Clear the backlog and ask for one IDR while keeping the VPU alive instead.
            recoverBacklog("video decoder input stalled", flushCodec = false)
            return
        }
        val input = codec.inputBufferCompat(index)
        checkNotNull(input) { "Decoder input buffer unavailable" }
        input.clear()
        val spsPps = inBandSpsPps
        val frameData: ByteArray
        val frameLength: Int
        if (spsPps != null) {
            inBandSpsPps = null
            AppLog.i(TAG, "video decoder prepending SPS/PPS in-band to first frame (${spsPps.size} bytes)")
            frameLength = spsPps.size + annexLength
            if (feedScratch.size < frameLength) feedScratch = ByteArray(frameLength)
            frameData = feedScratch
            spsPps.copyInto(frameData)
            annexB.copyInto(frameData, spsPps.size, 0, annexLength)
        } else {
            frameData = annexB
            frameLength = annexLength
        }
        if (frameLength <= input.remaining()) {
            input.put(frameData, 0, frameLength)
            // A paced frame carries its local time; MediaCodec returns it with the decoded output.
            val presentationUs = if (presentNs > 0) presentNs / 1000 else System.nanoTime() / 1000
            codec.queueInputBuffer(index, 0, frameLength, presentationUs, 0)
            val queuedNow = System.nanoTime()
            if (lastQueuedNanos != 0L && queuedNow - lastQueuedNanos > STILL_GAP_NS) resumedAtNanos = queuedNow
            lastQueuedNanos = queuedNow
            queuedPresentationUs[queuedSlot] = presentationUs
            queuedAtNanos[queuedSlot] = queuedNow
            queuedPaced[queuedSlot] = presentNs > 0
            queuedBeforePause[queuedSlot] = false
            if (presentNs > 0) {
                // A gap between consecutive iPhone frame times, not a decoder backlog, marks a pause.
                if (lastQueuedLocalNanos != 0L && presentNs - lastQueuedLocalNanos > SENDER_PAUSE_NS) {
                    recentPacedSlots.forEach { if (it >= 0) queuedBeforePause[it] = true }
                }
                lastQueuedLocalNanos = presentNs
                recentPacedSlots.copyInto(recentPacedSlots, 1, 0, PAUSE_HELD_FRAMES - 1)
                recentPacedSlots[0] = queuedSlot
            }
            queuedSlot = (queuedSlot + 1) % queuedPresentationUs.size
            referenceChain.onQueued()
            consecutiveInputWithoutOutput++
        } else {
            codec.queueInputBuffer(index, 0, 0, 0, 0)
            recover("video frame exceeded codec input capacity")
            return
        }
        drainOutput(codec)
    }

    private fun maybeSelfHealRenderSkipped() {
        if (outputSurface == null || lastConfig == null || decoder == null || awaitingFreshIdr) return
        val skippedDelta = health.renderSkippedFrames - renderSkippedAtLastSelfHeal
        if (skippedDelta <= RENDER_SKIPPED_SELF_HEAL_THRESHOLD) return
        val now = System.nanoTime()
        if (lastRenderSkippedSelfHealNs != 0L && now - lastRenderSkippedSelfHealNs < RENDER_SKIPPED_SELF_HEAL_COOLDOWN_NS) {
            return
        }
        renderSkippedAtLastSelfHeal = health.renderSkippedFrames
        lastRenderSkippedSelfHealNs = now
        val detail = "renderSkippedDelta=$skippedDelta totalRenderSkipped=${health.renderSkippedFrames} " +
            "pending=${queue.pendingFrameCount()}"
        emitHealth(health.onReset("render_skipped_self_heal:$detail").healthEvent)
        // Ask iOS for one IDR and NOTHING else.
        //
        // A skipped render only means the frame was too old to scan out; the frame was still fed to
        // the VPU, so the reference chain stays intact (see VideoDecoderHealthStateMachine, where
        // SKIP_RENDER explicitly does not invalidate the chain). There is no decoder state to cure.
        //
        // Rebuilding the codec here - which is what this used to do on API <= 19 - is itself the
        // biggest visible defect on the i.MX6: stop()+release()+configure() leaves a 0.5-1.1 s
        // window in which the old gralloc buffers are still scanned out while the fresh VPU starts
        // filling from the DPB origin, i.e. exactly the torn/half-old picture users call 花屏.
        // Field log: five rebuilds in 40 s on session=3 (20:30:16.875 / 25.008 / 34.082 / 39.842 /
        // 55.598), each reset->first-frame gap 470/1053/404/939 ms, and the worst session ended at
        // renderSkipped=2757 resets=206. The self-heal was the source of the corruption, not a cure.
        requestKeyFrameIfDue()
    }

    private fun maybeRebuildAfterOutputStall() {
        // i.MX6 hardware VPU normally buffers 2-4 frames in flight before emitting output.
        // Require at least MIN_STALL_FRAMES queued AND a post-reset warmup window AND a minimum
        // cooldown between stall escalations so freshly configured, flushed, or low-fps static
        // streams are never caught in a 3-second rebuild loop.
        if (outputSurface == null || lastConfig == null) return
        val now = System.nanoTime()
        if (!health.evaluateStallWatchdog(
                consecutiveInputWithoutOutput = consecutiveInputWithoutOutput,
                minStallFrames = MIN_STALL_FRAMES,
                awaitingFreshIdr = awaitingFreshIdr,
                nowNs = now,
                surfaceAttachedAtNs = surfaceAttachedAtNs,
                surfaceWarmupNs = SURFACE_WARMUP_NS,
                decoderResetAtNs = decoderResetAtNs,
                decoderResetWarmupNs = DECODER_RESET_WARMUP_NS,
                lastStallCheckNs = lastStallCheckNs,
                stallCheckIntervalNs = STALL_CHECK_INTERVAL_NS,
                lastQueuedNanos = lastQueuedNanos,
                stillGapNs = STILL_GAP_NS,
                codecEmittedOutput = codecEmittedOutput,
                lastOutputRenderedNs = lastOutputRenderedNs,
                minOutputStallNs = MIN_OUTPUT_STALL_NS,
            )
        ) return
        lastStallCheckNs = now
        val forceRebuild = stallRebuildTracker.onStall()
        val reason = "video decoder output stalled: $consecutiveInputWithoutOutput frames queued without output" +
            if (forceRebuild) " (repeated stalls; forcing decoder rebuild)" else ""
        consecutiveInputWithoutOutput = 0
        if (forceRebuild) {
            emitHealth(health.onReset("output_stall_rebuild").healthEvent)
            recover(reason)
        } else {
            // On KitKat i.MX6 VPU, flush() can discard internal CSD state; keep codec alive and
            // request an IDR first, flushing only when enabled.
            recoverBacklog(reason, flushCodec = FLUSH_ON_SOFT_STALL)
        }
    }

    private fun enterIdrHoldGate(askNow: Boolean) {
        referenceChain.reset()
        inBandSpsPps = cachedInBandSpsPps
        awaitingFreshIdr = true
        idrHoldStartedNs = System.nanoTime()
        if (askNow) {
            holdInitialKeyFrameUntilNs = 0L
            requestKeyFrameIfDue()
        }
    }

    private fun emitHealth(event: String?) {
        if (event == null) return
        AppLog.w(TAG, event)
        runCatching { report(event) }
    }

    private fun maybeEmitHealthSummary() {
        val now = System.nanoTime()
        if (now - lastHealthSummaryNs < HEALTH_SUMMARY_INTERVAL_NS) return
        lastHealthSummaryNs = now
        val peak = queue.consumePeakFrameCount()
        if (outputSurface == null && decoder == null) return
        val line = health.formatHealth(
            event = "summary",
            detail = "queuePeak=$peak pending=${queue.pendingFrameCount()} " +
                "inFlightNoOut=$consecutiveInputWithoutOutput awaitingIdr=$awaitingFreshIdr",
        )
        AppLog.i(TAG, line)
        runCatching { report(line) }
    }

    private fun maybeRebuildAfterIdrHoldTimeout() {
        if (!awaitingFreshIdr || outputSurface == null || lastConfig == null) return
        val started = idrHoldStartedNs
        if (started == 0L) {
            idrHoldStartedNs = System.nanoTime()
            return
        }
        val now = System.nanoTime()
        if (now - started < idrHoldTimeoutNs) return
        AppLog.w(TAG, "IDR hold timed out after ${(now - started) / 1_000_000L} ms; rebuilding decoder")
        report("recovery: IDR hold timed out; rebuilding decoder and requesting keyframe")
        stats.onRecovery()
        val pending = lastConfig
        releaseDecoder()
        if (pending != null) {
            configureDecoder(pending)
        }
        enterIdrHoldGate(askNow = true)
    }

    private fun recover(reason: String) {
        AppLog.w(TAG, "Video recovery: $reason; waiting for keyframe")
        holdInitialKeyFrameUntilNs = 0L
        stats.onRecovery()
        report("recovery: $reason; waiting for keyframe")
        // Recreate with codec-specific data: flush can discard CSD before the first output.
        releaseDecoder()
        enterIdrHoldGate(askNow = true)
    }

    /** Clear backlog and request an I-frame without destroying MediaCodec (avoids black-screen loops). */
    private fun recoverBacklog(reason: String, flushCodec: Boolean = false) {
        AppLog.w(TAG, "Video backlog recovery: $reason; requesting keyframe")
        holdInitialKeyFrameUntilNs = 0L
        stats.onRecovery()
        report("backlog: $reason; requesting keyframe")
        // Discard any queued trailing P-frames so they cannot leak into the codec or inflate
        // queue depth before the fresh IDR arrives.
        queue.discardFrames()
        if (flushCodec) {
            // KitKat i.MX6 OMX.Freescale.std.video_decoder.avc.v3.hw-based leaves stale DPB /
            // crop/stride state across MediaCodec.flush() and renders corrupted macroblocks until
            // recreated. Rebuild the codec cleanly on API <= 19; newer platforms can flush in place.
            if (realSdkInt() <= Build.VERSION_CODES.KITKAT) {
                releaseDecoder()
            } else {
                val codec = decoder
                if (codec != null) {
                    try {
                        codec.flush()
                        scanout.reset()
                        decoderResetAtNs = System.nanoTime()
                        consecutiveInputWithoutOutput = 0
                    } catch (error: Exception) {
                        AppLog.w(TAG, "video codec flush failed during backlog recovery; rebuilding", error)
                        releaseDecoder()
                    }
                }
            }
        }
        enterIdrHoldGate(askNow = true)
    }

    private fun requestKeyFrameIfDue() {
        val now = System.nanoTime()
        if (holdInitialKeyFrameUntilNs != 0L) {
            if (now < holdInitialKeyFrameUntilNs) return
            holdInitialKeyFrameUntilNs = 0L
        }
        if (lastKeyFrameRequestNs != 0L && now - lastKeyFrameRequestNs < keyFrameCooldownNs) return
        lastKeyFrameRequestNs = now
        requestKeyFrame()
    }

    private fun queuedSlotOf(presentationUs: Long): Int =
        queuedPresentationUs.indices.firstOrNull { queuedPresentationUs[it] == presentationUs } ?: -1

    private fun drainOutput(codec: MediaCodec) {
        val info = outputInfo
        // Never hold an older decoded output buffer across a second dequeueOutputBuffer() call on
        // API <= 19 (i.MX6 VPU has a tight output buffer pool): release every dequeued buffer
        // immediately, and rely on ScanoutGate (55 Hz / 18.18 ms) inside releaseOutput() to
        // ensure at most one releaseOutputBuffer(index, true) happens per display scanout cycle.
        // Holding an older buffer across dequeue is only skipped here; ScanoutGate still drops
        // any second output arriving within 18.18 ms via releaseOutputBuffer(index, false) before
        // it can overwrite the actively scanning overlay buffer.
        val holdAcrossDequeue = false
        var heldIndex = -1
        var heldPresentationUs = 0L
        var heldFlags = 0
        var heldSize = 0
        var heldDequeuedNs = 0L
        fun releaseHeld(newerReady: Boolean): Boolean {
            if (heldIndex < 0) return false
            val index = heldIndex
            val presentationUs = heldPresentationUs
            val flags = heldFlags
            val size = heldSize
            val dequeuedNs = heldDequeuedNs
            heldIndex = -1
            return releaseOutput(codec, index, presentationUs, flags, size, dequeuedNs, newerReady)
        }
        var transientDrainErrors = 0
        while (running) {
            val index = try {
                codec.dequeueOutputBuffer(info, 0)
            } catch (error: IllegalStateException) {
                // Transient KitKat OMX state hiccup (e.g. concurrent surface detach or native -2):
                // retry briefly instead of throwing out and killing the AirPlay session.
                transientDrainErrors++
                if (!running || outputSurface == null || transientDrainErrors > 3) {
                    AppLog.w(TAG, "video dequeueOutputBuffer transient IllegalStateException; pausing drain", error)
                    releaseHeld(false)
                    return
                }
                try {
                    Thread.sleep(2L)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    releaseHeld(false)
                    return
                }
                continue
            }
            when {
                index == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    releaseHeld(false)
                    return
                }
                index == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED -> {
                    // API 19 signals output buffer array rotation; refresh output buffer cache only
                    // without dropping the input buffer cache, then continue draining in strict order.
                    codec.invalidateOutputBuffersCompat()
                }
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> logOutputFormat(codec.outputFormat)
                index >= 0 -> {
                    if (holdAcrossDequeue) {
                        if (heldIndex >= 0 && releaseHeld(true)) {
                            codec.releaseOutputBuffer(index, false)
                            return
                        }
                        heldIndex = index
                        heldPresentationUs = info.presentationTimeUs
                        heldFlags = info.flags
                        heldSize = info.size
                        heldDequeuedNs = System.nanoTime()
                    } else if (releaseOutput(
                            codec,
                            index,
                            info.presentationTimeUs,
                            info.flags,
                            info.size,
                            System.nanoTime(),
                            newerReady = false,
                        )) {
                        return
                    }
                }
                else -> {
                    releaseHeld(false)
                    return
                }
            }
        }
        releaseHeld(false)
    }

    /** @return true when the drain loop must stop (end of stream, or the worker was interrupted). */
    private fun releaseOutput(
        codec: MediaCodec,
        index: Int,
        presentationUs: Long,
        flags: Int,
        size: Int,
        dequeuedNs: Long,
        newerReady: Boolean,
    ): Boolean {
        val render = outputSurface != null
        // Parked output goes to the offscreen consumer: it keeps the codec's state, but it is
        // not shown, so it is neither paced nor counted.
        val shown = render && outputSurface !== parking?.surface
        val now = dequeuedNs
        val slot = queuedSlotOf(presentationUs)
        val queued = if (slot >= 0) queuedAtNanos[slot] else 0L
        val heldOverGap = queued in 1 until resumedAtNanos
        if (queued > 0 && !heldOverGap) stats.onDecodeLatency(now - queued)
        val delay = pacingDelay
        val paced = shown && delay != null && slot >= 0 && queuedPaced[slot]
        val localNs = presentationUs * 1000
        val pauseHeld = paced && queuedBeforePause[slot]
        val targetNs = if (paced) {
            if (!heldOverGap && !pauseHeld) delay.onFrame(now - localNs)
            stats.onPacingDelay(delay.nanos)
            localNs + delay.nanos
        } else 0L
        // API 19 has no timed releaseOutputBuffer. Newer devices wait here. On KitKat we never
        // sleep while holding a checked-out VPU output buffer (otherwise the i.MX6 VPU can
        // overwrite the buffer on screen or stall decode), so release immediately.
        val isKitKatOrOlder = realSdkInt() <= Build.VERSION_CODES.KITKAT
        if (!isKitKatOrOlder && !collapseScanoutBursts && paced && targetNs > 0L) {
            while (running) {
                val ahead = targetNs - System.nanoTime()
                if (ahead <= 1_000_000L || ahead > MAX_PACING_AHEAD_NS) break
                try {
                    Thread.sleep((ahead / 1_000_000L).coerceAtMost(20L))
                } catch (_: InterruptedException) {
                    running = false
                    codec.releaseOutputBuffer(index, false)
                    return true
                }
            }
        }
        if (paced && !heldOverGap && !pauseHeld && System.nanoTime() > targetNs + 5_000_000L) {
            stats.onLate()
        }
        // Timestamp-based frame drop: decode every frame to preserve reference chains, and only
        // skip displaying a frame when its decode-to-render age exceeds MAX_RENDER_LATENCY_NS
        // (250 ms, above i.MX6 p90 decode time of ~171 ms) AND a newer frame is waiting.
        val frameAgeNs = if (queued > 0 && !heldOverGap) now - queued else 0L
        val staleDrop = (collapseScanoutBursts || isKitKatOrOlder) && shown &&
            frameAgeNs > MAX_RENDER_LATENCY_NS && queue.pendingFrameCount() > 0
        val catchUp = staleDrop || (paced && targetNs > 0L &&
            System.nanoTime() > targetNs + CATCH_UP_LATENESS_NS &&
            queue.pendingFrameCount() > 0)
        // On KitKat i.MX6, NEVER sleep while holding a checked-out VPU output buffer (even a
        // 6 ms sliver wait holds the buffer from the VPU pool and stalls subsequent decodes).
        // Evaluate session ownership & health latency FIRST, then apply ScanoutGate ONLY for
        // frames that will actually be rendered (so a SKIP_RENDER frame never consumes the
        // 18.18 ms scanout slot and starves the very next frame).
        val activeSessionId = if (outputSurface == null || isCurrentSession(outputSurface)) {
            sessionId
        } else {
            sessionId + 1L
        }
        val latencyExceeded = shown && frameAgeNs > MAX_RENDER_LATENCY_NS
        val show = showOnScanout(
            scanout,
            System.nanoTime(),
            toScreen = shown && activeSessionId == sessionId && !latencyExceeded,
            catchUp = catchUp,
            newerReady = newerReady,
            collapseBursts = collapseScanoutBursts,
        )
        // Only count actual render latency drops (not benign 55 Hz ScanoutGate burst-gating)
        // toward renderSkipped so continuous scanout pacing does not trigger false codec flushes.
        val skippedByLatency = shown && (catchUp || latencyExceeded)
        val decision = health.evaluateOutput(
            activeSessionId = activeSessionId,
            presentationUs = presentationUs,
            renderWallNs = now,
            renderLatencyNs = frameAgeNs,
            maxRenderLatencyNs = MAX_RENDER_LATENCY_NS,
            behindSchedule = skippedByLatency,
        )
        emitHealth(decision.healthEvent)
        if (decision.action == VideoDecoderHealthStateMachine.OutputAction.DISCARD_AND_DESTROY) {
            codec.releaseOutputBuffer(index, false)
            running = false
            releaseDecoder()
            return true
        }
        val shouldRender = when {
            !shown -> render
            decision.action == VideoDecoderHealthStateMachine.OutputAction.SKIP_RENDER -> false
            else -> show
        }
        // When sustained consecutive anomalies accumulate (e.g. prolonged render skipping under
        // VPU load), proactively ask iOS for a keyframe (rate-limited by keyFrameCooldownNs) so
        // the next GOP boundary arrives promptly without forcing a black-screen teardown.
        if (shown && decision.action == VideoDecoderHealthStateMachine.OutputAction.SKIP_RENDER &&
            health.consecutiveAnomalies >= VideoDecoderHealthStateMachine.DEFAULT_ANOMALY_THRESHOLD
        ) {
            requestKeyFrameIfDue()
        }
        codec.releaseOutputBuffer(index, shouldRender)
        codecEmittedOutput = true
        consecutiveInputWithoutOutput = 0
        stallRebuildTracker.onOutput()
        // Update output timestamp whenever the decoder emits a buffer (even if scanout/catchUp
        // skipped rendering it); otherwise skipped renders look like a VPU stall to the watchdog.
        if (shown) lastOutputRenderedNs = now
        if (shouldRender && shown) {
            stats.onRendered()
            onFrameRendered()
        } else if (shown) {
            stats.onDropped()
        }
        if (shouldRender && shown && !renderedFrameLogged) {
            renderedFrameLogged = true
            report("first frame rendered")
            AppLog.i(TAG, "video decoder rendered first frame bytes=$size")
        }
        return flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
    }

    private fun logOutputFormat(format: MediaFormat) {
        val codedW = format.intOrNull("width")
        val codedH = format.intOrNull("height")
        val cropLeft = format.intOrNull("crop-left")
        val cropTop = format.intOrNull("crop-top")
        val cropRight = format.intOrNull("crop-right")
        val cropBottom = format.intOrNull("crop-bottom")
        report("output format requested=${width}x${height} " +
            "coded=${codedW}x${codedH} " +
            "crop=$cropLeft,$cropTop,$cropRight,$cropBottom " +
            "stride=${format.intOrNull("stride")} slice=${format.intOrNull("slice-height")} " +
            "color=${format.intOrNull("color-standard")}/${format.intOrNull("color-range")}/${format.intOrNull("color-transfer")}")
        AppLog.i(
            TAG,
            "video decoder output format " +
                "size=${codedW}x${codedH} " +
                "stride=${format.intOrNull("stride")} " +
                "slice=${format.intOrNull("slice-height")} " +
                "standard=${format.intOrNull("color-standard")} " +
                "range=${format.intOrNull("color-range")} " +
                "transfer=${format.intOrNull("color-transfer")}",
        )
        val hasCrop = cropLeft != null && cropTop != null && cropRight != null && cropBottom != null &&
            cropRight >= cropLeft && cropBottom >= cropTop
        // KitKat / i.MX6 VPU can report crop=0,0,1919,719 with coded=1920x736 and stride=1920
        // (16-pixel macroblock height padding). Validate visible dimensions and record any
        // stride/crop alignment anomalies cleanly.
        val visibleW = if (hasCrop) cropRight!! - cropLeft!! + 1 else (codedW ?: 0)
        val visibleH = if (hasCrop) cropBottom!! - cropTop!! + 1 else (codedH ?: 0)
        val stride = format.intOrNull("stride") ?: 0
        val sliceH = format.intOrNull("slice-height") ?: 0
        if (stride > 0 && visibleW > 0 && stride < visibleW) {
            report("output format warning: stride=$stride < visibleW=$visibleW (coded=${codedW}x${codedH} slice=$sliceH)")
        }
        val mismatchPlan = health.checkSizeMismatch(
            actualWidth = visibleW,
            actualHeight = visibleH,
            source = "output_format",
            allowMacroblockPadding = !hasCrop,
        )
        if (mismatchPlan != null) {
            emitHealth(mismatchPlan.healthEvent)
            if (visibleW > 0 && visibleH > 0 && lastConfig != null && outputSurface != null) {
                recover("output format size mismatch ${visibleW}x${visibleH} != ${width}x${height}")
            }
        }
    }

    private fun reportFailure(context: String, error: Throwable) {
        // A bad decoder can fail again on every frame; exported detail stays bounded per worker.
        if (failureReports >= 8) return
        failureReports++
        runCatching { report("decoder failed api=${Build.VERSION.SDK_INT} $context " +
            MediaFailureSummary.describe(error)) }
    }

    @Synchronized
    private fun releaseDecoder() {
        val codec = decoder
        decoder = null
        scanout.reset()
        if (codec != null) {
            codec.clearBufferCacheCompat()
            try {
                codec.stop()
            } catch (t: Exception) {
                // Best effort.
                AppLog.w(TAG, "video codec stop failed", t)
            }
            try {
                codec.release()
            } catch (t: Exception) {
                // Best effort.
                AppLog.w(TAG, "video codec release failed", t)
            }
        }
        codecEmittedOutput = false
        consecutiveInputWithoutOutput = 0
        lastStallCheckNs = 0L
        renderSkippedAtLastSelfHeal = health.renderSkippedFrames
    }

    private companion object {
        const val TAG = "xcertplay"
        const val VIDEO_AVC_MIME = "video/avc"
        const val VIDEO_HEVC_MIME = "video/hevc"
        // KitKat / i.MX6: 8 MB KEY_MAX_INPUT_SIZE reservations stress 2 GB Dalvik heaps.
        const val MAX_INPUT_SIZE = 3 * 1024 * 1024
        const val INPUT_TIMEOUT_US = 10_000L
        // A paced frame more than this ahead is treated as a bad mapping and shown at once.
        const val MAX_PACING_AHEAD_NS = 1_000_000_000L
        // Longer input gaps are a still screen, not decoding work.
        const val STILL_GAP_NS = 500_000_000L
        // Consecutive frames this far apart in iPhone time are a pause in its frames: about four frame
        // intervals at 30 fps.
        const val SENDER_PAUSE_NS = 120_000_000L
        // Frames before a pause that wait for it: the decoder holds about two, sometimes three.
        const val PAUSE_HELD_FRAMES = 3
        const val MIN_OUTPUT_STALL_NS = 2_500_000_000L
        const val MIN_STALL_FRAMES = 6
        const val DECODER_RESET_WARMUP_NS = 2_500_000_000L
        const val STALL_CHECK_INTERVAL_NS = 1_500_000_000L
        const val HEALTH_SUMMARY_INTERVAL_NS = 5_000_000_000L
        // Self-heal threshold when renderSkipped grows continuously within one session.
        //
        // Field history: the value was 30, then tightened to 12 on the belief that skipped renders
        // were leaving stale macroblocks. They are not - a skipped render still fed the VPU, so the
        // reference chain is intact - and 12 turned a benign pacing counter into a codec-rebuild
        // storm: session=3 rebuilt five times in 40 s, and the worst session reached
        // renderSkipped=2757 resets=206. Each rebuild costs a 0.5-1.1 s corrupted window.
        // Raise it well above the ~3.4 skips/s seen on this head unit so self-heal is a genuine
        // last resort, keep the long cooldown, and only ask for an IDR (never rebuild).
        const val RENDER_SKIPPED_SELF_HEAL_THRESHOLD = 90
        const val RENDER_SKIPPED_SELF_HEAL_COOLDOWN_NS = 15_000_000_000L
        // Feature flags for high-risk KitKat VPU policy tuning (easy rollback without API changes).
        const val FLUSH_ON_SOFT_STALL = false
        const val REBUILD_ON_SURFACE_SIZE_CHANGE = false
        const val IDR_HOLD_TIMEOUT_NS = 2_500_000_000L
        const val KEYFRAME_COOLDOWN_NS = 1_000_000_000L
        const val SURFACE_WARMUP_NS = 3_500_000_000L
        // Long enough for the opening IDR of a fresh SETUP to be queued (this car delivered it
        // about 300 ms after the decoder came up) and short enough that a reused GOP still asks.
        const val INITIAL_PICTURE_GRACE_NS = 1_000_000_000L
        const val MAX_FRAME_AGE_NS = 800_000_000L
        const val CATCH_UP_LATENESS_NS = 80_000_000L
        // How old a decoded frame may be before it is dropped instead of scanned out.
        //
        // This only decides "show or skip" - it can never corrupt a frame. Raise it above the real
        // measured distribution: field sessions report decode p50=107-291 ms, p90=217-577 ms and
        // spikes at 771 ms. The previous 320 ms sat right on p90, so roughly one in five perfectly
        // good frames was treated as stale, which is what inflated renderSkipped and (via the old
        // rebuild-on-skip self-heal) produced the visible tearing. At 550 ms only genuinely
        // unusable backlog is dropped; the perceived latency difference is far below the ~0.75 s
        // queue backlog this head unit already carries.
        const val MAX_RENDER_LATENCY_NS = 550_000_000L
        val START_CODE = byteArrayOf(0x00, 0x00, 0x00, 0x01)
    }
}

internal fun MediaFormat.intOrNull(key: String): Int? =
    if (!containsKey(key)) {
        null
    } else {
        try {
            getInteger(key)
        } catch (_: Exception) {
            null
        }
    }

