package com.android.systemui.carplay.media

import android.media.AudioManager
import org.junit.Assert.assertEquals
import org.junit.Test

class AudioChannelMappingTest {
    @Test
    fun mobileCompatibleMappingMatchesTheOriginalRouting() {
        assertMapped(
            mode = AudioChannelMappingMode.MOBILE_COMPATIBLE,
            audioType = "telephony",
            payloadType = 100,
            channel = AudioChannel.PHONE,
            contentType = AudioContentType.SPEECH,
            streamType = AudioManager.STREAM_VOICE_CALL,
        )
        assertMapped(
            mode = AudioChannelMappingMode.MOBILE_COMPATIBLE,
            audioType = "speechRecognition",
            payloadType = 100,
            channel = AudioChannel.ASSISTANT,
            contentType = AudioContentType.SPEECH,
            streamType = AudioManager.STREAM_NOTIFICATION,
        )
        assertMapped(
            mode = AudioChannelMappingMode.MOBILE_COMPATIBLE,
            audioType = "media",
            payloadType = 100,
            channel = AudioChannel.MEDIA,
            contentType = AudioContentType.MUSIC,
        )
        listOf("default", "alert", "compatibility").forEach { audioType ->
            assertMapped(
                mode = AudioChannelMappingMode.MOBILE_COMPATIBLE,
                audioType = audioType,
                payloadType = 100,
                channel = AudioChannel.NAVIGATION,
                contentType = AudioContentType.SPEECH,
                streamType = AudioChannelMapper.DEFAULT_NAVIGATION_STREAM_TYPE,
            )
        }
    }

    @Test
    fun automotiveMappingUsesTheBusSpecificCarPlayTypes() {
        listOf("media", "compatibility").forEach { audioType ->
            assertMapped(
                mode = AudioChannelMappingMode.AUTOMOTIVE_BUS,
                audioType = audioType,
                payloadType = 100,
                channel = AudioChannel.MEDIA,
                contentType = AudioContentType.MUSIC,
            )
        }
        assertMapped(
            mode = AudioChannelMappingMode.AUTOMOTIVE_BUS,
            audioType = "telephony",
            payloadType = 100,
            channel = AudioChannel.PHONE,
            contentType = AudioContentType.SPEECH,
            streamType = AudioManager.STREAM_VOICE_CALL,
        )
        assertMapped(
            mode = AudioChannelMappingMode.AUTOMOTIVE_BUS,
            audioType = "speechRecognition",
            payloadType = 100,
            channel = AudioChannel.ASSISTANT,
            contentType = AudioContentType.SPEECH,
            streamType = AudioManager.STREAM_NOTIFICATION,
        )
        listOf("default", "alert").forEach { audioType ->
            assertMapped(
                mode = AudioChannelMappingMode.AUTOMOTIVE_BUS,
                audioType = audioType,
                payloadType = 100,
                channel = AudioChannel.NAVIGATION,
                contentType = AudioContentType.SPEECH,
                streamType = AudioChannelMapper.DEFAULT_NAVIGATION_STREAM_TYPE,
            )
        }
    }

    @Test
    fun unknownTypesKeepTheMainHighAudioFallback() {
        assertMapped(
            mode = AudioChannelMappingMode.MOBILE_COMPATIBLE,
            audioType = "unknown",
            payloadType = AudioChannelMapper.STREAM_TYPE_MAIN_HIGH_AUDIO,
            channel = AudioChannel.MEDIA,
            contentType = AudioContentType.MUSIC,
        )
        assertMapped(
            mode = AudioChannelMappingMode.AUTOMOTIVE_BUS,
            audioType = "unknown",
            payloadType = 100,
            channel = AudioChannel.NAVIGATION,
            contentType = AudioContentType.SPEECH,
            streamType = AudioChannelMapper.DEFAULT_NAVIGATION_STREAM_TYPE,
        )
    }

    @Test
    fun navigationStreamTypeIsOnlyAppliedToGuidanceChannels() {
        val custom = 7
        assertEquals(
            AudioChannelSelection(AudioChannel.NAVIGATION, AudioContentType.SPEECH, custom),
            AudioChannelMapper.map("alert", 100, AudioChannelMappingMode.MOBILE_COMPATIBLE, custom),
        )
        assertEquals(
            AudioChannelSelection(AudioChannel.NAVIGATION, AudioContentType.SPEECH, custom),
            AudioChannelMapper.map("default", 100, AudioChannelMappingMode.AUTOMOTIVE_BUS, custom),
        )
        assertEquals(
            AudioChannelSelection(AudioChannel.MEDIA, AudioContentType.MUSIC, AudioManager.STREAM_MUSIC),
            AudioChannelMapper.map("media", 100, AudioChannelMappingMode.AUTOMOTIVE_BUS, custom),
        )
    }

    @Test
    fun telephonyStreamFallbackTriggersOnZeroVolumeOrThreeSecondHeadStall() {
        val windowNs = 3_000_000_000L
        // Healthy STREAM_VOICE_CALL with moving head and non-zero volume -> no fallback
        assertEquals(
            null,
            TelephonyStreamFallbackPolicy.evaluate(
                streamType = AudioManager.STREAM_VOICE_CALL,
                voiceVolume = 5,
                headFrames = 1600L,
                initialHeadFrames = 0L,
                writtenFrames = 3200L,
                elapsedNs = 4_000_000_000L,
                stallWindowNs = windowNs,
            ),
        )
        // Zero voice volume -> immediate fallback
        assertEquals(
            "voice_volume_zero",
            TelephonyStreamFallbackPolicy.evaluate(
                streamType = AudioManager.STREAM_VOICE_CALL,
                voiceVolume = 0,
                headFrames = 0L,
                initialHeadFrames = 0L,
                writtenFrames = 480L,
                elapsedNs = 100_000_000L,
                stallWindowNs = windowNs,
            ),
        )
        // Stalled playback head for < 3s -> wait
        assertEquals(
            null,
            TelephonyStreamFallbackPolicy.evaluate(
                streamType = AudioManager.STREAM_VOICE_CALL,
                voiceVolume = 5,
                headFrames = 100L,
                initialHeadFrames = 100L,
                writtenFrames = 4800L,
                elapsedNs = 2_900_000_000L,
                stallWindowNs = windowNs,
            ),
        )
        // Stalled playback head for >= 3s -> fallback
        assertEquals(
            "head_stalled_3s",
            TelephonyStreamFallbackPolicy.evaluate(
                streamType = AudioManager.STREAM_VOICE_CALL,
                voiceVolume = 5,
                headFrames = 100L,
                initialHeadFrames = 100L,
                writtenFrames = 9600L,
                elapsedNs = 3_000_000_000L,
                stallWindowNs = windowNs,
            ),
        )
        // Target stream prefers user mediaChannel when configured, else STREAM_MUSIC
        assertEquals(AudioManager.STREAM_MUSIC, TelephonyStreamFallbackPolicy.targetStream(0))
        assertEquals(10, TelephonyStreamFallbackPolicy.targetStream(10))
    }

    private fun assertMapped(
        mode: AudioChannelMappingMode,
        audioType: String,
        payloadType: Int,
        channel: AudioChannel,
        contentType: AudioContentType,
        streamType: Int = AudioManager.STREAM_MUSIC,
    ) {
        assertEquals(
            AudioChannelSelection(channel, contentType, streamType),
            AudioChannelMapper.map(audioType, payloadType, mode),
        )
    }
}
