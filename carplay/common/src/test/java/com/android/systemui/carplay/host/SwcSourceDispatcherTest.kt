package com.android.systemui.carplay.host

import com.android.systemui.carplay.airplay.CarPlayMediaButton
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SwcSourceDispatcherTest {
    private class FakeSink(var callActive: Boolean = false) : SwcSourceActionSink {
        val events = mutableListOf<String>()

        override fun sendMediaButton(button: Int) {
            events += "media:$button"
        }

        override fun sendMediaButtonState(button: Int) {
            events += "state:$button"
        }

        override fun answerCall() {
            events += "answer"
        }

        override fun endCall() {
            events += "end"
        }

        override fun cycleMapView() {
            events += "map"
        }

        override fun hasActiveCall(): Boolean = callActive
    }

    private class FakeScheduler {
        private data class Entry(var cancelled: Boolean = false, val task: () -> Unit)
        private val pending = ArrayDeque<Entry>()

        fun schedule(@Suppress("UNUSED_PARAMETER") delayMs: Long, task: () -> Unit): Runnable {
            val entry = Entry(task = task)
            pending.addLast(entry)
            return Runnable { entry.cancelled = true }
        }

        fun runNext(): Boolean {
            while (pending.isNotEmpty()) {
                val next = pending.removeFirst()
                if (!next.cancelled) {
                    next.task()
                    return true
                }
            }
            return false
        }

        fun hasPending(): Boolean = pending.any { !it.cancelled }
    }

    private fun key(token: String, state: HeadUnitKeyState) = HeadUnitKeyPress(
        token = token,
        pressed = state == HeadUnitKeyState.DOWN || state == HeadUnitKeyState.LONG_EVENT,
        state = state,
    )

    @Test fun `two rapid NEXT presses within one second skip two tracks`() {
        val sink = FakeSink()
        val scheduler = FakeScheduler()
        val dispatcher = SwcSourceDispatcher(sink, scheduler::schedule)

        // First press at t=100..180ms
        assertFalse(dispatcher.onKey(key("NEXT", HeadUnitKeyState.DOWN), 100L))
        assertTrue(dispatcher.onKey(key("NEXT", HeadUnitKeyState.UP), 180L))
        // Second press at t=300..380ms (well within 1s)
        assertFalse(dispatcher.onKey(key("NEXT", HeadUnitKeyState.DOWN), 300L))
        assertTrue(dispatcher.onKey(key("NEXT", HeadUnitKeyState.UP), 380L))

        assertEquals(
            listOf("media:${CarPlayMediaButton.NEXT}", "media:${CarPlayMediaButton.NEXT}"),
            sink.events,
        )
    }

    @Test fun `duplicate DOWN and UP broadcasts within repeat window are dropped`() {
        val sink = FakeSink()
        val scheduler = FakeScheduler()
        val dispatcher = SwcSourceDispatcher(sink, scheduler::schedule)

        dispatcher.onKey(key("PRE", HeadUnitKeyState.DOWN), 100L)
        dispatcher.onKey(key("PRE", HeadUnitKeyState.DOWN), 150L) // duplicate DOWN
        assertTrue(dispatcher.onKey(key("PRE", HeadUnitKeyState.UP), 200L))
        assertFalse(dispatcher.onKey(key("PRE", HeadUnitKeyState.UP), 250L)) // duplicate UP

        assertEquals(listOf("media:${CarPlayMediaButton.PREVIOUS}"), sink.events)
    }

    @Test fun `long press NEXT seeks repeatedly and stops on LONG_UP`() {
        val sink = FakeSink()
        val scheduler = FakeScheduler()
        val dispatcher = SwcSourceDispatcher(sink, scheduler::schedule)

        assertFalse(dispatcher.onKey(key("NEXT", HeadUnitKeyState.DOWN), 100L))
        assertTrue(dispatcher.onKey(key("NEXT", HeadUnitKeyState.LONG_EVENT), 600L))
        assertEquals(listOf("state:${CarPlayMediaButton.NEXT}"), sink.events)
        assertTrue(scheduler.hasPending())

        // Repeat ticks fire while held
        assertTrue(scheduler.runNext())
        assertTrue(scheduler.runNext())
        assertEquals(
            listOf(
                "state:${CarPlayMediaButton.NEXT}",
                "state:${CarPlayMediaButton.NEXT}",
                "state:${CarPlayMediaButton.NEXT}",
            ),
            sink.events,
        )

        // LONG_UP releases HID button and stops repeating
        assertTrue(dispatcher.onKey(key("NEXT", HeadUnitKeyState.LONG_UP), 1_600L))
        assertEquals("state:0", sink.events.last())
        assertFalse(scheduler.hasPending())
    }

    @Test fun `long press PRE seeks rewind and cancel stops seek cleanly`() {
        val sink = FakeSink()
        val scheduler = FakeScheduler()
        val dispatcher = SwcSourceDispatcher(sink, scheduler::schedule)

        dispatcher.onKey(key("PRE", HeadUnitKeyState.DOWN), 100L)
        assertTrue(dispatcher.onKey(key("PRE", HeadUnitKeyState.LONG_EVENT), 600L))
        assertEquals(listOf("state:${CarPlayMediaButton.PREVIOUS}"), sink.events)

        dispatcher.cancel()
        assertEquals(listOf("state:${CarPlayMediaButton.PREVIOUS}", "state:0"), sink.events)
        assertFalse(scheduler.hasPending())
    }

    @Test fun `TEL and HANDUP only fire when CarPlay has an active call`() {
        val sink = FakeSink(callActive = false)
        val scheduler = FakeScheduler()
        val dispatcher = SwcSourceDispatcher(sink, scheduler::schedule)

        // No active CarPlay call -> ignored (avoid double-firing with head unit BT call)
        assertFalse(dispatcher.onKey(key("TEL", HeadUnitKeyState.DOWN), 100L))
        assertFalse(dispatcher.onKey(key("TEL", HeadUnitKeyState.UP), 180L))
        assertFalse(dispatcher.onKey(key("HANDUP", HeadUnitKeyState.DOWN), 300L))
        assertFalse(dispatcher.onKey(key("HANDUP", HeadUnitKeyState.UP), 380L))
        assertTrue(sink.events.isEmpty())

        // CarPlay call active -> consumed
        sink.callActive = true
        dispatcher.onKey(key("TEL", HeadUnitKeyState.DOWN), 500L)
        assertTrue(dispatcher.onKey(key("TEL", HeadUnitKeyState.UP), 580L))
        dispatcher.onKey(key("HANDUP", HeadUnitKeyState.DOWN), 700L)
        assertTrue(dispatcher.onKey(key("HANDUP", HeadUnitKeyState.UP), 780L))
        assertEquals(listOf("answer", "end"), sink.events)
    }

    @Test fun `SRC triggers map view on short UP and head-unit-only keys are ignored`() {
        val sink = FakeSink()
        val scheduler = FakeScheduler()
        val dispatcher = SwcSourceDispatcher(sink, scheduler::schedule)

        // SRC short press -> UP triggers map view; LONG_EVENT ignored
        assertFalse(dispatcher.onKey(key("SRC", HeadUnitKeyState.DOWN), 100L))
        assertTrue(dispatcher.onKey(key("SRC", HeadUnitKeyState.UP), 180L))
        assertFalse(dispatcher.onKey(key("SRC", HeadUnitKeyState.LONG_EVENT), 800L))
        assertFalse(dispatcher.onKey(key("SRC", HeadUnitKeyState.LONG_UP), 1_200L))

        // VR / VOLUP / VOLDOWN / MUTE stay head-unit-only
        for (token in listOf("VR", "VOLUP", "VOLDOWN", "MUTE")) {
            assertFalse(dispatcher.onKey(key(token, HeadUnitKeyState.DOWN), 2_000L))
            assertFalse(dispatcher.onKey(key(token, HeadUnitKeyState.UP), 2_080L))
        }

        assertEquals(listOf("map"), sink.events)
    }
}
