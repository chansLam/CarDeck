package com.android.systemui.carplay
import com.android.systemui.carplay.ui.DiPlayDialog
import com.android.systemui.carplay.host.CarPlayBackgroundSession
import com.android.systemui.carplay.host.CarPlayHostWirelessSettings
import com.android.systemui.carplay.session.CarPlaySessionDisplay
import com.android.systemui.carplay.host.CarPlaySurfaceBounds
import com.android.systemui.carplay.host.CarPlayVideoSurfaceMode
import com.android.systemui.carplay.host.CarPlayVideoSurfaceOwner
import com.android.systemui.carplay.host.CarPlayHomeNavigator
import com.android.systemui.carplay.host.HostVideoSurfaces
import com.android.systemui.carplay.host.HostLogView
import com.android.systemui.carplay.host.HomeScreenMonitor
import com.android.systemui.carplay.host.SwcCarPlayKeys
import com.android.systemui.carplay.host.SwcSourceKeys
import com.android.systemui.carplay.host.CarPlaySourceGate
import com.android.systemui.carplay.host.HeadUnitLocalPlayback
import com.android.systemui.carplay.host.SwcKeyTestGuardService
import android.graphics.PixelFormat
import com.android.systemui.carplay.host.WirelessStartupRecovery
import com.android.systemui.carplay.host.HostChrome
import com.android.systemui.carplay.host.HostDisplayLayout
import com.android.systemui.carplay.host.HostImmersion
import com.android.systemui.carplay.glance.CarPlayGlance
import android.util.DisplayMetrics
import com.android.systemui.carplay.host.HostSessionLifecycle
import com.android.systemui.carplay.host.HostTouchGestures
import com.android.systemui.carplay.host.backgroundSessionMatchesView
import com.android.systemui.carplay.host.carPlayVideoSurfaceMode
import com.android.systemui.carplay.session.smoothVideoDelayMillis

import android.Manifest
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.BroadcastReceiver
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import com.android.systemui.carplay.compat.realSdkInt
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.TextureView
import android.view.ViewTreeObserver
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.core.content.ContextCompat
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import com.android.systemui.carplay.airplay.AirPlayConfig
import com.android.systemui.carplay.airplay.AirPlayDisplaySettings
import com.android.systemui.carplay.airplay.AirPlayPhysicalSizeBasis
import com.android.systemui.carplay.airplay.AirPlayPhysicalSizeMm
import com.android.systemui.carplay.airplay.CarPlayDisplayScale
import com.android.systemui.carplay.airplay.CarPlayMediaButton
import com.android.systemui.carplay.airplay.CarPlaySmartDisplayZoom
import com.android.systemui.carplay.airplay.CarPlayUiScale
import com.android.systemui.carplay.airplay.AirPlayDisplayConfig
import com.android.systemui.carplay.airplay.AirPlayIdentity
import com.android.systemui.carplay.airplay.AirPlayIcon
import com.android.systemui.carplay.airplay.AirPlaySafeArea
import com.android.systemui.carplay.airplay.AirPlaySession
import com.android.systemui.carplay.airplay.AirPlaySessionListener
import com.android.systemui.carplay.airplay.CarPlayMediaEngine
import com.android.systemui.carplay.host.R
import com.android.systemui.carplay.connect.ConnectBroadcasts
import com.android.systemui.carplay.media.AndroidMediaSink
import com.android.systemui.carplay.media.CarPlayVideoLayout
import com.android.systemui.carplay.network.CarPlayWirelessService
import com.android.systemui.carplay.orchestration.CarPlayController
import com.android.systemui.carplay.orchestration.CarPlayRuntimeConfig
import com.android.systemui.carplay.network.WirelessStartupFailure
import com.android.systemui.carplay.network.WirelessStartupPolicy
import com.android.systemui.carplay.orchestration.CarPlayStatus
import com.android.systemui.carplay.orchestration.ManualHotspotBand
import com.android.systemui.carplay.orchestration.ManualHotspotSecurity
import com.android.systemui.carplay.orchestration.MfiTarget
import com.android.systemui.carplay.orchestration.WirelessHotspotMode
import com.android.systemui.carplay.session.CarPlayRuntimeConfigFactory
import com.android.systemui.carplay.session.CarPlayRuntimeConfigInputs
import com.android.systemui.carplay.session.CarPlaySessionFactory
import com.android.systemui.carplay.util.safeStackTrace
import java.io.File
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt
import com.android.systemui.carplay.util.AppLog

/**
 * Full-screen CarPlay host. It renders decoded video through a [TextureView], forwards touch to
 * the active AirPlay session, and drives the complete wired or wireless bring-up through
 * [CarPlayController].
 *
 * Apple devices are discovered by vendor ID; CH341 uses the configured VID/PID below.
 */
class CarPlayHostActivity : ComponentActivity() {
    internal var reconnectAttempts = 0
    internal val wirelessStartup = WirelessStartupRecovery()
    private val sessionLifecycle = HostSessionLifecycle(this)
    internal val hostChrome = HostChrome(this)
    private val hostTouchGestures = HostTouchGestures(this)
    private val hostImmersion = HostImmersion(this)
    private val hostDisplayLayout = HostDisplayLayout(this)
    internal var startupFailureGeneration = -1
    internal val startupFailurePresented = java.util.concurrent.atomic.AtomicBoolean(false)
    internal lateinit var airPlayIdentity: AirPlayIdentity
    private var languagePreferenceAtCreate = AppLocale.SYSTEM
    private val wirelessSettings by lazy { CarPlayHostWirelessSettings(wirelessHost) }
    private val wirelessHost = object : CarPlayHostWirelessSettings.Host {
        override fun getString(resId: Int) = this@CarPlayHostActivity.getString(resId)
        override fun getString(resId: Int, vararg formatArgs: Any) =
            this@CarPlayHostActivity.getString(resId, *formatArgs)
        override var wirelessHotspotMode
            get() = this@CarPlayHostActivity.wirelessHotspotMode
            set(value) { this@CarPlayHostActivity.wirelessHotspotMode = value }
        override var wirelessEnabled
            get() = this@CarPlayHostActivity.wirelessEnabled
            set(value) { this@CarPlayHostActivity.wirelessEnabled = value }
        override var hotspotStatus
            get() = this@CarPlayHostActivity.hotspotStatus
            set(value) { this@CarPlayHostActivity.hotspotStatus = value }
        override var manualHotspotSsid
            get() = this@CarPlayHostActivity.manualHotspotSsid
            set(value) { this@CarPlayHostActivity.manualHotspotSsid = value }
        override var manualHotspotPassphrase
            get() = this@CarPlayHostActivity.manualHotspotPassphrase
            set(value) { this@CarPlayHostActivity.manualHotspotPassphrase = value }
        override var manualHotspotBand
            get() = this@CarPlayHostActivity.manualHotspotBand
            set(value) { this@CarPlayHostActivity.manualHotspotBand = value }
        override var manualHotspotChannel
            get() = this@CarPlayHostActivity.manualHotspotChannel
            set(value) { this@CarPlayHostActivity.manualHotspotChannel = value }
        override var manualHotspotSecurity
            get() = this@CarPlayHostActivity.manualHotspotSecurity
            set(value) { this@CarPlayHostActivity.manualHotspotSecurity = value }
        override var existingWifiSsid
            get() = this@CarPlayHostActivity.existingWifiSsid
            set(value) { this@CarPlayHostActivity.existingWifiSsid = value }
        override var existingWifiPassphrase
            get() = this@CarPlayHostActivity.existingWifiPassphrase
            set(value) { this@CarPlayHostActivity.existingWifiPassphrase = value }
    }


    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppLocale.wrap(newBase))
    }

    private fun createRuntimeConfig(): CarPlayRuntimeConfig = sessionCreateRuntimeConfig()

    internal fun sessionCreateRuntimeConfig(): CarPlayRuntimeConfig =
        CarPlayRuntimeConfigFactory.build(
            CarPlayRuntimeConfigInputs(
                identity = airPlayIdentity,
                mfiTarget = mfiTarget,
                mfiI2cPath = mfiI2cPath,
                remoteMfiServer = remoteMfiServer,
                remoteMfiToken = remoteMfiToken,
                manufacturer = manufacturer,
                model = model,
                wirelessHotspotMode = wirelessHotspotMode,
                wifiP2pPreferredChannel = AirPlayPersistence.loadWifiP2pPreferredChannel(this),
                manualHotspotSsid = manualHotspotSsid,
                manualHotspotPassphrase = manualHotspotPassphrase,
                manualHotspotBand = manualHotspotBand,
                manualHotspotChannel = manualHotspotChannel,
                manualHotspotSecurity = manualHotspotSecurity,
                existingWifiSsid = existingWifiSsid,
                existingWifiPassphrase = existingWifiPassphrase,
                locationReportingEnabled = locationReportingEnabled,
                wirelessBluetoothDeviceAddress = DiPlayPreferences.phoneAddress(this),
                transport = if (wirelessEnabled) {
                    com.android.systemui.carplay.orchestration.CarPlayTransport.WIRELESS
                } else {
                    com.android.systemui.carplay.orchestration.CarPlayTransport.WIRED
                },
            ),
        )

    private val wirelessPermissions =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            awaitingWirelessPermissions = false
            wirelessPermissionsReady = hasRequiredWirelessPermissions()
            appendLog(
                if (wirelessPermissionsReady) {
                    "Wireless startup permissions granted"
                } else {
                    "Wireless startup permissions denied"
                },
            )
            updateHotspotStatusBlock()
            maybeStartCarPlay()
        }
    private val microphonePermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            microphoneAvailable = granted
            microphonePermissionResolved = true
            appendLog(if (granted) "Microphone permission granted" else "Microphone permission denied")
            requestStartupPrerequisites()
        }
    private val locationPermission =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
            awaitingLocationPermission = false
            locationPermissionAvailable = hasFineLocationPermission()
            if (locationPermissionAvailable) {
                appendLog("Location permission granted")
            } else if (locationReportingEnabled) {
                // This session only. The shell owns the saved preference.
                locationReportingEnabled = false
                val approximateOnly =
                    grants[Manifest.permission.ACCESS_COARSE_LOCATION] == true
                appendLog(
                    if (approximateOnly) {
                        "Precise location permission denied; location reporting disabled"
                    } else {
                        "Location permission denied; location reporting disabled"
                    },
                )
            }
            requestStartupPrerequisites()
        }

    // The full-window viewport stays independent of the letterboxed SurfaceView dimensions.
    internal var videoView: View? = null
    internal var fallbackVideoView: SurfaceView? = null
    internal var fallbackVideoBounds: CarPlaySurfaceBounds? = null
    // Smooth video (a setting): SurfaceView output with frames released at the iPhone's frame time.
    internal var smoothVideo = false
    // Direct SurfaceView output: hardware overlay without TextureView composition overhead.
    internal var directSurfaceView = true
    // Sinks whose sessions are being torn down; their decoders may still render to the current surface
    // until they have released their codecs, so a destroyed surface is detached from them too. A restart
    // and a shutdown can overlap, so this is a set.
    internal val retiringSinks = java.util.concurrent.CopyOnWriteArraySet<AndroidMediaSink>()
    internal var sinkReleaseWaitMillis = SINK_RELEASE_WAIT_MILLIS
    private var videoSurfaceProbe: ViewTreeObserver.OnPreDrawListener? = null
    private var pictureBinding: CarPlayPicture.Binding? = null
    internal var picturePanel: View? = null
    internal var picturePanelGeneration = 0
    internal var gestureOverlay: View? = null
    internal var loadingLayer: View? = null
    private var waitVideoTimeoutRunnable: Runnable? = null
    private var waitVideoRetries = 0
    private var pendingFailureOverlayRunnable: Runnable? = null
    private var autoDismissFailureOverlayRunnable: Runnable? = null
    // Uptime of the last decoded frame actually rendered on this host (updated by both UI callbacks
    // and the live sink's real MediaCodec render clock). Hard rule: if a frame reached the screen
    // within LIVE_FRAME_GUARD_WINDOW_MS (1.2s), no loading/failure overlay may be shown or kept.
    internal var lastRenderedFrameAtMs: Long = 0L
    private fun effectiveLastRenderedFrameAtMs(): Long {
        val sinkTs = sink?.lastMainFrameRenderedAtUptimeMs ?: 0L
        return if (sinkTs > lastRenderedFrameAtMs) sinkTs else lastRenderedFrameAtMs
    }

    internal fun hasRecentRenderedFrame(nowUptimeMs: Long = SystemClock.uptimeMillis()): Boolean {
        val last = effectiveLastRenderedFrameAtMs()
        return last > 0L && (nowUptimeMs - last) in 0L..LIVE_FRAME_GUARD_WINDOW_MS
    }

    private fun dismissOverlayForLiveFrame(source: String) {
        cancelWaitVideoTimeout()
        cancelFailureOverlayTimers()
        mainHandler.removeCallbacks(liveVideoOverlayGuard)
        videoCover?.visibility = View.GONE
        val layer = loadingLayer as? com.android.systemui.carplay.host.CarPlayLoadingLayer
        val wasVisible = loadingLayer?.visibility == View.VISIBLE
        if (layer != null) {
            layer.hideOverlay()
        } else {
            loadingLayer?.visibility = View.GONE
        }
        notePicture(true)
        publishCarPlayPlaying(true)
        controller?.reportEveryVideoFrame = false
        gestureOverlay?.visibility = View.VISIBLE
        if (wasVisible) {
            appendLog("Live-video guard hid/suppressed overlay ($source)")
        }
    }

    private val liveVideoOverlayGuard = object : Runnable {
        override fun run() {
            if (isFinishing || isDestroyed || shuttingDown.get()) return
            val layer = loadingLayer as? com.android.systemui.carplay.host.CarPlayLoadingLayer
            if (layer == null || layer.visibility != View.VISIBLE) return
            if (hasRecentRenderedFrame()) {
                dismissOverlayForLiveFrame("guard_tick")
                return
            }
            mainHandler.postDelayed(this, LIVE_FRAME_GUARD_TICK_MS)
        }
    }
    // First-frame timing metrics (tag CARPLAY.firstFrame) for cold start & foreground resume.
    private var firstFrameEnteredAtNs: Long = 0L
    private var firstFrameSurfaceAtNs: Long = 0L
    private var firstFrameReusedSession: Boolean = false
    private var firstFrameLoggedForEntry: Boolean = false
    private val idleProcessExitRunnable = Runnable {
        if (isActivityStarted || isFinishing || isDestroyed) return@Runnable
        if (CarPlayBackgroundSession.hasSession() || activeAirPlaySession != null || controller != null) {
            return@Runnable
        }
        AppLog.i(TAG, "PROC.idleExit module=carplay reason=idle_30s")
        runCatching { finish() }
        Process.killProcess(Process.myPid())
    }
    private val memBudgetCheckRunnable = Runnable {
        checkCarPlayMemoryBudget()
    }
    /**
     * Opaque cover over the video surface until its first decoded frame. Some head units show
     * the Surface's uninitialised/stale buffer as noise or torn colour blocks for the first
     * moments of a CarPlay connection; keeping this black hides that garbage without delaying
     * the picture by more than the first rendered frame.
     */
    internal var videoCover: View? = null
    /** In-host app list opened by the CarPlay OEM button. */
    internal var systemAppsMenu: View? = null
    internal var systemAppsOpen = false
    /** Skip centre-map overlay when Host stops because the driver launched a head-unit app. */
    internal var appsMenuLoadGeneration = 0
    internal var statusView: TextView? = null
    internal var statusScrollView: ScrollView? = null
    internal var stageStatusView: TextView? = null
    internal var stageDiagnosticView: TextView? = null
    internal var stageStartedAtMillis = 0L
    internal var stageWatchdogGeneration = 0
    internal var sink: AndroidMediaSink? = null
    internal var controller: CarPlayController? = null
    private var pendingMainSurface: Surface? = null
    private val videoSurfaceOwner = CarPlayVideoSurfaceOwner<Surface>(
        detach = { surface ->
            if (pendingMainSurface === surface) pendingMainSurface = null
            sink?.clearSurface(SCREEN_TYPE_MAIN, surface)
        },
        release = { it.release() },
    )
    private val hostVideoSurfaces = HostVideoSurfaces(
        owner = videoSurfaceOwner,
        bridge = object : HostVideoSurfaces.Bridge {
            override fun log(message: String) = appendLog(message)
            override fun attach(surface: Surface) = attachSurface(surface)
            override fun layout(width: Int, height: Int) = updateVideoLayout(width, height)
            override fun schedule(width: Int, height: Int) = scheduleDisplaySize(width, height)
            override fun destroyed(): Boolean = isDestroyed
            override fun fallbackHolder(): SurfaceHolder? = fallbackVideoView?.holder
            override fun videoSize(): Pair<Int, Int>? {
                val view = videoView ?: return null
                return view.width to view.height
            }
            override fun smoothVideo(): Boolean = this@CarPlayHostActivity.smoothVideo
            override fun refreshMainPicture() {
                sink?.refreshPicture(SCREEN_TYPE_MAIN, force = !pictureVisible)
            }
            override fun framePresented() {
                hideVideoLoading()
            }
            override fun showVideoCover() {
                // A mid-session surface recreate must uncover on its next frame. Merely making the
                // cover visible leaves it up forever: uncovering needs the per-frame notification,
                // which is off while pictureVisible is still true (black cover over live video).
                showVideoLoading()
            }
            override fun liveSink(): AndroidMediaSink? = sink
            override fun retiringSinks(): Collection<AndroidMediaSink> = retiringSinks
        },
    )
    internal val currentSurface: Surface? get() = hostVideoSurfaces.current
    // Home-screen monitor (optional Usage Access).
    private var homeMonitor: HomeScreenMonitor? = null
    private var homeScreenVisible: Boolean? = null
    private var isActivityStarted = false
    private val wheelWatch = Runnable {
        if (isDestroyed) return@Runnable
        applySwcSettings()
    }
    private var wheelGeneration = 0
    private val wheelProbe: ExecutorService = Executors.newSingleThreadExecutor(
        ThreadFactory { Thread(it, "carplay-wheel").apply { isDaemon = true } },
    )
    internal var activeDisplaySize: DisplaySize? = null
    internal var pendingDisplaySize: DisplaySize? = null
    internal var sessionDisplay: CarPlaySessionDisplay? = null
    internal var touchOutsideContent = false
    internal var displayScalePercent = 100
    private var displayScaleTenths = CarPlayDisplayScale.DEFAULT_TENTHS
    private var uiScalePercent = CarPlayUiScale.DEFAULT
    internal var displayDiagnosticAttempt: String? = null
    private var hevcEnabled = false
    internal var hevcSoftwareDecoderEnabled = false
    private val hevcDecoders by lazy { HevcSupport.decoders() }
    /** The codec a session asks for: the HEVC setting falls back to H.264 without a decoder for it (#727). */
    private val sessionHevc: Boolean
        get() = HevcSupport.usable(hevcEnabled, hevcSoftwareDecoderEnabled, hevcDecoders)
    internal var advancedAudioChannelMapping = false
    internal var navigationStreamType = android.media.AudioManager.STREAM_MUSIC
    private var debugLogsEnabled = false
    private var autoStartOnBoot = false
    private var manufacturer = AirPlayPersistence.DEFAULT_MANUFACTURER
    private var model = AirPlayPersistence.DEFAULT_MODEL
    private var oemLabel = AirPlayPersistence.DEFAULT_OEM_LABEL
    internal var fps = AirPlayDisplaySettings.DEFAULT_FPS
    private var widthPhysicalMm = AirPlayDisplaySettings.DEFAULT_WIDTH_PHYSICAL_MM
    private var physicalSizeBasis = AirPlayDisplaySettings.DEFAULT_PHYSICAL_SIZE_BASIS
    internal var maximumDetectedWidthPixels = 0
    internal var maximumDetectedHeightPixels = 0
    private var rightHandDrive = false
    private var carPlayDock = CarPlayDock.AUTOMATIC
    /** The view areas the next session declares (see createAirPlayConfig). */
    internal var pendingViewAreas: CarPlayViewAreas? = null
    /** The dock the running session declared; null before the first connection. */
    private var sessionDock: CarPlayDock? = null
    internal var hideTopBar = true
    internal var hideBottomBar = true
    internal var harmanFullscreenEnabled = false
    internal var harmanFullscreenApplied = false
    private var safeAreaDrawOutside = true
    internal var locationReportingEnabled = false
    internal var locationPermissionAvailable = false
    internal var microphoneAvailable = false
    internal var microphonePermissionResolved = false
    internal var wirelessEnabled = false
    private var mfiTarget = MfiTarget.LOCAL
    private var mfiI2cPath = AirPlayPersistence.DEFAULT_MFI_I2C_PATH
    private var remoteMfiServer = ""
    private var remoteMfiToken = ""
    internal var wirelessPermissionsReady = false
    private var wirelessHotspotMode = WirelessHotspotMode.WIFI_P2P
    private var manualHotspotSsid = ""
    private var existingWifiSsid = ""
    private var existingWifiPassphrase = ""
    private var manualHotspotPassphrase = ""
    private var manualHotspotBand = ManualHotspotBand.AUTO
    private var manualHotspotChannel = 0
    private var manualHotspotSecurity = ManualHotspotSecurity.OPEN
    private var awaitingWirelessPermissions = false
    private var awaitingLocationPermission = false
    internal var wirelessReady = false
    private var hotspotStatus = CarPlayHostWirelessSettings.HotspotStatus(state = "off")
    internal var latestStage = "Preparing CarPlay"
    private var darkMode = false
    private var carPlayNightMode = CarPlayNightMode.SYSTEM
    private var nightSchedule = CarPlayNightSchedule()
    private var ambientLightThreshold = AmbientLightThreshold()
    private var ambientDelaySeconds = 2
    private var nightModeDiagnosticSource = ThemeModeDiagnostics.Source.CARPLAY_MODE
    private val nightModeController by lazy {
        bindCarPlayNightMode(
            context = this,
            initialNight = darkMode,
            onNightChanged = { night ->
                darkMode = night
                        appendLog("CarPlay switched to ${if (night) "night" else "day"} mode")
                logThemeState(nightModeDiagnosticSource, resources.configuration)
                syncAirPlayDarkMode(nightModeDiagnosticSource)
            },
        )
    }
    private val headlightThemeWatch = HeadlightThemeWatch(this) {
        followSystemNight()?.let { nightModeController.systemChanged(it) }
    }
    private val s311NightReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != S311NightMode.ACTION) return
            S311NightMode.read(this@CarPlayHostActivity)?.let(nightModeController::setExternalNight)
        }
    }
    private val themeDiagnostics = ThemeModeDiagnostics()
    private var lastConfiguration: Configuration? = null
    internal var activeAirPlaySession: AirPlaySession? = null
    internal val activeScreenStreamTypes = mutableSetOf<Int>()
    internal var handshakeResetInProgress = false
    private var startAfterHandshakeReset = false
    internal var reconnectScheduled = false
    internal var sessionLog: SessionLogFile? = null
    internal var gestureFingerCount = 3
    internal var temporarySystemBarsEnabled = false
    internal var temporarySystemBarsVisible = false
    private var settingsGestureHint: TextView? = null
    internal var gestureSequenceActive = false
    internal var gestureTracking = false
    internal var gestureStartX = 0f
    internal var gestureStartY = 0f
    internal val shuttingDown = AtomicBoolean(false)
    /** Set only after [sessionShutdown] wins the shutdown race and will close the executors. */
    internal val sessionTeardownStarted = AtomicBoolean(false)
    internal val mainHandler = Handler(Looper.getMainLooper())
    private var returnToShellFinish: Runnable? = null
    internal var sidePanel: LinearLayout? = null
    internal var sidePanelBattery: TextView? = null
    internal var sidePanelShown = false
    internal val sidePanelTick = object : Runnable {
        override fun run() {
            refreshSidePanel()
            if (sidePanelShown) mainHandler.postDelayed(this, SIDE_PANEL_REFRESH_MILLIS)
        }
    }
    // P1: single-thread executors must run on daemon threads so they cannot block process exit.
    private val teardownDaemonFactory = ThreadFactory { Thread(it, "carplay-teardown").apply { isDaemon = true } }
    private val airPlayCommandDaemonFactory = ThreadFactory { Thread(it, "carplay-airplay-cmd").apply { isDaemon = true } }
    private val appsCatalogDaemonFactory = ThreadFactory { Thread(it, "carplay-apps-catalog").apply { isDaemon = true } }
    internal val teardownExecutor: ExecutorService = Executors.newSingleThreadExecutor(teardownDaemonFactory)
    private val airPlayCommandExecutor: ExecutorService = Executors.newSingleThreadExecutor(airPlayCommandDaemonFactory)
    internal val appsCatalogExecutor: ExecutorService = Executors.newSingleThreadExecutor(appsCatalogDaemonFactory)
    internal val hostLogView = HostLogView(this, mainHandler)
    // Some head units (e.g. BYD DiLink) update resources.configuration for day/night
    // without delivering onConfigurationChanged, so poll while the activity is visible.
    private val pollConfiguration = object : Runnable {
        override fun run() {
            refreshConfiguration(source = ThemeModeDiagnostics.Source.POLL)
            mainHandler.postDelayed(this, CONFIGURATION_POLL_INTERVAL_MILLIS)
        }
    }
    private val textureListener = hostVideoSurfaces.textureListener
    private val fallbackSurfaceCallback = hostVideoSurfaces.fallbackCallback

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        markFirstFrameEntry(reused = false)
        // Forward next-turn guidance to the instrument cluster (Tencent-navigation compatible).
        NaviClusterBroadcast.attach(applicationContext)
        languagePreferenceAtCreate = AppLocale.preference(this)
        val authFailure = runCatching {
            DiPlayBootstrap.ensure(this, AirPlayPersistence.loadMfiTarget(this))
        }.exceptionOrNull()
        if (authFailure != null) {
            // Keep the reason in logcat next to the launcher's DATA CARPLAY.auth line so a missing
            // MFi asset is diagnosable instead of a silent finish(). No credentials are printed.
            AppLog.e("CarPlayHost", "DATA CARPLAY.auth host=not-ready reason="
                    + authFailure.javaClass.simpleName + ": " + authFailure.message)
            finish(); return
        }
        lastConfiguration = Configuration(resources.configuration)
        darkMode = savedInstanceState?.getBoolean("carplay_night_active")
            ?: (followSystemNight() == true)
        airPlayIdentity = AirPlayPersistence.loadIdentity(this)
        loadPersistedSettings()
        // Cold start: replay the last S311 state before the first session can be created.
        S311NightMode.read(this)?.let(nightModeController::setExternalNight)
        runCatching {
            registerReceiver(s311NightReceiver, IntentFilter(S311NightMode.ACTION))
        }
        locationPermissionAvailable = hasFineLocationPermission()
        val content = buildContentView()
        setContentView(content)
        AppLocale.applyRootLayoutDirection(this)
        // Open the session log after first layout so KitKat storage I/O is not on the paint path.
        initializeSessionLog()
        installCrashDiagnostics()
        logThemeState(ThemeModeDiagnostics.Source.CREATE, resources.configuration)
        applyFullscreenMode()
        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    if (DiPlayDialog.consumeBack()) return
                    if (picturePanel != null) {
                        closePicturePanel()
                    } else if (systemAppsOpen) {
                        closeSystemAppsMenu()
                    } else {
                        // Why the whole CarPlay screen went away is the single most common
                        // field complaint; log the trigger (user back vs injected key) here.
                        appendLog("Host back pressed; showing DiPlay home")
                        showDiPlayHome()
                    }
                }
            },
        )

        appendLog(
            "Host started; MFI target=${mfiTargetLabel(mfiTarget)}; " +
                "transport=${if (wirelessEnabled) "wireless" else "wired"}",
        )
        // If the background CarPlayConnectService is mid-handshake, do NOT adopt-or-build our own
        // controller: that would race it (and double-build). Keep the waiting UI and adopt once its
        // success/failure broadcast lands.
        val connectingViaService = CarPlayConnectService.connecting
        val reusedBackgroundSession = if (connectingViaService) {
            installDeferredAdoptWaiter()
            false
        } else {
            adoptBackgroundSession()
        }
        microphoneAvailable =
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        microphonePermissionResolved = microphoneAvailable
        if (reusedBackgroundSession) {
            updateDebugOverlays()
        } else if (microphonePermissionResolved) {
            requestStartupPrerequisites()
        } else {
            microphonePermission.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    // --- Deferred adopt while CarPlayConnectService is mid-handshake -------------------------
    // We were brought to the foreground before the background connection finished. Build no
    // controller; wait for its CONNECTED/FAILED broadcast and adopt the live controller then.
    private var deferredAdoptReceiver: BroadcastReceiver? = null

    private fun installDeferredAdoptWaiter() {
        deferredAdoptReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (!ConnectBroadcasts.isTrustedInternal(this@CarPlayHostActivity, intent)) return
                when (intent?.action) {
                    ConnectBroadcasts.ACTION_CONNECTED -> finishDeferredAdopt()
                    ConnectBroadcasts.ACTION_CONNECT_FAILED -> finish()
                }
            }
        }
        runCatching {
            registerReceiver(
                deferredAdoptReceiver,
                IntentFilter().apply {
                    addAction(ConnectBroadcasts.ACTION_CONNECTED)
                    addAction(ConnectBroadcasts.ACTION_CONNECT_FAILED)
                },
            )
        }
        // The success broadcast may already have been delivered before we registered: adopt now.
        mainHandler.post {
            if (!isDestroyed && !CarPlayConnectService.connecting) finishDeferredAdopt()
        }
    }

    private fun finishDeferredAdopt() {
        unregisterDeferredAdoptReceiver()
        if (isDestroyed) return
        if (adoptBackgroundSession()) {
            updateDebugOverlays()
        } else if (microphonePermissionResolved) {
            requestStartupPrerequisites()
        }
    }

    private fun unregisterDeferredAdoptReceiver() {
        deferredAdoptReceiver?.let { receiver -> try { unregisterReceiver(receiver) } catch (t: Exception) { AppLog.w(TAG, "unregister deferred adopt receiver failed", t) } }
        deferredAdoptReceiver = null
    }

    private fun loadPersistedSettings() {
        AirPlayPersistence.warm(this)
        smoothVideo = com.android.systemui.carplay.session.CarPlaySessionFactory.effectiveSmoothVideo(
            AirPlayPersistence.loadSmoothVideo(this),
        )
        directSurfaceView = true
        carPlayDock = CarPlayDock.load(this)
        carPlayNightMode = AirPlayPersistence.loadCarPlayNightMode(this)
        ambientLightThreshold = AirPlayPersistence.loadAmbientLightThreshold(this)
        ambientDelaySeconds = AirPlayPersistence.loadAmbientDelaySeconds(this)
        nightSchedule = AirPlayPersistence.loadCarPlayNightSchedule(this)
        nightModeController.configure(
            carPlayNightMode,
            followSystemNight() ?: false,
            ambientLightThreshold,
            ambientDelaySeconds,
            nightSchedule,
        )
        darkMode = nightModeController.night
        gestureFingerCount = AirPlayPersistence.loadSettingsGestureFingers(this)
        temporarySystemBarsEnabled = AirPlayPersistence.loadTemporarySystemBars(this)
        displayScalePercent = AirPlayPersistence.loadDisplayScalePercent(this)
        displayScaleTenths = CarPlayDisplayScale.sanitize((displayScalePercent + 5) / 10)
        // Size is now chosen only through CarPlaySize; ignore the canvas scale older builds stored.
        uiScalePercent = CarPlayUiScale.DEFAULT
        hevcEnabled = false
        hevcSoftwareDecoderEnabled = false
        advancedAudioChannelMapping = false
        navigationStreamType = AirPlayPersistence.loadNavigationStreamType(this)
        debugLogsEnabled = AirPlayPersistence.loadDebugLogsEnabled(this)
        autoStartOnBoot = AirPlayPersistence.loadAutoStartOnBoot(this)
        manufacturer = AirPlayPersistence.loadManufacturer(this)
        model = AirPlayPersistence.loadModel(this)
        oemLabel = AirPlayPersistence.defaultOemLabel(this)
        fps = com.android.systemui.carplay.session.CarPlaySessionFactory.effectiveFps(
            AirPlayPersistence.loadFps(this),
        )
        widthPhysicalMm = AirPlayPersistence.loadWidthPhysicalMm(this)
        physicalSizeBasis = AirPlayPersistence.loadPhysicalSizeBasis(this)
        AirPlayPersistence.loadMaximumDetectedDisplay(this).let { (width, height) ->
            maximumDetectedWidthPixels = width
            maximumDetectedHeightPixels = height
        }
        rightHandDrive = AirPlayPersistence.loadRightHandDrive(this)
        hideTopBar = true
        hideBottomBar = true
        harmanFullscreenEnabled = AirPlayPersistence.loadHarmanFullscreen(this)
        safeAreaDrawOutside = AirPlayPersistence.loadSafeAreaDrawOutside(this)
        locationPermissionAvailable = hasFineLocationPermission()
        loadConnectionSettings()
        wirelessPermissionsReady = !wirelessEnabled || hasRequiredWirelessPermissions()
    }

    /**
     * Connection settings owned by the settings screen ([DiPlayActivity]). It saves them in this
     * process while this screen keeps running, so they are re-read on every resume instead of
     * relying on the snapshot [onCreate] took: otherwise the next handshake would keep using the
     * mode, hotspot and MFI settings that were current when this screen was first opened.
     */
    private fun loadConnectionSettings() {
        val mode = AirPlayPersistence.loadConnectionMode(this)
        wirelessEnabled = when (mode) {
            com.android.systemui.carplay.orchestration.CarPlayConnectionMode.WIRELESS -> true
            com.android.systemui.carplay.orchestration.CarPlayConnectionMode.WIRED -> false
            com.android.systemui.carplay.orchestration.CarPlayConnectionMode.AUTO ->
                AirPlayPersistence.loadWirelessEnabled(this)
        }
        mfiTarget = AirPlayPersistence.loadMfiTarget(this)
        mfiI2cPath = AirPlayPersistence.loadMfiI2cPath(this)
        remoteMfiServer = AirPlayPersistence.loadRemoteMfiServer(this)
        remoteMfiToken = AirPlayPersistence.loadRemoteMfiToken(this)
        locationReportingEnabled = AirPlayPersistence.loadLocationReportingEnabled(this)
        wirelessHotspotMode = AirPlayPersistence.loadWirelessHotspotMode(this)
        existingWifiSsid = AirPlayPersistence.loadExistingWifiSsid(this)
        existingWifiPassphrase = AirPlayPersistence.loadExistingWifiPassphrase(this)
        com.android.systemui.carplay.session.CarPlayRuntimeConfigFactory.provisionManualHotspot(this)
        manualHotspotSsid = AirPlayPersistence.loadManualHotspotSsid(this)
        manualHotspotPassphrase = AirPlayPersistence.loadManualHotspotPassphrase(this)
        manualHotspotBand = AirPlayPersistence.loadManualHotspotBand(this)
        manualHotspotChannel = AirPlayPersistence.loadManualHotspotChannel(this)
        manualHotspotSecurity = AirPlayPersistence.loadManualHotspotSecurity(this)
    }

    private fun requestStartupPrerequisites() {
        if (locationReportingEnabled && !locationPermissionAvailable) {
            requestLocationPermission()
            return
        }
        if (wirelessEnabled) {
            requestWirelessPermissions()
        } else {
            markWirelessListenerReady()
        }
    }

    private fun requestLocationPermission() {
        if (locationPermissionAvailable || awaitingLocationPermission) return
        awaitingLocationPermission = true
        locationPermission.launch(
            arrayOf(
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION,
            ),
        )
    }

    private fun hasFineLocationPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    private fun markWirelessListenerReady() {
        // The wireless AirPlay listener is an ordinary service on the SoftAP address.
        // There is no tun interface and no consent step; startup can proceed immediately.
        wirelessReady = true
        maybeStartCarPlay()
    }

    private fun requestWirelessPermissions() {
        val permissions = requiredWirelessPermissions()
        if (permissions.all { ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED }) {
            wirelessPermissionsReady = true
            updateHotspotStatusBlock()
            maybeStartCarPlay()
            return
        }
        wirelessPermissionsReady = false
        updateHotspotStatusBlock()
        awaitingWirelessPermissions = true
        wirelessPermissions.launch(permissions.toTypedArray())
    }

    private fun hasRequiredWirelessPermissions(): Boolean =
        requiredWirelessPermissions().all {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }

    /** KitKat grants Bluetooth / Wi‑Fi / location at install time; no runtime permission list. */
    private fun requiredWirelessPermissions(): List<String> = emptyList()

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        cancelReturnToShellFinish()
        markFirstFrameEntry(reused = controller != null || CarPlayBackgroundSession.hasSession())
        // Save-and-reconnect closes the parked controller, then brings this singleTask host
        // forward. A return-to-shell that has not torn the session down must be able to adopt it.
        if (shuttingDown.get() && !sessionTeardownStarted.get()) {
            shuttingDown.set(false)
        }
        if (shuttingDown.get() && controller?.isClosed() == true) {
            shuttingDown.set(false)
            controller = null
        }
    }

    private fun cancelReturnToShellFinish() {
        returnToShellFinish?.let { mainHandler.removeCallbacks(it) }
        returnToShellFinish = null
    }

    /**
     * 会话还在就接管下一曲 / 上一曲，界面在后台也一样。车机自己的音乐正在播时把源还回去。
     * 每秒再看一次音源，音乐中途开始播就放开，停了再要回来。
     */
    internal fun applySwcSettings() {
        val generation = ++wheelGeneration
        mainHandler.removeCallbacks(wheelWatch)
        if (controller == null || isDestroyed) {
            detachWheelKeys()
            return
        }
        val app = applicationContext
        wheelProbe.execute {
            val block = runCatching { HeadUnitLocalPlayback.blocksWheel(app) }.getOrDefault(false)
            mainHandler.post {
                if (generation != wheelGeneration || isDestroyed) return@post
                if (controller == null) {
                    detachWheelKeys()
                    return@post
                }
                if (block) detachWheelKeys() else attachWheelKeys()
                mainHandler.postDelayed(wheelWatch, WHEEL_WATCH_MILLIS)
            }
        }
    }

    private fun attachWheelKeys() {
        if (SwcSourceKeys.isHolding()) return
        CarPlaySourceGate.acquire(this)
        SwcSourceKeys.start(this) { controller }
        runCatching {
            startService(Intent(this, SwcKeyTestGuardService::class.java))
        }.onFailure { AppLog.w(TAG, "start SWC guard failed", it) }
        appendLog("Wheel keys: source=${CarPlaySourceGate.isHeld} listening=${SwcSourceKeys.isHolding()}")
    }

    private fun detachWheelKeys() {
        if (!SwcSourceKeys.isHolding() && !CarPlaySourceGate.isHeld) return
        SwcSourceKeys.stop(this)
        CarPlaySourceGate.release(this)
        stopService(Intent(this, SwcKeyTestGuardService::class.java))
        appendLog("Wheel keys released; source held=${CarPlaySourceGate.isHeld}")
    }

    override fun onStart() {
        super.onStart()
        isActivityStarted = true
        mainHandler.removeCallbacks(idleProcessExitRunnable)
        cancelReturnToShellFinish()
        if (firstFrameLoggedForEntry || firstFrameEnteredAtNs == 0L) {
            markFirstFrameEntry(reused = controller != null || CarPlayBackgroundSession.hasSession())
        }
        // Returning to a stopped singleTask host after parkForShell(): re-claim the live background
        // session and re-attach this Activity's AirPlaySessionListener so video frames can uncover
        // videoCover (ParkedSessionListener intentionally drops onVideoFrameRendered).
        if (!sessionTeardownStarted.get() && !isFinishing) {
            if (shuttingDown.get()) {
                shuttingDown.set(false)
            }
            if (!CarPlayBackgroundSession.isOwner(this) && CarPlayBackgroundSession.hasSession()) {
                adoptBackgroundSession()
            }
        }
        swcOwner = this
        logThemeState(ThemeModeDiagnostics.Source.START, resources.configuration)
        mainHandler.removeCallbacks(pollConfiguration)
        mainHandler.post(pollConfiguration)
        homeMonitor?.stop()
        homeScreenVisible = null
    }

    override fun onResume() {
        super.onResume()
        applySwcSettings()
        CarPlayMediaKeys.resume(this)
        mainHandler.removeCallbacks(idleProcessExitRunnable)
        if (pictureVisible) publishCarPlayPlaying(true)
        CarPlayVolumeTarget.attach(this)
        val savedNightMode = AirPlayPersistence.loadCarPlayNightMode(this)
        val savedThreshold = AirPlayPersistence.loadAmbientLightThreshold(this)
        val savedDelay = AirPlayPersistence.loadAmbientDelaySeconds(this)
        val savedSchedule = AirPlayPersistence.loadCarPlayNightSchedule(this)
        val systemNight = followSystemNight() ?: false
        if (savedNightMode != carPlayNightMode || savedThreshold != ambientLightThreshold ||
            savedDelay != ambientDelaySeconds || savedSchedule != nightSchedule) {
            carPlayNightMode = savedNightMode
            ambientLightThreshold = savedThreshold
            ambientDelaySeconds = savedDelay
            nightSchedule = savedSchedule
            nightModeController.configure(carPlayNightMode, systemNight, ambientLightThreshold, ambientDelaySeconds,
                nightSchedule)
        }
        nightModeController.resume(systemNight)
        headlightThemeWatch.start()
        darkMode = nightModeController.night
        if (activeAirPlaySession != null) {
            syncAirPlayDarkMode(ThemeModeDiagnostics.Source.RESUME)
        }
        displayScalePercent = AirPlayPersistence.loadDisplayScalePercent(this)
        displayScaleTenths = CarPlayDisplayScale.sanitize((displayScalePercent + 5) / 10)
        val languagePreference = AppLocale.preference(this)
        if (realSdkInt() < 33 && languagePreference != languagePreferenceAtCreate) {
            languagePreferenceAtCreate = languagePreference
            recreate()
            return
        }
        // The settings screen returns here with FLAG_ACTIVITY_REORDER_TO_FRONT, so this screen is
        // resumed, not recreated: refresh what that screen can change before it is used again.
        loadConnectionSettings()
        locationPermissionAvailable = hasFineLocationPermission()
        if (locationReportingEnabled && !locationPermissionAvailable) {
            requestLocationPermission()
        }
        wirelessPermissionsReady = !wirelessEnabled || hasRequiredWirelessPermissions()
        gestureFingerCount = AirPlayPersistence.loadSettingsGestureFingers(this)
        settingsGestureHint?.text = getString(R.string.open_diplay_settings_hint, gestureFingerCount)
        val savedHarmanFullscreen = AirPlayPersistence.loadHarmanFullscreen(this)
        val systemBarsChanged = !hideTopBar || !hideBottomBar ||
            harmanFullscreenEnabled != savedHarmanFullscreen
        hideTopBar = true
        hideBottomBar = true
        harmanFullscreenEnabled = savedHarmanFullscreen
        applyFullscreenMode()
        if (systemBarsChanged) refreshDisplaySizeAfterLayout()
        if (!pictureVisible) showVideoLoading() else controller?.reportEveryVideoFrame = false
        attachCurrentVideoSurface()
        videoView?.post {
            val view = videoView ?: return@post
            if (view.width > 0 && view.height > 0) {
                scheduleDisplaySize(view.width, view.height)
            }
            // Refresh the picture when re-entering CarPlay so it does not sit on a black/stale frame.
            sink?.refreshPicture(SCREEN_TYPE_MAIN, force = true)
        }
    }
    // Hardware navigation belongs to the iPhone-rendered CarPlay UI, not Android View focus.
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (AndroidTvInputMode.shouldUseKnobAsPrimaryInput(this) &&
            CarPlayRemoteKeys.dispatch(event, controller)) {
            if (event.repeatCount == 0) {
                AppLog.d(
                    TAG,
                    "remote key ${KeyEvent.keyCodeToString(event.keyCode)} action=${event.action}",
                )
            }
            return true
        }
        // Only the keys mapped onto CarPlay are consumed here. Model and the other wheel
        // keys fall through so the head unit keeps them.
        val media = CarPlayMediaButton.forKeyCode(event.keyCode)
        if (media == CarPlayMediaButton.NEXT || media == CarPlayMediaButton.PREVIOUS) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                controller?.sendMediaButton(media)
            }
            return true
        }
        when (event.keyCode) {
            KeyEvent.KEYCODE_CALL -> {
                if (controller?.hasActiveCall() == true) {
                    if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) controller?.answerCall()
                    return true
                }
            }
            KeyEvent.KEYCODE_ENDCALL -> {
                if (controller?.hasActiveCall() == true) {
                    if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) controller?.endCall()
                    return true
                }
            }
            // Back/Home are the keys that end a CarPlay session on this unit; an injected or
            // phantom press looks identical to a user one here, so keep both in the log.
            KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_HOME -> {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                    appendLog(
                        "Host key ${KeyEvent.keyCodeToString(event.keyCode)} down " +
                            "source=${event.device?.name ?: "virtual"}",
                    )
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            refreshConfiguration(source = ThemeModeDiagnostics.Source.WINDOW_FOCUS)
            applyFullscreenMode()
            // Returning to CarPlay can leave a stale black surface; ask the sink for a fresh
            // frame so it appears without needing a touch to wake it up.
            videoView?.invalidate()
            sink?.refreshPicture(SCREEN_TYPE_MAIN, force = !pictureVisible)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("carplay_night_active", darkMode)
        super.onSaveInstanceState(outState)
    }

    override fun onPause() {
        // 退到后台仍听下一曲 / 上一曲。车机音乐开始播时由 [applySwcSettings] 放开。
        publishCarPlayPlaying(false)
        mainHandler.removeCallbacks(idleProcessExitRunnable)
        mainHandler.postDelayed(idleProcessExitRunnable, IDLE_PROCESS_EXIT_MILLIS)
        headlightThemeWatch.stop()
        CarPlayVolumeTarget.detach(this)
        nightModeController.pause()
        super.onPause()
    }

    override fun onStop() {
        publishCarPlayPlaying(false)
        notePicture(false)
        closePicturePanel()
        // The controller, USB/iAP2 link, and wireless listener intentionally outlive the UI.
        isActivityStarted = false
        CarPlayMediaKeys.suspend()
        logThemeState(ThemeModeDiagnostics.Source.STOP, resources.configuration)
        // Name whatever activity is taking the screen when CarPlay leaves it; without this the
        // field reports only say "black screen" and the trigger stays invisible.
        runCatching {
            val top = (getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager)
                ?.getRunningTasks(1)?.firstOrNull()?.topActivity
            appendLog("Host stopped; foreground=${top?.flattenToShortString() ?: "unknown"}")
        }
        mainHandler.removeCallbacks(pollConfiguration)
        // Unified keep-alive for every way the UI can leave (back to shell, home key, launching
        // another head-unit app, recents): park here so the controller/USB/iAP2 link outlives the
        // UI regardless of whether the system later destroys this singleTask Activity. Partial
        // overlays only trigger onPause, not onStop, so this does not park while still visible.
        // Idempotent with the park calls in showDiPlayHome/onDestroy.
        sessionLifecycle.parkForShell()
        super.onStop()
    }
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        refreshConfiguration(newConfig, ThemeModeDiagnostics.Source.CALLBACK)
        applyFullscreenMode()
        stageStatusView?.maxWidth = (resources.displayMetrics.widthPixels * 0.78f).toInt()
        hostLogView.scrollLogsToBottom()
        videoView?.post {
            val view = videoView ?: return@post
            scheduleDisplaySize(view.width, view.height)
        }
    }

    override fun onDestroy() {
        publishCarPlayPlaying(false)
        mainHandler.removeCallbacks(idleProcessExitRunnable)
        mainHandler.removeCallbacks(memBudgetCheckRunnable)
        if (swcOwner === this) swcOwner = null
        wheelGeneration++
        mainHandler.removeCallbacks(wheelWatch)
        detachWheelKeys()
        NaviClusterBroadcast.detach()
        notePicture(false)
        // Returning to the shell keeps the session. A destroy that is not sessionShutdown must
        // drop this Activity as owner so it cannot reconnect on a dead context.
        wheelProbe.shutdownNow()
        if (!sessionTeardownStarted.get()) {
            sessionLifecycle.parkForShell()
            airPlayCommandExecutor.shutdown()
            appsCatalogExecutor.shutdown()
            teardownExecutor.shutdown()
        }
        unregisterDeferredAdoptReceiver()
        resetSidePanel()
        runCatching { unregisterReceiver(s311NightReceiver) }
        nightModeController.pause()
        pictureBinding?.close()
        pictureBinding = null
        removeVideoSurfaceProbe()
        fallbackVideoView?.holder?.removeCallback(fallbackSurfaceCallback)
        homeMonitor?.stop()
        hostImmersion.clearBarGuard()
        mainHandler.removeCallbacks(hostDisplayLayout.applyDisplaySizeRunnable)
        mainHandler.removeCallbacks(hostLogView.expireOldLogLines)
        mainHandler.removeCallbacks(pollConfiguration)
        cancelWaitVideoTimeout()
        cancelFailureOverlayTimers()
        cancelReturnToShellFinish()
        videoSurfaceOwner.clear()
        hostVideoSurfaces.forgetTexture()
        fallbackVideoView = null
        fallbackVideoBounds = null
        sessionLog?.append("Activity destroyed")
        sessionLog?.close()
        if (crashDiagnosticLog === sessionLog) crashDiagnosticLog = null
        if (ActiveSessionLog.current === sessionLog) ActiveSessionLog.current = null
        sessionLog = null
        // P2: drop any remaining posted callbacks/messages on the main handler as a final safety net.
        mainHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    private fun buildContentView(): View {
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        val gestureLayer = View(this).apply {
            isClickable = true
            setOnTouchListener { view, event -> onHostTouch(view, event) }
        }
        val loading = com.android.systemui.carplay.host.CarPlayLoadingLayer(this)
        stageStatusView = loading.status
        stageStatusView?.text = hostChrome.friendlyStage(latestStage)
        stageStatusView?.maxWidth = (resources.displayMetrics.widthPixels * 0.78f).toInt()
        // KitKat / i.MX6 MUST use direct SurfaceView (never TextureView) for zero-copy VPU overlay.
        if (realSdkInt() <= Build.VERSION_CODES.KITKAT || smoothVideo || directSurfaceView) {
            installSurfaceViewOutput(root, index = 0)
            appendLog(
                if (smoothVideo) {
                    "Using SurfaceView video output from start: smooth video; picture adjustments unavailable"
                } else {
                    "Using SurfaceView video output from start: direct hardware overlay; picture adjustments unavailable"
                },
            )
        } else {
            val video = TextureView(this).apply {
                isOpaque = false
                surfaceTextureListener = textureListener
            }
            pictureBinding = CarPlayPicture.Binding(video)
            root.addView(video, FrameLayout.LayoutParams(-1, -1))
            videoView = video
            observeVideoWindow(video)
        }
        root.addView(loading, FrameLayout.LayoutParams(-1, -1))
        loading.showLoading(hostChrome.friendlyStage(latestStage))
        val cover = View(this).apply {
            setBackgroundColor(Color.BLACK)
            isClickable = false
            isFocusable = false
            visibility = View.GONE
        }
        videoCover = cover
        root.addView(cover, FrameLayout.LayoutParams(-1, -1))
        root.addView(gestureLayer, FrameLayout.LayoutParams(-1, -1))
        // Above the gesture layer: OEM button opens a centered app popup (apps load on open).
        systemAppsMenu = buildSystemAppsMenu(emptyList()).apply { visibility = View.GONE }
        root.addView(systemAppsMenu, FrameLayout.LayoutParams(-1, -1))
        gestureOverlay = gestureLayer
        loadingLayer = loading
        updateDebugOverlays()
        return root
    }

    internal fun wantsVideoFrameNotifications(): Boolean =
        !pictureVisible || loadingLayer?.visibility == View.VISIBLE

    // DiPlay's side panel: placed over the part of the stream CarPlay leaves black (placeSidePanel), so it
    // follows the video when it is letterboxed; touches elsewhere still reach the gesture layer and CarPlay.
    private fun buildSidePanel(): LinearLayout {
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            isClickable = true
            visibility = View.GONE
            setBackgroundColor(Color.rgb(16, 16, 18))
            setPadding(dp(24), dp(24), dp(24), dp(24))
        }
        panel.addView(android.widget.TextClock(this).apply {
            format24Hour = "HH:mm"
            format12Hour = "h:mm"
            textSize = 72f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
        })
        sidePanelBattery = TextView(this).apply {
            textSize = 30f
            setTextColor(Color.rgb(200, 200, 205))
            gravity = Gravity.CENTER
            setPadding(0, dp(24), 0, dp(32))
        }
        panel.addView(sidePanelBattery)
        panel.addView(Button(this).apply {
            text = getString(R.string.side_panel_full_screen)
            textSize = 22f
            isAllCaps = false
            setOnClickListener { showSidePanel(false) }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(64)))
        return panel
    }

    // The panel's strip of the stream, mapped through the video's layout in the window.
    internal fun placeSidePanel(viewWidth: Int, viewHeight: Int) {
        val panel = sidePanel ?: return
        val display = sessionDisplay ?: return
        val strip = display.viewAreas?.let { it.panelRect(it.current) } ?: return
        val content = contentRect(viewWidth, viewHeight)
        val scaleX = content.width / display.width
        val scaleY = content.height / display.height
        val left = Math.round(content.left + strip.originX * scaleX)
        val top = Math.round(content.top + strip.originY * scaleY)
        panel.layoutParams = FrameLayout.LayoutParams(
            Math.round(content.left + (strip.originX + strip.width) * scaleX) - left,
            Math.round(content.top + (strip.originY + strip.height) * scaleY) - top,
            // Stream coordinates are physical pixels, independent of the UI's reading direction.
            Gravity.TOP or Gravity.LEFT,
        ).apply { leftMargin = left; topMargin = top }
    }

    private fun showSidePanel(show: Boolean) {
        val areas = sessionDisplay?.viewAreas ?: return
        val view = videoView ?: return
        val split = isMultiWindowActive()
        val portrait = if (split) hostDisplayLayout.screenPortrait() else view.height > view.width
        val target = if (show) areas.sidePanel(portrait) else areas.indexFor(view.width, view.height, split, portrait)
        val sent = target != null && controller?.showViewArea(target) == true
        appendLog("Side panel ${if (show) "shown" else "hidden"}: view area $target sent=$sent")
        if (!sent || target == null) return
        areas.use(target)
        sidePanelShown = show
        sidePanel?.visibility = if (show) View.VISIBLE else View.GONE
        mainHandler.removeCallbacks(sidePanelTick)
        if (show) sidePanelTick.run()
        updateVideoLayout(view.width, view.height)
    }

    internal fun resetSidePanel() {
        sidePanelShown = false
        sidePanel?.visibility = View.GONE
        mainHandler.removeCallbacks(sidePanelTick)
    }

    // The battery shows only where DiPlay already reads it for the iPhone.
    private fun refreshSidePanel() {
        sidePanelBattery?.text = ""
    }

    internal fun mfiTargetLabel(target: MfiTarget): String = when (target) {
        MfiTarget.LOCAL -> getString(R.string.local_offline)
        MfiTarget.I2C -> getString(R.string.i2c)
        MfiTarget.REMOTE -> getString(R.string.remote)
    }

    internal fun manualHotspotSettingsError(): String? = wirelessSettings.manualHotspotSettingsError()
    internal fun updateHotspotStatus(status: CarPlayStatus) = wirelessSettings.updateHotspotStatus(status)
    private fun updateHotspotStatusBlock() = wirelessSettings.updateHotspotStatusBlock()

    private data class CanvasSupport(val supported: Boolean, val reason: String, val details: String)

    private fun largerCanvasSupport(display: AirPlayDisplayConfig): CanvasSupport =
        if (maxOf(display.widthPixels, display.heightPixels) > 3840 || minOf(display.widthPixels, display.heightPixels) > 2160) {
            CanvasSupport(false, "canvas_4k_limit", "Decoder capability check skipped: canvas exceeds enlargement limit")
        } else decoderCanvasSupport(display)

    private fun decoderCanvasSupport(display: AirPlayDisplayConfig): CanvasSupport = try {
        if (realSdkInt() < 21) {
            // API 19 has no codec capability query. Stay on the panel's own canvas.
            CanvasSupport(false, "legacy_decoder_capabilities", "Keep the native screen canvas on Android 4.4")
        } else {
        val mime = if (sessionHevc) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC
        // Match MediaCodec.createDecoderByType's first suitable decoder; do not silently force
        // an enlarged stream through a software decoder on a slower head unit.
        val decoder = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.firstOrNull {
            !it.isEncoder && it.supportedTypes.any { type -> type.equals(mime, ignoreCase = true) }
        }
        if (decoder == null) {
            CanvasSupport(false, "no_decoder", "Decoder capability mime=$mime result=no_decoder")
        } else {
            val hardware = if (realSdkInt() >= 29) decoder.isHardwareAccelerated
                else !decoder.name.startsWith("OMX.google.") && !decoder.name.startsWith("c2.android.")
            val video = decoder.getCapabilitiesForType(mime).videoCapabilities
            val sizeSupported = video?.isSizeSupported(display.widthPixels, display.heightPixels) == true
            val rateSupported = sizeSupported && video?.areSizeAndRateSupported(
                display.widthPixels, display.heightPixels, display.fps.toDouble()) == true
            val reason = when {
                !hardware -> "software_decoder"
                sessionHevc && hevcSoftwareDecoderEnabled -> "software_hevc_selected"
                video == null -> "no_video_capabilities"
                !sizeSupported -> "canvas_dimensions_unsupported"
                !rateSupported -> "frame_rate_unsupported"
                else -> "supported"
            }
            CanvasSupport(reason == "supported", reason,
                "Decoder capability codec=${decoder.name} mime=$mime hardware=$hardware " +
                    "sizeSupported=$sizeSupported rateSupported=$rateSupported " +
                    "widths=${video?.supportedWidths} heights=${video?.supportedHeights} " +
                    "alignment=${video?.widthAlignment}x${video?.heightAlignment} " +
                    "fpsRange=${video?.supportedFrameRates} result=$reason")
        }
        }
    } catch (error: Exception) {
        CanvasSupport(false, "capability_query_${error.javaClass.simpleName}",
            "Decoder capability query failed error=${error.javaClass.simpleName}")
    }

    private fun createAirPlayConfig(size: DisplaySize): AirPlayConfig = sessionCreateAirPlayConfig(size)

    internal fun sessionCreateAirPlayConfig(size: DisplaySize): AirPlayConfig {
        // The home settings page can change the name while this host stays alive.
        oemLabel = AirPlayPersistence.defaultOemLabel(this)
        val safeWidth = (size.width / 2 * 2).coerceAtLeast(2)
        val safeHeight = (size.height / 2 * 2).coerceAtLeast(2)
        val alignedSize = DisplaySize(safeWidth, safeHeight)
        val physical = resolvePhysicalSize(alignedSize)
        val knobPrimary = AndroidTvInputMode.shouldUseKnobAsPrimaryInput(this)
        val sessionFps = fps
        val baseDisplay = AirPlayDisplayConfig(
            widthPixels = alignedSize.width,
            heightPixels = alignedSize.height,
            widthPhysicalMm = physical.widthMm,
            heightPhysicalMm = physical.heightMm,
            fps = sessionFps,
            // Tell CarPlay to use its native knob/focus model on Android TV and other non-touch
            // hosts. Touch-capable head units remain touchscreen-primary.
            primaryInputDevice = if (knobPrimary) 3 else 1,
        )
        appendLog(
            "CarPlay primary input=${if (knobPrimary) "knob" else "touch"} " +
                "tv=${AndroidTvInputMode.isTelevision(this)} " +
                "touchscreen=${resources.configuration.touchscreen}",
        )
        val requestedResolutionPercent = displayScalePercent
        val requestedResolutionDisplay = CarPlayDisplayScale.applyPercent(baseDisplay, requestedResolutionPercent)
        var resolutionDisplay = requestedResolutionDisplay
        val requestedPercent = uiScalePercent
        var scaledDisplay = CarPlayUiScale.apply(resolutionDisplay, uiScalePercent)
        val candidate = scaledDisplay
        var support = when {
            uiScalePercent < CarPlayUiScale.DEFAULT && scaledDisplay === resolutionDisplay ->
                CanvasSupport(false, "canvas_4k_limit", "Decoder capability check skipped: canvas exceeds enlargement limit")
            uiScalePercent < CarPlayUiScale.DEFAULT || scaledDisplay.widthPixels > baseDisplay.widthPixels ||
                scaledDisplay.heightPixels > baseDisplay.heightPixels -> largerCanvasSupport(scaledDisplay)
            else -> CanvasSupport(true, "not_enlarging", "Decoder capability enlargement check not required")
        }
        var smallerUiFallback = false
        var resolutionFallback = false
        if (!support.supported && uiScalePercent < CarPlayUiScale.DEFAULT) {
            val failedCanvas = support
            smallerUiFallback = true
            uiScalePercent = CarPlayUiScale.DEFAULT
            AirPlayPersistence.saveUiScalePercent(this, uiScalePercent)
            scaledDisplay = resolutionDisplay
            appendLog("Larger CarPlay canvas unavailable reason=${failedCanvas.reason}; using Default icon and text size")
            // Removing the smaller-controls enlargement may leave a separately enlarged resolution.
            if (displayScalePercent > 100) {
                val resolutionSupport = largerCanvasSupport(scaledDisplay)
                support = resolutionSupport.copy(
                    reason = if (resolutionSupport.supported) failedCanvas.reason else resolutionSupport.reason,
                    details = "${failedCanvas.details}\n${resolutionSupport.details}",
                )
            }
        }
        if (!support.supported && displayScalePercent > 100) {
            resolutionFallback = true
            displayScalePercent = 100
            displayScaleTenths = CarPlayDisplayScale.DEFAULT_TENTHS
            AirPlayPersistence.saveDisplayScalePercent(this, displayScalePercent)
            AirPlayPersistence.saveDisplayScaleTenths(this, displayScaleTenths)
            resolutionDisplay = baseDisplay
            scaledDisplay = CarPlayUiScale.apply(resolutionDisplay, uiScalePercent)
            appendLog("Enlarged CarPlay resolution unavailable reason=${support.reason}; using 100%")
        }
        if (smallerUiFallback || resolutionFallback) {
            runOnUiThread {
                DiPlayDialog.toast(this,
                    getString(if (resolutionFallback) R.string.resolution_canvas_unsupported
                        else R.string.this_head_unit_cannot_use_the_smaller_size_at_this_resolut), true)
            }
        }
        // iOS decides whether Settings shows 智能缩放显示 from the reported physical size.
        // The negotiated frame rate stays at the saved value so the phone does not encode 60 fps.
        if (realSdkInt() <= 19) {
            val reported = CarPlaySmartDisplayZoom.force(scaledDisplay)
            if (reported != scaledDisplay) {
                appendLog(
                    "Smart Display Zoom ${scaledDisplay.widthPixels}x${scaledDisplay.heightPixels} " +
                        "${scaledDisplay.widthPhysicalMm}x${scaledDisplay.heightPhysicalMm}mm " +
                        "-> ${reported.widthPixels}x${reported.heightPixels} " +
                        "${reported.widthPhysicalMm}x${reported.heightPhysicalMm}mm fps=$sessionFps",
                )
                scaledDisplay = reported
                support = CanvasSupport(
                    true,
                    "smart_display_zoom",
                    "Forced the reported screen into the configuration iOS 26 uses for Smart Display Zoom",
                )
            }
        }
        appendLog("CarPlay size=${CarPlayUiScale.label(uiScalePercent)} canvas=${scaledDisplay.widthPixels}x${scaledDisplay.heightPixels}")
        val display = scaledDisplay.copy(
            safeArea = AirPlaySafeArea.toInsets(
                mapping = AirPlayPersistence.resolveSafeAreaRect(this, size.width, size.height),
                activityWidthPixels = size.width,
                activityHeightPixels = size.height,
                displayWidthPixels = scaledDisplay.widthPixels,
                displayHeightPixels = scaledDisplay.heightPixels,
            ),
            safeAreaDrawOutside = AirPlayPersistence.loadSafeAreaDrawOutside(this),
        )
        // A fixed dock, split-screen support or a turning screen declares several areas the car switches
        // between live. A session that starts in split screen sizes its canvas to that window, so it keeps
        // the plain canvas and one area for it.
        val inSplitScreen = isMultiWindowActive()
        val dock = CarPlayDock.load(this).also { sessionDock = it }
        // The whole screen and CarPlay's full window in each orientation: the system bars take their
        // place in both, so a remembered split window is sized against the window of its orientation.
        val screen = android.util.DisplayMetrics().also { windowManager.defaultDisplay.getRealMetrics(it) }
        val screenLong = maxOf(screen.widthPixels, screen.heightPixels)
        val screenShort = minOf(screen.widthPixels, screen.heightPixels)
        val (landscapeWindow, portraitWindow) = CarPlayRotation.turnedWindows(size.width, size.height,
            screen.widthPixels, screen.heightPixels)
        // Before DiPlay has seen a split window, expect one from the screen, its bars and Android's divider.
        val statusBar = systemDimension("status_bar_height")
        val navigationBar = systemDimension("navigation_bar_height")
        val divider = (systemDimension("docked_stack_divider_thickness") -
            2 * systemDimension("docked_stack_divider_insets")).coerceAtLeast(0)
        val splitWindow: (Boolean) -> Pair<Float, Float>? = { portrait ->
            if (SplitScreenSettings.enabled(this) && !inSplitScreen) {
                val window = if (portrait) portraitWindow else landscapeWindow
                val expected = SplitScreenSettings.expectedWindow(portrait, screenLong, screenShort,
                    statusBar, navigationBar, divider)
                SplitScreenSettings.ofWindow(SplitScreenSettings.window(this, portrait, expected),
                    if (portrait) screenShort else screenLong, if (portrait) screenLong else screenShort,
                    window.first, window.second)
            } else null
        }
        val longPixels = maxOf(display.widthPixels, display.heightPixels)
        val square = if (CarPlayRotation.enabled(this) && !inSplitScreen) {
            CarPlayRotation.squareSide(longPixels, CarPlayRotation.picture(this), sessionHevc, hevcSoftwareDecoderEnabled)
        } else null
        val canvas = if (square == null) display else {
            // The square keeps the plain canvas's pixel density, so CarPlay's scale (and "CarPlay size")
            // stays the same in both orientations; it has no room for the custom safe area.
            val longMm = if (display.widthPixels >= display.heightPixels) display.widthPhysicalMm else display.heightPhysicalMm
            val squareMm = longMm?.let { (it.toLong() * square / longPixels).toInt() }
            display.copy(widthPixels = square, heightPixels = square, widthPhysicalMm = squareMm,
                heightPhysicalMm = squareMm, viewArea = null, safeArea = null)
        }
        val viewAreas = if (square == null) {
            CarPlayViewAreas.build(display.widthPixels, display.heightPixels, listOf(
                CarPlayViewAreas.Screen(display.widthPixels, display.heightPixels, portrait = display.heightPixels > display.widthPixels),
            ), dock, splitWindow, startPortrait = display.heightPixels > display.widthPixels,
                sidePanel = SidePanelSettings.enabled(this), rightHandDrive = rightHandDrive)
        } else {
            val (landscape, portrait) = CarPlayRotation.turningAreas(square, size.width, size.height,
                screen.widthPixels, screen.heightPixels)
            CarPlayViewAreas.build(square, square, listOf(
                CarPlayViewAreas.Screen(landscape.first, landscape.second, portrait = false),
                CarPlayViewAreas.Screen(portrait.first, portrait.second, portrait = true),
            ), dock, splitWindow, startPortrait = size.height > size.width, sidePanel = SidePanelSettings.enabled(this),
                rightHandDrive = rightHandDrive)
        }
        pendingViewAreas = viewAreas
        val declared = if (viewAreas == null) canvas else canvas.copy(viewAreas = viewAreas.areas, initialViewArea = viewAreas.current)
        if (square != null) appendLog("Turning screen: square canvas ${square}x$square, areas ${viewAreas?.areas}")
        if (SplitScreenSettings.enabled(this) && !inSplitScreen) {
            appendLog("Split screen expected from status bar=$statusBar navigation bar=$navigationBar divider=$divider px")
        }
        val requestSummary = "Display request selected=${CarPlayUiScale.label(requestedPercent)} percent=$requestedPercent " +
            "surface=${size.width}x${size.height} resolution=${requestedResolutionPercent}% " +
            "base=${requestedResolutionDisplay.widthPixels}x${requestedResolutionDisplay.heightPixels} " +
            "candidate=${candidate.widthPixels}x${candidate.heightPixels} fps=$sessionFps " +
            "codec=${if (sessionHevc) "HEVC" else "H.264"} softwareHevc=$hevcSoftwareDecoderEnabled"
        val effectiveSummary = "Display effective percent=$uiScalePercent resolution=${displayScalePercent}% " +
            "canvas=${display.widthPixels}x${display.heightPixels} decision=${support.reason} " +
            "physical=${display.widthPhysicalMm}x${display.heightPhysicalMm}mm safeArea=${display.safeArea} " +
            "drawOutside=${display.safeAreaDrawOutside}"
        displayDiagnosticAttempt = DisplayDiagnosticSnapshot.begin(this, requestSummary, support.details, effectiveSummary)
        appendLog(requestSummary)
        appendLog(support.details)
        appendLog(effectiveSummary)
        return AirPlayConfig(
            deviceName = "CarDeck",
            deviceId = DiPlayBootstrap.deviceId(airPlayIdentity),
            btMac = DiPlayBluetooth.localAddress(this) ?: DiPlayBootstrap.deviceId(airPlayIdentity),
            sourceVersion = "950.7.1",
            main = declared,
            cluster = null,
            rightHandDrive = rightHandDrive,
            hevc = sessionHevc,
            microphone = microphoneAvailable,
            microphoneOpus = com.android.systemui.carplay.media.OpusEncoderSupport.isAvailable(),
            // iOS Wireless CarPlay mandates Opus in the offered audio formats; without it the
            // iPhone skips audio stream negotiation entirely (video-only SETUP) and keeps music
            // on the phone. API19 has no system Opus decoder, but the iPhone actually sends
            // AAC (which we decode) when Opus is declared — so advertise Opus regardless.
            opusAudioOutput = true,
            manufacturer = normalizedManufacturer(),
            model = normalizedModel(),
            oemLabel = AirPlayPersistence.defaultOemLabel(this),
            icons = listOf(loadAirPlayIcon()),
            mainBufferedAudio = AirPlayPersistence.loadMainBufferedAudio(this),
        )
    }

    private fun loadAirPlayIcon(): AirPlayIcon =
        // CarPlay OEM entry: opens the head-unit app list. Packaged app-grid icon +
        // oemIconLabel ("车机应用"); iOS always shows this slot.
        CarPlaySessionFactory.loadAirPlayIcon(this)

    private fun currentActivitySize(): DisplaySize? {
        val view = videoView
        if (view != null && view.width > 0 && view.height > 0) {
            return DisplaySize(view.width, view.height)
        }
        return activeDisplaySize
    }

    private fun resolvePhysicalSize(size: DisplaySize): AirPlayPhysicalSizeMm =
        AirPlayDisplaySettings.resolvePhysicalSizeMm(
            currentWidthPixels = size.width,
            currentHeightPixels = size.height,
            maximumWidthPixels = maxOf(maximumDetectedWidthPixels, size.width),
            maximumHeightPixels = maxOf(maximumDetectedHeightPixels, size.height),
            referenceMillimeters = widthPhysicalMm,
            basis = physicalSizeBasis,
        )

    private fun refreshDisplaySizeAfterLayout() {
        videoView?.post {
            val view = videoView ?: return@post
            scheduleDisplaySize(view.width, view.height)
        }
    }

    private fun normalizedManufacturer(): String =
        manufacturer.trim().ifBlank { AirPlayPersistence.DEFAULT_MANUFACTURER }

    private fun normalizedModel(): String =
        model.trim().ifBlank { AirPlayPersistence.DEFAULT_MODEL }

    private fun adoptBackgroundSession(): Boolean = sessionLifecycle.adopt()


    private fun startCarPlay(size: DisplaySize) = sessionLifecycle.start(size)

    private fun createSessionListener(controllerGeneration: Int) =
        sessionLifecycle.createSessionListener(controllerGeneration)

    private fun createStatusReporter(controllerGeneration: Int) =
        sessionLifecycle.createStatusReporter(controllerGeneration)


    private fun refreshConfiguration(
        newConfig: Configuration = resources.configuration,
        source: ThemeModeDiagnostics.Source,
    ) {
        if (lastConfiguration == newConfig) {
            logThemeState(source, newConfig)
            return
        }
        // resources.configuration is mutated in place, so keep a copy to compare against.
        lastConfiguration = Configuration(newConfig)
        nightModeDiagnosticSource = source
        try {
            followSystemNight(newConfig.uiMode)?.let { nightModeController.systemChanged(it) }
        } finally {
            nightModeDiagnosticSource = ThemeModeDiagnostics.Source.CARPLAY_MODE
        }
        logThemeState(source, newConfig)
    }

    internal fun logThemeState(source: ThemeModeDiagnostics.Source, configuration: Configuration) {
        themeDiagnostics.observe(
            source, configuration.uiMode, darkMode, activeAirPlaySession != null, SystemClock.elapsedRealtime(),
        )?.let(::appendLog)
    }

    internal fun syncAirPlayDarkMode(source: ThemeModeDiagnostics.Source) {
        val session = activeAirPlaySession
        val night = nightModeController.night
        darkMode = night
        if (session == null) {
            appendLog("THEME_DIAGNOSTIC request source=${source.label} applied=${if (night) "dark" else "light"} sessionActive=false")
            return
        }
        airPlayCommandExecutor.execute {
            try {
                val sent = session.setNightMode(night)
                // A successful write does not prove the iPhone changed its appearance.
                appendLog(
                    "THEME_DIAGNOSTIC send source=${source.label} applied=${if (night) "dark" else "light"} commandWritten=$sent",
                )
                AppLog.i(
                    TAG,
                    "AirPlay dark mode=${if (night) "dark" else "light"} eventChannelReady=$sent",
                )
            } catch (error: Throwable) {
                val failureClass = error.javaClass.simpleName.take(64)
                    .filter { it.isLetterOrDigit() || it == '_' || it == '$' }
                    .ifEmpty { "unknown" }
                appendLog("THEME_DIAGNOSTIC send source=${source.label} failureClass=$failureClass")
                AppLog.w(TAG, "Could not send AirPlay dark mode update", error)
            }
        }
    }

    internal fun audioCaptureDirectory(): File? {
        if (!File(filesDir, AUDIO_CAPTURE_MARKER).isFile) return null
        return File(filesDir, AUDIO_CAPTURE_DIRECTORY)
    }

    private fun scheduleDisplaySize(width: Int, height: Int) = sessionScheduleDisplaySize(width, height)

    internal fun sessionScheduleDisplaySize(width: Int, height: Int) =
        hostDisplayLayout.scheduleDisplaySize(width, height)

    internal fun isMultiWindowActive(): Boolean {
        return false
    }

    @Suppress("DEPRECATION")
    internal fun displayRotation(): Int = videoView?.display?.rotation ?: windowManager.defaultDisplay.rotation

    internal fun contentRect(viewWidth: Int, viewHeight: Int) =
        hostDisplayLayout.contentRect(viewWidth, viewHeight)

    private fun updateVideoLayout(viewWidth: Int, viewHeight: Int) = sessionUpdateVideoLayout(viewWidth, viewHeight)

    internal fun sessionUpdateVideoLayout(viewWidth: Int, viewHeight: Int) =
        hostDisplayLayout.updateVideoLayout(viewWidth, viewHeight)

    internal fun maybeStartCarPlay() = sessionLifecycle.maybeStart()


    private fun reconnectAfterLoss(reason: String, startupFailure: WirelessStartupFailure? = null) =
        sessionLifecycle.reconnectAfterLoss(reason, startupFailure)


    /** Full-stack fallback when an AirPlay-only reconnect is unavailable. */
    internal fun restartCarPlay(reason: String) = sessionLifecycle.restart(reason)


    private fun showDiPlayHome() {
        // Park immediately, before this Activity leaves: waiting until onDestroy leaves a window
        // (onStop..onDestroy) where the USB link can be torn down. Swap the owner to the parked
        // session now so the controller/USB/iAP2 link outlives the UI. Idempotent with the
        // parkForShell call in onDestroy.
        sessionLifecycle.parkForShell()
        controller?.sendTouch(emptyList())
        returnToDiPlay()
    }

    /** Keep a timed-out sink visible to surface teardown until its codecs have actually been released. */
    internal fun closeRetiringSink(owner: AndroidMediaSink) {
        owner.close()
        val owners = retiringSinks
        owner.whenVideoReleased { owners.remove(owner) }
        // Preserve bounded teardown sequencing without blocking the UI or forgetting a live worker.
        owner.awaitVideoReleased(sinkReleaseWaitMillis)
    }

    internal fun launchHeadUnitApp(app: CarAppCatalog.App) {
        // Opening another app backgrounds Host; do not cover it with the centre-map card.
        try {
            app.launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            startActivity(app.launch)
        } catch (e: Exception) {
            appendLog("Could not launch ${app.label}: ${e.javaClass.simpleName}")
        }
    }

    private fun buildSystemAppsMenu(apps: List<CarAppCatalog.App>): View =
        hostChrome.buildSystemAppsMenu(apps)

    private fun replaceSystemAppsMenu(apps: List<CarAppCatalog.App>) =
        hostChrome.replaceSystemAppsMenu(apps)

    internal fun openSystemAppsMenu() = hostChrome.openSystemAppsMenu()

    private fun closeSystemAppsMenu() = hostChrome.closeSystemAppsMenu()

    private fun closePicturePanel() = hostChrome.closePicturePanel()

    /** Leave CarPlay and show the DiPlay shell. Settings are edited there, never in Host. */
    internal fun returnToDiPlay(finishHost: Boolean = false) {
        val keepWarmInBackground = !finishHost &&
            !sessionTeardownStarted.get() &&
            (activeAirPlaySession != null || (controller != null && controller?.isClosed() != true))
        sessionLifecycle.parkForShell()
        cancelTemporarySystemBars()
        closeSystemAppsMenu()
        controller?.sendTouch(emptyList())
        CarPlayHomeNavigator.returnToHome(this)
        cancelReturnToShellFinish()
        if (keepWarmInBackground) {
            // Keep this singleTask host warm in the background so returning to CarPlay reuses
            // the Activity/view hierarchy and resumes decoding immediately without full recreation.
            appendLog("Host moved to background with live session; keeping host warm for fast resume")
            return
        }
        // Only finish the host when no live session is kept (session ended / error / explicit close).
        val finishTask = Runnable {
            returnToShellFinish = null
            if (!isFinishing && !isDestroyed) finish()
        }
        returnToShellFinish = finishTask
        mainHandler.postDelayed(finishTask, 150L)
    }

    /**
     * Startup cannot recover on this host. Present an actionable failure panel with Retry and
     * Back Home instead of leaving a pure black screen.
     */
    internal fun returnAfterStartupFailure(message: String) {
        if (hasActiveCarPlaySession()) {
            mainHandler.post { if (!isDestroyed) clearFailureAndRetryOverlaysOnConnected() }
            return
        }
        if (!startupFailurePresented.compareAndSet(false, true)) return
        mainHandler.post {
            if (isDestroyed) return@post
            appendLog("startup failed; scheduling failure panel: $message")
            scheduleFailureOverlayIfNoActiveSession(hostChrome.friendlyStage(message))
        }
    }

    private fun shutdown(terminateProcess: Boolean, reason: String, completion: () -> Unit = {}) =
        sessionShutdown(terminateProcess, reason, completion)

    internal fun sessionShutdown(terminateProcess: Boolean, reason: String, completion: () -> Unit = {}) {
        wheelGeneration++
        mainHandler.removeCallbacks(wheelWatch)
        detachWheelKeys()
        if (!shuttingDown.compareAndSet(false, true)) { completion(); return }
        sessionTeardownStarted.set(true)
        resetSidePanel()
        wirelessStartup.disconnected()
        wirelessStartup.bumpGeneration()
        mainHandler.removeCallbacks(hostDisplayLayout.applyDisplaySizeRunnable)
        val oldController = controller
        val oldSink = sink
        CarPlayMediaKeys.detach(oldController)
        CarPlayBackgroundSession.clear(oldController)
        controller = null
        oldSink?.let(retiringSinks::add)
        sink = null
        sessionDisplay = null
        AppLog.i(TAG, "shutdown reason=$reason terminateProcess=$terminateProcess")
        teardownExecutor.execute {
            oldController?.close()
            val clean = oldController?.awaitClosed(CONTROLLER_CLOSE_TIMEOUT_MILLIS) ?: true
            oldSink?.let(::closeRetiringSink)
            airPlayCommandExecutor.shutdown()
            appsCatalogExecutor.shutdown()
            if (terminateProcess) {
                applicationContext.stopService(Intent(applicationContext, CarPlayWirelessService::class.java))
            }
            AppLog.i(TAG, "shutdown complete clean=$clean")
            applicationContext.stopService(Intent(applicationContext, DiPlaySessionService::class.java))
            teardownExecutor.shutdown()
            mainHandler.post { completion() }
            if (terminateProcess) Process.killProcess(Process.myPid())
        }
    }

    private fun observeVideoWindow(texture: TextureView) {
        val probe = object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                if (!texture.isAttachedToWindow) return true
                removeVideoSurfaceProbe()
                if (isDestroyed || videoView !== texture) return true
                val mode = carPlayVideoSurfaceMode(texture.isHardwareAccelerated, smoothVideo, directSurfaceView)
                appendLog("Video output mode=$mode windowHardwareAccelerated=${texture.isHardwareAccelerated} " +
                    "smoothVideo=$smoothVideo directSurfaceView=$directSurfaceView")
                if (mode == CarPlayVideoSurfaceMode.TEXTURE) return true
                useFallbackVideoSurface(texture)
                return false // Measure the replacement before drawing the software window.
            }
        }
        videoSurfaceProbe = probe
        texture.viewTreeObserver.addOnPreDrawListener(probe)
    }

    private fun removeVideoSurfaceProbe() {
        val probe = videoSurfaceProbe ?: return
        videoView?.viewTreeObserver?.takeIf { it.isAlive }?.removeOnPreDrawListener(probe)
        videoSurfaceProbe = null
    }

    private fun useFallbackVideoSurface(texture: TextureView) {
        val root = texture.parent as? FrameLayout ?: return
        val index = root.indexOfChild(texture)
        pictureBinding?.close()
        pictureBinding = null
        // Detach our wrapper before removing its TextureView; a late destruction callback
        // must not clear the framework-owned replacement surface.
        videoSurfaceOwner.clear()
        hostVideoSurfaces.forgetTexture()
        texture.surfaceTextureListener = null
        val layoutParams = texture.layoutParams
        root.removeView(texture)
        installSurfaceViewOutput(root, index, layoutParams)
        showVideoLoading()
        appendLog(when {
            smoothVideo ->
                "Using SurfaceView video output: smooth video, frames shown at the iPhone's frame time + a delay " +
                    "starting at ${smoothVideoDelayMillis(fps)} ms; picture adjustments unavailable"
            directSurfaceView ->
                "Using SurfaceView video output: direct hardware overlay (low CPU/GPU overhead); picture adjustments unavailable"
            else ->
                "Using SurfaceView video output: window has no hardware acceleration; picture adjustments unavailable"
        })
    }

    /** Places a SurfaceView video viewport into [root] at [index] (KitKat default / smooth path). */
    private fun installSurfaceViewOutput(
        root: FrameLayout,
        index: Int,
        layoutParams: ViewGroup.LayoutParams = FrameLayout.LayoutParams(-1, -1),
    ) {
        val viewport = FrameLayout(this).apply { clipChildren = true }
        val surfaceView = SurfaceView(this)
        videoView = viewport
        fallbackVideoView = surfaceView
        surfaceView.holder.addCallback(fallbackSurfaceCallback)
        viewport.addView(surfaceView, FrameLayout.LayoutParams(-1, -1))
        viewport.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            val width = right - left
            val height = bottom - top
            updateVideoLayout(width, height)
            if (width != oldRight - oldLeft || height != oldBottom - oldTop) {
                scheduleDisplaySize(width, height)
            }
        }
        root.addView(viewport, index, layoutParams)
    }

    /** A dimension of the platform's own resources in pixels, or 0 when this build has none by [name]. */
    private fun systemDimension(name: String): Int {
        val id = resources.getIdentifier(name, "dimen", "android")
        return if (id != 0) runCatching { resources.getDimensionPixelSize(id) }.getOrDefault(0) else 0
    }

    internal fun markFirstFrameEntry(reused: Boolean) {
        firstFrameEnteredAtNs = System.nanoTime()
        firstFrameSurfaceAtNs = 0L
        firstFrameReusedSession = reused
        firstFrameLoggedForEntry = false
    }

    internal fun attachSurface(surface: Surface) {
        pendingMainSurface = surface
        if (!firstFrameLoggedForEntry && firstFrameSurfaceAtNs == 0L) {
            firstFrameSurfaceAtNs = System.nanoTime()
        }
        sink?.setSurface(SCREEN_TYPE_MAIN, surface)
    }

    /** Rebinds a SurfaceView created before a background session was adopted. */
    internal fun attachCurrentVideoSurface() {
        val surface = currentSurface ?: pendingMainSurface ?: return
        attachSurface(surface)
    }

    /** Temporary reveal without persisting bar visibility or changing AirPlay's negotiated size. */
    internal fun showTemporarySystemBars(): Boolean = hostImmersion.showTemporarySystemBars()

    private fun cancelTemporarySystemBars() = hostImmersion.cancelTemporarySystemBars()

    private fun onHostTouch(view: View, event: MotionEvent): Boolean =
        hostTouchGestures.onHostTouch(view, event)

    internal fun onScreenStreamStateChanged(generation: Int, type: Int, active: Boolean) {
        runOnUiThread {
            if (shuttingDown.get() || generation != wirelessStartup.generation) return@runOnUiThread
            if (active) {
                activeScreenStreamTypes.add(type)
            } else {
                activeScreenStreamTypes.remove(type)
            }
            appendLog("Screen stream state: type=$type active=$active generation=$generation")
            updateDebugOverlays()
        }
    }


    internal fun setConnectionStage(message: String, exact: Boolean = false) =
        hostChrome.setConnectionStage(message, exact)

    internal fun setFailedConnectionStage(message: String) =
        hostChrome.setFailedConnectionStage(message)

    internal fun updateDebugOverlays() = hostChrome.updateDebugOverlays()

    /**
     * Keep the video surface uncovered while waiting for the first decoded frame.
     * Never shows a loading animation or an opaque cover over the picture.
     */
    internal fun showVideoLoading() {
        if (hasRecentRenderedFrame()) {
            dismissOverlayForLiveFrame("showVideoLoading")
            return
        }
        val layer = loadingLayer as? com.android.systemui.carplay.host.CarPlayLoadingLayer
        val recovering = pictureVisible && loadingLayer?.visibility != View.VISIBLE
        notePicture(false)
        controller?.reportEveryVideoFrame = true
        videoCover?.visibility = View.GONE
        if (layer != null) {
            layer.showLoading(hostChrome.friendlyStage(latestStage))
        } else {
            loadingLayer?.visibility = View.GONE
        }
        gestureOverlay?.visibility = View.VISIBLE
        if (recovering) appendLog("Loading layer shown; waiting for the next decoded frame")
        armWaitVideoTimeout()
        mainHandler.removeCallbacks(liveVideoOverlayGuard)
        mainHandler.postDelayed(liveVideoOverlayGuard, LIVE_FRAME_GUARD_TICK_MS)
    }

    internal fun hideVideoLoading() {
        cancelWaitVideoTimeout()
        cancelFailureOverlayTimers()
        mainHandler.removeCallbacks(liveVideoOverlayGuard)
        lastRenderedFrameAtMs = SystemClock.uptimeMillis()
        waitVideoRetries = 0
        val covered = loadingLayer?.visibility == View.VISIBLE || videoCover?.visibility == View.VISIBLE
        notePicture(true)
        publishCarPlayPlaying(true)
        controller?.reportEveryVideoFrame = false
        videoCover?.visibility = View.GONE
        (loadingLayer as? com.android.systemui.carplay.host.CarPlayLoadingLayer)?.hideOverlay()
            ?: run { loadingLayer?.visibility = View.GONE }
        gestureOverlay?.visibility = View.VISIBLE
        AppLog.i("CARPLAY.state", "CARPLAY.state to=PLAYING reason=first_frame_rendered")
        if (!firstFrameLoggedForEntry) {
            firstFrameLoggedForEntry = true
            val nowNs = System.nanoTime()
            val totalMs = if (firstFrameEnteredAtNs > 0L) {
                ((nowNs - firstFrameEnteredAtNs) / 1_000_000L).coerceAtLeast(0L)
            } else -1L
            val fromSurfaceMs = if (firstFrameSurfaceAtNs > 0L) {
                ((nowNs - firstFrameSurfaceAtNs) / 1_000_000L).coerceAtLeast(0L)
            } else -1L
            val line = "CARPLAY.firstFrame elapsedMs=$totalMs fromSurfaceMs=$fromSurfaceMs reused=$firstFrameReusedSession"
            AppLog.i("CARPLAY.firstFrame", line)
            appendLog(line)
        }
        mainHandler.removeCallbacks(memBudgetCheckRunnable)
        mainHandler.postDelayed(memBudgetCheckRunnable, 2_500L)
        if (covered) appendLog("Loading layer hidden; frame visible")
    }

    /** True while an AirPlay session is active on this host or its live controller. */
    internal fun hasActiveCarPlaySession(): Boolean =
        activeAirPlaySession != null ||
            controller?.currentActiveSession() != null ||
            CarPlayBackgroundSession.active

    internal fun cancelFailureOverlayTimers() {
        pendingFailureOverlayRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingFailureOverlayRunnable = null
        autoDismissFailureOverlayRunnable?.let { mainHandler.removeCallbacks(it) }
        autoDismissFailureOverlayRunnable = null
    }

    /**
     * Immediately dismisses any failure / retrying overlay once CarPlay is Connected with an
     * active session so a stale "连接失败 / 重试中" layer can never sit on top of live video.
     */
    internal fun clearFailureAndRetryOverlaysOnConnected() {
        cancelFailureOverlayTimers()
        startupFailurePresented.set(false)
        val layer = loadingLayer as? com.android.systemui.carplay.host.CarPlayLoadingLayer
        if (layer != null) {
            if (layer.isFailureVisible() || pictureVisible || hasRecentRenderedFrame()) {
                layer.hideOverlay()
                gestureOverlay?.visibility = View.VISIBLE
            }
        } else if (pictureVisible || hasRecentRenderedFrame()) {
            loadingLayer?.visibility = View.GONE
            gestureOverlay?.visibility = View.VISIBLE
        }
    }

    /**
     * Schedules the failure overlay after a 3-second grace window: only shows when the connection
     * is genuinely Failed and no active session exists after 3 seconds, then auto-dismisses 5
     * seconds later.
     */
    internal fun scheduleFailureOverlayIfNoActiveSession(reason: String) {
        if (isFinishing || isDestroyed || shuttingDown.get()) return
        if (hasRecentRenderedFrame()) {
            dismissOverlayForLiveFrame("scheduleFailureOverlay")
            return
        }
        if (hasActiveCarPlaySession()) {
            clearFailureAndRetryOverlaysOnConnected()
            return
        }
        cancelFailureOverlayTimers()
        val generation = wirelessStartup.generation
        val task = Runnable {
            pendingFailureOverlayRunnable = null
            if (isFinishing || isDestroyed || shuttingDown.get()) return@Runnable
            if (generation != wirelessStartup.generation) return@Runnable
            if (hasRecentRenderedFrame()) {
                dismissOverlayForLiveFrame("scheduleFailureOverlay_timer")
                return@Runnable
            }
            if (hasActiveCarPlaySession()) {
                clearFailureAndRetryOverlaysOnConnected()
                return@Runnable
            }
            showConnectionFailure(reason)
        }
        pendingFailureOverlayRunnable = task
        mainHandler.postDelayed(task, FAILURE_OVERLAY_GRACE_MS)
    }

    internal fun armWaitVideoTimeout() {
        cancelWaitVideoTimeout()
        val generation = wirelessStartup.generation
        val task = Runnable {
            waitVideoTimeoutRunnable = null
            if (pictureVisible || shuttingDown.get() || isFinishing || isDestroyed) return@Runnable
            if (generation != wirelessStartup.generation) return@Runnable
            if (hasRecentRenderedFrame()) {
                dismissOverlayForLiveFrame("waitVideoTimeout")
                return@Runnable
            }
            if (waitVideoRetries < com.android.systemui.carplay.orchestration.CarPlayConnectionState.MAX_RETRIES) {
                waitVideoRetries += 1
                AppLog.w("CARPLAY.state", "CARPLAY.state wait_video_timeout retry=$waitVideoRetries")
                sink?.refreshPicture(SCREEN_TYPE_MAIN, force = true)
                setConnectionStage("等待视频画面，正在重试 ($waitVideoRetries/2)...", exact = true)
                armWaitVideoTimeout()
            } else {
                scheduleFailureOverlayIfNoActiveSession("等待视频首帧超时，请检查连接后重试")
            }
        }
        waitVideoTimeoutRunnable = task
        mainHandler.postDelayed(
            task,
            com.android.systemui.carplay.orchestration.CarPlayConnectionState.STEP_TIMEOUT_MS,
        )
    }

    internal fun cancelWaitVideoTimeout() {
        waitVideoTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        waitVideoTimeoutRunnable = null
    }

    /** Alias kept for callers/tests referencing video failure presentation. */
    internal fun showVideoFailure(reason: String) = showConnectionFailure(reason)

    internal fun showConnectionFailure(reason: String) {
        if (hasRecentRenderedFrame()) {
            dismissOverlayForLiveFrame("showConnectionFailure")
            return
        }
        if (hasActiveCarPlaySession()) {
            clearFailureAndRetryOverlaysOnConnected()
            return
        }
        cancelWaitVideoTimeout()
        cancelFailureOverlayTimers()
        notePicture(false)
        publishCarPlayPlaying(false)
        controller?.reportEveryVideoFrame = true
        videoCover?.visibility = View.GONE
        gestureOverlay?.visibility = View.GONE
        AppLog.w("CARPLAY.state", "CARPLAY.state to=FAILED reason=$reason")
        val layer = loadingLayer as? com.android.systemui.carplay.host.CarPlayLoadingLayer
        if (layer != null) {
            layer.bringToFront()
            layer.showFailure(
                reason = reason,
                onRetry = { manualReconnectFromFailure() },
                onBackHome = { returnToDiPlay(finishHost = true) },
            )
        } else {
            loadingLayer?.visibility = View.VISIBLE
        }
        mainHandler.removeCallbacks(liveVideoOverlayGuard)
        mainHandler.postDelayed(liveVideoOverlayGuard, LIVE_FRAME_GUARD_TICK_MS)
        val autoHide = Runnable {
            autoDismissFailureOverlayRunnable = null
            if (isFinishing || isDestroyed) return@Runnable
            val currentLayer = loadingLayer as? com.android.systemui.carplay.host.CarPlayLoadingLayer
            if (currentLayer != null && currentLayer.isFailureVisible()) {
                currentLayer.hideOverlay()
                gestureOverlay?.visibility = View.VISIBLE
                appendLog("Failure overlay auto-dismissed after ${FAILURE_OVERLAY_AUTO_DISMISS_MS}ms")
            }
        }
        autoDismissFailureOverlayRunnable = autoHide
        mainHandler.postDelayed(autoHide, FAILURE_OVERLAY_AUTO_DISMISS_MS)
    }

    internal fun manualReconnectFromFailure() {
        startupFailurePresented.set(false)
        waitVideoRetries = 0
        wirelessStartup.manualRetry()
        showVideoLoading()
        if (controller != null && CarPlayBackgroundSession.isOwner(this)) {
            sessionLifecycle.restart("正在重新连接 CarPlay")
        } else {
            sessionLifecycle.maybeStart()
        }
    }

    private fun publishCarPlayPlaying(playing: Boolean) {
        runCatching {
            android.provider.Settings.System.putInt(
                contentResolver,
                KEY_CARPLAY_PLAYING,
                if (playing) 1 else 0,
            )
        }
    }

    private fun checkCarPlayMemoryBudget() {
        runCatching {
            val info = android.os.Debug.MemoryInfo()
            android.os.Debug.getMemoryInfo(info)
            val pssKb = info.totalPss
            val pssMb = pssKb / 1024f
            if (pssKb > CARPLAY_PSS_LIMIT_MB * 1024) {
                AppLog.w(
                    TAG,
                    String.format(
                        Locale.US,
                        "MEM.carplay pss=%.1f limit=%d pssKb=%d",
                        pssMb,
                        CARPLAY_PSS_LIMIT_MB,
                        pssKb,
                    ),
                )
            }
        }
    }

    private fun notePicture(visible: Boolean) {
        val me = System.identityHashCode(this)
        if (visible) {
            pictureOwner = me
            pictureVisible = true
        } else if (pictureOwner == me || pictureOwner == 0) {
            pictureVisible = false
            if (pictureOwner == me) pictureOwner = 0
        }
    }

    internal fun appendLog(message: String) {
        val safe = DiagnosticRedactor.redact(message) ?: return
        sessionLog?.append(formattedLogLine(safe, System.currentTimeMillis()))
    }

    internal fun appendFileLog(message: String) {
        sessionLog?.append(formattedLogLine(message, System.currentTimeMillis()))
    }

    internal fun formattedLogLine(message: String, nowMillis: Long): String =
        "${SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date(nowMillis))}  $message"

    private fun initializeSessionLog() {
        val logFile = File(File(filesDir, "logs"), "diplay.log")
        val activeLog = SessionLogFile(logFile)
        runCatching {
            activeLog.reset(
                "DiPlay log started " +
                    "${SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())} " +
                    "pid=${Process.myPid()} path=${logFile.absolutePath}",
            )
        }
        sessionLog = activeLog
        crashDiagnosticLog = activeLog
        ActiveSessionLog.current = activeLog
    }

    /**
     * Records uncaught exceptions into the diagnostic log before the process dies, so
     * crash-class issues can be triaged from the exported report without adb. The previous
     * default handler still runs, preserving the normal crash flow. See issue #106.
     */
    private fun installCrashDiagnostics() {
        if (Thread.getDefaultUncaughtExceptionHandler() is DiPlayCrashHandler) return
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler(DiPlayCrashHandler(previous))
    }

    private class DiPlayCrashHandler(
        private val next: Thread.UncaughtExceptionHandler?,
    ) : Thread.UncaughtExceptionHandler {
        private val reported = AtomicBoolean(false)

        override fun uncaughtException(thread: Thread, error: Throwable) {
            if (reported.compareAndSet(false, true)) {
                runCatching {
                    val trace = error.safeStackTrace().lineSequence().take(40).joinToString("\n")
                    crashDiagnosticLog?.append(
                        "FATAL thread=${thread.name} " +
                            "${error.javaClass.name}: ${error.message}\n$trace",
                    )
                }
            }
            runCatching { next?.uncaughtException(thread, error) }
        }
    }

    internal fun syncFullscreenChrome() = applyFullscreenMode()

    private fun applyFullscreenMode() = hostImmersion.applyFullscreenMode()

    internal fun dp(value: Int): Int = com.android.systemui.carplay.ui.LayoutMetrics.dp(this, value)

    internal fun CarPlayStatus.describe(): String =
        CarPlayConnectText.describe(this@CarPlayHostActivity, this, wirelessHotspotMode, wirelessEnabled)

    internal companion object {
        @Volatile private var swcOwner: CarPlayHostActivity? = null
        fun applySwcFromS311() { swcOwner?.applySwcSettings() }
        /** A frame is on the host surface right now. Cleared when that host's surface goes away. */
        @JvmStatic var pictureVisible = false
        private var pictureOwner = 0
        const val SIDE_PANEL_REFRESH_MILLIS = 5_000L
        const val TAG = "xcertplay"
        const val KEY_CARPLAY_PLAYING = "cardeck_carplay_playing"
        // Show failure overlay only when genuinely failed with no active session for 3s; auto-dismiss after 5s.
        const val FAILURE_OVERLAY_GRACE_MS = 3_000L
        const val FAILURE_OVERLAY_AUTO_DISMISS_MS = 5_000L
        // A frame decoded within this window proves the stream is live, so no cover may stay on top.
        const val LIVE_FRAME_GUARD_WINDOW_MS = 1_200L
        const val LIVE_FRAME_GUARD_TICK_MS = 400L
        const val IDLE_PROCESS_EXIT_MILLIS = 30_000L
        private const val WHEEL_WATCH_MILLIS = 1_000L
        const val CARPLAY_PSS_LIMIT_MB = 40
        const val SCREEN_TYPE_MAIN = 110
        // On the teardown thread: bounded sequencing wait. Release notification retains ownership beyond
        // this budget when a codec is still busy.
        const val SINK_RELEASE_WAIT_MILLIS = 2_000L
        private const val CENTER_MAP_IDLE_MILLIS = 3_000L // a reconnect is quicker; a session end is not
        const val DISPLAY_CHANGE_DEBOUNCE_MILLIS = 500L
        const val CONFIGURATION_POLL_INTERVAL_MILLIS = 2_000L
        const val RECONNECT_DELAY_MILLIS = 2_000L
        const val IAP_TUNNEL_RECONNECT_DELAY_MILLIS = 15_000L
        const val CONTROLLER_CLOSE_TIMEOUT_MILLIS = 4_000L
        const val AUDIO_CAPTURE_MARKER = "audio-capture.enabled"
        const val AUDIO_CAPTURE_DIRECTORY = "audio-captures"
        /**
         * Process-global target for [DiPlayCrashHandler]. Kept off the activity instance so the
         * default uncaught-exception handler never retains a destroyed activity. See issue #106.
         */
        @Volatile
        private var crashDiagnosticLog: SessionLogFile? = null
        const val PROTOCOL_TRACE_PREFIX = "TRACE "
        const val SETTINGS_SWIPE_DISTANCE_DP = 40
        const val SETTINGS_SWIPE_DIRECTION_RATIO = 1.05f
        val MENU_BACKGROUND = Color.rgb(12, 16, 19)
        val MENU_SECONDARY = Color.rgb(170, 180, 190)
        val MENU_ACCENT = Color.rgb(127, 205, 154)
        val MENU_ACCENT_TRACK = Color.rgb(78, 143, 102)
        val MENU_TRACK_OFF = Color.rgb(64, 74, 80)
        val MENU_BUTTON_TEXT = Color.rgb(8, 17, 11)
        val MENU_DANGER = Color.rgb(190, 45, 45)
        val NO_VIDEO_BACKGROUND = Color.rgb(0x16, 0x16, 0x18)
    }

    internal data class DisplaySize(val width: Int, val height: Int)
}

