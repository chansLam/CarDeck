package com.android.systemui.carplay.host

import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbManager
import android.os.Handler
import android.os.Looper
import com.android.systemui.carplay.AirPlayPersistence
import com.android.systemui.carplay.CarPlayHostActivity
import com.android.systemui.carplay.CarPlayConnectService
import com.android.systemui.carplay.DiPlayPreferences
import com.android.systemui.carplay.connect.ConnectBroadcasts
import com.android.systemui.carplay.orchestration.CarPlayConnectionMode
import com.android.systemui.carplay.orchestration.CarPlayConnectionPolicy
import com.android.systemui.carplay.orchestration.CarPlayTransport
import com.android.systemui.carplay.xcertplay.transport.IphoneUsbHost
import com.android.systemui.carplay.xcertplay.transport.IphoneUsbMatcher
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Process-level watcher that re-establishes a CarPlay link after the iPhone disappears and comes
 * back (ignition off/on at quick resume, USB power glitch, or a wireless hotspot drop), without the
 * driver having to tap connect.
 *
 * Wired: combines the USB ATTACH broadcast with a low-frequency device-list poll (quick-resume
 * does not always deliver an attach broadcast) and requires an iPhone to be present.
 * Wireless: the iPhone is the active initiator once the hotspot is back, so the poll re-triggers
 * the full bring-up (hotspot/Bonjour/link) without requiring a USB device; the connect service's
 * own in-flight gate and retry budget provide the throttling.
 *
 * A recovery runs only when auto-connect is enabled and no healthy session exists. Hosted by
 * [com.android.systemui.carplay.DiPlaySessionService], which stays foreground for the session.
 */
internal class CarPlaySessionRecovery(context: Context) {
    private val appContext = context.applicationContext
    private val usbManager = appContext.getSystemService(Context.USB_SERVICE) as UsbManager
    private val iphoneHost = IphoneUsbHost(
        appContext,
        usbManager,
        IphoneUsbMatcher.appleVendor(),
        onDiagnostic = { },
    )
    private val mainHandler = Handler(Looper.getMainLooper())
    private val running = AtomicBoolean(false)
    private var attachHandle: java.io.Closeable? = null
    private var detachHandle: java.io.Closeable? = null
    @Volatile private var pollThread: Thread? = null
    private var connectedReceiver: BroadcastReceiver? = null
    private var bluetoothReceiver: BroadcastReceiver? = null
    @Volatile private var lastObservedBtConnected: Boolean? = null
    // Tracks USB enumeration, not the wireless preference. DETACHED is unreliable on this head
    // unit, and a saved wireless preference must not hide an unplug of an auto-detected wired link.
    @Volatile private var usbPresentLastPoll = false
    private var usbReappearancePolls = 0

    fun start() {
        if (!running.compareAndSet(false, true)) return
        attachHandle = runCatching {
            iphoneHost.registerAttachReceiver {
                CarPlayRecoveryGate.iphoneAttached()
                usbReappearancePolls = 0
                scheduleRecoveryCheck(ATTACH_DEBOUNCE_MILLIS)
            }
        }.getOrNull()
        // Physical cable unplug: do not wait for the read watchdog (8-10s) on a frozen host.
        // Abort the in-flight link and return to the shell immediately.
        detachHandle = runCatching {
            iphoneHost.registerDetachReceiver { onIphoneDetached() }
        }.getOrNull()
        // Reopen the CarPlay host automatically as soon as a background recovery succeeds, so the
        // driver never has to tap through the shell. singleTask reuses an existing host instance.
        connectedReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action != ConnectBroadcasts.ACTION_CONNECTED) return
                if (!ConnectBroadcasts.isTrustedInternal(appContext, intent)) return
                // Passive state-query replies (e.g. opening the Settings CarPlay tab) must NEVER
                // auto-launch CarPlayHostActivity.
                if (intent.getBooleanExtra(ConnectBroadcasts.EXTRA_STATE_QUERY_ONLY, false)) return
                if (!DiPlayPreferences.autoConnect(appContext)) return
                openCarPlayHost()
            }
        }.also { receiver ->
            runCatching {
                androidx.core.content.ContextCompat.registerReceiver(
                    appContext,
                    receiver,
                    IntentFilter(ConnectBroadcasts.ACTION_CONNECTED),
                    androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED,
                )
            }
        }
        bluetoothReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                val action = intent?.action ?: return
                when (action) {
                    BluetoothDevice.ACTION_ACL_CONNECTED,
                    BluetoothDevice.ACTION_ACL_DISCONNECTED,
                    BluetoothAdapter.ACTION_STATE_CHANGED,
                    BluetoothAdapter.ACTION_CONNECTION_STATE_CHANGED,
                    BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED,
                    BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED -> {
                        scheduleBluetoothAutoCheck()
                    }
                }
            }
        }.also { receiver ->
            runCatching {
                appContext.registerReceiver(
                    receiver,
                    IntentFilter().apply {
                        addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
                        addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
                        addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
                        addAction(BluetoothAdapter.ACTION_CONNECTION_STATE_CHANGED)
                        addAction(BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED)
                        addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED)
                    },
                )
            }
        }
        Thread({
            while (running.get()) {
                try {
                    Thread.sleep(POLL_INTERVAL_MILLIS)
                    if (running.get()) runRecoveryCheck()
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
        }, "carplay-recovery-poll").apply {
            isDaemon = true
            pollThread = this
        }.start()
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        runCatching { attachHandle?.close() }
        attachHandle = null
        runCatching { detachHandle?.close() }
        detachHandle = null
        pollThread?.interrupt()
        pollThread = null
        connectedReceiver?.let { runCatching { appContext.unregisterReceiver(it) } }
        connectedReceiver = null
        bluetoothReceiver?.let { runCatching { appContext.unregisterReceiver(it) } }
        bluetoothReceiver = null
        mainHandler.removeCallbacks(checkRunnable)
        mainHandler.removeCallbacks(bluetoothCheckRunnable)
    }

    private val checkRunnable = Runnable { runRecoveryCheck() }
    private val bluetoothCheckRunnable = Runnable {
        Thread({ evaluateBluetoothAutoSwitch() }, "carplay-bt-auto").apply { isDaemon = true }.start()
    }

    private fun scheduleBluetoothAutoCheck() {
        mainHandler.removeCallbacks(bluetoothCheckRunnable)
        mainHandler.postDelayed(bluetoothCheckRunnable, BT_CHANGE_DEBOUNCE_MILLIS)
    }

    private fun evaluateBluetoothAutoSwitch() {
        if (!running.get()) return
        val mode = AirPlayPersistence.loadConnectionMode(appContext)
        if (mode != CarPlayConnectionMode.AUTO) return
        val btConnected = CarPlayConnectionPolicy.isBluetoothPhoneConnected(appContext)
        val prev = lastObservedBtConnected
        lastObservedBtConnected = btConnected
        if (prev == btConnected) return
        val snapshot = CarPlayBackgroundSession.snapshot()
        val currentTransport = when {
            snapshot?.controller?.isWiredLink() == true -> CarPlayTransport.WIRED
            snapshot != null -> CarPlayTransport.WIRELESS
            else -> null
        }
        val target = CarPlayConnectionPolicy.targetTransportOnBluetoothChange(mode, btConnected, currentTransport)
            ?: return
        // Do not start unsolicited connections if user explicitly disconnected and no session is active.
        if (CarPlayRecoveryGate.isSuppressed() && snapshot == null && !CarPlayConnectService.connecting) return
        android.util.Log.i(
            "CarPlayRecovery",
            "CARPLAY.mode bt auto-switch btConnected=$btConnected current=$currentTransport target=$target",
        )
        val startIfIdle = DiPlayPreferences.autoConnect(appContext) &&
            (target == CarPlayTransport.WIRELESS || iphoneHost.discover().isNotEmpty())
        val switchIntent = Intent(appContext, CarPlayConnectService::class.java).apply {
            action = CarPlayConnectService.ACTION_SWITCH_CONNECTION_MODE
            putExtra(CarPlayConnectService.EXTRA_CONNECTION_MODE, CarPlayConnectionMode.AUTO.key)
            putExtra(CarPlayConnectService.EXTRA_SWITCH_REASON, "bt_auto_change")
            putExtra(CarPlayConnectService.EXTRA_RECONNECT, startIfIdle)
        }
        runCatching { appContext.startService(switchIntent) }
    }

    private fun scheduleRecoveryCheck(delayMillis: Long) {
        mainHandler.removeCallbacks(checkRunnable)
        mainHandler.postDelayed(checkRunnable, delayMillis)
    }

    private fun runRecoveryCheck() {
        if (!running.get()) return
        // Respect the user's auto-connect choice.
        if (!DiPlayPreferences.autoConnect(appContext)) return
        val mode = AirPlayPersistence.loadConnectionMode(appContext)
        val btConnected = if (mode == CarPlayConnectionMode.AUTO) {
            CarPlayConnectionPolicy.isBluetoothPhoneConnected(appContext)
        } else {
            false
        }
        val wireless = CarPlayConnectionPolicy.resolveTransport(mode, btConnected) == CarPlayTransport.WIRELESS
        if (mode == CarPlayConnectionMode.AUTO) {
            val prevBt = lastObservedBtConnected
            if (prevBt != null && prevBt != btConnected) {
                // Leave lastObservedBtConnected at the previous value: evaluateBluetoothAutoSwitch()
                // compares against it and records the new state itself. Overwriting it first made
                // that comparison see "no change" and the polled switch never happened.
                evaluateBluetoothAutoSwitch()
                return
            }
            if (prevBt == null) lastObservedBtConnected = btConnected
        }
        val usbPresent = iphoneHost.discover().isNotEmpty()
        if (CarPlayRecoveryGate.isIphoneDetachSuppressed()) {
            if (usbPresent && !usbPresentLastPoll) {
                usbReappearancePolls++
                if (usbReappearancePolls >= USB_REAPPEARANCE_POLLS) {
                    CarPlayRecoveryGate.iphoneAttached()
                    usbReappearancePolls = 0
                }
            } else if (!usbPresent) {
                usbReappearancePolls = 0
            }
        } else {
            usbReappearancePolls = 0
        }
        val snapshot = CarPlayBackgroundSession.snapshot()
        if (
            shouldDropLinkAfterUsbLoss(
                usbWasPresent = usbPresentLastPoll,
                usbPresent = usbPresent,
                wirelessPreferred = wireless,
                sessionOrConnectActive = snapshot != null || CarPlayConnectService.connecting,
                wiredLinkActive = snapshot?.controller?.isWiredLink() == true,
            )
        ) {
            usbPresentLastPoll = false
            onIphoneDetached()
            return
        }
        usbPresentLastPoll = usbPresent

        if (CarPlayRecoveryGate.isSuppressed()) return

        // A healthy session (or an in-flight connect) already exists: nothing to recover.
        if (CarPlayConnectService.connecting) return
        if (snapshot != null) return
        // The previous controller can still own USB after its snapshot is cleared.
        if (CarPlayBackgroundSession.isReleasing()) return
        // Wired requires an iPhone to be present; wireless bring-up creates its own network and
        // is triggered unconditionally (the iPhone connects back once the hotspot is up).
        if (!shouldStartRecovery(wireless, usbPresent)) return
        startConnectService()
    }

    private fun onIphoneDetached() {
        if (!running.get()) return
        usbPresentLastPoll = false
        usbReappearancePolls = 0
        CarPlayRecoveryGate.iphoneDetached()
        android.util.Log.i("CarPlayRecovery", "iPhone gone; returning to shell and closing session")
        // The service remains alive briefly after the handshake while the host adopts its
        // controller. "connecting" is already false in that window, but it still needs the
        // link-loss action so teardown cannot strand a foreground service and block reinsertion.
        if (CarPlayConnectService.running) {
            runCatching {
                val cancel = Intent(appContext, CarPlayConnectService::class.java)
                    .setAction(CarPlayConnectService.ACTION_LINK_LOST)
                appContext.startService(cancel)
            }
        }
        // Hand the UI back to the shell first so the host finishes and releases its owner claim.
        runCatching { appContext.sendBroadcast(ConnectBroadcasts.cancel(appContext)) }
        CarPlayHomeNavigator.returnToHome(appContext)
        // Once the host has parked, close through its registered stop action. forceReset() only
        // drops bookkeeping and can leak native NCM/USB resources.
        mainHandler.postDelayed({
            runCatching {
                CarPlayBackgroundSession.stop {
                    runCatching { appContext.sendBroadcast(ConnectBroadcasts.cancel(appContext)) }
                }
            }
        }, RESET_AFTER_DETACH_MILLIS)
    }

    private fun startConnectService() {
        if (CarPlayRecoveryGate.isSuppressed()) return
        val intent = Intent(appContext, CarPlayConnectService::class.java)
            .setAction(CarPlayConnectService.ACTION_START)
        runCatching { appContext.startService(intent) }
    }

    private fun openCarPlayHost() {
        if (CarPlayRecoveryGate.isSuppressed()) return
        val intent = Intent(appContext, CarPlayHostActivity::class.java)
            .addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP,
            )
        runCatching { appContext.startActivity(intent) }
    }

    private companion object {
        const val POLL_INTERVAL_MILLIS = 3_000L
        const val ATTACH_DEBOUNCE_MILLIS = 1_500L
        const val BT_CHANGE_DEBOUNCE_MILLIS = 600L
        const val RESET_AFTER_DETACH_MILLIS = 300L
        const val USB_REAPPEARANCE_POLLS = 2
    }
}
