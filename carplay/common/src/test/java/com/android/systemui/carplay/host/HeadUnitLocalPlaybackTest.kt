package com.android.systemui.carplay.host

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HeadUnitLocalPlaybackTest {
    @Test fun `usb online and bluetooth music sources block the wheel`() {
        for (name in listOf(
            "MUSIC", "MUSIC_ONLINE", "MUSIC_FAVORITE", "USB", "USB_EXT", "MULTI_MEDIA",
            "BTAUDIO", "BT_AUDIO", "bluetooth",
        )) {
            assertTrue(name, HeadUnitLocalPlayback.isHeadUnitMusicSource(name))
        }
    }

    @Test fun `radio carplay and empty sources do not count as local music`() {
        for (name in listOf("TUNER", "RADIO", "CARLIFE", "AVOFF", "", null)) {
            assertFalse(name, HeadUnitLocalPlayback.isHeadUnitMusicSource(name))
        }
    }
}
