package com.android.systemui.carplay.airplay

import java.nio.ByteBuffer

/**
 * JNI ChaCha20-Poly1305.
 *
 * CarDeck: the library is named `airplay_chacha_v2` on purpose. KitKat keeps reusing
 * `/data/app-lib/<apk-name>/` for system-app updates, and a stale copy can end up without
 * the newest JNI entry points (`Native method not found: NativeChaCha.nativeOpen`). A new
 * soname forces a fresh extraction. If any entry point still fails to resolve, [available]
 * becomes false and callers fall back to BouncyCastle instead of crashing the process.
 */
internal object NativeChaCha {
    val available: Boolean = runCatching {
        System.loadLibrary("airplay_chacha_v2")
        probe()
    }.onFailure { failure ->
        // android.util.Log is a stub on the plain-JVM unit tests; never let logging break init.
        runCatching { android.util.Log.w("CarDeck.CarPlay", "NativeChaCha unavailable, using BouncyCastle", failure) }
    }.getOrDefault(false)

    /** Resolves and exercises every native entry point used by the media/control path. */
    private fun probe(): Boolean {
        val key = ByteArray(32)
        val nonce = ByteArray(12)
        val empty = ByteArray(0)
        val sealed = nativeSeal(key, nonce, empty, empty) ?: return false
        if (sealed.size != 16) return false
        // Empty sealed input is a tag mismatch and must return null rather than throw.
        nativeOpen(key, nonce, empty, ByteArray(16))
        nativeOpenRange(key, nonce, empty, 0, 0, ByteArray(16), 0, 16)
        nativeSealInto(key, 0L, empty, 0, 0, empty, 0, 0, ByteArray(32), 0)
        nativeOpenFrameInto(key, 0L, empty, ByteArray(16), 16, ByteArray(32))
        return true
    }

    @JvmStatic
    external fun nativeSeal(key: ByteArray, nonce: ByteArray, aad: ByteArray, plain: ByteArray): ByteArray?

    @JvmStatic
    external fun nativeOpen(key: ByteArray, nonce: ByteArray, aad: ByteArray, sealed: ByteArray): ByteArray?

    /** Decrypts [sealedLength] bytes at [sealedOffset] of [sealed]. Null when the tag does not match. */
    @JvmStatic
    external fun nativeOpenRange(
        key: ByteArray,
        nonce: ByteArray,
        aad: ByteArray,
        aadOffset: Int,
        aadLength: Int,
        sealed: ByteArray,
        sealedOffset: Int,
        sealedLength: Int,
    ): ByteArray?

    /** Writes plaintext into [destination] at [destinationOffset]. Returns its length, or -1. */
    @JvmStatic
    external fun nativeOpenRangeInto(
        key: ByteArray,
        nonce: ByteArray,
        aad: ByteArray,
        aadOffset: Int,
        aadLength: Int,
        sealed: ByteArray,
        sealedOffset: Int,
        sealedLength: Int,
        destination: ByteArray,
        destinationOffset: Int,
    ): Int

    /**
     * Seals [plainLength] bytes into [destination] at [destinationOffset].
     * [counter] is the AirPlay little-endian nonce. Returns the sealed length, or -1.
     */
    @JvmStatic
    external fun nativeSealInto(
        key: ByteArray,
        counter: Long,
        aad: ByteArray,
        aadOffset: Int,
        aadLength: Int,
        plain: ByteArray,
        plainOffset: Int,
        plainLength: Int,
        destination: ByteArray,
        destinationOffset: Int,
    ): Int

    /**
     * Decrypts a screen frame. [counter] is the AirPlay little-endian nonce.
     * Returns the plaintext length, -2 when the tag does not match, or -1 when the
     * frame cannot be decrypted this way.
     */
    @JvmStatic
    external fun nativeOpenFrameInto(
        key: ByteArray,
        counter: Long,
        aad: ByteArray,
        sealed: ByteArray,
        sealedLength: Int,
        destination: ByteArray,
    ): Int

    /**
     * Decrypts [inputLength] bytes at the start of direct [input] into the start of direct [output].
     * Returns the plaintext length, or -1 when the tag does not match.
     */
    @JvmStatic
    external fun nativeOpenDirect(
        key: ByteArray,
        nonce: ByteArray,
        aad: ByteArray,
        input: ByteBuffer,
        inputLength: Int,
        output: ByteBuffer,
    ): Int
}
