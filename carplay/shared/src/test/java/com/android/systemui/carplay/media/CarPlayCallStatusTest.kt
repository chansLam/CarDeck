package com.android.systemui.carplay.media

import com.android.systemui.carplay.iap2.message.Iap2Messages
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CarPlayCallStatusTest {
    private fun callState(status: Int, uuid: String? = null) =
        Iap2Messages.buildRaw(CarPlayCallStatus.CALL_STATE_UPDATE) {
            u8(2, status)
            if (uuid != null) string(11, uuid)
        }

    @Test
    fun tracksRingingActiveAndDisconnectedLifecycle() {
        val tracker = CarPlayCallStatus()
        assertFalse(tracker.hasActiveCall)

        // Incoming call rings -> active
        assertEquals(true, tracker.accept(callState(CarPlayCallStatus.STATUS_RINGING, "call-1")))
        assertTrue(tracker.hasActiveCall)

        // Answered -> still active, no state flip
        assertNull(tracker.accept(callState(CarPlayCallStatus.STATUS_ACTIVE, "call-1")))
        assertTrue(tracker.hasActiveCall)

        // Disconnected -> inactive
        assertEquals(false, tracker.accept(callState(CarPlayCallStatus.STATUS_DISCONNECTED, "call-1")))
        assertFalse(tracker.hasActiveCall)
    }

    @Test
    fun tracksConcurrentCallsByUuid() {
        val tracker = CarPlayCallStatus()
        assertEquals(true, tracker.accept(callState(CarPlayCallStatus.STATUS_ACTIVE, "call-1")))
        assertNull(tracker.accept(callState(CarPlayCallStatus.STATUS_RINGING, "call-2")))
        assertTrue(tracker.hasActiveCall)

        // Ending one call leaves the other live.
        assertNull(tracker.accept(callState(CarPlayCallStatus.STATUS_DISCONNECTED, "call-1")))
        assertTrue(tracker.hasActiveCall)

        // Ending the remaining call clears active status.
        assertEquals(false, tracker.accept(callState(CarPlayCallStatus.STATUS_DISCONNECTING, "call-2")))
        assertFalse(tracker.hasActiveCall)
    }

    @Test
    fun ignoresUnrelatedFramesAndClearsOnSessionEnd() {
        val tracker = CarPlayCallStatus()
        assertNull(tracker.accept(Iap2Messages.buildRaw(0x5001) { u8(2, 4) }))
        assertFalse(tracker.hasActiveCall)

        // Missing UUID falls back to default slot.
        assertEquals(true, tracker.accept(callState(CarPlayCallStatus.STATUS_SENDING)))
        assertTrue(tracker.hasActiveCall)

        assertTrue(tracker.clear())
        assertFalse(tracker.hasActiveCall)
        assertFalse(tracker.clear())
    }
}
