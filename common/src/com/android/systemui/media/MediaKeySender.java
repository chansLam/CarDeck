package com.android.systemui.media;

import android.content.Context;
import android.content.Intent;
import android.os.SystemClock;
import android.view.KeyEvent;

/**
 * Media transport keys for third-party players on the 4.4 platform.
 *
 * <p>{@code AudioManager.dispatchMediaKeyEvent} is the same path the steering-wheel keys use, so
 * it reaches whichever player currently holds the media button session — 酷我 and 酷狗 both react
 * to it. A broadcast fallback keeps the controls alive if the audio service refuses.
 */
public final class MediaKeySender {

    private MediaKeySender() {
    }

    public static void playPause(Context context) {
        send(context, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE);
    }

    public static void next(Context context) {
        send(context, KeyEvent.KEYCODE_MEDIA_NEXT);
    }

    public static void previous(Context context) {
        send(context, KeyEvent.KEYCODE_MEDIA_PREVIOUS);
    }

    public static void send(Context context, int keyCode) {
        sendTo(context, null, keyCode);
    }

    /** 暂停当前占用媒体键的那个播放器（切音乐应用前先把上一家停掉，否则两首一起唱）。 */
    public static void pauseAll(Context context) {
        sendTo(context, null, KeyEvent.KEYCODE_MEDIA_PAUSE);
    }

    /**
     * 定向发键：{@code pkg} 非空时用显式有序广播 {@code ACTION_MEDIA_BUTTON + setPackage}，只给这一家；
     * 为空时沿用全局 {@code dispatchMediaKeyEvent}（方向盘/媒体键同一条路）。
     *
     * <p>4.4 上 {@code AudioManager.dispatchMediaKeyEvent} 只会落到「当前持有媒体键会话」的应用，
     * 设置里换过应用也对不上号，所以选中第三方播放器时必须显式投递。
     */
    public static void sendTo(Context context, String pkg, int keyCode) {
        if (context == null) {
            return;
        }
        if (pkg != null && pkg.length() > 0) {
            // If KitKat RemoteController is already bound to this exact player, deliver directly
            // through MediaFocusControl (works even when the player uses a dynamic receiver).
            if (KitKatRemoteMediaBridge.isActiveClient(pkg)
                    && KitKatRemoteMediaBridge.sendMediaKey(keyCode)) {
                return;
            }
            boolean handled = false;
            try {
                long now = SystemClock.uptimeMillis();
                Intent down = new Intent(Intent.ACTION_MEDIA_BUTTON).setPackage(pkg);
                down.putExtra(Intent.EXTRA_KEY_EVENT,
                        new KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0));
                context.sendOrderedBroadcast(down, null);
                Intent up = new Intent(Intent.ACTION_MEDIA_BUTTON).setPackage(pkg);
                up.putExtra(Intent.EXTRA_KEY_EVENT,
                        new KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0));
                context.sendOrderedBroadcast(up, null);
                handled = true;
            } catch (Throwable ignored) {
                // 落到全局通道
            }
            if (handled) {
                return;
            }
        }
        try {
            android.media.AudioManager am = (android.media.AudioManager)
                    context.getSystemService(Context.AUDIO_SERVICE);
            if (am != null) {
                long now = SystemClock.uptimeMillis();
                am.dispatchMediaKeyEvent(new KeyEvent(now, now,
                        KeyEvent.ACTION_DOWN, keyCode, 0));
                am.dispatchMediaKeyEvent(new KeyEvent(now, now,
                        KeyEvent.ACTION_UP, keyCode, 0));
                return;
            }
        } catch (Throwable ignored) {
            // Fall through to the broadcast form below.
        }
        try {
            Intent down = new Intent(Intent.ACTION_MEDIA_BUTTON);
            down.putExtra(Intent.EXTRA_KEY_EVENT, new KeyEvent(KeyEvent.ACTION_DOWN, keyCode));
            context.sendOrderedBroadcast(down, null);
            Intent up = new Intent(Intent.ACTION_MEDIA_BUTTON);
            up.putExtra(Intent.EXTRA_KEY_EVENT, new KeyEvent(KeyEvent.ACTION_UP, keyCode));
            context.sendOrderedBroadcast(up, null);
        } catch (Throwable ignored) {
            // Nothing else we can do; the card stays as it is.
        }
    }
}
