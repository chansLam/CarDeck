package com.android.systemui.carplay

import android.content.Intent
import android.os.Binder
import android.os.IBinder
import android.view.View
import com.android.systemui.carplay.host.CarPlayLoadingLayer
import com.android.systemui.carplay.network.CarPlayWirelessService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

/**
 * Verifies Issue 8 under Robolectric:
 * 1) CarPlayLoadingLayer never falls back to a pure-black screen and provides actionable failure UI
 *    ("连接失败" + Retry / Back Home buttons).
 * 2) CarPlayWirelessService supports both LocalBinder (same-process) and Messenger IBinder
 *    (remote-process) without ClassCastException.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
@LooperMode(LooperMode.Mode.PAUSED)
class CarPlayLoadingLayerTest {

    @Test fun loadingLayerTransitionsBetweenLoadingAndFailurePanelWithActions() {
        val activity = Robolectric.buildActivity(CarPlayHostActivity::class.java).get()
        val layer = CarPlayLoadingLayer(activity)

        layer.showLoading("正在连接 CarPlay")
        assertEquals(View.GONE, layer.visibility)
        assertFalse(layer.isFailureVisible())
        assertEquals(View.GONE, layer.status.visibility)
        assertEquals("正在连接 CarPlay", layer.status.text.toString())

        var retried = false
        var backedHome = false
        layer.showFailure("等待视频首帧超时", onRetry = { retried = true }, onBackHome = { backedHome = true })
        assertEquals(View.VISIBLE, layer.visibility)
        assertTrue(layer.isFailureVisible())
        assertTrue(layer.status.text.toString().contains("等待视频首帧超时"))

        layer.getRetryButtonForTest().performClick()
        assertTrue("retry button must invoke onRetry callback", retried)

        layer.getBackHomeButtonForTest().performClick()
        assertTrue("back home button must invoke onBackHome callback", backedHome)
    }

    @Test fun liveFrameWithinGuardWindowSuppressesLoadingAndFailureOverlays() {
        val activity = Robolectric.buildActivity(CarPlayHostActivity::class.java).get()
        val layer = CarPlayLoadingLayer(activity)
        activity.loadingLayer = layer

        // Mark a decoded frame rendered right now (within 1.2s guard window)
        activity.lastRenderedFrameAtMs = android.os.SystemClock.uptimeMillis()

        // All three overlay entry points must immediately suppress/hide when a recent frame exists
        layer.showLoading("正在连接 CarPlay")
        activity.showVideoLoading()
        assertEquals(View.GONE, layer.visibility)

        layer.showFailure("连接失败", onRetry = {}, onBackHome = {})
        activity.showVideoFailure("NCM bulk-out failed")
        assertEquals(View.GONE, layer.visibility)
        assertFalse(layer.isFailureVisible())

        activity.scheduleFailureOverlayIfNoActiveSession("NCM bulk-out failed")
        assertEquals(View.GONE, layer.visibility)
        assertFalse(layer.isFailureVisible())
    }

    @Test fun wirelessServiceOnBindSupportsLocalBinderAndRemoteMessengerSafely() {
        val service = Robolectric.buildService(CarPlayWirelessService::class.java).create().get()
        val defaultBinder: IBinder = service.onBind(Intent())
        assertTrue("default bind returns LocalBinder", defaultBinder is CarPlayWirelessService.LocalBinder)
        assertEquals(service, (defaultBinder as CarPlayWirelessService.LocalBinder).service)

        val remoteBinder: IBinder = service.onBind(Intent(CarPlayWirelessService.ACTION_REMOTE_MESSENGER))
        assertNotNull(remoteBinder)
        assertNull("remote messenger binder must not cast to LocalBinder",
            remoteBinder as? CarPlayWirelessService.LocalBinder)

        val genericBinder: IBinder = Binder()
        assertNull(genericBinder as? CarPlayWirelessService.LocalBinder)
    }
}
