package com.android.systemui.carplay.host

import android.content.Context
import android.os.IBinder
import android.os.Parcel

/**
 * 车机自己的音乐是否正在播。
 *
 * 只认当前音源是本机音乐（在线 / 本地 / USB / 蓝牙音乐），并且播放服务报正在播。
 * 音源已经是 `CARLIFE` 时不查播放状态，避免把 CarPlay 自己的声音当成车机音乐。
 * 收音机不是音乐，不挡方控。读不到播放服务时，只要音源仍是本机音乐，就不抢键。
 */
internal object HeadUnitLocalPlayback {
    private const val SERVICE_MEDIA = "coagent.media.base"
    private const val HOST_DESCRIPTOR = "com.coagent.proxy.binder.service.IMediaHostInterface"
    private const val PLAYBACK_DESCRIPTOR = "com.coagent.proxy.media.IMusicPlaybackService"
    private const val TX_HOST_GET_CLIENT = 1
    private const val TX_IS_PLAYING = 8

    fun blocksWheel(context: Context): Boolean {
        val source = CarPlaySourceGate.current(context) ?: return false
        if (!isHeadUnitMusicSource(source)) return false
        return factoryPlaying() != false
    }

    internal fun isHeadUnitMusicSource(name: String?): Boolean {
        val up = name?.trim()?.uppercase() ?: return false
        return up == "MUSIC" || up == "MUSIC_ONLINE" || up == "MUSIC_FAVORITE" ||
            up == "USB" || up == "USB_EXT" || up == "MULTI_MEDIA" ||
            up == "BTAUDIO" || up == "BT_AUDIO" || up == "BLUETOOTH"
    }

    /** True, false, or null when the factory player cannot be read. */
    private fun factoryPlaying(): Boolean? {
        val client = playbackClient() ?: return null
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(PLAYBACK_DESCRIPTOR)
            if (!client.transact(TX_IS_PLAYING, data, reply, 0)) return null
            reply.readException()
            reply.readInt() != 0
        } catch (_: Throwable) {
            null
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    private fun playbackClient(): IBinder? {
        val host = service(SERVICE_MEDIA) ?: return null
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(HOST_DESCRIPTOR)
            if (!host.transact(TX_HOST_GET_CLIENT, data, reply, 0)) return null
            reply.readException()
            reply.readStrongBinder()?.takeIf { it.isBinderAlive }
        } catch (_: Throwable) {
            null
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    private fun service(name: String): IBinder? = runCatching {
        val manager = Class.forName("android.os.ServiceManager")
        val getService = manager.getMethod("getService", String::class.java)
        (getService.invoke(null, name) as? IBinder)?.takeIf { it.isBinderAlive }
    }.getOrNull()
}
