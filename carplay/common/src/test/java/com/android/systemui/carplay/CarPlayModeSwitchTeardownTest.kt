package com.android.systemui.carplay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class CarPlayModeSwitchTeardownTest {

    @Test
    fun awaitControllerClosedAsyncRunsOffCallerThreadAndCompletesWithoutTimeout() {
        val callerThread = Thread.currentThread()
        val awaitThread = AtomicReference<Thread>()
        val timedOut = AtomicBoolean(false)
        val done = CountDownLatch(1)

        CarPlayConnectService.awaitControllerClosedAsync(
            awaitClosed = { ms ->
                awaitThread.set(Thread.currentThread())
                assertEquals(250L, ms)
                true
            },
            timeoutMillis = 250L,
            onTimeout = { timedOut.set(true) },
            onDone = { done.countDown() },
        )

        assertTrue(done.await(2, TimeUnit.SECONDS))
        assertFalse(timedOut.get())
        assertTrue(awaitThread.get() !== callerThread)
    }

    @Test
    fun awaitControllerClosedAsyncReportsTimeoutAndStillCallsCompletion() {
        val timeoutHits = AtomicInteger(0)
        val done = CountDownLatch(1)

        CarPlayConnectService.awaitControllerClosedAsync(
            awaitClosed = { false },
            timeoutMillis = 50L,
            onTimeout = { timeoutHits.incrementAndGet() },
            onDone = { done.countDown() },
        )

        assertTrue(done.await(2, TimeUnit.SECONDS))
        assertEquals(1, timeoutHits.get())
    }

    @Test
    fun latestSwitchWaitsForBothReleases() {
        val gate = CarPlayConnectService.ModeReleases()
        val starts = mutableListOf<Int>()
        gate.begin()
        gate.afterRelease { starts.add(1) }
        gate.begin()
        gate.afterRelease { starts.add(2) }
        gate.finish()
        assertTrue(starts.isEmpty())
        gate.finish()
        assertEquals(listOf(2), starts)
        gate.afterRelease { starts.add(3) }
        assertEquals(listOf(2, 3), starts)
    }

    @Test
    fun modeSwitchTeardownTimeoutMatchesHostRestartScale() {
        assertEquals(4_000L, CarPlayConnectService.MODE_SWITCH_TEARDOWN_TIMEOUT_MILLIS)
    }
}
