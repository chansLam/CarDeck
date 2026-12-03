package com.android.systemui.carplay.orchestration

import com.android.systemui.carplay.util.AppLog

/**
 * Explicit CarPlay connection state machine with bounded per-step timeout and retry budget.
 *
 * Transitions emit `CARPLAY.state` log lines so field bring-up / reconnect issues are always
 * diagnosable without silent black screens.
 */
class CarPlayConnectionState(
    private val stepTimeoutMs: Long = STEP_TIMEOUT_MS,
    private val maxRetries: Int = MAX_RETRIES,
) {
    enum class Phase {
        IDLE,
        CONNECTING,
        WAIT_VIDEO,
        PLAYING,
        FAILED,
    }

    private val lock = Any()
    @Volatile var phase: Phase = Phase.IDLE
        private set
    @Volatile var retryCount: Int = 0
        private set
    @Volatile var lastReason: String = ""
        private set
    @Volatile var stepStartedAtMs: Long = 0L
        private set

    fun transition(next: Phase, reason: String = "", nowMs: Long = System.currentTimeMillis()) {
        val from: Phase
        val retries: Int
        synchronized(lock) {
            from = phase
            phase = next
            lastReason = reason
            stepStartedAtMs = nowMs
            if (next == Phase.PLAYING || next == Phase.IDLE) {
                retryCount = 0
            }
            retries = retryCount
        }
        runCatching {
            AppLog.i(
                TAG,
                "CARPLAY.state from=$from to=$next retries=$retries/$maxRetries reason=${reason.ifEmpty { "none" }}",
            )
        }
    }

    fun canRetry(): Boolean = synchronized(lock) { retryCount < maxRetries }

    fun recordRetry(reason: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        val allowed: Boolean
        val from: Phase
        val retries: Int
        synchronized(lock) {
            from = phase
            if (retryCount >= maxRetries) {
                allowed = false
                phase = Phase.FAILED
                lastReason = reason
                stepStartedAtMs = nowMs
                retries = retryCount
            } else {
                allowed = true
                retryCount += 1
                phase = Phase.CONNECTING
                lastReason = reason
                stepStartedAtMs = nowMs
                retries = retryCount
            }
        }
        runCatching {
            AppLog.i(
                TAG,
                "CARPLAY.state from=$from to=$phase retries=$retries/$maxRetries reason=$reason",
            )
        }
        return allowed
    }

    fun isStepTimedOut(nowMs: Long = System.currentTimeMillis()): Boolean = synchronized(lock) {
        (phase == Phase.CONNECTING || phase == Phase.WAIT_VIDEO) &&
            stepStartedAtMs > 0L &&
            (nowMs - stepStartedAtMs) >= stepTimeoutMs
    }

    fun fail(reason: String, nowMs: Long = System.currentTimeMillis()) {
        transition(Phase.FAILED, reason, nowMs)
    }

    fun reset(reason: String = "reset", nowMs: Long = System.currentTimeMillis()) {
        val from: Phase
        synchronized(lock) {
            from = phase
            phase = Phase.IDLE
            retryCount = 0
            lastReason = reason
            stepStartedAtMs = nowMs
        }
        runCatching {
            AppLog.i(
                TAG,
                "CARPLAY.state from=$from to=${Phase.IDLE} retries=0/$maxRetries reason=$reason",
            )
        }
    }

    companion object {
        const val STEP_TIMEOUT_MS = 10_000L
        const val MAX_RETRIES = 2
        private const val TAG = "CARPLAY.state"
    }
}
