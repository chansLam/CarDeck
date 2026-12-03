package com.android.systemui.carplay.host

import android.app.Service
import android.content.Intent
import android.os.IBinder

/**
 * Stays started while CarPlay holds the head unit's `CARLIFE` source for steering-wheel keys.
 *
 * [Service.START_STICKY] makes the system restart this process after a crash or a native kill.
 * The new process is not listening for `KEY_CHANGED`, so the restarted service releases the
 * leftover source hold (restoring the previous source) and exits. Without this, a crash while
 * CarPlay was in front would leave the head unit parked on `CARLIFE` and the factory media keys
 * dead. No notification: foreground-service notifications are an API 26 requirement, and this
 * target is KitKat.
 */
class SwcKeyTestGuardService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (SwcSourceKeys.isHolding() || CarPlaySourceGate.isHeld) return START_STICKY
        CarPlaySourceGate.release(this)
        stopSelf()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        if (!SwcSourceKeys.isHolding()) CarPlaySourceGate.release(this)
        super.onDestroy()
    }
}
