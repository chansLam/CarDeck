package com.android.systemui.carplay.host

import android.app.Service
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
class SwcKeyTestGuardServiceTest {

    @Test fun aRestartedGuardReleasesAndStopsWhenCarPlayIsGone() {
        val service = Robolectric.buildService(SwcKeyTestGuardService::class.java).create().get()
        val restart = service.onStartCommand(null, Service.START_FLAG_RETRY, 1)
        assertEquals(Service.START_NOT_STICKY, restart)
        assertTrue(shadowOf(service).isStoppedBySelf)
    }
}
