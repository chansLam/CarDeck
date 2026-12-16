package com.android.systemui.statusbar.phone;

import com.android.systemui.glass.Frost;

import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.PorterDuff;
import android.graphics.PixelFormat;
import android.media.AudioManager;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewStub;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.SeekBar;

import com.android.systemui.Diag;
import com.android.systemui.R;
import com.android.systemui.car.CarStateHub;
import com.android.systemui.carplay.host.CoagentAcBridge;
import com.android.systemui.notification.NotificationRecord;
import com.android.systemui.statusbar.utils.BuriedPointUtil;
import com.wt.statistics.WTClickAgent;
import com.android.systemui.notification.NotificationStack;
import com.android.systemui.notification.SystemUiNotificationListener;
import com.android.systemui.statusbar.NotificationRowBinder;
import com.android.systemui.statusbar.policy.NotificationRowLayout;
import com.android.systemui.ui.CarDeckTheme;
import com.android.systemui.media.MediaStateHub;

import java.util.List;

/**
 * The WT drop-down shade, inflated from {@code layout/drop_down_mone_view.xml}.
 *
 * <p>Contains the pieces the factory exposes on swipe-down: collapse arrow, Wi-Fi / Bluetooth /
 * mute / screen-off toggles, media volume strip with +/- steps, the brightness strip (the
 * {@code normal_brightness} stub inflated in place), the notification list with its
 * "no notifications" placeholder and the round clear-all button.
 */
public class DropDownMenuView extends LinearLayout implements NotificationStack.Listener {
    private static final String TAG = "CarDeck.DropDown";

    private final AudioManager mAudioManager;
    private WTSeekBar mMediaSeekBar;
    private DropDownAirCard mAirCard;
    private TextView mNoNotifications;
    private NotificationRowLayout mPile;
    private BrightnessController mBrightness;
    private ImageView mWifi;
    private ImageView mBluetooth;
    private ImageView mMute;
    private View mScreenOff;
    private View mClearAllButton;
    private View[] mIdleDiscViews;
    private TextView mNotifyCount;
    private ViewGroup mCards;
    private boolean mDownOnPlate;
    private Runnable mOnCollapse;
    private Runnable mOnUserInteraction;
    /** Serial worker for coagent.settings volume reads issued while the shade opens. */
    private final java.util.concurrent.Executor mVolumeIo =
            com.android.systemui.perf.CarDeckBgPool.newSerialExecutor();
    private int mVolumeSyncGen;
    private boolean mNotifListenerRegistered;
    private int mLastStaticThemeKey = 0;
    private int mLastToggleThemeKey = 0;
    private int mLastWifiState = -1;
    private int mLastBtState = -1;
    private int mLastMuteState = -1;
    private String mLastNotificationSig;
    /**
     * Factory row behaviour: a tap opens the notification and folds the panel, the veto disc and a
     * left swipe clear that one row. Both paths go through the listener service so the platform
     * stack stays in sync.
     */
    private final NotificationRowBinder.Actions mRowActions =
            new NotificationRowBinder.Actions() {
                @Override
                public void onOpened(NotificationRecord record) {
                    post(new Runnable() {
                        @Override
                        public void run() {
                            collapse();
                        }
                    });
                }

                @Override
                public void onDismissed(NotificationRecord record) {
                    SystemUiNotificationListener listener =
                            SystemUiNotificationListener.getInstance();
                    if (listener != null) {
                        listener.cancel(record);
                    }
                    NotificationStack.get().remove(record.key);
                }
            };
    private TextView mMediaTitle;
    private TextView mMediaArtist;
    private TextView mMediaPlay;
    private SeekBar mMediaProgress;
    private MediaStateHub.State mMediaState;
    private final Runnable mMediaProgressTick = new Runnable() {
        @Override public void run() {
            refreshMediaProgress();
        }
    };
    private android.content.BroadcastReceiver mMediaSyncReceiver;
    private final MediaStateHub.Listener mMediaListener = new MediaStateHub.Listener() {
        @Override
        public void onMediaStateChanged(final MediaStateHub.State state) {
            post(new Runnable() {
                @Override
                public void run() {
                    applyMediaState(state);
                }
            });
        }
    };

    public DropDownMenuView(Context context) {
        this(context, null);
    }

    public DropDownMenuView(Context context, android.util.AttributeSet attrs) {
        super(context, attrs);
        setOrientation(VERTICAL);
        mAudioManager = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        LayoutInflater.from(context).inflate(R.layout.drop_down_mone_view, this, true);
        Frost.bindAll(this);
        bindViews();
    }

    public void setOnCollapse(Runnable onCollapse) {
        mOnCollapse = onCollapse;
    }

    /** Called on every touch inside the shade so the host can restart its auto-collapse timer. */
    public void setOnUserInteraction(Runnable onUserInteraction) {
        mOnUserInteraction = onUserInteraction;
    }

    /**
     * A press that starts on one of the two glass plates belongs to the panel; a press anywhere
     * else in the (transparent) window is a backdrop tap and closes it.
     */
    @Override
    public boolean dispatchTouchEvent(MotionEvent event) {
        if (mOnUserInteraction != null) {
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_UP
                    || action == MotionEvent.ACTION_MOVE) {
                mOnUserInteraction.run();
            }
        }
        if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
            mDownOnPlate = isOnPlate(event.getX(), event.getY());
        } else if (event.getActionMasked() == MotionEvent.ACTION_UP && !mDownOnPlate) {
            com.android.systemui.Diag.data(getContext(), "PANEL SHADE",
                    "backdrop collapse x=" + (int) event.getX() + " y=" + (int) event.getY());
            collapse();
            return true;
        }
        return super.dispatchTouchEvent(event);
    }

    private boolean isOnPlate(float x, float y) {
        if (mCards == null) {
            return false;
        }
        int baseX = mCards.getLeft() + getScrollX();
        int baseY = mCards.getTop() + getScrollY();
        for (int i = 0; i < mCards.getChildCount(); i++) {
            View child = mCards.getChildAt(i);
            if (child.getVisibility() != View.VISIBLE) {
                continue;
            }
            int l = baseX + child.getLeft();
            int t = baseY + child.getTop();
            if (x >= l && x < l + child.getWidth() && y >= t && y < t + child.getHeight()) {
                return true;
            }
        }
        return false;
    }

    /** Dismisses the shade; used by the ✕ disc and by a tap on the transparent backdrop. */
    private void collapse() {
        if (mOnCollapse != null) {
            mOnCollapse.run();
        }
    }

    private void bindViews() {
        // v2.1: no backdrop layer at all — the two glass cards float straight over the desktop.
        // The window is still full-bleed so a tap outside the cards collapses the shade, but the
        // nav bar (left rail / gesture strip) no longer gets a dimmed rectangle around it.
        setBackgroundColor(Color.TRANSPARENT);
        // Dismissal is decided in dispatchTouchEvent (see isOnPlate below), because the container
        // that carries the inset padding covers the whole window and would swallow every tap.
        mCards = (ViewGroup) findViewById(R.id.quicksetting_wt);
        updateCardsPadding();
        View close = findViewById(R.id.collapse_drop_down);
        if (close != null) {
            close.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    collapse();
                }
            });
        }

        mWifi = (ImageView) findViewById(R.id.wifi_wt);
        bindToggleTarget(mWifi, new Runnable() {
            @Override
            public void run() {
                toggleWifi();
            }
        });
        mBluetooth = (ImageView) findViewById(R.id.bluetooth_wt);
        bindToggleTarget(mBluetooth, new Runnable() {
            @Override
            public void run() {
                toggleBluetooth();
            }
        });
        mMute = (ImageView) findViewById(R.id.mute_wt);
        bindToggleTarget(mMute, new Runnable() {
            @Override
            public void run() {
                toggleMute();
            }
        });
        mScreenOff = findViewById(R.id.close_screen_wt);
        bindToggleTarget(mScreenOff, new Runnable() {
            @Override
            public void run() {
                goToSleep();
            }
        });
        mIdleDiscViews = new View[] {
                close,
                findViewById(R.id.duomeiti_jian),
                findViewById(R.id.duomeiti_jia)
        };

        bindMediaVolume();
        bindMediaStrip();
        bindBrightness();
        bindNotifications();
    }

    /**
     * The disc is only 76 px inside a much wider column. Clicks on the label or the
     * padding used to miss that disc and land on the neighbouring column, so the
     * switch next to the one the driver pressed changed instead.
     */
    private void bindToggleTarget(View icon, final Runnable action) {
        if (icon == null || action == null) {
            return;
        }
        icon.setClickable(false);
        View target = icon.getParent() instanceof View ? (View) icon.getParent() : icon;
        target.setClickable(true);
        target.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                action.run();
            }
        });
    }

    private void bindMediaVolume() {
        mMediaSeekBar = (WTSeekBar) findViewById(R.id.sbar_mediavol);
        if (mMediaSeekBar == null) {
            return;
        }
        Frost.tintSeekBar(mMediaSeekBar, CarDeckTheme.current(getContext()));
        syncVolumeStateAsync(CarDeckTheme.current(getContext()), true);
        mMediaSeekBar.setOnSeekBarChangeListener(new android.widget.SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(android.widget.SeekBar seekBar, int progress, boolean fromUser) {
                if (fromUser) {
                    applyMediaVolume(progress, "drag");
                }
            }

            @Override
            public void onStartTrackingTouch(android.widget.SeekBar seekBar) {
                mMediaSeekBar.setMoveStatus(true);
            }

            @Override
            public void onStopTrackingTouch(android.widget.SeekBar seekBar) {
                mMediaSeekBar.setMoveStatus(false);
            }
        });

        View minus = findViewById(R.id.duomeiti_jian);
        if (minus != null) {
            minus.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    stepMediaVolume(-1);
                }
            });
        }
        View plus = findViewById(R.id.duomeiti_jia);
        if (plus != null) {
            plus.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    stepMediaVolume(1);
                }
            });
        }
    }

    private void bindMediaStrip() {
        mMediaTitle = (TextView) findViewById(R.id.cardeck_media_title);
        mMediaArtist = (TextView) findViewById(R.id.cardeck_media_artist);
        mMediaPlay = (TextView) findViewById(R.id.cardeck_media_play);
        mMediaProgress = (SeekBar) findViewById(R.id.cardeck_media_progress);
        View previous = findViewById(R.id.cardeck_media_prev);
        View next = findViewById(R.id.cardeck_media_next);
        if (previous != null) {
            previous.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    dispatchShadeMediaKey(android.view.KeyEvent.KEYCODE_MEDIA_PREVIOUS);
                }
            });
        }
        if (next != null) {
            next.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    dispatchShadeMediaKey(android.view.KeyEvent.KEYCODE_MEDIA_NEXT);
                }
            });
        }
        if (mMediaPlay != null) {
            mMediaPlay.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    dispatchShadeMediaKey(android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE);
                }
            });
        }
        if (mMediaProgress != null) {
            mMediaProgress.setMax(1000);
        }
        applyMediaState(MediaStateHub.current());
    }

    private void dispatchShadeMediaKey(final int keyCode) {
        final Context ctx = getContext();
        try {
            android.content.Intent intent = new android.content.Intent(
                    com.android.systemui.CarDeckActions.ACTION_MEDIA_CONTROL);
            intent.setPackage(ctx.getPackageName());
            intent.putExtra(com.android.systemui.CarDeckActions.EXTRA_MEDIA_KEYCODE, keyCode);
            ctx.sendOrderedBroadcast(intent, null, new android.content.BroadcastReceiver() {
                @Override
                public void onReceive(Context context, android.content.Intent resultIntent) {
                    if (getResultCode() != android.app.Activity.RESULT_OK) {
                        MediaStateHub.dispatchKey(ctx, keyCode);
                    }
                }
            }, null, android.app.Activity.RESULT_CANCELED, null, null);
        } catch (Throwable ignored) {
            MediaStateHub.dispatchKey(ctx, keyCode);
        }
    }

    private void applyMediaState(MediaStateHub.State state) {
        mMediaState = state;
        if (state == null) {
            return;
        }
        if (mMediaTitle != null) {
            mMediaTitle.setText(state.hasTrack() ? state.title : "暂无播放");
        }
        if (mMediaArtist != null) {
            mMediaArtist.setText(state.hasTrack() && state.artist.length() > 0
                    ? state.artist : "未在播放");
        }
        if (mMediaPlay != null) {
            mMediaPlay.setText(state.playing ? "Ⅱ" : "▶");
            mMediaPlay.setContentDescription(state.playing ? "暂停" : "播放");
        }
        refreshMediaProgress();
    }

    private void refreshMediaProgress() {
        removeCallbacks(mMediaProgressTick);
        MediaStateHub.State state = mMediaState;
        if (mMediaProgress == null || state == null) return;
        long position = state.positionAt(android.os.SystemClock.elapsedRealtime());
        boolean known = state.hasTrack() && state.durationMs > 0;
        mMediaProgress.setProgress(known ? (int) (position * 1000.0 / state.durationMs) : 0);
        mMediaProgress.setEnabled(known);
        if (known && state.playing && position < state.durationMs
                && isShown() && getWindowVisibility() == VISIBLE) {
            postDelayed(mMediaProgressTick, 1000L);
        }
    }

    @Override protected void onVisibilityChanged(View changedView, int visibility) {
        super.onVisibilityChanged(changedView, visibility);
        if (mMediaProgress != null) refreshMediaProgress();
    }

    @Override protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        if (mMediaProgress != null) refreshMediaProgress();
    }

    private void syncMediaVolumeSlider(HeadUnitVolumeBridge.Snapshot snap) {
        if (mMediaSeekBar == null) {
            return;
        }
        if (snap != null) {
            mMediaSeekBar.setMax(HeadUnitVolumeBridge.MAX_VOLUME);
            mMediaSeekBar.setProgress(Math.max(0, Math.min(HeadUnitVolumeBridge.MAX_VOLUME, snap.media)));
            return;
        }
        int max = Math.max(1, mAudioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
        mMediaSeekBar.setMax(max);
        mMediaSeekBar.setProgress(mAudioManager.getStreamVolume(AudioManager.STREAM_MUSIC));
    }

    private void applyMediaVolume(int progress, String from) {
        HeadUnitVolumeBridge hw = HeadUnitVolumeBridge.get(getContext());
        if (hw.isAvailable()) {
            if ("drag".equals(from)) {
                hw.setMediaVolumeAsync(progress);
                return;
            }
            HeadUnitVolumeBridge.Snapshot after = hw.setMediaVolume(progress);
            Diag.data(getContext(), "VOLUME.shade", "from=" + from + " hw=" + progress
                    + " ok=" + (after != null));
            if (after != null) {
                return;
            }
        }
        mAudioManager.setStreamVolume(AudioManager.STREAM_MUSIC, progress, 0);
        Diag.data(getContext(), "VOLUME.shade", "from=" + from + " stream=" + progress);
    }

    private void stepMediaVolume(int delta) {
        if (mMediaSeekBar == null) {
            return;
        }
        HeadUnitVolumeBridge hw = HeadUnitVolumeBridge.get(getContext());
        if (hw.isAvailable()) {
            HeadUnitVolumeBridge.Snapshot after = hw.stepBy(delta);
            if (after != null) {
                mMediaSeekBar.setMax(HeadUnitVolumeBridge.MAX_VOLUME);
                mMediaSeekBar.setProgress(Math.max(0, Math.min(HeadUnitVolumeBridge.MAX_VOLUME, after.media)));
                Diag.data(getContext(), "VOLUME.shade", "from=step delta=" + delta + " hw=" + after.media);
                return;
            }
        }
        int next = Math.max(0, Math.min(mMediaSeekBar.getMax(),
                mMediaSeekBar.getProgress() + delta));
        mMediaSeekBar.setProgress(next);
        applyMediaVolume(next, "step");
    }

    private void bindBrightness() {
        ViewStub normal = (ViewStub) findViewById(R.id.normal_brightness);
        ViewStub high = (ViewStub) findViewById(R.id.high_match_brightness);
        if (high != null) {
            high.setVisibility(View.GONE);
        }
        if (normal == null) {
            return;
        }
        View brightness = normal.inflate();
        Frost.bindAll(brightness);
        mBrightness = new BrightnessController(getContext(), brightness);
        Log.i(TAG, "brightness strip inflated into drop-down");
    }

    private void bindNotifications() {
        mPile = (NotificationRowLayout) findViewById(R.id.latestItems);        mNoNotifications = (TextView) findViewById(R.id.no_notifications_text);
        mNotifyCount = (TextView) findViewById(R.id.cardeck_shade_notify_count);
        mClearAllButton = findViewById(R.id.wt_clear_all_button);
        if (mClearAllButton != null) {
            mClearAllButton.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    SystemUiNotificationListener listener = SystemUiNotificationListener.getInstance();
                    if (listener != null) {
                        listener.cancelAll();
                    }
                    // Factory clear-all wipes the clearable rows at once; ongoing notifications stay.
                    NotificationStack.get().clearClearable();
                }
            });
        }
        refreshNotifications();
    }

    @Override
    public void onNotificationsChanged(NotificationRecord added, NotificationRecord removed) {
        refreshNotifications();
    }

    private void refreshNotifications() {
        if (mPile == null) {
            return;
        }
        List<NotificationRecord> records = NotificationStack.get().getActive();
        StringBuilder sigBuilder = new StringBuilder(records.size() * 24);
        for (int i = 0; i < records.size(); i++) {
            NotificationRecord r = records.get(i);
            sigBuilder.append(r.key).append(':').append(r.postTime).append(';');
        }
        String sig = sigBuilder.toString();
        if (sig.equals(mLastNotificationSig)) {
            return;
        }
        mLastNotificationSig = sig;
        mPile.removeAllViews();
        int rowHeight = mPile.getRowHeight();
        for (NotificationRecord record : records) {
            View row = NotificationRowBinder.createRow(getContext(), record, rowHeight,
                    mRowActions);
            mPile.addView(row, new ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    rowHeight > 0 ? rowHeight : ViewGroup.LayoutParams.WRAP_CONTENT));
        }
        if (mNoNotifications != null) {
            mNoNotifications.setVisibility(records.isEmpty() ? View.VISIBLE : View.GONE);
        }
        if (mNotifyCount != null) {
            mNotifyCount.setText(records.isEmpty() ? "" : String.valueOf(records.size()));
        }
        Log.d(TAG, "notification rows: " + records.size());
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (!mNotifListenerRegistered) {
            NotificationStack.get().addListener(this);
            mNotifListenerRegistered = true;
        }
        post(new Runnable() {
            @Override
            public void run() {
                // Proves the shade geometry: two 20 px-radius glass cards on the dark canvas.
                View control = findViewById(R.id.quicksetting_wt);
                if (control != null) {
                    com.android.systemui.Diag.data(getContext(), "PANEL SHADE",
                            "w=" + getWidth() + " h=" + getHeight()
                                    + " rows=" + (mPile == null ? 0 : mPile.getChildCount())
                                    + " radius=20 rowH=88");
                }
            }
        });
        if (mBrightness != null) {
            mBrightness.attach();
        }
        if (mMediaSyncReceiver == null) {
            mMediaSyncReceiver = new android.content.BroadcastReceiver() {
                @Override
                public void onReceive(Context context, android.content.Intent intent) {
                    if (intent == null) {
                        return;
                    }
                    String title = intent.getStringExtra(
                            com.android.systemui.CarDeckActions.EXTRA_MEDIA_TITLE);
                    String artist = intent.getStringExtra(
                            com.android.systemui.CarDeckActions.EXTRA_MEDIA_ARTIST);
                    long pos = intent.getLongExtra(
                            com.android.systemui.CarDeckActions.EXTRA_MEDIA_POS, 0L);
                    long dur = intent.getLongExtra(
                            com.android.systemui.CarDeckActions.EXTRA_MEDIA_DURATION, 0L);
                    boolean playing = intent.getBooleanExtra(
                            com.android.systemui.CarDeckActions.EXTRA_MEDIA_PLAYING, false);
                    MediaStateHub.update(title, artist, pos, dur, playing, null);
                }
            };
            try {
                com.android.systemui.CarDeckActions.registerInternalMediaReceiver(
                        getContext(), mMediaSyncReceiver, com.android.systemui.CarDeckActions.ACTION_MEDIA_STATE_SYNC);
            } catch (Throwable ignored) {
                mMediaSyncReceiver = null;
            }
        }
        MediaStateHub.addListener(mMediaListener);
        if (mMediaSyncReceiver != null) {
            getContext().sendBroadcast(new android.content.Intent(
                    com.android.systemui.CarDeckActions.ACTION_MEDIA_STATE_REQUEST)
                    .setPackage(getContext().getPackageName()));
        }
        if (mAirCard == null) {
            mAirCard = new DropDownAirCard(getContext());
            mAirCard.attach(this);
        }
        if (mAirCard != null) {
            mAirCard.refreshOnShow();
        }
        syncToggles();
    }

    @Override
    protected void onDetachedFromWindow() {
        if (mBrightness != null) {
            mBrightness.detach();
        }
        MediaStateHub.removeListener(mMediaListener);
        removeCallbacks(mMediaProgressTick);
        if (mMediaSyncReceiver != null) {
            try {
                getContext().unregisterReceiver(mMediaSyncReceiver);
            } catch (Throwable ignored) {
            }
            mMediaSyncReceiver = null;
        }
        if (mAirCard != null) {
            mAirCard.detach();
            mAirCard = null;
        }
        if (mNotifListenerRegistered) {
            NotificationStack.get().removeListener(this);
            mNotifListenerRegistered = false;
        }
        super.onDetachedFromWindow();
    }

    /**
     * Pure left-offset policy for the pull-down shade cards:
     * <ul>
     *   <li>On HOME with {@code cardeck_nav_rail != 0}, the launcher renders its 144 px embedded left
     *       rail, so cards shift right by 144 px to stay visually clear of the rail.</li>
     *   <li>Outside HOME (or when {@code cardeck_nav_rail == 0}), no rail exists, so left offset is 0.</li>
     * </ul>
     */
    public static int resolveLeftOffsetPx(boolean homeForeground, boolean navRailEnabled) {
        return (homeForeground && navRailEnabled) ? 144 : 0;
    }

    private void updateCardsPadding() {
        if (mCards == null) {
            return;
        }
        boolean railOn = com.android.systemui.ui.CarDeckSettings.getInt(getContext(),
                "cardeck_nav_rail", 1) != 0;
        boolean home = com.android.systemui.ui.CarDeckSettings.getInt(getContext(),
                "cardeck_home_foreground", 0) != 0;
        int leftOffset = resolveLeftOffsetPx(home, railOn);
        int rightPadding = leftOffset > 0 ? 24 : 0;
        mCards.setPadding(leftOffset, mCards.getPaddingTop(), rightPadding, mCards.getPaddingBottom());
    }

    private static int paletteKey(CarDeckTheme.Palette p) {
        return (p.id * 37) ^ (p.night ? 1 : 0) ^ (p.cardFill * 17) ^ (p.accent * 31) ^ (p.textPrimary * 7);
    }

    public void refreshOnShow() {
        long t0 = SystemClock.uptimeMillis();
        CarDeckTheme.Palette palette = CarDeckTheme.current(getContext());
        int pKey = paletteKey(palette);
        Frost.applyTheme(this, palette);
        if (pKey != mLastStaticThemeKey) {
            mLastStaticThemeKey = pKey;
            if (mNoNotifications != null) {
                mNoNotifications.setTextColor(palette.textMuted);
            }
            if (mNotifyCount != null) {
                mNotifyCount.setTextColor(CarDeckTheme.activeAccent(palette));
            }
            if (mMediaSeekBar != null) {
                mMediaSeekBar.applyTheme(palette);
                Frost.tintSeekBar(mMediaSeekBar, palette);
            }
            if (mIdleDiscViews != null) {
                for (View v : mIdleDiscViews) {
                    if (v != null) {
                        v.setBackground(Frost.discDrawable(palette, false));
                    }
                }
            }
            if (mClearAllButton != null) {
                mClearAllButton.setBackground(
                        com.android.systemui.ui.GlassSurface.forGlassButtonSelector(palette, false, 999f));
            }
            if (mScreenOff != null) {
                mScreenOff.setBackground(Frost.discDrawable(palette, false));
            }
            applyGlyphTint(this, palette);
        }
        updateCardsPadding();
        // getSettingsInfo is a synchronous coagent.settings transaction; read it off the UI thread
        // so the shade's slide-in never waits on the MCU.
        syncVolumeStateAsync(palette, true);
        refreshNotifications();
        if (mBrightness != null) {
            mBrightness.applyTheme(palette);
            mBrightness.refresh();
        }
        AcSignalBridge.get().nudge();
        CoagentAcBridge.INSTANCE.nudge();
        if (mAirCard != null) {
            mAirCard.refreshOnShow();
        }
        Diag.data(getContext(), "PERF.shade.show",
                "ms=" + (SystemClock.uptimeMillis() - t0));
    }

    /**
     * Tints the white glyph assets (volume / brightness / notification artwork) to the palette's
     * primary ink so they stay visible on a light day-mode glass panel. Active toggle discs keep
     * their filled state untouched.
     */
    private void applyGlyphTint(View view, CarDeckTheme.Palette palette) {
        if (view instanceof ImageView) {
            ImageView image = (ImageView) view;
            if (!isToggleDisc(image)) {
                image.setColorFilter(palette.textSecondary, PorterDuff.Mode.SRC_IN);
            }
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                applyGlyphTint(group.getChildAt(i), palette);
            }
        }
    }

    /** The four toggle discs own their own on/off artwork, so they are left untinted. */
    private boolean isToggleDisc(ImageView image) {
        int id = image.getId();
        return id == R.id.wifi_wt || id == R.id.bluetooth_wt
                || id == R.id.mute_wt || id == R.id.close_screen_wt;
    }

    public void syncToggles() {
        syncVolumeStateAsync(CarDeckTheme.current(getContext()), false);
    }

    /**
     * Reads the head-unit volume snapshot on a background thread, then repaints the toggles (and
     * optionally the media slider) on the UI thread. Stale reads are dropped by generation.
     */
    private void syncVolumeStateAsync(final CarDeckTheme.Palette palette, final boolean slider) {
        final int gen = ++mVolumeSyncGen;
        final HeadUnitVolumeBridge hw = HeadUnitVolumeBridge.get(getContext());
        mVolumeIo.execute(new Runnable() {
            @Override
            public void run() {
                HeadUnitVolumeBridge.Snapshot snap = null;
                try {
                    snap = hw.snapshot();
                } catch (Throwable t) {
                    Log.w(TAG, "volume snapshot failed: " + t);
                }
                final HeadUnitVolumeBridge.Snapshot result = snap;
                post(new Runnable() {
                    @Override
                    public void run() {
                        if (gen != mVolumeSyncGen) {
                            return;
                        }
                        syncToggles(palette, result);
                        if (slider) {
                            syncMediaVolumeSlider(result);
                        }
                    }
                });
            }
        });
    }

    private void syncToggles(CarDeckTheme.Palette palette, HeadUnitVolumeBridge.Snapshot volSnap) {
        int pKey = paletteKey(palette);
        boolean themeChanged = pKey != mLastToggleThemeKey;
        mLastToggleThemeKey = pKey;
        CarStateHub hub = CarStateHub.get(getContext());
        hub.refresh();
        if (mWifi != null) {
            boolean on = hub.isWifiEnabled();
            int state = on ? 1 : 0;
            if (themeChanged || mLastWifiState != state) {
                mLastWifiState = state;
                mWifi.setBackground(Frost.discDrawable(palette, on));
                mWifi.setColorFilter(on ? palette.accentBright : palette.textPrimary, PorterDuff.Mode.SRC_IN);
                mWifi.setAlpha(on ? 1f : 0.72f);
            }
        }
        if (mBluetooth != null) {
            boolean on = hub.isBluetoothEnabled();
            int state = on ? 1 : 0;
            if (themeChanged || mLastBtState != state) {
                mLastBtState = state;
                mBluetooth.setBackground(Frost.discDrawable(palette, on));
                mBluetooth.setColorFilter(on ? palette.accentBright : palette.textPrimary, PorterDuff.Mode.SRC_IN);
                mBluetooth.setAlpha(on ? 1f : 0.72f);
            }
        }
        if (mMute != null) {
            boolean on = volSnap != null ? volSnap.muted
                    : HeadUnitVolumeBridge.isMusicMuted(mAudioManager);
            int state = on ? 1 : 0;
            if (themeChanged || mLastMuteState != state) {
                mLastMuteState = state;
                mMute.setBackground(Frost.discDrawable(palette, on));
                mMute.setColorFilter(on ? palette.accentBright : palette.textPrimary, PorterDuff.Mode.SRC_IN);
                mMute.setAlpha(on ? 1f : 0.72f);
            }
        }
        if (themeChanged && mScreenOff != null) {
            mScreenOff.setBackground(Frost.discDrawable(palette, false));
            if (mScreenOff instanceof ImageView) {
                ((ImageView) mScreenOff).setColorFilter(palette.textPrimary, PorterDuff.Mode.SRC_IN);
            }
        }
    }

    private void toggleWifi() {
        CarStateHub hub = CarStateHub.get(getContext());
        hub.refresh();
        boolean next = !hub.isWifiEnabled();
        paintToggle(mWifi, next);
        mLastWifiState = next ? 1 : 0;
        hub.setWifiEnabled(next);
        WTClickAgent.onEvent(getContext(), BuriedPointUtil.WIFI);
    }

    private boolean isBluetoothEnabled() {
        CarStateHub hub = CarStateHub.get(getContext());
        hub.refresh();
        return hub.isBluetoothEnabled();
    }

    @SuppressWarnings("deprecation")
    private void toggleBluetooth() {
        CarStateHub hub = CarStateHub.get(getContext());
        hub.refresh();
        if (!hub.isBluetoothAvailable()) {
            return;
        }
        boolean next = !hub.isBluetoothEnabled();
        hub.setBluetoothEnabled(next);
        paintToggle(mBluetooth, next);
        mLastBtState = next ? 1 : 0;
        WTClickAgent.onEvent(getContext(), BuriedPointUtil.BLUETOOTH);
    }

    /** Paints one disc immediately so the pressed switch is the one that changes. */
    private void paintToggle(View icon, boolean on) {
        if (!(icon instanceof ImageView)) {
            return;
        }
        ImageView image = (ImageView) icon;
        CarDeckTheme.Palette palette = CarDeckTheme.current(getContext());
        image.setBackground(Frost.discDrawable(palette, on));
        image.setColorFilter(on ? palette.accentBright : palette.textPrimary, PorterDuff.Mode.SRC_IN);
        image.setAlpha(on ? 1f : 0.72f);
    }

    private void toggleMute() {
        final Context appCtx = getContext().getApplicationContext() != null
                ? getContext().getApplicationContext() : getContext();
        final HeadUnitVolumeBridge hw = HeadUnitVolumeBridge.get(appCtx);
        if (hw.isAvailable()) {
            boolean optimistic = mLastMuteState != 1;
            paintToggle(mMute, optimistic);
            mLastMuteState = optimistic ? 1 : 0;
            com.android.systemui.perf.CarDeckBgPool.execute(new Runnable() {
                @Override
                public void run() {
                    try {
                        final HeadUnitVolumeBridge.Snapshot after = hw.toggleMute();
                        final boolean actual = after != null && after.muted;
                        Diag.data(appCtx, "VOLUME.shade", "mute hw=" + actual);
                        post(new Runnable() {
                            @Override
                            public void run() {
                                paintToggle(mMute, actual);
                                mLastMuteState = actual ? 1 : 0;
                            }
                        });
                    } catch (Throwable t) {
                        Log.w(TAG, "toggle mute failed: " + t);
                    }
                }
            });
        } else {
            try {
                boolean next = !HeadUnitVolumeBridge.isMusicMuted(mAudioManager);
                mAudioManager.setStreamMute(AudioManager.STREAM_MUSIC, next);
                paintToggle(mMute, next);
                mLastMuteState = next ? 1 : 0;
                Diag.data(getContext(), "VOLUME.shade", "mute stream=" + next);
            } catch (Throwable t) {
                Log.w(TAG, "toggle mute failed: " + t);
            }
        }
        WTClickAgent.onEvent(getContext(), BuriedPointUtil.MUTE);
    }

    private void goToSleep() {
        try {
            PowerManager pm = (PowerManager) getContext().getSystemService(Context.POWER_SERVICE);
            // PowerManager.goToSleep(long) is hidden; the factory status bar calls it through
            // the platform UID. Reflect it and let the signature permission decide.
            pm.getClass().getMethod("goToSleep", long.class)
                    .invoke(pm, SystemClock.uptimeMillis());
            WTClickAgent.onEvent(getContext(), BuriedPointUtil.SCREEN_OFF);
        } catch (Throwable t) {
            Log.w(TAG, "goToSleep failed: " + t);
        }
    }
}

