package com.android.systemui.carplay.media

import android.content.Context
import android.media.AudioManager
import android.provider.Settings
import android.view.Surface
import com.android.systemui.carplay.airplay.AudioFormat
import com.android.systemui.carplay.airplay.AudioPacketBuffers
import com.android.systemui.carplay.airplay.AudioStreamId
import com.android.systemui.carplay.airplay.BufferedAudioStream
import com.android.systemui.carplay.airplay.MediaSink
import com.android.systemui.carplay.airplay.MicrophoneConfig
import com.android.systemui.carplay.airplay.VideoCodec
import com.android.systemui.carplay.airplay.VideoFrameBuffers
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import com.android.systemui.carplay.util.AppLog


/**
 * Android rendering backend for the CarPlay media engine. Video frames are
 * decoded with MediaCodec onto a Surface; audio streams are decoded to PCM and
 * played through AudioTrack. Each audio stream keeps its own track and usage so
 * media and navigation guidance stay independently routable. Call [close]
 * when the session tears down.
 */
class AndroidMediaSink(
    surface: Surface? = null,
    private val videoWidth: Int = 1280,
    private val videoHeight: Int = 720,
    private val preferSoftwareHevcDecoder: Boolean = false,
    private val advancedAudioChannelMapping: Boolean = false,
    private val audioFocusEnabled: Boolean = false,
    private val audioFocusAutoYield: Boolean = true,
    private val mediaChannel: Int = 0,
    private val navigationChannel: Int = 0,
    private val callChannel: Int = 0,
    context: Context? = null,
    private val navigationStreamType: Int = AudioChannelMapper.DEFAULT_NAVIGATION_STREAM_TYPE,
    onScreenStreamActiveChanged: ((Int, Boolean) -> Unit)? = null,
    private val mediaBufferMillis: Int = MediaAudioBuffer.DEFAULT_MILLIS,
    private val onAudioDiagnostic: (String) -> Unit = {},
    /** True while any music ("media") audio stream is running; called from media threads. */
    private val onMediaAudioChanged: (Boolean) -> Unit = {},
    /** Opt-in call echo cancellation, replacing a controllable platform canceller while available. */
    private val callEchoCancellation: Boolean = false,
    /** Cut the bass that head units add when they play a call as music. */
    private val callVoiceFilter: Boolean = false,
    /** Opt-in "Calls on the loudspeaker": put communication calls on the built-in speaker. */
    private val callSpeakerphone: () -> Boolean = { false },
    /**
     * Smooth video: show main-screen frames at the iPhone's frame time plus a delay that starts here and
     * then follows how late the decoder releases frames ([PacingDelay]); 0 shows each as soon as it is
     * decoded. Only a SurfaceView honours the timestamps, so the host sets it with one.
     */
    private val videoPacingDelayMillis: Int = 0,
    /** Navigation prompt started (legacy stream) or ended (null). Called from media threads. */
    private val onNavigationAudible: (Int?) -> Unit = {},
) : MediaSink {
    // Each downlink publishes its own reference; a mic must match that stream and sample rate.
    private val callEchoReferences = ConcurrentHashMap<AudioStreamId, EchoReference>()
    private val navigationAudioIds = mutableSetOf<AudioStreamId>()
    private val callAudioIds = mutableSetOf<AudioStreamId>()
    private val appContext = context?.applicationContext
    @Suppress("DEPRECATION")
    private val audioManager = appContext?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val audioFocusCoordinator = MediaFocusManager(
        appContext,
        audioFocusEnabled,
        audioFocusAutoYield,
        onAudioDiagnostic,
    )

    /** The media-key session may own Android's current focus request for this same sink. */
    fun onMediaAudioFocusChanged(change: Int) {
        audioFocusCoordinator.onExternalFocusChange(change)
    }

    private val sessionId: Long = VideoSurfaceSessionRegistry.nextSessionId()
    /** Uptime millis of the most recent decoded main-screen frame actually rendered on screen. */
    @Volatile var lastMainFrameRenderedAtUptimeMs: Long = 0L
        private set
    private val screenStateLock = Any()
    private val activeScreenTypes = mutableSetOf<Int>()
    private var defaultSurface = surface
    @Volatile private var screenStreamActiveChanged = onScreenStreamActiveChanged
    private val surfaces = ConcurrentHashMap<Int, Surface>()
    private val surfaceSizes = ConcurrentHashMap<Int, Pair<Int, Int>>()
    private val videoDecoders = ConcurrentHashMap<Int, VideoDecoder>()
    // Surface capture, worker publication, retirement and detach snapshots share one ownership boundary.
    // Native codec work and waits never run under this lock.
    private val videoOwnershipLock = Any()
    private var videoClosed = false
    private val videoReleasedListeners = ArrayList<() -> Unit>()
    // Closed decoders whose workers may still hold a codec on a surface until they exit; a surface
    // detach also waits for them.
    private val closingVideoDecoders = java.util.Collections.newSetFromMap(ConcurrentHashMap<VideoDecoder, Boolean>())
    // How long a surface detach waits for decoders to confirm, and then for an unconfirmed one to exit
    // after it is closed. Variables so tests can shorten them.
    internal var detachTimeoutNanos = 2_000_000_000L
    internal var detachGraceNanos = 500_000_000L
    private val mediaAudioTypes = mutableSetOf<AudioStreamId>()
    @Volatile private var audioClosed = false
    private val audioRenderers = ConcurrentHashMap<AudioStreamId, AudioRenderer>()
    private val microphoneUplinks = ConcurrentHashMap<AudioStreamId, MicrophoneUplink>()
    private val audioModeLock = Any()
    // CS75 head unit rule: NEVER switch AudioManager to MODE_IN_COMMUNICATION globally or on
    // downlink, because doing so mutes STREAM_MUSIC / breaks the head-unit audio routing. Call
    // audibility is guarded instead by AudioRenderer's STREAM_VOICE_CALL -> STREAM_MUSIC fallback
    // when STREAM_VOICE_CALL has volume==0 or a stalled playbackHeadPosition for >= 3s.
    private val telephonyDownlinkCommMode = false
    // Ref-counted telephony route tokens (e.g. "downlink:<id>" and "uplink:<id>"): while non-empty,
    // AudioManager stays in MODE_IN_COMMUNICATION + speakerphoneOn=true; restored on last release or close().
    private val telephonyRouteRefs = mutableSetOf<String>()
    private var telephonyRouteActive = false
    private var savedAudioMode = AudioManager.MODE_NORMAL
    private var savedSpeakerphoneOn = false
    private var callSpeaker: CallSpeaker? = null // guarded by audioModeLock
    private var earpieceFallbackTried = false // guarded by audioModeLock
    // Dedicated off-main-thread serial executor for AudioManager mode/speakerphone switches so
    // audio/rendering threads and the UI thread never block on Binder IPC.
    private val audioRouteExecutor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "carplay-audio-route").apply { isDaemon = true }
    }
    private val pendingVideoCodec = ConcurrentHashMap<Int, VideoCodec>()
    private val videoRecoveryHandlers = ConcurrentHashMap<Int, () -> Unit>()
    private val videoDiagnosticHandlers = ConcurrentHashMap<Int, (String) -> Unit>()
    private val recoveryPending = AtomicBoolean(false)
    // Extra decoders draw the same stream on other surfaces, such as the centre card.
    private val mirrorLock = Any()
    private val mirrorSurfaces = HashMap<Pair<Int, String>, Surface>()
    private val mirrorDecoders = HashMap<Pair<Int, String>, VideoDecoder>()
    private val lastVideoConfig = ConcurrentHashMap<Int, Pair<VideoCodec, ByteArray>>()
    private val recoveryExecutor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "carplay-video-recovery").apply { isDaemon = true }
    }

    override fun setVideoRecoveryHandler(type: Int, handler: () -> Unit) {
        videoRecoveryHandlers[type] = handler
    }

    override fun setVideoDiagnosticHandler(type: Int, handler: (String) -> Unit) {
        videoDiagnosticHandlers[type] = handler
    }

    private fun requestVideoRecovery(type: Int) {
        if (!recoveryPending.compareAndSet(false, true)) return
        try {
            recoveryExecutor.execute {
                try { videoRecoveryHandlers[type]?.invoke() }
                catch (error: Exception) { AppLog.w("xcertplay", "Video keyframe request failed", error) }
                finally { recoveryPending.set(false) }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) { recoveryPending.set(false) }
    }

    fun setSurface(type: Int, surface: Surface, width: Int = 0, height: Int = 0) {
        synchronized(videoOwnershipLock) {
            if (type != MAIN_SCREEN_TYPE) {
                val note = if (videoClosed) {
                    "surface ignored: sink closed valid=${surface.isValid}"
                } else {
                    "surface accepted valid=${surface.isValid} decoder=${videoDecoders[type] != null}"
                }
                videoDiagnosticHandlers[type]?.invoke(note)
            }
            if (videoClosed) return
            VideoSurfaceSessionRegistry.claim(System.identityHashCode(surface), sessionId)
            surfaces[type] = surface
            if (width > 0 && height > 0) {
                surfaceSizes[type] = width to height
            }
            videoDecoders[type]?.setSurface(surface, width, height)
        }
    }

    fun clearSurface(type: Int, surface: Surface) {
        synchronized(videoOwnershipLock) {
            VideoSurfaceSessionRegistry.release(System.identityHashCode(surface), sessionId)
            if (surfaces.remove(type, surface)) {
                surfaceSizes.remove(type)
                videoDecoders[type]?.setSurface(null)
            }
        }
    }

    /**
     * Starts moving every decoder of this sink off [surface]. Removes [surface] from ownership
     * immediately so new workers cannot target it; Host destroy callbacks should call this on the UI
     * thread then await [SurfaceDetach] off-thread (KitKat ANR risk if awaited on the main thread).
     * Each worker decides from the surface its codec actually renders to, after any surface change
     * queued before this: one already elsewhere has nothing to do. With [parkMain] the main-screen
     * decoder moves to an offscreen consumer it owns and keeps its state (smooth video, so the picture
     * can return at once); other decoders are released. Decoders closed earlier whose workers have
     * not exited yet are waited for too. [SurfaceDetach.await] returns the result.
     */
    fun beginSurfaceDetach(surface: Surface, parkMain: Boolean): SurfaceDetach {
        val deadline = System.nanoTime() + detachTimeoutNanos
        val requests = ArrayList<SurfaceDetachRequest>()
        val steps = ArrayList<() -> Boolean>()
        synchronized(videoOwnershipLock) {
            VideoSurfaceSessionRegistry.release(System.identityHashCode(surface), sessionId)
            val surfaceEntries = surfaces.entries.iterator()
            while (surfaceEntries.hasNext()) {
                if (surfaceEntries.next().value === surface) {
                    surfaceEntries.remove()
                }
            }
            if (defaultSurface === surface) defaultSurface = null
            for ((type, decoder) in videoDecoders.entries.toList()) {
                val request = decoder.requestDetach(surface, park = parkMain && type == MAIN_SCREEN_TYPE)
                requests += request
                steps += { settleDetach(type, decoder, request, deadline) }
            }
            closingVideoDecoders.toList().forEach { decoder ->
                if (decoder.exited) closingVideoDecoders.remove(decoder)
            }
            closingVideoDecoders.toList().forEach { closing -> steps += { closing.awaitExitUntil(deadline + detachGraceNanos) } }
        }
        return SurfaceDetach(requests, steps)
    }

    /** A surface detach in flight across one sink's decoders; see [beginSurfaceDetach]. */
    class SurfaceDetach internal constructor(
        internal val requests: List<SurfaceDetachRequest>,
        private val steps: List<() -> Boolean>,
    ) {
        /**
         * Waits until every decoder has let go of the surface (moved, parked, released, or its worker
         * exited). False when one did not confirm in time and its worker, closed then, did not exit within
         * the grace period either; nothing more can be done from here, as with any native call that hangs.
         */
        fun await(): Boolean = steps.map { it() }.all { it }
    }

    private fun settleDetach(type: Int, decoder: VideoDecoder, request: SurfaceDetachRequest, deadline: Long): Boolean {
        if (decoder.awaitDetach(request, deadline)) return true
        AppLog.w("xcertplay", "Video detach not confirmed in time type=$type; closing that decoder")
        videoDiagnosticHandlers[type]?.invoke("surface detach not confirmed; decoder closed")
        // The stream's next frame starts a fresh decoder on no surface, so it cannot compete for this one.
        retire(type, decoder)
        return decoder.awaitExitUntil(deadline + detachGraceNanos)
    }

    /** Closes a stream's decoder and keeps it visible to surface detaches until its worker exits. */
    private fun retire(type: Int, decoder: VideoDecoder) {
        synchronized(videoOwnershipLock) {
            // A timed-out detach can reach here after the worker has already completed cleanup. Its
            // onExit removed both registrations; do not republish it after its sole release notification.
            if (videoDecoders[type] !== decoder && decoder !in closingVideoDecoders) return
            closingVideoDecoders += decoder
            videoDecoders.remove(type, decoder)
            decoder.close()
        }
    }

    /** After [close], waits up to [timeoutMillis] for this sink's decoders to release their codecs. */
    fun awaitVideoReleased(timeoutMillis: Long): Boolean {
        val deadline = System.nanoTime() + timeoutMillis * 1_000_000L
        val closing = synchronized(videoOwnershipLock) { closingVideoDecoders.toList() }
        return closing.map { it.awaitExitUntil(deadline) }.all { it }
    }

    /** After [close], observes actual release of the tracked stream codecs, outside ownership locks. */
    fun whenVideoReleased(onReleased: () -> Unit) {
        val alreadyReleased = synchronized(videoOwnershipLock) {
            check(videoClosed) { "close before observing video release" }
            if (videoDecoders.isEmpty() && closingVideoDecoders.size == 0) true
            else {
                videoReleasedListeners += onReleased
                false
            }
        }
        if (alreadyReleased) runCatching(onReleased)
    }

    private fun onVideoDecoderExit(decoder: VideoDecoder) {
        val listeners = synchronized(videoOwnershipLock) {
            closingVideoDecoders -= decoder
            val decoderEntries = videoDecoders.entries.iterator()
            while (decoderEntries.hasNext()) {
                if (decoderEntries.next().value === decoder) {
                    decoderEntries.remove()
                }
            }
            if (videoClosed && videoDecoders.isEmpty() && closingVideoDecoders.size == 0) {
                videoReleasedListeners.toList().also { videoReleasedListeners.clear() }
            } else emptyList()
        }
        listeners.forEach { runCatching(it) }
    }

    /** True when this sink paces main-screen frames (smooth video); fixed for its lifetime. */
    val videoPacingEnabled: Boolean get() = videoPacingDelayMillis > 0

    /** Requests a keyframe for stream [type], e.g. after its surface came back. */
    fun refreshPicture(type: Int, force: Boolean = false) {
        videoDecoders[type]?.refreshPicture(force)
    }

    /**
     * Also decodes stream [type] onto [surface] with its own decoder, one per [key], which
     * starts at the next keyframe it asks for; null stops it. The stream's own surface is not affected.
     */
    fun setMirrorSurface(type: Int, key: String, surface: Surface?) {
        synchronized(videoOwnershipLock) {
            if (videoClosed) return
            val id = type to key
            synchronized(mirrorLock) {
                mirrorDecoders.remove(id)?.close()
                if (surface == null) {
                    mirrorSurfaces.remove(id)
                    return
                }
                mirrorSurfaces[id] = surface
            }
            lastVideoConfig[type]?.let { (codec, data) -> mirrorDecoders(type).forEach { it.configure(codec, data) } }
        }
    }

    private fun mirrorDecoders(type: Int): List<VideoDecoder> = synchronized(videoOwnershipLock) {
        if (videoClosed) return emptyList()
        synchronized(mirrorLock) {
            if (mirrorSurfaces.isEmpty()) return emptyList()
            mirrorSurfaces.filterKeys { it.first == type }.map { (id, surface) ->
                mirrorDecoders.getOrPut(id) { newVideoDecoder(type, surface, " stream=$type mirror=${id.second}") }
            }
        }
    }

    fun setScreenStreamActiveChangedListener(listener: ((Int, Boolean) -> Unit)?) {
        synchronized(screenStateLock) {
            screenStreamActiveChanged = listener
            activeScreenTypes.forEach { listener?.invoke(it, true) }
        }
    }

    override fun onVideoCodec(type: Int, codec: VideoCodec) {
        synchronized(videoOwnershipLock) {
            if (!videoClosed) pendingVideoCodec[type] = codec
        }
    }

    override fun onVideoConfig(type: Int, codecData: ByteArray) {
        synchronized(videoOwnershipLock) {
            if (videoClosed) return
            val codec = pendingVideoCodec[type] ?: VideoCodec.H264
            lastVideoConfig[type] = codec to codecData
            videoDecoder(type).configure(codec, codecData)
            mirrorDecoders(type).forEach { it.configure(codec, codecData) }
        }
    }

    override fun onVideoFrame(type: Int, naluBytes: ByteArray) {
        onVideoFrame(type, naluBytes, 0L, 0L, naluBytes.size)
    }

    fun onVideoFrame(type: Int, naluBytes: ByteArray, senderNanos: Long, arrivalNanos: Long) {
        onVideoFrame(type, naluBytes, senderNanos, arrivalNanos, naluBytes.size)
    }

    override fun onVideoFrame(
        type: Int,
        naluBytes: ByteArray,
        senderNanos: Long,
        arrivalNanos: Long,
        byteCount: Int,
    ) {
        val count = byteCount.coerceIn(0, naluBytes.size)
        val targets = synchronized(videoOwnershipLock) {
            if (videoClosed) {
                VideoFrameBuffers.give(naluBytes)
                return
            }
            videoDecoder(type) to mirrorDecoders(type)
        }
        // submit transfers ownership and may recycle the buffer synchronously.
        targets.second.forEach { mirror ->
            val copy = VideoFrameBuffers.take(count)
            naluBytes.copyInto(copy, 0, 0, count)
            mirror.submit(copy, count, senderNanos, arrivalNanos)
        }
        targets.first.submit(naluBytes, count, senderNanos, arrivalNanos)
    }

    override fun onVideoFrameDropped(type: Int) {
        val targets = synchronized(videoOwnershipLock) {
            if (videoClosed) return
            videoDecoders[type] to mirrorDecoders(type)
        }
        targets.first?.onFrameDropped()
        targets.second.forEach { it.onFrameDropped() }
    }

    override fun onScreenStreamActive(type: Int, active: Boolean) {
        synchronized(videoOwnershipLock) {
            if (videoClosed) return
            if (!active) {
                videoRecoveryHandlers.remove(type)
                videoDiagnosticHandlers.remove(type)
                videoDecoders[type]?.let { retire(type, it) }
                synchronized(mirrorLock) {
                    mirrorDecoders.keys.filter { it.first == type }.forEach { mirrorDecoders.remove(it)?.close() }
                }
                lastVideoConfig.remove(type)
                pendingVideoCodec.remove(type)
            }
        }
        synchronized(screenStateLock) {
            if (active) activeScreenTypes.add(type) else activeScreenTypes.remove(type)
            screenStreamActiveChanged?.invoke(type, active)
        }
    }

    override fun onAudioStarted(id: AudioStreamId, format: AudioFormat, firstSample: Int) {
        if (audioClosed) return
        val renderer = synchronized(this) {
            if (audioClosed) return
            audioRenderer(id, format)?.also { it.start() }
        } ?: return
        // Log every downlink stream start (audioType+codec), not just telephony, so navigation/alert
        // silence can be diagnosed the same way: is the stream arriving, and which codec is it using?
        AppLog.i("xcertplay", "audio downlink started id=$id audioType=${format.audioType} codec=${format.codec} rate=${format.sampleRate} ch=${format.channels}")
        runCatching {
            onAudioDiagnostic("Audio: stream started audioType=${format.audioType} codec=${format.codec} rate=${format.sampleRate} ch=${format.channels}")
        }
        if (audioClosed) {
            synchronized(this) {
                if (audioClosed) {
                    audioRenderers.remove(id, renderer)
                    renderer.close()
                }
            }
            return
        }
        when (format.audioType.lowercase()) {
            "media" -> {
                updateMediaAudio(id, true)
                ensureMediaAudioRoute()
            }
            TELEPHONY_AUDIO_TYPE -> {
                acquireTelephonyAudioRoute(telephonyDownlinkToken(id))
                updateCallLabel(id, true)
            }
        }
        if (isNavigationAudio(format)) {
            synchronized(navigationAudioIds) { navigationAudioIds.add(id) }
            val stream = if (navigationChannel != 0) navigationChannel else 10
            runCatching { onNavigationAudible(stream) }
        }
    }

    override fun onAudioRtp(id: AudioStreamId, format: AudioFormat, rtp: ByteArray, sample: Int) {
        if (audioClosed) {
            if (format.payloadType != BufferedAudioStream.STREAM_TYPE) AudioPacketBuffers.give(rtp)
            return
        }
        val renderer = synchronized(this) {
            if (audioClosed) null else audioRenderer(id, format)
        }
        if (renderer == null) {
            if (format.payloadType != BufferedAudioStream.STREAM_TYPE) AudioPacketBuffers.give(rtp)
            return
        }
        renderer.submit(rtp, sample)
    }

    override fun onAudioStopped(id: AudioStreamId) {
        synchronized(this) {
            audioRenderers.remove(id)?.close()
            callEchoReferences.remove(id)
        }
        updateMediaAudio(id, false)
        if (id.audioType.equals(TELEPHONY_AUDIO_TYPE, ignoreCase = true)) {
            releaseTelephonyAudioRoute(telephonyDownlinkToken(id))
            updateCallLabel(id, false)
        }
        val navigationEnded = synchronized(navigationAudioIds) {
            navigationAudioIds.remove(id) && navigationAudioIds.isEmpty()
        }
        if (navigationEnded) runCatching { onNavigationAudible(null) }
    }

    private fun isNavigationAudio(format: AudioFormat): Boolean {
        val mode = if (advancedAudioChannelMapping) {
            AudioChannelMappingMode.AUTOMOTIVE_BUS
        } else {
            AudioChannelMappingMode.MOBILE_COMPATIBLE
        }
        return AudioChannelMapper.map(
            audioType = format.audioType,
            payloadType = format.payloadType,
            mode = mode,
            navigationStreamType = navigationStreamType,
        ).channel == AudioChannel.NAVIGATION
    }

    /** Tells SystemUI to title the media volume bar as a call. The level written stays media. */
    private fun updateCallLabel(id: AudioStreamId, active: Boolean) {
        val now = synchronized(callAudioIds) {
            val before = callAudioIds.isNotEmpty()
            if (active) callAudioIds.add(id) else callAudioIds.remove(id)
            val after = callAudioIds.isNotEmpty()
            if (before == after) null else after
        } ?: return
        publishCallLabel(now)
    }

    private fun publishCallLabel(active: Boolean) {
        val ctx = appContext ?: return
        runCatching {
            Settings.System.putInt(ctx.contentResolver, CALL_AUDIBLE_SETTING, if (active) 1 else 0)
        }.onFailure { AppLog.w("xcertplay", "call volume label publish failed", it) }
    }

    private fun updateMediaAudio(id: AudioStreamId, active: Boolean) {
        val (before, after) = synchronized(mediaAudioTypes) {
            val before = mediaAudioTypes.isNotEmpty()
            if (active) mediaAudioTypes.add(id) else mediaAudioTypes.remove(id)
            before to mediaAudioTypes.isNotEmpty()
        }
        if (before != after) onMediaAudioChanged(after)
    }

    override fun onMicrophoneStarted(id: AudioStreamId, config: MicrophoneConfig) {
        // This callback runs on the downlink thread; microphone failures must not stop playback.
        if (audioClosed) return
        try {
            val uplink = synchronized(this) {
                if (audioClosed) return
                // Map.computeIfAbsent is API 24; Kotlin Map.getOrPut covers KitKat.
                microphoneUplinks.getOrPut(id) {
                    MicrophoneUplink(config, onAudioDiagnostic,
                        if (config.audioType == TELEPHONY_AUDIO_TYPE) callEchoReferences[id] else null)
                }
            }
            if (config.audioType.equals(TELEPHONY_AUDIO_TYPE, ignoreCase = true)) {
                acquireTelephonyAudioRoute(telephonyUplinkToken(id))
            }
            if (!uplink.start() || audioClosed) {
                synchronized(this) {
                    if (microphoneUplinks.remove(id, uplink) || audioClosed) {
                        uplink.close()
                    }
                }
                releaseTelephonyAudioRoute(telephonyUplinkToken(id))
            }
        } catch (error: Exception) {
            AppLog.e("xcertplay", "microphone start failed stream=$id", error)
            MicrophoneCaptureStats.reportStartFailure(config, error, onAudioDiagnostic)
            onMicrophoneStopped(id)
        }
    }

    override fun onMicrophoneStopped(id: AudioStreamId) {
        try {
            microphoneUplinks.remove(id)?.close()
        } finally {
            releaseTelephonyAudioRoute(telephonyUplinkToken(id))
        }
    }

    private fun telephonyDownlinkToken(id: AudioStreamId): String = "downlink:${id.type}:${id.audioType}"

    private fun telephonyUplinkToken(id: AudioStreamId): String = "uplink:${id.type}:${id.audioType}"

    private fun runAudioRouteTask(task: () -> Unit) {
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            try {
                audioRouteExecutor.execute {
                    try {
                        task()
                    } catch (t: Throwable) {
                        AppLog.w("xcertplay", "CarDeck.CarPlay audio route task failed", t)
                    }
                }
            } catch (t: Throwable) {
                AppLog.w("xcertplay", "CarDeck.CarPlay audio route dispatch failed", t)
            }
        } else {
            try {
                task()
            } catch (t: Throwable) {
                AppLog.w("xcertplay", "CarDeck.CarPlay audio route task failed", t)
            }
        }
    }

    /** Ensures media output uses normal head-unit media route when no telephony call holds comm mode. */
    private fun ensureMediaAudioRoute() {
        val manager = audioManager ?: return
        runAudioRouteTask {
            synchronized(audioModeLock) {
                if (telephonyRouteActive || telephonyRouteRefs.isNotEmpty()) {
                    val mode = runCatching { manager.mode }.getOrDefault(AudioManager.MODE_NORMAL)
                    @Suppress("DEPRECATION")
                    val speaker = runCatching { manager.isSpeakerphoneOn }.getOrDefault(false)
                    logAudioRoute("media", mode, speaker)
                    return@synchronized
                }
                val currentMode = runCatching { manager.mode }.getOrDefault(AudioManager.MODE_NORMAL)
                // Only unwind the communication mode this sink itself left behind; RINGTONE/IN_CALL
                // owned by the platform (a real incoming call) must never be forced back to NORMAL.
                if (currentMode == AudioManager.MODE_IN_COMMUNICATION) {
                    runCatching { manager.mode = AudioManager.MODE_NORMAL }
                        .onFailure { AppLog.w("xcertplay", "CarDeck.CarPlay failed setting MODE_NORMAL for media", it) }
                }
                val appliedMode = runCatching { manager.mode }.getOrDefault(AudioManager.MODE_NORMAL)
                @Suppress("DEPRECATION")
                val speaker = runCatching { manager.isSpeakerphoneOn }.getOrDefault(false)
                logAudioRoute("media", appliedMode, speaker)
            }
        }
    }

    /**
     * Ref-counted telephony route entry: switches AudioManager to MODE_IN_COMMUNICATION and
     * enables speakerphone (API 19 head-unit loudspeaker path) on the 0->1 transition, preserving
     * the previous mode/speakerphone flags for clean restoration when all call streams end.
     */
    private fun acquireTelephonyAudioRoute(token: String) {
        // Microphone (uplink) tokens must never touch AudioManager mode: CS75 keeps the recorder on
        // the loudspeaker path and STREAM_MUSIC un-muted while the user talks.
        if (!telephonyDownlinkCommMode || token.startsWith("uplink:")) return
        val manager = audioManager ?: return
        runAudioRouteTask {
            synchronized(audioModeLock) {
                val added = telephonyRouteRefs.add(token)
                if (!telephonyRouteActive) {
                    savedAudioMode = runCatching { manager.mode }.getOrDefault(AudioManager.MODE_NORMAL)
                    @Suppress("DEPRECATION")
                    savedSpeakerphoneOn = runCatching { manager.isSpeakerphoneOn }.getOrDefault(false)
                    telephonyRouteActive = true
                    earpieceFallbackTried = false
                    runCatching { manager.mode = AudioManager.MODE_IN_COMMUNICATION }
                        .onFailure { AppLog.w("xcertplay", "CarDeck.CarPlay failed setting MODE_IN_COMMUNICATION", it) }
                    @Suppress("DEPRECATION")
                    runCatching { manager.isSpeakerphoneOn = true }
                        .onFailure { AppLog.w("xcertplay", "CarDeck.CarPlay failed enabling speakerphone", it) }
                    callSpeaker = null
                    val appliedMode = runCatching { manager.mode }.getOrDefault(AudioManager.MODE_IN_COMMUNICATION)
                    @Suppress("DEPRECATION")
                    val appliedSpeaker = runCatching { manager.isSpeakerphoneOn }.getOrDefault(true)
                    logAudioRoute("telephony", appliedMode, appliedSpeaker)
                } else if (added) {
                    val appliedMode = runCatching { manager.mode }.getOrDefault(AudioManager.MODE_IN_COMMUNICATION)
                    @Suppress("DEPRECATION")
                    val appliedSpeaker = runCatching { manager.isSpeakerphoneOn }.getOrDefault(true)
                    logAudioRoute("telephony", appliedMode, appliedSpeaker)
                }
            }
        }
    }

    /**
     * Releases one telephony route reference (or all references when [token] is null on session close).
     * When the reference count reaches 0, restores MODE_NORMAL (or saved non-communication mode)
     * and the original speakerphone state.
     */
    private fun releaseTelephonyAudioRoute(token: String?) {
        if (!telephonyDownlinkCommMode) return
        if (token != null && token.startsWith("uplink:")) return
        val manager = audioManager ?: return
        runAudioRouteTask {
            synchronized(audioModeLock) {
                if (token == null) {
                    telephonyRouteRefs.clear()
                } else {
                    telephonyRouteRefs.remove(token)
                }
                if (!telephonyRouteActive || telephonyRouteRefs.isNotEmpty()) return@synchronized
                telephonyRouteActive = false
                callSpeaker?.restore()
                callSpeaker = null
                val targetMode = if (savedAudioMode == AudioManager.MODE_IN_COMMUNICATION) {
                    AudioManager.MODE_NORMAL
                } else {
                    savedAudioMode
                }
                val targetSpeaker = savedSpeakerphoneOn
                @Suppress("DEPRECATION")
                runCatching { manager.isSpeakerphoneOn = targetSpeaker }
                    .onFailure { AppLog.w("xcertplay", "CarDeck.CarPlay failed restoring speakerphone=$targetSpeaker", it) }
                runCatching { manager.mode = targetMode }
                    .onFailure { AppLog.w("xcertplay", "CarDeck.CarPlay failed restoring audio mode=$targetMode", it) }
                val appliedMode = runCatching { manager.mode }.getOrDefault(targetMode)
                @Suppress("DEPRECATION")
                val appliedSpeaker = runCatching { manager.isSpeakerphoneOn }.getOrDefault(targetSpeaker)
                logAudioRoute("restore", appliedMode, appliedSpeaker)
            }
        }
    }

    private fun logAudioRoute(type: String, mode: Int, speaker: Boolean) {
        val modeLabel = when (mode) {
            AudioManager.MODE_NORMAL -> "MODE_NORMAL($mode)"
            AudioManager.MODE_IN_COMMUNICATION -> "MODE_IN_COMMUNICATION($mode)"
            AudioManager.MODE_IN_CALL -> "MODE_IN_CALL($mode)"
            AudioManager.MODE_RINGTONE -> "MODE_RINGTONE($mode)"
            else -> mode.toString()
        }
        val line = "CarDeck.CarPlay audio route type=$type mode=$modeLabel speaker=$speaker"
        AppLog.i("CarDeck.CarPlay", line)
        runCatching { onAudioDiagnostic(line) }
    }

    fun close() {
        synchronized(videoOwnershipLock) {
            videoClosed = true
            surfaces.values.forEach { VideoSurfaceSessionRegistry.release(System.identityHashCode(it), sessionId) }
            defaultSurface?.let { VideoSurfaceSessionRegistry.release(System.identityHashCode(it), sessionId) }
            videoDecoders.entries.toList().forEach { (type, decoder) -> retire(type, decoder) }
            synchronized(mirrorLock) {
                mirrorDecoders.values.forEach(VideoDecoder::close)
                mirrorDecoders.clear()
                mirrorSurfaces.clear()
            }
        }
        synchronized(screenStateLock) {
            activeScreenTypes.forEach { screenStreamActiveChanged?.invoke(it, false) }
            activeScreenTypes.clear()
            screenStreamActiveChanged = null
        }
        videoRecoveryHandlers.clear()
        videoDiagnosticHandlers.clear()
        recoveryExecutor.shutdownNow()
        // Audio workers close asynchronously; none may reacquire focus after their sink closes.
        audioFocusCoordinator.close()
        synchronized(this) {
            audioClosed = true
            audioRenderers.values.forEach(AudioRenderer::close)
            audioRenderers.clear()
            callEchoReferences.clear()
            try {
                microphoneUplinks.values.forEach(MicrophoneUplink::close)
            } finally {
                microphoneUplinks.clear()
            }
        }
        val hadMedia = synchronized(mediaAudioTypes) { mediaAudioTypes.isNotEmpty().also { mediaAudioTypes.clear() } }
        if (hadMedia) onMediaAudioChanged(false)
        val hadCall = synchronized(callAudioIds) { callAudioIds.isNotEmpty().also { callAudioIds.clear() } }
        if (hadCall) publishCallLabel(false)
        releaseTelephonyAudioRoute(null)
        audioRouteExecutor.shutdown()
    }

    private fun videoDecoder(type: Int): VideoDecoder = synchronized(videoOwnershipLock) {
        videoDecoders[type] ?: run {
            // A decoder that replaces a closed one picks up the stream's codec configuration.
            val decoder = newVideoDecoder(type, surfaces[type] ?: defaultSurface, startImmediately = false)
            videoDecoders[type] = decoder
            lastVideoConfig[type]?.let { (codec, data) -> decoder.configure(codec, data) }
            decoder.start()
            decoder
        }
    }

    private fun newVideoDecoder(type: Int, surface: Surface?, statsLabel: String? = null, startImmediately: Boolean = true) = VideoDecoder(
        type,
        surface,
        videoWidth,
        videoHeight,
        preferSoftwareHevcDecoder,
        requestKeyFrame = { requestVideoRecovery(type) },
        report = { videoDiagnosticHandlers[type]?.invoke(it) },
        statsLabel = statsLabel,
        onExit = ::onVideoDecoderExit,
        // Only the main screen goes to the host's SurfaceView; mirrors and the cluster keep their path.
        pacingDelayNanos = if (type == MAIN_SCREEN_TYPE && statsLabel == null) videoPacingDelayMillis * 1_000_000L else 0L,
        sessionId = sessionId,
        isCurrentSession = { targetSurface ->
            targetSurface == null || VideoSurfaceSessionRegistry.isOwner(System.identityHashCode(targetSurface), sessionId)
        },
        onFrameRendered = {
            if (type == MAIN_SCREEN_TYPE && statsLabel == null) {
                lastMainFrameRenderedAtUptimeMs = android.os.SystemClock.uptimeMillis()
            }
        },
    ).also {
        if (surface != null) {
            VideoSurfaceSessionRegistry.claim(System.identityHashCode(surface), sessionId)
        }
        if (startImmediately) it.start()
    }

    @Synchronized
    private fun audioRenderer(id: AudioStreamId, format: AudioFormat): AudioRenderer? {
        if (audioClosed) return null
        val existing = audioRenderers[id]
        if (existing?.format == format) return existing
        existing?.close()
        // A replacement owns a fresh ring: the old worker can still finish a blocking write.
        val echoReference = if (callEchoCancellation && format.audioType == TELEPHONY_AUDIO_TYPE && format.sampleRate > 0) {
            EchoReference(format.sampleRate).also { callEchoReferences[id] = it }
        } else {
            callEchoReferences.remove(id)
            null
        }
        return AudioRenderer(
            format,
            advancedAudioChannelMapping,
            audioFocusEnabled,
            mediaChannel,
            navigationChannel,
            callChannel,
            audioFocusCoordinator,
            navigationStreamType,
            mediaBufferMillis,
            onAudioDiagnostic,
            echoReference,
            callVoiceFilter && format.audioType == TELEPHONY_AUDIO_TYPE,
        ).also { audioRenderers[id] = it }
    }

    private companion object {
        const val TELEPHONY_AUDIO_TYPE = "telephony"
        /** Same key as {@code SettingVolumeContract.CALL_AUDIBLE_SETTING}. */
        const val CALL_AUDIBLE_SETTING = "carplay_call_audible"
    }
}

/** CarPlay's main screen stream type. */
internal const val MAIN_SCREEN_TYPE = 110
