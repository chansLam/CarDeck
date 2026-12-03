package com.android.systemui.carplay

import com.android.systemui.carplay.session.CarPlaySessionFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class CarPlayFpsAndSmoothPolicyTest {

    @Test
    fun imx6KitKatAutoDowngrades60FpsTo30AndDisablesSmoothVideo() {
        assertEquals(30, CarPlaySessionFactory.effectiveFps(60, sdkInt = 19))
        assertEquals(30, CarPlaySessionFactory.effectiveFps(30, sdkInt = 19))
        assertEquals(15, CarPlaySessionFactory.effectiveFps(15, sdkInt = 19))
        assertEquals(60, CarPlaySessionFactory.effectiveFps(60, sdkInt = 29))

        assertFalse(CarPlaySessionFactory.effectiveSmoothVideo(true, sdkInt = 19))
        assertTrue(CarPlaySessionFactory.effectiveSmoothVideo(true, sdkInt = 29))
    }

    @Test
    fun autoStartOnBootDefaultsFalseForOnDemandProcessPolicy() {
        val ctx = RuntimeEnvironment.getApplication()
        ctx.getSharedPreferences("airplay_prefs", android.content.Context.MODE_PRIVATE)
            .edit().clear().commit()
        assertFalse(AirPlayPersistence.loadAutoStartOnBoot(ctx))
    }
}
