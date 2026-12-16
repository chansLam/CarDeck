package com.android.systemui.statusbar.phone;

import android.content.Context;
import android.os.IBinder;
import android.os.Parcel;
import android.util.Log;

import com.android.systemui.Diag;
import com.android.systemui.perf.CarDeckBgPool;

import java.lang.reflect.Method;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Talks to the head unit's {@code coagent.settings} binder ({@code ISettingInterface}) the same
 * way the firmware's own {@code SettingManager} does.
 *
 * <p>Why not {@code AudioManager.adjustStreamVolume()}: on this ROM the audible volume is the MCU
 * 0..40 media/phone channel, not Android's 0..15 stream. The steering-wheel broadcast is only a
 * notification — nothing in the factory key manager turns VOLUP/VOLDOWN/MUTE into a volume change
 * once CarDeck owns the status bar, so we call the settings service directly and then read the
 * resulting {@code SettingsInfo} back for the HUD.
 *
 * <p>Transaction codes come from the decompiled {@code ISettingInterface.Stub} and live in
 * {@link SettingVolumeContract}: 2 media, 3 phone, 4 navi, 6 tts, 43 seek-bar slip,
 * 9/10 step, 13 mute, 22 getSettingsInfo. Transaction 44 opens the factory window and is
 * never sent from here.
 */
public final class HeadUnitVolumeBridge {
    private static final String TAG = "CarDeck.HeadUnitVolume";
    private static final String SERVICE_NAME = "coagent.settings";
    private static final String IFACE_DESCRIPTOR = "com.coagent.proxy.binder.service.ISettingInterface";

    private static final int TX_SET_MEDIA_VOLUME = SettingVolumeContract.TX_SET_MEDIA_VOLUME;
    private static final int TX_SET_PHONE_VOLUME = SettingVolumeContract.TX_SET_PHONE_VOLUME;
    private static final int TX_SET_TTS_VOLUME = SettingVolumeContract.TX_SET_TTS_VOLUME;
    private static final int TX_SET_VOLUME_UP = 9;
    private static final int TX_SET_VOLUME_DOWN = 10;
    private static final int TX_SET_MUTE = 13;
    private static final int TX_GET_SETTINGS_INFO = 22;

    /** Factory WTVolumePanel scale for media / phone / navi / tts. */
    public static final int MAX_VOLUME = SettingVolumeContract.MAX_VOLUME;

    private static HeadUnitVolumeBridge sInstance;

    private final Context mContext;
    private final Executor mAsyncExecutor = CarDeckBgPool.newSerialExecutor();
    private final AtomicInteger mPendingAsyncVolume = new AtomicInteger(-1);
    private final AtomicBoolean mAsyncFlushScheduled = new AtomicBoolean(false);
    private final AtomicInteger mPendingSlip = new AtomicInteger(-1);
    private final AtomicBoolean mSlipFlushScheduled = new AtomicBoolean(false);
    private volatile IBinder mBinder;

    /**
     * The level we last asked the MCU for. {@code getSettingsInfo()} is answered asynchronously
     * while the MCU applies the request, so a snapshot taken right after a step still carries
     * the previous value; stepping from that stale read is what made the HUD jump by 2 and made
     * "minus" look like "plus" once the readback caught up. For a short window we step from our
     * own target instead.
     */
    private volatile int mPendingVolume = -1;
    private volatile long mPendingAt;
    private static final long PENDING_WINDOW_MS = 900L;

    /** Snapshot of the MCU volume channels read from {@code getSettingsInfo()}. */
    public static final class Snapshot {
        public final int media;
        public final int phone;
        public final int navi;
        public final boolean muted;
        public final boolean show;

        Snapshot(int media, int phone, int navi, boolean muted, boolean show) {
            this.media = media;
            this.phone = phone;
            this.navi = navi;
            this.muted = muted;
            this.show = show;
        }
    }

    public static synchronized HeadUnitVolumeBridge get(Context context) {
        if (sInstance == null) {
            Context app = context.getApplicationContext();
            sInstance = new HeadUnitVolumeBridge(app != null ? app : context);
        }
        return sInstance;
    }

    /** KitKat OEM builds may expose isStreamMute as a hidden method. */
    public static boolean isMusicMuted(android.media.AudioManager audio) {
        int stream = android.media.AudioManager.STREAM_MUSIC;
        try {
            if (LegacyMute.METHOD != null) {
                return (Boolean) LegacyMute.METHOD.invoke(audio, stream);
            }
        } catch (Exception ignored) {
            // Some firmware exposes the method but rejects calls.
        }
        return audio.getStreamVolume(stream) == 0;
    }

    private static final class LegacyMute {
        static final java.lang.reflect.Method METHOD = find();
        static java.lang.reflect.Method find() {
            try {
                return android.media.AudioManager.class.getMethod("isStreamMute", int.class);
            } catch (Exception ignored) {
                return null;
            }
        }
    }

    private HeadUnitVolumeBridge(Context context) {
        mContext = context;
    }

    private IBinder binder() {
        IBinder cached = mBinder;
        if (cached != null && cached.isBinderAlive()) {
            return cached;
        }
        mBinder = null;
        IBinder found = com.android.systemui.core.ipc.HiddenApiBridge.getService(SERVICE_NAME);
        if (found == null) {
            Diag.data(mContext, "VOLUME.hw", SERVICE_NAME + " missing");
            return null;
        }
        mBinder = found;
        return found;
    }

    /** True once the settings service answered; lets callers pick the 0..40 HUD path. */
    public boolean isAvailable() {
        return binder() != null;
    }

    /** One volume-key step on the MCU channel. Returns the snapshot after the step, or null. */
    public Snapshot step(boolean up) {
        return stepBy(up ? 1 : -1);
    }

    /**
     * Moves the media channel by exactly {@code delta} units (0..40) and returns a snapshot that
     * already carries the requested level.
     *
     * <p>{@link #step(boolean)} used to call {@code setVolumeUp()/setVolumeDown()}, whose MCU step
     * is 2 units on the 0..40 scale — one physical press moved the HUD by 2 and the raw key
     * broadcast (which repeats several times per press) multiplied that further. Writing the
     * absolute level the same way the factory seek bar does makes every accepted key event exactly
     * one unit, whatever the firmware's own step size is.
     */
    public Snapshot stepBy(int delta) {
        IBinder target = binder();
        if (target == null) {
            return null;
        }
        Snapshot before = snapshot();
        int base;
        long now = android.os.SystemClock.uptimeMillis();
        if (mPendingVolume >= 0 && now - mPendingAt < PENDING_WINDOW_MS) {
            base = mPendingVolume;
        } else if (before != null) {
            base = before.media;
        } else {
            return null;
        }
        int want = Math.max(0, Math.min(MAX_VOLUME, base + delta));
        boolean ok = want == base || transactInt(target, TX_SET_MEDIA_VOLUME, want, "setMediaVolume");
        if (!ok) {
            Diag.data(mContext, "VOLUME.hw", "step delta=" + delta + " ok=false base=" + base);
            return before;
        }
        mPendingVolume = want;
        mPendingAt = now;
        Snapshot after = new Snapshot(want,
                before == null ? -1 : before.phone,
                before == null ? -1 : before.navi,
                before != null && before.muted,
                before != null && before.show);
        Diag.data(mContext, "VOLUME.hw", "step delta=" + delta + " base=" + base + " -> " + want
                + " muted=" + after.muted);
        return after;
    }

    /** Absolute 0..40 media volume (seek-bar drag). */
    public Snapshot setMediaVolume(int volume) {
        IBinder target = binder();
        if (target == null) {
            return null;
        }
        int clamped = Math.max(0, Math.min(MAX_VOLUME, volume));
        boolean ok = transactInt(target, TX_SET_MEDIA_VOLUME, clamped, "setMediaVolume");
        if (ok) {
            mPendingVolume = clamped;
            mPendingAt = android.os.SystemClock.uptimeMillis();
        }
        Snapshot after = ok ? snapshot() : null;
        Diag.data(mContext, "VOLUME.hw", "setMediaVolume=" + clamped + " ok=" + ok);
        return after;
    }

    /**
     * Coalesced off-main-thread volume write for SeekBar dragging. Keeps only the latest target
     * so rapid drag events never queue up blocking MCU Binder transactions on the UI thread.
     */
    public void setMediaVolumeAsync(int volume) {
        setChannelVolumeAsync(TX_SET_MEDIA_VOLUME, volume);
    }

    public void setPhoneVolumeAsync(int volume) {
        setChannelVolumeAsync(TX_SET_PHONE_VOLUME, volume);
    }

    public void setTtsVolumeAsync(int volume) {
        setChannelVolumeAsync(TX_SET_TTS_VOLUME, volume);
    }

    /**
     * Seek-bar write. {@code setVolume_slip(index, value)} updates the channel on screen
     * without {@code setVolumeShow}, which would open the factory volume window.
     */
    public void setVolumeSlipAsync(int index, int volume) {
        final int packed = SettingVolumeContract.packSlip(index, volume);
        if (SettingVolumeContract.slipIndex(packed) == SettingVolumeContract.INDEX_MEDIA) {
            mPendingVolume = SettingVolumeContract.slipVolume(packed);
            mPendingAt = android.os.SystemClock.uptimeMillis();
        }
        mPendingSlip.set(packed);
        if (mSlipFlushScheduled.compareAndSet(false, true)) {
            mAsyncExecutor.execute(mSlipFlushTask);
        }
    }

    private final Runnable mSlipFlushTask = new Runnable() {
        @Override
        public void run() {
            try {
                while (true) {
                    int packed = mPendingSlip.getAndSet(-1);
                    if (packed < 0) {
                        return;
                    }
                    IBinder target = binder();
                    if (target == null) {
                        return;
                    }
                    int index = SettingVolumeContract.slipIndex(packed);
                    int volume = SettingVolumeContract.slipVolume(packed);
                    boolean ok = transactIntInt(target, SettingVolumeContract.TX_SET_VOLUME_SLIP,
                            index, volume, "setVolume_slip");
                    Diag.data(mContext, "VOLUME.hw",
                            "slip index=" + index + " vol=" + volume + " ok=" + ok);
                }
            } finally {
                mSlipFlushScheduled.set(false);
                if (mPendingSlip.get() >= 0 && mSlipFlushScheduled.compareAndSet(false, true)) {
                    mAsyncExecutor.execute(this);
                }
            }
        }
    };

    private void setChannelVolumeAsync(final int code, int volume) {
        int clamped = Math.max(0, Math.min(MAX_VOLUME, volume));
        if (code == TX_SET_MEDIA_VOLUME) {
            mPendingVolume = clamped;
            mPendingAt = android.os.SystemClock.uptimeMillis();
            mPendingAsyncVolume.set(clamped);
        } else {
            mAsyncExecutor.execute(new Runnable() {
                @Override
                public void run() {
                    IBinder target = binder();
                    if (target != null) {
                        transactInt(target, code, clamped, "setChannelVolumeAsync");
                    }
                }
            });
            return;
        }
        if (mAsyncFlushScheduled.compareAndSet(false, true)) {
            mAsyncExecutor.execute(mAsyncFlushTask);
        }
    }

    private final Runnable mAsyncFlushTask = new Runnable() {
        @Override
        public void run() {
            try {
                while (true) {
                    int targetVol = mPendingAsyncVolume.getAndSet(-1);
                    if (targetVol < 0) {
                        return;
                    }
                    IBinder target = binder();
                    if (target == null) {
                        return;
                    }
                    long t0 = android.os.SystemClock.uptimeMillis();
                    boolean ok = transactInt(target, TX_SET_MEDIA_VOLUME, targetVol,
                            "setMediaVolumeAsync");
                    long elapsed = android.os.SystemClock.uptimeMillis() - t0;
                    if (ok) {
                        mPendingVolume = targetVol;
                        mPendingAt = android.os.SystemClock.uptimeMillis();
                    }
                    Diag.data(mContext, "PERF.volume.async",
                            "vol=" + targetVol + " ok=" + ok + " ms=" + elapsed);
                }
            } finally {
                mAsyncFlushScheduled.set(false);
                if (mPendingAsyncVolume.get() >= 0
                        && mAsyncFlushScheduled.compareAndSet(false, true)) {
                    mAsyncExecutor.execute(this);
                }
            }
        }
    };

    /** Mute toggle based on the live MCU flag; unmutes when the state cannot be read. */
    public Snapshot toggleMute() {
        IBinder target = binder();
        if (target == null) {
            return null;
        }
        Snapshot before = snapshot();
        boolean next = before != null && !before.muted;
        boolean ok = transactBool(target, TX_SET_MUTE, next, "setMute");
        Snapshot after = ok ? snapshot() : before;
        Diag.data(mContext, "VOLUME.hw", "mute " + (before == null ? "?" : before.muted)
                + "->" + next + " ok=" + ok);
        return after;
    }

    /** Reads {@code SettingsInfo}; null when the service or the parcel layout is unavailable. */
    public Snapshot snapshot() {
        IBinder target = binder();
        if (target == null) {
            return null;
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(IFACE_DESCRIPTOR);
            target.transact(TX_GET_SETTINGS_INFO, data, reply, 0);
            reply.readException();
            if (reply.readInt() == 0) {
                Diag.data(mContext, "VOLUME.hw", "settingsInfo=null");
                return null;
            }
            reply.readInt(); // currentBrightness
            reply.readInt(); // currentVolumeIndex
            reply.readInt(); // currentVolume
            int media = reply.readInt();
            int phone = reply.readInt();
            int navi = reply.readInt();
            reply.readInt(); // beep
            reply.readInt(); // radar
            reply.readString(); // mcuVersion
            reply.readInt(); // brightnessAuto
            reply.readInt(); // currentRTC
            boolean muted = reply.readInt() != 0;
            reply.readInt(); // beepModel
            boolean show = reply.readInt() != 0;
            return new Snapshot(media, phone, navi, muted, show);
        } catch (Throwable t) {
            Log.w(TAG, "getSettingsInfo failed: " + t);
            Diag.data(mContext, "VOLUME.hw", "read failed: " + t.getClass().getSimpleName());
            return null;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private boolean transactVoid(IBinder target, int code, String label) {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(IFACE_DESCRIPTOR);
            target.transact(code, data, reply, 0);
            reply.readException();
            return true;
        } catch (Throwable t) {
            Log.w(TAG, label + " tx" + code + " failed: " + t);
            return false;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private boolean transactInt(IBinder target, int code, int value, String label) {
        return transactInts(target, code, label, value);
    }

    private boolean transactIntInt(IBinder target, int code, int first, int second, String label) {
        return transactInts(target, code, label, first, second);
    }

    private boolean transactInts(IBinder target, int code, String label, int... values) {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(IFACE_DESCRIPTOR);
            for (int value : values) {
                data.writeInt(value);
            }
            target.transact(code, data, reply, 0);
            reply.readException();
            return true;
        } catch (Throwable t) {
            Log.w(TAG, label + " tx" + code + " failed: " + t);
            return false;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private boolean transactBool(IBinder target, int code, boolean value, String label) {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(IFACE_DESCRIPTOR);
            data.writeInt(value ? 1 : 0);
            target.transact(code, data, reply, 0);
            reply.readException();
            return true;
        } catch (Throwable t) {
            Log.w(TAG, label + " tx" + code + " failed: " + t);
            return false;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }
}
