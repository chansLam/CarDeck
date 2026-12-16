package com.android.systemui.carplay
import com.android.systemui.carplay.host.CarPlayBackgroundSession

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.IBinder
import com.android.systemui.carplay.connect.ConnectBroadcasts
import com.android.systemui.carplay.host.CarPlayRecoveryGate
import com.android.systemui.carplay.host.R

/** Keeps an explicitly started connection alive when another car app is in the foreground. */
class DiPlaySessionService : Service() {
    // Created in onCreate: the service Context is not attached during the constructor, so calling
    // applicationContext on a field initializer would NPE on this KitKat build.
    private var sessionRecovery: com.android.systemui.carplay.host.CarPlaySessionRecovery? = null

    override fun onCreate() {
        super.onCreate()
        CarPlayBackgroundSession.setParkedSessionLost(this) {
            runCatching { sendBroadcast(ConnectBroadcasts.cancel(this)) }
        }
        // Watch for the iPhone returning after a quick-resume/link loss and auto-reconnect.
        sessionRecovery = com.android.systemui.carplay.host.CarPlaySessionRecovery(this).also { it.start() }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    // Service types do not exist on KitKat.
    @android.annotation.SuppressLint("ForegroundServiceType")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            CarPlayRecoveryGate.userRequestedDisconnect()
            CarPlayBackgroundSession.stop {
                if (CarPlayConnectService.hotspotOpenedByCarPlay) {
                    Thread({
                        com.android.systemui.carplay.connect.ShellNetworkActions.closeCarHotspot(this)
                        CarPlayConnectService.hotspotOpenedByCarPlay = false
                    }, "diplay-stop-ap").apply { isDaemon = true }.start()
                }
                runCatching { sendBroadcast(ConnectBroadcasts.cancel(this)) }
            }
            stopSelf()
            return START_NOT_STICKY
        }
        @Suppress("DEPRECATION")
        val pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, CarPlayHostActivity::class.java), pendingFlags,
        )
        val stop = PendingIntent.getService(
            this, 1,
            Intent(this, DiPlaySessionService::class.java).setAction(ACTION_STOP),
            pendingFlags,
        )
        @Suppress("DEPRECATION")
        val notification = Notification.Builder(this)
            .setSmallIcon(R.drawable.ic_carplay)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(getString(R.string.session_notification_text))
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(0, getString(R.string.session_notification_disconnect), stop)
            .build()
        @Suppress("DEPRECATION")
        startForeground(1, notification)
        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        CarPlayBackgroundSession.stop()
        stopSelf()
    }

    override fun onDestroy() {
        CarPlayBackgroundSession.clearParkedSessionLost(this)
        sessionRecovery?.stop()
        sessionRecovery = null
        super.onDestroy()
    }

    companion object {
        const val ACTION_STOP = "com.android.systemui.carplay.DISCONNECT"
    }
}
