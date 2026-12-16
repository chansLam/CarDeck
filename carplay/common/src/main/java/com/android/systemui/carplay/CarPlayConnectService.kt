package com.android.systemui.carplay

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import com.android.systemui.carplay.airplay.AirPlaySession
import com.android.systemui.carplay.airplay.AirPlaySessionListener
import com.android.systemui.carplay.SessionLogFile
import com.android.systemui.carplay.compat.realSdkInt
import com.android.systemui.carplay.connect.ConnectBroadcasts
import com.android.systemui.carplay.connect.ShellNetworkActions
import com.android.systemui.carplay.host.CarPlayBackgroundSession
import com.android.systemui.carplay.host.CarPlayRecoveryGate
import com.android.systemui.carplay.host.R
import com.android.systemui.carplay.network.WifiP2pChannels
import com.android.systemui.carplay.orchestration.CarPlayConnectionMode
import com.android.systemui.carplay.orchestration.CarPlayConnectionPolicy
import com.android.systemui.carplay.orchestration.CarPlayController
import com.android.systemui.carplay.orchestration.CarPlayTransport
import com.android.systemui.carplay.orchestration.ManualHotspotSecurity
import com.android.systemui.carplay.orchestration.WirelessHotspotMode
import com.android.systemui.carplay.util.AppLog
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * Drives the wireless CarPlay handshake in the background (replacing the old connect-only
 * CarPlayHostActivity path that flashed a black window on API 19 head units).
 *
 * Lifecycle:
 *  - DiPlayActivity starts us with [ACTION_START]; we build the controller stack, store it in
 *    [CarPlayBackgroundSession], and forward connection stage changes as DiPlay broadcasts.
 *  - On success (onSessionActive) we broadcast ACTION_CONNECTED and keep running: DiPlay then
 *    brings CarPlayHostActivity to the foreground, which adopts the already-connected controller
 *    via attachUi() and finally stops this service.
 *  - On failure or user cancel we tear the stack down, broadcast ACTION_CONNECT_FAILED and stop.
 *
 * The controller itself is process-global: we only ever hand it off — never rebuild it.
 */
class CarPlayConnectService : Service() {
    private val connectGeneration = AtomicInteger()
    private val modeReleases = ModeReleases()

    // Main-thread only. A later switch replaces the pending continuation, never the cleanup.
    internal class ModeReleases {
        private var pending = 0
        private var continuation: (() -> Unit)? = null
        val busy: Boolean get() = pending > 0

        fun begin() { pending++ }

        fun finish() {
            check(pending > 0)
            if (--pending == 0) {
                val next = continuation
                continuation = null
                next?.invoke()
            }
        }

        fun afterRelease(next: () -> Unit) {
            if (busy) continuation = next else next()
        }
    }

    @Volatile private var started = false
    @Volatile private var succeeded = false
    @Volatile private var foregrounded = false
    @Volatile private var userInitiatedConnect = false
    @Volatile private var lastStage: String? = null
    private var controller: com.android.systemui.carplay.orchestration.CarPlayController? = null
    /**
     * The headless sink built with [controller]. Owned by this service until the host adopts the
     * session; it holds decoder/audio worker threads and a hardware codec slot, so every path that
     * closes [controller] without a host adoption must close it too.
     */
    @Volatile private var sink: com.android.systemui.carplay.media.AndroidMediaSink? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var controlReceiver: BroadcastReceiver? = null
    private var connectLog: SessionLogFile? = null
    private var preserveSessionService = false
    private val waitingForParkedRelease = java.util.concurrent.atomic.AtomicBoolean(false)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        running = true
        controlReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                when (intent?.action) {
                    ConnectBroadcasts.ACTION_CONNECT_CANCEL, ACTION_CANCEL -> {
                        if (ConnectBroadcasts.isTrustedInternal(this@CarPlayConnectService, intent)) {
                            cancelConnect()
                        }
                    }
                    ACTION_FLUSH_LOGS -> {
                        if (intent.`package` == packageName) {
                            connectLog?.finishAfterFlush(goAsync())
                        }
                    }
                }
            }
        }
        runCatching {
            androidx.core.content.ContextCompat.registerReceiver(
                this,
                controlReceiver,
                IntentFilter().apply {
                    addAction(ConnectBroadcasts.ACTION_CONNECT_CANCEL)
                    addAction(ACTION_CANCEL)
                    addAction(ACTION_FLUSH_LOGS)
                },
                androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED,
            )
        }
        // The handshake (wired or wireless) happens before CarPlayHostActivity is created, so the
        // host's diplay.log does not exist yet. Keep our own connect.log so the controller's
        // debug lines (WIRED-CHAIN etc.) are still captured in the exported diagnostic report.
        connectLog = SessionLogFile(File(filesDir, "logs/connect.log"), "connect-prev").also {
            it.reset("DiPlay connect service log started ${System.currentTimeMillis()}")
            // Let the diagnostic exporter flush our pending lines before reading connect.log.
            if (ActiveSessionLog.current == null) ActiveSessionLog.current = it
        }
    }

    // Service types do not exist on KitKat.
    @android.annotation.SuppressLint("ForegroundServiceType")
    private fun enterForegroundAndWakeLock() {
        if (!foregrounded) {
            foregrounded = true
            startForeground(NOTIF_ID, buildNotification())
        }
        if (wakeLock == null) {
            runCatching {
                val pm = getSystemService(POWER_SERVICE) as PowerManager
                @Suppress("DEPRECATION")
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "diplay:carplay-connect")
                    .also { it.acquire(CONNECT_WAKELOCK_TIMEOUT_MILLIS) }
            }
        }
    }

    private fun stopIfIdle() {
        if (!started && !succeeded && !connecting && !waitingForParkedRelease.get()) {
            stopSelf()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_OPEN_HOST -> {
                handleOpenHost()
                return START_NOT_STICKY
            }
            ACTION_QUERY_STATE -> {
                handleQueryState()
                return START_NOT_STICKY
            }
            ACTION_APPLY_SETTINGS -> {
                val prevMode = AirPlayPersistence.loadConnectionMode(this)
                applySettingsExtras(this, intent)
                val newMode = AirPlayPersistence.loadConnectionMode(this)
                val modeChanged = intent.hasExtra(EXTRA_CONNECTION_MODE) && prevMode != newMode
                val reconnect = intent.getBooleanExtra(EXTRA_RECONNECT, false) || modeChanged
                if (modeChanged) {
                    applyConnectionModeSwitch(
                        newMode = newMode,
                        reason = "settings_change",
                        startIfIdle = intent.getBooleanExtra(EXTRA_RECONNECT, false),
                    )
                } else if (reconnect && (CarPlayBackgroundSession.hasSession() || connecting)) {
                    CarPlayRecoveryGate.userRequestedConnect()
                    userInitiatedConnect = true
                    enterForegroundAndWakeLock()
                    beginConnect(forceReplaceExisting = true)
                } else {
                    stopIfIdle()
                }
                return START_NOT_STICKY
            }
            ACTION_SWITCH_CONNECTION_MODE -> {
                val modeKey = intent.getStringExtra(EXTRA_CONNECTION_MODE)
                if (!modeKey.isNullOrBlank()) {
                    AirPlayPersistence.saveConnectionMode(this, CarPlayConnectionMode.fromKey(modeKey))
                }
                val targetMode = AirPlayPersistence.loadConnectionMode(this)
                val startIfIdle = intent.getBooleanExtra(EXTRA_RECONNECT, true)
                applyConnectionModeSwitch(
                    newMode = targetMode,
                    reason = intent.getStringExtra(EXTRA_SWITCH_REASON) ?: "mode_switch",
                    startIfIdle = startIfIdle,
                )
                return START_NOT_STICKY
            }
            ACTION_DISCONNECT -> {
                handleUserDisconnect()
                return START_NOT_STICKY
            }
            ACTION_CANCEL -> {
                preserveSessionService = false
                cancelConnect()
                return START_NOT_STICKY
            }
            ACTION_LINK_LOST -> {
                // Recovery owns DiPlaySessionService. Cancel this transport attempt without
                // stopping the watcher that must notice the next cable insertion.
                preserveSessionService = true
                cancelConnect()
                return START_NOT_STICKY
            }
            else -> {
                val userInitiated = intent?.getBooleanExtra(EXTRA_USER_INITIATED, false) == true
                if (userInitiated) {
                    CarPlayRecoveryGate.userRequestedConnect()
                }
                applyCrossProcessExtras(this, intent)
                if (CarPlayRecoveryGate.isSuppressed()) {
                    stopIfIdle()
                    return START_NOT_STICKY
                }
                userInitiatedConnect = userInitiated
                enterForegroundAndWakeLock()
                beginConnect(forceReplaceExisting = userInitiated)
            }
        }
        return START_NOT_STICKY
    }

    private fun handleOpenHost() {
        if (CarPlayBackgroundSession.hasSession() && CarPlayBackgroundSession.hasLiveController()) {
            runCatching {
                startActivity(
                    Intent(this, CarPlayHostActivity::class.java)
                        .addFlags(
                            Intent.FLAG_ACTIVITY_NEW_TASK or
                                Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                                Intent.FLAG_ACTIVITY_SINGLE_TOP,
                        ),
                )
            }.onFailure { AppLog.w(TAG, "openHost startActivity failed", it) }
        } else if (!connecting) {
            AppLog.i(TAG, "openHost skipped: no live session; notifying shell")
            runCatching { sendBroadcast(ConnectBroadcasts.cancel(this)) }
        }
        stopIfIdle()
    }

    /**
     * Immediately applies a connection mode / Bluetooth auto-switch without restarting the process
     * or leaving a half-connected session:
     *  - Switching to WIRELESS: stops any active wired session, enables Wi-Fi + AP/hotspot,
     *    and starts a fresh wireless handshake.
     *  - Switching to WIRED: stops any active wireless session, closes any CarPlay hotspot,
     *    and starts USB iAP2 connection.
     */
    private fun applyConnectionModeSwitch(
        newMode: CarPlayConnectionMode,
        reason: String,
        startIfIdle: Boolean,
    ) {
        val generation = connectGeneration.incrementAndGet()
        val activeOrConnecting = modeReleases.busy || CarPlayBackgroundSession.hasSession() || connecting || started
        val btConnected = if (newMode == CarPlayConnectionMode.AUTO) {
            CarPlayConnectionPolicy.isBluetoothPhoneConnected(this)
        } else {
            false
        }
        val targetTransport = CarPlayConnectionPolicy.resolveTransport(newMode, btConnected)
        val wantWireless = targetTransport == CarPlayTransport.WIRELESS
        AppLog.i(
            TAG,
            "CARPLAY.mode switch reason=$reason mode=${newMode.key} btConnected=$btConnected " +
                "target=$targetTransport activeOrConnecting=$activeOrConnecting startIfIdle=$startIfIdle",
        )
        AirPlayPersistence.saveWirelessEnabled(this, wantWireless)
        // Stop any in-flight connect on this service immediately so no half-connected state remains.
        if (started || connecting) {
            val current = controller
            if (current != null && !hostAdopted()) {
                CarPlayBackgroundSession.clear(current)
                runCatching { current.close() }
                val owned = takeSink()
                modeReleases.begin()
                awaitControllerClosedOffMainThread(current, "mode_switch:$reason") {
                    try {
                        releaseVideo(owned)
                    } finally {
                        Handler(Looper.getMainLooper()).post { modeReleases.finish() }
                    }
                }
            } else {
                // The host owns the sink now (or there was none); only forget our reference.
                takeSink()
            }
            controller = null
            started = false
            succeeded = false
            connecting = false
        }
        val shouldStart = activeOrConnecting || startIfIdle
        val proceedWithRadioAndConnect: () -> Unit = {
            if (!wantWireless) {
                // Wired target: always release any hotspot opened for CarPlay.
                releaseCarPlayHotspotAsync("switch_to_wired:$reason") {
                    Handler(Looper.getMainLooper()).post {
                        if (generation != connectGeneration.get()) return@post
                        if (shouldStart) {
                            CarPlayRecoveryGate.userRequestedConnect()
                            userInitiatedConnect = reason != "bt_auto_change"
                            enterForegroundAndWakeLock()
                            beginConnect(forceReplaceExisting = false)
                        } else {
                            stopIfIdle()
                        }
                    }
                }
            } else {
                if (shouldStart) {
                    CarPlayRecoveryGate.userRequestedConnect()
                    userInitiatedConnect = reason != "bt_auto_change"
                    enterForegroundAndWakeLock()
                    beginConnect(forceReplaceExisting = false)
                } else {
                    stopIfIdle()
                }
            }
        }

        if (CarPlayBackgroundSession.hasSession()) {
            modeReleases.begin()
            CarPlayBackgroundSession.stop {
                Handler(Looper.getMainLooper()).post { modeReleases.finish() }
            }
        }
        modeReleases.afterRelease {
            if (generation == connectGeneration.get()) proceedWithRadioAndConnect()
        }
    }

    private fun releaseVideo(owned: com.android.systemui.carplay.media.AndroidMediaSink?) {
        if (owned == null) return
        val released = runCatching {
            owned.close()
            owned.awaitVideoReleased(MODE_SWITCH_TEARDOWN_TIMEOUT_MILLIS)
        }.getOrDefault(false)
        if (!released) AppLog.w(TAG, "CARPLAY video release failed or timed out")
    }

    private fun awaitControllerClosedOffMainThread(
        controller: CarPlayController,
        reason: String,
        timeoutMillis: Long = MODE_SWITCH_TEARDOWN_TIMEOUT_MILLIS,
        onDone: () -> Unit,
    ) {
        awaitControllerClosedAsync(
            awaitClosed = { ms -> runCatching { controller.awaitClosed(ms) }.getOrDefault(false) },
            timeoutMillis = timeoutMillis,
            onTimeout = {
                AppLog.w(TAG, "CARPLAY.mode switch teardown=timeout reason=$reason timeoutMs=$timeoutMillis")
            },
            onDone = onDone,
        )
    }

    private fun releaseCarPlayHotspotAsync(reason: String, onDone: () -> Unit = {}) {
        val shouldClose = hotspotOpenedByCarPlay || ShellNetworkActions.isCarHotspotEnabled(this)
        if (!shouldClose) {
            onDone()
            return
        }
        Thread({
            if (hotspotOpenedByCarPlay || ShellNetworkActions.isCarHotspotEnabled(this)) {
                AppLog.i(TAG, "CARPLAY.mode releasing hotspot reason=$reason")
                ShellNetworkActions.closeCarHotspot(this)
                hotspotOpenedByCarPlay = false
            }
            onDone()
        }, "diplay-ap-release").apply { isDaemon = true }.start()
    }

    private fun handleQueryState() {
        when {
            connecting -> {
                val stage = lastStage ?: getString(R.string.getting_carplay_ready)
                runCatching { sendBroadcast(ConnectBroadcasts.progress(this, stage, queryOnly = true)) }
            }
            CarPlayBackgroundSession.hasSession() && CarPlayBackgroundSession.hasLiveController() -> {
                runCatching { sendBroadcast(ConnectBroadcasts.connected(this, queryOnly = true)) }
            }
            else -> {
                runCatching { sendBroadcast(ConnectBroadcasts.cancel(this, queryOnly = true)) }
            }
        }
        stopIfIdle()
    }

    private fun handleUserDisconnect() {
        CarPlayRecoveryGate.userRequestedDisconnect()
        preserveSessionService = false
        markIdle()
        lastStage = null
        val adopted = hostAdopted()
        if (!adopted) {
            teardown()
        } else {
            connectGeneration.incrementAndGet()
            controller = null
            takeSink() // adopted: the host closes it
            started = false
            succeeded = false
        }
        if (CarPlayBackgroundSession.hasSession()) {
            CarPlayBackgroundSession.stop {
                releaseCarPlayHotspotAsync("user_disconnect")
                runCatching { stopService(Intent(this, DiPlaySessionService::class.java)) }
                runCatching { sendBroadcast(ConnectBroadcasts.cancel(this)) }
                Handler(Looper.getMainLooper()).post {
                    if (foregrounded) {
                        foregrounded = false
                        @Suppress("DEPRECATION")
                        stopForeground(true)
                    }
                    stopSelf()
                }
            }
        } else {
            releaseCarPlayHotspotAsync("user_disconnect")
            runCatching { stopService(Intent(this, DiPlaySessionService::class.java)) }
            runCatching { sendBroadcast(ConnectBroadcasts.cancel(this)) }
            if (foregrounded) {
                foregrounded = false
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
            stopSelf()
        }
    }

    private fun beginConnect(forceReplaceExisting: Boolean = false) {
        if (started) return // idempotent: a connection attempt is already in flight
        // An active session already exists (e.g. DiPlay relaunched after a handoff); just tell DiPlay.
        // A restart can leave a stop action with no live controller (snapshot null); that is not a
        // reusable session, so fall through and build a real controller instead of broadcasting a
        // fake "connected" that leaves the shell with nothing to open.
        if (CarPlayBackgroundSession.hasSession() && CarPlayBackgroundSession.snapshot() != null) {
            if (!forceReplaceExisting) {
                succeeded = true
                connecting = false
                runCatching { sendBroadcast(ConnectBroadcasts.connected(this)) }
                stopSelf()
                return
            }
            // User explicitly tapped Connect while an older session was still parked/alive (e.g.
            // mode switch or fresh reconnect): close the previous session cleanly before starting.
            val generation = connectGeneration.get()
            connecting = true
            CarPlayBackgroundSession.stop {
                Handler(Looper.getMainLooper()).post {
                    if (generation != connectGeneration.get()) return@post
                    beginConnect(forceReplaceExisting = false)
                }
            }
            return
        }
        // A reused instance must not keep the link-lost exception into this new attempt.
        preserveSessionService = false
        if (CarPlayBackgroundSession.isReleasing()) {
            connecting = true
            waitForParkedRelease()
            return
        }
        started = true
        connecting = true
        if (realSdkInt() >= 23) {
            val missingPermission = listOf(
                android.Manifest.permission.RECORD_AUDIO,
                android.Manifest.permission.ACCESS_FINE_LOCATION,
            ).firstOrNull {
                checkPermission(it, android.os.Process.myPid(), android.os.Process.myUid()) !=
                    PackageManager.PERMISSION_GRANTED
            }
            if (missingPermission != null) {
                broadcastFailed(getString(R.string.could_not_start_carplay_return_to_diplay_and_check_app_per))
                teardown()
                stopSelf()
                return
            }
        }

        val connectionMode = AirPlayPersistence.loadConnectionMode(this)
        val hotspotMode = AirPlayPersistence.loadWirelessHotspotMode(this)
        val hasWiredUsb = hasWiredAppleUsbDevice()
        var resolvedTransport = AirPlayPersistence.resolveEffectiveTransport(this)
        if (resolvedTransport == CarPlayTransport.WIRED &&
            CarPlayConnectionPolicy.shouldAutoEnableHotspot(connectionMode, hotspotMode, hasWiredUsb)
        ) {
            // AUTO mode with no wired USB iPhone attached and user selected hotspot mode:
            // do not short-circuit to WIRED or wait for a manual button press.
            resolvedTransport = CarPlayTransport.WIRELESS
            AppLog.i(TAG, "HOTSPOT.auto promoting AUTO (no wired USB) to WIRELESS for manual hotspot")
        }
        val wirelessEnabled = resolvedTransport == CarPlayTransport.WIRELESS
        AirPlayPersistence.saveWirelessEnabled(this, wirelessEnabled)
        if (needsWifiRadioPreparation(wirelessEnabled, connectionMode, hotspotMode, hasWiredUsb)) {
            val generation = connectGeneration.get()
            val stage = getString(R.string.getting_carplay_ready)
            lastStage = stage
            runCatching { sendBroadcast(ConnectBroadcasts.progress(this, stage)) }
            Thread({
                prepareWifiRadioForConnect(wirelessEnabled, connectionMode, hotspotMode, hasWiredUsb)
                Handler(Looper.getMainLooper()).post {
                    if (generation != connectGeneration.get() || !started) return@post
                    buildAndStartController(generation)
                }
            }, "diplay-radio-prep").apply { isDaemon = true }.start()
            return
        }
        buildAndStartController(connectGeneration.get())
    }

    private fun hasWiredAppleUsbDevice(): Boolean = runCatching {
        val usb = getSystemService(Context.USB_SERVICE) as? android.hardware.usb.UsbManager
            ?: return@runCatching false
        usb.deviceList.values.any { it.vendorId == APPLE_USB_VENDOR_ID }
    }.getOrDefault(false)

    private fun needsWifiRadioPreparation(
        wirelessEnabled: Boolean,
        connectionMode: CarPlayConnectionMode,
        mode: WirelessHotspotMode,
        hasWiredUsb: Boolean,
    ): Boolean {
        val hotspotOn = ShellNetworkActions.isCarHotspotEnabled(this)
        if (!wirelessEnabled) {
            // Switching to wired while car hotspot is still up: close AP before USB connect.
            return hotspotOn && hotspotOpenedByCarPlay
        }
        if (CarPlayConnectionPolicy.shouldAutoEnableHotspot(connectionMode, mode, hasWiredUsb) ||
            mode == WirelessHotspotMode.MANUAL
        ) {
            return !hotspotOn
        }
        val wm = runCatching { applicationContext.getSystemService(WIFI_SERVICE) as? WifiManager }.getOrNull()
        val wifiOff = wm != null && !wm.isWifiEnabled
        return hotspotOn || wifiOff
    }

    private fun prepareWifiRadioForConnect(
        wirelessEnabled: Boolean,
        connectionMode: CarPlayConnectionMode,
        mode: WirelessHotspotMode,
        hasWiredUsb: Boolean,
    ) {
        if (!wirelessEnabled) {
            if (hotspotOpenedByCarPlay && ShellNetworkActions.isCarHotspotEnabled(this)) {
                AppLog.i(TAG, "closing CarPlay hotspot before wired USB connect")
                ShellNetworkActions.closeCarHotspot(this)
                hotspotOpenedByCarPlay = false
            }
            return
        }
        val autoHotspot = CarPlayConnectionPolicy.shouldAutoEnableHotspot(
            connectionMode,
            mode,
            hasWiredUsb,
        ) || mode == WirelessHotspotMode.MANUAL
        if (autoHotspot) {
            if (!ShellNetworkActions.isCarHotspotEnabled(this)) {
                AppLog.i(
                    TAG,
                    "enabling Wi-Fi + SoftAP hotspot before wireless CarPlay connect " +
                        "(mode=${connectionMode.key} hotspot=$mode wiredUsb=$hasWiredUsb)",
                )
                val res = ShellNetworkActions.openCarHotspotWithResult(
                    context = this,
                    source = "connect_service:${connectionMode.key}",
                )
                connectLog?.append(
                    "HOTSPOT.auto source=connect_service:${connectionMode.key} ok=${res.ok} reason=${res.diagnostic}",
                )
                if (res.ok) {
                    hotspotOpenedByCarPlay = true
                }
            }
            return
        }
        if (ShellNetworkActions.isCarHotspotEnabled(this)) {
            AppLog.i(TAG, "closing car hotspot before Wi-Fi connect")
            ShellNetworkActions.closeCarHotspot(this)
            hotspotOpenedByCarPlay = false
        }
        val wm = runCatching { applicationContext.getSystemService(WIFI_SERVICE) as? WifiManager }.getOrNull()
            ?: return
        if (!wm.isWifiEnabled) {
            AppLog.i(TAG, "enabling Wi-Fi before wireless connect")
            runCatching { wm.setWifiEnabled(true) }
            val deadline = System.nanoTime() + WIFI_ENABLE_WAIT_MILLIS * 1_000_000L
            while (!wm.isWifiEnabled && System.nanoTime() < deadline) {
                try {
                    Thread.sleep(100)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
        }
    }

    private fun buildAndStartController(generation: Int) {
        val built = runCatching {
            CarPlayConnectStack.build(
                ctx = this,
                listener = forwardingListener,
                onStage = { stage ->
                    lastStage = stage
                    runCatching {
                        sendBroadcast(ConnectBroadcasts.progress(this, stage))
                    }
                },
                onFailed = { message ->
                    broadcastFailed(message)
                    teardown()
                    stopSelf()
                },
            )
        }.getOrElse { error ->
            AppLog.w(TAG, "stack build failed", error)
            broadcastFailed(getString(R.string.could_not_start_carplay_return_to_diplay_and_check_app_per))
            teardown()
            stopSelf()
            return
        }

        controller = built.controller
        sink = built.sink
        val stored = CarPlayBackgroundSession.store(
            built.controller, built.sink,
            built.display.windowWidth, built.display.windowHeight,
            this, built.display,
        ) { completion ->
            // Invoked by CarPlayBackgroundSession.stop() before host adoption or on mode switch.
            // Close the controller and wait (off main thread, bounded) before signaling completion
            // so wired->wireless transitions cannot overlap old teardown with the new session.
            runCatching { built.controller.close() }
            CarPlayBackgroundSession.clear(built.controller)
            val ownedSink = takeSink(built.sink)
            awaitControllerClosedOffMainThread(
                controller = built.controller,
                reason = "connect_service_stop",
                onDone = {
                    try { releaseVideo(ownedSink) } finally { completion() }
                },
            )
        }
        if (!stored) {
            AppLog.i(TAG, "connect deferred; a parked session is still releasing")
            controller = null
            runCatching { built.controller.close() }
            closeSinkAfterController(built.controller, takeSink(built.sink), "connect_deferred")
            started = false
            if (CarPlayBackgroundSession.isReleasing()) {
                waitForParkedRelease()
            } else {
                broadcastFailed(getString(R.string.connection_failed))
                teardown()
                stopSelf()
            }
            return
        }

        // Identity install runs off the main thread and can still be in progress when the user
        // taps connect. Starting MFi before that rename finishes reports a missing directory.
        val launch = built.controller
        Thread({
            val authError = runCatching {
                DiPlayBootstrap.ensure(applicationContext, AirPlayPersistence.loadMfiTarget(applicationContext))
            }.exceptionOrNull()
            Handler(Looper.getMainLooper()).post {
                if (generation != connectGeneration.get() || controller !== launch) return@post
                if (authError != null) {
                    AppLog.e(TAG, "DATA CARPLAY.auth service=not-ready reason="
                            + authError.javaClass.simpleName + ": " + authError.message, authError)
                    broadcastFailed(getString(R.string.setup_error_auth))
                    teardown()
                    stopSelf()
                    return@post
                }
                try {
                    launch.start()
                } catch (error: RuntimeException) {
                    AppLog.w(TAG, "controller start failed", error)
                    broadcastFailed(getString(R.string.could_not_start_carplay_return_to_diplay_and_check_app_per))
                    teardown()
                    stopSelf()
                }
            }
        }, "diplay-mfi-ready").apply { isDaemon = true }.start()
    }

    /**
     * The previous parked controller can still own USB after its snapshot is gone. Starting
     * another stack in that window fails the new attempt and can wedge the bus. Wait, then
     * retry this connect instead of building a second controller.
     */
    private fun waitForParkedRelease() {
        if (!waitingForParkedRelease.compareAndSet(false, true)) return
        val generation = connectGeneration.get()
        Thread({
            val deadline = System.nanoTime() + PARKED_RELEASE_WAIT_MILLIS * 1_000_000L
            while (
                CarPlayBackgroundSession.isReleasing() &&
                System.nanoTime() < deadline &&
                generation == connectGeneration.get()
            ) {
                try {
                    Thread.sleep(50)
                } catch (_: InterruptedException) {
                    break
                }
            }
            val released = !CarPlayBackgroundSession.isReleasing()
            Handler(Looper.getMainLooper()).post {
                waitingForParkedRelease.set(false)
                if (generation != connectGeneration.get()) return@post
                if (!released) {
                    broadcastFailed(getString(R.string.connection_failed))
                    teardown()
                    stopSelf()
                    return@post
                }
                beginConnect()
            }
        }, "diplay-wait-parked-release").apply { isDaemon = true }.start()
    }

    private val forwardingListener = object : AirPlaySessionListener {
        override fun onSessionActive(session: AirPlaySession) {
            // Worker thread. Never touch views here — broadcasts only.
            if (succeeded) return
            succeeded = true
            connecting = false
            // The shell status reads this flag. The host adopts an already-active session and does
            // not get another onSessionActive, so leaving it false kept the pill on「连接中」.
            CarPlayBackgroundSession.active = true
            runCatching { startService(Intent(this@CarPlayConnectService, DiPlaySessionService::class.java)) }
            runCatching { sendBroadcast(ConnectBroadcasts.connected(this@CarPlayConnectService)) }
            // Launch the host directly from :carplay when user-initiated or auto-connect is on.
            // This closes the first-connect race where DiPlaySessionService has not registered its
            // receiver yet, and also works when PhoneCard is detached (e.g. USB plug-in from maps).
            if (!CarPlayRecoveryGate.isSuppressed() &&
                (userInitiatedConnect || DiPlayPreferences.autoConnect(this@CarPlayConnectService))
            ) {
                runCatching {
                    startActivity(
                        Intent(this@CarPlayConnectService, CarPlayHostActivity::class.java)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    )
                }.onFailure { AppLog.w(TAG, "auto openHost on session active failed", it) }
            }
            // Keep running: the host adopts the controller next and stops us with stopService().
        }

        override fun onSessionEnded(session: AirPlaySession) {
            // Only fatal for us if it happens before the handshake completed (once the host adopts,
            // its own listener receives these events).
            if (!succeeded) {
                broadcastFailed(getString(R.string.connection_failed))
                teardown()
                stopSelf()
            }
        }

        override fun onTransportError(message: String) {
            if (!succeeded) {
                broadcastFailed(CarPlayConnectText.friendlyStage(this@CarPlayConnectService, message))
                teardown()
                stopSelf()
            }
        }

        override fun onDebugLog(message: String) {
            AppLog.i(TAG, message)
            connectLog?.append(message)
        }
    }

    /** True once the host Activity stored this controller and replaced us as owner. */
    private fun hostAdopted(): Boolean {
        val current = controller ?: return false
        val snap = CarPlayBackgroundSession.snapshot() ?: return false
        return snap.controller === current && !CarPlayBackgroundSession.isOwner(this)
    }

    private fun cancelConnect() {
        // Handshake success is not adoption. Cancel before the host takes the session
        // must still close the wireless stack. After adoption, leave the live session.
        if (hostAdopted()) {
            if (foregrounded) {
                foregrounded = false
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
            stopSelf()
            return
        }
        teardown()
        if (foregrounded) {
            foregrounded = false
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        stopSelf()
    }

    private fun teardown() {
        connectGeneration.incrementAndGet()
        val current = controller
        val ownedSink = takeSink()
        if (current != null) {
            CarPlayBackgroundSession.clear(current)
            runCatching { current.close() }
            closeSinkAfterController(current, ownedSink, "teardown")
        }
        controller = null
        // Allow a fresh startConnectFlow to begin after a cancel/failure.
        started = false
        succeeded = false
        lastStage = null
        if (!preserveSessionService) {
            runCatching { stopService(Intent(this, DiPlaySessionService::class.java)) }
        }
    }

    /** Detaches the service-owned sink; with [expected], only when it is still that instance. */
    @Synchronized
    private fun takeSink(
        expected: com.android.systemui.carplay.media.AndroidMediaSink? = null,
    ): com.android.systemui.carplay.media.AndroidMediaSink? {
        val current = sink ?: return null
        if (expected != null && current !== expected) return null
        sink = null
        return current
    }

    /**
     * Closes [owned] once [closing] has finished (bounded, off the main thread) so the controller
     * cannot feed frames into a released decoder. Releases the sink's workers and codec slot.
     */
    private fun closeSinkAfterController(
        closing: com.android.systemui.carplay.orchestration.CarPlayController,
        owned: com.android.systemui.carplay.media.AndroidMediaSink?,
        reason: String,
    ) {
        if (owned == null) return
        awaitControllerClosedOffMainThread(
            controller = closing,
            reason = reason,
            onDone = { runCatching { owned.close() } },
        )
    }

    private fun broadcastFailed(message: String) {
        // 必须在广播前清掉 connecting：否则 DiPlay 收到失败、刷新主页时仍读到 true，
        // 会一直停在「连接中 / 正在连接 iPhone…」（onDestroy 清标志太晚，且主页不会再刷）。
        markIdle()
        runCatching { sendBroadcast(ConnectBroadcasts.failed(this, message)) }
    }

    @Suppress("DEPRECATION")
    private fun buildNotification(): Notification {
        val contentIntent = PendingIntent.getActivity(
            this, 0, Intent(this, CarPlayHostActivity::class.java), PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val cancelIntent = PendingIntent.getService(
            this, 2,
            Intent(this, CarPlayConnectService::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val builder = Notification.Builder(this)
        return builder
            .setSmallIcon(R.drawable.ic_carplay)
            .setContentTitle(getString(R.string.connecting_to_your_iphone))
            .setContentText(getString(R.string.connecting_carplay_please_wait))
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .addAction(0, getString(android.R.string.cancel), cancelIntent)
            .build()
    }

    override fun onDestroy() {
        // stopService after the host adopts must not close the live controller.
        // A cancel or a service death before adoption still tears the wireless stack down.
        if (!hostAdopted()) teardown()
        try { controlReceiver?.let { unregisterReceiver(it) } } catch (t: Exception) { AppLog.w(TAG, "unregister control receiver failed", t) }
        controlReceiver = null
        runCatching { wakeLock?.let { if (it.isHeld) it.release() } }
        wakeLock = null
        connectLog?.close()
        if (ActiveSessionLog.current === connectLog) ActiveSessionLog.current = null
        connectLog = null
        connecting = false
        running = false
        started = false
        foregrounded = false
        lastStage = null
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "com.android.systemui.carplay.CONNECT_START"
        const val ACTION_CANCEL = "com.android.systemui.carplay.CONNECT_CANCEL_SERVICE"
        const val ACTION_DISCONNECT = "com.android.systemui.carplay.CONNECT_DISCONNECT"
        const val ACTION_OPEN_HOST = "com.android.systemui.carplay.OPEN_HOST"
        const val ACTION_QUERY_STATE = "com.android.systemui.carplay.QUERY_STATE"
        const val ACTION_APPLY_SETTINGS = "com.android.systemui.carplay.APPLY_SETTINGS"
        const val ACTION_SWITCH_CONNECTION_MODE = "com.android.systemui.carplay.SWITCH_CONNECTION_MODE"
        const val ACTION_LINK_LOST = "com.android.systemui.carplay.CONNECT_LINK_LOST"
        const val ACTION_FLUSH_LOGS = "com.android.systemui.carplay.FLUSH_LOGS"

        const val EXTRA_USER_INITIATED = "user_initiated"
        const val EXTRA_MODE = "mode"
        const val EXTRA_CONNECTION_MODE = "connection_mode"
        const val EXTRA_SWITCH_REASON = "switch_reason"
        const val EXTRA_HOTSPOT_SSID = "hotspot_ssid"
        const val EXTRA_HOTSPOT_PASS = "hotspot_pass"
        const val EXTRA_HOTSPOT_SECURITY = "hotspot_security"
        const val EXTRA_P2P_CHANNEL = "p2p_channel"
        const val EXTRA_EXISTING_WIFI_SSID = "existing_wifi_ssid"
        const val EXTRA_EXISTING_WIFI_PASS = "existing_wifi_pass"
        const val EXTRA_PHONE_ADDRESS = "phone_address"
        const val EXTRA_PHONE_NAME = "phone_name"

        const val EXTRA_WIDTH_MM = "width_mm"
        const val EXTRA_SCALE_PERCENT = "scale_percent"
        const val EXTRA_FPS = "fps"
        const val EXTRA_DOCK = "dock"
        const val EXTRA_MEDIA_CHANNEL = "media_channel"
        const val EXTRA_NAV_CHANNEL = "nav_channel"
        const val EXTRA_CALL_CHANNEL = "call_channel"
        const val EXTRA_CALL_ECHO = "call_echo"
        const val EXTRA_AUTO_START = "auto_start"
        const val EXTRA_SMOOTH_VIDEO = "smooth_video"
        const val EXTRA_RECONNECT = "reconnect"

        private const val PARKED_RELEASE_WAIT_MILLIS = 5_000L
        internal const val MODE_SWITCH_TEARDOWN_TIMEOUT_MILLIS = 4_000L
        private const val WIFI_ENABLE_WAIT_MILLIS = 2_500L
        private const val APPLE_USB_VENDOR_ID = 0x05AC

        /**
         * Waits for a controller's asynchronous teardown on a daemon thread so the main thread
         * never blocks. Always invokes [onDone], even when [awaitClosed] times out.
         */
        internal fun awaitControllerClosedAsync(
            awaitClosed: (Long) -> Boolean,
            timeoutMillis: Long = MODE_SWITCH_TEARDOWN_TIMEOUT_MILLIS,
            onTimeout: () -> Unit,
            onDone: () -> Unit,
        ) {
            Thread({
                val completed = runCatching { awaitClosed(timeoutMillis) }.getOrDefault(false)
                if (!completed) {
                    runCatching { onTimeout() }
                }
                runCatching { onDone() }
            }, "diplay-teardown-await").apply { isDaemon = true }.start()
        }

        /**
         * Sync connection parameters passed from another process (e.g. `:launcher`) into this
         * `:carplay` process's SharedPreferences cache before building [CarPlayConnectStack].
         */
        @JvmStatic
        fun applyCrossProcessExtras(context: Context, intent: Intent?) {
            if (intent == null) return
            val mode = intent.getStringExtra(EXTRA_MODE)
            if (mode != null) {
                when (mode) {
                    "usb" -> {
                        AirPlayPersistence.saveWirelessEnabled(context, false)
                        AirPlayPersistence.saveConnectionMode(context, CarPlayConnectionMode.WIRED)
                    }
                    "direct", "hotspot", "lan" -> {
                        ShellNetworkActions.saveHomeConnectionTab(context, mode)
                        AirPlayPersistence.saveConnectionMode(context, CarPlayConnectionMode.WIRELESS)
                    }
                }
            }
            if (intent.hasExtra(EXTRA_P2P_CHANNEL)) {
                val ch = intent.getIntExtra(EXTRA_P2P_CHANNEL, WifiP2pChannels.AUTO)
                if (WifiP2pChannels.isValid(ch)) {
                    AirPlayPersistence.saveWifiP2pPreferredChannel(context, ch)
                }
            }
            val hotspotSsid = intent.getStringExtra(EXTRA_HOTSPOT_SSID)
            if (!hotspotSsid.isNullOrBlank()) {
                AirPlayPersistence.saveManualHotspotSsid(context, hotspotSsid)
                val hotspotPass = intent.getStringExtra(EXTRA_HOTSPOT_PASS) ?: ""
                AirPlayPersistence.saveManualHotspotPassphrase(context, hotspotPass)
                val secName = intent.getStringExtra(EXTRA_HOTSPOT_SECURITY)
                val security = ManualHotspotSecurity.entries.firstOrNull { it.name == secName }
                    ?: if (hotspotPass.isEmpty()) ManualHotspotSecurity.OPEN else ManualHotspotSecurity.WPA2
                AirPlayPersistence.saveManualHotspotSecurity(context, security)
            }
            val existingSsid = intent.getStringExtra(EXTRA_EXISTING_WIFI_SSID)
            if (!existingSsid.isNullOrBlank()) {
                val existingPass = intent.getStringExtra(EXTRA_EXISTING_WIFI_PASS) ?: ""
                AirPlayPersistence.saveExistingWifiCredentials(context, existingSsid, existingPass)
            }
            val phoneAddress = intent.getStringExtra(EXTRA_PHONE_ADDRESS)?.trim()
            if (!phoneAddress.isNullOrEmpty()) {
                val phoneName = intent.getStringExtra(EXTRA_PHONE_NAME)?.trim()
                    ?.takeIf { it.isNotEmpty() } ?: phoneAddress
                DiPlayPreferences.savePhone(context, phoneAddress, phoneName)
            }
            applySettingsExtras(context, intent)
        }

        /**
         * Applies CarPlay display/audio/video/boot settings pushed from `:softsettings` into
         * `:carplay`'s process-local SharedPreferences ([AirPlayPersistence], [CarPlayDock],
         * and [DiPlayPreferences]) so multi-process preference caches never diverge.
         */
        @JvmStatic
        fun applySettingsExtras(context: Context, intent: Intent?) {
            if (intent == null) return
            if (intent.hasExtra(EXTRA_WIDTH_MM)) {
                AirPlayPersistence.saveWidthPhysicalMm(
                    context,
                    intent.getIntExtra(
                        EXTRA_WIDTH_MM,
                        com.android.systemui.carplay.airplay.CarPlaySize.DEFAULT.widthMillimeters,
                    ),
                )
            }
            if (intent.hasExtra(EXTRA_SCALE_PERCENT)) {
                AirPlayPersistence.saveDisplayScalePercent(
                    context,
                    intent.getIntExtra(EXTRA_SCALE_PERCENT, 100),
                )
            }
            if (intent.hasExtra(EXTRA_FPS)) {
                AirPlayPersistence.saveFps(
                    context,
                    intent.getIntExtra(EXTRA_FPS, AirPlayPersistence.MAX_SELECTABLE_FPS),
                )
            }
            val dockName = intent.getStringExtra(EXTRA_DOCK)
            if (!dockName.isNullOrBlank()) {
                val dock = CarPlayDock.entries.firstOrNull { it.name.equals(dockName, ignoreCase = true) }
                    ?: CarPlayDock.AUTOMATIC
                CarPlayDock.save(context, dock)
            }
            if (intent.hasExtra(EXTRA_MEDIA_CHANNEL)) {
                AirPlayPersistence.saveMediaAudioChannel(
                    context,
                    intent.getIntExtra(EXTRA_MEDIA_CHANNEL, AirPlayPersistence.DEFAULT_MEDIA_AUDIO_CHANNEL),
                )
            }
            if (intent.hasExtra(EXTRA_NAV_CHANNEL)) {
                AirPlayPersistence.saveNavigationAudioChannel(
                    context,
                    intent.getIntExtra(EXTRA_NAV_CHANNEL, AirPlayPersistence.DEFAULT_NAVIGATION_AUDIO_CHANNEL),
                )
            }
            if (intent.hasExtra(EXTRA_CALL_CHANNEL)) {
                AirPlayPersistence.saveCallAudioChannel(
                    context,
                    intent.getIntExtra(EXTRA_CALL_CHANNEL, AirPlayPersistence.DEFAULT_CALL_AUDIO_CHANNEL),
                )
            }
            if (intent.hasExtra(EXTRA_CALL_ECHO)) {
                AirPlayPersistence.saveCallEchoCancellation(
                    context,
                    intent.getBooleanExtra(EXTRA_CALL_ECHO, false),
                )
            }
            if (intent.hasExtra(EXTRA_AUTO_START)) {
                val autoStart = intent.getBooleanExtra(EXTRA_AUTO_START, true)
                AirPlayPersistence.saveAutoStartOnBoot(context, autoStart)
                DiPlayPreferences.saveAutoConnect(context, autoStart)
            }
            if (intent.hasExtra(EXTRA_SMOOTH_VIDEO)) {
                AirPlayPersistence.saveSmoothVideo(
                    context,
                    intent.getBooleanExtra(EXTRA_SMOOTH_VIDEO, false),
                )
            }
            val connMode = intent.getStringExtra(EXTRA_CONNECTION_MODE)
            if (!connMode.isNullOrBlank()) {
                AirPlayPersistence.saveConnectionMode(context, CarPlayConnectionMode.fromKey(connMode))
            }
        }

        /** True when CarPlay itself turned on the car SoftAP hotspot and should release it on exit/wired switch. */
        @Volatile
        var hotspotOpenedByCarPlay = false
            internal set

        /** Process-global "a connection attempt is in flight" flag, read by the host's onCreate. */
        @Volatile
        var connecting = false
            private set

        /** True while an actual service instance exists, including the post-handshake handoff window. */
        @Volatile
        var running = false
            private set

        /** Clear [connecting] immediately on cancel/failure so home UI does not stay on「连接中」. */
        fun markIdle() {
            connecting = false
        }

        private const val TAG = "CarPlayConnect"
        private const val NOTIF_ID = 4711
        private const val CONNECT_WAKELOCK_TIMEOUT_MILLIS = 10 * 60 * 1000L
    }
}
