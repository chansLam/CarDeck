package com.android.systemui.carplay.orchestration

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.IBinder
import android.os.Parcel
import com.android.systemui.carplay.bluetooth.CarPlayBluetoothManager
import com.android.systemui.carplay.compat.BluetoothCompat
import com.android.systemui.carplay.util.AppLog

/**
 * Single source of truth for CarPlay connection mode selection and Bluetooth-driven auto transport.
 *
 * Modes:
 *  - [AUTO] (default): wireless when a phone is connected on the head unit's Bluetooth link,
 *    otherwise wired (USB iAP2).
 *  - [WIRELESS]: manual override — always wireless (ignores BT auto-switching).
 *  - [WIRED]: manual override — always wired USB (ignores BT auto-switching).
 */
enum class CarPlayConnectionMode(val key: String) {
    AUTO("auto"),
    WIRED("wired"),
    WIRELESS("wireless");

    companion object {
        @JvmStatic
        fun fromKey(raw: String?): CarPlayConnectionMode {
            val normalized = raw?.trim()?.lowercase() ?: return AUTO
            return when (normalized) {
                "wired", "usb" -> WIRED
                "wireless", "hotspot", "direct", "lan" -> WIRELESS
                "auto" -> AUTO
                else -> AUTO
            }
        }
    }
}

/**
 * Pure policy engine + head-unit Bluetooth link probe for CarPlay connection mode selection.
 */
object CarPlayConnectionPolicy {
    private const val TAG = "CARPLAY.mode"
    private const val BT_HOST_SERVICE = "coagent.bluetooth"
    private const val BT_HOST_DESCRIPTOR = "com.coagent.bluetooth.IBluetoothHostInterface"
    private const val BT_PHONE_DESCRIPTOR = "com.coagent.bluetooth.IBtPhone"
    private const val TX_BT_HOST_GET_CLIENT = IBinder.FIRST_CALL_TRANSACTION
    private const val TX_BT_GET_CONNECTED_DEVICE = IBinder.FIRST_CALL_TRANSACTION + 24
    private const val TX_BT_GET_HFP_STATUS = IBinder.FIRST_CALL_TRANSACTION + 38

    /**
     * Resolves the concrete transport from the configured [mode] and live Bluetooth link state.
     * Manual settings ([CarPlayConnectionMode.WIRELESS] / [CarPlayConnectionMode.WIRED]) always
     * take precedence over Bluetooth auto-detection.
     */
    @JvmStatic
    fun resolveTransport(
        mode: CarPlayConnectionMode,
        bluetoothPhoneConnected: Boolean,
    ): CarPlayTransport = when (mode) {
        CarPlayConnectionMode.WIRELESS -> CarPlayTransport.WIRELESS
        CarPlayConnectionMode.WIRED -> CarPlayTransport.WIRED
        CarPlayConnectionMode.AUTO ->
            if (bluetoothPhoneConnected) CarPlayTransport.WIRELESS else CarPlayTransport.WIRED
    }

    /**
     * Legacy config migration: older builds only stored a boolean `wireless_enabled` key with no
     * explicit `connection_mode`. Migrate any unmigrated config to [CarPlayConnectionMode.AUTO]
     * as required so Bluetooth auto-selection is enabled by default.
     */
    @JvmStatic
    fun migrateLegacyMode(storedModeKey: String?): CarPlayConnectionMode =
        if (storedModeKey.isNullOrBlank()) CarPlayConnectionMode.AUTO
        else CarPlayConnectionMode.fromKey(storedModeKey)

    /**
     * Computes whether a Bluetooth link state change requires switching transport immediately.
     * Returns the new target [CarPlayTransport] when a switch should happen, or `null` when
     * manual mode is active or the current transport already matches.
     */
    @JvmStatic
    fun targetTransportOnBluetoothChange(
        mode: CarPlayConnectionMode,
        bluetoothPhoneConnected: Boolean,
        currentTransport: CarPlayTransport?,
    ): CarPlayTransport? {
        if (mode != CarPlayConnectionMode.AUTO) return null
        val desired = resolveTransport(mode, bluetoothPhoneConnected)
        return if (desired != currentTransport) desired else null
    }

    /**
     * Decides whether CarPlay startup should automatically bring up the car SoftAP hotspot via
     * [com.android.systemui.carplay.network.CarHotspotEnable].
     *
     * Rules:
     *  - Explicit [CarPlayConnectionMode.WIRED] never opens SoftAP.
     *  - An active wired USB iPhone connection never opens SoftAP.
     *  - When mode is [CarPlayConnectionMode.WIRELESS] or ([CarPlayConnectionMode.AUTO] with no
     *    wired USB connection) and the wireless link mode is [WirelessHotspotMode.MANUAL] (热点),
     *    SoftAP is auto-enabled without waiting for a manual button press.
     */
    @JvmStatic
    fun shouldAutoEnableHotspot(
        connectionMode: CarPlayConnectionMode,
        hotspotMode: WirelessHotspotMode,
        hasWiredUsbConnection: Boolean,
    ): Boolean {
        if (connectionMode == CarPlayConnectionMode.WIRED) return false
        if (hasWiredUsbConnection) return false
        if (hotspotMode != WirelessHotspotMode.MANUAL) return false
        return connectionMode == CarPlayConnectionMode.WIRELESS ||
            connectionMode == CarPlayConnectionMode.AUTO
    }

    /**
     * Probes whether a phone is currently connected over Bluetooth on this head unit.
     * Checks:
     *  1. [CarPlayBluetoothManager] (`HybridBluetoothAdapter` = HSAE SDK + Android `isConnected()`).
     *  2. Android `BluetoothAdapter.getProfileConnectionState(HEADSET / A2DP)` (API 14+).
     *  3. OEM `coagent.bluetooth` binder (`getConnectedDevice` + `getHfpConnectStatus`), when present.
     */
    @JvmStatic
    // KitKat uses manifest BLUETOOTH and BLUETOOTH_ADMIN for these adapter calls.
    @android.annotation.SuppressLint("MissingPermission")
    fun isBluetoothPhoneConnected(context: Context): Boolean {
        val app = context.applicationContext
        // 1. Hybrid adapter (covers HSAE BluetoothService + standard Android bonded connected devices)
        val hybridConnected = runCatching {
            val hybrid = CarPlayBluetoothManager.get(app)
            hybrid.getConnectedDevice() != null || hybrid.getPairedDevices().any { it.isConnected }
        }.getOrDefault(false)
        if (hybridConnected) return true

        // 2. Standard Android profile connection states (HEADSET / A2DP)
        val profileConnected = runCatching {
            val adapter = BluetoothCompat.getAdapter(app) ?: return@runCatching false
            if (!adapter.isEnabled) return@runCatching false
            try {
                adapter.getProfileConnectionState(BluetoothProfile.HEADSET) == BluetoothAdapter.STATE_CONNECTED ||
                    adapter.getProfileConnectionState(BluetoothProfile.A2DP) == BluetoothAdapter.STATE_CONNECTED
            } catch (_: SecurityException) {
                false // Continue with the independent OEM probe.
            }
        }.getOrDefault(false)
        if (profileConnected) return true

        // 3. S311 OEM coagent.bluetooth binder probe (best-effort via ServiceManager reflection)
        return isCoagentBluetoothConnected()
    }

    /**
     * Returns the currently connected phone's Bluetooth address (if discoverable from the head unit),
     * or null when no phone is connected on the BT link.
     */
    @JvmStatic
    fun connectedPhoneAddress(context: Context): String? {
        val app = context.applicationContext
        return runCatching {
            CarPlayBluetoothManager.get(app).getConnectedDevice()?.address
                ?.takeIf { it.isNotBlank() && BluetoothAdapter.checkBluetoothAddress(it) }
        }.getOrNull()
    }

    private fun isCoagentBluetoothConnected(): Boolean = runCatching {
        val smClass = Class.forName("android.os.ServiceManager")
        val getService = smClass.getMethod("getService", String::class.java)
        val host = getService.invoke(null, BT_HOST_SERVICE) as? IBinder ?: return@runCatching false
        if (!host.isBinderAlive) return@runCatching false
        val phone: IBinder? = run {
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(BT_HOST_DESCRIPTOR)
                host.transact(TX_BT_HOST_GET_CLIENT, data, reply, 0)
                reply.readException()
                reply.readStrongBinder()
            } finally {
                reply.recycle()
                data.recycle()
            }
        }
        if (phone == null || !phone.isBinderAlive) return@runCatching false
        val present = run {
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(BT_PHONE_DESCRIPTOR)
                phone.transact(TX_BT_GET_CONNECTED_DEVICE, data, reply, 0)
                reply.readException()
                reply.readInt() != 0
            } finally {
                reply.recycle()
                data.recycle()
            }
        }
        if (!present) return@runCatching false
        val hfp = runCatching {
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(BT_PHONE_DESCRIPTOR)
                phone.transact(TX_BT_GET_HFP_STATUS, data, reply, 0)
                reply.readException()
                reply.readInt()
            } finally {
                reply.recycle()
                data.recycle()
            }
        }.getOrDefault(-1)
        hfp == 2 || hfp < 0
    }.onFailure {
        AppLog.d(TAG, "coagent.bluetooth probe skipped: ${it.javaClass.simpleName}")
    }.getOrDefault(false)
}
