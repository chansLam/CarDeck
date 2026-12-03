package com.android.systemui.carplay

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.util.Log
import com.android.systemui.carplay.connect.ShellNetworkActions
import com.android.systemui.carplay.host.CarPlayBackgroundSession
import com.android.systemui.carplay.model.ManualHotspotValidation

object CarPlayCore {
    private const val TAG = "CarDeck"
    private const val LAUNCHER_PHONE_PREFS = "cardeck_phone"
    private const val LAUNCHER_PREF_ADDRESS = "phone_address"
    private const val LAUNCHER_PREF_NAME = "phone_name"

    @JvmStatic
    fun connect(context: Context, mode: CarPlayTransport.Mode) {
        connect(context, mode, null, null)
    }

    @JvmStatic
    fun connect(
        context: Context,
        mode: CarPlayTransport.Mode,
        phoneAddress: String?,
        phoneName: String?,
    ) {
        val app = context.applicationContext
        if (mode == CarPlayTransport.Mode.USB) {
            AirPlayPersistence.saveWirelessEnabled(app, false)
            AirPlayPersistence.saveConnectionMode(
                app,
                com.android.systemui.carplay.orchestration.CarPlayConnectionMode.WIRED,
            )
        } else {
            val tab = CarPlayTransport.homeTab(mode)
            if (tab != null) {
                ShellNetworkActions.saveHomeConnectionTab(app, tab)
            }
            AirPlayPersistence.saveConnectionMode(
                app,
                com.android.systemui.carplay.orchestration.CarPlayConnectionMode.WIRELESS,
            )
        }
        val intent = buildStartIntent(app, mode, phoneAddress, phoneName)
        app.startService(intent)
    }

    /**
     * Connects CarPlay using the single-source connection mode policy (`auto` / `wireless` / `wired`).
     * In `auto` mode, Bluetooth connected -> wireless (Wi-Fi + AP), otherwise wired USB.
     */
    @JvmStatic
    fun connectByPolicy(context: Context, connectionModeKey: String?) {
        val app = context.applicationContext
        val intent = Intent(app, CarPlayConnectService::class.java).apply {
            action = CarPlayConnectService.ACTION_START
            putExtra(CarPlayConnectService.EXTRA_USER_INITIATED, true)
            if (!connectionModeKey.isNullOrBlank()) {
                putExtra(CarPlayConnectService.EXTRA_CONNECTION_MODE, connectionModeKey)
            }
        }
        app.startService(intent)
    }

    /**
     * Applies a connection mode change (`auto` / `wireless` / `wired`) immediately without
     * restarting the process or leaving a half-connected session.
     */
    @JvmStatic
    fun switchConnectionMode(context: Context, connectionModeKey: String, immediate: Boolean) {
        val app = context.applicationContext
        val intent = Intent(app, CarPlayConnectService::class.java).apply {
            action = CarPlayConnectService.ACTION_SWITCH_CONNECTION_MODE
            putExtra(CarPlayConnectService.EXTRA_CONNECTION_MODE, connectionModeKey)
            putExtra(CarPlayConnectService.EXTRA_RECONNECT, immediate)
        }
        app.startService(intent)
    }

    @JvmStatic
    fun buildStartIntent(
        context: Context,
        mode: CarPlayTransport.Mode,
        phoneAddress: String? = null,
        phoneName: String? = null,
    ): Intent {
        val app = context.applicationContext
        val intent = Intent(app, CarPlayConnectService::class.java)
        intent.action = CarPlayConnectService.ACTION_START
        intent.putExtra(CarPlayConnectService.EXTRA_USER_INITIATED, true)
        intent.putExtra(CarPlayConnectService.EXTRA_MODE, CarPlayTransport.wireName(mode))
        intent.putExtra(
            CarPlayConnectService.EXTRA_P2P_CHANNEL,
            AirPlayPersistence.loadWifiP2pPreferredChannel(app),
        )
        val hotspotSsid = AirPlayPersistence.loadManualHotspotSsid(app)
        if (hotspotSsid.isNotBlank()) {
            intent.putExtra(CarPlayConnectService.EXTRA_HOTSPOT_SSID, hotspotSsid)
            intent.putExtra(
                CarPlayConnectService.EXTRA_HOTSPOT_PASS,
                AirPlayPersistence.loadManualHotspotPassphrase(app),
            )
            intent.putExtra(
                CarPlayConnectService.EXTRA_HOTSPOT_SECURITY,
                AirPlayPersistence.loadManualHotspotSecurity(app).name,
            )
        }
        val existingSsid = AirPlayPersistence.loadExistingWifiSsid(app)
        if (existingSsid.isNotBlank()) {
            intent.putExtra(CarPlayConnectService.EXTRA_EXISTING_WIFI_SSID, existingSsid)
            intent.putExtra(
                CarPlayConnectService.EXTRA_EXISTING_WIFI_PASS,
                AirPlayPersistence.loadExistingWifiPassphrase(app),
            )
        }
        val phonePrefs = runCatching {
            app.getSharedPreferences(LAUNCHER_PHONE_PREFS, Context.MODE_PRIVATE)
        }.getOrNull()
        val resolvedAddr = phoneAddress?.trim()?.takeIf { it.isNotEmpty() }
            ?: phonePrefs?.getString(LAUNCHER_PREF_ADDRESS, null)?.trim()?.takeIf { it.isNotEmpty() }
        val resolvedName = phoneName?.trim()?.takeIf { it.isNotEmpty() }
            ?: phonePrefs?.getString(LAUNCHER_PREF_NAME, null)?.trim()?.takeIf { it.isNotEmpty() }
            ?: resolvedAddr
        if (resolvedAddr != null) {
            intent.putExtra(CarPlayConnectService.EXTRA_PHONE_ADDRESS, resolvedAddr)
            if (resolvedName != null) {
                intent.putExtra(CarPlayConnectService.EXTRA_PHONE_NAME, resolvedName)
            }
        }
        return intent
    }

    @JvmStatic
    fun connectHotspot(context: Context, ssid: String, password: String) {
        val error = ManualHotspotValidation.error(ssid, password)
        if (error != null) throw IllegalArgumentException(error.message)
        val app = context.applicationContext
        AirPlayPersistence.saveManualHotspotSsid(app, ssid)
        AirPlayPersistence.saveManualHotspotPassphrase(app, password)
        AirPlayPersistence.saveManualHotspotSecurity(app, ManualHotspotValidation.securityFor(password))
        connect(app, CarPlayTransport.Mode.HOTSPOT)
    }

    @JvmStatic
    fun disconnect(context: Context) {
        val app = context.applicationContext
        val intent = Intent(app, CarPlayConnectService::class.java)
        intent.action = CarPlayConnectService.ACTION_DISCONNECT
        app.startService(intent)
    }

    @JvmStatic
    fun openHost(context: Context) {
        val app = context.applicationContext
        val intent = Intent(app, CarPlayConnectService::class.java)
        intent.action = CarPlayConnectService.ACTION_OPEN_HOST
        app.startService(intent)
    }

    @JvmStatic
    fun queryState(context: Context) {
        val app = context.applicationContext
        val intent = Intent(app, CarPlayConnectService::class.java)
        intent.action = CarPlayConnectService.ACTION_QUERY_STATE
        app.startService(intent)
    }

    @JvmStatic
    fun buildApplySettingsIntent(
        context: Context,
        widthMm: Int,
        scalePercent: Int,
        fps: Int,
        dockName: String,
        mediaChannel: Int,
        navChannel: Int,
        callChannel: Int,
        callEchoCancellation: Boolean,
        autoStartOnBoot: Boolean,
        smoothVideo: Boolean,
        reconnect: Boolean,
    ): Intent = buildApplySettingsIntent(
        context,
        widthMm,
        scalePercent,
        fps,
        dockName,
        mediaChannel,
        navChannel,
        callChannel,
        callEchoCancellation,
        autoStartOnBoot,
        smoothVideo,
        reconnect,
        null,
    )

    @JvmStatic
    fun buildApplySettingsIntent(
        context: Context,
        widthMm: Int,
        scalePercent: Int,
        fps: Int,
        dockName: String,
        mediaChannel: Int,
        navChannel: Int,
        callChannel: Int,
        callEchoCancellation: Boolean,
        autoStartOnBoot: Boolean,
        smoothVideo: Boolean,
        reconnect: Boolean,
        connectionMode: String?,
    ): Intent {
        val app = context.applicationContext
        return Intent(app, CarPlayConnectService::class.java).apply {
            action = CarPlayConnectService.ACTION_APPLY_SETTINGS
            putExtra(CarPlayConnectService.EXTRA_WIDTH_MM, widthMm)
            putExtra(CarPlayConnectService.EXTRA_SCALE_PERCENT, scalePercent)
            putExtra(CarPlayConnectService.EXTRA_FPS, fps)
            putExtra(CarPlayConnectService.EXTRA_DOCK, dockName)
            putExtra(CarPlayConnectService.EXTRA_MEDIA_CHANNEL, mediaChannel)
            putExtra(CarPlayConnectService.EXTRA_NAV_CHANNEL, navChannel)
            putExtra(CarPlayConnectService.EXTRA_CALL_CHANNEL, callChannel)
            putExtra(CarPlayConnectService.EXTRA_CALL_ECHO, callEchoCancellation)
            putExtra(CarPlayConnectService.EXTRA_AUTO_START, autoStartOnBoot)
            putExtra(CarPlayConnectService.EXTRA_SMOOTH_VIDEO, smoothVideo)
            putExtra(CarPlayConnectService.EXTRA_RECONNECT, reconnect)
            if (!connectionMode.isNullOrBlank()) {
                putExtra(CarPlayConnectService.EXTRA_CONNECTION_MODE, connectionMode)
            }
        }
    }

    @JvmStatic
    fun applySettings(
        context: Context,
        widthMm: Int,
        scalePercent: Int,
        fps: Int,
        dockName: String,
        mediaChannel: Int,
        navChannel: Int,
        callChannel: Int,
        callEchoCancellation: Boolean,
        autoStartOnBoot: Boolean,
        smoothVideo: Boolean,
        reconnect: Boolean,
    ) {
        applySettings(
            context,
            widthMm,
            scalePercent,
            fps,
            dockName,
            mediaChannel,
            navChannel,
            callChannel,
            callEchoCancellation,
            autoStartOnBoot,
            smoothVideo,
            reconnect,
            null,
        )
    }

    @JvmStatic
    fun applySettings(
        context: Context,
        widthMm: Int,
        scalePercent: Int,
        fps: Int,
        dockName: String,
        mediaChannel: Int,
        navChannel: Int,
        callChannel: Int,
        callEchoCancellation: Boolean,
        autoStartOnBoot: Boolean,
        smoothVideo: Boolean,
        reconnect: Boolean,
        connectionMode: String?,
    ) {
        val app = context.applicationContext
        app.startService(
            buildApplySettingsIntent(
                app,
                widthMm,
                scalePercent,
                fps,
                dockName,
                mediaChannel,
                navChannel,
                callChannel,
                callEchoCancellation,
                autoStartOnBoot,
                smoothVideo,
                reconnect,
                connectionMode,
            ),
        )
    }

    @JvmStatic
    @Suppress("UNUSED_PARAMETER")
    fun snapshot(context: Context): Bundle {
        val bundle = Bundle()
        bundle.putBoolean("ok", true)
        val connected = CarPlayBackgroundSession.hasSession()
        bundle.putString("state", if (connected) "connected" else "disconnected")
        return bundle
    }
}
