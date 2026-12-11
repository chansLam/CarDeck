package com.android.systemui.launcher.home;

import com.android.systemui.Diag;
import com.android.systemui.media.MediaStateHub;
import com.android.systemui.net.Net;
import com.incall.proxy.constant.RadioConstantsDef;
import com.incall.proxy.radio.RadioInfo;

import android.annotation.TargetApi;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.database.ContentObserver;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Binder;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;

import java.util.List;
import java.util.Locale;
import java.util.concurrent.Executor;

/**
 * Multi-source now-playing feed for the 媒体 card (verified against S311 firmware).
 *
 * <h3>Channels</h3>
 * <ol>
 *   <li><b>Source arbitration ({@code coagent.source} + {@code SOURCE_CHANGED})</b>:
 *       tracks the head unit's active audio source ({@code MUSIC_ONLINE}, {@code USB},
 *       {@code BTAUDIO}, {@code TUNER}, {@code AVOFF}, ...) so the card follows whichever media
 *       channel the driver actually selected.</li>
 *   <li><b>QQ Music / USB ({@code com.wt.music.service.MusicService})</b>:
 *       binds with OpenSDK extras ({@code client_version_code=1001}, {@code from_open_sdk=true}),
 *       queries {@code "play_expansion"} via {@code IMusicServiceManager} tx1, subscribes to the
 *       3 oneway callbacks (media/playState/progress), downloads album cover URLs asynchronously
 *       via {@link Net}, and routes play/pause/prev/next/seek directly to the expansion binder.</li>
 *   <li><b>Bluetooth A2DP ({@code coagent.bluetooth})</b>:
 *       {@code IBtPhone} tx9 {@code getMetaData()}, tx11 {@code isA2dpConnected()}, tx63/tx64
 *       callback register/unregister (cb tx6 connection, cb tx16 metadata), plus tx3/tx4/tx6/tx7/tx8
 *       transport controls.</li>
 *   <li><b>FM/AM Radio ({@code coagent.radio})</b>:
 *       {@code IRadioInterface} tx11 {@code getRadioInfo()}, tx14/tx15 callback register/unregister
 *       (cb tx2 {@code onRadioNotify(RadioInfo)}), plus tx2 prev / tx3 next / tx4 pause(bool).</li>
 *   <li><b>Legacy / fallback channels</b>:
 *       {@code incall.music.service}, {@code coagent.media.base}, {@code playing.change} broadcast,
 *       API 21+ {@code MediaSessionManager}, and {@code Settings.System} simulation mode.</li>
 * </ol>
 */
final class MediaSource {

    private static final String TAG = "CarDeck.Media";

    static final String KEY_SIM_TITLE = "cardeck_media_sim_title";
    static final String KEY_SIM_ARTIST = "cardeck_media_sim_artist";
    static final String KEY_SIM_POS = "cardeck_media_sim_pos";
    static final String KEY_SIM_DURATION = "cardeck_media_sim_duration";
    static final String KEY_SIM_PLAYING = "cardeck_media_sim_playing";

    static final int ORIGIN_SIM = 0;
    static final int ORIGIN_FACTORY = 1;
    static final int ORIGIN_SESSION = 2;
    static final int ORIGIN_INCALL = 3;
    static final int ORIGIN_BROADCAST = 4;
    static final int ORIGIN_WT_MUSIC = 5;
    static final int ORIGIN_BT = 6;
    static final int ORIGIN_RADIO = 7;

    // -- Source arbitration (coagent.source) --
    private static final String SERVICE_SOURCE = "coagent.source";
    private static final String SOURCE_DESCRIPTOR =
            "com.coagent.proxy.binder.service.ISourceInterface";
    private static final int TX_SOURCE_GET_CURRENT = 3;
    private static final String ACTION_SOURCE_CHANGED = "com.coagent.intent.action.SOURCE_CHANGED";
    private static final String EXTRA_SOURCE_TO = "extra_to";

    // -- QQ Music / WT Music OpenSDK (com.wt.music) --
    private static final String WT_PKG = "com.wt.music";
    private static final String WT_SERVICE = "com.wt.music.service.MusicService";
    private static final String WT_ACTION = "android.intent.action.com.wt.music.service.MusicService";
    private static final String WT_MGR_DESCRIPTOR = "com.wt.music.service.IMusicServiceManager";
    private static final String WT_EXP_DESCRIPTOR =
            "com.wt.music.service.play.expansion.IPlayExpansionServiceManager";
    private static final String WT_CB_MEDIA_DESC =
            "com.wt.music.service.play.expansion.IPlayExpansionCallback";
    private static final String WT_CB_STATE_DESC =
            "com.wt.music.service.play.expansion.IPlayExpansionPlayStateCallback";
    private static final String WT_CB_PROGRESS_DESC =
            "com.wt.music.service.play.expansion.IPlayExpansionProcessUpdateCallback";
    private static final int TX_WT_QUERY_BINDER = 1;
    private static final int TX_WT_REG_MEDIA = 6;
    private static final int TX_WT_UNREG_MEDIA = 7;
    private static final int TX_WT_REG_STATE = 14;
    private static final int TX_WT_UNREG_STATE = 15;
    private static final int TX_WT_REG_PROGRESS = 16;
    private static final int TX_WT_UNREG_PROGRESS = 17;
    private static final int TX_WT_GET_CURRENT = 18;
    private static final int TX_WT_PLAY = 31;
    private static final int TX_WT_PAUSE = 32;
    private static final int TX_WT_NEXT = 33;
    private static final int TX_WT_PREV = 34;
    private static final int TX_WT_SEEK = 35;
    private static final int TX_WT_GET_POSITION = 41;
    private static final int TX_WT_GET_DURATION = 42;
    private static final int TX_WT_GET_PLAY_STATE = 43;

    // -- Bluetooth A2DP (coagent.bluetooth) --
    private static final String SERVICE_BT = "coagent.bluetooth";
    private static final String BT_DESCRIPTOR = "com.coagent.proxy.bt.IBtPhone";
    private static final String BT_CALLBACK_DESCRIPTOR = "com.coagent.proxy.bt.IBtPhoneCallback";
    private static final int TX_BT_PLAY = 3;
    private static final int TX_BT_PAUSE = 4;
    private static final int TX_BT_PREV = 6;
    private static final int TX_BT_NEXT = 7;
    private static final int TX_BT_SEEK = 8;
    private static final int TX_BT_GET_METADATA = 9;
    private static final int TX_BT_IS_A2DP_CONNECTED = 11;
    private static final int TX_BT_REGISTER_CB = 63;
    private static final int TX_BT_UNREGISTER_CB = 64;
    private static final int TX_BT_GET_A2DP_PLAY_STATUS = 91;
    private static final int CB_BT_A2DP_CONN = 6;
    private static final int CB_BT_METADATA = 16;

    // -- FM/AM Radio (coagent.radio) --
    private static final String SERVICE_RADIO = "coagent.radio";
    private static final String RADIO_DESCRIPTOR =
            "com.coagent.proxy.binder.service.IRadioInterface";
    private static final String RADIO_CALLBACK_DESCRIPTOR =
            "com.coagent.proxy.binder.callback.IRadioCallBackInterface";
    private static final int TX_RADIO_PREV = 2;
    private static final int TX_RADIO_NEXT = 3;
    private static final int TX_RADIO_PAUSE = 4;
    private static final int TX_RADIO_GET_INFO = 11;
    private static final int TX_RADIO_REGISTER_CB = 14;
    private static final int TX_RADIO_UNREGISTER_CB = 15;
    private static final int CB_RADIO_NOTIFY = 2;

    // -- Legacy broadcast --
    private static final String ACTION_PLAY_CHANGE = "com.incall.apps.playing.change";
    private static final String EXTRA_PLAY_NAME = "PLAYNAME";
    private static final String EXTRA_PLAY_STATE = "PLAYSTATE";
    private static final String EXTRA_PLAY_TYPE = "PLAYTYPE";

    // -- Legacy incall.music.service --
    private static final String SERVICE_INCALL = "incall.music.service";
    private static final String INCALL_DESCRIPTOR =
            "com.incall.apps.service.musicservice.IMusicService";
    private static final String INCALL_LISTENER_DESCRIPTOR =
            "com.incall.apps.service.musicservice.MusicDataListener";
    private static final int TX_INCALL_ADD_DATA_LISTENER = 11;
    private static final int TX_INCALL_REMOVE_DATA_LISTENER = 12;
    private static final int TX_INCALL_PLAY_OR_PAUSE = 3;
    private static final int TX_INCALL_NEXT = 4;
    private static final int TX_INCALL_PREV = 5;

    // -- Legacy coagent.media.base --
    private static final String SERVICE_MEDIA = "coagent.media.base";
    private static final String HOST_DESCRIPTOR =
            "com.coagent.proxy.binder.service.IMediaHostInterface";
    private static final String PLAYBACK_DESCRIPTOR =
            "com.coagent.proxy.media.IMusicPlaybackService";
    private static final int TX_HOST_GET_CLIENT = 1;
    private static final int TX_IS_PLAYING = 8;
    private static final int TX_PAUSE = 12;
    private static final int TX_PLAY = 13;
    private static final int TX_PREV = 14;
    private static final int TX_NEXT = 15;
    private static final int TX_DURATION = 18;
    private static final int TX_POSITION = 19;
    private static final int TX_SEEK = 20;
    private static final int TX_GET_PLAY_PATH = 23;
    private static final int TX_ID3_ARTIST = 32;
    private static final int TX_ID3_TITLE = 34;
    private static final int TX_ID3_ARTWORK = 35;

    private static final long POLL_MS = 1000L;
    private static final long RETRY_MS = 10000L;
    private static final int ART_PX = 196;
    private static final int COVER_MAX_BYTES = 256 * 1024;

    /** Demo playlist for the simulation channel's prev/next: title, artist, duration ms. */
    private static final String[][] DEMO = {
            {"晴天", "周杰伦", "269000"},
            {"夜曲", "周杰伦", "226000"},
            {"稻香", "周杰伦", "223000"},
            {"七里香", "周杰伦", "299000"},
    };

    /** One snapshot of everything the card renders. */
    static final class Snapshot {
        int origin = ORIGIN_SIM;
        String title = "";
        String artist = "";
        long positionMs;
        long durationMs;
        boolean playing;
        /** {@link SystemClock#elapsedRealtime()} when {@link #positionMs} was sampled. */
        long sampledAt;
        Bitmap art;

        /** Position extrapolated to {@code now} while playing, clamped to the duration. */
        long positionAt(long now) {
            long pos = positionMs + (playing ? Math.max(0, now - sampledAt) : 0);
            if (durationMs > 0 && pos > durationMs) {
                pos = durationMs;
            }
            return Math.max(0, pos);
        }

        boolean hasTrack() {
            return title != null && title.length() > 0;
        }
    }

    interface Listener {
        void onMediaSnapshot(Snapshot snapshot);
    }

    private final Context mContext;
    private volatile Listener mListener;
    private final Handler mMain = new Handler(Looper.getMainLooper());
    private final Object mStateLock = new Object();
    private volatile Handler mWorker;
    private HandlerThread mThread;
    private final Executor mCoverExecutor =
            com.android.systemui.perf.CarDeckBgPool.newSerialExecutor();
    private ContentObserver mObserver;
    private BroadcastReceiver mBroadcastReceiver;
    private volatile boolean mRunning;
    private volatile boolean mPaused;

    // -- Source arbitration state --
    private IBinder mSourceBinder;
    private long mNextSourceConnectAt;
    private volatile String mCurrentSource = "";

    // -- com.wt.music state --
    private boolean mWtInstalledChecked;
    private boolean mWtInstalled;
    private boolean mWtBound;
    private ServiceConnection mWtConn;
    private IBinder mWtExpansion;
    private IBinder.DeathRecipient mWtDeath;
    private Binder mWtMediaCb;
    private Binder mWtStateCb;
    private Binder mWtProgressCb;
    private boolean mWtCallbacksRegistered;
    private long mNextWtBindAt;
    private String mWtTitle = "";
    private String mWtArtist = "";
    private String mWtCoverUrl = "";
    private long mWtDurationMs;
    private long mWtPositionMs;
    private long mWtSampledAt;
    private boolean mWtPlaying;
    private String mLoadedCoverUrl = "";
    private String mLoadingCoverUrl = "";
    private Bitmap mWtCoverBitmap;
    private String mLastWtDiag = "";

    // -- coagent.bluetooth state --
    private IBinder mBtBinder;
    private IBinder.DeathRecipient mBtDeath;
    private Binder mBtCallback;
    private boolean mBtRegistered;
    private long mNextBtConnectAt;
    private boolean mBtConnected;
    private String mBtTitle = "";
    private String mBtArtist = "";
    private long mBtDurationMs;
    private long mBtPositionMs;
    private long mBtSampledAt;
    private boolean mBtPlaying;
    private String mLastBtDiag = "";

    // -- coagent.radio state --
    private IBinder mRadioBinder;
    private IBinder.DeathRecipient mRadioDeath;
    private Binder mRadioCallback;
    private boolean mRadioRegistered;
    private long mNextRadioConnectAt;
    private RadioInfo mRadioInfo;
    private String mLastRadioDiag = "";

    // -- Legacy channels --
    private IBinder mHost;
    private IBinder mPlayback;
    private IBinder.DeathRecipient mFactoryDeath;
    private IBinder mIncall;
    private IBinder.DeathRecipient mIncallDeath;
    private Binder mIncallListener;
    private boolean mIncallRegistered;
    private boolean mIncallHasData;
    private String mIncallTitle = "";
    private String mIncallPath = "";
    private int mIncallProgress;
    private int mIncallPlayState;
    private int mIncallMode;
    private int mIncallMusicType;
    private volatile String mIncallReason = "not connected";
    private String mBcastTitle = "";
    private String mBcastType = "";
    private int mBcastState = -1;
    private long mNextConnectAt;
    private long mNextIncallConnectAt;
    private boolean mLoggedMissing;
    private String mLastSvcDiag = "";
    private String mLastIncallDiag = "";
    private String mLastFactoryDiag = "";
    private String mLastMediaDiagKey = "";
    private String mLastPath;
    private String mPathTitle = "";
    private String mPathArtist = "";
    private Bitmap mPathArt;
    private Snapshot mLast;
    private long mSimPos;
    private long mSimAt;
    private boolean mSimAnchored;

    private final Runnable mTick = new Runnable() {
        @Override
        public void run() {
            refreshLocked();
        }
    };

    MediaSource(Context context, Listener listener) {
        mContext = context.getApplicationContext() != null
                ? context.getApplicationContext() : context;
        mListener = listener;
    }

    void start() {
        if (mRunning) {
            return;
        }
        mRunning = true;
        Net.init(mContext);
        mThread = new HandlerThread("cardeck-media", android.os.Process.THREAD_PRIORITY_BACKGROUND);
        mThread.start();
        mWorker = new Handler(mThread.getLooper());
        mObserver = new ContentObserver(mWorker) {
            @Override
            public void onChange(boolean selfChange) {
                mSimAnchored = false;
                refreshLocked();
            }
        };
        com.android.systemui.core.perf.MainThreadAndObservers.registerSystemObserversSafe(
                mContext, mObserver,
                KEY_SIM_TITLE, KEY_SIM_ARTIST, KEY_SIM_POS,
                KEY_SIM_DURATION, KEY_SIM_PLAYING);
        if (mBroadcastReceiver == null) {
            mBroadcastReceiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    if (intent == null) {
                        return;
                    }
                    String action = intent.getAction();
                    if (ACTION_SOURCE_CHANGED.equals(action)) {
                        final String to = nonNull(intent.getStringExtra(EXTRA_SOURCE_TO));
                        if (to.length() > 0) {
                            mCurrentSource = to;
                            Diag.data(mContext, "MEDIA.src", "changed -> " + to);
                            post(new Runnable() {
                                @Override
                                public void run() {
                                    if (mRunning) {
                                        if (isWtMusicSource(to) && mWtExpansion == null) {
                                            mNextWtBindAt = 0;
                                        }
                                        refreshLocked();
                                    }
                                }
                            });
                        }
                    } else if (ACTION_PLAY_CHANGE.equals(action)) {
                        final String title = nonNull(intent.getStringExtra(EXTRA_PLAY_NAME));
                        final String type = nonNull(intent.getStringExtra(EXTRA_PLAY_TYPE));
                        final int state = intent.getIntExtra(EXTRA_PLAY_STATE, -1);
                        Diag.data(mContext, "MEDIA.bcast", "title=" + title
                                + " state=" + state + " type=" + type);
                        post(new Runnable() {
                            @Override
                            public void run() {
                                synchronized (mStateLock) {
                                    mBcastTitle = title;
                                    mBcastType = type;
                                    mBcastState = state;
                                }
                                if (mRunning) {
                                    refreshLocked();
                                }
                            }
                        });
                    }
                }
            };
            IntentFilter filter = new IntentFilter();
            filter.addAction(ACTION_PLAY_CHANGE);
            filter.addAction(ACTION_SOURCE_CHANGED);
            if (!com.android.systemui.core.perf.MainThreadAndObservers
                    .registerReceiverSafe(mContext, mBroadcastReceiver, filter)) {
                mBroadcastReceiver = null;
            }
        }
        mNextConnectAt = 0;
        mNextIncallConnectAt = 0;
        mNextWtBindAt = 0;
        mNextBtConnectAt = 0;
        mNextRadioConnectAt = 0;
        mNextSourceConnectAt = 0;
        mWorker.post(mTick);
    }

    void setPaused(boolean paused) {
        if (mPaused == paused) {
            return;
        }
        mPaused = paused;
        Handler worker = mWorker;
        if (worker == null || !mRunning) {
            return;
        }
        worker.removeCallbacks(mTick);
        if (!paused) {
            worker.post(mTick);
        }
    }

    void stop() {
        if (!mRunning) {
            return;
        }
        mRunning = false;
        mListener = null;
        com.android.systemui.core.perf.MainThreadAndObservers
                .unregisterObserverSafe(mContext, mObserver);
        if (mBroadcastReceiver != null) {
            com.android.systemui.core.perf.MainThreadAndObservers
                    .unregisterReceiverSafe(mContext, mBroadcastReceiver);
            mBroadcastReceiver = null;
        }
        final HandlerThread thread = mThread;
        final Handler worker = mWorker;
        mWorker = null;
        mThread = null;
        if (worker != null) {
            worker.removeCallbacksAndMessages(null);
            worker.post(new Runnable() {
                @Override
                public void run() {
                    unbindWtMusicLocked();
                    unregisterBtLocked();
                    unregisterRadioLocked();
                    unregisterIncallLocked();
                    unlinkFactoryLocked();
                    if (thread != null) {
                        thread.quit();
                    }
                }
            });
        } else if (thread != null) {
            thread.quit();
        }
    }

    private void unlinkFactoryLocked() {
        if (mFactoryDeath != null) {
            if (mHost != null) {
                try {
                    mHost.unlinkToDeath(mFactoryDeath, 0);
                } catch (Throwable ignored) {
                }
            }
            if (mPlayback != null) {
                try {
                    mPlayback.unlinkToDeath(mFactoryDeath, 0);
                } catch (Throwable ignored) {
                }
            }
            mFactoryDeath = null;
        }
        mHost = null;
        mPlayback = null;
    }

    // ------------------------------------------------------------------ actions

    void playPause() {
        post(new Runnable() {
            @Override
            public void run() {
                Snapshot s = mLast;
                boolean playing = s != null && s.playing;
                int origin = s == null ? ORIGIN_SIM : s.origin;
                if (origin == ORIGIN_WT_MUSIC && mWtExpansion != null) {
                    callWtBool(playing ? TX_WT_PAUSE : TX_WT_PLAY);
                } else if (origin == ORIGIN_BT && mBtBinder != null) {
                    callBtBool(playing ? TX_BT_PAUSE : TX_BT_PLAY);
                } else if (origin == ORIGIN_RADIO && mRadioBinder != null) {
                    callRadioPause(playing);
                } else if (origin == ORIGIN_INCALL && mIncall != null) {
                    callIncallVoid(TX_INCALL_PLAY_OR_PAUSE);
                } else if (origin == ORIGIN_FACTORY && mPlayback != null) {
                    callVoid(playing ? TX_PAUSE : TX_PLAY);
                } else if (origin == ORIGIN_SESSION && com.android.systemui.PlatformSdk.get() >= 21) {
                    SessionApi.playPause(mContext, playing);
                } else if (origin == ORIGIN_BROADCAST) {
                    // Never hijack real playback into Settings.System demo playlist.
                    dispatchFallbackPlayPause(playing);
                } else if (hasAnyRealChannel()) {
                    dispatchFallbackPlayPause(playing);
                } else {
                    ContentResolver cr = mContext.getContentResolver();
                    long pos = s == null ? 0 : s.positionAt(SystemClock.elapsedRealtime());
                    if (!playing && s != null && !s.hasTrack()) {
                        writeDemo(0);
                        pos = 0;
                    }
                    Settings.System.putString(cr, KEY_SIM_POS, String.valueOf(pos));
                    Settings.System.putString(cr, KEY_SIM_PLAYING, playing ? "0" : "1");
                }
                repollSoon();
            }
        });
    }

    void skip(final boolean forward) {
        post(new Runnable() {
            @Override
            public void run() {
                Snapshot s = mLast;
                int origin = s == null ? ORIGIN_SIM : s.origin;
                if (origin == ORIGIN_WT_MUSIC && mWtExpansion != null) {
                    callWtBool(forward ? TX_WT_NEXT : TX_WT_PREV);
                } else if (origin == ORIGIN_BT && mBtBinder != null) {
                    callBtBool(forward ? TX_BT_NEXT : TX_BT_PREV);
                } else if (origin == ORIGIN_RADIO && mRadioBinder != null) {
                    callRadioVoid(forward ? TX_RADIO_NEXT : TX_RADIO_PREV);
                } else if (origin == ORIGIN_INCALL && mIncall != null) {
                    callIncallVoid(forward ? TX_INCALL_NEXT : TX_INCALL_PREV);
                } else if (origin == ORIGIN_FACTORY && mPlayback != null) {
                    callVoid(forward ? TX_NEXT : TX_PREV);
                } else if (origin == ORIGIN_SESSION && com.android.systemui.PlatformSdk.get() >= 21) {
                    SessionApi.skip(mContext, forward);
                } else if (origin == ORIGIN_BROADCAST || hasAnyRealChannel()) {
                    dispatchFallbackSkip(forward);
                } else {
                    int idx = -1;
                    String title = s == null ? "" : s.title;
                    for (int i = 0; i < DEMO.length; i++) {
                        if (DEMO[i][0].equals(title)) {
                            idx = i;
                        }
                    }
                    int next = idx < 0 ? 0
                            : (idx + (forward ? 1 : DEMO.length - 1)) % DEMO.length;
                    writeDemo(next);
                    Settings.System.putString(mContext.getContentResolver(), KEY_SIM_POS, "0");
                    Settings.System.putString(mContext.getContentResolver(), KEY_SIM_PLAYING, "1");
                }
                repollSoon();
            }
        });
    }

    void seekTo(final long ms) {
        post(new Runnable() {
            @Override
            public void run() {
                Snapshot s = mLast;
                int origin = s == null ? ORIGIN_SIM : s.origin;
                if (origin == ORIGIN_WT_MUSIC && mWtExpansion != null) {
                    callWtSeek(ms);
                } else if (origin == ORIGIN_BT && mBtBinder != null) {
                    callBtSeek((int) Math.max(0, Math.min(Integer.MAX_VALUE, ms)));
                } else if (origin == ORIGIN_RADIO) {
                    // FM/AM radio cannot seek by timestamp.
                } else if (origin == ORIGIN_INCALL && mIncall != null) {
                    Diag.data(mContext, "MEDIA.incall", "seek ignored ms=" + ms);
                } else if (origin == ORIGIN_FACTORY && mPlayback != null) {
                    callSeek(ms);
                } else if (origin == ORIGIN_SESSION && com.android.systemui.PlatformSdk.get() >= 21) {
                    SessionApi.seek(mContext, ms);
                } else if (origin == ORIGIN_SIM && !hasAnyRealChannel()) {
                    Settings.System.putString(mContext.getContentResolver(), KEY_SIM_POS,
                            String.valueOf(Math.max(0, ms)));
                }
                repollSoon();
            }
        });
    }

    private void dispatchFallbackPlayPause(boolean playing) {
        if (mWtExpansion != null && mWtExpansion.isBinderAlive()) {
            callWtBool(playing ? TX_WT_PAUSE : TX_WT_PLAY);
        } else if (mBtBinder != null && mBtBinder.isBinderAlive() && mBtConnected) {
            callBtBool(playing ? TX_BT_PAUSE : TX_BT_PLAY);
        } else if (mRadioBinder != null && mRadioBinder.isBinderAlive()
                && isRadioSource(mCurrentSource)) {
            callRadioPause(playing);
        } else if (mIncall != null && mIncall.isBinderAlive()) {
            callIncallVoid(TX_INCALL_PLAY_OR_PAUSE);
        } else if (mPlayback != null && mPlayback.isBinderAlive()) {
            callVoid(playing ? TX_PAUSE : TX_PLAY);
        } else if (isWtMusicInstalled()) {
            mNextWtBindAt = 0;
            bindWtMusicLocked();
        }
    }

    private void dispatchFallbackSkip(boolean forward) {
        if (mWtExpansion != null && mWtExpansion.isBinderAlive()) {
            callWtBool(forward ? TX_WT_NEXT : TX_WT_PREV);
        } else if (mBtBinder != null && mBtBinder.isBinderAlive() && mBtConnected) {
            callBtBool(forward ? TX_BT_NEXT : TX_BT_PREV);
        } else if (mRadioBinder != null && mRadioBinder.isBinderAlive()
                && isRadioSource(mCurrentSource)) {
            callRadioVoid(forward ? TX_RADIO_NEXT : TX_RADIO_PREV);
        } else if (mIncall != null && mIncall.isBinderAlive()) {
            callIncallVoid(forward ? TX_INCALL_NEXT : TX_INCALL_PREV);
        } else if (mPlayback != null && mPlayback.isBinderAlive()) {
            callVoid(forward ? TX_NEXT : TX_PREV);
        }
    }

    private boolean hasAnyRealChannel() {
        return (mWtExpansion != null && mWtExpansion.isBinderAlive())
                || (mBtBinder != null && mBtBinder.isBinderAlive())
                || (mRadioBinder != null && mRadioBinder.isBinderAlive())
                || (mIncall != null && mIncall.isBinderAlive())
                || (mPlayback != null && mPlayback.isBinderAlive())
                || (mSourceBinder != null && mSourceBinder.isBinderAlive());
    }

    private void writeDemo(int i) {
        ContentResolver cr = mContext.getContentResolver();
        Settings.System.putString(cr, KEY_SIM_TITLE, DEMO[i][0]);
        Settings.System.putString(cr, KEY_SIM_ARTIST, DEMO[i][1]);
        Settings.System.putString(cr, KEY_SIM_DURATION, DEMO[i][2]);
    }

    private void post(Runnable r) {
        Handler worker = mWorker;
        if (worker != null) {
            worker.post(r);
        }
    }

    private void repollSoon() {
        Handler worker = mWorker;
        if (worker != null && !mPaused) {
            worker.removeCallbacks(mTick);
            worker.postDelayed(mTick, 300);
        }
    }

    // ------------------------------------------------------------------ worker thread arbitration

    private void refreshLocked() {
        if (!mRunning || mPaused) {
            return;
        }
        Handler worker = mWorker;
        if (worker == null) {
            return;
        }
        worker.removeCallbacks(mTick);

        // 1. Maintain connections to all real head-unit channels.
        pollCurrentSourceLocked();
        bindWtMusicLocked();
        connectBtLocked();
        connectRadioLocked();
        connectIncallLocked();
        connectLocked();

        // 2. Read snapshots from each channel.
        Snapshot wt = readWtMusicLocked();
        Snapshot bt = readBtLocked();
        Snapshot radio = readRadioLocked();
        Snapshot incall = readIncall();
        Snapshot factory = mPlayback != null && mPlayback.isBinderAlive() ? readFactory() : null;
        Snapshot bcast = readBroadcast();
        Snapshot session = com.android.systemui.PlatformSdk.get() >= 21 ? SessionApi.read(mContext) : null;

        // 3. Arbitrate using coagent.source first, then playing state, then track availability.
        Snapshot chosen = selectSnapshot(mCurrentSource, wt, bt, radio, incall, factory, bcast, session);

        if (chosen == null) {
            if (hasAnyRealChannel()) {
                // Real head unit services are present, just nothing playing yet: show clean idle
                // state instead of faking a Zhou Jielun demo track unless sim settings are set.
                Snapshot sim = readSim();
                if (sim.hasTrack()) {
                    chosen = sim;
                } else {
                    chosen = new Snapshot();
                    chosen.origin = preferredOriginForSource(mCurrentSource);
                    chosen.sampledAt = SystemClock.elapsedRealtime();
                }
            } else {
                chosen = readSim();
            }
        }

        mLast = chosen;
        publish(chosen);
        boolean polled = hasAnyRealChannel() || com.android.systemui.PlatformSdk.get() >= 21;
        if (mRunning && !mPaused) {
            worker.postDelayed(mTick, polled ? POLL_MS : RETRY_MS);
        }
    }

    /**
     * Picks the best snapshot across all channels given the head unit's active audio source.
     * Package-private for unit tests.
     */
    static Snapshot selectSnapshot(String currentSource, Snapshot wt, Snapshot bt, Snapshot radio,
            Snapshot incall, Snapshot factory, Snapshot bcast, Snapshot session) {
        int preferred = preferredOriginForSource(currentSource);

        // Phase A: exact match for the active head-unit source.
        if (preferred == ORIGIN_RADIO && isUsable(radio)) {
            return radio;
        }
        if (preferred == ORIGIN_BT && isUsable(bt)) {
            return bt;
        }
        if (preferred == ORIGIN_WT_MUSIC) {
            if (isUsable(wt)) {
                return wt;
            }
            if (isUsable(incall)) {
                return incall;
            }
            if (isUsable(factory)) {
                return factory;
            }
        }

        // Phase B: any actively playing real channel.
        Snapshot[] all = {wt, bt, radio, incall, factory, bcast, session};
        for (Snapshot c : all) {
            if (isUsable(c) && c.playing) {
                return c;
            }
        }

        // Phase C: any real channel that still has a loaded track / frequency (paused).
        for (Snapshot c : all) {
            if (isUsable(c)) {
                return c;
            }
        }
        return null;
    }

    private static boolean isUsable(Snapshot s) {
        return s != null && s.hasTrack();
    }

    static int preferredOriginForSource(String source) {
        if (source == null || source.length() == 0) {
            return ORIGIN_SIM;
        }
        String up = source.toUpperCase(Locale.US);
        if (up.equals("TUNER") || up.equals("RADIO")) {
            return ORIGIN_RADIO;
        }
        if (up.equals("BTAUDIO") || up.equals("BT_AUDIO") || up.equals("BLUETOOTH")) {
            return ORIGIN_BT;
        }
        if (up.equals("MUSIC_ONLINE") || up.equals("MUSIC") || up.equals("MUSIC_FAVORITE")
                || up.equals("USB") || up.equals("USB_EXT") || up.equals("MULTI_MEDIA")) {
            return ORIGIN_WT_MUSIC;
        }
        return ORIGIN_SIM;
    }

    private static boolean isWtMusicSource(String source) {
        return preferredOriginForSource(source) == ORIGIN_WT_MUSIC;
    }

    private static boolean isRadioSource(String source) {
        return preferredOriginForSource(source) == ORIGIN_RADIO;
    }

    // ------------------------------------------------------------------ coagent.source

    private void pollCurrentSourceLocked() {
        if (mSourceBinder == null || !mSourceBinder.isBinderAlive()) {
            mSourceBinder = null;
            long now = SystemClock.elapsedRealtime();
            if (now < mNextSourceConnectAt) {
                return;
            }
            mNextSourceConnectAt = now + RETRY_MS;
            mSourceBinder = resolveService(SERVICE_SOURCE);
            if (mSourceBinder == null || !mSourceBinder.isBinderAlive()) {
                mSourceBinder = null;
                return;
            }
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(SOURCE_DESCRIPTOR);
            mSourceBinder.transact(TX_SOURCE_GET_CURRENT, data, reply, 0);
            reply.readException();
            String src = nonNull(reply.readString());
            if (src.length() > 0 && !src.equals(mCurrentSource)) {
                mCurrentSource = src;
                Diag.data(mContext, "MEDIA.src", "poll -> " + src);
            }
        } catch (Throwable t) {
            mSourceBinder = null;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    // ------------------------------------------------------------------ com.wt.music (QQ Music / USB)

    private boolean isWtMusicInstalled() {
        if (mWtInstalledChecked) {
            return mWtInstalled;
        }
        mWtInstalledChecked = true;
        try {
            mContext.getPackageManager().getPackageInfo(WT_PKG, 0);
            mWtInstalled = true;
        } catch (PackageManager.NameNotFoundException e) {
            mWtInstalled = false;
        } catch (Throwable t) {
            mWtInstalled = false;
        }
        return mWtInstalled;
    }

    private void bindWtMusicLocked() {
        if (mWtExpansion != null && mWtExpansion.isBinderAlive()) {
            return;
        }
        if (!isWtMusicInstalled()) {
            return;
        }
        long now = SystemClock.elapsedRealtime();
        if (mWtBound || now < mNextWtBindAt) {
            return;
        }
        mNextWtBindAt = now + RETRY_MS;
        Intent intent = new Intent(WT_ACTION);
        intent.setComponent(new ComponentName(WT_PKG, WT_SERVICE));
        intent.putExtra("client_version_code", 1001);
        intent.putExtra("client_package_name", mContext.getPackageName());
        intent.putExtra("from_open_sdk", true);
        if (mWtConn == null) {
            mWtConn = new ServiceConnection() {
                @Override
                public void onServiceConnected(ComponentName name, final IBinder service) {
                    post(new Runnable() {
                        @Override
                        public void run() {
                            if (!mRunning) {
                                return;
                            }
                            onWtRootConnectedLocked(service);
                        }
                    });
                }

                @Override
                public void onServiceDisconnected(ComponentName name) {
                    post(new Runnable() {
                        @Override
                        public void run() {
                            mWtExpansion = null;
                            mWtCallbacksRegistered = false;
                            mWtBound = false;
                            mNextWtBindAt = SystemClock.elapsedRealtime() + 3000L;
                            diagWt("disconnected");
                            refreshLocked();
                        }
                    });
                }
            };
        }
        try {
            // Note: WidgetsPage already delays MediaSource.start() past cold boot, and we never
            // call startService() here — bindService() cleanly tracks MusicService lifecycle.
            boolean ok = mContext.bindService(intent, mWtConn, Context.BIND_AUTO_CREATE);
            mWtBound = ok;
            diagWt(ok ? "binding" : "bindService=false");
        } catch (Throwable t) {
            mWtBound = false;
            diagWt("bind failed: " + t.getClass().getSimpleName());
        }
    }

    private void onWtRootConnectedLocked(IBinder root) {
        IBinder expansion = null;
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(WT_MGR_DESCRIPTOR);
            data.writeString("play_expansion");
            root.transact(TX_WT_QUERY_BINDER, data, reply, 0);
            reply.readException();
            expansion = reply.readStrongBinder();
        } catch (Throwable t) {
            diagWt("queryBinder failed: " + t.getClass().getSimpleName());
        } finally {
            reply.recycle();
            data.recycle();
        }
        if (expansion == null || !expansion.isBinderAlive()) {
            diagWt("play_expansion null");
            return;
        }
        mWtExpansion = expansion;
        try {
            IBinder.DeathRecipient death = new IBinder.DeathRecipient() {
                @Override
                public void binderDied() {
                    post(new Runnable() {
                        @Override
                        public void run() {
                            mWtExpansion = null;
                            mWtDeath = null;
                            mWtCallbacksRegistered = false;
                            mWtBound = false;
                            mNextWtBindAt = SystemClock.elapsedRealtime() + 3000L;
                            diagWt("binder died");
                            refreshLocked();
                        }
                    });
                }
            };
            expansion.linkToDeath(death, 0);
            mWtDeath = death;
        } catch (Throwable ignored) {
            // best effort
        }
        registerWtCallbacksLocked(expansion);
        pullWtSnapshotLocked(expansion);
        diagWt("connected");
        refreshLocked();
    }

    private void registerWtCallbacksLocked(IBinder expansion) {
        if (mWtCallbacksRegistered) {
            return;
        }
        boolean r1 = callWtRegister(expansion, TX_WT_REG_MEDIA, wtMediaCallback());
        boolean r2 = callWtRegister(expansion, TX_WT_REG_STATE, wtStateCallback());
        boolean r3 = callWtRegister(expansion, TX_WT_REG_PROGRESS, wtProgressCallback());
        mWtCallbacksRegistered = r1 || r2 || r3;
    }

    private void unbindWtMusicLocked() {
        IBinder expansion = mWtExpansion;
        mWtExpansion = null;
        if (expansion != null && mWtDeath != null) {
            try {
                expansion.unlinkToDeath(mWtDeath, 0);
            } catch (Throwable ignored) {
            }
        }
        mWtDeath = null;
        if (expansion != null && mWtCallbacksRegistered) {
            if (mWtMediaCb != null) {
                callWtRegister(expansion, TX_WT_UNREG_MEDIA, mWtMediaCb);
            }
            if (mWtStateCb != null) {
                callWtRegister(expansion, TX_WT_UNREG_STATE, mWtStateCb);
            }
            if (mWtProgressCb != null) {
                callWtRegister(expansion, TX_WT_UNREG_PROGRESS, mWtProgressCb);
            }
        }
        mWtCallbacksRegistered = false;
        if (mWtBound && mWtConn != null) {
            try {
                mContext.unbindService(mWtConn);
            } catch (Throwable ignored) {
                // already unbound
            }
        }
        mWtBound = false;
    }

    private boolean callWtRegister(IBinder expansion, int code, IBinder cb) {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(WT_EXP_DESCRIPTOR);
            data.writeStrongBinder(cb);
            expansion.transact(code, data, reply, 0);
            reply.readException();
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "wt tx" + code + " failed: " + t);
            return false;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private Binder wtMediaCallback() {
        if (mWtMediaCb == null) {
            mWtMediaCb = new Binder() {
                {
                    attachInterface(null, WT_CB_MEDIA_DESC);
                }

                @Override
                protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
                    if (code == INTERFACE_TRANSACTION || code > 0x00ffffff) {
                        try {
                            return super.onTransact(code, data, reply, flags);
                        } catch (Throwable t) {
                            return false;
                        }
                    }
                    if (code == 1) {
                        try {
                            data.enforceInterface(WT_CB_MEDIA_DESC);
                            data.readLong(); // playlist index
                            if (data.readInt() != 0) {
                                applyPlayableMedia(parsePlayableMedia(data));
                            }
                        } catch (Throwable t) {
                            Log.w(TAG, "wt media cb parse failed: " + t);
                        }
                        if (reply != null) {
                            reply.writeNoException();
                        }
                        post(mTick);
                        return true;
                    }
                    if (reply != null) {
                        reply.writeNoException();
                    }
                    return true;
                }
            };
        }
        return mWtMediaCb;
    }

    private Binder wtStateCallback() {
        if (mWtStateCb == null) {
            mWtStateCb = new Binder() {
                {
                    attachInterface(null, WT_CB_STATE_DESC);
                }

                @Override
                protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
                    if (code == INTERFACE_TRANSACTION || code > 0x00ffffff) {
                        try {
                            return super.onTransact(code, data, reply, flags);
                        } catch (Throwable t) {
                            return false;
                        }
                    }
                    if (code == 1) {
                        try {
                            data.enforceInterface(WT_CB_STATE_DESC);
                            int state = data.readInt();
                            // PlaybackStateCompat: 3 = STATE_PLAYING, 6 = STATE_BUFFERING.
                            boolean playing = state == 3 || state == 6;
                            synchronized (mStateLock) {
                                mWtPlaying = playing;
                                mWtSampledAt = SystemClock.elapsedRealtime();
                            }
                        } catch (Throwable t) {
                            Log.w(TAG, "wt state cb parse failed: " + t);
                        }
                        if (reply != null) {
                            reply.writeNoException();
                        }
                        post(mTick);
                        return true;
                    }
                    if (reply != null) {
                        reply.writeNoException();
                    }
                    return true;
                }
            };
        }
        return mWtStateCb;
    }

    private Binder wtProgressCallback() {
        if (mWtProgressCb == null) {
            mWtProgressCb = new Binder() {
                {
                    attachInterface(null, WT_CB_PROGRESS_DESC);
                }

                @Override
                protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
                    if (code == INTERFACE_TRANSACTION || code > 0x00ffffff) {
                        try {
                            return super.onTransact(code, data, reply, flags);
                        } catch (Throwable t) {
                            return false;
                        }
                    }
                    if (code == 1) {
                        try {
                            data.enforceInterface(WT_CB_PROGRESS_DESC);
                            long cur = data.readLong();
                            long total = data.readLong();
                            synchronized (mStateLock) {
                                mWtPositionMs = normalizeTimeMs(cur, total);
                                if (total > 0) {
                                    mWtDurationMs = normalizeDurationMs(total);
                                }
                                mWtSampledAt = SystemClock.elapsedRealtime();
                            }
                        } catch (Throwable t) {
                            Log.w(TAG, "wt progress cb parse failed: " + t);
                        }
                        if (reply != null) {
                            reply.writeNoException();
                        }
                        return true;
                    }
                    if (reply != null) {
                        reply.writeNoException();
                    }
                    return true;
                }
            };
        }
        return mWtProgressCb;
    }

    private void pullWtSnapshotLocked(IBinder expansion) {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(WT_EXP_DESCRIPTOR);
            expansion.transact(TX_WT_GET_CURRENT, data, reply, 0);
            reply.readException();
            if (reply.readInt() != 0) {
                applyPlayableMedia(parsePlayableMedia(reply));
            }
        } catch (Throwable t) {
            Log.w(TAG, "wt getCurrentPlayMedia failed: " + t);
        } finally {
            reply.recycle();
            data.recycle();
        }
        int state = callWtInt(expansion, TX_WT_GET_PLAY_STATE, 0);
        long pos = callWtLong(expansion, TX_WT_GET_POSITION, 0);
        long dur = callWtLong(expansion, TX_WT_GET_DURATION, 0);
        synchronized (mStateLock) {
            mWtPlaying = state == 3 || state == 6;
            if (dur > 0) {
                mWtDurationMs = normalizeDurationMs(dur);
            }
            if (pos >= 0) {
                mWtPositionMs = normalizeTimeMs(pos, mWtDurationMs);
            }
            mWtSampledAt = SystemClock.elapsedRealtime();
        }
    }

    private Snapshot readWtMusicLocked() {
        IBinder expansion = mWtExpansion;
        if (expansion == null || !expansion.isBinderAlive()) {
            return null;
        }
        // Keep position/state fresh during active playback if callbacks throttle.
        int state = callWtInt(expansion, TX_WT_GET_PLAY_STATE, -1);
        long pos = callWtLong(expansion, TX_WT_GET_POSITION, -1);
        long dur = callWtLong(expansion, TX_WT_GET_DURATION, -1);
        String coverUrlToFetch = null;
        Snapshot s = new Snapshot();
        s.origin = ORIGIN_WT_MUSIC;
        synchronized (mStateLock) {
            if (state >= 0) {
                mWtPlaying = state == 3 || state == 6;
            }
            if (dur > 0) {
                mWtDurationMs = normalizeDurationMs(dur);
            }
            if (pos >= 0) {
                mWtPositionMs = normalizeTimeMs(pos, mWtDurationMs);
                mWtSampledAt = SystemClock.elapsedRealtime();
            }
            s.title = mWtTitle;
            s.artist = mWtArtist;
            s.durationMs = mWtDurationMs;
            s.positionMs = mWtPositionMs;
            s.playing = mWtPlaying;
            s.sampledAt = mWtSampledAt > 0 ? mWtSampledAt : SystemClock.elapsedRealtime();
            if (mWtCoverUrl.length() > 0 && mWtCoverUrl.equals(mLoadedCoverUrl)) {
                s.art = mWtCoverBitmap;
            } else if (mWtCoverUrl.length() > 0 && !mWtCoverUrl.equals(mLoadingCoverUrl)) {
                coverUrlToFetch = mWtCoverUrl;
                mLoadingCoverUrl = mWtCoverUrl;
            }
        }
        if (coverUrlToFetch != null) {
            fetchCoverAsync(coverUrlToFetch);
        }
        return s.hasTrack() ? s : null;
    }

    private static final class WtMedia {
        String title = "";
        String artist = "";
        String coverUrl = "";
        long durationMs;
    }

    /**
     * Parses {@code com.tencent.carmusic.sdk.model.bean.PlayableMedia} directly from its
     * verified Parcel field sequence (no class header is written by AIDL typed-object stubs).
     */
    static WtMedia parsePlayableMedia(Parcel in) {
        WtMedia m = new WtMedia();
        in.readLong(); // mediaID
        in.readLong(); // dissid
        in.readLong(); // localCompletionId
        m.title = nonNull(in.readString()); // mediaName
        in.readString(); // playUri
        in.readString(); // playUriStandard
        in.readString(); // playUriHQ
        in.readString(); // playUriSQ
        in.readString(); // singerID
        m.artist = nonNull(in.readString()); // singer
        String singerPic = nonNull(in.readString());
        String singerPicSmall = nonNull(in.readString());
        String singerPicMiddle = nonNull(in.readString());
        in.readString(); // singerPicBig
        in.readString(); // albumID
        in.readString(); // albumName
        String albumPic = nonNull(in.readString());
        String albumPicSmall = nonNull(in.readString());
        String albumPicMiddle = nonNull(in.readString());
        String albumPicBig = nonNull(in.readString());
        in.readInt(); // source
        in.readString(); // lyric
        in.readString(); // folderPath
        in.readString(); // mimeType
        in.readLong(); // size
        long rawDur = in.readLong(); // duration
        in.readString(); // sortKey
        String fullPath = nonNull(in.readString()); // fullPath
        in.readInt(); // hot
        in.readInt(); // sizeTry
        in.readInt(); // tryBegin
        in.readInt(); // tryEnd
        in.readString(); // H
        in.readString(); // I

        if (m.title.length() == 0 && fullPath.length() > 0) {
            m.title = fileTitle(fullPath);
        }
        m.coverUrl = firstNonEmpty(albumPicMiddle, albumPic, albumPicBig, albumPicSmall,
                singerPicMiddle, singerPic, singerPicSmall);
        m.durationMs = normalizeDurationMs(rawDur);
        return m;
    }

    private void applyPlayableMedia(WtMedia media) {
        if (media == null) {
            return;
        }
        synchronized (mStateLock) {
            mWtTitle = media.title;
            mWtArtist = media.artist;
            if (!media.coverUrl.equals(mWtCoverUrl)) {
                mWtCoverUrl = media.coverUrl;
                if (mWtCoverUrl.length() == 0) {
                    mLoadedCoverUrl = "";
                    mLoadingCoverUrl = "";
                    mWtCoverBitmap = null;
                }
            }
            if (media.durationMs > 0) {
                mWtDurationMs = media.durationMs;
            }
            mWtSampledAt = SystemClock.elapsedRealtime();
        }
        diagWt("track title=" + media.title + " artist=" + media.artist
                + " dur=" + media.durationMs + " cover=" + (media.coverUrl.length() > 0));
    }

    private void fetchCoverAsync(final String url) {
        if (!mRunning || url == null || url.length() == 0) {
            return;
        }
        try {
            mCoverExecutor.execute(new Runnable() {
                @Override
                public void run() {
                    if (!mRunning) {
                        return;
                    }
                    Bitmap bmp = downloadCover(url);
                    synchronized (mStateLock) {
                        if (url.equals(mWtCoverUrl)) {
                            mLoadedCoverUrl = url;
                            mWtCoverBitmap = bmp;
                        }
                        if (url.equals(mLoadingCoverUrl)) {
                            mLoadingCoverUrl = "";
                        }
                    }
                    if (bmp != null && mRunning) {
                        post(mTick);
                    }
                }
            });
        } catch (Throwable ignored) {
            // executor shutting down
        }
    }

    private static Bitmap downloadCover(String url) {
        try {
            Net.Result r = Net.get(url, null, null, COVER_MAX_BYTES);
            if (!r.ok() || r.body.length == 0) {
                return null;
            }
            return com.android.systemui.core.ui.CarDeckBitmapUtils.decodeSampledBytes(
                    r.body, ART_PX, ART_PX, Bitmap.Config.RGB_565, false);
        } catch (Throwable t) {
            Log.w(TAG, "cover download failed: " + t);
            return null;
        }
    }

    private boolean callWtBool(int code) {
        IBinder expansion = mWtExpansion;
        if (expansion == null || !expansion.isBinderAlive()) {
            return false;
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(WT_EXP_DESCRIPTOR);
            expansion.transact(code, data, reply, 0);
            reply.readException();
            return reply.readInt() != 0;
        } catch (Throwable t) {
            Log.w(TAG, "wt tx" + code + " failed: " + t);
            return false;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private void callWtSeek(long ms) {
        IBinder expansion = mWtExpansion;
        if (expansion == null || !expansion.isBinderAlive()) {
            return;
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(WT_EXP_DESCRIPTOR);
            data.writeLong(Math.max(0, ms));
            expansion.transact(TX_WT_SEEK, data, reply, 0);
            reply.readException();
        } catch (Throwable t) {
            Log.w(TAG, "wt seek failed: " + t);
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private int callWtInt(IBinder expansion, int code, int def) {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(WT_EXP_DESCRIPTOR);
            expansion.transact(code, data, reply, 0);
            reply.readException();
            return reply.readInt();
        } catch (Throwable t) {
            return def;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private long callWtLong(IBinder expansion, int code, long def) {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(WT_EXP_DESCRIPTOR);
            expansion.transact(code, data, reply, 0);
            reply.readException();
            return reply.readLong();
        } catch (Throwable t) {
            return def;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private void diagWt(String msg) {
        if (!msg.equals(mLastWtDiag)) {
            mLastWtDiag = msg;
            Diag.data(mContext, "MEDIA.wt", msg);
        }
    }

    // ------------------------------------------------------------------ coagent.bluetooth (A2DP)

    private boolean connectBtLocked() {
        if (mBtBinder != null && mBtBinder.isBinderAlive() && mBtRegistered) {
            return true;
        }
        mBtRegistered = false;
        long now = SystemClock.elapsedRealtime();
        if (now < mNextBtConnectAt) {
            return false;
        }
        mNextBtConnectAt = now + RETRY_MS;
        IBinder bt = resolveService(SERVICE_BT);
        if (bt == null || !bt.isBinderAlive()) {
            mBtBinder = null;
            return false;
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(BT_DESCRIPTOR);
            data.writeStrongBinder(btCallback());
            bt.transact(TX_BT_REGISTER_CB, data, reply, 0);
            reply.readException();
            mBtBinder = bt;
            mBtRegistered = true;
            try {
                IBinder.DeathRecipient death = new IBinder.DeathRecipient() {
                    @Override
                    public void binderDied() {
                        post(new Runnable() {
                            @Override
                            public void run() {
                                mBtBinder = null;
                                mBtDeath = null;
                                mBtRegistered = false;
                                synchronized (mStateLock) {
                                    mBtConnected = false;
                                    mBtPlaying = false;
                                    mBtTitle = "";
                                    mBtArtist = "";
                                }
                                diagBt("binder died");
                                refreshLocked();
                            }
                        });
                    }
                };
                bt.linkToDeath(death, 0);
                mBtDeath = death;
            } catch (Throwable ignored) {
                // best effort
            }
            pullBtLocked(bt);
            diagBt("connected a2dp=" + mBtConnected);
            return true;
        } catch (Throwable t) {
            diagBt("register failed: " + t.getClass().getSimpleName());
            return false;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private void unregisterBtLocked() {
        IBinder bt = mBtBinder;
        Binder cb = mBtCallback;
        mBtBinder = null;
        if (bt != null && mBtDeath != null) {
            try {
                bt.unlinkToDeath(mBtDeath, 0);
            } catch (Throwable ignored) {
            }
        }
        mBtDeath = null;
        if (bt != null && cb != null && mBtRegistered) {
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(BT_DESCRIPTOR);
                data.writeStrongBinder(cb);
                bt.transact(TX_BT_UNREGISTER_CB, data, reply, 0);
            } catch (Throwable ignored) {
                // service gone
            } finally {
                reply.recycle();
                data.recycle();
            }
        }
        mBtRegistered = false;
    }

    private Binder btCallback() {
        if (mBtCallback == null) {
            mBtCallback = new Binder() {
                {
                    attachInterface(null, BT_CALLBACK_DESCRIPTOR);
                }

                @Override
                protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
                    if (code == INTERFACE_TRANSACTION || code > 0x00ffffff) {
                        try {
                            return super.onTransact(code, data, reply, flags);
                        } catch (Throwable t) {
                            return false;
                        }
                    }
                    try {
                        if (code == CB_BT_A2DP_CONN) {
                            data.enforceInterface(BT_CALLBACK_DESCRIPTOR);
                            int status = data.readInt();
                            boolean connected = status == 2;
                            synchronized (mStateLock) {
                                mBtConnected = connected;
                                if (!connected) {
                                    mBtPlaying = false;
                                    mBtTitle = "";
                                    mBtArtist = "";
                                }
                            }
                            diagBt("a2dp status=" + status);
                            post(mTick);
                        } else if (code == CB_BT_METADATA) {
                            data.enforceInterface(BT_CALLBACK_DESCRIPTOR);
                            if (data.readInt() != 0) {
                                parseA2dpMetaData(data);
                                post(mTick);
                            }
                        }
                    } catch (Throwable t) {
                        Log.w(TAG, "bt cb tx" + code + " failed: " + t);
                    }
                    if (reply != null) {
                        reply.writeNoException();
                    }
                    return true;
                }
            };
        }
        return mBtCallback;
    }

    private void pullBtLocked(IBinder bt) {
        boolean connected = callBtBoolOn(bt, TX_BT_IS_A2DP_CONNECTED);
        boolean audioPlaying = connected && callBtBoolOn(bt, TX_BT_GET_A2DP_PLAY_STATUS);
        synchronized (mStateLock) {
            mBtConnected = connected;
            if (!connected) {
                mBtPlaying = false;
                mBtTitle = "";
                mBtArtist = "";
            } else if (audioPlaying) {
                mBtPlaying = true;
            }
        }
        if (!connected) {
            return;
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(BT_DESCRIPTOR);
            bt.transact(TX_BT_GET_METADATA, data, reply, 0);
            reply.readException();
            if (reply.readInt() != 0) {
                parseA2dpMetaData(reply);
            }
        } catch (Throwable t) {
            Log.w(TAG, "bt getMetaData failed: " + t);
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    /** Parses {@code com.coagent.proxy.bt.A2dpMetaData} from verified Parcel field order. */
    private void parseA2dpMetaData(Parcel in) {
        String title = nonNull(in.readString());
        String artist = nonNull(in.readString());
        String album = nonNull(in.readString());
        in.readString(); // Genre
        in.readInt(); // Track
        in.readInt(); // Total
        long duration = in.readLong(); // Time (ms)
        long pos = in.readLong(); // Pos (ms)
        int playStatus = in.readInt(); // 1=PLAYING, 2=PAUSED, 0=STOPPED
        in.readInt(); // bSupportMetadata
        in.readInt(); // bSupportPlayStatus
        boolean audioStream = in.readInt() == 1; // bA2dpAudioStream
        in.readInt(); // bSupportShuffle
        in.readInt(); // shuffleMode
        in.readInt(); // bSupportRepeat
        in.readInt(); // repeatMode

        boolean playing = playStatus == 1 || (playStatus != 2 && playStatus != 0 && audioStream);
        synchronized (mStateLock) {
            mBtConnected = true;
            mBtTitle = title;
            mBtArtist = artist.length() > 0 ? artist : album;
            mBtDurationMs = duration > 0 ? normalizeDurationMs(duration) : 0;
            mBtPositionMs = pos >= 0 ? normalizeTimeMs(pos, mBtDurationMs) : 0;
            mBtPlaying = playing;
            mBtSampledAt = SystemClock.elapsedRealtime();
        }
        diagBt("meta title=" + title + " artist=" + artist + " st=" + playStatus);
    }

    private Snapshot readBtLocked() {
        IBinder bt = mBtBinder;
        if (bt == null || !bt.isBinderAlive()) {
            return null;
        }
        // Poll lightweight A2DP status while BTAUDIO is active or connected.
        if (preferredOriginForSource(mCurrentSource) == ORIGIN_BT || mBtConnected) {
            pullBtLocked(bt);
        }
        Snapshot s = new Snapshot();
        s.origin = ORIGIN_BT;
        synchronized (mStateLock) {
            if (!mBtConnected) {
                return null;
            }
            s.title = mBtTitle.length() > 0 ? mBtTitle
                    : (preferredOriginForSource(mCurrentSource) == ORIGIN_BT ? "蓝牙音乐" : "");
            s.artist = mBtArtist.length() > 0 ? mBtArtist : "蓝牙音频";
            s.durationMs = mBtDurationMs;
            s.positionMs = mBtPositionMs;
            s.playing = mBtPlaying;
            s.sampledAt = mBtSampledAt > 0 ? mBtSampledAt : SystemClock.elapsedRealtime();
        }
        return s.hasTrack() ? s : null;
    }

    private boolean callBtBool(int code) {
        IBinder bt = mBtBinder;
        if (bt == null || !bt.isBinderAlive()) {
            return false;
        }
        return callBtBoolOn(bt, code);
    }

    private static boolean callBtBoolOn(IBinder bt, int code) {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(BT_DESCRIPTOR);
            bt.transact(code, data, reply, 0);
            reply.readException();
            return reply.readInt() != 0;
        } catch (Throwable t) {
            return false;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private void callBtSeek(int ms) {
        IBinder bt = mBtBinder;
        if (bt == null || !bt.isBinderAlive()) {
            return;
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(BT_DESCRIPTOR);
            data.writeInt(ms);
            bt.transact(TX_BT_SEEK, data, reply, 0);
            reply.readException();
        } catch (Throwable t) {
            Log.w(TAG, "bt seek failed: " + t);
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private void diagBt(String msg) {
        if (!msg.equals(mLastBtDiag)) {
            mLastBtDiag = msg;
            Diag.data(mContext, "MEDIA.bt", msg);
        }
    }

    // ------------------------------------------------------------------ coagent.radio (FM/AM)

    private boolean connectRadioLocked() {
        if (mRadioBinder != null && mRadioBinder.isBinderAlive() && mRadioRegistered) {
            return true;
        }
        mRadioRegistered = false;
        long now = SystemClock.elapsedRealtime();
        if (now < mNextRadioConnectAt) {
            return false;
        }
        mNextRadioConnectAt = now + RETRY_MS;
        IBinder radio = resolveService(SERVICE_RADIO);
        if (radio == null || !radio.isBinderAlive()) {
            mRadioBinder = null;
            return false;
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(RADIO_DESCRIPTOR);
            data.writeStrongBinder(radioCallback());
            radio.transact(TX_RADIO_REGISTER_CB, data, reply, 0);
            reply.readException();
            mRadioBinder = radio;
            mRadioRegistered = true;
            try {
                IBinder.DeathRecipient death = new IBinder.DeathRecipient() {
                    @Override
                    public void binderDied() {
                        post(new Runnable() {
                            @Override
                            public void run() {
                                mRadioBinder = null;
                                mRadioDeath = null;
                                mRadioRegistered = false;
                                synchronized (mStateLock) {
                                    mRadioInfo = null;
                                }
                                diagRadio("binder died");
                                refreshLocked();
                            }
                        });
                    }
                };
                radio.linkToDeath(death, 0);
                mRadioDeath = death;
            } catch (Throwable ignored) {
                // best effort
            }
            pullRadioLocked(radio);
            diagRadio("connected");
            return true;
        } catch (Throwable t) {
            diagRadio("register failed: " + t.getClass().getSimpleName());
            return false;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private void unregisterRadioLocked() {
        IBinder radio = mRadioBinder;
        Binder cb = mRadioCallback;
        mRadioBinder = null;
        if (radio != null && mRadioDeath != null) {
            try {
                radio.unlinkToDeath(mRadioDeath, 0);
            } catch (Throwable ignored) {
            }
        }
        mRadioDeath = null;
        if (radio != null && cb != null && mRadioRegistered) {
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(RADIO_DESCRIPTOR);
                data.writeStrongBinder(cb);
                radio.transact(TX_RADIO_UNREGISTER_CB, data, reply, 0);
            } catch (Throwable ignored) {
                // service gone
            } finally {
                reply.recycle();
                data.recycle();
            }
        }
        mRadioRegistered = false;
    }

    private Binder radioCallback() {
        if (mRadioCallback == null) {
            mRadioCallback = new Binder() {
                {
                    attachInterface(null, RADIO_CALLBACK_DESCRIPTOR);
                }

                @Override
                protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
                    if (code == INTERFACE_TRANSACTION || code > 0x00ffffff) {
                        try {
                            return super.onTransact(code, data, reply, flags);
                        } catch (Throwable t) {
                            return false;
                        }
                    }
                    if (code == CB_RADIO_NOTIFY) {
                        try {
                            data.enforceInterface(RADIO_CALLBACK_DESCRIPTOR);
                            if (data.readInt() != 0) {
                                RadioInfo info = RadioInfo.CREATOR.createFromParcel(data);
                                synchronized (mStateLock) {
                                    mRadioInfo = info;
                                }
                                diagRadio("notify freq=" + info.frequent + " band=" + info.band
                                        + " state=" + info.state);
                                post(mTick);
                            }
                        } catch (Throwable t) {
                            Log.w(TAG, "radio cb parse failed: " + t);
                        }
                    }
                    if (reply != null) {
                        reply.writeNoException();
                    }
                    return true;
                }
            };
        }
        return mRadioCallback;
    }

    private void pullRadioLocked(IBinder radio) {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(RADIO_DESCRIPTOR);
            radio.transact(TX_RADIO_GET_INFO, data, reply, 0);
            reply.readException();
            if (reply.readInt() != 0) {
                RadioInfo info = RadioInfo.CREATOR.createFromParcel(reply);
                synchronized (mStateLock) {
                    mRadioInfo = info;
                }
                diagRadio("pull freq=" + info.frequent + " band=" + info.band
                        + " state=" + info.state);
            }
        } catch (Throwable t) {
            Log.w(TAG, "getRadioInfo failed: " + t);
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private Snapshot readRadioLocked() {
        IBinder radio = mRadioBinder;
        if (radio == null || !radio.isBinderAlive()) {
            return null;
        }
        if (isRadioSource(mCurrentSource)) {
            pullRadioLocked(radio);
        }
        RadioInfo info;
        synchronized (mStateLock) {
            info = mRadioInfo;
        }
        if (info == null) {
            return null;
        }
        String freq = info.formatFrequency();
        if (freq.length() == 0) {
            return null;
        }
        Snapshot s = new Snapshot();
        s.origin = ORIGIN_RADIO;
        s.title = freq;
        s.artist = info.bandLabel();
        s.durationMs = 0;
        s.positionMs = 0;
        // RadioInfo.state stays PLAY even when another audio source took focus on some MCUs,
        // so only mark playing=true if current source is TUNER (or source is unknown).
        boolean sourceAllowsRadio = mCurrentSource.length() == 0 || isRadioSource(mCurrentSource);
        s.playing = sourceAllowsRadio && info.state == RadioConstantsDef.RadioState.PLAY;
        s.sampledAt = SystemClock.elapsedRealtime();
        return s;
    }

    private void callRadioVoid(int code) {
        IBinder radio = mRadioBinder;
        if (radio == null || !radio.isBinderAlive()) {
            return;
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(RADIO_DESCRIPTOR);
            radio.transact(code, data, reply, 0);
            reply.readException();
        } catch (Throwable t) {
            Log.w(TAG, "radio tx" + code + " failed: " + t);
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private void callRadioPause(boolean pause) {
        IBinder radio = mRadioBinder;
        if (radio == null || !radio.isBinderAlive()) {
            return;
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(RADIO_DESCRIPTOR);
            data.writeInt(pause ? 1 : 0);
            radio.transact(TX_RADIO_PAUSE, data, reply, 0);
            reply.readException();
        } catch (Throwable t) {
            Log.w(TAG, "radio pause failed: " + t);
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private void diagRadio(String msg) {
        if (!msg.equals(mLastRadioDiag)) {
            mLastRadioDiag = msg;
            Diag.data(mContext, "MEDIA.radio", msg);
        }
    }

    // ------------------------------------------------------------------ simulation channel

    private Snapshot readSim() {
        ContentResolver cr = mContext.getContentResolver();
        Snapshot s = new Snapshot();
        s.origin = ORIGIN_SIM;
        s.title = nonNull(Settings.System.getString(cr, KEY_SIM_TITLE));
        s.artist = nonNull(Settings.System.getString(cr, KEY_SIM_ARTIST));
        s.durationMs = Math.max(0, parseLong(Settings.System.getString(cr, KEY_SIM_DURATION), 0));
        s.playing = s.hasTrack() && parseLong(Settings.System.getString(cr, KEY_SIM_PLAYING), 0) != 0;
        long now = SystemClock.elapsedRealtime();
        if (!mSimAnchored) {
            mSimPos = Math.max(0, parseLong(Settings.System.getString(cr, KEY_SIM_POS), 0));
            mSimAt = now;
            mSimAnchored = true;
        }
        long pos = mSimPos + (s.playing ? now - mSimAt : 0);
        if (s.durationMs > 0 && pos >= s.durationMs) {
            pos = s.durationMs;
            s.playing = false;
        }
        s.positionMs = pos;
        s.sampledAt = now;
        return s;
    }

    // ------------------------------------------------------------------ legacy coagent.media.base

    private boolean connectLocked() {
        if (mPlayback != null && mPlayback.isBinderAlive()) {
            return true;
        }
        mPlayback = null;
        long now = SystemClock.elapsedRealtime();
        if (now < mNextConnectAt) {
            return false;
        }
        mNextConnectAt = now + RETRY_MS;
        IBinder host = resolveService(SERVICE_MEDIA);
        if (host == null || !host.isBinderAlive()) {
            if (!mLoggedMissing) {
                mLoggedMissing = true;
                Log.i(TAG, SERVICE_MEDIA + " not available, falling back");
                diagSvc("MISSING -> fallback");
            }
            return false;
        }
        IBinder client = null;
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(HOST_DESCRIPTOR);
            host.transact(TX_HOST_GET_CLIENT, data, reply, 0);
            reply.readException();
            client = reply.readStrongBinder();
        } catch (Throwable t) {
            Log.w(TAG, "getMediaServiceClient tx1 failed: " + t);
            diagSvc("tx1 failed: " + t.getClass().getSimpleName());
        } finally {
            reply.recycle();
            data.recycle();
        }
        if (client == null || !client.isBinderAlive()) {
            diagSvc("client null/dead");
            return false;
        }
        try {
            IBinder.DeathRecipient death = new IBinder.DeathRecipient() {
                @Override
                public void binderDied() {
                    post(new Runnable() {
                        @Override
                        public void run() {
                            Log.w(TAG, "media service died");
                            diagSvc("binder died");
                            mPlayback = null;
                            mHost = null;
                            mLastPath = null;
                            mPathTitle = "";
                            mPathArtist = "";
                            mPathArt = null;
                            mNextConnectAt = 0;
                            refreshLocked();
                        }
                    });
                }
            };
            host.linkToDeath(death, 0);
            client.linkToDeath(death, 0);
            mFactoryDeath = death;
        } catch (Throwable t) {
            Log.w(TAG, "linkToDeath failed: " + t);
            diagSvc("linkToDeath failed: " + t.getClass().getSimpleName());
            return false;
        }
        mHost = host;
        mPlayback = client;
        mLoggedMissing = false;
        Log.i(TAG, SERVICE_MEDIA + " connected");
        diagSvc("connected");
        return true;
    }

    // ------------------------------------------------------------------ legacy incall.music.service

    private boolean connectIncallLocked() {
        if (mIncall != null && mIncall.isBinderAlive()) {
            return true;
        }
        mIncall = null;
        mIncallRegistered = false;
        long now = SystemClock.elapsedRealtime();
        if (now < mNextIncallConnectAt) {
            return false;
        }
        mNextIncallConnectAt = now + RETRY_MS;
        IBinder binder = resolveService(SERVICE_INCALL);
        if (binder == null || !binder.isBinderAlive()) {
            mIncallReason = SERVICE_INCALL + " missing";
            diagIncall(mIncallReason);
            return false;
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(INCALL_DESCRIPTOR);
            data.writeStrongBinder(incallListener());
            binder.transact(TX_INCALL_ADD_DATA_LISTENER, data, reply, 0);
            reply.readException();
            IBinder.DeathRecipient incallDeath = new IBinder.DeathRecipient() {
                @Override
                public void binderDied() {
                    post(new Runnable() {
                        @Override
                        public void run() {
                            mIncall = null;
                            mIncallDeath = null;
                            mIncallRegistered = false;
                            synchronized (mStateLock) {
                                mIncallHasData = false;
                                mIncallTitle = "";
                                mIncallPath = "";
                            }
                            mIncallReason = "binder died";
                            diagIncall(mIncallReason);
                            refreshLocked();
                        }
                    });
                }
            };
            binder.linkToDeath(incallDeath, 0);
            mIncallDeath = incallDeath;
            mIncall = binder;
            mIncallRegistered = true;
            mIncallReason = "registered, waiting MusicData";
            mNextIncallConnectAt = 0;
            diagIncall(mIncallReason);
            return true;
        } catch (Throwable t) {
            mIncallReason = "register failed: " + t.getClass().getSimpleName();
            diagIncall(mIncallReason);
            return false;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private Binder incallListener() {
        if (mIncallListener == null) {
            mIncallListener = new Binder() {
                {
                    attachInterface(null, INCALL_LISTENER_DESCRIPTOR);
                }

                @Override
                protected boolean onTransact(int code, Parcel data, Parcel reply, int flags)
                        throws android.os.RemoteException {
                    if (code != 1) {
                        return super.onTransact(code, data, reply, flags);
                    }
                    data.enforceInterface(INCALL_LISTENER_DESCRIPTOR);
                    if (data.readInt() != 0) {
                        String title = nonNull(data.readString());
                        String path = nonNull(data.readString());
                        int type = data.readInt();
                        int progress = data.readInt();
                        int mode = data.readInt();
                        int playState = data.readInt();
                        synchronized (mStateLock) {
                            mIncallTitle = title;
                            mIncallPath = path;
                            mIncallMusicType = type;
                            mIncallProgress = progress;
                            mIncallMode = mode;
                            mIncallPlayState = playState;
                            mIncallHasData = true;
                        }
                        mIncallReason = "musicData title=" + title + " state="
                                + playState + " progress=" + progress;
                        Diag.data(mContext, "MEDIA.incall", "push title=" + title
                                + " path=" + path + " type=" + type
                                + " progress=" + progress + " mode=" + mode
                                + " playState=" + playState);
                    }
                    if (reply != null) {
                        reply.writeNoException();
                    }
                    post(mTick);
                    return true;
                }
            };
        }
        return mIncallListener;
    }

    private Snapshot readIncall() {
        String title;
        int progress;
        int playState;
        synchronized (mStateLock) {
            if (!mIncallHasData) {
                return null;
            }
            title = mIncallTitle;
            progress = mIncallProgress;
            playState = mIncallPlayState;
        }
        if (title.length() == 0) {
            return null;
        }
        Snapshot s = new Snapshot();
        s.origin = ORIGIN_INCALL;
        s.title = title;
        s.artist = "";
        s.positionMs = progress > 0 && progress < 86400
                ? progress * 1000L : Math.max(0, progress);
        if (mPlayback != null && mPlayback.isBinderAlive()) {
            try {
                s.durationMs = Math.max(0, callLong(TX_DURATION));
            } catch (Throwable ignored) {
                s.durationMs = 0;
            }
        }
        boolean playing = playState == 1;
        if (mPlayback != null && mPlayback.isBinderAlive()) {
            try {
                playing = callInt(TX_IS_PLAYING) != 0;
            } catch (Throwable ignored) {
                playing = playState == 1;
            }
        }
        s.playing = playing;
        s.sampledAt = SystemClock.elapsedRealtime();
        return s;
    }

    private Snapshot readBroadcast() {
        String title;
        String type;
        int state;
        synchronized (mStateLock) {
            title = mBcastTitle;
            type = mBcastType;
            state = mBcastState;
        }
        if (state < 0 || title == null || title.length() == 0) {
            return null;
        }
        Snapshot s = new Snapshot();
        s.origin = ORIGIN_BROADCAST;
        s.title = title;
        s.artist = type;
        s.playing = state == 1;
        s.sampledAt = SystemClock.elapsedRealtime();
        return s;
    }

    private Snapshot readFactory() {
        try {
            Snapshot s = new Snapshot();
            s.origin = ORIGIN_FACTORY;
            s.playing = callInt(TX_IS_PLAYING) != 0;
            s.durationMs = Math.max(0, callLong(TX_DURATION));
            s.positionMs = Math.max(0, callLong(TX_POSITION));
            s.sampledAt = SystemClock.elapsedRealtime();
            String path = nonNull(callString(TX_GET_PLAY_PATH, null));
            if (path.length() > 0 && !path.equals(mLastPath)) {
                mLastPath = path;
                mPathTitle = nonNull(callString(TX_ID3_TITLE, path));
                mPathArtist = nonNull(callString(TX_ID3_ARTIST, path));
                if (mPathTitle.length() == 0) {
                    mPathTitle = fileTitle(path);
                }
                mPathArt = callArtwork(path);
                diagFactory("path=" + path + " title=" + mPathTitle + " artist=" + mPathArtist);
            } else if (path.length() == 0) {
                if (mLastPath != null) {
                    diagFactory("empty path -> clear track");
                }
                mLastPath = null;
                mPathTitle = "";
                mPathArtist = "";
                mPathArt = null;
            }
            s.title = mPathTitle;
            s.artist = mPathArtist;
            s.art = mPathArt;
            return s;
        } catch (Throwable t) {
            Log.w(TAG, "factory media read failed: " + t);
            diagFactory("read failed: " + t.getClass().getSimpleName());
            mPlayback = null;
            return null;
        }
    }

    private static IBinder resolveService(String name) {
        return com.android.systemui.core.ipc.HiddenApiBridge.getService(name);
    }

    private static long normalizeDurationMs(long raw) {
        if (raw <= 0) {
            return 0;
        }
        // Some OEM players report duration in seconds (< 20000) rather than ms.
        return raw < 20000L ? raw * 1000L : raw;
    }

    private static long normalizeTimeMs(long raw, long durationMs) {
        if (raw <= 0) {
            return 0;
        }
        if (durationMs >= 20000L && raw < 20000L && raw * 1000L <= durationMs + 5000L) {
            return raw * 1000L;
        }
        return raw;
    }

    private static String firstNonEmpty(String... values) {
        for (String v : values) {
            if (v != null && v.length() > 0) {
                return v;
            }
        }
        return "";
    }

    private void diagSvc(String msg) {
        if (!msg.equals(mLastSvcDiag)) {
            mLastSvcDiag = msg;
            Diag.data(mContext, "MEDIA.svc", SERVICE_MEDIA + " " + msg);
        }
    }

    private void diagIncall(String msg) {
        if (!msg.equals(mLastIncallDiag)) {
            mLastIncallDiag = msg;
            Diag.data(mContext, "MEDIA.incall", msg);
        }
    }

    private void diagFactory(String msg) {
        if (!msg.equals(mLastFactoryDiag)) {
            mLastFactoryDiag = msg;
            Diag.data(mContext, "MEDIA.factory", msg);
        }
    }

    private static String fileTitle(String path) {
        String name = path.substring(path.lastIndexOf('/') + 1);
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }

    private Parcel transact(int code, Parcel data) throws Exception {
        Parcel reply = Parcel.obtain();
        try {
            mPlayback.transact(code, data, reply, 0);
            reply.readException();
            return reply;
        } catch (Exception e) {
            reply.recycle();
            throw e;
        }
    }

    private int callInt(int code) throws Exception {
        Parcel data = Parcel.obtain();
        try {
            data.writeInterfaceToken(PLAYBACK_DESCRIPTOR);
            Parcel reply = transact(code, data);
            try {
                return reply.readInt();
            } finally {
                reply.recycle();
            }
        } finally {
            data.recycle();
        }
    }

    private long callLong(int code) throws Exception {
        Parcel data = Parcel.obtain();
        try {
            data.writeInterfaceToken(PLAYBACK_DESCRIPTOR);
            Parcel reply = transact(code, data);
            try {
                return reply.readLong();
            } finally {
                reply.recycle();
            }
        } finally {
            data.recycle();
        }
    }

    private String callString(int code, String arg) throws Exception {
        Parcel data = Parcel.obtain();
        try {
            data.writeInterfaceToken(PLAYBACK_DESCRIPTOR);
            if (arg != null) {
                data.writeString(arg);
            }
            Parcel reply = transact(code, data);
            try {
                return reply.readString();
            } finally {
                reply.recycle();
            }
        } finally {
            data.recycle();
        }
    }

    private Bitmap callArtwork(String path) {
        Parcel data = Parcel.obtain();
        try {
            data.writeInterfaceToken(PLAYBACK_DESCRIPTOR);
            data.writeString(path);
            data.writeInt(ART_PX);
            data.writeInt(ART_PX);
            Parcel reply = transact(TX_ID3_ARTWORK, data);
            try {
                return reply.readInt() != 0 ? Bitmap.CREATOR.createFromParcel(reply) : null;
            } finally {
                reply.recycle();
            }
        } catch (Throwable t) {
            Log.w(TAG, "getID3ArtWork tx35 failed: " + t);
            return null;
        } finally {
            data.recycle();
        }
    }

    private void callVoid(int code) {
        Parcel data = Parcel.obtain();
        try {
            data.writeInterfaceToken(PLAYBACK_DESCRIPTOR);
            transact(code, data).recycle();
        } catch (Throwable t) {
            Log.w(TAG, "tx" + code + " failed: " + t);
        } finally {
            data.recycle();
        }
    }

    private void callSeek(long ms) {
        Parcel data = Parcel.obtain();
        try {
            data.writeInterfaceToken(PLAYBACK_DESCRIPTOR);
            data.writeLong(ms);
            transact(TX_SEEK, data).recycle();
        } catch (Throwable t) {
            Log.w(TAG, "seek tx20 failed: " + t);
        } finally {
            data.recycle();
        }
    }

    private void callIncallVoid(int code) {
        IBinder binder = mIncall;
        if (binder == null || !binder.isBinderAlive()) {
            return;
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(INCALL_DESCRIPTOR);
            binder.transact(code, data, reply, 0);
            reply.readException();
            Diag.data(mContext, "MEDIA.incall", "tx" + code + " ok");
        } catch (Throwable t) {
            Diag.data(mContext, "MEDIA.incall", "tx" + code + " failed: "
                    + t.getClass().getSimpleName());
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private void unregisterIncallLocked() {
        IBinder binder = mIncall;
        Binder listener = mIncallListener;
        mIncall = null;
        if (binder != null && mIncallDeath != null) {
            try {
                binder.unlinkToDeath(mIncallDeath, 0);
            } catch (Throwable ignored) {
            }
        }
        mIncallDeath = null;
        if (binder == null || listener == null || !mIncallRegistered) {
            return;
        }
        mIncallRegistered = false;
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(INCALL_DESCRIPTOR);
            data.writeStrongBinder(listener);
            binder.transact(TX_INCALL_REMOVE_DATA_LISTENER, data, reply, 0);
        } catch (Throwable ignored) {
            // service may already be gone
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private static String nonNull(String s) {
        return s == null ? "" : s.trim();
    }

    private static long parseLong(String raw, long def) {
        if (raw == null) {
            return def;
        }
        try {
            return (long) Double.parseDouble(raw.trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    static String formatTime(long ms) {
        if (ms < 0) {
            return "--:--";
        }
        long total = ms / 1000;
        return String.format(Locale.US, "%d:%02d", total / 60, total % 60);
    }

    private void publish(final Snapshot snapshot) {
        MediaStateHub.update(snapshot.title, snapshot.artist, snapshot.positionMs,
                snapshot.durationMs, snapshot.playing, snapshot.art);
        String diagKey = snapshot.origin + "|" + mCurrentSource + "|"
                + (snapshot.title == null ? "" : snapshot.title) + "|"
                + (snapshot.artist == null ? "" : snapshot.artist) + "|"
                + snapshot.playing + "|" + snapshot.durationMs + "|"
                + (snapshot.art != null);
        if (!diagKey.equals(mLastMediaDiagKey)) {
            mLastMediaDiagKey = diagKey;
            Diag.data(mContext, "MEDIA", "origin=" + snapshot.origin + " src=" + originName(snapshot.origin)
                    + " audioSrc=" + mCurrentSource
                    + " title=" + (snapshot.title == null ? "" : snapshot.title)
                    + " artist=" + (snapshot.artist == null ? "" : snapshot.artist)
                    + " playing=" + snapshot.playing
                    + " pos=" + snapshot.positionMs + "/" + snapshot.durationMs
                    + " art=" + (snapshot.art != null));
        }
        mMain.post(new Runnable() {
            @Override
            public void run() {
                Listener listener = mListener;
                if (mRunning && listener != null) {
                    listener.onMediaSnapshot(snapshot);
                }
            }
        });
    }

    static String originName(int origin) {
        switch (origin) {
            case ORIGIN_WT_MUSIC:
                return "com.wt.music";
            case ORIGIN_BT:
                return "coagent.bluetooth";
            case ORIGIN_RADIO:
                return "coagent.radio";
            case ORIGIN_FACTORY:
                return "coagent.media.base";
            case ORIGIN_SESSION:
                return "session";
            case ORIGIN_INCALL:
                return "incall.music.service";
            case ORIGIN_BROADCAST:
                return "playing.change";
            default:
                return "sim";
        }
    }

    // ------------------------------------------------------------------ API 21+ fallback

    /** Loaded only when {@link com.android.systemui.PlatformSdk} is at least 21. */
    @TargetApi(21)
    private static final class SessionApi {

        private static android.media.session.MediaController active(Context context) {
            try {
                android.media.session.MediaSessionManager msm =
                        (android.media.session.MediaSessionManager) context.getSystemService(
                                Context.MEDIA_SESSION_SERVICE);
                if (msm == null) {
                    return null;
                }
                List<android.media.session.MediaController> list = msm.getActiveSessions(null);
                if (list == null || list.isEmpty()) {
                    return null;
                }
                for (android.media.session.MediaController c : list) {
                    android.media.session.PlaybackState st = c.getPlaybackState();
                    if (st != null && st.getState() == android.media.session.PlaybackState.STATE_PLAYING) {
                        return c;
                    }
                }
                return list.get(0);
            } catch (Throwable t) {
                return null;
            }
        }

        static Snapshot read(Context context) {
            try {
                android.media.session.MediaController c = active(context);
                if (c == null) {
                    return null;
                }
                Snapshot s = new Snapshot();
                s.origin = ORIGIN_SESSION;
                android.media.MediaMetadata md = c.getMetadata();
                if (md != null) {
                    s.title = nonNull(md.getString(android.media.MediaMetadata.METADATA_KEY_TITLE));
                    s.artist = nonNull(md.getString(android.media.MediaMetadata.METADATA_KEY_ARTIST));
                    s.durationMs = Math.max(0,
                            md.getLong(android.media.MediaMetadata.METADATA_KEY_DURATION));
                    s.art = md.getBitmap(android.media.MediaMetadata.METADATA_KEY_ALBUM_ART);
                }
                android.media.session.PlaybackState st = c.getPlaybackState();
                long now = SystemClock.elapsedRealtime();
                if (st != null) {
                    s.playing = st.getState() == android.media.session.PlaybackState.STATE_PLAYING;
                    long pos = st.getPosition();
                    long updated = st.getLastPositionUpdateTime();
                    if (s.playing && updated > 0) {
                        pos += (long) ((now - updated) * st.getPlaybackSpeed());
                    }
                    s.positionMs = Math.max(0, pos);
                }
                s.sampledAt = now;
                return s;
            } catch (Throwable t) {
                return null;
            }
        }

        static void playPause(Context context, boolean playing) {
            try {
                android.media.session.MediaController c = active(context);
                if (c != null) {
                    if (playing) {
                        c.getTransportControls().pause();
                    } else {
                        c.getTransportControls().play();
                    }
                }
            } catch (Throwable ignored) {
                // no-op
            }
        }

        static void skip(Context context, boolean forward) {
            try {
                android.media.session.MediaController c = active(context);
                if (c != null) {
                    if (forward) {
                        c.getTransportControls().skipToNext();
                    } else {
                        c.getTransportControls().skipToPrevious();
                    }
                }
            } catch (Throwable ignored) {
                // no-op
            }
        }

        static void seek(Context context, long ms) {
            try {
                android.media.session.MediaController c = active(context);
                if (c != null) {
                    c.getTransportControls().seekTo(ms);
                }
            } catch (Throwable ignored) {
                // no-op
            }
        }
    }
}
