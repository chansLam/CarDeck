package com.android.systemui.carplay.host

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HeadUnitKeyEventsTest {
    @Test fun `coagent parses down up long event long up and legacy long`() {
        assertEquals(
            HeadUnitKeyPress("NEXT", pressed = true, state = HeadUnitKeyState.DOWN),
            press(HeadUnitKeyEvents.ACTION_KEY_CHANGED, strings = mapOf("Key_code" to "next", "Key_state" to "DOWN")),
        )
        assertEquals(
            HeadUnitKeyPress("VOLUP", pressed = true, state = HeadUnitKeyState.DOWN),
            press(HeadUnitKeyEvents.ACTION_KEY_CHANGED, strings = mapOf("Key_code" to "VOLUP", "Key_state" to "NONE")),
        )
        assertEquals(
            HeadUnitKeyPress("VOLUP", pressed = false, state = HeadUnitKeyState.UP),
            press(HeadUnitKeyEvents.ACTION_KEY_TEST, strings = mapOf("Key_code" to "VOLUP", "Key_state" to "UP")),
        )
        assertEquals(
            HeadUnitKeyPress("NEXT", pressed = true, state = HeadUnitKeyState.LONG_EVENT),
            press(HeadUnitKeyEvents.ACTION_KEY_CHANGED, strings = mapOf("Key_code" to "NEXT", "Key_state" to "LONG_EVENT")),
        )
        assertEquals(
            HeadUnitKeyPress("NEXT", pressed = false, state = HeadUnitKeyState.LONG_UP),
            press(HeadUnitKeyEvents.ACTION_KEY_CHANGED, strings = mapOf("Key_code" to "NEXT", "Key_state" to "LONG_UP")),
        )
        // Legacy firmware LONG is treated as release (UP).
        assertEquals(
            HeadUnitKeyPress("PRE", pressed = false, state = HeadUnitKeyState.UP),
            press(HeadUnitKeyEvents.ACTION_KEY_CHANGED, strings = mapOf("Key_code" to "PRE", "Key_state" to "LONG")),
        )
    }

    @Test fun `other wheel broadcasts become stable tokens`() {
        assertEquals(
            HeadUnitKeyPress("c3:23", pressed = true),
            press(
                "android.intent.action.C3_HARDKEY",
                ints = mapOf("android.intent.extra.c3_hardkey_keycode" to 23),
            ),
        )
        assertEquals(
            HeadUnitKeyPress("mcu:4", pressed = true),
            press(
                "com.okl.android.MCU_KEY_IND_ACTION",
                ints = mapOf("key_value" to 4),
                strings = mapOf("key_state" to "PRESS_DOWN"),
            ),
        )
        assertNull(press("android.intent.action.BOOT_COMPLETED"))
    }

    @Test fun `okl and adayo numeric one and two are releases`() {
        listOf(
            "com.okl.android.MCU_KEY_IND_ACTION",
            "com.adayo.android.MCU_KEY_IND_ACTION",
        ).forEach { action ->
            assertEquals(
                HeadUnitKeyPress("mcu:4", pressed = true),
                press(action, ints = mapOf("key_value" to 4, "key_state" to 0)),
            )
            assertEquals(
                HeadUnitKeyPress("mcu:4", pressed = false),
                press(action, ints = mapOf("key_value" to 4, "key_state" to 1)),
            )
            assertEquals(
                HeadUnitKeyPress("mcu:4", pressed = false),
                press(action, ints = mapOf("key_value" to 4, "key_state" to 2)),
            )
        }
    }

    @Test fun `spd keys are edge only pulses`() {
        assertEquals(
            HeadUnitKeyPress("spd:7", pressed = true, edgeOnly = true),
            press("com.spd.system.key", ints = mapOf("extra_key_value" to 7)),
        )
    }

    @Test fun `repeat gate deduplicates only same token and same state within window`() {
        val gate = SwcBroadcastRepeatGate(repeatWindowMillis = 300L)

        // Duplicate DOWN within 300ms is dropped.
        assertTrue(gate.allow("NEXT", HeadUnitKeyState.DOWN, 100L))
        assertFalse(gate.allow("NEXT", HeadUnitKeyState.DOWN, 250L))
        assertFalse(gate.allow("NEXT", HeadUnitKeyState.DOWN, 399L))
        assertTrue(gate.allow("NEXT", HeadUnitKeyState.DOWN, 400L))

        // Different state (DOWN -> UP -> DOWN -> UP) within 1 second is always allowed (rapid double press).
        gate.reset()
        assertTrue(gate.allow("NEXT", HeadUnitKeyState.DOWN, 100L))
        assertTrue(gate.allow("NEXT", HeadUnitKeyState.UP, 180L))
        assertTrue(gate.allow("NEXT", HeadUnitKeyState.DOWN, 260L))
        assertTrue(gate.allow("NEXT", HeadUnitKeyState.UP, 340L))

        // LONG_EVENT -> LONG_UP immediately allowed; duplicate LONG_EVENT in window dropped.
        gate.reset()
        assertTrue(gate.allow("NEXT", HeadUnitKeyState.DOWN, 100L))
        assertTrue(gate.allow("NEXT", HeadUnitKeyState.LONG_EVENT, 600L))
        assertFalse(gate.allow("NEXT", HeadUnitKeyState.LONG_EVENT, 750L))
        assertTrue(gate.allow("NEXT", HeadUnitKeyState.LONG_UP, 800L))
    }

    private fun press(
        action: String,
        strings: Map<String, String> = emptyMap(),
        ints: Map<String, Int> = emptyMap(),
    ): HeadUnitKeyPress? = HeadUnitKeyEvents.parseFields(
        action,
        { strings[it] },
        { name, default -> ints[name] ?: default },
    )
}
