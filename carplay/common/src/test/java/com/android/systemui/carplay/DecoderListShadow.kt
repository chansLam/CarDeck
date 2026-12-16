package com.android.systemui.carplay

import android.media.MediaCodecList
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

/** Only JVM policy tests have a codec list with size and rate metadata. */
@Implements(DecoderCapabilities::class, isInAndroidSdk = false)
internal class DecoderListShadow {
    @Implementation fun hasVideoCapabilities() = true

    @Implementation fun decoders(mime: String): List<DecoderEntry> =
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { info ->
            !info.isEncoder && info.supportedTypes.any { it.equals(mime, true) }
        }.map { info ->
            DecoderEntry(info.name, info.isHardwareAccelerated, info.isSoftwareOnly) {
                info.getCapabilitiesForType(mime).videoCapabilities?.let { video ->
                    object : DecoderVideoCapabilities {
                        override val maxWidth = video.supportedWidths.upper
                        override val maxHeight = video.supportedHeights.upper
                        override fun isSizeSupported(width: Int, height: Int) = video.isSizeSupported(width, height)
                        override fun areSizeAndRateSupported(width: Int, height: Int, fps: Double) =
                            video.areSizeAndRateSupported(width, height, fps)
                        override fun describe() = "test decoder"
                    }
                }
            }
        }
}
