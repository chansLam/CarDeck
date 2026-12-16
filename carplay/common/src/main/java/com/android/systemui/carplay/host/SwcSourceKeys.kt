package com.android.systemui.carplay.host

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.android.systemui.carplay.airplay.CarPlayMediaButton
import com.android.systemui.carplay.orchestration.CarPlayController
import com.android.systemui.carplay.util.AppLog

/**
 * Steering wheel in source hand-off mode.
 *
 * CarPlay has asked `coagent.source` for `CARLIFE`; `WT_MusicKeyManager` sees that source and
 * returns before handling `NEXT` or `PRE`. This receiver then consumes those keys. SRC is not
 * a CarPlay key. Nothing is swallowed globally, so the factory volume, mute and voice paths
 * keep working, and an unmapped key needs no re-broadcast.
 *
 * 只认本车原有方控的固定键名（不支持通用方控 / 学习）。状态语义对齐车机固件 `KeyHandleService`：
 *  - `NEXT` / `PRE`：短按在 `UP` 触发切歌；长按 `LONG_EVENT` 开始按节流周期发送快进/快退，`LONG_UP` 停止。
 *  - `SRC`：不消费，留给车机切源。
 *  - `TEL` / `HANDUP`：仅当 CarPlay 会话存在活动通话（含响铃/拨出/通话中/保持）时在 `UP` 消费，
 *    避免与车机原厂蓝牙通话路径双响应。
 */
internal object SwcSourceKeys {
    private const val TAG = "DiPlay-SwcKeys"

    private var receiver: Receiver? = null

    internal fun isHolding(): Boolean = receiver != null

    /**
     * Keys the head unit must keep entirely in source mode. Volume and mute go through
     * `AudioManager`, and VR wakes the factory voice assistant on `DOWN`; a binding on these
     * names would double-fire, so they are not dispatched.
     */
    internal fun isHeadUnitOnly(name: String?): Boolean = when (name?.trim()?.uppercase()) {
        "VOLUP", "KEY_SWC_VOL_INC", "VOLDOWN", "KEY_SWC_VOL_DEC", "MUTE", "VR" -> true
        else -> false
    }

    fun start(activity: Activity, controller: () -> CarPlayController?) {
        if (receiver != null) return
        HeadUnitVolume.attachDebug(activity.applicationContext)
        val mainHandler = Handler(Looper.getMainLooper())
        val dispatcher = SwcSourceDispatcher(
            sink = object : SwcSourceActionSink {
                override fun sendMediaButton(button: Int) {
                    controller()?.sendMediaButton(button)
                }

                override fun sendMediaButtonState(button: Int) {
                    controller()?.sendMediaButtonState(button)
                }

                override fun answerCall() {
                    controller()?.answerCall()
                }

                override fun endCall() {
                    controller()?.endCall()
                }

                override fun cycleMapView() {
                    controller()?.cycleMapView()
                }

                override fun hasActiveCall(): Boolean = controller()?.hasActiveCall() == true
            },
            scheduleRepeat = { delayMs, task ->
                val runnable = Runnable { task() }
                mainHandler.postDelayed(runnable, delayMs)
                Runnable { mainHandler.removeCallbacks(runnable) }
            },
        )
        val next = Receiver(dispatcher)
        val filter = IntentFilter(HeadUnitKeyEvents.ACTION_KEY_CHANGED).apply {
            priority = IntentFilter.SYSTEM_HIGH_PRIORITY
        }
        runCatching {
            androidx.core.content.ContextCompat.registerReceiver(
                activity, next, filter, androidx.core.content.ContextCompat.RECEIVER_EXPORTED,
            )
        }
            .onFailure {
                AppLog.w(TAG, "register source KEY_CHANGED failed", it)
                return
            }
        receiver = next
        AppLog.i(TAG, "source hand-off listening for KEY_CHANGED")
    }

    fun stop(activity: Activity) {
        val current = receiver
        receiver = null
        current?.cancel()
        if (current != null) {
            runCatching { activity.unregisterReceiver(current) }
                .onFailure { AppLog.w(TAG, "unregister source KEY_CHANGED failed", it) }
        }
    }

    private class Receiver(
        private val dispatcher: SwcSourceDispatcher,
    ) : BroadcastReceiver() {
        fun cancel() = dispatcher.cancel()

        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != HeadUnitKeyEvents.ACTION_KEY_CHANGED) return
            val press = HeadUnitKeyEvents.parse(intent) ?: return
            dispatcher.onKey(press, SystemClock.elapsedRealtime())
        }
    }
}

/** Side-effect seam for [SwcSourceDispatcher], keeping state-machine logic unit-testable. */
internal interface SwcSourceActionSink {
    fun sendMediaButton(button: Int)
    fun sendMediaButtonState(button: Int)
    fun answerCall()
    fun endCall()
    fun cycleMapView()
    fun hasActiveCall(): Boolean
}

/**
 * 纯状态机：处理重复键门控、短按（`UP` 触发）、`NEXT`/`PRE` 长按快进快退与 `TEL`/`HANDUP` 通话保护。
 *
 * 为什么短按改在 `UP` 触发（而不是 `DOWN` + 300ms 定时器）：
 *  1. 对齐原厂 `WT_MusicKeyManager.KeyHandleService` 语义（固件对 NEXT/PRE/SRC 均忽略 `DOWN`，在 `UP` 触发短按）。
 *  2. 物理按钮一次短按的按压时长通常只有 80–150ms，`UP` 触发反而比 300ms 定时器更跟手，且不会在长按与短按交界处竞态误切歌。
 *  3. `LONG_EVENT` 期间保持 HID 按钮按下状态并按节流周期重申快进/快退（兼容把长按 NEXT/PREVIOUS 识别为快进/快退的 iOS 媒体播放器），
 *     收到 `LONG_UP` 或 `cancel()` 时立刻发 HID 释放（index=0）并停表，避免卡键。
 */
internal class SwcSourceDispatcher(
    private val sink: SwcSourceActionSink,
    private val scheduleRepeat: (Long, () -> Unit) -> Runnable,
    private val repeatGate: SwcBroadcastRepeatGate = SwcBroadcastRepeatGate(),
    private val seekRepeatIntervalMillis: Long = SEEK_REPEAT_INTERVAL_MILLIS,
    private val log: (String) -> Unit = { msg -> runCatching { AppLog.i(TAG, msg) } },
) {
    private var activeSeekToken: String? = null
    private var activeSeekButton: Int = 0
    private var cancelSeekTimer: Runnable? = null

    fun onKey(press: HeadUnitKeyPress, now: Long): Boolean {
        if (SwcSourceKeys.isHeadUnitOnly(press.token)) return false
        if (!repeatGate.allow(press.token, press.state, now)) return false

        val outcome = SwcCarPlayKeys.sourceOutcomeFor(press.token) ?: return false
        return when (press.state) {
            HeadUnitKeyState.DOWN -> {
                // DOWN 只作按下开始，不立即触发动作；若上次有未收尾的 seek 先清掉。
                if (activeSeekToken != null && activeSeekToken != press.token) {
                    stopSeek()
                }
                false
            }

            HeadUnitKeyState.LONG_EVENT -> handleLongEvent(press.token, outcome)

            HeadUnitKeyState.LONG_UP -> {
                if (activeSeekToken != null) {
                    stopSeek()
                    log("wheel ${press.token} LONG_UP -> stop seek")
                    true
                } else {
                    false
                }
            }

            HeadUnitKeyState.UP -> handleShortUp(press.token, outcome)
        }
    }

    fun cancel() {
        stopSeek()
        repeatGate.reset()
    }

    private fun handleLongEvent(token: String, outcome: SwcSourceOutcome): Boolean {
        val button = when (outcome) {
            SwcSourceOutcome.TRACK_NEXT -> CarPlayMediaButton.NEXT
            SwcSourceOutcome.TRACK_PREV -> CarPlayMediaButton.PREVIOUS
            else -> return false
        }
        startSeek(token, button)
        log("wheel $token LONG_EVENT -> start seek button=$button")
        return true
    }

    private fun handleShortUp(token: String, outcome: SwcSourceOutcome): Boolean {
        // 若此前已进入长按 seek（某些旧固件抬起可能发 UP 而非 LONG_UP），收尾停 seek 而不重复切歌。
        if (activeSeekToken == token) {
            stopSeek()
            log("wheel $token UP after seek -> stop seek")
            return true
        }
        when (outcome) {
            SwcSourceOutcome.TRACK_NEXT -> sink.sendMediaButton(CarPlayMediaButton.NEXT)
            SwcSourceOutcome.TRACK_PREV -> sink.sendMediaButton(CarPlayMediaButton.PREVIOUS)
            SwcSourceOutcome.MAP_VIEW -> sink.cycleMapView()
            SwcSourceOutcome.ANSWER_CALL -> {
                if (!sink.hasActiveCall()) {
                    log("wheel $token ignored: no active CarPlay call")
                    return false
                }
                sink.answerCall()
            }
            SwcSourceOutcome.END_CALL -> {
                if (!sink.hasActiveCall()) {
                    log("wheel $token ignored: no active CarPlay call")
                    return false
                }
                sink.endCall()
            }
        }
        log("wheel $token UP -> source-mode CarPlay ($outcome)")
        return true
    }

    private fun startSeek(token: String, button: Int) {
        if (activeSeekToken == token && activeSeekButton == button && cancelSeekTimer != null) {
            return
        }
        stopSeek()
        activeSeekToken = token
        activeSeekButton = button
        // 首帧立即发送按下保持（不发 0 释放，让 iPhone 媒体框架识别持续按住 NEXT/PREVIOUS 为快进/快退）。
        sink.sendMediaButtonState(button)
        scheduleNextSeekTick(token, button)
    }

    private fun scheduleNextSeekTick(token: String, button: Int) {
        cancelSeekTimer = scheduleRepeat(seekRepeatIntervalMillis) {
            if (activeSeekToken != token || activeSeekButton != button) return@scheduleRepeat
            sink.sendMediaButtonState(button)
            scheduleNextSeekTick(token, button)
        }
    }

    private fun stopSeek() {
        cancelSeekTimer?.run()
        cancelSeekTimer = null
        val hadSeek = activeSeekButton != 0
        activeSeekToken = null
        activeSeekButton = 0
        if (hadSeek) {
            sink.sendMediaButtonState(0)
        }
    }

    companion object {
        private const val TAG = "DiPlay-SwcKeys"
        const val SEEK_REPEAT_INTERVAL_MILLIS = 500L
    }
}
