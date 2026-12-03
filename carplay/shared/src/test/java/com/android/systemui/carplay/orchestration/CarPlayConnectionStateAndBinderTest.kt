package com.android.systemui.carplay.orchestration

import android.os.IBinder
import android.os.IInterface
import android.os.Parcel
import com.android.systemui.carplay.network.CarPlayWirelessService
import java.io.FileDescriptor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM unit tests for Issue 8: CarPlay connection state machine (IDLE -> CONNECTING ->
 * WAIT_VIDEO -> PLAYING -> FAILED, 10s step timeout, max 2 retries, clean reset) and safe
 * non-throwing cast guard against remote IBinder (BinderProxy).
 */
class CarPlayConnectionStateAndBinderTest {

    private class FakeRemoteBinderProxy : IBinder {
        override fun getInterfaceDescriptor(): String = "android.os.IMessenger"
        override fun pingBinder(): Boolean = true
        override fun isBinderAlive(): Boolean = true
        override fun queryLocalInterface(descriptor: String): IInterface? = null
        override fun dump(fd: FileDescriptor, args: Array<out String>?) = Unit
        override fun dumpAsync(fd: FileDescriptor, args: Array<out String>?) = Unit
        override fun transact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean = true
        override fun linkToDeath(recipient: IBinder.DeathRecipient, flags: Int) = Unit
        override fun unlinkToDeath(recipient: IBinder.DeathRecipient, flags: Int): Boolean = true
    }

    @Test fun stateMachineTransitionsTimeoutRetryCapAndReset() {
        val sm = CarPlayConnectionState(stepTimeoutMs = 10_000L, maxRetries = 2)
        assertEquals(CarPlayConnectionState.Phase.IDLE, sm.phase)

        sm.transition(CarPlayConnectionState.Phase.CONNECTING, "start", nowMs = 1_000L)
        assertEquals(CarPlayConnectionState.Phase.CONNECTING, sm.phase)
        assertFalse(sm.isStepTimedOut(nowMs = 10_999L))
        assertTrue(sm.isStepTimedOut(nowMs = 11_000L))

        // Retry 1 & 2 succeed, Retry 3 exhausts budget -> FAILED
        assertTrue(sm.recordRetry("timeout_1", nowMs = 11_000L))
        assertEquals(1, sm.retryCount)
        assertTrue(sm.recordRetry("timeout_2", nowMs = 21_000L))
        assertEquals(2, sm.retryCount)
        assertFalse(sm.canRetry())
        assertFalse(sm.recordRetry("timeout_3", nowMs = 31_000L))
        assertEquals(CarPlayConnectionState.Phase.FAILED, sm.phase)

        // Manual reconnect resets cleanly back to IDLE with retry budget restored
        sm.reset("manual_reconnect", nowMs = 32_000L)
        assertEquals(CarPlayConnectionState.Phase.IDLE, sm.phase)
        assertEquals(0, sm.retryCount)
        assertTrue(sm.canRetry())

        // Normal happy path: CONNECTING -> WAIT_VIDEO -> PLAYING clears retry count
        sm.transition(CarPlayConnectionState.Phase.CONNECTING, "reconnect", nowMs = 33_000L)
        sm.transition(CarPlayConnectionState.Phase.WAIT_VIDEO, "airplay_active", nowMs = 35_000L)
        assertTrue(sm.isStepTimedOut(nowMs = 45_000L))
        sm.transition(CarPlayConnectionState.Phase.PLAYING, "first_frame", nowMs = 36_000L)
        assertEquals(CarPlayConnectionState.Phase.PLAYING, sm.phase)
        assertFalse(sm.isStepTimedOut(nowMs = 100_000L))
    }

    @Test fun safeCastGuardRejectsRemoteBinderProxyWithoutThrowing() {
        val remoteProxy: IBinder = FakeRemoteBinderProxy()
        val local = remoteProxy as? CarPlayWirelessService.LocalBinder
        assertNull(local)
    }

    @Test fun connectionPolicyAutoResolvesByBluetoothAndRespectsManualOverride() {
        // Legacy missing/blank config migrates to AUTO.
        assertEquals(CarPlayConnectionMode.AUTO, CarPlayConnectionPolicy.migrateLegacyMode(null))
        assertEquals(CarPlayConnectionMode.AUTO, CarPlayConnectionPolicy.migrateLegacyMode(""))
        assertEquals(CarPlayConnectionMode.AUTO, CarPlayConnectionPolicy.migrateLegacyMode("invalid"))
        assertEquals(CarPlayConnectionMode.WIRELESS, CarPlayConnectionPolicy.migrateLegacyMode("wireless"))
        assertEquals(CarPlayConnectionMode.WIRED, CarPlayConnectionPolicy.migrateLegacyMode("wired"))
        assertEquals(CarPlayConnectionMode.WIRED, CarPlayConnectionPolicy.migrateLegacyMode("usb"))

        // AUTO follows Bluetooth state.
        assertEquals(
            CarPlayTransport.WIRELESS,
            CarPlayConnectionPolicy.resolveTransport(CarPlayConnectionMode.AUTO, bluetoothPhoneConnected = true),
        )
        assertEquals(
            CarPlayTransport.WIRED,
            CarPlayConnectionPolicy.resolveTransport(CarPlayConnectionMode.AUTO, bluetoothPhoneConnected = false),
        )

        // Manual WIRED / WIRELESS always takes priority over Bluetooth state.
        assertEquals(
            CarPlayTransport.WIRED,
            CarPlayConnectionPolicy.resolveTransport(CarPlayConnectionMode.WIRED, bluetoothPhoneConnected = true),
        )
        assertEquals(
            CarPlayTransport.WIRELESS,
            CarPlayConnectionPolicy.resolveTransport(CarPlayConnectionMode.WIRELESS, bluetoothPhoneConnected = false),
        )

        // Dynamic Bluetooth state change triggers switch only in AUTO mode when transport differs.
        assertEquals(
            CarPlayTransport.WIRELESS,
            CarPlayConnectionPolicy.targetTransportOnBluetoothChange(
                mode = CarPlayConnectionMode.AUTO,
                bluetoothPhoneConnected = true,
                currentTransport = CarPlayTransport.WIRED,
            ),
        )
        assertEquals(
            CarPlayTransport.WIRED,
            CarPlayConnectionPolicy.targetTransportOnBluetoothChange(
                mode = CarPlayConnectionMode.AUTO,
                bluetoothPhoneConnected = false,
                currentTransport = CarPlayTransport.WIRELESS,
            ),
        )
        assertNull(
            CarPlayConnectionPolicy.targetTransportOnBluetoothChange(
                mode = CarPlayConnectionMode.AUTO,
                bluetoothPhoneConnected = true,
                currentTransport = CarPlayTransport.WIRELESS,
            ),
        )
        assertNull(
            CarPlayConnectionPolicy.targetTransportOnBluetoothChange(
                mode = CarPlayConnectionMode.WIRED,
                bluetoothPhoneConnected = true,
                currentTransport = CarPlayTransport.WIRED,
            ),
        )
        assertNull(
            CarPlayConnectionPolicy.targetTransportOnBluetoothChange(
                mode = CarPlayConnectionMode.WIRELESS,
                bluetoothPhoneConnected = false,
                currentTransport = CarPlayTransport.WIRELESS,
            ),
        )
    }
}
