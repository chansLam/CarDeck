package com.android.systemui.carplay.xcertplay.network

import com.android.systemui.carplay.shared.BuildConfig
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * JNI wrapper for the isolated `liblwip_ncm_direct.so` module (wired CarPlay direct ring path).
 *
 * Loading rules:
 *  - Enabled by default ([BuildConfig.CarDeck_WIRED_NCM_DIRECT] defaults to true).
 *  - `System.loadLibrary("lwip_ncm_direct")` is NEVER invoked in a static initializer or on
 *    wireless sessions; it is loaded lazily only when [isFeatureEnabled] is true and a wired
 *    session explicitly calls [create].
 */
class DirectNcmBridge(
    private val onTxFrameCallback: (ByteArray) -> Boolean,
    private val featureEnabled: Boolean = BuildConfig.CarDeck_WIRED_NCM_DIRECT,
    private val libraryLoader: (String) -> Unit = { System.loadLibrary(it) },
) : Closeable {

    private var nativeHandle: Long = 0L
    private val started = AtomicBoolean(false)
    private val destroyed = AtomicBoolean(false)

    val isEnabled: Boolean get() = featureEnabled

    @Synchronized
    fun create(hostMac: ByteArray, linkLocal: String): Boolean {
        if (!featureEnabled) return false
        if (nativeHandle != 0L) return true
        if (!ensureLibraryLoaded(libraryLoader)) return false
        return try {
            val handle = nativeCreate(hostMac, linkLocal)
            if (handle != 0L) {
                nativeHandle = handle
                destroyed.set(false)
                true
            } else {
                false
            }
        } catch (_: UnsatisfiedLinkError) {
            false
        }
    }

    @Synchronized
    fun start(): Boolean {
        val handle = nativeHandle
        if (!featureEnabled || handle == 0L) return false
        if (!started.compareAndSet(false, true)) return true
        return try {
            val ok = nativeStart(handle)
            if (!ok) started.set(false)
            ok
        } catch (_: UnsatisfiedLinkError) {
            started.set(false)
            false
        }
    }

    @Synchronized
    fun stop() {
        val handle = nativeHandle
        if (handle == 0L) return
        started.set(false)
        try {
            nativeStop(handle)
        } catch (_: UnsatisfiedLinkError) {
            // Host-side JVM tests without native library.
        }
    }

    @Synchronized
    fun inputFrame(frame: ByteArray, length: Int = frame.size) {
        val handle = nativeHandle
        if (handle != 0L) {
            nativeInputFrame(handle, frame, length)
        }
    }

    /**
     * Registers a port on the direct lwIP stack.
     * When [directStream] is true (TCP only), returns a non-negative streamId backed by an
     * in-memory native SPSC ring (no loopback socket); returns -1 on failure.
     */
    @Synchronized
    fun registerPort(
        port: Int,
        isTcp: Boolean,
        uplink: Boolean = false,
        directStream: Boolean = false,
    ): Int {
        val handle = nativeHandle
        if (handle == 0L) return -1
        return try {
            nativeRegisterPort(handle, port, isTcp, uplink, directStream)
        } catch (_: UnsatisfiedLinkError) {
            -1
        }
    }

    /**
     * Creates a [DirectByteChannel] bound to a native direct TCP stream slot.
     * Reading from this channel drains the native SPSC ring directly without touching a socket.
     */
    fun openDirectChannel(streamId: Int, readTimeoutMs: Int = DEFAULT_READ_TIMEOUT_MS): DirectByteChannel {
        require(streamId >= 0) { "invalid streamId=$streamId" }
        return NativeDirectStreamChannel(streamId, readTimeoutMs)
    }

    /** Blocking read from native direct stream [streamId]; returns >0 bytes, 0 timeout, -1 EOF/closed. */
    fun readDirect(
        streamId: Int,
        dest: ByteArray,
        offset: Int,
        length: Int,
        timeoutMs: Int = DEFAULT_READ_TIMEOUT_MS,
    ): Int {
        val handle = currentHandle()
        if (handle == 0L) return -1
        return try {
            nativeReadDirect(handle, streamId, dest, offset, length, timeoutMs)
        } catch (_: UnsatisfiedLinkError) {
            -1
        }
    }

    fun closeDirectStream(streamId: Int) {
        val handle = currentHandle()
        if (handle == 0L || streamId < 0) return
        try {
            nativeCloseDirectStream(handle, streamId)
        } catch (_: UnsatisfiedLinkError) {
            // Host-side JVM tests without native library.
        }
    }

    @Synchronized
    fun getStats(): String {
        val handle = nativeHandle
        if (handle == 0L) return "direct uninitialized"
        return try {
            nativeGetStats(handle)
        } catch (_: UnsatisfiedLinkError) {
            "direct native unavailable"
        }
    }

    @Synchronized
    fun destroy() {
        val handle = nativeHandle
        if (handle == 0L || !destroyed.compareAndSet(false, true)) return
        nativeHandle = 0L
        started.set(false)
        try {
            nativeDestroy(handle)
        } catch (_: UnsatisfiedLinkError) {
            // Host-side JVM tests without native library.
        }
    }

    override fun close() {
        stop()
        destroy()
    }

    @Synchronized
    private fun currentHandle(): Long = nativeHandle

    /** Called by native TX thread; must not acquire the DirectNcmBridge monitor. */
    fun onTxFrame(frame: ByteArray): Boolean = onTxFrameCallback(frame)

    private inner class NativeDirectStreamChannel(
        private val streamId: Int,
        private val readTimeoutMs: Int,
    ) : DirectByteChannel {
        private val closedFlag = AtomicBoolean(false)

        override val isClosed: Boolean get() = closedFlag.get()

        @Throws(IOException::class)
        override fun read(dest: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            while (!closedFlag.get()) {
                val n = readDirect(streamId, dest, offset, length, readTimeoutMs)
                if (n > 0) return n
                if (n < 0) return -1
                if (Thread.currentThread().isInterrupted) return -1
            }
            return -1
        }

        override fun close() {
            if (!closedFlag.compareAndSet(false, true)) return
            closeDirectStream(streamId)
        }
    }

    private external fun nativeCreate(hostMac: ByteArray, linkLocal: String): Long
    private external fun nativeStart(handle: Long): Boolean
    private external fun nativeStop(handle: Long)
    private external fun nativeInputFrame(handle: Long, frame: ByteArray, length: Int)
    private external fun nativeRegisterPort(
        handle: Long,
        port: Int,
        isTcp: Boolean,
        uplink: Boolean,
        directStream: Boolean,
    ): Int
    private external fun nativeReadDirect(
        handle: Long,
        streamId: Int,
        outBuf: ByteArray,
        offset: Int,
        length: Int,
        timeoutMs: Int,
    ): Int
    private external fun nativeCloseDirectStream(handle: Long, streamId: Int)
    private external fun nativeGetStats(handle: Long): String
    private external fun nativeDestroy(handle: Long)

    companion object {
        const val LIBRARY_NAME = "lwip_ncm_direct"
        private const val DEFAULT_READ_TIMEOUT_MS = 200

        /** Compile-time master switch for Stage 1/2 direct lwIP ring path (ON by default). */
        val isFeatureEnabled: Boolean
            get() = BuildConfig.CarDeck_WIRED_NCM_DIRECT

        /** Compile-time switch for Stage 3 native usbfs RX path (OFF by default). */
        val isUsbDirectEnabled: Boolean
            get() = BuildConfig.CarDeck_WIRED_NCM_DIRECT_USB

        @Volatile
        private var libraryLoaded = false

        @Synchronized
        internal fun ensureLibraryLoaded(loader: (String) -> Unit = { System.loadLibrary(it) }): Boolean {
            if (libraryLoaded) return true
            return try {
                loader(LIBRARY_NAME)
                libraryLoaded = true
                true
            } catch (_: UnsatisfiedLinkError) {
                false
            }
        }
    }
}
