package com.android.systemui.carplay.connect

import android.content.Context
import android.content.Intent
import com.android.systemui.carplay.S311StateMirror
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Shared connection-state broadcast contract between [com.android.systemui.carplay.CarPlayConnectService],
 * the shell, and (legacy) Host listeners. String action values must stay stable.
 */
object ConnectBroadcasts {
    const val ACTION_CONNECTED = "com.android.systemui.carplay.CONNECTED"
    const val ACTION_CONNECT_FAILED = "com.android.systemui.carplay.CONNECT_FAILED"
    const val ACTION_CONNECT_PROGRESS = "com.android.systemui.carplay.CONNECT_PROGRESS"
    const val ACTION_CONNECT_CANCEL = "com.android.systemui.carplay.CONNECT_CANCEL"

    const val EXTRA_FAILURE_MESSAGE = "failure_message"
    const val EXTRA_CONNECT_STAGE = "connect_stage"
    /**
     * Marks a passive state-query response broadcast (e.g. from Settings CarPlay tab opening) so
     * recovery/launcher listeners update their status display WITHOUT auto-launching CarPlayHostActivity.
     */
    const val EXTRA_STATE_QUERY_ONLY = "state_query_only"
    private const val EXTRA_INTERNAL_TOKEN = "carplay_internal_token"

    private val processToken: ByteArray = ByteArray(16).also { SecureRandom().nextBytes(it) }

    fun progress(context: Context, stage: String, queryOnly: Boolean = false): Intent {
        if (!queryOnly) {
            S311StateMirror.publish(context, "connecting", stage)
        }
        return Intent(ACTION_CONNECT_PROGRESS).setPackage(context.packageName)
            .putExtra(EXTRA_CONNECT_STAGE, stage)
            .putExtra(EXTRA_STATE_QUERY_ONLY, queryOnly)
            .putExtra(EXTRA_INTERNAL_TOKEN, processToken)
    }

    fun connected(context: Context, queryOnly: Boolean = false): Intent {
        if (!queryOnly) {
            S311StateMirror.publish(context, "connected")
        }
        return Intent(ACTION_CONNECTED).setPackage(context.packageName)
            .putExtra(EXTRA_STATE_QUERY_ONLY, queryOnly)
            .putExtra(EXTRA_INTERNAL_TOKEN, processToken)
    }

    fun failed(context: Context, message: String): Intent {
        S311StateMirror.publish(context, "disconnected", message)
        return Intent(ACTION_CONNECT_FAILED).setPackage(context.packageName)
            .putExtra(EXTRA_FAILURE_MESSAGE, message)
            .putExtra(EXTRA_INTERNAL_TOKEN, processToken)
    }

    fun cancel(context: Context, queryOnly: Boolean = false): Intent {
        if (!queryOnly) {
            S311StateMirror.publish(context, "disconnected")
        }
        return Intent(ACTION_CONNECT_CANCEL).setPackage(context.packageName)
            .putExtra(EXTRA_STATE_QUERY_ONLY, queryOnly)
            .putExtra(EXTRA_INTERNAL_TOKEN, processToken)
    }

    /**
     * Verifies that an internal `:carplay` broadcast originated from this process/package
     * rather than an untrusted external sender.
     */
    fun isTrustedInternal(context: Context, intent: Intent?): Boolean {
        if (intent == null) return false
        if (intent.`package` != context.packageName) return false
        val token = intent.getByteArrayExtra(EXTRA_INTERNAL_TOKEN) ?: return false
        return MessageDigest.isEqual(processToken, token)
    }
}
