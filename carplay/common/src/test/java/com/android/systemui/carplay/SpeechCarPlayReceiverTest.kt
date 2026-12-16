package com.android.systemui.carplay

import org.junit.Assert.assertEquals
import org.junit.Test
import com.android.systemui.carplay.SpeechCarPlayReceiver.Choice

class SpeechCarPlayReceiverTest {
    @Test fun voiceActionsRespectSessionState() {
        val open = "com.android.systemui.speech.OPEN_CARPLAY"
        val connect = "com.android.systemui.speech.CONNECT_CARPLAY"
        for (action in listOf(open, connect)) {
            assertEquals(Choice.SHOW, SpeechCarPlayReceiver.decide(action, false, true, true))
            assertEquals(Choice.BUSY, SpeechCarPlayReceiver.decide(action, false, true, false))
            assertEquals(Choice.BUSY, SpeechCarPlayReceiver.decide(action, true, true, true))
            assertEquals(Choice.BUSY, SpeechCarPlayReceiver.decide(action, true, false, false))
        }
        assertEquals(Choice.IDLE, SpeechCarPlayReceiver.decide(open, false, false, false))
        assertEquals(Choice.START, SpeechCarPlayReceiver.decide(connect, false, false, false))
        assertEquals(Choice.IGNORE, SpeechCarPlayReceiver.decide("disconnect", false, true, true))
        assertEquals(Choice.IGNORE, SpeechCarPlayReceiver.decide(null, false, false, false))
    }
}
