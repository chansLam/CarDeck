package com.android.systemui.statusbar.phone;

import com.android.systemui.glass.Frost;

import android.app.Dialog;
import android.content.Context;
import android.graphics.drawable.ColorDrawable;
import android.media.AudioManager;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.ImageView;
import android.widget.SeekBar;
import android.widget.TextView;

import com.android.systemui.Diag;
import com.android.systemui.R;
import com.android.systemui.ui.CarDeckTheme;

/**
 * Factory volume dialog, rebuilt on top of {@link AudioManager} (the original routed everything
 * through the incall {@code SettingManager}, which is not part of CarDeck).
 *
 * <p>This is the reference plate of the cockpit: {@code wt_volume_panel.xml}, 720 x 128 px,
 * centred on the display with its bottom edge on {@link HudMetrics#HUD_BOTTOM}, and the same
 * fade/slide in-out as every other HUD. Window type {@code TYPE_SYSTEM_ERROR}, 2 s idle
 * timeout that restarts on every touch, and the mute icon swap.
 *
 * <p>The audible volume is the MCU 0..40 media channel, so when {@link HeadUnitVolumeBridge} is
 * reachable the HUD shows that value (and seek-bar drags write it back) instead of Android's
 * 0..15 STREAM_MUSIC.
 */
public class WTVolumePanel {
    private static final String TAG = "CarDeck.WTVolumePanel";
    private static final long TIMEOUT_MS = 2000L;
    /**
     * Factory navigation channel: {@code WTVolumePanel} keeps navigation on Android stream 10 and
     * never assumes a scale — it reads {@code getStreamMaxVolume(10)} / {@code getStreamVolume(10)}
     * and writes back with {@code setStreamVolume(10, value, 4)}.
     */
    private static final int NAVI_STREAM = 10;

    private static WTVolumePanel sInstance;

    private final Context mContext;
    private final AudioManager mAudioManager;
    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private View mView;
    private CustomSeekBar mSeekBar;
    private TextView mTitle;
    private TextView mProgressText;
    private ImageView mIcon;
    private Dialog mDialog;
    private int mExternalIndex = -1;
    private int mExternalVolume = -1;
    /** Last value read back from {@code coagent.settings}; -1 until the first successful read. */
    private int mHeadUnitMedia = -1;
    private boolean mHeadUnitMuted;
    private boolean mHeadUnitRead;
    private boolean mHeadUnitReadTried;
    private int mLastIconRes = -1;
    private final Runnable mTimeout = new Runnable() {
        @Override
        public void run() {
            dismiss();
        }
    };

    public static synchronized WTVolumePanel getInstance(Context context) {
        if (sInstance == null) {
            sInstance = new WTVolumePanel(context.getApplicationContext());
        }
        return sInstance;
    }

    /** Dismisses the HUD if it was ever instantiated (safe for service teardown). */
    public static synchronized void dismissIfCreated() {
        if (sInstance != null) {
            sInstance.dismiss();
        }
    }

    private WTVolumePanel(Context context) {
        mContext = context;
        mAudioManager = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        if (Looper.myLooper() == Looper.getMainLooper()) {
            ensureBuilt();
        } else {
            mHandler.post(new Runnable() {
                @Override
                public void run() {
                    ensureBuilt();
                }
            });
        }
    }

    private void ensureBuilt() {
        if (mDialog != null) {
            return;
        }
        mView = LayoutInflater.from(mContext).inflate(R.layout.wt_volume_panel, null);
        Frost.bindAll(mView);
        mView.setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, MotionEvent event) {
                resetTimeout();
                return false;
            }
        });
        mTitle = (TextView) mView.findViewById(R.id.title);
        mProgressText = (TextView) mView.findViewById(R.id.mProgressText);
        mSeekBar = (CustomSeekBar) mView.findViewById(R.id.seekbar);
        mIcon = (ImageView) mView.findViewById(R.id.ico);
        mSeekBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                mProgressText.setText(String.valueOf(progress));
                resetTimeout();
                if (fromUser) {
                    applySeek(progress);
                }
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
                resetTimeout();
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
                resetTimeout();
            }
        });

        mDialog = new Dialog(mContext, R.style.wt_VolumeTheme) {
            @Override
            public boolean onTouchEvent(MotionEvent event) {
                if (isShowing() && event.getAction() == MotionEvent.ACTION_OUTSIDE) {
                    dismiss();
                    return true;
                }
                if (isShowing()) {
                    resetTimeout();
                }
                return false;
            }
        };
        mDialog.setContentView(mView);
        applyWindow(mDialog.getWindow());
    }

    /** Seek-bar drag: the HUD may be on the MCU 0..40 scale, so follow whichever it shows. */
    private void applySeek(int progress) {
        if (mExternalIndex == SettingVolumeContract.INDEX_NAVI && mAudioManager != null) {
            // Factory: the navi plate drives stream 10 directly, so the seek range is the stream's
            // own range instead of the MCU 0..40 media scale.
            int max = mAudioManager.getStreamMaxVolume(NAVI_STREAM);
            int value = Math.max(0, Math.min(max > 0 ? max : progress, progress));
            try {
                mAudioManager.setStreamVolume(NAVI_STREAM, value, AudioManager.FLAG_PLAY_SOUND);
            } catch (Throwable t) {
                Log.w(TAG, "navi setStreamVolume failed: " + t);
            }
            mExternalVolume = value;
            return;
        }
        if (mHeadUnitRead || mExternalIndex >= 0) {
            HeadUnitVolumeBridge bridge = HeadUnitVolumeBridge.get(mContext);
            bridge.setVolumeSlipAsync(mExternalIndex, progress);
            mHeadUnitMedia = progress;
            mHeadUnitMuted = progress == 0;
            if (mExternalIndex >= 0 && mExternalVolume >= 0) {
                mExternalVolume = progress;
            }
            return;
        }
        if (mAudioManager != null) {
            mAudioManager.setStreamVolume(AudioManager.STREAM_MUSIC, progress, 0);
        }
    }

    private void applyWindow(Window window) {
        window.setFormat(android.graphics.PixelFormat.TRANSLUCENT);
        window.setGravity(android.view.Gravity.TOP | android.view.Gravity.CENTER_HORIZONTAL);
        window.setBackgroundDrawable(new ColorDrawable(android.graphics.Color.TRANSPARENT));
        window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        WindowManager.LayoutParams lp = window.getAttributes();
        lp.token = null;
        lp.type = WindowManager.LayoutParams.TYPE_SYSTEM_ERROR; // factory WTVolumePanel uses 2010 (TYPE_SYSTEM_ERROR on KitKat)
        lp.format = android.graphics.PixelFormat.TRANSLUCENT;
        // Factory box, 1:1: WTVolumePanel sets 862 x 172 at y = 494. Every channel (media,
        // phone, navi, tts) shares this one plate; only the title changes.
        lp.width = HudMetrics.FACTORY_VOLUME_W;
        lp.height = HudMetrics.FACTORY_VOLUME_H;
        lp.x = 0;
        lp.y = HudMetrics.FACTORY_VOLUME_TOP;
        // PRIVATE_FLAG_LAYOUT_CHILD_WINDOW_IN_PARENT_FRAME (0x20) is a hidden field.
        applyPrivateFlag(lp, 0x20);
        window.setAttributes(lp);
        window.addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED);
        Diag.data(mContext, "PANEL VOLUME", "w=" + HudMetrics.FACTORY_VOLUME_W
                + " h=" + HudMetrics.FACTORY_VOLUME_H
                + " x=" + HudMetrics.centeredX(mContext, HudMetrics.FACTORY_VOLUME_W)
                + " y=" + lp.y + " radius=20 factory=1:1");
    }

    private static void applyPrivateFlag(WindowManager.LayoutParams lp, int flag) {
        try {
            java.lang.reflect.Field f =
                    WindowManager.LayoutParams.class.getDeclaredField("privateFlags");
            f.setAccessible(true);
            f.setInt(lp, f.getInt(lp) | flag);
        } catch (Throwable t) {
            Log.w(TAG, "privateFlags reflection failed: " + t);
        }
    }

    private boolean onMainThread() {
        return Looper.myLooper() == Looper.getMainLooper();
    }

    /** Shows an already known MCU level without re-reading the (lagging) settings snapshot. */
    public void showLevel(final int media, final boolean muted) {
        if (!onMainThread()) {
            mHandler.post(new Runnable() {
                @Override
                public void run() {
                    showLevel(media, muted);
                }
            });
            return;
        }
        mExternalIndex = -1;
        mExternalVolume = -1;
        mHeadUnitReadTried = true;
        mHeadUnitRead = true;
        mHeadUnitMedia = media;
        mHeadUnitMuted = muted;
        ensureBuilt();
        refresh();
        show();
    }

    /** Re-reads the media stream and shows the dialog. */
    public void onVolumeChanged() {
        if (!onMainThread()) {
            mHandler.post(new Runnable() {
                @Override
                public void run() {
                    onVolumeChanged();
                }
            });
            return;
        }
        mExternalIndex = -1;
        mExternalVolume = -1;
        readHeadUnit();
        ensureBuilt();
        refresh();
        show();
    }

    /** Reads the MCU 0..40 media channel once per key press so refresh() can prefer it. */
    private void readHeadUnit() {
        HeadUnitVolumeBridge.Snapshot snap = HeadUnitVolumeBridge.get(mContext).snapshot();
        mHeadUnitReadTried = true;
        if (snap == null) {
            mHeadUnitRead = false;
            return;
        }
        mHeadUnitMedia = snap.media;
        mHeadUnitMuted = snap.muted;
        mHeadUnitRead = true;
    }

    /** Head-unit SettingManager callback: index 0=media, 1=phone, 3=tts (scale 0..40). */
    public void onExternalVolumeChanged(final int index, final int volume, final boolean needShow) {
        if (!onMainThread()) {
            mHandler.post(new Runnable() {
                @Override
                public void run() {
                    onExternalVolumeChanged(index, volume, needShow);
                }
            });
            return;
        }
        mExternalIndex = index;
        mExternalVolume = volume;
        mHeadUnitRead = false;
        ensureBuilt();
        refresh();
        Diag.data(mContext, "VOLUME.hud", "external callback needShow=" + needShow);
        // needShow asks the factory window to draw. CarDeck never sends setVolumeShow, so the
        // flag is often false for a real key. This HUD is the one the driver sees.
        show();
    }

    public void refresh() {
        ensureBuilt();
        if (mDialog == null || mAudioManager == null) {
            return;
        }
        CarDeckTheme.Palette palette = CarDeckTheme.current(mContext);
        Frost.applyTheme(mView, palette);
        if (mSeekBar != null) {
            mSeekBar.applyTheme(palette);
            Frost.tintSeekBar(mSeekBar, palette);
        }
        if (mTitle != null) {
            mTitle.setTextColor(palette.textPrimary);
        }
        if (mProgressText != null) {
            mProgressText.setTextColor(palette.textPrimary);
        }
        boolean callAudible = carPlayCallAudible();
        if (mHeadUnitRead && mExternalIndex < 0) {
            boolean silent = mHeadUnitMuted || mHeadUnitMedia == 0;
            mSeekBar.setMax(HeadUnitVolumeBridge.MAX_VOLUME);
            int clamped = Math.max(0, Math.min(HeadUnitVolumeBridge.MAX_VOLUME, mHeadUnitMedia));
            mSeekBar.setProgress(clamped);
            mTitle.setText(silent ? R.string.mute
                    : SettingVolumeContract.titleRes(SettingVolumeContract.INDEX_MEDIA, false, callAudible));
            mProgressText.setText(String.valueOf(mHeadUnitMedia));
            setIconRes(silent ? R.drawable.mute_dialog_image : R.drawable.volume_dialog_image);
            Diag.data(mContext, "VOLUME.hud", "hw media=" + mHeadUnitMedia + "/"
                    + HeadUnitVolumeBridge.MAX_VOLUME + " muted=" + mHeadUnitMuted);
            return;
        }
        boolean muted = HeadUnitVolumeBridge.isMusicMuted(mAudioManager);
        if (mExternalIndex >= 0 && mExternalVolume >= 0) {
            int shown = mExternalVolume;
            int max = HeadUnitVolumeBridge.MAX_VOLUME;
            if (mExternalIndex == SettingVolumeContract.INDEX_NAVI) {
                // Factory reads the platform navi stream, so neither the ceiling nor the value is
                // the MCU 0..40 media scale: max = getStreamMaxVolume(10), value =
                // getStreamVolume(10).
                int naviMax = mAudioManager.getStreamMaxVolume(NAVI_STREAM);
                if (naviMax > 0) {
                    max = naviMax;
                }
                int naviVol = mAudioManager.getStreamVolume(NAVI_STREAM);
                if (naviVol >= 0) {
                    shown = naviVol;
                }
                Diag.data(mContext, "VOLUME.navi", "reported=" + mExternalVolume
                        + " stream=" + NAVI_STREAM + " vol=" + naviVol + " max=" + naviMax);
            }
            mSeekBar.setMax(max);
            int clamped = Math.max(0, Math.min(max, shown));
            mSeekBar.setProgress(clamped);
            mProgressText.setText(String.valueOf(clamped));
            mTitle.setText(SettingVolumeContract.titleRes(
                    mExternalIndex, muted || clamped == 0, callAudible));
            setIconRes(muted || clamped == 0
                    ? R.drawable.mute_dialog_image : R.drawable.volume_dialog_image);
            Diag.data(mContext, "VOLUME.hud", "extIdx=" + mExternalIndex
                    + " vol=" + clamped + " reported=" + mExternalVolume + " muted=" + muted);
            return;
        }
        int max = Math.max(1, mAudioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
        int current = mAudioManager.getStreamVolume(AudioManager.STREAM_MUSIC);
        mSeekBar.setMax(max);
        int clamped = Math.max(0, Math.min(max, current));
        mSeekBar.setProgress(clamped);
        mTitle.setText(muted ? R.string.mute
                : SettingVolumeContract.titleRes(SettingVolumeContract.INDEX_MEDIA, false, callAudible));
        mProgressText.setText(String.valueOf(current));
        setIconRes(muted ? R.drawable.mute_dialog_image : R.drawable.volume_dialog_image);
        Diag.data(mContext, "VOLUME.hud", "stream=MUSIC vol=" + current + "/" + max
                + " muted=" + muted + " hwRead=" + mHeadUnitReadTried);
    }

    private boolean carPlayCallAudible() {
        try {
            return Settings.System.getInt(mContext.getContentResolver(),
                    SettingVolumeContract.CALL_AUDIBLE_SETTING, 0) != 0;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void setIconRes(int resId) {
        if (mIcon != null && mLastIconRes != resId) {
            mLastIconRes = resId;
            mIcon.setBackgroundResource(resId);
        }
    }

    /** Shows the HUD and leaves it up (emulator inspection via the DEMO service command). */
    public void showForDebug() {
        if (!onMainThread()) {
            mHandler.post(new Runnable() {
                @Override
                public void run() {
                    showForDebug();
                }
            });
            return;
        }
        PlateGate.showOnly(PlateGate.VOLUME);
        mExternalIndex = -1;
        mExternalVolume = -1;
        ensureBuilt();
        refresh();
        mHandler.removeCallbacks(mTimeout);
        if (mDialog != null && !mDialog.isShowing()) {
            try {
                com.android.systemui.bridge.WindowTypes.show(mDialog);
                HudMetrics.animateIn(mDialog.getWindow().getDecorView());
            } catch (Throwable t) {
                Log.e(TAG, "show volume dialog failed", t);
            }
        }
    }

    private void show() {
        if (!onMainThread()) {
            mHandler.post(new Runnable() {
                @Override
                public void run() {
                    show();
                }
            });
            return;
        }
        ensureBuilt();
        PlateGate.showOnly(PlateGate.VOLUME);
        resetTimeout();
        // Factory {@code WTVolumePanel.show()} is gated on mIsValidated (2 s after construction):
        // a volume key press during boot must not flash the plate.
        if (!AcHudPolicy.isReady(mContext)) {
            Log.i(TAG, "show skipped: HUD not ready yet");
            return;
        }
        if (mDialog == null || mDialog.isShowing()) {
            return;
        }
        try {
            com.android.systemui.bridge.WindowTypes.show(mDialog);
            HudMetrics.animateIn(mDialog.getWindow().getDecorView());
        } catch (Throwable t) {
            Log.e(TAG, "show volume dialog failed", t);
        }
    }

    public void dismiss() {
        if (!onMainThread()) {
            mHandler.post(new Runnable() {
                @Override
                public void run() {
                    dismiss();
                }
            });
            return;
        }
        mHandler.removeCallbacks(mTimeout);
        if (mDialog != null && mDialog.isShowing()) {
            try {
                if (mDialog.getWindow() != null) {
                    HudMetrics.animateOut(mDialog.getWindow().getDecorView());
                }
                mDialog.dismiss();
            } catch (Throwable t) {
                Log.w(TAG, "dismiss volume dialog failed: " + t);
            }
        }
    }

    private void resetTimeout() {
        mHandler.removeCallbacks(mTimeout);
        mHandler.postDelayed(mTimeout, TIMEOUT_MS);
    }
}
