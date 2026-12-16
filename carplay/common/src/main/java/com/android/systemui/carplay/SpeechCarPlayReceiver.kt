package com.android.systemui.carplay

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.PermissionInfo
import android.widget.Toast
import com.android.systemui.carplay.host.CarPlayBackgroundSession as Session

/** Explicit signature-protected entry in :carplay. Never forward external extras. */
class SpeechCarPlayReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        if (action != OPEN && action != CONNECT) return
        val pm = context.packageManager
        val trusted = runCatching {
            val info = pm.getPermissionInfo(PERMISSION, 0)
            info.packageName == SPEECH &&
                (info.protectionLevel and PermissionInfo.PROTECTION_MASK_BASE) == PermissionInfo.PROTECTION_SIGNATURE &&
                pm.checkSignatures(context.packageName, SPEECH) == PackageManager.SIGNATURE_MATCH
        }.getOrDefault(false)
        if (!trusted) return
        fun notice(text: String) = Toast.makeText(context, text, Toast.LENGTH_LONG).show()
        runCatching {
            when (decide(action, Session.isStopping(), Session.hasSession(), Session.active && Session.hasLiveController())) {
                Choice.SHOW -> CarPlayCore.openHost(context)
                Choice.START -> CarPlayCore.connectByPolicy(context, null)
                Choice.BUSY -> notice("CarPlay 正在切换或连接，请稍候")
                Choice.IDLE -> notice("CarPlay 尚未连接，请说“连接 CarPlay”")
                Choice.IGNORE -> Unit
            }
        }.onFailure { notice("CarPlay 暂时无法启动，请在桌面重试") }
    }

    internal enum class Choice { SHOW, START, BUSY, IDLE, IGNORE }
    internal companion object {
        const val SPEECH = "com.tencent.wecarspeech"
        const val PERMISSION = "com.tencent.wecarspeech.vframework.SYSTEM_EVENT"
        const val OPEN = "com.android.systemui.speech.OPEN_CARPLAY"
        const val CONNECT = "com.android.systemui.speech.CONNECT_CARPLAY"
        fun decide(action: String?, stopping: Boolean, session: Boolean, live: Boolean) = when {
            action != OPEN && action != CONNECT -> Choice.IGNORE
            stopping -> Choice.BUSY
            session && live -> Choice.SHOW
            session -> Choice.BUSY
            action == CONNECT -> Choice.START
            else -> Choice.IDLE
        }
    }
}
