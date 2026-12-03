package com.android.systemui.carplay.host

/**
 * 方向盘广播按 `(token, state)` 二元组去重（复刻固件 `KeyHandleService.isShortDoubleClick`）：
 * 固件对同一键在同一状态（如重复的 `DOWN`）可能在短窗口内重发；仅同键同态在窗口内丢弃，
 * 不同状态（`DOWN` -> `UP` -> `DOWN` 或 `LONG_EVENT` -> `LONG_UP`）一律放行，避免吞掉 1 秒内连按。
 */
internal class SwcBroadcastRepeatGate(
    private val repeatWindowMillis: Long = DEFAULT_REPEAT_WINDOW_MILLIS,
) {
    private var lastName: String? = null
    private var lastState: HeadUnitKeyState? = null
    private var lastAt = 0L

    fun allow(name: String, state: HeadUnitKeyState, now: Long): Boolean {
        if (name == lastName && state == lastState && now - lastAt in 0 until repeatWindowMillis) {
            return false
        }
        lastName = name
        lastState = state
        lastAt = now
        return true
    }

    /** 兼容只传键名的旧调用，按 [HeadUnitKeyState.DOWN] 处理。 */
    fun allow(name: String, now: Long): Boolean = allow(name, HeadUnitKeyState.DOWN, now)

    fun reset() {
        lastName = null
        lastState = null
        lastAt = 0L
    }

    companion object {
        const val DEFAULT_REPEAT_WINDOW_MILLIS = 300L
    }
}
