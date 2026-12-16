package com.android.systemui.carplay.media

import android.media.MediaCodecList

internal object PlatformMediaCodec {
    @Suppress("DEPRECATION")
    fun softwareDecoderName(mime: String): String? =
        (0 until MediaCodecList.getCodecCount()).firstNotNullOfOrNull { index ->
            val info = MediaCodecList.getCodecInfoAt(index)
            info.name.takeIf {
                !info.isEncoder && it.startsWith("OMX.google.") && mime in info.supportedTypes
            }
        }
}
