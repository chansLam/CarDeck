package com.android.systemui.carplay.compat

import java.util.concurrent.TimeUnit

/**
 * KitKat compatibility shims for platform methods introduced after API 19, ported from
 * changan-upstream 5805824 (lint NewApi sweep). Only the helpers this tree actually calls are
 * defined here; other KitKat guards use [realSdkInt] so a spoofed SDK_INT stays on the KitKat path.
 */

/**
 * [Process.waitFor(long, TimeUnit)] is API 26, so poll [Process.exitValue] with a deadline instead.
 * @return true if the process exited before the timeout, false if still alive (caller should destroy).
 */
fun Process.waitForMillis(timeoutMs: Long): Boolean {
    require(timeoutMs >= 0L) { "timeoutMs must be non-negative" }
    val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
    while (true) {
        try {
            exitValue()
            return true
        } catch (_: IllegalThreadStateException) {
            val remainingNs = deadline - System.nanoTime()
            if (remainingNs <= 0L) return false
            val sleepMs = minOf(50L, TimeUnit.NANOSECONDS.toMillis(remainingNs).coerceAtLeast(1L))
            try {
                Thread.sleep(sleepMs)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
    }
}
object Base64Compat {
    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

    /**
     * java.util.Base64 is API 26, and the SDK stub of android.util.Base64 throws in JVM unit tests.
     * This encoder matches android.util.Base64.NO_WRAP and runs on API 19.
     */
    fun encodeToString(data: ByteArray): String {
        val out = StringBuilder(((data.size + 2) / 3) * 4)
        var index = 0
        while (index < data.size) {
            val first = data[index++].toInt() and 0xff
            val second = if (index < data.size) data[index++].toInt() and 0xff else -1
            val third = if (index < data.size) data[index++].toInt() and 0xff else -1
            out.append(ALPHABET[first shr 2])
            out.append(ALPHABET[((first and 0x03) shl 4) or (if (second >= 0) second shr 4 else 0)])
            if (second < 0) {
                out.append('=')
                out.append('=')
            } else {
                out.append(ALPHABET[((second and 0x0f) shl 2) or (if (third >= 0) third shr 6 else 0)])
                out.append(if (third < 0) '=' else ALPHABET[third and 0x3f])
            }
        }
        return out.toString()
    }

    /** MIME encoder with a custom line length (java.util.Base64.getMimeEncoder(width, newline)). */
    fun encodeMimeToString64(data: ByteArray, lineLength: Int = 64): String {
        val flat = encodeToString(data)
        if (lineLength <= 0) return flat
        return flat.chunked(lineLength).joinToString("\n")
    }

    /** Lenient decoder: ignores whitespace and accepts the padded forms iPhones send. */
    fun decode(text: String): ByteArray {
        val cleaned = StringBuilder(text.length)
        for (ch in text) {
            if (ch == '=' || ALPHABET.indexOf(ch) >= 0) cleaned.append(ch)
        }
        val padded = when (cleaned.length % 4) {
            0 -> cleaned.toString()
            2 -> cleaned.append("==").toString()
            3 -> cleaned.append('=').toString()
            else -> throw IllegalArgumentException("Invalid Base64 length")
        }
        val out = ArrayList<Byte>(padded.length / 4 * 3)
        var index = 0
        while (index < padded.length) {
            val a = value(padded[index++])
            val b = value(padded[index++])
            val c = padded[index++]
            val d = padded[index++]
            out.add(((a shl 2) or (b shr 4)).toByte())
            if (c != '=') {
                val cValue = value(c)
                out.add((((b and 0x0f) shl 4) or (cValue shr 2)).toByte())
                if (d != '=') out.add((((cValue and 0x03) shl 6) or value(d)).toByte())
            }
        }
        return out.toByteArray()
    }

    private fun value(ch: Char): Int {
        val decoded = ALPHABET.indexOf(ch)
        if (decoded < 0) throw IllegalArgumentException("Invalid Base64 character")
        return decoded
    }
}

/**
 * MediaCodec#getInputBuffer(int) is API 21; on KitKat (API 19) calling getInputBuffers() on every
 * frame makes a JNI call + allocates a fresh ByteBuffer[] wrapper array 30–60 times/sec. Cache the
 * arrays per live MediaCodec instance (weakly keyed, refreshed on INFO_OUTPUT_BUFFERS_CHANGED and
 * invalidated on stop/release).
 */
private object MediaCodecBufferCache {
    private val inputCache = java.util.WeakHashMap<android.media.MediaCodec, Array<java.nio.ByteBuffer>>()
    private val outputCache = java.util.WeakHashMap<android.media.MediaCodec, Array<java.nio.ByteBuffer>>()

    @Suppress("DEPRECATION")
    fun inputBuffer(codec: android.media.MediaCodec, index: Int): java.nio.ByteBuffer? {
        val cached = synchronized(inputCache) { inputCache[codec] }
        if (cached != null && index in cached.indices) {
            return cached[index]
        }
        val fresh = codec.inputBuffers
        synchronized(inputCache) { inputCache[codec] = fresh }
        return if (index in fresh.indices) fresh[index] else null
    }

    @Suppress("DEPRECATION")
    fun outputBuffer(codec: android.media.MediaCodec, index: Int): java.nio.ByteBuffer? {
        val cached = synchronized(outputCache) { outputCache[codec] }
        if (cached != null && index in cached.indices) {
            return cached[index]
        }
        val fresh = codec.outputBuffers
        synchronized(outputCache) { outputCache[codec] = fresh }
        return if (index in fresh.indices) fresh[index] else null
    }

    fun invalidateOutput(codec: android.media.MediaCodec) {
        synchronized(outputCache) { outputCache.remove(codec) }
    }

    fun invalidateAll(codec: android.media.MediaCodec?) {
        if (codec == null) return
        synchronized(inputCache) { inputCache.remove(codec) }
        synchronized(outputCache) { outputCache.remove(codec) }
    }
}

/** MediaCodec#getInputBuffer(int) is API 21; cached deprecated buffers array covers KitKat. */
fun android.media.MediaCodec.inputBufferCompat(index: Int): java.nio.ByteBuffer? =
    MediaCodecBufferCache.inputBuffer(this, index)

/** MediaCodec#getOutputBuffer(int) is API 21; cached deprecated buffers array covers KitKat. */
fun android.media.MediaCodec.outputBufferCompat(index: Int): java.nio.ByteBuffer? =
    MediaCodecBufferCache.outputBuffer(this, index)

/** Refreshes cached KitKat output ByteBuffer[] when MediaCodec signals INFO_OUTPUT_BUFFERS_CHANGED. */
fun android.media.MediaCodec.invalidateOutputBuffersCompat() {
    MediaCodecBufferCache.invalidateOutput(this)
}

/** Clears cached KitKat ByteBuffer[] references when a MediaCodec is stopped/released/reconfigured. */
fun android.media.MediaCodec.clearBufferCacheCompat() {
    MediaCodecBufferCache.invalidateAll(this)
}
