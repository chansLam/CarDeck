package com.android.systemui.carplay.airplay

import org.junit.Assert.assertEquals
import org.junit.Test

class CarPlayDisplayScaleTest {
    @Test
    fun scalesHandshakeDisplayAtSupportedSteps() {
        val native = AirPlayDisplayConfig(widthPixels = 1080, heightPixels = 2160)

        val half = CarPlayDisplayScale.apply(native, 5)

        assertEquals(544, half.widthPixels)
        assertEquals(1088, half.heightPixels)
        assertEquals("0.5x", CarPlayDisplayScale.label(5))
    }

    @Test
    fun clampsScaleToTheUiRange() {
        assertEquals(3, CarPlayDisplayScale.sanitize(0))
        assertEquals(10, CarPlayDisplayScale.sanitize(20))
    }

    @Test
    fun alignsScaledDisplayDimensionsToMacroblockPixels() {
        val native = AirPlayDisplayConfig(widthPixels = 1920, heightPixels = 978)

        val scaled = CarPlayDisplayScale.apply(native, 7)

        assertEquals(1344, scaled.widthPixels)
        assertEquals(688, scaled.heightPixels)
        assertEquals(0, scaled.widthPixels % 16)
        assertEquals(0, scaled.heightPixels % 16)
    }

    @Test fun arbitraryPercentagesPreserveMacroblockAlignmentAndPhysicalSize() {
        val native = AirPlayDisplayConfig(widthPixels = 1920, heightPixels = 978)
        val scaled = CarPlayDisplayScale.applyPercent(native, 55)
        assertEquals(1056, scaled.widthPixels)
        assertEquals(544, scaled.heightPixels)
        assertEquals(0, scaled.widthPixels % 16)
        assertEquals(0, scaled.heightPixels % 16)
        assertEquals(native.widthPhysicalMm, scaled.widthPhysicalMm)
        assertEquals(native.heightPhysicalMm, scaled.heightPhysicalMm)
        assertEquals(CarPlayDisplayScale.apply(native, 6), CarPlayDisplayScale.applyPercent(native, 60))
    }

    @Test fun customPercentagesReachTheConfiguredMaximum() {
        val native = AirPlayDisplayConfig(widthPixels = 1920, heightPixels = 978)

        val widened = CarPlayDisplayScale.applyPercent(native, CarPlayDisplayScale.MAX_PERCENT)

        assertEquals(160, CarPlayDisplayScale.MAX_PERCENT)
        assertEquals(3072, widened.widthPixels)
        assertEquals(1568, widened.heightPixels)
        assertEquals(0, widened.widthPixels % 16)
        assertEquals(0, widened.heightPixels % 16)
        assertEquals(native.widthPhysicalMm, widened.widthPhysicalMm)
        assertEquals(widened, CarPlayDisplayScale.applyPercent(native, CarPlayDisplayScale.MAX_PERCENT + 60))
    }

}
