package com.android.systemui.carplay.media

import com.android.systemui.carplay.iap2.body.Iap2BodyReader
import com.android.systemui.carplay.iap2.wire.Iap2Frame

/**
 * Tracks active/ringing CarPlay calls from iAP2 CallStateUpdate (0x4155) messages.
 *
 * Subscriptions (`Iap2ControlMessages.subscriptions()`) already send StartCallStateUpdates
 * (0x4154) asking for parameters 0..4 and 11:
 *  - param 2 (`Status`, u8): 0=Disconnected, 1=Sending, 2=Ringing, 3=Connecting, 4=Active,
 *    5=Held, 6=Disconnecting (MFi iAP2 CallStateUpdate).
 *  - param 11 (`CallUUID`, string): uniquely identifies concurrent calls when present.
 *
 * Keeps a map of active call UUIDs so concurrent / call-waiting updates stay consistent; falls
 * back to a single default slot when the phone omits CallUUID.
 */
class CarPlayCallStatus {
    private val activeCalls = HashMap<String, Int>()

    /** True while at least one CarPlay call is ringing, dialing, connecting, active, or held. */
    val hasActiveCall: Boolean get() = activeCalls.isNotEmpty()

    /**
     * Updates call state from [frame]. Returns the new [hasActiveCall] value when it changed,
     * or null when the frame is unrelated / malformed / did not toggle active state.
     */
    fun accept(frame: Iap2Frame): Boolean? {
        if (frame.messageId != CALL_STATE_UPDATE) return null
        val body = runCatching { Iap2BodyReader.of(frame) }.getOrNull() ?: return null
        val status = runCatching { body.optionalU8(PARAM_STATUS) }.getOrNull() ?: return null
        val key = runCatching { body.optionalString(PARAM_CALL_UUID) }.getOrNull()
            ?.trim()?.ifEmpty { null } ?: DEFAULT_CALL_KEY
        val before = activeCalls.isNotEmpty()
        if (isLiveStatus(status)) {
            activeCalls[key] = status
        } else {
            activeCalls.remove(key)
        }
        val after = activeCalls.isNotEmpty()
        return after.takeIf { it != before }
    }

    /** Clears all tracked calls when the CarPlay session ends. */
    fun clear(): Boolean {
        val hadCall = activeCalls.isNotEmpty()
        activeCalls.clear()
        return hadCall
    }

    companion object {
        const val CALL_STATE_UPDATE = 0x4155
        private const val PARAM_STATUS = 2
        private const val PARAM_CALL_UUID = 11
        private const val DEFAULT_CALL_KEY = "__default__"

        const val STATUS_DISCONNECTED = 0
        const val STATUS_SENDING = 1
        const val STATUS_RINGING = 2
        const val STATUS_CONNECTING = 3
        const val STATUS_ACTIVE = 4
        const val STATUS_HELD = 5
        const val STATUS_DISCONNECTING = 6

        private fun isLiveStatus(status: Int): Boolean =
            status in STATUS_SENDING..STATUS_HELD
    }
}
