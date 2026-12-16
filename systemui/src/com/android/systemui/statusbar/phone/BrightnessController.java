package com.android.systemui.statusbar.phone;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.database.ContentObserver;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.View;
import android.widget.ImageView;
import android.widget.SeekBar;

import com.android.systemui.R;
import com.android.systemui.glass.Frost;
import com.android.systemui.perf.CarDeckBgPool;
import com.android.systemui.ui.CarDeckTheme;

import java.util.concurrent.Executor;

/**
 * Binds {@code layout/normal_brightness.xml} (and {@code brightness_hud_panel.xml}) to the
 * head unit's hardware brightness via {@link HeadUnitBrightnessBridge}.
 *
 * <p>Uses the OEM {@code 0..10} step scale (mapped to MCU {@code 0..20} via
 * {@code coagent.settings} {@code setBrigness(step * 2)}): dragging writes immediately, releasing
 * persists, and +/- buttons step by 1. Falls back to {@code Settings.System.SCREEN_BRIGHTNESS}
 * when {@code coagent.settings} is unavailable.
 */
public class BrightnessController implements HeadUnitBrightnessBridge.Listener {
    private static final int MAX_STEP = HeadUnitBrightnessBridge.MAX_STEP;
    private static final int STEP = 1;

    private final Context mContext;
    private final HeadUnitBrightnessBridge mBridge;
    private final WTSeekBar mSeekBar;
    private final ImageView mAutoButton;
    private final View mMinus;
    private final View mPlus;
    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private Frost.HudCircularGaugeDrawable mHudGauge;

    private boolean mTracking;
    private boolean mAttached;
    private int mLastWrittenStep = -1;
    private int mLastAutoIconRes = -1;
    private int mLastPaletteKey = 0;
    /** Last auto flag applied to the UI; drives the optimistic auto toggle. Main thread. */
    private boolean mLastAuto;
    /** Bumped for every hardware read; stale async results are dropped. Main thread. */
    private int mSyncGen;
    /**
     * {@code coagent.settings} reads/writes (getSettingsInfo, tx24/tx52) are synchronous binder
     * calls that can block for tens of ms while the MCU is busy; keep them off the UI thread and
     * serialized so a toggle's write always lands before its read-back.
     */
    private final Executor mIo = CarDeckBgPool.newSerialExecutor();
    private final Runnable mReleaseMoveRunnable = new Runnable() {
        @Override
        public void run() {
            if (mSeekBar != null) {
                mSeekBar.setMoveStatus(false);
            }
        }
    };

    private final ContentObserver mObserver = new ContentObserver(mHandler) {
        @Override
        public void onChange(boolean selfChange) {
            if (!mTracking) {
                syncFromHardware();
            }
        }
    };

    private final BroadcastReceiver mScreenReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            syncFromHardware();
        }
    };

    public BrightnessController(Context context, View brightnessView) {
        mContext = context;
        mBridge = HeadUnitBrightnessBridge.get(context);
        mSeekBar = (WTSeekBar) brightnessView.findViewById(R.id.sbar_brightness);
        mAutoButton = (ImageView) brightnessView.findViewById(R.id.auto_brightness);
        mMinus = brightnessView.findViewById(R.id.liangdu_jian);
        mPlus = brightnessView.findViewById(R.id.liangdu_jia);
        if (mSeekBar != null) {
            mSeekBar.setMax(MAX_STEP);
            mSeekBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                @Override
                public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                    if (mHudGauge != null) {
                        mHudGauge.setFraction((float) progress / (float) Math.max(1, MAX_STEP));
                    }
                    if (fromUser && progress != mLastWrittenStep) {
                        mLastWrittenStep = progress;
                        mBridge.setBrightnessStepAsync(progress, false);
                    }
                }

                @Override
                public void onStartTrackingTouch(SeekBar seekBar) {
                    mTracking = true;
                    mLastWrittenStep = -1;
                    mSeekBar.setMoveStatus(true);
                }

                @Override
                public void onStopTrackingTouch(SeekBar seekBar) {
                    mTracking = false;
                    mSeekBar.setMoveStatus(false);
                    int finalStep = seekBar.getProgress();
                    mLastWrittenStep = finalStep;
                    mBridge.setBrightnessStepAsync(finalStep, true);
                }
            });
        }
        if (mMinus != null) {
            mMinus.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    step(-STEP);
                }
            });
        }
        if (mPlus != null) {
            mPlus.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    step(STEP);
                }
            });
        }
        if (mAutoButton != null) {
            mAutoButton.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    toggleAutoBrightness();
                }
            });
        }
    }

    public void attach() {
        if (mAttached) {
            return;
        }
        mAttached = true;
        mBridge.addListener(this);
        com.android.systemui.core.perf.MainThreadAndObservers.registerObserverSafe(
                mContext, Settings.System.getUriFor(Settings.System.SCREEN_BRIGHTNESS), false, mObserver);
        com.android.systemui.core.perf.MainThreadAndObservers.registerReceiverSafe(
                mContext, mScreenReceiver, new IntentFilter(Intent.ACTION_SCREEN_ON));
        syncFromHardware();
    }

    public void detach() {
        mHandler.removeCallbacks(mReleaseMoveRunnable);
        if (!mAttached) {
            return;
        }
        mAttached = false;
        mBridge.removeListener(this);
        com.android.systemui.core.perf.MainThreadAndObservers.unregisterObserverSafe(mContext, mObserver);
        com.android.systemui.core.perf.MainThreadAndObservers.unregisterReceiverSafe(mContext, mScreenReceiver);
    }

    /** Re-reads hardware brightness whenever the shade or HUD opens. */
    public void refresh() {
        syncFromHardware();
    }

    /** Enables the compact circular HUD gauge ring on the plus-button dial slot (BrightnessHud only). */
    public void enableHudGauge(CarDeckTheme.Palette palette) {
        if (mPlus == null) return;
        if (mHudGauge == null) {
            mHudGauge = new Frost.HudCircularGaugeDrawable(palette);
        } else {
            mHudGauge.applyTheme(palette);
        }
        mPlus.setBackground(mHudGauge);
        if (mSeekBar != null) {
            mHudGauge.setFraction((float) mSeekBar.getProgress() / (float) Math.max(1, MAX_STEP));
        }
    }

    /** Applies the active theme accent and monochrome disc styling to the brightness controls. */
    public void applyTheme(CarDeckTheme.Palette palette) {
        if (palette == null) return;
        int key = (palette.id * 37) ^ (palette.night ? 1 : 0) ^ (palette.accent * 31) ^ (palette.cardFill * 17);
        if (key == mLastPaletteKey) {
            return;
        }
        mLastPaletteKey = key;
        if (mSeekBar != null) {
            mSeekBar.applyTheme(palette);
            Frost.tintSeekBar(mSeekBar, palette);
        }
        if (mMinus != null) {
            mMinus.setBackground(Frost.discDrawable(palette, false));
        }
        if (mPlus != null) {
            if (mHudGauge != null) {
                mHudGauge.applyTheme(palette);
                mPlus.setBackground(mHudGauge);
            } else {
                mPlus.setBackground(Frost.discDrawable(palette, false));
            }
        }
    }

    private void syncFromHardware() {
        if (mSeekBar == null) {
            return;
        }
        final int gen = ++mSyncGen;
        mIo.execute(new Runnable() {
            @Override
            public void run() {
                final HeadUnitBrightnessBridge.Snapshot snap = mBridge.snapshot();
                postSnapshot(gen, snap);
            }
        });
    }

    private void postSnapshot(final int gen, final HeadUnitBrightnessBridge.Snapshot snap) {
        mHandler.post(new Runnable() {
            @Override
            public void run() {
                if (gen == mSyncGen) {
                    applySnapshot(snap);
                }
            }
        });
    }

    private void applySnapshot(HeadUnitBrightnessBridge.Snapshot snap) {
        if (mSeekBar == null || snap == null) {
            return;
        }
        int step = Math.max(0, Math.min(MAX_STEP, snap.step));
        boolean auto = snap.auto;
        if (!mTracking) {
            mSeekBar.setMax(MAX_STEP);
            mSeekBar.setProgress(step);
            if (mHudGauge != null) {
                mHudGauge.setFraction((float) step / (float) Math.max(1, MAX_STEP));
            }
        }
        applyAutoState(auto);
    }

    private void applyAutoState(boolean auto) {
        mLastAuto = auto;
        mSeekBar.setSeekBarEnable(!auto);
        mSeekBar.setAlpha(auto ? 0.5f : 1f);
        if (mAutoButton != null) {
            int resId = auto ? R.drawable.ic_qs_brightness_auto_on : R.drawable.auto_close;
            if (mLastAutoIconRes != resId) {
                mLastAutoIconRes = resId;
                mAutoButton.setImageResource(resId);
            }
        }
    }

    @Override
    public void onBrightnessChanged(int hwValue) {
        if (!mAttached || mTracking || mSeekBar == null) {
            return;
        }
        applyBrightnessStep(HeadUnitBrightnessBridge.hwToStep(hwValue));
    }

    private void applyBrightnessStep(int step) {
        int clamped = Math.max(0, Math.min(MAX_STEP, step));
        mSeekBar.setMax(MAX_STEP);
        mSeekBar.setProgress(clamped);
        if (mHudGauge != null) {
            mHudGauge.setFraction((float) clamped / (float) Math.max(1, MAX_STEP));
        }
    }

    private void step(int delta) {
        if (mSeekBar == null) {
            return;
        }
        int next = Math.max(0, Math.min(MAX_STEP, mSeekBar.getProgress() + delta));
        mSeekBar.setMoveStatus(true);
        mSeekBar.setProgress(next);
        mLastWrittenStep = next;
        mBridge.setBrightnessStepAsync(next, true);
        mHandler.removeCallbacks(mReleaseMoveRunnable);
        mHandler.postDelayed(mReleaseMoveRunnable, 600);
    }

    private void toggleAutoBrightness() {
        if (mSeekBar == null) {
            return;
        }
        // Optimistic flip from the last state we drew, then write + read back off the UI thread.
        final boolean next = !mLastAuto;
        applyAutoState(next);
        final int gen = ++mSyncGen;
        mIo.execute(new Runnable() {
            @Override
            public void run() {
                mBridge.setAutoBrightness(next);
                postSnapshot(gen, mBridge.snapshot());
            }
        });
    }
}
