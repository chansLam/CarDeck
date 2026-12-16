package com.android.systemui.carplay.airplay

import java.io.Closeable
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import com.android.systemui.carplay.util.AppLog

enum class VideoCodec { H264, H265 }

/**
 * Receives one CarPlay screen stream on a TCP data port.
 *
 * Each message is a 128-byte AirPlayScreenHeader followed by a body: a clear VideoConfig
 * (avcC/hvcC) or a ChaCha20-Poly1305 sealed VideoFrame. The key is the DataStream output key
 * and the per-frame nonce is an 8-byte little-endian counter.
 */
class ScreenStream(
    private val key: ByteArray,
    private val expectedPeer: InetAddress,
    private val onDiagnostic: (String) -> Unit = {},
    private val bindReference: InetAddress? = null,
) : Closeable {
    interface Listener {
        fun onCodec(codec: VideoCodec) {}
        fun onConfig(codecData: ByteArray) {}
        fun onFrame(naluBytes: ByteArray) {}
        /**
         * A frame with the iPhone's frame time ([senderNanos], from the header) and when its body finished
         * arriving ([arrivalNanos], System.nanoTime). Listeners that do not pace frames ignore both.
         */
        fun onFrame(naluBytes: ByteArray, senderNanos: Long, arrivalNanos: Long, byteCount: Int = naluBytes.size) =
            onFrame(VideoFrameBuffers.forLegacyCallback(naluBytes, byteCount))
        /** Called when a frame is dropped (e.g. decrypt auth failure) so the decoder can drop trailing P-frames and request an IDR. */
        fun onFrameDropped() {}
        fun onClosed(cause: Throwable?) {}
    }

    private val closed = AtomicBoolean(false)
    private val frameCounter = AtomicLong(0)
    private val decryptFailures = AtomicInteger(0)
    private val firstFrameLogged = AtomicBoolean(false)
    private var server: ServerSocket? = null
    @Volatile private var socket: Socket? = null
    private var directInput: InputStream? = null
    private var thread: Thread? = null
    @Volatile private var listener: Listener = object : Listener {}

    @Synchronized fun listen(listener: Listener): Int {
        check(!closed.get() && thread == null) { "Screen stream already started or closed" }
        this.listener = listener
        val bound = AirPlaySocketBinder.server(bindReference, "AirPlay screen")
        server = bound
        thread = Thread({ accept(bound) }, "airplay-screen").apply { isDaemon = true; start() }
        return bound.localPort
    }

    /**
     * Optional direct-ring intake for wired CarPlay (`CarDeck_WIRED_NCM_DIRECT`): reads directly from
     * [input] without binding a loopback `ServerSocket`, while preserving the exact framing,
     * decryption, nonce, and error-handling loop used by [listen]. Wireless callers never call this.
     */
    @Synchronized fun listenDirect(input: InputStream, listener: Listener) {
        check(!closed.get() && thread == null) { "Screen stream already started or closed" }
        this.listener = listener
        this.directInput = input
        thread = Thread({ runDirect(input) }, "airplay-screen-direct").apply { isDaemon = true; start() }
    }

    @Synchronized override fun close() {
        if (!closed.compareAndSet(false, true)) return
        safeClose(directInput)
        safeClose(socket)
        safeClose(server)
        thread?.interrupt()
    }

    private fun accept(bound: ServerSocket) {
        try {
            val accepted = bound.acceptFrom(expectedPeer) {
                onDiagnostic("Video: rejected sender outside the control session")
            }
            socket = accepted
            if (closed.get()) {
                safeClose(accepted)
                return
            }
            // Match audio/event sockets: disable Nagle and enlarge the kernel RX buffer so short
            // Wi-Fi bursts do not drop while the decrypt/decode path catches up (KitKat SoftAP).
            val originalRx = runCatching { accepted.receiveBufferSize }.getOrDefault(0)
            val originalTx = runCatching { accepted.sendBufferSize }.getOrDefault(0)
            runCatching { accepted.tcpNoDelay = true }
            if (originalRx < VIDEO_SOCKET_BUFFER_BYTES) {
                runCatching { accepted.receiveBufferSize = VIDEO_SOCKET_BUFFER_BYTES }
            }
            if (originalTx < VIDEO_SOCKET_BUFFER_BYTES) {
                runCatching { accepted.sendBufferSize = VIDEO_SOCKET_BUFFER_BYTES }
            }
            onDiagnostic(
                "Video TCP buffers originalRx=$originalRx originalTx=$originalTx " +
                    "requested=$VIDEO_SOCKET_BUFFER_BYTES " +
                    "actualRx=${runCatching { accepted.receiveBufferSize }.getOrDefault(0)} " +
                    "actualTx=${runCatching { accepted.sendBufferSize }.getOrDefault(0)} " +
                    "tcpNoDelay=${runCatching { accepted.tcpNoDelay }.getOrDefault(false)}",
            )
            run(accepted)
        } catch (error: Exception) {
            safeClose(socket)
            if (!closed.get()) listener.onClosed(error)
        } finally {
            safeClose(bound)
        }
    }

    private fun run(sock: Socket) {
        var failure: Throwable? = null
        val stats = StreamReceiveStats("video", onDiagnostic)
        try {
            // Wireless video must continue receiving while foreground UI or camera work is busy;
            // decrypting and enqueueing here is deliberately cheaper than decoder work.
            runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY) }
            readLoop(java.io.BufferedInputStream(sock.getInputStream(), STREAM_READ_BUFFER_BYTES), stats)
        } catch (error: Exception) {
            failure = error
        } finally {
            stats.flush(ended = true)
            if (socket === sock) socket = null
            safeClose(sock)
            if (!closed.get()) listener.onClosed(failure)
        }
    }

    private fun runDirect(input: InputStream) {
        var failure: Throwable? = null
        val stats = StreamReceiveStats("video-direct", onDiagnostic)
        try {
            runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY) }
            readLoop(input, stats)
        } catch (error: Exception) {
            failure = error
        } finally {
            stats.flush(ended = true)
            if (directInput === input) directInput = null
            safeClose(input)
            if (!closed.get()) listener.onClosed(failure)
        }
    }

    private fun readLoop(input: InputStream, stats: StreamReceiveStats) {
        while (!closed.get()) {
            stats.reading()
            if (!readInto(input, header, HEADER_LEN, allowEof = true)) break
            val bodySize = readU32Le(header, 0)
            require(bodySize in 0..MAX_BODY) { "Invalid screen body size: $bodySize" }
            if (bodySize > body.size) body = ByteArray(maxOf(bodySize, body.size * 2).coerceAtMost(MAX_BODY))
            readInto(input, body, bodySize)
            val arrivalNanos = System.nanoTime()
            stats.received(HEADER_LEN + bodySize)
            onMessage(header, body, bodySize, stats, arrivalNanos)
            stats.processed()
        }
    }

    private fun onMessage(header: ByteArray, body: ByteArray, bodySize: Int, stats: StreamReceiveStats, arrivalNanos: Long) {
        when (header[OPCODE_OFFSET].toInt() and 0xff) {
            OP_VIDEO_FRAME -> {
                if (bodySize < ScreenCodec.TAG_SIZE) {
                    val consecutive = decryptFailures.incrementAndGet()
                    frameCounter.incrementAndGet()
                    AppLog.w(
                        TAG,
                        "video frame shorter than AEAD tag ($bodySize < ${ScreenCodec.TAG_SIZE}), skipping frame (consecutive=$consecutive)",
                    )
                    onDiagnostic("video frame auth failed (short body=$bodySize), skipped consecutive=$consecutive")
                    listener.onFrameDropped()
                    if (consecutive >= MAX_CONSECUTIVE_DECRYPT_FAILURES) {
                        throw IllegalArgumentException(
                            "video frame shorter than AEAD tag ($bodySize < ${ScreenCodec.TAG_SIZE})",
                        )
                    }
                    return
                }
                val payloadLength = bodySize - ScreenCodec.TAG_SIZE
                val start = System.nanoTime()
                val payload = try {
                    ScreenCodec.decryptFrameInto(key, frameCounter.get(), header, body, bodySize)
                        .also {
                            stats.decrypted(System.nanoTime() - start, bodySize)
                            frameCounter.incrementAndGet()
                            decryptFailures.set(0)
                        }
                } catch (error: Exception) {
                    // A single corrupt frame (transient USB bit error, #180) must not
                    // kill the whole screen stream: the per-frame nonce is an
                    // independent counter, so consuming this frame's nonce keeps us in
                    // sync with the iPhone and the stream survives.
                    val consecutive = decryptFailures.incrementAndGet()
                    frameCounter.incrementAndGet()
                    AppLog.w(TAG, "video frame auth failed, skipping frame (consecutive=$consecutive)", error)
                    onDiagnostic("video frame auth failed, skipped consecutive=$consecutive")
                    listener.onFrameDropped()
                    if (consecutive >= MAX_CONSECUTIVE_DECRYPT_FAILURES) throw error
                    return
                }
                ScreenCodec.lengthPrefixedToAnnexB(payload, payloadLength)
                if (firstFrameLogged.compareAndSet(false, true)) {
                    AppLog.i(
                        TAG,
                        "video first decrypted frame sealed=$bodySize plain=$payloadLength " +
                        "head=${payload.hexPrefix(16)} chacha=${AirPlayCrypto.chachaImplementation}",
                    )
                }
                listener.onFrame(
                    payload,
                    ScreenCodec.senderNanos(header),
                    arrivalNanos,
                    payloadLength,
                )
            }
            OP_VIDEO_CONFIG -> {
                val config = body.copyOf(bodySize)
                val (codec, codecData) = ScreenCodec.detectConfig(config)
                AppLog.i(TAG, "video codec config codec=$codec body=$bodySize data=${codecData.size}")
                listener.onCodec(codec)
                listener.onConfig(codecData)
            }
        }
    }

    private val header = ByteArray(HEADER_LEN)
    private var body = ByteArray(64 * 1024)

    private fun readInto(input: InputStream, dest: ByteArray, length: Int, allowEof: Boolean = false): Boolean {
        var offset = 0
        while (offset < length) {
            val read = input.read(dest, offset, length - offset)
            if (read < 0 && allowEof && offset == 0) return false
            if (read < 0) throw java.io.EOFException("Truncated screen message: $offset of $length bytes")
            if (read == 0) throw java.io.IOException("Screen input made no progress")
            offset += read
        }
        return true
    }

    private companion object {
        const val TAG = "xcertplay"
        const val HEADER_LEN = 128
        const val OPCODE_OFFSET = 4
        const val OP_VIDEO_FRAME = 0
        const val OP_VIDEO_CONFIG = 1
        const val MAX_BODY = 8 * 1024 * 1024
        // Match audio/event sockets: disable Nagle and enlarge the kernel RX buffer so short
        // Wi-Fi bursts do not drop while the decrypt/decode path catches up (KitKat SoftAP).
        const val VIDEO_SOCKET_BUFFER_BYTES = 2 * 1024 * 1024
        /** Buffered userspace read size to coalesce TCP chunks and cut JNI read() syscalls. */
        const val STREAM_READ_BUFFER_BYTES = 64 * 1024
        /**
         * Consecutive corrupt video frames tolerated before giving up: a transient
         * error skips one frame, a systematic nonce/key desync still ends the
         * stream exactly as before (#180).
         */
        const val MAX_CONSECUTIVE_DECRYPT_FAILURES = 30
    }
}

private fun ByteArray.hexPrefix(length: Int): String =
    take(length).joinToString("") { "%02x".format(it.toInt() and 0xff) }

/** Extracts the avcC/hvcC codec-data record from a VideoConfig payload. */
object ScreenCodec {
    /**
     * The frame time in a screen header: bytes 8..15, a little-endian NTP 32.32 value, in nanoseconds.
     * On a Tang with iOS 27 consecutive main-screen frames are exactly 1/60 s apart (1/30 s on the
     * cluster stream), and skipped frames leave whole multiples.
     */
    fun senderNanos(header: ByteArray): Long {
        if (header.size < SENDER_TIME_OFFSET + 8) return 0L
        var raw = 0L
        for (index in 7 downTo 0) raw = (raw shl 8) or (header[SENDER_TIME_OFFSET + index].toLong() and 0xff)
        return (raw ushr 32) * 1_000_000_000L + ((raw and 0xffff_ffffL) * 1_000_000_000L ushr 32)
    }

    private const val SENDER_TIME_OFFSET = 8

    fun decryptFrameInto(
        key: ByteArray,
        counter: Long,
        header: ByteArray,
        body: ByteArray,
        bodyLength: Int = body.size,
    ): ByteArray {
        if (bodyLength < TAG_SIZE) {
            throw IllegalArgumentException("sealed video frame shorter than tag ($bodyLength < $TAG_SIZE)")
        }
        val plainLength = bodyLength - TAG_SIZE
        val storage = VideoFrameBuffers.take(plainLength)
        return try {
            AirPlayCrypto.chachaOpenFrameInto(
                key, counter, header, body, bodyLength, storage,
            )
            storage
        } catch (error: Exception) {
            VideoFrameBuffers.give(storage)
            throw error
        }
    }

    /**
     * Replaces each four-byte NAL length with an Annex B start code in place.
     *
     * The payload is left untouched unless every length-prefixed NAL is valid, so malformed
     * input keeps its original bytes for the normal decoder error path.
     */
    fun lengthPrefixedToAnnexB(payload: ByteArray, length: Int = payload.size): ByteArray {
        val limit = length.coerceIn(0, payload.size)
        if (limit < 4 || payload.startsWithStartCode()) return payload

        var offset = 0
        while (offset + 4 <= limit) {
            val nalu = readU32Be(payload, offset)
            offset += 4
            if (nalu <= 0 || nalu > limit - offset) return payload
            offset += nalu
        }
        if (offset != limit) return payload

        offset = 0
        while (offset + 4 <= limit) {
            val nalu = readU32Be(payload, offset)
            payload[offset] = 0
            payload[offset + 1] = 0
            payload[offset + 2] = 0
            payload[offset + 3] = 1
            offset += 4 + nalu
        }
        return payload
    }

    fun detectConfig(payload: ByteArray): Pair<VideoCodec, ByteArray> {
        for (index in 4..payload.size - 4) {
            // Compare the fourCC in place instead of creating a String at every byte.
            when (readU32Be(payload, index)) {
                0x68766343 -> return VideoCodec.H265 to payload.copyOfRange(index + 4, payload.size) // hvcC
                0x61766343 -> return VideoCodec.H264 to payload.copyOfRange(index + 4, payload.size) // avcC
            }
        }
        return if (looksLikeAvcC(payload)) VideoCodec.H264 to payload else VideoCodec.H265 to payload
    }

    private fun looksLikeAvcC(payload: ByteArray): Boolean {
        if (payload.size < 9) return false
        if ((payload[5].toInt() and 0x1f) < 1) return false
        val spsLength = readU16Be(payload, 6)
        if (8 + spsLength > payload.size) return false
        return (payload[8].toInt() and 0x1f) == 7
    }

    private fun readU16Be(source: ByteArray, offset: Int): Int =
        ((source[offset].toInt() and 0xff) shl 8) or (source[offset + 1].toInt() and 0xff)

    const val TAG_SIZE = 16
}

private fun ByteArray.startsWithStartCode(): Boolean =
    size >= 4 &&
        this[0] == 0.toByte() &&
        this[1] == 0.toByte() &&
        this[2] == 0.toByte() &&
        this[3] == 1.toByte()

private fun readU32Be(source: ByteArray, offset: Int): Int =
    ((source[offset].toInt() and 0xff) shl 24) or
        ((source[offset + 1].toInt() and 0xff) shl 16) or
        ((source[offset + 2].toInt() and 0xff) shl 8) or
        (source[offset + 3].toInt() and 0xff)

private fun readU32Le(source: ByteArray, offset: Int): Int =
    (source[offset].toInt() and 0xff) or
        ((source[offset + 1].toInt() and 0xff) shl 8) or
        ((source[offset + 2].toInt() and 0xff) shl 16) or
        ((source[offset + 3].toInt() and 0xff) shl 24)
