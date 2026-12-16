package com.android.systemui.carplay.compat

import android.Manifest.permission.BLUETOOTH
import android.Manifest.permission.BLUETOOTH_ADMIN
import android.content.ContextWrapper
import android.content.pm.PackageManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class BluetoothCompatTest {
    private class PermissionContext : ContextWrapper(RuntimeEnvironment.getApplication()) {
        val grants = mutableSetOf<String>()
        var checks = 0

        override fun checkCallingOrSelfPermission(permission: String): Int {
            checks++
            return if (permission in grants) PackageManager.PERMISSION_GRANTED else PackageManager.PERMISSION_DENIED
        }
    }

    @Test
    @Config(sdk = [30])
    fun legacyDevicesUseManifestPermissions() {
        val context = PermissionContext()
        context.grants.addAll(listOf(BLUETOOTH, BLUETOOTH_ADMIN))
        assertTrue(BluetoothCompat.canConnect(context))
        assertTrue(BluetoothCompat.canScan(context))
        assertEquals(2, context.checks)
    }

    @Test
    @Config(sdk = [33])
    fun scanAndConnectAreIndependentAndRevocationTakesEffectImmediately() {
        val context = PermissionContext()
        context.grants.add(BLUETOOTH)
        assertTrue(BluetoothCompat.canConnect(context))
        assertFalse(BluetoothCompat.canScan(context))

        context.grants.remove(BLUETOOTH)
        context.grants.add(BLUETOOTH_ADMIN)
        assertTrue(BluetoothCompat.canScan(context))
        assertFalse(BluetoothCompat.canConnect(context))
        assertNull(BluetoothCompat.getAdapter(context))
        assertTrue(BluetoothCompat.getConnectedGattDevices(context).isEmpty())
    }
}
