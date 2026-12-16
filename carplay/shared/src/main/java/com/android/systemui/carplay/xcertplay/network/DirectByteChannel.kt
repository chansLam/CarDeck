package com.android.systemui.carplay.xcertplay.network

import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Abstraction for reading ordered TCP stream bytes directly from an in-memory ring buffer
 * (e.g. lwIP direct SPSC ring) without traversing a loopback kernel socket.
 */
interface DirectByteChannel : Closeable {
    /**
     * Reads up to [length] bytes into [dest] starting at [offset].
     * Blocks until at least one byte arrives, EOF is reached, or the channel is closed.
     * Returns byte count (> 0), or -1 on EOF / close.
     */
    @Throws(IOException::class)
    fun read(dest: ByteArray, offset: Int, length: Int): Int

    /** True once [close] has been invoked. */
    val isClosed: Boolean
}

/**
 * Adapts a [DirectByteChannel] to a standard blocking [InputStream] so existing AirPlay
 * frame readers can consume direct ring bytes without changing their framing/decryption state machine.
 */
class DirectByteChannelInputStream(
    private val channel: DirectByteChannel,
    private val onClosed: () -> Unit = {},
) : InputStream() {
    private val closed = AtomicBoolean(false)
    private val singleByte = ByteArray(1)

    @Throws(IOException::class)
    override fun read(): Int {
        val n = read(singleByte, 0, 1)
        return if (n < 0) -1 else (singleByte[0].toInt() and 0xff)
    }

    @Throws(IOException::class)
    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (off < 0 || len < 0 || off > b.size - len) {
            throw IndexOutOfBoundsException("off=$off len=$len size=${b.size}")
        }
        if (len == 0) return 0
        return channel.read(b, off, len)
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        try {
            channel.close()
        } finally {
            onClosed()
        }
    }
}

/**
 * Pure-JVM bounded SPSC/blocking ring-buffer implementation of [DirectByteChannel].
 *
 * Mirrors the exact backpressure, ordering, partial-read, EOF, and close-wakeup semantics of
 * the native `lwip_ncm_direct` SPSC ring so the contract can be thoroughly unit-tested offline.
 */
class DirectByteRingBuffer(
    capacity: Int = DEFAULT_CAPACITY,
) : DirectByteChannel {
    init {
        require(capacity > 0 && (capacity and (capacity - 1)) == 0) {
            "capacity must be a positive power of two (was $capacity)"
        }
    }

    val capacity: Int = capacity
    private val mask: Int = capacity - 1
    private val ring = ByteArray(capacity)
    private val lock = Object()

    private var writePos: Long = 0L
    private var readPos: Long = 0L
    private var peerEof: Boolean = false
    private val closedFlag = AtomicBoolean(false)

    private val backpressureCount = AtomicLong(0L)
    private val totalOfferedBytes = AtomicLong(0L)
    private val totalReadBytes = AtomicLong(0L)

    override val isClosed: Boolean
        get() = closedFlag.get()

    val backpressureEvents: Long
        get() = backpressureCount.get()

    val offeredBytes: Long
        get() = totalOfferedBytes.get()

    val consumedBytes: Long
        get() = totalReadBytes.get()

    fun availableBytes(): Int = synchronized(lock) {
        (writePos - readPos).toInt()
    }

    fun freeBytes(): Int = synchronized(lock) {
        capacity - (writePos - readPos).toInt()
    }

    /**
     * Non-blocking producer append matching lwIP `tcp_recv`:
     * - Returns `true` when the entire slice fits and is enqueued in order.
     * - Returns `false` without dropping or partially writing when free space < [length]
     *   (backpressure -> caller returns `ERR_MEM` to lwIP so TCP window stalls cleanly).
     */
    fun offer(src: ByteArray, offset: Int = 0, length: Int = src.size): Boolean {
        require(offset >= 0 && length >= 0 && offset <= src.size - length) {
            "invalid slice offset=$offset length=$length size=${src.size}"
        }
        if (length == 0) return true
        synchronized(lock) {
            if (closedFlag.get() || peerEof) return false
            val free = capacity - (writePos - readPos).toInt()
            if (length > free) {
                backpressureCount.incrementAndGet()
                return false
            }
            val pos = (writePos and mask.toLong()).toInt()
            val first = minOf(length, capacity - pos)
            System.arraycopy(src, offset, ring, pos, first)
            if (length > first) {
                System.arraycopy(src, offset + first, ring, 0, length - first)
            }
            writePos += length
            totalOfferedBytes.addAndGet(length.toLong())
            lock.notifyAll()
            return true
        }
    }

    /** Marks clean peer FIN: buffered unread bytes remain readable before returning -1. */
    fun markEof() {
        synchronized(lock) {
            peerEof = true
            lock.notifyAll()
        }
    }

    override fun read(dest: ByteArray, offset: Int, length: Int): Int {
        require(offset >= 0 && length >= 0 && offset <= dest.size - length) {
            "invalid slice offset=$offset length=$length size=${dest.size}"
        }
        if (length == 0) return 0
        synchronized(lock) {
            while (writePos == readPos) {
                if (closedFlag.get() || peerEof) return -1
                try {
                    lock.wait()
                } catch (interrupted: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return -1
                }
            }
            val avail = (writePos - readPos).toInt()
            val count = minOf(avail, length)
            val pos = (readPos and mask.toLong()).toInt()
            val first = minOf(count, capacity - pos)
            System.arraycopy(ring, pos, dest, offset, first)
            if (count > first) {
                System.arraycopy(ring, 0, dest, offset + first, count - first)
            }
            readPos += count
            totalReadBytes.addAndGet(count.toLong())
            lock.notifyAll()
            return count
        }
    }

    override fun close() {
        if (!closedFlag.compareAndSet(false, true)) return
        synchronized(lock) {
            lock.notifyAll()
        }
    }

    companion object {
        const val DEFAULT_CAPACITY = 512 * 1024
    }
}

/**
 * Port allocator for direct lwIP TCP streams (e.g. wired screen stream) that never binds
 * wildcard `0.0.0.0:7000` and stays clear of [com.android.systemui.carplay.network.AirPlayPortSelector.FALLBACK_PORTS] (7001..7010).
 */
internal object DirectPortAllocator {
    const val RANGE_START = 49152
    const val RANGE_END = 65534
    private val next = AtomicInteger(RANGE_START)

    fun allocate(occupied: Set<Int> = emptySet()): Int {
        val span = RANGE_END - RANGE_START + 1
        repeat(span) {
            val raw = next.getAndIncrement()
            val candidate = RANGE_START + ((raw - RANGE_START) and 0x7fffffff) % span
            if (candidate !in 7000..7010 && candidate !in occupied) {
                return candidate
            }
        }
        throw IOException("No available direct stream port in $RANGE_START..$RANGE_END")
    }
}
