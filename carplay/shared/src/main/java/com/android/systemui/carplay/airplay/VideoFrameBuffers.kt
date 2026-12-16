package com.android.systemui.carplay.airplay

/**
 * Reused plaintext buffers for screen frames. A frame's storage may be larger than the bytes that
 * are valid; callers track that length separately and return the array only after the decoder has
 * copied it.
 */
internal object VideoFrameBuffers {
    // Cover the 24-frame decode queue + replay anchor + in-flight frame so KitKat Dalvik does not
    // churn large ByteArrays into stop-the-world GC pauses on every GOP boundary.
    private const val MAX_KEPT = 32
    private const val MAX_CAPACITY = 1024 * 1024
    private val free = ArrayDeque<ByteArray>()
    // Arrays use identity equality. Only free buffers should be kept alive by the pool.
    private val owned = java.util.Collections.newSetFromMap(java.util.WeakHashMap<ByteArray, Boolean>())

    /** Legacy callbacks can retain their array and have no byte count or release callback. */
    fun forLegacyCallback(buffer: ByteArray, length: Int): ByteArray {
        if (length == buffer.size) return buffer
        val frame = buffer.copyOf(length.coerceIn(0, buffer.size))
        give(buffer)
        return frame
    }

    fun take(size: Int): ByteArray {
        if (size <= 0) return ByteArray(0)
        if (size > MAX_CAPACITY) return ByteArray(size)
        synchronized(free) {
            var best = -1
            for (index in free.indices) {
                val capacity = free[index].size
                if (capacity >= size && (best < 0 || capacity < free[best].size)) best = index
            }
            if (best >= 0) return free.removeAt(best)
            var capacity = 4096
            while (capacity < size && capacity < MAX_CAPACITY) capacity *= 2
            val created = ByteArray(if (capacity < size) size else capacity)
            owned.add(created)
            return created
        }
    }

    fun give(buffer: ByteArray) {
        if (buffer.isEmpty() || buffer.size > MAX_CAPACITY) return
        synchronized(free) {
            if (buffer !in owned || free.any { it === buffer }) return
            if (free.size >= MAX_KEPT) owned.remove(free.removeFirst())
            free.addLast(buffer)
        }
    }
}
