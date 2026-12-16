package com.android.systemui.carplay.media

import com.android.systemui.carplay.airplay.VideoCodec
import org.junit.Assert.*
import org.junit.Test

class VideoDecodeQueueTest {
    @Test fun recoveryKeepsControlJobsAndFreshIdrReceivedAfterLoss() {
        val queue = VideoDecodeQueue()
        val config = VideoJob.Config(VideoCodec.H264, byteArrayOf(1))
        val idr = VideoJob.Frame(byteArrayOf(0, 0, 0, 1, 0x65))
        val predicted = VideoJob.Frame(byteArrayOf(0, 0, 0, 1, 0x41))
        queue.offer(config)
        queue.offer(VideoJob.Frame(predicted.nalus))
        queue.offer(VideoJob.RefreshPicture)
        queue.offer(idr)
        queue.offer(predicted)
        queue.discardUntilKeyframe()
        assertEquals(2, queue.pendingFrameCount())
        assertEquals(listOf(config, VideoJob.RefreshPicture, idr, predicted), queue.drain())
        queue.offer(predicted)
        queue.discardUntilKeyframe()
        assertEquals(0, queue.pendingFrameCount())
    }

    @Test fun lostReferenceChainWaitsForSuccessfullyQueuedKeyframe() {
        val chain = VideoReferenceChain()
        val predicted = byteArrayOf(0, 0, 0, 1, 0x41, 1)
        val idr = byteArrayOf(0, 0, 0, 1, 0x65, 1)
        assertFalse(chain.accepts(predicted, VideoCodec.H264))
        assertTrue(chain.accepts(idr, VideoCodec.H264))
        assertTrue(chain.needsKeyFrame) // Receiving it is insufficient if the codec is still busy.
        chain.onQueued()
        assertTrue(chain.accepts(predicted, VideoCodec.H264))
        chain.reset()
        assertFalse(chain.accepts(predicted, VideoCodec.H264))
    }

    @Test fun overflowPreservesConfigurationAndResetsBeforeNewReferenceChain() {
        val queue = VideoDecodeQueue(maxFrames = 2)
        val config = VideoJob.Config(VideoCodec.H264, byteArrayOf(1))
        val surface = VideoJob.SurfaceChanged(null)
        queue.offer(config)
        queue.offer(VideoJob.Frame(byteArrayOf(1)))
        queue.offer(surface)
        queue.offer(VideoJob.Frame(byteArrayOf(2)))
        queue.offer(VideoJob.Frame(byteArrayOf(3)))
        assertSame(config, queue.poll(0))
        assertSame(surface, queue.poll(0))
        assertEquals(VideoJob.Resync, queue.poll(0))
        assertArrayEquals(byteArrayOf(3), (queue.poll(0) as VideoJob.Frame).nalus)
        assertNull(queue.poll(0))
    }

    @Test fun byteBudgetAlsoTriggersRecoveryAndRejectsOversizedFrame() {
        val queue = VideoDecodeQueue(maxFrames = 8, maxBytes = 5)
        queue.offer(VideoJob.Frame(ByteArray(3)))
        queue.offer(VideoJob.Frame(ByteArray(3)))
        assertEquals(VideoJob.Resync, queue.poll(0))
        assertEquals(3, (queue.poll(0) as VideoJob.Frame).nalus.size)
        queue.offer(VideoJob.Frame(ByteArray(6)))
        assertEquals(VideoJob.Resync, queue.poll(0))
        assertNull(queue.poll(0))
    }

    @Test fun deviceQueueKeepsTheNewestKeyframeInsteadOfFreezingForAResync() {
        val queue = VideoDecodeQueue.forDevice()
        repeat(24) { queue.offer(VideoJob.Frame(byteArrayOf(1))) }
        val keyframe = byteArrayOf(0, 0, 0, 1, 0x65, 1)
        val following = byteArrayOf(0, 0, 0, 1, 0x41, 2)
        queue.offer(VideoJob.Frame(keyframe))
        queue.offer(VideoJob.Frame(following))

        assertArrayEquals(keyframe, (queue.poll(0) as VideoJob.Frame).nalus)
        assertArrayEquals(following, (queue.poll(0) as VideoJob.Frame).nalus)
        assertNull(queue.poll(0))
    }

    @Test fun h264ReferencedSliceDoesNotReplaceTheQueuedIdr() {
        val queue = VideoDecodeQueue(maxFrames = 2, maxBytes = 1024 * 1024)
        val config = VideoJob.Config(VideoCodec.H264, byteArrayOf(1))
        val idr = byteArrayOf(0, 0, 0, 1, 0x65, 1)
        val referenced = byteArrayOf(0, 0, 0, 1, 0x21, 2)
        val next = byteArrayOf(0, 0, 0, 1, 0x21, 3)
        queue.offer(config)
        queue.offer(VideoJob.Frame(idr))
        queue.offer(VideoJob.Frame(referenced))
        queue.offer(VideoJob.Frame(next))

        assertSame(config, queue.poll(0))
        assertArrayEquals(idr, (queue.poll(0) as VideoJob.Frame).nalus)
        assertArrayEquals(referenced, (queue.poll(0) as VideoJob.Frame).nalus)
        assertArrayEquals(next, (queue.poll(0) as VideoJob.Frame).nalus)
        assertNull(queue.poll(0))
    }

    @Test fun unknownCodecKeepsTheIdrAheadOfACollidingPSlice() {
        val queue = VideoDecodeQueue(maxFrames = 2, maxBytes = 1024 * 1024)
        val idr = byteArrayOf(0, 0, 0, 1, 0x65, 1)
        val referenced = byteArrayOf(0, 0, 0, 1, 0x21, 2)
        queue.offer(VideoJob.Frame(idr))
        queue.offer(VideoJob.Frame(referenced))
        queue.offer(VideoJob.Frame(referenced.copyOf()))
        assertArrayEquals(idr, (queue.poll(0) as VideoJob.Frame).nalus)
    }

    @Test fun hevcIrapStillAnchorsAnOverflowedQueue() {
        val queue = VideoDecodeQueue(maxFrames = 2, maxBytes = 1024 * 1024)
        val config = VideoJob.Config(VideoCodec.H265, byteArrayOf(1))
        val trail = byteArrayOf(0, 0, 0, 1, 0x02, 1)
        val irap = byteArrayOf(0, 0, 0, 1, (19 shl 1).toByte(), 1)
        queue.offer(config)
        queue.offer(VideoJob.Frame(trail))
        queue.offer(VideoJob.Frame(trail.copyOf()))
        queue.offer(VideoJob.Frame(irap))
        assertSame(config, queue.poll(0))
        assertArrayEquals(irap, (queue.poll(0) as VideoJob.Frame).nalus)
        assertNull(queue.poll(0))
    }

    @Test fun framesAfterAKeyframeStayQueuedWhenTheFrameBudgetIsFull() {
        val queue = VideoDecodeQueue(maxFrames = 2)
        val keyframe = byteArrayOf(0, 0, 0, 1, 0x65, 1)
        val first = byteArrayOf(0, 0, 0, 1, 0x41, 2)
        val second = byteArrayOf(0, 0, 0, 1, 0x41, 3)
        queue.offer(VideoJob.Frame(keyframe))
        queue.offer(VideoJob.Frame(first))
        queue.offer(VideoJob.Frame(second))

        assertArrayEquals(keyframe, (queue.poll(0) as VideoJob.Frame).nalus)
        assertArrayEquals(first, (queue.poll(0) as VideoJob.Frame).nalus)
        assertArrayEquals(second, (queue.poll(0) as VideoJob.Frame).nalus)
        assertNull(queue.poll(0))
    }

    @Test fun continuousGopCapsAtHardFrameLimitAndResyncsInsteadOfGrowingUnboundedly() {
        val queue = VideoDecodeQueue(maxFrames = 2, maxBytes = 1024 * 1024)
        val keyframe = byteArrayOf(0, 0, 0, 1, 0x65, 1)
        val p1 = byteArrayOf(0, 0, 0, 1, 0x41, 2)
        val p2 = byteArrayOf(0, 0, 0, 1, 0x41, 3)
        val p3 = byteArrayOf(0, 0, 0, 1, 0x41, 4)
        val p4 = byteArrayOf(0, 0, 0, 1, 0x41, 5)
        queue.offer(VideoJob.Frame(keyframe))
        queue.offer(VideoJob.Frame(p1))
        queue.offer(VideoJob.Frame(p2))
        queue.offer(VideoJob.Frame(p3))
        // 5th frame hits maxFrames * 2 == 4 -> clears stale GOP and signals Resync.
        queue.offer(VideoJob.Frame(p4))

        assertEquals(VideoJob.Resync, queue.poll(0))
        assertArrayEquals(p4, (queue.poll(0) as VideoJob.Frame).nalus)
        assertNull(queue.poll(0))
    }

    @Test fun trimmingToQueuedKeyframePreservesControlJobsAndAccounting() {
        val queue = VideoDecodeQueue(maxFrames = 2)
        val config = VideoJob.Config(VideoCodec.H264, byteArrayOf(1))
        val detach = VideoJob.DetachSurface(SurfaceDetachRequest(Any(), false))
        val keyframe = VideoJob.Frame(byteArrayOf(0, 0, 0, 1, 0x65, 1))
        val predicted = VideoJob.Frame(byteArrayOf(0, 0, 0, 1, 0x41, 2))
        queue.offer(config)
        queue.offer(VideoJob.Frame(byteArrayOf(1)))
        queue.offer(detach)
        queue.offer(keyframe)
        queue.offer(predicted)
        assertEquals(2, queue.pendingFrameCount())
        assertEquals(listOf(config, detach, keyframe, predicted), queue.drain())
        assertEquals(0, queue.pendingFrameCount())
    }

    @Test fun dequeueThenOverflowUsesOnlyPendingFrames() {
        val queue = VideoDecodeQueue(maxFrames = 2, maxBytes = 5)
        queue.offer(VideoJob.Frame(ByteArray(3)))
        assertEquals(3, (queue.poll(0) as VideoJob.Frame).nalus.size)
        queue.offer(VideoJob.Frame(ByteArray(3)))
        queue.offer(VideoJob.Frame(ByteArray(2)))
        assertEquals(3, (queue.poll(0) as VideoJob.Frame).nalus.size)
        assertEquals(2, (queue.poll(0) as VideoJob.Frame).nalus.size)
        assertNull(queue.poll(0))
    }

    @Test fun drainingResetsFrameAndByteBudgets() {
        val queue = VideoDecodeQueue(maxFrames = 1, maxBytes = 5)
        queue.offer(VideoJob.Frame(ByteArray(5)))
        assertEquals(1, queue.drain().size)
        queue.offer(VideoJob.Frame(ByteArray(5)))
        assertEquals(5, (queue.poll(0) as VideoJob.Frame).nalus.size)
        assertNull(queue.poll(0))
    }
    @Test fun waitingDecoderNeverBlocksFrameProducer() {
        val queue = VideoDecodeQueue()
        val waiting = java.util.concurrent.CountDownLatch(1)
        val worker = Thread {
            waiting.countDown()
            queue.poll(200)
        }
        worker.start()
        assertTrue(waiting.await(1, java.util.concurrent.TimeUnit.SECONDS))
        Thread.sleep(30)
        val started = System.nanoTime()
        queue.offer(VideoJob.Frame(byteArrayOf(7)))
        val offerMs = (System.nanoTime() - started) / 1_000_000
        worker.join(1000)
        assertFalse(worker.isAlive)
        assertTrue("queue offer should not wait for decoder's poll timeout: ${'$'}offerMs ms", offerMs < 100)
        // Worker may have consumed the frame on waking; accounting must still be valid.
        queue.offer(VideoJob.Frame(byteArrayOf(8)))
        queue.drain()
        queue.offer(VideoJob.Frame(byteArrayOf(9)))
        assertEquals(9.toByte(), (queue.poll(0) as VideoJob.Frame).nalus[0])
    }
    @Test fun fullOutputMustBeDrainedWhileRetryingTheSameInput() {
        var heldOutputs = 2
        var dequeues = 0
        val submitted = mutableListOf<Int>()
        for (frame in 1..3) {
            val index = VideoInputPump.acquire(
                running = { true },
                drain = { if (heldOutputs > 0) heldOutputs-- },
                dequeue = { dequeues++; if (heldOutputs > 0) -1 else 0 },
            )
            assertEquals(0, index)
            submitted.add(frame)
            heldOutputs = 2
        }
        assertEquals(listOf(1, 2, 3), submitted)
        assertEquals(6, dequeues)
    }

    @Test fun stalledDecoderHasFiniteWaitAndShutdownCancelsImmediately() {
        var time = 0L
        var attempts = 0
        assertEquals(-1, VideoInputPump.acquire(
            running = { true }, drain = {}, dequeue = { attempts++; -1 },
            nanoTime = { time.also { time += 10 } }, timeoutNs = 30,
        ))
        assertEquals(3, attempts)
        assertEquals(-1, VideoInputPump.acquire(running = { false }, drain = { fail() }, dequeue = { fail(); 0 }))
    }

    @Test fun negativeDequeueMinusTwoAndTransientIllegalStateRetryWithoutThrowing() {
        var time = 0L
        val sleeps = mutableListOf<Long>()
        val results = ArrayDeque(listOf(-2, -1, 4))
        val index = VideoInputPump.acquire(
            running = { true },
            drain = {},
            dequeue = { results.removeFirst() },
            nanoTime = { time.also { time += 1_000_000L } },
            timeoutNs = 50_000_000L,
            sleeper = { sleeps.add(it) },
        )
        assertEquals(4, index)
        assertEquals(listOf(2L, 2L), sleeps)

        // Transient IllegalStateException from KitKat native dequeueInputBuffer (-2) retries safely.
        var iseCalls = 0
        val recovered = VideoInputPump.acquire(
            running = { true },
            drain = {},
            dequeue = {
                iseCalls++
                if (iseCalls <= 2) throw IllegalStateException("MediaCodec.dequeueInputBuffer:-2")
                7
            },
            nanoTime = { time.also { time += 1_000_000L } },
            timeoutNs = 50_000_000L,
            sleeper = {},
        )
        assertEquals(7, recovered)
        assertEquals(3, iseCalls)

        // Bounded failure returns -1 instead of propagating IllegalStateException.
        val exhausted = VideoInputPump.acquire(
            running = { true },
            drain = {},
            dequeue = { throw IllegalStateException("MediaCodec.dequeueInputBuffer:-2") },
            nanoTime = { time.also { time += 1_000_000L } },
            timeoutNs = 50_000_000L,
            sleeper = {},
        )
        assertEquals(-1, exhausted)
    }
}
