package com.android.systemui.carplay

import android.content.Context
import android.content.Intent
import com.android.systemui.carplay.connect.ConnectBroadcasts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
class AirPlayPersistencePairingCapTest {
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("xcertplay_airplay", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun rejectsOversizedControllerIdAndCapsStoredPairingsTo32() {
        val oversizedId = "x".repeat(AirPlayPersistence.MAX_PAIRING_ID_LENGTH + 1)
        AirPlayPersistence.savePairing(context, oversizedId, ByteArray(32) { 0x11 })

        val loadedAfterOversized = AirPlayPersistence.loadPairings(context) { _, _ -> }
        assertNull(loadedAfterOversized.get(oversizedId))

        // Insert 40 valid pairings; only the newest 32 must remain.
        for (i in 1..40) {
            val id = "controller-$i"
            AirPlayPersistence.savePairing(context, id, ByteArray(32) { i.toByte() })
        }

        val store = AirPlayPersistence.loadPairings(context) { _, _ -> }
        for (i in 1..8) {
            assertNull("Expected oldest pairing controller-$i to be evicted", store.get("controller-$i"))
        }
        for (i in 9..40) {
            assertNotNull("Expected recent pairing controller-$i to be retained", store.get("controller-$i"))
        }
        val prefs = context.getSharedPreferences("xcertplay_airplay", Context.MODE_PRIVATE)
        val savedIds = prefs.getStringSet("pairing_ids", emptySet()).orEmpty()
        assertEquals(AirPlayPersistence.MAX_STORED_PAIRINGS, savedIds.size)
        assertNull(prefs.getString("pairing.controller-1", null))
    }

    @Test
    fun connectBroadcastsRestrictPackageAndRejectExternalSpoofing() {
        val connected = ConnectBroadcasts.connected(context)
        val failed = ConnectBroadcasts.failed(context, "err")
        val cancel = ConnectBroadcasts.cancel(context)
        val progress = ConnectBroadcasts.progress(context, "stage")

        for (intent in listOf(connected, failed, cancel, progress)) {
            assertEquals(context.packageName, intent.`package`)
            assertTrue(ConnectBroadcasts.isTrustedInternal(context, intent))
        }

        val spoofedNoToken = Intent(ConnectBroadcasts.ACTION_CONNECT_CANCEL).setPackage(context.packageName)
        assertFalse(ConnectBroadcasts.isTrustedInternal(context, spoofedNoToken))

        val spoofedWrongPkg = Intent(ConnectBroadcasts.ACTION_CONNECTED).setPackage("com.evil.app")
        assertFalse(ConnectBroadcasts.isTrustedInternal(context, spoofedWrongPkg))

        assertFalse(ConnectBroadcasts.isTrustedInternal(context, null))
    }
}
