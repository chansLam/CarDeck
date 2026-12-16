package com.android.systemui.tv;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.AbsListView;
import android.widget.AdapterView;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.android.systemui.perf.CarDeckBgPool;
import com.android.systemui.perf.IdleProcessExitController;
import com.android.systemui.perf.MemoryBudgetMonitor;
import com.android.systemui.ui.CarDeckSettings;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Executor;

/**
 * Minimalist dark-flat Mainland China + HK/MO/TW live IPTV player running in isolated {@code :tv}
 * process. Strictly API 19 compatible with native {@link MediaPlayer} + {@link SurfaceView}
 * hardware decoding, automatic multi-line stream failover, and {@link TvStreamProxy} for modern
 * TLS 1.2/1.3 HTTPS HLS streams on Android 4.4.
 */
public class TvActivity extends Activity implements SurfaceHolder.Callback {

    private static final String TAG = "CarDeck.Tv";
    // API 19 HLS over a slow IPTV CDN (3-9s for the playlist, then a multi-MB segment) can take
    // >15s to reach MEDIA_INFO_PREPARED; too short a timeout switches lines while playback is
    // actually about to start. Fail over only after a genuinely long wait.
    private static final long PLAY_PREPARE_TIMEOUT_MS = 30_000L;
    private static final long OVERLAY_AUTO_HIDE_MS = 4_500L;
    /** Incremental channel pagination size (initial 20, +20 on scroll). */
    public static final int CHANNEL_PAGE_SIZE = 20;

    // Minimalist theater dark-flat palette (zero glass/blur overhead)
    private static final int C_BG              = 0xFF000000;
    private static final int C_PANEL           = 0xFF141619;
    private static final int C_PANEL_ALT       = 0xFF1D2025;
    private static final int C_PRESSED         = 0xFF2B3038;
    private static final int C_DIVIDER         = 0xFF282C34;
    private static final int C_OVERLAY_BAR     = 0xCC111317;
    private static final int C_TEXT_PRIMARY    = 0xFFF2F4F8;
    private static final int C_TEXT_SECONDARY  = 0xFF9AA0A6;
    private static final int C_ACCENT          = 0xFF1A73E8;
    private static final int C_ACCENT_PRESSED  = 0xFF1558B0;
    private static final int C_FAV_STAR        = 0xFFF59E0B;
    private static final int C_LIVE_DOT        = 0xFF22C55E;

    private final Handler mMain = new Handler(Looper.getMainLooper());
    private final Executor mExecutor = CarDeckBgPool.newSerialExecutor();
    private final Executor mProxyExecutor = CarDeckBgPool.newSerialExecutor();
    private IdleProcessExitController mIdleExitController;

    private TvSourceRepository mRepo;
    private TvStreamProxy mProxy;

    // Data state
    private final List<TvM3uParser.Channel> mAllChannels = new ArrayList<TvM3uParser.Channel>();
    private final List<TvM3uParser.Channel> mFilteredChannels = new ArrayList<TvM3uParser.Channel>();
    private int mVisibleChannelCount = CHANNEL_PAGE_SIZE;
    private String mSelectedCategory = TvM3uParser.CAT_ALL;
    private String mSearchQuery = "";
    private TvM3uParser.Channel mCurrentChannel;
    private int mCurrentSourceIndex = 0;
    private volatile int mPlayToken = 0;
    private volatile int mSourceGeneration;
    private boolean mResumed;
    private boolean mMuted = false;
    private boolean mDrawerVisible = true;
    private boolean mSurfaceReady = false;
    private int mVideoWidth = 0;
    private int mVideoHeight = 0;
    private long mCreateUptimeMs = 0L;
    private boolean mFirstListLogged = false;
    private long mPlayStartUptimeMs = 0L;
    private boolean mFirstFrameLoggedForPlay = false;

    // Playback
    private MediaPlayer mPlayer;
    private SurfaceView mSurfaceView;
    private FrameLayout mVideoContainer;

    // Left drawer UI
    private LinearLayout mDrawer;
    private EditText mSearchInput;
    private LinearLayout mCategoryBar;
    private TextView[] mCategoryTabs;
    private ListView mChannelListView;
    private ChannelAdapter mAdapter;
    private TextView mSourceStatusTv;
    private final Runnable mSearchFilterTask = new Runnable() {
        @Override
        public void run() {
            if (!isFinishing()) {
                applyFilterAndRefreshList();
            }
        }
    };

    // Video overlay UI
    private LinearLayout mTopOverlay;
    private LinearLayout mBottomOverlay;
    private TextView mNowPlayingTitle;
    private TextView mNowPlayingMeta;
    private TextView mFavBtn;
    private TextView mLineBtn;
    private TextView mMuteBtn;
    private TextView mDrawerToggleBtn;
    private LinearLayout mCenterStatusBox;
    private ProgressBar mLoadingSpinner;
    private TextView mCenterStatusTv;

    private Dialog mSourceDialog;

    private final Runnable mHideOverlayTask = new Runnable() {
        @Override
        public void run() {
            if (!mDrawerVisible && mCurrentChannel != null && mPlayer != null) {
                setOverlayVisible(false);
            }
        }
    };

    private final Runnable mPrepareTimeoutTask = new Runnable() {
        @Override
        public void run() {
            if (isFinishing() || mCurrentChannel == null) return;
            Log.w(TAG, "Stream prepare timeout for " + mCurrentChannel.name
                    + " source #" + mCurrentSourceIndex);
            tryNextSourceOrReport("线路连接超时");
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        mCreateUptimeMs = SystemClock.uptimeMillis();
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setVolumeControlStream(AudioManager.STREAM_MUSIC);

        mIdleExitController = new IdleProcessExitController(
                this,
                MemoryBudgetMonitor.MODULE_TV,
                new Runnable() {
                    @Override
                    public void run() {
                        releasePlayer();
                        if (!isFinishing()) {
                            finish();
                        }
                    }
                },
                new IdleProcessExitController.ExitGuard() {
                    @Override
                    public boolean canExitNow() {
                        return !isChangingConfigurations();
                    }
                });

        mRepo = new TvSourceRepository(this);
        mProxy = new TvStreamProxy(this);
        // Warm up Conscrypt TLS 1.3/1.2 + bundled CA roots in parallel so first HTTPS stream
        // opens immediately without blocking M3U channel loading.
        mProxyExecutor.execute(new Runnable() {
            @Override
            public void run() {
                mProxy.warmupTls();
            }
        });

        setContentView(buildRootView());
        loadSources(mRepo.getSelectedSourceId(), false);
        MemoryBudgetMonitor.checkAsync(this, MemoryBudgetMonitor.MODULE_TV, 2500L);
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (mIdleExitController != null) {
            mIdleExitController.cancel();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        mResumed = true;
        if (mIdleExitController != null) {
            mIdleExitController.cancel();
        }
        final Context appCtx = getApplicationContext();
        CarDeckBgPool.execute(new Runnable() {
            @Override
            public void run() {
                CarDeckSettings.putInt(appCtx, "cardeck_home_foreground", 0);
            }
        });
        if (mCurrentChannel != null && mPlayer == null && mSurfaceReady) {
            playChannel(mCurrentChannel, mCurrentSourceIndex);
        }
    }

    @Override
    protected void onPause() {
        mResumed = false;
        releasePlayer();
        if (mIdleExitController != null && !isChangingConfigurations()) {
            mIdleExitController.onPause();
        }
        super.onPause();
    }

    @Override
    protected void onStop() {
        releasePlayer();
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        mSourceGeneration++;
        if (mIdleExitController != null) {
            mIdleExitController.cancel();
        }
        mMain.removeCallbacksAndMessages(null);
        releasePlayer();
        if (mSurfaceView != null) {
            try {
                mSurfaceView.getHolder().removeCallback(this);
            } catch (Throwable ignored) {
            }
        }
        if (mSourceDialog != null && mSourceDialog.isShowing()) {
            try {
                mSourceDialog.dismiss();
            } catch (Throwable ignored) {
            }
        }
        if (mProxy != null) {
            mProxy.stop();
        }
        super.onDestroy();
    }

    @Override
    public void onBackPressed() {
        if (mDrawerVisible && mCurrentChannel != null) {
            setDrawerVisible(false);
            return;
        }
        super.onBackPressed();
    }

    // ------------------------------------------------------------------ UI Construction

    private View buildRootView() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.HORIZONTAL);
        root.setBackgroundColor(C_BG);
        root.setFocusable(true);
        root.setFocusableInTouchMode(true);

        // ---- Left Channel Drawer (420px wide, toggleable for full-screen viewing) ----
        mDrawer = buildLeftDrawer();
        root.addView(mDrawer, new LinearLayout.LayoutParams(
                420, ViewGroup.LayoutParams.MATCH_PARENT));

        // ---- Right Video Stage (fills remaining width, 100% when drawer hidden) ----
        FrameLayout stage = buildVideoStage();
        root.addView(stage, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));

        return root;
    }

    private LinearLayout buildLeftDrawer() {
        LinearLayout drawer = new LinearLayout(this);
        drawer.setOrientation(LinearLayout.VERTICAL);
        drawer.setBackgroundColor(C_PANEL);

        // Header: App title + 换源 + 刷新
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(14, 10, 12, 8);

        TextView title = new TextView(this);
        title.setText("电视直播");
        title.setTextColor(C_TEXT_PRIMARY);
        title.setTextSize(TypedValue.COMPLEX_UNIT_PX, 19);
        title.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
        header.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView sourceBtn = makeFlatBtn("换源", 13, C_PANEL_ALT, C_PRESSED, C_TEXT_PRIMARY, 6);
        sourceBtn.setPadding(12, 0, 12, 0);
        sourceBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showSourceDialog();
            }
        });
        header.addView(sourceBtn, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, 32));

        TextView refreshBtn = makeFlatBtn("刷新", 13, C_PANEL_ALT, C_PRESSED, C_TEXT_PRIMARY, 6);
        refreshBtn.setPadding(12, 0, 12, 0);
        refreshBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                loadSources(mRepo.getSelectedSourceId(), true);
            }
        });
        LinearLayout.LayoutParams rfLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, 32);
        rfLp.leftMargin = 6;
        header.addView(refreshBtn, rfLp);

        drawer.addView(header, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // Search box
        mSearchInput = new EditText(this);
        mSearchInput.setHint("搜索频道（如 CCTV、翡翠、凤凰、中天…）");
        mSearchInput.setTextColor(C_TEXT_PRIMARY);
        mSearchInput.setHintTextColor(C_TEXT_SECONDARY);
        mSearchInput.setTextSize(TypedValue.COMPLEX_UNIT_PX, 13);
        mSearchInput.setSingleLine(true);
        mSearchInput.setImeOptions(EditorInfo.IME_ACTION_SEARCH | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        mSearchInput.setPadding(12, 0, 12, 0);
        mSearchInput.setBackgroundDrawable(flatRect(C_PANEL_ALT, 6));
        mSearchInput.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
                mSearchQuery = s == null ? "" : s.toString().trim().toLowerCase(Locale.US);
                mMain.removeCallbacks(mSearchFilterTask);
                mMain.postDelayed(mSearchFilterTask, 150L);
            }

            @Override
            public void afterTextChanged(Editable s) {
            }
        });
        LinearLayout.LayoutParams sLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 34);
        sLp.leftMargin = 12;
        sLp.rightMargin = 12;
        sLp.bottomMargin = 8;
        drawer.addView(mSearchInput, sLp);

        // Category filter row (全部 / 收藏 / 央视 / 卫视 / 港澳台 / 地方 / 综合)
        mCategoryBar = new LinearLayout(this);
        mCategoryBar.setOrientation(LinearLayout.HORIZONTAL);
        mCategoryBar.setPadding(12, 0, 12, 8);
        renderCategoryBar();
        drawer.addView(mCategoryBar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // Thin divider
        View div = new View(this);
        div.setBackgroundColor(C_DIVIDER);
        drawer.addView(div, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1));

        // Virtualized ListView so 1500+ channels scroll at 60fps on API 19 with minimal RAM
        mChannelListView = new ListView(this);
        mChannelListView.setDivider(new ColorDrawable(C_DIVIDER));
        mChannelListView.setDividerHeight(1);
        mChannelListView.setCacheColorHint(C_PANEL);
        mChannelListView.setSelector(new ColorDrawable(C_PRESSED));
        mAdapter = new ChannelAdapter();
        mChannelListView.setAdapter(mAdapter);
        mChannelListView.setOnItemClickListener(new AdapterView.OnItemClickListener() {
            @Override
            public void onItemClick(AdapterView<?> parent, View view, int position, long id) {
                if (position >= 0 && position < mFilteredChannels.size()) {
                    hideKeyboard();
                    playChannel(mFilteredChannels.get(position), 0);
                }
            }
        });
        mChannelListView.setOnScrollListener(new AbsListView.OnScrollListener() {
            @Override
            public void onScrollStateChanged(AbsListView view, int scrollState) {
            }

            @Override
            public void onScroll(AbsListView view, int firstVisibleItem,
                                 int visibleItemCount, int totalItemCount) {
                if (totalItemCount > 0
                        && firstVisibleItem + visibleItemCount >= totalItemCount - 4
                        && mVisibleChannelCount < mFilteredChannels.size()) {
                    mVisibleChannelCount = Math.min(
                            mFilteredChannels.size(), mVisibleChannelCount + CHANNEL_PAGE_SIZE);
                    mAdapter.notifyDataSetChanged();
                }
            }
        });
        drawer.addView(mChannelListView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // Footer status line
        View div2 = new View(this);
        div2.setBackgroundColor(C_DIVIDER);
        drawer.addView(div2, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1));

        mSourceStatusTv = new TextView(this);
        mSourceStatusTv.setText("正在加载频道源…");
        mSourceStatusTv.setTextColor(C_TEXT_SECONDARY);
        mSourceStatusTv.setTextSize(TypedValue.COMPLEX_UNIT_PX, 12);
        mSourceStatusTv.setSingleLine(true);
        mSourceStatusTv.setEllipsize(TextUtils.TruncateAt.END);
        mSourceStatusTv.setPadding(12, 8, 12, 8);
        drawer.addView(mSourceStatusTv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        return drawer;
    }

    private FrameLayout buildVideoStage() {
        FrameLayout stage = new FrameLayout(this);
        stage.setBackgroundColor(C_BG);

        // Centered video surface container; SurfaceView is lazily instantiated only when the user
        // picks a channel so entering TvActivity never allocates video surfaces / MediaPlayer early.
        mVideoContainer = new FrameLayout(this);
        mVideoContainer.setBackgroundColor(C_BG);
        mVideoContainer.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                hideKeyboard();
                toggleOverlay();
            }
        });
        stage.addView(mVideoContainer, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Center loading / error indicator
        mCenterStatusBox = new LinearLayout(this);
        mCenterStatusBox.setOrientation(LinearLayout.VERTICAL);
        mCenterStatusBox.setGravity(Gravity.CENTER);
        mCenterStatusBox.setPadding(28, 18, 28, 18);
        mCenterStatusBox.setBackgroundDrawable(flatRect(0xBB141619, 8));

        mLoadingSpinner = new ProgressBar(this);
        mLoadingSpinner.setVisibility(View.GONE);
        mCenterStatusBox.addView(mLoadingSpinner, new LinearLayout.LayoutParams(42, 42));

        mCenterStatusTv = new TextView(this);
        mCenterStatusTv.setText("请选择左侧频道开始观看");
        mCenterStatusTv.setTextColor(C_TEXT_PRIMARY);
        mCenterStatusTv.setTextSize(TypedValue.COMPLEX_UNIT_PX, 15);
        mCenterStatusTv.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams csLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        csLp.topMargin = 10;
        mCenterStatusBox.addView(mCenterStatusTv, csLp);

        stage.addView(mCenterStatusBox, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));

        // ---- Top Overlay Bar ----
        mTopOverlay = new LinearLayout(this);
        mTopOverlay.setOrientation(LinearLayout.HORIZONTAL);
        mTopOverlay.setGravity(Gravity.CENTER_VERTICAL);
        mTopOverlay.setBackgroundColor(C_OVERLAY_BAR);
        mTopOverlay.setPadding(16, 10, 14, 10);

        View liveDot = new View(this);
        liveDot.setBackgroundDrawable(flatRect(C_LIVE_DOT, 4));
        mTopOverlay.addView(liveDot, new LinearLayout.LayoutParams(8, 8));

        LinearLayout titleCol = new LinearLayout(this);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        mNowPlayingTitle = new TextView(this);
        mNowPlayingTitle.setText("电视直播 · 国内 & 港澳台");
        mNowPlayingTitle.setTextColor(C_TEXT_PRIMARY);
        mNowPlayingTitle.setTextSize(TypedValue.COMPLEX_UNIT_PX, 17);
        mNowPlayingTitle.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
        mNowPlayingTitle.setSingleLine(true);
        mNowPlayingTitle.setEllipsize(TextUtils.TruncateAt.END);
        titleCol.addView(mNowPlayingTitle);

        mNowPlayingMeta = new TextView(this);
        mNowPlayingMeta.setText("免费 M3U 直播源 · 支持多线路自动切换");
        mNowPlayingMeta.setTextColor(C_TEXT_SECONDARY);
        mNowPlayingMeta.setTextSize(TypedValue.COMPLEX_UNIT_PX, 12);
        mNowPlayingMeta.setSingleLine(true);
        mNowPlayingMeta.setEllipsize(TextUtils.TruncateAt.END);
        titleCol.addView(mNowPlayingMeta);

        LinearLayout.LayoutParams tcLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tcLp.leftMargin = 10;
        mTopOverlay.addView(titleCol, tcLp);

        mDrawerToggleBtn = makeFlatBtn("全屏", 13, C_PANEL_ALT, C_PRESSED, C_TEXT_PRIMARY, 6);
        mDrawerToggleBtn.setPadding(14, 0, 14, 0);
        mDrawerToggleBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                setDrawerVisible(!mDrawerVisible);
            }
        });
        mTopOverlay.addView(mDrawerToggleBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, 34));

        TextView exitBtn = makeFlatBtn("退出", 13, C_PANEL_ALT, C_PRESSED, C_TEXT_PRIMARY, 6);
        exitBtn.setPadding(14, 0, 14, 0);
        exitBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                finish();
            }
        });
        LinearLayout.LayoutParams exLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, 34);
        exLp.leftMargin = 8;
        mTopOverlay.addView(exitBtn, exLp);

        stage.addView(mTopOverlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP));

        // ---- Bottom Control Bar ----
        mBottomOverlay = new LinearLayout(this);
        mBottomOverlay.setOrientation(LinearLayout.HORIZONTAL);
        mBottomOverlay.setGravity(Gravity.CENTER_VERTICAL);
        mBottomOverlay.setBackgroundColor(C_OVERLAY_BAR);
        mBottomOverlay.setPadding(14, 10, 14, 10);

        TextView prevBtn = makeFlatBtn("上一台", 13, C_PANEL_ALT, C_PRESSED, C_TEXT_PRIMARY, 6);
        prevBtn.setPadding(14, 0, 14, 0);
        prevBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                stepChannel(-1);
            }
        });
        mBottomOverlay.addView(prevBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, 36));

        TextView nextBtn = makeFlatBtn("下一台", 13, C_PANEL_ALT, C_PRESSED, C_TEXT_PRIMARY, 6);
        nextBtn.setPadding(14, 0, 14, 0);
        nextBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                stepChannel(1);
            }
        });
        mBottomOverlay.addView(nextBtn, btnMargin(8));

        mLineBtn = makeFlatBtn("切换线路", 13, C_ACCENT, C_ACCENT_PRESSED, Color.WHITE, 6);
        mLineBtn.setPadding(14, 0, 14, 0);
        mLineBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                switchNextLine();
            }
        });
        mBottomOverlay.addView(mLineBtn, btnMargin(8));

        TextView reloadBtn = makeFlatBtn("重连", 13, C_PANEL_ALT, C_PRESSED, C_TEXT_PRIMARY, 6);
        reloadBtn.setPadding(14, 0, 14, 0);
        reloadBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (mCurrentChannel != null) {
                    playChannel(mCurrentChannel, mCurrentSourceIndex);
                }
            }
        });
        mBottomOverlay.addView(reloadBtn, btnMargin(8));

        View spacer = new View(this);
        mBottomOverlay.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1f));

        mFavBtn = makeFlatBtn("☆ 收藏", 13, C_PANEL_ALT, C_PRESSED, C_TEXT_PRIMARY, 6);
        mFavBtn.setPadding(14, 0, 14, 0);
        mFavBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                toggleFavoriteCurrent();
            }
        });
        mBottomOverlay.addView(mFavBtn, btnMargin(0));

        mMuteBtn = makeFlatBtn("静音", 13, C_PANEL_ALT, C_PRESSED, C_TEXT_PRIMARY, 6);
        mMuteBtn.setPadding(14, 0, 14, 0);
        mMuteBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                toggleMute();
            }
        });
        mBottomOverlay.addView(mMuteBtn, btnMargin(8));

        stage.addView(mBottomOverlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM));

        return stage;
    }

    private void renderCategoryBar() {
        int n = TvM3uParser.STANDARD_CATEGORIES.length;
        if (mCategoryTabs == null || mCategoryTabs.length != n) {
            mCategoryBar.removeAllViews();
            mCategoryTabs = new TextView[n];
            for (int i = 0; i < n; i++) {
                final String cat = TvM3uParser.STANDARD_CATEGORIES[i];
                TextView tab = makeFlatBtn(cat, 12, C_PANEL_ALT, C_PRESSED, C_TEXT_SECONDARY, 5);
                tab.setPadding(4, 0, 4, 0);
                tab.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        if (cat.equals(mSelectedCategory)) return;
                        mSelectedCategory = cat;
                        renderCategoryBar();
                        applyFilterAndRefreshList();
                    }
                });
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, 28, 1f);
                if (i > 0) lp.leftMargin = 4;
                mCategoryBar.addView(tab, lp);
                mCategoryTabs[i] = tab;
            }
        }
        for (int i = 0; i < n; i++) {
            boolean selected = TvM3uParser.STANDARD_CATEGORIES[i].equals(mSelectedCategory);
            TextView tab = mCategoryTabs[i];
            tab.setTextColor(selected ? Color.WHITE : C_TEXT_SECONDARY);
            tab.setBackgroundDrawable(makeSelectorDrawable(
                    selected ? C_ACCENT : C_PANEL_ALT,
                    selected ? C_ACCENT_PRESSED : C_PRESSED, 5));
        }
    }

    private StateListDrawable makeSelectorDrawable(int normalBg, int pressedBg, int radiusPx) {
        StateListDrawable sld = new StateListDrawable();
        sld.addState(new int[]{android.R.attr.state_pressed}, flatRect(pressedBg, radiusPx));
        sld.addState(new int[]{}, flatRect(normalBg, radiusPx));
        return sld;
    }

    // ------------------------------------------------------------------ Source Loading & Filtering

    private void loadSources(final String sourceId, final boolean forceNetwork) {
        final int generation = ++mSourceGeneration;
        mRepo.setSelectedSourceId(sourceId);
        TvSourceRepository.SourcePreset preset = TvSourceRepository.findPreset(sourceId);
        mSourceStatusTv.setText("正在加载：" + preset.label + "…");
        showCenterStatus(true, "正在加载免费直播源…");

        mExecutor.execute(new Runnable() {
            @Override
            public void run() {
                if (generation != mSourceGeneration) return;
                final TvSourceRepository.LoadResult res = mRepo.fetchChannels(sourceId, forceNetwork);
                mMain.post(new Runnable() {
                    @Override
                    public void run() {
                        if (isFinishing() || generation != mSourceGeneration) return;
                        mAllChannels.clear();
                        mAllChannels.addAll(res.channels);
                        applyFilterAndRefreshList();

                        TvSourceRepository.SourcePreset p = TvSourceRepository.findPreset(sourceId);
                        mSourceStatusTv.setText(p.label + " · 共 " + mAllChannels.size() + " 台"
                                + (res.fromCache ? " (缓存)" : ""));
                        if (!mFirstListLogged && !mAllChannels.isEmpty()) {
                            mFirstListLogged = true;
                            long elapsedMs = Math.max(0L, SystemClock.uptimeMillis() - mCreateUptimeMs);
                            Log.i(TAG, "TV.firstList=" + elapsedMs + " cached=" + res.fromCache
                                    + " count=" + mAllChannels.size());
                        }
                        if (mAllChannels.isEmpty()) {
                            showCenterStatus(false, "未加载到频道，请点击「换源」或「刷新」");
                        } else if (mCurrentChannel == null) {
                            // Lazy playback: do not initialize SurfaceView/MediaPlayer until user clicks a channel
                            showCenterStatus(false, "请选择左侧频道开始观看");
                        }
                        // If we loaded from cache on startup, quietly refresh in background once
                        if (res.refreshNeeded && !mAllChannels.isEmpty()) {
                            refreshSilently(sourceId, generation);
                        }
                    }
                });
            }
        });
    }

    private void refreshSilently(final String sourceId, final int generation) {
        mExecutor.execute(new Runnable() {
            @Override
            public void run() {
                if (generation != mSourceGeneration) return;
                final TvSourceRepository.LoadResult fresh = mRepo.fetchChannels(sourceId, true);
                if (fresh.fromCache || fresh.channels.isEmpty()) return;
                mMain.post(new Runnable() {
                    @Override
                    public void run() {
                        if (isFinishing() || generation != mSourceGeneration) return;
                        mAllChannels.clear();
                        mAllChannels.addAll(fresh.channels);
                        applyFilterAndRefreshList();
                        TvSourceRepository.SourcePreset p = TvSourceRepository.findPreset(sourceId);
                        mSourceStatusTv.setText(p.label + " · 共 " + mAllChannels.size() + " 台");
                    }
                });
            }
        });
    }

    private void applyFilterAndRefreshList() {
        long t0 = SystemClock.uptimeMillis();
        mFilteredChannels.clear();
        boolean checkFav = TvM3uParser.CAT_FAV.equals(mSelectedCategory);
        boolean checkCat = !checkFav && !TvM3uParser.CAT_ALL.equals(mSelectedCategory);
        boolean hasQuery = !mSearchQuery.isEmpty();
        for (int i = 0, size = mAllChannels.size(); i < size; i++) {
            TvM3uParser.Channel ch = mAllChannels.get(i);
            if (checkFav) {
                if (!mRepo.isFavorite(ch.name)) continue;
            } else if (checkCat) {
                if (!mSelectedCategory.equals(ch.category)) continue;
            }
            if (hasQuery && !ch.searchKey.contains(mSearchQuery)) {
                continue;
            }
            mFilteredChannels.add(ch);
        }
        mVisibleChannelCount = Math.min(mFilteredChannels.size(), CHANNEL_PAGE_SIZE);
        mAdapter.notifyDataSetChanged();
        if (mAllChannels.size() > 50) {
            Log.i(TAG, "PERF.tv.filter=" + (SystemClock.uptimeMillis() - t0)
                    + "ms in=" + mAllChannels.size() + " out=" + mFilteredChannels.size());
        }
    }

    /** Computes visible paginated count for a total channel count (pure helper for unit tests). */
    static int computePaginatedCount(int total, int currentLimit) {
        if (total <= 0) return 0;
        int limit = Math.max(CHANNEL_PAGE_SIZE, currentLimit);
        return Math.min(total, limit);
    }

    /** Lazily instantiates the SurfaceView only when the user actually initiates playback. */
    private void ensureSurfaceView() {
        if (mSurfaceView != null || mVideoContainer == null) return;
        mSurfaceView = new SurfaceView(this);
        mSurfaceView.getHolder().addCallback(this);
        mVideoContainer.addView(mSurfaceView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER));
    }

    /** Exposed for unit tests to verify lazy SurfaceView / MediaPlayer initialization. */
    boolean isSurfaceInitializedForTest() {
        return mSurfaceView != null;
    }

    boolean isPlayerInitializedForTest() {
        return mPlayer != null;
    }

    int getAdapterCountForTest() {
        return mAdapter != null ? mAdapter.getCount() : 0;
    }

    void loadMoreChannelsForTest() {
        if (mVisibleChannelCount < mFilteredChannels.size()) {
            mVisibleChannelCount = Math.min(
                    mFilteredChannels.size(), mVisibleChannelCount + CHANNEL_PAGE_SIZE);
            if (mAdapter != null) mAdapter.notifyDataSetChanged();
        }
    }

    void setChannelsForTest(List<TvM3uParser.Channel> channels) {
        mAllChannels.clear();
        if (channels != null) mAllChannels.addAll(channels);
        applyFilterAndRefreshList();
    }

    // ------------------------------------------------------------------ Playback Engine

    private void playChannel(TvM3uParser.Channel ch, int sourceIndex) {
        if (ch == null || ch.sources.isEmpty()) return;
        ensureSurfaceView();
        mCurrentChannel = ch;
        mCurrentSourceIndex = Math.max(0, Math.min(sourceIndex, ch.sources.size() - 1));
        releasePlayer();
        mPlayStartUptimeMs = SystemClock.uptimeMillis();
        mFirstFrameLoggedForPlay = false;
        final int token = mPlayToken;

        updateNowPlayingUi();
        mAdapter.notifyDataSetChanged();
        showCenterStatus(true, "正在缓冲 " + ch.name
                + "（线路 " + (mCurrentSourceIndex + 1) + "/" + ch.sources.size() + "）…");

        if (!mResumed || !mSurfaceReady) return;
        final TvM3uParser.StreamSource src = ch.sources.get(mCurrentSourceIndex);

        // Prepare proxy URL on dedicated executor (so channel list refresh never stalls playback)
        mProxyExecutor.execute(new Runnable() {
            @Override
            public void run() {
                if (token != mPlayToken) return;
                final String playableUrl = mProxy.wrapUrl(src.url, src.userAgent, src.referer);
                mMain.post(new Runnable() {
                    @Override
                    public void run() {
                        if (!mResumed || isFinishing() || token != mPlayToken || !mSurfaceReady) return;
                        startMediaPlayer(playableUrl, token);
                    }
                });
            }
        });
    }

    private void startMediaPlayer(String playableUrl, final int token) {
        try {
            final MediaPlayer mp = new MediaPlayer();
            mPlayer = mp;
            mp.setAudioStreamType(AudioManager.STREAM_MUSIC);
            mp.setDisplay(mSurfaceView.getHolder());
            mp.setScreenOnWhilePlaying(true);
            float vol = mMuted ? 0f : 1f;
            mp.setVolume(vol, vol);

            mp.setOnPreparedListener(new MediaPlayer.OnPreparedListener() {
                @Override
                public void onPrepared(MediaPlayer mediaPlayer) {
                    if (token != mPlayToken || mediaPlayer != mPlayer) return;
                    mMain.removeCallbacks(mPrepareTimeoutTask);
                    hideCenterStatus();
                    mVideoWidth = mediaPlayer.getVideoWidth();
                    mVideoHeight = mediaPlayer.getVideoHeight();
                    updateSurfaceAspectRatio();
                    mediaPlayer.start();
                    logFirstFrameIfNeeded("prepared");
                    scheduleOverlayHide();
                }
            });

            mp.setOnVideoSizeChangedListener(new MediaPlayer.OnVideoSizeChangedListener() {
                @Override
                public void onVideoSizeChanged(MediaPlayer mediaPlayer, int width, int height) {
                    if (token != mPlayToken || mediaPlayer != mPlayer) return;
                    if (width > 0 && height > 0) {
                        mVideoWidth = width;
                        mVideoHeight = height;
                        updateSurfaceAspectRatio();
                    }
                }
            });

            mp.setOnInfoListener(new MediaPlayer.OnInfoListener() {
                @Override
                public boolean onInfo(MediaPlayer mediaPlayer, int what, int extra) {
                    if (token != mPlayToken) return false;
                    if (what == MediaPlayer.MEDIA_INFO_BUFFERING_START) {
                        showCenterStatus(true, "正在缓冲…");
                    } else if (what == MediaPlayer.MEDIA_INFO_BUFFERING_END
                            || what == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) {
                        if (what == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) {
                            logFirstFrameIfNeeded("rendering_start");
                        }
                        hideCenterStatus();
                    }
                    return false;
                }
            });

            mp.setOnErrorListener(new MediaPlayer.OnErrorListener() {
                @Override
                public boolean onError(MediaPlayer mediaPlayer, int what, int extra) {
                    if (token != mPlayToken) return true;
                    mMain.removeCallbacks(mPrepareTimeoutTask);
                    Log.w(TAG, "MediaPlayer error what=" + what + " extra=" + extra);
                    tryNextSourceOrReport("线路播放失败 (" + what + ")");
                    return true;
                }
            });

            mp.setDataSource(this, Uri.parse(playableUrl));
            mp.prepareAsync();
            mMain.removeCallbacks(mPrepareTimeoutTask);
            mMain.postDelayed(mPrepareTimeoutTask, PLAY_PREPARE_TIMEOUT_MS);
        } catch (Throwable t) {
            Log.w(TAG, "startMediaPlayer failed: " + t.getClass().getSimpleName());
            tryNextSourceOrReport("无法打开视频流");
        }
    }

    private void logFirstFrameIfNeeded(String stage) {
        if (mFirstFrameLoggedForPlay) return;
        mFirstFrameLoggedForPlay = true;
        long elapsedMs = mPlayStartUptimeMs > 0L
                ? Math.max(0L, SystemClock.uptimeMillis() - mPlayStartUptimeMs) : 0L;
        String chName = mCurrentChannel != null ? mCurrentChannel.name : "";
        Log.i(TAG, "TV.firstFrame=" + elapsedMs + " stage=" + stage + " channel=" + chName);
    }

    private void tryNextSourceOrReport(String reason) {
        releasePlayer();
        if (mCurrentChannel == null) return;
        int nextIdx = mCurrentSourceIndex + 1;
        if (nextIdx < mCurrentChannel.sources.size()) {
            showCenterStatus(true, reason + "，自动切换线路 "
                    + (nextIdx + 1) + "/" + mCurrentChannel.sources.size() + "…");
            playChannel(mCurrentChannel, nextIdx);
        } else {
            showCenterStatus(false, mCurrentChannel.name + " 当前线路均不可用\n可点击「换源」或切换其他频道");
        }
    }

    private void releasePlayer() {
        mPlayToken++;
        mMain.removeCallbacks(mPrepareTimeoutTask);
        MediaPlayer mp = mPlayer;
        mPlayer = null;
        if (mp != null) {
            try {
                try {
                    mp.setOnPreparedListener(null);
                    mp.setOnErrorListener(null);
                    mp.setOnInfoListener(null);
                    mp.setOnVideoSizeChangedListener(null);
                } catch (Throwable ignored) {
                }
                try {
                    if (mp.isPlaying()) {
                        mp.stop();
                    }
                } catch (Throwable ignored) {
                }
                try {
                    mp.reset();
                } catch (Throwable ignored) {
                }
            } finally {
                try {
                    mp.release();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private void updateSurfaceAspectRatio() {
        if (mSurfaceView == null || mVideoContainer == null) return;
        int cw = mVideoContainer.getWidth();
        int ch = mVideoContainer.getHeight();
        if (cw <= 0 || ch <= 0 || mVideoWidth <= 0 || mVideoHeight <= 0) return;

        float videoRatio = (float) mVideoWidth / (float) mVideoHeight;
        float boxRatio = (float) cw / (float) ch;
        int targetW = cw;
        int targetH = ch;
        if (videoRatio > boxRatio) {
            targetH = Math.round(cw / videoRatio);
        } else {
            targetW = Math.round(ch * videoRatio);
        }
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(targetW, targetH, Gravity.CENTER);
        mSurfaceView.setLayoutParams(lp);
    }

    // ------------------------------------------------------------------ SurfaceHolder.Callback

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        mSurfaceReady = true;
        if (mResumed && mCurrentChannel != null && mPlayer == null) {
            playChannel(mCurrentChannel, mCurrentSourceIndex);
        }
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        updateSurfaceAspectRatio();
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        mSurfaceReady = false;
        releasePlayer();
    }

    // ------------------------------------------------------------------ Controls

    private void stepChannel(int delta) {
        if (mFilteredChannels.isEmpty()) return;
        int idx = mCurrentChannel != null ? mFilteredChannels.indexOf(mCurrentChannel) : -1;
        int next = idx < 0 ? 0 : (idx + delta + mFilteredChannels.size()) % mFilteredChannels.size();
        if (next >= mVisibleChannelCount) {
            mVisibleChannelCount = Math.min(mFilteredChannels.size(), next + 1);
            if (mAdapter != null) {
                mAdapter.notifyDataSetChanged();
            }
        }
        playChannel(mFilteredChannels.get(next), 0);
        mChannelListView.smoothScrollToPosition(next);
    }

    private void switchNextLine() {
        if (mCurrentChannel == null || mCurrentChannel.sources.size() <= 1) {
            Toast.makeText(this, "当前频道仅有一条线路", Toast.LENGTH_SHORT).show();
            return;
        }
        int next = (mCurrentSourceIndex + 1) % mCurrentChannel.sources.size();
        playChannel(mCurrentChannel, next);
    }

    private void toggleFavoriteCurrent() {
        if (mCurrentChannel == null) return;
        boolean added = mRepo.toggleFavorite(mCurrentChannel.name);
        updateNowPlayingUi();
        if (TvM3uParser.CAT_FAV.equals(mSelectedCategory)) {
            applyFilterAndRefreshList();
        } else {
            mAdapter.notifyDataSetChanged();
        }
        Toast.makeText(this, added ? "已收藏：" + mCurrentChannel.name : "已取消收藏",
                Toast.LENGTH_SHORT).show();
    }

    private void toggleMute() {
        mMuted = !mMuted;
        if (mPlayer != null) {
            float v = mMuted ? 0f : 1f;
            try {
                mPlayer.setVolume(v, v);
            } catch (Throwable ignored) {
            }
        }
        mMuteBtn.setText(mMuted ? "取消静音" : "静音");
    }

    private void setDrawerVisible(boolean visible) {
        mDrawerVisible = visible;
        mDrawer.setVisibility(visible ? View.VISIBLE : View.GONE);
        mDrawerToggleBtn.setText(visible ? "全屏" : "频道列表");
        mVideoContainer.post(new Runnable() {
            @Override
            public void run() {
                updateSurfaceAspectRatio();
            }
        });
        if (visible) {
            setOverlayVisible(true);
            mMain.removeCallbacks(mHideOverlayTask);
        } else {
            scheduleOverlayHide();
        }
    }

    private void toggleOverlay() {
        boolean show = mTopOverlay.getVisibility() != View.VISIBLE;
        setOverlayVisible(show);
        if (show) {
            scheduleOverlayHide();
        }
    }

    private void setOverlayVisible(boolean visible) {
        int v = visible ? View.VISIBLE : View.GONE;
        mTopOverlay.setVisibility(v);
        mBottomOverlay.setVisibility(v);
    }

    private void scheduleOverlayHide() {
        mMain.removeCallbacks(mHideOverlayTask);
        if (!mDrawerVisible) {
            mMain.postDelayed(mHideOverlayTask, OVERLAY_AUTO_HIDE_MS);
        }
    }

    private void updateNowPlayingUi() {
        if (mCurrentChannel == null) return;
        mNowPlayingTitle.setText(mCurrentChannel.name);
        TvM3uParser.StreamSource src = mCurrentSourceIndex < mCurrentChannel.sources.size()
                ? mCurrentChannel.sources.get(mCurrentSourceIndex) : null;
        boolean isHttps = src != null && src.url.toLowerCase(Locale.US).startsWith("https://");
        String protoTag = isHttps ? " · TLS 代理" : "";
        mNowPlayingMeta.setText(mCurrentChannel.category
                + " · 线路 " + (mCurrentSourceIndex + 1) + "/" + mCurrentChannel.sources.size()
                + protoTag);
        mLineBtn.setText("线路 " + (mCurrentSourceIndex + 1) + "/" + mCurrentChannel.sources.size());
        boolean fav = mRepo.isFavorite(mCurrentChannel.name);
        mFavBtn.setText(fav ? "★ 已收藏" : "☆ 收藏");
        mFavBtn.setTextColor(fav ? C_FAV_STAR : C_TEXT_PRIMARY);
    }

    private void showCenterStatus(boolean spinning, String text) {
        mCenterStatusBox.setVisibility(View.VISIBLE);
        mLoadingSpinner.setVisibility(spinning ? View.VISIBLE : View.GONE);
        mCenterStatusTv.setText(text);
    }

    private void hideCenterStatus() {
        mCenterStatusBox.setVisibility(View.GONE);
    }

    // ------------------------------------------------------------------ Source Picker Dialog

    private void showSourceDialog() {
        if (mSourceDialog != null && mSourceDialog.isShowing()) {
            mSourceDialog.dismiss();
        }
        final Dialog dialog = new Dialog(this);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        if (dialog.getWindow() != null) {
            dialog.getWindow().setBackgroundDrawable(new ColorDrawable(0x00000000));
            dialog.getWindow().setSoftInputMode(
                    WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                            | WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN);
        }

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(24, 18, 24, 18);
        box.setBackgroundDrawable(flatBorderedRect(0xFF141619, C_DIVIDER, 10));

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = new TextView(this);
        title.setText("选择免费 M3U 直播源");
        title.setTextColor(C_TEXT_PRIMARY);
        title.setTextSize(TypedValue.COMPLEX_UNIT_PX, 18);
        title.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
        header.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView closeBtn = makeFlatBtn("关闭", 13, C_ACCENT, C_ACCENT_PRESSED, Color.WHITE, 6);
        closeBtn.setPadding(16, 0, 16, 0);
        closeBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
            }
        });
        header.addView(closeBtn, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, 34));
        box.addView(header, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        ScrollView sv = new ScrollView(this);
        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        String activeId = mRepo.getSelectedSourceId();

        final EditText customInput = new EditText(this);
        customInput.setHint("自定义 M3U / M3U8 / TXT 地址（https://...）");
        customInput.setText(mRepo.getCustomUrl());
        customInput.setTextColor(C_TEXT_PRIMARY);
        customInput.setHintTextColor(C_TEXT_SECONDARY);
        customInput.setTextSize(TypedValue.COMPLEX_UNIT_PX, 14);
        customInput.setSingleLine(true);
        customInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        customInput.setImeOptions(EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        customInput.setPadding(12, 0, 12, 0);
        customInput.setBackgroundDrawable(flatRect(C_PANEL_ALT, 6));

        for (final TvSourceRepository.SourcePreset preset : TvSourceRepository.PRESETS) {
            if (TvSourceRepository.SOURCE_CUSTOM.equals(preset.id)) continue;
            boolean sel = preset.id.equals(activeId);
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(14, 12, 14, 12);
            row.setBackgroundDrawable(flatSelector(
                    sel ? 0xFF1E2D45 : C_PANEL_ALT,
                    C_PRESSED,
                    sel ? C_ACCENT : C_DIVIDER, 8));
            row.setClickable(true);
            row.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    dialog.dismiss();
                    mCurrentChannel = null;
                    loadSources(preset.id, true);
                }
            });

            LinearLayout col = new LinearLayout(this);
            col.setOrientation(LinearLayout.VERTICAL);
            TextView nameTv = new TextView(this);
            nameTv.setText(preset.label + (sel ? "（当前）" : ""));
            nameTv.setTextColor(sel ? Color.WHITE : C_TEXT_PRIMARY);
            nameTv.setTextSize(TypedValue.COMPLEX_UNIT_PX, 15);
            nameTv.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
            col.addView(nameTv);

            TextView descTv = new TextView(this);
            descTv.setText(preset.description);
            descTv.setTextColor(C_TEXT_SECONDARY);
            descTv.setTextSize(TypedValue.COMPLEX_UNIT_PX, 12);
            descTv.setPadding(0, 3, 0, 0);
            col.addView(descTv);

            row.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            rLp.topMargin = 10;
            list.addView(row, rLp);
        }

        // Custom M3U URL row
        LinearLayout customRow = new LinearLayout(this);
        customRow.setOrientation(LinearLayout.HORIZONTAL);
        customRow.setGravity(Gravity.CENTER_VERTICAL);
        customRow.addView(customInput, new LinearLayout.LayoutParams(0, 38, 1f));

        TextView useCustomBtn = makeFlatBtn("加载自定义源", 13, C_ACCENT, C_ACCENT_PRESSED, Color.WHITE, 6);
        useCustomBtn.setPadding(14, 0, 14, 0);
        useCustomBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                String u = customInput.getText().toString().trim();
                if (!TvM3uParser.isPlayableIpv4HttpUrl(u)) {
                    Toast.makeText(TvActivity.this, "请输入有效的 http/https 订阅地址", Toast.LENGTH_SHORT).show();
                    return;
                }
                mRepo.setCustomUrl(u);
                dialog.dismiss();
                mCurrentChannel = null;
                loadSources(TvSourceRepository.SOURCE_CUSTOM, true);
            }
        });
        LinearLayout.LayoutParams uLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, 38);
        uLp.leftMargin = 8;
        customRow.addView(useCustomBtn, uLp);

        LinearLayout.LayoutParams crLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        crLp.topMargin = 14;
        list.addView(customRow, crLp);

        sv.addView(list, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams svLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        svLp.topMargin = 6;
        box.addView(sv, svLp);

        FrameLayout host = new FrameLayout(this);
        host.setPadding(0, 24, 0, 24);
        host.addView(box, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        dialog.setContentView(host);
        if (dialog.getWindow() != null) {
            dialog.getWindow().setLayout(960, ViewGroup.LayoutParams.MATCH_PARENT);
        }
        mSourceDialog = dialog;
        dialog.show();
    }

    // ------------------------------------------------------------------ ListView Adapter

    private final class ChannelAdapter extends BaseAdapter {
        @Override
        public int getCount() {
            return computePaginatedCount(mFilteredChannels.size(), mVisibleChannelCount);
        }

        @Override
        public TvM3uParser.Channel getItem(int position) {
            return mFilteredChannels.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            RowHolder h;
            if (convertView == null) {
                LinearLayout row = new LinearLayout(TvActivity.this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(14, 11, 12, 11);

                TextView idxTv = new TextView(TvActivity.this);
                idxTv.setTextSize(TypedValue.COMPLEX_UNIT_PX, 12);
                idxTv.setGravity(Gravity.CENTER);
                row.addView(idxTv, new LinearLayout.LayoutParams(34, ViewGroup.LayoutParams.WRAP_CONTENT));

                LinearLayout col = new LinearLayout(TvActivity.this);
                col.setOrientation(LinearLayout.VERTICAL);

                TextView nameTv = new TextView(TvActivity.this);
                nameTv.setTextSize(TypedValue.COMPLEX_UNIT_PX, 15);
                nameTv.setSingleLine(true);
                nameTv.setEllipsize(TextUtils.TruncateAt.END);
                col.addView(nameTv);

                TextView metaTv = new TextView(TvActivity.this);
                metaTv.setTextSize(TypedValue.COMPLEX_UNIT_PX, 11);
                metaTv.setSingleLine(true);
                metaTv.setEllipsize(TextUtils.TruncateAt.END);
                col.addView(metaTv);

                LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                cLp.leftMargin = 8;
                row.addView(col, cLp);

                TextView badgeTv = new TextView(TvActivity.this);
                badgeTv.setTextSize(TypedValue.COMPLEX_UNIT_PX, 11);
                badgeTv.setPadding(6, 2, 6, 2);
                row.addView(badgeTv, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

                h = new RowHolder(row, idxTv, nameTv, metaTv, badgeTv);
                row.setTag(h);
                convertView = row;
            } else {
                h = (RowHolder) convertView.getTag();
            }

            TvM3uParser.Channel ch = mFilteredChannels.get(position);
            boolean active = (mCurrentChannel != null && ch.name.equals(mCurrentChannel.name));
            boolean fav = mRepo.isFavorite(ch.name);

            h.root.setBackgroundColor(active ? 0xFF1E2D45 : C_PANEL);
            h.idxTv.setText(String.valueOf(position + 1));
            h.idxTv.setTextColor(active ? C_ACCENT : C_TEXT_SECONDARY);
            h.nameTv.setText((fav ? "★ " : "") + ch.name);
            h.nameTv.setTextColor(active ? Color.WHITE : C_TEXT_PRIMARY);
            h.nameTv.setTypeface(Typeface.create(Typeface.DEFAULT, active ? Typeface.BOLD : Typeface.NORMAL));
            h.metaTv.setText(ch.category + " · " + ch.sources.size() + " 条线路");
            h.metaTv.setTextColor(active ? 0xFF93C5FD : C_TEXT_SECONDARY);

            if (active) {
                h.badgeTv.setText("播放中");
                h.badgeTv.setTextColor(Color.WHITE);
                h.badgeTv.setBackgroundDrawable(flatRect(C_ACCENT, 4));
                h.badgeTv.setVisibility(View.VISIBLE);
            } else {
                h.badgeTv.setVisibility(View.GONE);
            }
            return convertView;
        }
    }

    private static final class RowHolder {
        final LinearLayout root;
        final TextView idxTv;
        final TextView nameTv;
        final TextView metaTv;
        final TextView badgeTv;

        RowHolder(LinearLayout root, TextView idxTv, TextView nameTv, TextView metaTv, TextView badgeTv) {
            this.root = root;
            this.idxTv = idxTv;
            this.nameTv = nameTv;
            this.metaTv = metaTv;
            this.badgeTv = badgeTv;
        }
    }

    // ------------------------------------------------------------------ Helpers

    private TextView makeFlatBtn(String text, int sizePx, int bg, int pressedBg,
                                 int textColor, int radiusPx) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(textColor);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_PX, sizePx);
        tv.setGravity(Gravity.CENTER);
        tv.setSingleLine(true);
        tv.setBackgroundDrawable(flatSelector(bg, pressedBg, 0, radiusPx));
        tv.setClickable(true);
        return tv;
    }

    private static LinearLayout.LayoutParams btnMargin(int leftPx) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, 36);
        lp.leftMargin = leftPx;
        return lp;
    }

    private static Drawable flatRect(int color, int radiusPx) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(radiusPx);
        return d;
    }

    private static Drawable flatBorderedRect(int color, int strokeColor, int radiusPx) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(radiusPx);
        if (strokeColor != 0) d.setStroke(1, strokeColor);
        return d;
    }

    private static Drawable flatSelector(int normalBg, int pressedBg, int strokeColor, int radiusPx) {
        StateListDrawable sld = new StateListDrawable();
        sld.addState(new int[]{android.R.attr.state_pressed},
                flatBorderedRect(pressedBg, strokeColor, radiusPx));
        sld.addState(new int[0], flatBorderedRect(normalBg, strokeColor, radiusPx));
        return sld;
    }

    private void hideKeyboard() {
        try {
            View focused = getCurrentFocus();
            if (focused != null) {
                focused.clearFocus();
                InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
                if (imm != null) {
                    imm.hideSoftInputFromWindow(focused.getWindowToken(), 0);
                }
            }
        } catch (Throwable ignored) {
        }
    }
}
