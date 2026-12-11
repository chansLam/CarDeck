package com.android.systemui.carplay.host

import android.content.Context
import android.os.IBinder
import android.os.Parcel
import com.android.systemui.carplay.util.AppLog

/**
 * Takes the head unit's `CARLIFE` source while a CarPlay session should own next and previous.
 *
 * The factory `WT_MusicKeyManager` listens to `SOURCE_CHANGED` and sets an internal
 * `mIsInSource` flag when the new source is `CARLIFE`; its `KEY_CHANGED` receiver then returns
 * immediately. That is the official way to make the factory media keys stand down, and it also
 * means no global `coagent_settings_key_test_mode` write is needed.
 *
 * The service is a native binder registered as `coagent.source`; it is not an Android
 * `Service`, so it is reached through `ServiceManager` exactly like the factory
 * `com.incall.proxy.source.SourceManager` does. The transaction layout matches
 * `com.incall.proxy.binder.service.ISourceInterface`:
 *
 * 1 `requestSource(String name, boolean callFromFramework)`
 * 2 `releaseSource(String name, boolean callFromFramework)`
 * 3 `getCurrentSource()`
 *
 * `callFromFramework = true` is what `SourceManager.requestSource(source, showUI = false)`
 * sends; it keeps the factory source UI from opening.
 */
internal object CarPlaySourceGate {
    private const val TAG = "DiPlay-Source"
    private const val SERVICE_NAME = "coagent.source"
    private const val DESCRIPTOR = "com.coagent.proxy.binder.service.ISourceInterface"
    private const val TRANSACTION_REQUEST = 1
    private const val TRANSACTION_RELEASE = 2
    private const val TRANSACTION_CURRENT = 3
    private const val PREFS = "s311_swc_source"
    private const val KEY_PREVIOUS = "previous_source"

    private val lock = Any()
    private var appContext: Context? = null
    private var binder: IBinder? = null
    private var previousSource: String? = null
    private var ownsSource = false
    private var held = false

    /** True while this process has asked the head unit to treat CarPlay as the media source. */
    val isHeld: Boolean
        get() = synchronized(lock) { held }

    /** Live `coagent.source` name, or null when the service cannot be read. */
    fun current(context: Context): String? = synchronized(lock) {
        appContext = context.applicationContext
        val service = binder?.takeIf { it.isBinderAlive } ?: service() ?: return null
        currentSource(service)
    }

    /**
     * Requests `CARLIFE` without showing the head unit's source UI. Idempotent.
     * Returns true when the head unit already was, or now is, on `CARLIFE`.
     */
    fun acquire(context: Context): Boolean = synchronized(lock) {
        appContext = context.applicationContext
        if (held) return true
        val service = service() ?: run {
            AppLog.w(TAG, "coagent.source unavailable; falling back to engine audio")
            return false
        }
        val current = currentSource(service)
        val stored = previousFromStore()
        if (stored != null) {
            when {
                current == null -> {
                    // Keep the recorded previous source and try the request again; the read
                    // failure must not throw away the only copy of where to return.
                    previousSource = stored
                    AppLog.w(TAG, "cannot read current source; keeping previous=$stored")
                }
                current.equals(SourceArbitration.CARLIFE, ignoreCase = true) -> {
                    // A previous process asked for CARLIFE and died before releasing it. Adopt the
                    // leftover so this session restores the original source instead of keeping it.
                    binder = service
                    previousSource = stored
                    ownsSource = true
                    held = true
                    AppLog.i(TAG, "recovered CARLIFE hold from previous process; previous=$stored")
                    return true
                }
                else -> {
                    clearStore()
                    AppLog.i(TAG, "stale source hold cleared; current=$current")
                }
            }
        }
        if (previousSource == null) {
            previousSource = SourceArbitration.previousSource(current)
        }
        if (current.equals(SourceArbitration.CARLIFE, ignoreCase = true)) {
            binder = service
            previousSource = null
            ownsSource = false
            held = true
            AppLog.i(TAG, "already on CARLIFE; no source request needed")
            return true
        }
        val requested = requestSource(service, SourceArbitration.CARLIFE)
        if (!requested) {
            // Some stacks return false but still switch. Trust the observable state over the flag.
            val now = currentSource(service)
            if (!now.equals(SourceArbitration.CARLIFE, ignoreCase = true)) {
                AppLog.w(TAG, "requestSource(CARLIFE) refused; previous=$current current=$now")
                previousSource = null
                return false
            }
            AppLog.w(TAG, "requestSource(CARLIFE) returned false but current is CARLIFE")
        }
        binder = service
        // Only release what this request actually acquired. A false return that later reads as
        // CARLIFE may belong to another owner, and releasing it would pull the source from under it.
        ownsSource = requested
        held = true
        if (requested && previousSource != null) saveStore(previousSource)
        AppLog.i(TAG, "source CARLIFE acquired; previous=$previousSource")
        true
    }

    /**
     * Releases `CARLIFE` and, only when the stack did not restore it, requests the previous
     * source again. Also recovers a hold left by a process that died before releasing it:
     * the guard service calls this after a restart with no live receiver.
     */
    fun release(context: Context? = appContext) = synchronized(lock) {
        if (context != null) appContext = context.applicationContext
        val stored = previousFromStore()
        if (!held) {
            if (stored == null) return
            val recalled = service() ?: return
            val current = currentSource(recalled)
            if (current == null) {
                // Keep the store so a later guard restart can still release the hold.
                AppLog.w(TAG, "cannot read current source; keeping hold for guard")
                return
            }
            if (!current.equals(SourceArbitration.CARLIFE, ignoreCase = true)) {
                clearStore()
                return
            }
            binder = recalled
            previousSource = stored
            ownsSource = true
            held = true
        }
        val service = binder ?: service()
        held = false
        binder = null
        val previous = previousSource
        previousSource = null
        if (!ownsSource) {
            ownsSource = false
            clearStore()
            AppLog.i(TAG, "released without ownership; CARLIFE was already the head unit source")
            return
        }
        ownsSource = false
        if (service == null) {
            // Leave the store in place so the sticky guard can retry when the service returns.
            AppLog.w(TAG, "coagent.source gone before release; hold kept for guard")
            return
        }
        val released = releaseSource(service, SourceArbitration.CARLIFE)
        if (!released) {
            AppLog.w(TAG, "releaseSource(CARLIFE) failed")
        }
        val current = currentSource(service)
        if (current == null) {
            if (!released) {
                // The release was refused and the current source cannot be read; a later guard
                // restart may still be able to complete it.
                AppLog.w(TAG, "release refused and source unreadable; hold kept for guard")
                return
            }
            // The release call itself succeeded; without a readable source we must not request
            // `previous` again, or a self-restoring stack would get a duplicate entry.
            clearStore()
            AppLog.w(TAG, "source state unreadable after release; not re-requesting previous")
            return
        }
        if (current.equals(SourceArbitration.CARLIFE, ignoreCase = true)) {
            AppLog.w(TAG, "CARLIFE still current after release; hold kept for guard")
            return
        }
        clearStore()
        val target = SourceArbitration.restoreTarget(current, previous)
        if (target != null) {
            if (!requestSource(service, target)) {
                AppLog.w(TAG, "restore requestSource($target) failed; current=$current")
            } else {
                AppLog.i(TAG, "source restored to $target")
            }
        } else {
            AppLog.i(TAG, "source stack restored by release; current=$current")
        }
    }

    private fun previousFromStore(): String? {
        val context = appContext ?: return null
        return runCatching {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY_PREVIOUS, null)?.takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    private fun saveStore(previous: String?) {
        val context = appContext ?: return
        if (previous == null) return
        runCatching {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY_PREVIOUS, previous).apply()
        }.onFailure { AppLog.w(TAG, "cannot persist source hold", it) }
    }

    private fun clearStore() {
        val context = appContext ?: return
        runCatching {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .remove(KEY_PREVIOUS).apply()
        }.onFailure { AppLog.w(TAG, "cannot clear source hold", it) }
    }

    private fun service(): IBinder? = runCatching {
        val manager = Class.forName("android.os.ServiceManager")
        val getService = manager.getMethod("getService", String::class.java)
        (getService.invoke(null, SERVICE_NAME) as? IBinder)?.takeIf { it.isBinderAlive }
    }.onFailure { AppLog.w(TAG, "cannot reach ServiceManager", it) }.getOrNull()

    private fun currentSource(service: IBinder): String? = transactString(service, TRANSACTION_CURRENT)

    private fun requestSource(service: IBinder, name: String): Boolean =
        transactBoolean(service, TRANSACTION_REQUEST) {
            writeString(name)
            // SourceManager.requestSource(source, showUI = false) -> callFromFramework = true.
            writeInt(1)
        }

    private fun releaseSource(service: IBinder, name: String): Boolean =
        transactBoolean(service, TRANSACTION_RELEASE) {
            writeString(name)
            writeInt(1)
        }

    private inline fun transactBoolean(service: IBinder, code: Int, write: Parcel.() -> Unit): Boolean {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(DESCRIPTOR)
            data.write()
            service.transact(code, data, reply, 0)
            reply.readException()
            reply.readInt() != 0
        } catch (t: Throwable) {
            AppLog.w(TAG, "source transaction $code failed", t)
            false
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    private fun transactString(service: IBinder, code: Int): String? {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(DESCRIPTOR)
            service.transact(code, data, reply, 0)
            reply.readException()
            reply.readString()
        } catch (t: Throwable) {
            AppLog.w(TAG, "source transaction $code failed", t)
            null
        } finally {
            reply.recycle()
            data.recycle()
        }
    }
}

