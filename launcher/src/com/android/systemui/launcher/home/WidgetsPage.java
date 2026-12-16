package com.android.systemui.launcher.home;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.SurfaceTexture;
import android.graphics.drawable.GradientDrawable;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.Locale;

import com.android.systemui.car.CarApp;
import com.android.systemui.R;
import com.android.systemui.car.CarAppLauncher;
import com.android.systemui.car.CarPackages;
import com.android.systemui.car.CarApps;
import com.android.systemui.ui.CarDeckTheme;
import com.android.systemui.ui.GlassSurface;
import com.android.systemui.ui.HomeMetrics;

/**
 * Desktop widgets: TPMS and weather above AC, media and phone, beside the navigation card.
 */
public final class WidgetsPage extends ViewGroup {

    private static final int CARD_FILL = 0x1FFFFFFF;
    private static final int CARD_STROKE = 0x40FFFFFF;
    private static final int TEXT_PRIMARY = Color.WHITE;
    /** 胎压正常态固定用纯白，刻意不跟主题的 textPrimary 走。 */
    private static final int TIRE_NORMAL_COLOR = 0xFFFFFFFF;
    private static final int TEXT_SECONDARY = 0xB3E6EDF5;
    private static final int TEXT_MUTED = 0x99E6EDF5;
    private static final int BUTTON_BLUE = 0x665C93CF;
    private static final int DOT_OFF = 0x55FFFFFF;
    private static final String TAG_TEXT_PRIMARY = "cardeck_text_primary";
    private static final String TAG_TEXT_SECONDARY = "cardeck_text_secondary";
    private static final String TAG_TEXT_MUTED = "cardeck_text_muted";
    private static final String TAG_DIVIDER = "cardeck_divider";

    private CarDeckTheme.Palette mPalette;
    private final DesktopView.StartupTiming mStartupTiming;
    private boolean mFontPhaseLogged;

    private static final int TIRE = 0;
    private static final int WEATHER = 1;
    private static final int NAV = 2;
    private static final int AC = 3;
    private static final int MEDIA = 4;
    private static final int PHONE = 5;
    private static final int COUNT = 6;

    /** Reference proportions within the left panel, with a 20 px gap between rows. */
    private static final int[] mX = {80, 675, 1106, 80, 421, 762};
    private static final int[] mY = {60, 60, 60, 422, 422, 422};
    private static final int[] mW = {575, 404, 734, 317, 317, 317};
    private static final int[] mH = {342, 342, 632, 270, 270, 270};

    /** Indicator strip reserved below the cards. */
    static final int BOTTOM_STRIP = 28;
    private static final int DESIGN_PAGE_HEIGHT = 720;

    private final View[] mCards = new View[COUNT];

    // 胎压卡：线框轿车 + 四轮读数（索引同 CarOutlineView.WHEEL_*）+ 续航 / 里程。
    private CarOutlineView mCar;
    private final TextView[] mWheelValue = new TextView[CarOutlineView.WHEEL_COUNT];
    private final TextView[] mWheelUnit = new TextView[CarOutlineView.WHEEL_COUNT];
    private final View[] mWheelBlock = new View[CarOutlineView.WHEEL_COUNT];
    private static final String[] WHEEL_NAMES = {"前左", "前右", "后左", "后右"};
    private TextView mRangeValue;
    private TextView mOdoValue;
    private TireSignalSource mTireSource;
    private TireSignalSource.Snapshot mTireSnapshot;
    private int[] mTireOverride;

    // 天气卡：大号温度 / 「天气 · 城市」/ 详情 / 底栏来源时效。数据见 WeatherSource。
    private TextView mWeatherCity;
    private TextView mWeatherTemp;
    private WeatherIconView mWeatherIcon;
    private TextView mWeatherCondition;
    private TextView mWeatherHumidity;
    private TextView mWeatherWind;
    private TextView mWeatherAqi;
    private WeatherSource mWeatherSource;

    // 空调卡：− / 主驾温度 / +，副行「车内 · 自动」，底栏风量圆点 + 出风模式。数据见 AcSource。
    private GlyphView mAcMinus;
    private GlyphView mAcPlus;
    private TextView mAcTemp;
    private TextView mAcSub;
    private TextView mAcFan;
    private FanSpeedBars mAcFanBars;
    private ImageView mAcModeIcon;
    private ImageView mAcCircleIcon;
    private AcSource mAcSource;
    private AcSource.Snapshot mAcSnapshot;

    // 媒体卡：应用标识、歌曲信息与封面、进度条和播放控制。数据见 MediaSource。
    private ImageView mMediaAppIcon;
    private TextView mMediaAppName;
    private ImageView mMediaCover;
    private TextView mMediaTitle;
    private TextView mMediaArtist;
    private SeekView mMediaBar;
    private GlyphView mMediaFavorite;
    private GlyphView mMediaPrev;
    private GlyphView mMediaPlay;
    private GlyphView mMediaNext;
    private GlyphView mMediaQueue;
    private MediaSource mMediaSource;
    private MediaSource.Snapshot mMediaSnapshot;
    /** Package the user picked in the desktop tab ("" = keep the factory arbitration). */
    private String mMediaAppPkg = "";
    private String mMediaAppLabel = "";
    private android.graphics.drawable.Drawable mMediaAppDrawable;
    private String mMediaAppLoadedPkg = "";
    /** Dynamically resolved third-party player identity when in "跟随系统" mode. */
    private String mDynamicMediaPkg = "";
    private String mDynamicMediaLabel = "";
    private android.graphics.drawable.Drawable mDynamicMediaDrawable;
    /** Currently active third-party state shown on the card (empty pkg when OEM channel is shown). */
    private String mActiveThirdPartyPkg = "";
    private boolean mActiveThirdPartyShowing;
    private com.android.systemui.media.MediaNoticeHub.State mActiveThirdPartyState;
    /** Tracks whichever channel last actively played so Pause → Resume stays on that player. */
    static final int LAST_ACTIVE_NONE = 0;
    static final int LAST_ACTIVE_OEM = 1;
    static final int LAST_ACTIVE_THIRD_PARTY = 2;
    private int mLastActiveMediaKind = LAST_ACTIVE_NONE;
    private String mLastActiveThirdPartyPkg = "";
    private boolean mMediaShownPlaying;
    private boolean mHasOptimisticPlay;
    private boolean mOptimisticPlaying;
    private long mOptimisticUntilMs;
    private static final long OPTIMISTIC_PLAY_HOLD_MS = 2200L;
    static final String OEM_MUSIC_PKG = "com.wt.music";
    private Runnable mApplyNoticeRunnable;
    private Runnable mNoticeRunnable;
    private final Runnable mReconcileMediaPlay = new Runnable() {
        @Override
        public void run() {
            if (mAttached && !mQuietWhileSwiping) {
                applyMedia(mMediaSnapshot);
            }
        }
    };
    private android.content.BroadcastReceiver mMediaAppReceiver;
    private android.content.BroadcastReceiver mMediaControlReceiver;
    private android.media.AudioManager mAudioManager;
    private int mShownAppIconRes = Integer.MIN_VALUE;
    private android.graphics.drawable.Drawable mShownAppIconDrawable;
    private String mLastSyncedMediaSig = "";
    private Bitmap mShownArt;
    private int mShownFallbackIcon = Integer.MIN_VALUE;
    private String mAcSubShown;
    private int mAcModeIconRes = Integer.MIN_VALUE;
    private int mAcModeTint = Integer.MIN_VALUE;
    private int mAcCircleIconRes = Integer.MIN_VALUE;
    private boolean mAcFanCleared;
    /**
     * Staggered widget data-source startup delays so Frame 1 paints the desktop with zero
     * background thread/Binder/network contention. NavSource runs on its own background thread
     * and only needs Frame 1 to finish before binding/attaching the nav card.
     */
    private static final long LOCAL_SOURCES_DELAY_MS = 350L;
    private static final long WEATHER_SOURCE_DELAY_MS = 1200L;
    private static final long NAV_SOURCE_DELAY_MS = 150L;

    private final boolean mPreviewMode;
    private boolean mAttached;
    private boolean mDesktopFramePainted;
    private boolean mPaused;
    private boolean mLocalSourcesStarted;
    private boolean mWeatherSourceStarted;
    private boolean mNavSourceStarted;
    private final Runnable mStartLocalSources = new Runnable() {
        @Override
        public void run() {
            if (mAttached) {
                startLocalSources();
            }
        }
    };
    private final Runnable mStartWeatherSource = new Runnable() {
        @Override
        public void run() {
            if (mAttached) {
                startWeatherSource();
            }
        }
    };
    private final Runnable mStartNavSource = new Runnable() {
        @Override
        public void run() {
            if (mAttached) {
                startNavSource();
            }
        }
    };
    private long mDescribedSecond = -1;
    private long mDescribedDuration = -1;
    private final Runnable mMediaTicker = new Runnable() {
        @Override
        public void run() {
            tickMedia();
        }
    };

    /** True while a page swipe is in flight: card tickers stand down so their redraw cannot
     * land on the first scroll frame (the i.MX6 "first swipe after idle stalls" report). */
    private boolean mQuietWhileSwiping;
    private boolean mPageActive = true;

    // Keep media arbitration running for other processes. Only the visible card needs a clock.
    void setPageActive(boolean active) {
        if (mPageActive == active) return;
        mPageActive = active;
        tickMedia();
    }

    void setQuietWhileSwiping(boolean quiet) {
        if (mQuietWhileSwiping == quiet) {
            return;
        }
        mQuietWhileSwiping = quiet;
        if (quiet) {
            removeCallbacks(mMediaTicker);
        } else {
            tickMedia();
        }
    }

    public WidgetsPage(Context context) {
        this(context, false, null);
    }

    WidgetsPage(Context context, DesktopView.StartupTiming startupTiming) {
        this(context, false, startupTiming);
    }

    /**
     * @param previewMode when {@code true}, renders all 6 real frosted-glass widget cards with
     *                    clean static cockpit sample values and never starts CAN/network/Amap
     *                    background data sources (ideal for {@code DesktopPreviewView}).
     */
    public WidgetsPage(Context context, boolean previewMode) {
        this(context, previewMode, null);
    }

    private WidgetsPage(Context context, boolean previewMode,
                        DesktopView.StartupTiming startupTiming) {
        super(context);
        mPreviewMode = previewMode;
        mStartupTiming = startupTiming;
        // Cards are absolutely placed in a 1920 x 720 page. With a narrower page (the 0.1.4
        // density bug measured 1776) the nav card used to draw into the next page; clipping here
        // keeps any residual overflow inside this page instead of exposing it on page 2.
        setClipChildren(true);
        setClipToPadding(true);
        mPalette = CarDeckTheme.current(context);
        mCards[TIRE] = buildTireCard(context);
        mCards[WEATHER] = buildWeatherCard(context);
        mCards[NAV] = buildNavCard(context);
        mCards[AC] = buildAcCard(context);
        mCards[MEDIA] = buildMediaCard(context);
        mCards[PHONE] = buildPhoneCard(context);
        for (View card : mCards) {
            addView(card);
        }
        applyTheme(mPalette);
        if (mPreviewMode) {
            populatePreviewValues();
        }
    }

    private void populatePreviewValues() {
        // Clean realistic sample readings so the preview's Page 0 looks crisp and authentic.
        if (mWheelValue[0] != null) {
            int okColor = TIRE_NORMAL_COLOR;
            for (int i = 0; i < CarOutlineView.WHEEL_COUNT; i++) {
                if (mWheelValue[i] != null) {
                    mWheelValue[i].setText("2.4");
                    mWheelValue[i].setTextColor(okColor);
                }
                if (mWheelUnit[i] != null) mWheelUnit[i].setTextColor(okColor);
                if (mCar != null) mCar.setTireState(i, CarOutlineView.STATE_NORMAL);
            }
        }
        if (mRangeValue != null) mRangeValue.setText("520");
        if (mOdoValue != null) mOdoValue.setText("73120");
        if (mWeatherCity != null) mWeatherCity.setText("--");
        if (mWeatherTemp != null) mWeatherTemp.setText("24°");
        if (mWeatherCondition != null) mWeatherCondition.setText("多云");
        if (mWeatherHumidity != null) mWeatherHumidity.setText("68%");
        if (mWeatherWind != null) mWeatherWind.setText("12 km/h");
        if (mWeatherAqi != null) mWeatherAqi.setText("优 32");
        if (mWeatherIcon != null) mWeatherIcon.useOutlinedStyle();
        if (mAcTemp != null) mAcTemp.setText("22.5°");
        if (mAcSub != null) mAcSub.setText("车内 23° · 自动");
        if (mAcFan != null) mAcFan.setText("3档");
        if (mAcFanBars != null) mAcFanBars.setLevel(3);
        if (mMediaTitle != null) mMediaTitle.setText("车载音乐");
        if (mMediaArtist != null) mMediaArtist.setText("蓝牙音频已就绪");
    }

    boolean isUsingPalette(CarDeckTheme.Palette palette) {
        return mPalette == palette;
    }

    /** Re-tints all 6 widget cards live when theme or day/night changes. */
    public void applyTheme(CarDeckTheme.Palette palette) {
        if (palette == null) {
            return;
        }
        mPalette = palette;
        for (View card : mCards) {
            if (card == null) {
                continue;
            }
            android.graphics.drawable.Drawable bg = card.getBackground();
            if (bg instanceof GlassSurface) {
                ((GlassSurface) bg).applyTheme(palette);
            }
            if (card instanceof PhoneCard) {
                ((PhoneCard) card).applyTheme(palette);
            } else {
                applyTextThemeRecursive(card, palette);
            }
        }
        if (mCar != null) {
            mCar.applyTheme(palette);
        }
        if (mAcMinus != null) {
            mAcMinus.applyTheme(palette, false);
        }
        if (mAcPlus != null) {
            mAcPlus.applyTheme(palette, false);
        }
        if (mAcFanBars != null) {
            mAcFanBars.applyTheme(palette);
        }
        if (mMediaPrev != null) {
            mMediaPrev.applyTheme(palette, false);
        }
        if (mMediaFavorite != null) {
            mMediaFavorite.applyTheme(palette, false);
        }
        if (mMediaQueue != null) {
            mMediaQueue.applyTheme(palette, false);
        }
        if (mMediaNext != null) {
            mMediaNext.applyTheme(palette, false);
        }
        if (mMediaPlay != null) {
            mMediaPlay.applyTheme(palette, true);
        }
        if (mMediaBar != null) {
            mMediaBar.applyTheme(palette);
        }
        if (mNavPlaceholder != null) {
            mNavPlaceholder.applyTheme(palette);
        }
        applyTireSnapshot();
        applyAc(mAcSnapshot);
        if (mPreviewMode) {
            populatePreviewValues();
        }
    }

    private static void applyTextThemeRecursive(View view, CarDeckTheme.Palette palette) {
        Object tag = view.getTag();
        if (view instanceof TextView) {
            TextView tv = (TextView) view;
            applyTextShadow(tv, palette);
            if (TAG_TEXT_PRIMARY.equals(tag)) {
                tv.setTextColor(palette.textPrimary);
                return;
            }
            if (TAG_TEXT_SECONDARY.equals(tag)) {
                tv.setTextColor(palette.textSecondary);
                return;
            }
            if (TAG_TEXT_MUTED.equals(tag)) {
                tv.setTextColor(palette.textMuted);
                return;
            }
            int cur = tv.getCurrentTextColor();
            int alpha = (cur >>> 24) & 0xFF;
            if (alpha >= 0xE0) {
                tv.setTextColor(palette.textPrimary);
            } else if (alpha >= 0xB0) {
                tv.setTextColor(palette.textSecondary);
            } else {
                tv.setTextColor(palette.textMuted);
            }
            return;
        }
        if (TAG_DIVIDER.equals(tag)) {
            int c = palette.cardStroke;
            view.setBackgroundColor(Color.argb(0x40, Color.red(c), Color.green(c), Color.blue(c)));
            return;
        }
        if (view instanceof ViewGroup) {
            android.graphics.drawable.Drawable vbg = view.getBackground();
            if (vbg instanceof GlassSurface) {
                ((GlassSurface) vbg).applyTheme(palette);
            } else if ("media_cover_well".equals(tag) && vbg instanceof GradientDrawable) {
                GradientDrawable well = (GradientDrawable) vbg;
                well.setColor(palette.glassTint);
                well.setStroke(2, palette.cardStroke);
            }
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                applyTextThemeRecursive(group.getChildAt(i), palette);
            }
        }
    }

    /** Zero text shadow per style-ref material baseline (hierarchy via glass + 2 px cardStroke). */
    private static void applyTextShadow(TextView tv, CarDeckTheme.Palette palette) {
        if (tv == null) return;
        tv.setShadowLayer(0f, 0f, 0f, 0);
    }

    // ------------------------------------------------------------------ card scaffolding

    private final java.util.ArrayList<View> mDeferredGlassCards = new java.util.ArrayList<View>();
    private final java.util.ArrayList<Integer> mDeferredGlassRadii = new java.util.ArrayList<Integer>();

    private LinearLayout newCard() {
        LinearLayout card = new LinearLayout(getContext());
        card.setOrientation(LinearLayout.VERTICAL);
        installCardBackground(card, GlassSurface.RADIUS_LARGE_CARD);
        card.setPadding(dp(22), dp(16), dp(22), dp(16));
        return card;
    }

    /**
     * Cold start paints a flat rounded fill first. Glass shaders are attached on the next frame
     * so the first desktop layout does not compile a surface per card.
     */
    private void installCardBackground(View card, int radiusPx) {
        if (mStartupTiming == null) {
            card.setBackgroundDrawable(cardBackground(radiusPx));
            return;
        }
        android.graphics.drawable.GradientDrawable flat =
                new android.graphics.drawable.GradientDrawable();
        flat.setCornerRadius(dp(radiusPx));
        flat.setColor(mPalette != null && mPalette.night ? 0xE6101622 : 0xF4F7FBFF);
        card.setBackgroundDrawable(flat);
        mDeferredGlassCards.add(card);
        mDeferredGlassRadii.add(Integer.valueOf(radiusPx));
    }

    private void applyDeferredGlass() {
        for (int i = 0; i < mDeferredGlassCards.size(); i++) {
            View card = mDeferredGlassCards.get(i);
            int radius = mDeferredGlassRadii.get(i).intValue();
            if (card instanceof PhoneCard) {
                ((PhoneCard) card).installGlassBackground();
            } else {
                card.setBackgroundDrawable(cardBackground(radius));
            }
        }
        mDeferredGlassCards.clear();
        mDeferredGlassRadii.clear();
    }

    /** 统一半透明磨砂玻璃卡底（{@link GlassSurface}，内容卡片档位 alpha 0.12）。 */
    private android.graphics.drawable.Drawable cardBackground(int radiusPx) {
        return GlassSurface.forCard(mPalette != null ? mPalette : CarDeckTheme.current(getContext()),
                dp(radiusPx));
    }

    private TextView title(Context context, String text) {
        TextView view = new TextView(context);
        view.setText(text);
        view.setTextColor(mPalette != null ? mPalette.textSecondary : TEXT_SECONDARY);
        view.setTag(TAG_TEXT_SECONDARY);
        view.setTextSize(TypedValue.COMPLEX_UNIT_PX, dp(20));
        return view;
    }

    private TextView text(Context context, String value, int sizeDp, int color) {
        TextView view = new TextView(context);
        view.setText(value);
        boolean primary = color == TEXT_PRIMARY;
        boolean muted = color == TEXT_MUTED;
        int resolved = mPalette != null
                ? (primary ? mPalette.textPrimary : (muted ? mPalette.textMuted : mPalette.textSecondary))
                : color;
        view.setTextColor(resolved);
        view.setTag(primary ? TAG_TEXT_PRIMARY : (muted ? TAG_TEXT_MUTED : TAG_TEXT_SECONDARY));
        view.setTextSize(TypedValue.COMPLEX_UNIT_PX, dp(sizeDp));
        view.setSingleLine(true);
        return view;
    }

    private TextView pillButton(Context context, String label, int heightDp) {
        TextView button = new TextView(context);
        button.setText(label);
        button.setTextColor(TEXT_PRIMARY);
        button.setTextSize(TypedValue.COMPLEX_UNIT_PX, dp(18));
        button.setGravity(Gravity.CENTER);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(BUTTON_BLUE);
        bg.setCornerRadius(dp(12));
        button.setBackgroundDrawable(bg);
        button.setPadding(dp(12), 0, dp(12), 0);
        button.setHeight(dp(heightDp));
        return button;
    }

    // ------------------------------------------------------------------ 胎压

    /** Title-free TPMS card with corner readings around the car and three footer metrics. */
    private View buildTireCard(Context context) {
        LinearLayout card = newCard();
        card.setPadding(dp(18), dp(18), dp(18), dp(16));

        FrameLayout body = new FrameLayout(context);
        card.addView(body, new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f));
        mCar = new CarOutlineView(context);
        body.addView(mCar, new FrameLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
        addWheel(context, body, CarOutlineView.WHEEL_FL, Gravity.TOP | Gravity.LEFT);
        addWheel(context, body, CarOutlineView.WHEEL_FR, Gravity.TOP | Gravity.RIGHT);
        addWheel(context, body, CarOutlineView.WHEEL_RL, Gravity.BOTTOM | Gravity.LEFT);
        addWheel(context, body, CarOutlineView.WHEEL_RR, Gravity.BOTTOM | Gravity.RIGHT);

        LinearLayout footer = new LinearLayout(context);
        footer.setOrientation(LinearLayout.HORIZONTAL);
        footer.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams footerParams = new LinearLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, dp(48));
        footerParams.topMargin = dp(12);
        card.addView(footer, footerParams);
        LinearLayout.LayoutParams separatorParams = new LinearLayout.LayoutParams(dp(1), dp(32));
        separatorParams.leftMargin = dp(4);
        separatorParams.rightMargin = dp(4);
        mRangeValue = text(context, "—", 16, TEXT_PRIMARY);
        footer.addView(metric(context, "续航", "", mRangeValue),
                new LinearLayout.LayoutParams(0, LayoutParams.MATCH_PARENT, 1f));
        footer.addView(metricSep(context), new LinearLayout.LayoutParams(separatorParams));
        mOdoValue = text(context, "—", 16, TEXT_PRIMARY);
        footer.addView(metric(context, "里程", "km", mOdoValue),
                new LinearLayout.LayoutParams(0, LayoutParams.MATCH_PARENT, 1f));

        applyTireSnapshot();
        return card;
    }

    private void addWheel(Context context, FrameLayout parent, int wheel, int gravity) {
        LinearLayout block = new LinearLayout(context);
        block.setOrientation(LinearLayout.VERTICAL);
        block.setGravity(Gravity.CENTER_HORIZONTAL);

        LinearLayout reading = new LinearLayout(context);
        reading.setOrientation(LinearLayout.HORIZONTAL);
        reading.setBaselineAligned(true);
        reading.setGravity(Gravity.CENTER);
        TextView value = text(context, "--", 28, TEXT_PRIMARY);
        value.setIncludeFontPadding(false);
        reading.addView(value);
        TextView unit = text(context, "bar", 14, TEXT_PRIMARY);
        unit.setIncludeFontPadding(false);
        LinearLayout.LayoutParams unitParams = new LinearLayout.LayoutParams(
                LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
        unitParams.leftMargin = dp(3);
        reading.addView(unit, unitParams);
        block.addView(reading);

        TextView position = text(context, WHEEL_NAMES[wheel], 14, TEXT_SECONDARY);
        position.setIncludeFontPadding(false);
        LinearLayout.LayoutParams positionParams = new LinearLayout.LayoutParams(
                LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
        positionParams.topMargin = dp(4);
        block.addView(position, positionParams);

        FrameLayout.LayoutParams blockParams = new FrameLayout.LayoutParams(
                dp(92), LayoutParams.WRAP_CONTENT, gravity);
        parent.addView(block, blockParams);
        mWheelValue[wheel] = value;
        mWheelUnit[wheel] = unit;
        mWheelBlock[wheel] = block;
    }

    private LinearLayout metric(Context context, String label, String unit, TextView value) {
        LinearLayout column = new LinearLayout(context);
        column.setOrientation(LinearLayout.VERTICAL);
        column.setGravity(Gravity.CENTER);
        LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setBaselineAligned(true);
        row.setGravity(Gravity.CENTER);
        value.setIncludeFontPadding(false);
        long fontStartMs = android.os.SystemClock.uptimeMillis();
        value.setTypeface(android.graphics.Typeface.MONOSPACE);
        if (mStartupTiming != null && !mFontPhaseLogged) {
            mFontPhaseLogged = true;
            mStartupTiming.phase("font_loading",
                    android.os.SystemClock.uptimeMillis() - fontStartMs);
        }
        row.addView(value);
        TextView unitView = text(context, unit, 10, TEXT_SECONDARY);
        unitView.setIncludeFontPadding(false);
        LinearLayout.LayoutParams unitParams = new LinearLayout.LayoutParams(
                LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
        unitParams.leftMargin = dp(3);
        row.addView(unitView, unitParams);
        column.addView(row);
        TextView labelView = text(context, label, 13, TEXT_SECONDARY);
        labelView.setIncludeFontPadding(false);
        LinearLayout.LayoutParams labelParams = new LinearLayout.LayoutParams(
                LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
        labelParams.topMargin = dp(7);
        column.addView(labelView, labelParams);
        return column;
    }

    private View metricSep(Context context) {
        View sep = new View(context);
        sep.setTag(TAG_DIVIDER);
        sep.setBackgroundColor(mPalette != null ? mPalette.cardStroke : CARD_STROKE);
        return sep;
    }

    static String formatTireFooter(int rangeKm, int odometerKm) {
        String range = rangeKm <= 0 ? "—" : String.valueOf(rangeKm);
        String odo = odometerKm <= 0 ? "—" : String.valueOf(odometerKm);
        return "续航 " + range + " · 里程 " + odo + " km";
    }

    // ------------------------------------------------------------------ 胎压：状态入口

    /**
     * 截图/调试入口：强制四轮状态（{@code CarOutlineView.STATE_*}，顺序 前左/前右/后左/后右），
     * 传 {@code null} 恢复跟随数据源。数值仍取自数据源，只有着色被覆盖。
     */
    public void setTireStates(int[] states) {
        mTireOverride = states == null ? null : states.clone();
        applyTireSnapshot();
    }

    /** 单轮版 {@link #setTireStates(int[])}。 */
    public void setTireState(int wheel, int state) {
        int[] states = new int[CarOutlineView.WHEEL_COUNT];
        for (int i = 0; i < states.length; i++) {
            states[i] = mTireOverride != null ? mTireOverride[i]
                    : mTireSnapshot != null ? mTireSnapshot.state[i] : CarOutlineView.STATE_NORMAL;
        }
        states[wheel] = state;
        setTireStates(states);
    }

    private void applyTireSnapshot() {
        TireSignalSource.Snapshot s = mTireSnapshot;
        for (int i = 0; i < CarOutlineView.WHEEL_COUNT; i++) {
            int state = mTireOverride != null ? mTireOverride[i]
                    : s != null ? s.state[i] : CarOutlineView.STATE_NO_SIGNAL;
            float bar = s != null ? s.pressure[i] : Float.NaN;
            int color = state == CarOutlineView.STATE_NORMAL
                    ? TIRE_NORMAL_COLOR
                    : CarOutlineView.colorFor(state, mPalette);
            setTextIfChanged(mWheelValue[i], Float.isNaN(bar)
                    ? "--" : String.format(Locale.US, "%.1f", displayPressureBar(bar)));
            // 正常轮胎固定白色（不随主题漂移），异常才用状态色。
            mWheelValue[i].setTextColor(color);
            mWheelUnit[i].setTextColor(color);
            String suffix = state == CarOutlineView.STATE_WARNING ? " 警告"
                    : state == CarOutlineView.STATE_ALARM ? " 异常"
                    : state == CarOutlineView.STATE_NO_SIGNAL ? " 无信号" : "";
            mWheelBlock[i].setContentDescription(WHEEL_NAMES[i] + " "
                    + mWheelValue[i].getText() + " bar" + suffix);
            mCar.setTireState(i, state);
        }
        setTextIfChanged(mRangeValue, s == null || s.rangeKm <= 0 ? "—" : String.valueOf(s.rangeKm));
        if (mOdoValue != null) {
            setTextIfChanged(mOdoValue,
                    s == null || s.odometerKm <= 0 ? "—" : String.valueOf(s.odometerKm));
        }
    }

    /** The instrument cluster truncates tenths, so values such as 2.39 bar must stay at 2.3. */
    static float displayPressureBar(float pressureBar) {
        if (Float.isNaN(pressureBar) || pressureBar <= 0f) {
            return pressureBar;
        }
        return (float) (Math.floor((pressureBar * 10f) + 0.0001f) / 10f);
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        mAttached = true;
        if (mPreviewMode || (mStartupTiming != null && !mDesktopFramePainted)) return;
        scheduleSources();
    }

    /** Called after the first complete card frame was submitted, not merely attached. */
    void onDesktopFramePainted() {
        if (mDesktopFramePainted || mStartupTiming == null || mPreviewMode) return;
        mDesktopFramePainted = true;
        applyDeferredGlass();
        if (mAttached) scheduleSources();
    }

    private void scheduleSources() {
        // Stage widget source initialization after Frame 1 so the launcher and SystemUI rail paint
        // immediately without competing with 5 HandlerThreads, Conscrypt HTTPS, or Amap cold-start.
        removeCallbacks(mStartLocalSources);
        removeCallbacks(mStartWeatherSource);
        removeCallbacks(mStartNavSource);
        postDelayed(mStartLocalSources, mLocalSourcesStarted ? 0L : LOCAL_SOURCES_DELAY_MS);
        postDelayed(mStartWeatherSource, mWeatherSourceStarted ? 0L : WEATHER_SOURCE_DELAY_MS);
        postDelayed(mStartNavSource, mNavSourceStarted ? 0L : NAV_SOURCE_DELAY_MS);
    }

    private void startLocalSources() {
        mLocalSourcesStarted = true;
        if (mTireSource == null) {
            mTireSource = new TireSignalSource(getContext(), new TireSignalSource.Listener() {
                @Override
                public void onTireSnapshot(TireSignalSource.Snapshot snapshot) {
                    mTireSnapshot = snapshot;
                    applyTireSnapshot();
                }
            });
        }
        mTireSource.start();
        if (mPaused) {
            mTireSource.setPaused(true);
        }
        if (mAcSource == null) {
            mAcSource = new AcSource(getContext(), new AcSource.Listener() {
                @Override
                public void onAcSnapshot(AcSource.Snapshot snapshot) {
                    applyAc(snapshot);
                }
            });
        }
        mAcSource.start();
        startMediaSourceIfNeeded();
        mMediaSource.start();
        if (mPaused) {
            mMediaSource.setPaused(true);
        }
        startNoticeChannel();
    }

    /** Creates the factory media arbitration channel once (also used by the settings switch). */
    private void startMediaSourceIfNeeded() {
        if (mMediaSource == null) {
            mMediaSource = new MediaSource(getContext(), new MediaSource.Listener() {
                @Override
                public void onMediaSnapshot(MediaSource.Snapshot snapshot) {
                    applyMedia(snapshot);
                }
            });
        }
    }

    /**
     * Third-party players (酷我 / 酷狗 car builds) have no MediaSession on 4.4, so their state is
     * read from their own notification. The listener is enabled from here; a refusal only means the
     * card keeps showing the factory channel instead of that app.
     */
    private void startNoticeChannel() {
        com.android.systemui.media.MediaNoticeHub.ensureEnabled(getContext());
        com.android.systemui.media.KitKatRemoteMediaBridge.ensureStarted(getContext());
        if (mApplyNoticeRunnable == null) {
            mApplyNoticeRunnable = new Runnable() {
                @Override
                public void run() {
                    if (mAttached && !mQuietWhileSwiping) {
                        applyMedia(mMediaSnapshot);
                    }
                }
            };
        }
        if (mNoticeRunnable == null) {
            mNoticeRunnable = new Runnable() {
                @Override
                public void run() {
                    // API 19 NotificationListenerService invokes callbacks on a Binder thread.
                    // Always hop onto the UI thread before touching views so Android does not
                    // throw CalledFromWrongThreadException.
                    if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
                        mApplyNoticeRunnable.run();
                    } else {
                        removeCallbacks(mApplyNoticeRunnable);
                        post(mApplyNoticeRunnable);
                    }
                }
            };
            com.android.systemui.media.MediaNoticeHub.addListener(mNoticeRunnable);
        }
        if (mMediaAppReceiver == null) {
            mMediaAppReceiver = new android.content.BroadcastReceiver() {
                @Override
                public void onReceive(android.content.Context context, android.content.Intent intent) {
                    // 先把上一家播放器停掉，再切新应用：否则两个播放器同时唱，媒体键还在旧的那家手里。
                    String oldPkg = mMediaAppPkg;
                    String newPkg = intent == null ? ""
                            : intent.getStringExtra(
                                    com.android.systemui.CarDeckActions.EXTRA_MEDIA_APP);
                    if (newPkg == null) {
                        newPkg = "";
                    }
                    if (oldPkg.length() > 0 && !oldPkg.equals(newPkg)) {
                        pausePreviousMediaApp(oldPkg);
                    } else if (mActiveThirdPartyShowing && mActiveThirdPartyPkg.length() > 0
                            && !mActiveThirdPartyPkg.equals(newPkg)) {
                        pausePreviousMediaApp(mActiveThirdPartyPkg);
                    }
                    if (!OEM_MUSIC_PKG.equals(newPkg) && mMediaSource != null) {
                        mMediaSource.pauseIfPlaying();
                    }
                    mLastActiveMediaKind = LAST_ACTIVE_NONE;
                    mLastActiveThirdPartyPkg = "";
                    mHasOptimisticPlay = false;
                    mMediaAppLoadedPkg = null;
                    applyMedia(mMediaSnapshot);
                }
            };
            try {
                com.android.systemui.CarDeckActions.registerInternalMediaReceiver(
                        getContext(), mMediaAppReceiver, com.android.systemui.CarDeckActions.ACTION_MEDIA_APP_CHANGED);
            } catch (Throwable t) {
                mMediaAppReceiver = null;
            }
        }
        if (mMediaControlReceiver == null) {
            mMediaControlReceiver = new android.content.BroadcastReceiver() {
                @Override
                public void onReceive(android.content.Context context, android.content.Intent intent) {
                    if (intent == null) {
                        return;
                    }
                    if (com.android.systemui.CarDeckActions.ACTION_MEDIA_STATE_REQUEST
                            .equals(intent.getAction())) {
                        // The shade may have missed the last broadcast while detached.
                        mLastSyncedMediaSig = "";
                        applyMedia(mMediaSnapshot);
                        return;
                    }
                    int keyCode = intent.getIntExtra(
                            com.android.systemui.CarDeckActions.EXTRA_MEDIA_KEYCODE, 0);
                    if (keyCode == android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE) {
                        handleMediaPlayPauseClick();
                        setResultCode(android.app.Activity.RESULT_OK);
                    } else if (keyCode == android.view.KeyEvent.KEYCODE_MEDIA_NEXT) {
                        handleMediaSkipClick(true);
                        setResultCode(android.app.Activity.RESULT_OK);
                    } else if (keyCode == android.view.KeyEvent.KEYCODE_MEDIA_PREVIOUS) {
                        handleMediaSkipClick(false);
                        setResultCode(android.app.Activity.RESULT_OK);
                    }
                }
            };
            try {
                com.android.systemui.CarDeckActions.registerInternalMediaReceiver(
                        getContext(), mMediaControlReceiver,
                        com.android.systemui.CarDeckActions.ACTION_MEDIA_CONTROL,
                        com.android.systemui.CarDeckActions.ACTION_MEDIA_STATE_REQUEST);
            } catch (Throwable t) {
                mMediaControlReceiver = null;
            }
        }
        mMediaAppLoadedPkg = null;
        applyMedia(mMediaSnapshot);
    }

    /** Re-reads {@code cardeck_media_app} and its label/icon only when the value changed. */
    private void ensureMediaAppIdentity() {
        String pkg = com.android.systemui.ui.CarDeckSettings.getMediaApp(getContext());
        if (mMediaAppLoadedPkg != null && mMediaAppLoadedPkg.equals(pkg)) {
            return;
        }
        if (mMediaAppLoadedPkg != null) {
            mLastActiveMediaKind = LAST_ACTIVE_NONE;
            mLastActiveThirdPartyPkg = "";
        }
        mMediaAppLoadedPkg = pkg;
        mMediaAppPkg = pkg;
        mMediaAppLabel = "";
        mMediaAppDrawable = null;
        if (pkg.length() > 0) {
            com.android.systemui.media.MusicApps.App app =
                    com.android.systemui.media.MusicApps.byPackage(getContext(), pkg);
            if (app != null) {
                mMediaAppLabel = app.label;
                mMediaAppDrawable = app.icon;
            } else {
                mMediaAppLabel = pkg;
            }
        }
    }

    /** Resolves and caches label/icon for a third-party package discovered in "跟随系统" mode. */
    private void ensureDynamicMediaIdentity(String pkg) {
        if (pkg == null || pkg.length() == 0) {
            mDynamicMediaPkg = "";
            mDynamicMediaLabel = "";
            mDynamicMediaDrawable = null;
            return;
        }
        if (pkg.equals(mDynamicMediaPkg)) {
            return;
        }
        mDynamicMediaPkg = pkg;
        mDynamicMediaLabel = "";
        mDynamicMediaDrawable = null;
        com.android.systemui.media.MusicApps.App app =
                com.android.systemui.media.MusicApps.byPackage(getContext(), pkg);
        if (app != null) {
            mDynamicMediaLabel = app.label;
            mDynamicMediaDrawable = app.icon;
        } else {
            mDynamicMediaLabel = pkg;
        }
    }

    /**
     * 第三方播放器播放/暂停控制。准备切过去起播时先停掉原厂或旧播放器，避免两首一起唱；
     * 统一发 {@code KEYCODE_MEDIA_PLAY_PAUSE} 兼容只处理播放/暂停合并键的车机播放器。
     */
    private void sendThirdPartyPlayPause(String pkg, boolean targetPlaying) {
        android.content.Context ctx = getContext();
        if (targetPlaying) {
            if (mMediaSource != null) {
                mMediaSource.pauseIfPlaying();
            }
            com.android.systemui.media.MediaNoticeHub.State st = pkg.length() > 0
                    ? com.android.systemui.media.MediaNoticeHub.stateFor(pkg) : null;
            boolean alreadyActive = (st != null && st.hasTrack())
                    || com.android.systemui.media.KitKatRemoteMediaBridge.isActiveClient(pkg);
            if (!alreadyActive) {
                com.android.systemui.media.MediaKeySender.pauseAll(ctx);
            }
        }
        if (pkg.length() > 0) {
            com.android.systemui.media.MediaKeySender.sendTo(ctx, pkg,
                    android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE);
        } else {
            com.android.systemui.media.MediaKeySender.playPause(ctx);
        }
    }

    /** 换音乐应用时把上一家停掉：它不退出就会和新的同时唱，媒体键也还握在它手里。 */
    private void pausePreviousMediaApp(String oldPkg) {
        if (oldPkg == null || oldPkg.length() == 0) {
            return;
        }
        if (OEM_MUSIC_PKG.equals(oldPkg) && mMediaSource != null) {
            mMediaSource.pauseIfPlaying();
        }
        android.content.Context ctx = getContext();
        com.android.systemui.media.MediaKeySender.sendTo(ctx, oldPkg,
                android.view.KeyEvent.KEYCODE_MEDIA_PAUSE);
        com.android.systemui.media.MediaKeySender.pauseAll(ctx);
    }

    private void launchMediaPackage(String pkg) {
        if (pkg == null || pkg.length() == 0) {
            return;
        }
        try {
            android.content.Intent launch = getContext().getPackageManager()
                    .getLaunchIntentForPackage(pkg);
            if (launch != null) {
                launch.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                getContext().startActivity(launch);
            }
        } catch (Throwable t) {
            android.util.Log.w("CarDeck.Widgets", "launch media app failed " + pkg, t);
        }
    }

    private void startWeatherSource() {
        mWeatherSourceStarted = true;
        if (mWeatherSource == null) {
            mWeatherSource = new WeatherSource(getContext(), new WeatherSource.Listener() {
                @Override
                public void onWeather(WeatherSource.Snapshot snapshot) {
                    applyWeather(snapshot);
                }
            });
        }
        // start() 内含一次拉取：每次进桌面（attach）刷新一次。
        mWeatherSource.start();
    }

    private void startNavSource() {
        mNavSourceStarted = true;
        if (mNavSource == null) {
            mNavSource = new NavSource(getContext(), new NavSource.Listener() {
                @Override
                public void onNavSnapshot(NavSource.Snapshot snapshot) {
                    applyNav(snapshot);
                }
            });
        }
        mNavSource.start();
        if (mPaused) {
            mNavSource.setPaused(true);
        }
    }

    /**
     * 桌面退后台时调用：停掉进度条 ticker 并暂停/降频媒体、胎压、导航的后台轮询，
     * 避免 i.MX6 在后台被周期性 Binder 轮询占用 CPU。
     */
    void onPause() {
        mPaused = true;
        removeCallbacks(mMediaTicker);
        if (mMediaSource != null) {
            mMediaSource.setPaused(true);
        }
        if (mTireSource != null) {
            mTireSource.setPaused(true);
        }
        if (mNavSource != null) {
            mNavSource.setPaused(true);
        }
    }

    /**
     * 桌面回到前台时调用：恢复后台轮询并让导航卡再绑一次高德。部分 ROM（华为 iaware）会拦
     * 「第三方拉起别人的服务」，被拒后 {@code bindService} 返回 false；等高德自己被打开过一次、
     * 进程常驻，重试就能成功。
     */
    void onResume() {
        mPaused = false;
        if (mMediaSource != null) {
            mMediaSource.setPaused(false);
        }
        if (mTireSource != null) {
            mTireSource.setPaused(false);
        }
        if (mNavSource != null) {
            mNavSource.setPaused(false);
            mNavSource.onDesktopResume();
        }
        if (mNavAppWidgetHost != null && mNavAppWidgetHost.isAttached()) {
            mNavAppWidgetHost.onResume();
        }
        applyMedia(mMediaSnapshot);
    }

    @Override
    protected void onDetachedFromWindow() {
        mAttached = false;
        removeCallbacks(mStartLocalSources);
        removeCallbacks(mStartWeatherSource);
        removeCallbacks(mStartNavSource);
        if (mNavSource != null && mNavSource.stop()) {
            mNavTextureSurface = null;
        } else {
            releaseNavTextureSurface();
        }
        mNavSource = null;
        if (mNavAppWidgetHost != null) {
            mNavAppWidgetHost.detach(mNavWidgetContainer);
        }
        if (mTireSource != null) {
            mTireSource.stop();
            mTireSource = null;
        }
        if (mWeatherSource != null) {
            mWeatherSource.stop();
            mWeatherSource = null;
        }
        if (mAcSource != null) {
            mAcSource.stop();
            mAcSource = null;
        }
        if (mMediaSource != null) {
            mMediaSource.stop();
            mMediaSource = null;
        }
        removeCallbacks(mMediaTicker);
        removeCallbacks(mReconcileMediaPlay);
        if (mApplyNoticeRunnable != null) {
            removeCallbacks(mApplyNoticeRunnable);
        }
        if (mNoticeRunnable != null) {
            com.android.systemui.media.MediaNoticeHub.removeListener(mNoticeRunnable);
            mNoticeRunnable = null;
        }
        if (mMediaAppReceiver != null) {
            try {
                getContext().unregisterReceiver(mMediaAppReceiver);
            } catch (Throwable ignored) {
            }
            mMediaAppReceiver = null;
        }
        if (mMediaControlReceiver != null) {
            try {
                getContext().unregisterReceiver(mMediaControlReceiver);
            } catch (Throwable ignored) {
            }
            mMediaControlReceiver = null;
        }
        super.onDetachedFromWindow();
    }

    // ------------------------------------------------------------------ 天气

    /**
     * 无标题天气卡（317 × 252）：主体 = 大号温度 + 「天气 · 城市」+ 湿度/风/AQI 一行，垂直居中；
     * 细分隔线下底栏显示来源与时效（实时 · HH:mm 更新 / 离线缓存 · HH:mm）。点击或长按手动刷新。
     * 数据见 {@link WeatherSource}。
     */
    /** Weather card matching the glass location and three-metric reference layout. */
    private View buildWeatherCard(Context context) {
        LinearLayout card = newCard();
        card.setPadding(dp(25), dp(20), dp(25), dp(18));

        LinearLayout location = new LinearLayout(context);
        location.setOrientation(LinearLayout.HORIZONTAL);
        location.setGravity(Gravity.CENTER_VERTICAL);
        card.addView(location, new LinearLayout.LayoutParams(
                LayoutParams.WRAP_CONTENT, dp(34)));

        mWeatherCity = text(context, "--", 26, TEXT_PRIMARY);
        mWeatherCity.setIncludeFontPadding(false);
        location.addView(mWeatherCity, new LinearLayout.LayoutParams(
                LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT));
        LocationPinView pin = new LocationPinView(context);
        LinearLayout.LayoutParams pinParams = new LinearLayout.LayoutParams(dp(24), dp(28));
        pinParams.leftMargin = dp(10);
        location.addView(pin, pinParams);

        LinearLayout hero = new LinearLayout(context);
        hero.setOrientation(LinearLayout.HORIZONTAL);
        hero.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams heroParams = new LinearLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, 0, 1f);
        heroParams.bottomMargin = dp(22);
        card.addView(hero, heroParams);

        mWeatherIcon = new WeatherIconView(context);
        LinearLayout.LayoutParams iconParams = new LinearLayout.LayoutParams(dp(118), dp(118));
        iconParams.rightMargin = dp(14);
        hero.addView(mWeatherIcon, iconParams);

        LinearLayout reading = new LinearLayout(context);
        reading.setOrientation(LinearLayout.VERTICAL);
        reading.setGravity(Gravity.CENTER_VERTICAL);
        hero.addView(reading, new LinearLayout.LayoutParams(0, LayoutParams.MATCH_PARENT, 1f));

        mWeatherTemp = text(context, "--°", 74, TEXT_PRIMARY);
        mWeatherTemp.setIncludeFontPadding(false);
        LinearLayout.LayoutParams tempParams = new LinearLayout.LayoutParams(
                LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
        tempParams.bottomMargin = -dp(8);
        reading.addView(mWeatherTemp, tempParams);
        mWeatherCondition = text(context, "多云", 20, TEXT_SECONDARY);
        mWeatherCondition.setEllipsize(android.text.TextUtils.TruncateAt.END);
        reading.addView(mWeatherCondition, new LinearLayout.LayoutParams(
                LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT));

        LinearLayout metrics = new LinearLayout(context);
        metrics.setOrientation(LinearLayout.HORIZONTAL);
        metrics.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams metricsParams = new LinearLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, dp(70));
        card.addView(metrics, metricsParams);

        LinearLayout humidity = buildWeatherMetric(context, WeatherMetricIcon.HUMIDITY,
                "湿度", "--%");
        metrics.addView(humidity, new LinearLayout.LayoutParams(0, LayoutParams.MATCH_PARENT, 1f));
        metrics.addView(metricDivider(context));
        LinearLayout wind = buildWeatherMetric(context, WeatherMetricIcon.WIND,
                "风速", "--");
        metrics.addView(wind, new LinearLayout.LayoutParams(0, LayoutParams.MATCH_PARENT, 1f));
        metrics.addView(metricDivider(context));
        LinearLayout aqi = buildWeatherMetric(context, WeatherMetricIcon.AQI,
                "AQI", "优 --");
        metrics.addView(aqi, new LinearLayout.LayoutParams(0, LayoutParams.MATCH_PARENT, 1f));

        card.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                refreshWeather();
            }
        });
        card.setOnLongClickListener(new OnLongClickListener() {
            @Override
            public boolean onLongClick(View v) {
                refreshWeather();
                return true;
            }
        });
        return card;
    }

    private View metricDivider(Context context) {
        View divider = new View(context);
        divider.setTag(TAG_DIVIDER);
        divider.setBackgroundColor(mPalette != null ? mPalette.cardStroke : CARD_STROKE);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(dp(1), dp(48));
        params.leftMargin = dp(2);
        params.rightMargin = dp(2);
        divider.setLayoutParams(params);
        return divider;
    }

    private LinearLayout buildWeatherMetric(Context context, int iconKind, String label,
                                            String value) {
        LinearLayout metric = new LinearLayout(context);
        metric.setOrientation(LinearLayout.VERTICAL);
        metric.setGravity(Gravity.CENTER_HORIZONTAL | Gravity.BOTTOM);

        LinearLayout reading = new LinearLayout(context);
        reading.setOrientation(LinearLayout.HORIZONTAL);
        reading.setGravity(Gravity.CENTER);
        metric.addView(reading, new LinearLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, dp(36)));

        WeatherMetricIcon icon = new WeatherMetricIcon(context, iconKind);
        reading.addView(icon, new LinearLayout.LayoutParams(dp(22), dp(22)));
        TextView valueView = text(context, value, 18, TEXT_PRIMARY);
        valueView.setIncludeFontPadding(false);
        LinearLayout.LayoutParams valueParams = new LinearLayout.LayoutParams(
                0, LayoutParams.WRAP_CONTENT, 1f);
        valueParams.leftMargin = dp(3);
        reading.addView(valueView, valueParams);

        TextView labelView = text(context, label, 14, TEXT_SECONDARY);
        labelView.setGravity(Gravity.CENTER);
        labelView.setIncludeFontPadding(false);
        LinearLayout.LayoutParams labelParams = new LinearLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        labelParams.bottomMargin = dp(4);
        metric.addView(labelView, labelParams);

        if (iconKind == WeatherMetricIcon.HUMIDITY) {
            mWeatherHumidity = valueView;
        } else if (iconKind == WeatherMetricIcon.WIND) {
            mWeatherWind = valueView;
        } else {
            mWeatherAqi = valueView;
        }
        return metric;
    }

    /** 手动刷新天气（卡片点击 / 长按）。失败时保留旧值，仅底栏降级。 */
    public void refreshWeather() {
        if (mWeatherSource == null) {
            removeCallbacks(mStartWeatherSource);
            startWeatherSource();
            return;
        }
        mWeatherSource.refresh();
    }

    private void applyWeather(WeatherSource.Snapshot s) {
        if (s == null) {
            return;
        }
        boolean known = s.temp != Integer.MIN_VALUE;
        mWeatherTemp.setText(known ? s.temp + "°" : "--°");
        String weather = s.weather.length() > 0 ? s.weather : "天气";
        String city = s.city.length() > 0 && !WeatherSource.blankCity(s.city) ? s.city : "定位中";
        mWeatherCity.setText(city);
        mWeatherCondition.setText(weather);
        // 图标分档由 WeatherSource 解析（模拟覆盖 > Open-Meteo 天气码 > 中文关键词）。
        mWeatherIcon.setKind(s.kind);
        // 天气卡固定采用参考图的云+太阳描边图形；实时文字仍来自 API。
        mWeatherIcon.useOutlinedStyle();

        mWeatherHumidity.setText(s.humidity.length() > 0 ? s.humidity : "--%");
        mWeatherWind.setText(s.wind.length() > 0 ? s.wind : "--");
        mWeatherAqi.setText(s.aqi.length() > 0 ? aqiLabel(s.aqi) : "优 --");

        String time = s.time.length() > 0 ? s.time : "--:--";
        String status;
        if (s.refreshing) {
            status = known ? "正在更新…" : "正在获取天气…";
        } else if (s.origin == WeatherSource.ORIGIN_LIVE) {
            status = "实时 · " + time + " 更新";
        } else if (s.origin == WeatherSource.ORIGIN_LIVE_BACKUP) {
            status = "实时(备源) · " + time + " 更新";
        } else if (s.origin == WeatherSource.ORIGIN_CACHE) {
            status = "离线缓存 · " + time;
        } else {
            status = "暂无天气数据 · 点击重试";
        }
        if (s.simulated) {
            status = "模拟 · " + status;
        }
        if (s.origin == WeatherSource.ORIGIN_LIVE_BACKUP) {
            status += " · " + (s.provider.length() > 0 ? s.provider : "API");
        }
        mCards[WEATHER].setContentDescription(mWeatherCity.getText() + " "
                + mWeatherTemp.getText() + " " + mWeatherCondition.getText() + " "
                + "湿度 " + mWeatherHumidity.getText() + " "
                + "风速 " + mWeatherWind.getText() + " AQI " + mWeatherAqi.getText()
                + " " + status);
    }

    private static String aqiLabel(String value) {
        try {
            int aqi = Integer.parseInt(value.trim());
            if (aqi <= 50) return "优 " + aqi;
            if (aqi <= 100) return "良 " + aqi;
            return value.trim();
        } catch (NumberFormatException ignored) {
            return value.trim();
        }
    }

    // ------------------------------------------------------------------ 空调

    private static final class AcTemperatureView extends TextView {
        private final Paint measurePaint = new Paint();

        AcTemperatureView(Context context) {
            super(context);
            setGravity(Gravity.CENTER);
            setIncludeFontPadding(false);
            setMaxLines(1);
            setText("--");
        }

        @Override
        protected void onTextChanged(CharSequence text, int start, int before, int count) {
            super.onTextChanged(text, start, before, count);
            requestLayout();
        }

        @Override
        protected void onMeasure(int widthSpec, int heightSpec) {
            String value = getText().toString();
            measurePaint.set(getPaint());
            measurePaint.setTextSize(60f);
            // 在左边为右侧的度数符号留出等宽空间，让数字始终居中。
            float degree = value.endsWith("°") ? measurePaint.measureText("°") : 0f;
            float required = measurePaint.measureText(value) + degree;
            int width = MeasureSpec.getSize(widthSpec);
            float scale = width > 2 && required > width - 2 ? (width - 2) / required : 1f;
            setTextSize(TypedValue.COMPLEX_UNIT_PX, 60f * scale);
            setPadding((int) (degree * scale), 0, 0, 0);
            super.onMeasure(widthSpec, heightSpec);
        }
    }

    /**
     * 无标题空调卡（317 × 252）：主体 = 圆形「−」+ 主驾大号温度 + 圆形「+」，下方一行「车内 xx° · 自动」；
     * 细分隔线下底栏左「风量 + 8 档圆点 + 数值」右「出风模式」。数据与原厂判断规则见 {@link AcSource}。
     * 点击卡片空白处打开空调应用。
     */
    private View buildAcCard(Context context) {
        LinearLayout card = newCard();
        card.setPadding(dp(18), dp(14), dp(18), dp(12));

        LinearLayout body = new LinearLayout(context);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setGravity(Gravity.CENTER_VERTICAL);
        card.addView(body, new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout hero = new LinearLayout(context);
        hero.setOrientation(LinearLayout.HORIZONTAL);
        hero.setGravity(Gravity.CENTER_VERTICAL);
        body.addView(hero, new LinearLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));

        mAcMinus = new GlyphView(context, GlyphView.MINUS, 0x33FFFFFF);
        hero.addView(mAcMinus, new LinearLayout.LayoutParams(dp(56), dp(56)));
        hero.setBaselineAligned(false);
        mAcTemp = new AcTemperatureView(context);
        mAcTemp.setTag(TAG_TEXT_PRIMARY);
        hero.addView(mAcTemp, new LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f));
        mAcPlus = new GlyphView(context, GlyphView.PLUS, 0x33FFFFFF);
        hero.addView(mAcPlus, new LinearLayout.LayoutParams(dp(56), dp(56)));

        mAcSub = text(context, "", 17, TEXT_SECONDARY);
        mAcSub.setGravity(Gravity.CENTER);
        mAcSub.setEllipsize(android.text.TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams subParams = new LinearLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        subParams.topMargin = dp(12);
        body.addView(mAcSub, subParams);

        View divider = new View(context);
        divider.setTag(TAG_DIVIDER);
        divider.setBackgroundColor(mPalette != null ? mPalette.cardStroke : 0x1FFFFFFF);
        LinearLayout.LayoutParams dividerParams = new LinearLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, dp(1));
        dividerParams.topMargin = dp(8);
        dividerParams.bottomMargin = dp(10);
        card.addView(divider, dividerParams);

        LinearLayout footer = new LinearLayout(context);
        footer.setOrientation(LinearLayout.HORIZONTAL);
        footer.setGravity(Gravity.CENTER_VERTICAL);
        card.addView(footer, new LinearLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        footer.addView(text(context, "风量", 15, TEXT_MUTED));
        // Factory WTFanSpeedBar: 8 ascending bars (wind_select / wind_unselect), not a dot row.
        mAcFanBars = new FanSpeedBars(context);
        LinearLayout.LayoutParams barsParams = new LinearLayout.LayoutParams(
                LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
        barsParams.leftMargin = dp(8);
        footer.addView(mAcFanBars, barsParams);
        mAcFan = text(context, "--", 17, TEXT_PRIMARY);
        LinearLayout.LayoutParams fanParams = new LinearLayout.LayoutParams(
                0, LayoutParams.WRAP_CONTENT, 1f);
        fanParams.leftMargin = dp(8);
        footer.addView(mAcFan, fanParams);
        // 出风模式：原厂 setWindOrCircle() 图标（浅色 56×56，无需着色），居中不拉伸，底栏高度不变。
        mAcModeIcon = new ImageView(context);
        mAcModeIcon.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        mAcModeIcon.setAdjustViewBounds(false);
        mAcModeIcon.setVisibility(View.GONE);
        // 56 px box cropped the 56 px source to 22 px of ink; a 40 px box keeps the glyph legible.
        footer.addView(mAcModeIcon, new LinearLayout.LayoutParams(dp(40), dp(40)));
        // 内/外循环：原厂 AirConditionPanel 的循环位（air_circle_inside / outside）图标，紧跟在
        // 出风模式右侧，与浮层同一顺序；未知时整格隐藏，不占宽度。
        mAcCircleIcon = new ImageView(context);
        mAcCircleIcon.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        mAcCircleIcon.setAdjustViewBounds(false);
        mAcCircleIcon.setVisibility(View.GONE);
        LinearLayout.LayoutParams circleParams = new LinearLayout.LayoutParams(dp(40), dp(40));
        circleParams.leftMargin = dp(4);
        footer.addView(mAcCircleIcon, circleParams);

        mAcMinus.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                if (mAcSource != null) {
                    mAcSource.adjustTemp(false);
                }
            }
        });
        mAcPlus.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                if (mAcSource != null) {
                    mAcSource.adjustTemp(true);
                }
            }
        });
        card.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                CarAppLauncher.launch(getContext(), CarApps.TILE_AC);
            }
        });
        applyAc(null);
        return card;
    }

    private void applyAc(AcSource.Snapshot s) {
        mAcSnapshot = s;
        boolean valid = s != null && s.valid;
        boolean on = valid && s.on;
        setTextIfChanged(mAcTemp, AcSource.tempText(s));
        int primary = mPalette != null ? mPalette.textPrimary : TEXT_PRIMARY;
        int secondary = mPalette != null ? mPalette.textSecondary : TEXT_SECONDARY;
        mAcTemp.setTextColor(on ? primary : secondary);
        // 到限 / 无数据时按钮置灰且不可点（规则同原厂 setPlusClick / setReduceClick）。
        boolean up = AcSource.canIncrease(s);
        boolean down = AcSource.canDecrease(s);
        mAcPlus.setEnabled(up);
        mAcPlus.setAlpha(up ? 1f : 0.3f);
        mAcMinus.setEnabled(down);
        mAcMinus.setAlpha(down ? 1f : 0.3f);

        String sub;
        if (!valid) {
            sub = "空调未连接";
        } else if (!on) {
            sub = "空调已关闭";
        } else {
            StringBuilder b = new StringBuilder();
            b.append(AcSource.hasInside(s)
                    ? String.format(Locale.US, "车内 %.1f°", s.insideTemp) : "主驾");
            b.append(AcSource.isAuto(s) ? " · 自动" : " · 手动");
            sub = b.toString();
        }
        if (!sub.equals(mAcSubShown)) {
            mAcSubShown = sub;
            mAcSub.setText(sub);
        }

        int level = AcSource.windLevel(s);
        // The wind level is a live signal, not a function of the on/off switch: with the factory
        // HVAC reporting frontMain=OFF the bars still have to show the level the car sent.
        mAcFanBars.setLevel(level);
        if (!mAcFanCleared) {
            mAcFan.setText("");
            mAcFanCleared = true;
        }
        String mode = AcSource.windModeLabel(s);
        int modeIcon = on ? AcSource.windModeIcon(s) : 0;
        int modeTint = mPalette != null ? mPalette.textPrimary : 0xFFF4F7FC;
        if (modeIcon != 0) {
            if (mAcModeIconRes != modeIcon) {
                mAcModeIcon.setImageResource(modeIcon);
                mAcModeIconRes = modeIcon;
            }
            if (mAcModeTint != modeTint) {
                mAcModeIcon.setColorFilter(modeTint, android.graphics.PorterDuff.Mode.SRC_IN);
                mAcModeTint = modeTint;
            }
            if (mAcModeIcon.getVisibility() != View.VISIBLE) {
                mAcModeIcon.setVisibility(View.VISIBLE);
            }
        } else if (mAcModeIconRes != 0 || mAcModeIcon.getVisibility() != View.GONE) {
            mAcModeIcon.setImageDrawable(null);
            mAcModeIconRes = 0;
            mAcModeTint = Integer.MIN_VALUE;
            mAcModeIcon.setVisibility(View.GONE);
        }
        mAcModeIcon.setContentDescription(mode == null ? "出风模式" : "出风模式：" + mode);

        // 内/外循环：原厂 air_circle_inside / air_circle_outside，无着色（浅色成品图）。
        String circle = AcSource.circleLabel(s);
        int circleIcon = on ? AcSource.circleIcon(s) : 0;
        if (circleIcon != 0) {
            if (mAcCircleIconRes != circleIcon) {
                mAcCircleIcon.setImageResource(circleIcon);
                mAcCircleIconRes = circleIcon;
            }
            if (mAcCircleIcon.getVisibility() != View.VISIBLE) {
                mAcCircleIcon.setVisibility(View.VISIBLE);
            }
        } else if (mAcCircleIconRes != 0 || mAcCircleIcon.getVisibility() != View.GONE) {
            mAcCircleIcon.setImageDrawable(null);
            mAcCircleIconRes = 0;
            mAcCircleIcon.setVisibility(View.GONE);
        }
        mAcCircleIcon.setContentDescription(circle == null ? "循环模式" : "循环模式：" + circle);
        if (mCards[AC] != null) {
            mCards[AC].setContentDescription("空调 " + mAcTemp.getText() + " " + sub
                    + " 风量 " + level + " " + (mode == null ? "" : mode)
                    + (circle == null ? "" : " " + circle)
                    + (valid && !s.real ? " 模拟" : ""));
        }
    }

    // ------------------------------------------------------------------ 媒体

    /** Application header, metadata beside artwork, full-width progress and five controls. */
    private View buildMediaCard(Context context) {
        LinearLayout card = newCard();
        card.setPadding(dp(28), dp(20), dp(28), dp(18));

        LinearLayout header = new LinearLayout(context);
        header.setGravity(Gravity.CENTER_VERTICAL);
        mMediaAppIcon = new ImageView(context);
        mMediaAppIcon.setImageResource(R.drawable.ic_oem_qqmusic);
        GradientDrawable appIconBackground = new GradientDrawable();
        appIconBackground.setColor(Color.WHITE);
        appIconBackground.setCornerRadius(dp(5));
        mMediaAppIcon.setBackgroundDrawable(appIconBackground);
        mMediaAppIcon.setPadding(dp(2), dp(2), dp(2), dp(2));
        header.addView(mMediaAppIcon, new LinearLayout.LayoutParams(dp(30), dp(30)));
        mMediaAppName = text(context, "QQ音乐", 22, TEXT_PRIMARY);
        mMediaAppName.setIncludeFontPadding(false);
        LinearLayout.LayoutParams appNameParams = new LinearLayout.LayoutParams(
                0, LayoutParams.WRAP_CONTENT, 1f);
        appNameParams.leftMargin = dp(10);
        header.addView(mMediaAppName, appNameParams);
        card.addView(header, new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(34)));

        LinearLayout body = new LinearLayout(context);
        body.setGravity(Gravity.CENTER_VERTICAL);
        card.addView(body, new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f));
        LinearLayout metadata = new LinearLayout(context);
        metadata.setOrientation(LinearLayout.VERTICAL);
        metadata.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams metadataParams = new LinearLayout.LayoutParams(
                0, LayoutParams.MATCH_PARENT, 1f);
        metadataParams.rightMargin = dp(24);
        body.addView(metadata, metadataParams);

        mMediaTitle = text(context, "暂无播放", 28, TEXT_PRIMARY);
        mMediaTitle.setIncludeFontPadding(false);
        mMediaTitle.setEllipsize(android.text.TextUtils.TruncateAt.END);
        metadata.addView(mMediaTitle, new LinearLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        mMediaArtist = text(context, "未在播放", 18, TEXT_SECONDARY);
        mMediaArtist.setIncludeFontPadding(false);
        mMediaArtist.setEllipsize(android.text.TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams artistParams = new LinearLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        artistParams.topMargin = dp(10);
        metadata.addView(mMediaArtist, artistParams);

        FrameLayout cover = new MediaCoverFrame(context, dp(10));
        cover.setTag("media_cover_well");
        cover.setBackgroundDrawable(GlassSurface.forInset(
                mPalette != null ? mPalette : CarDeckTheme.current(context), dp(10)));
        mMediaCover = new ImageView(context);
        mMediaCover.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        mMediaCover.setImageResource(CarApps.TILE_MUSIC.icon);
        mMediaCover.setContentDescription("专辑封面");
        cover.addView(mMediaCover, new FrameLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
        body.addView(cover, new LinearLayout.LayoutParams(dp(96), dp(96)));

        mMediaBar = new SeekView(context);
        card.addView(mMediaBar, new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(24)));

        LinearLayout controls = new LinearLayout(context);
        controls.setGravity(Gravity.CENTER);
        card.addView(controls, new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(64)));
        mMediaFavorite = new GlyphView(context, GlyphView.HEART, Color.TRANSPARENT);
        mMediaFavorite.setContentDescription("在音乐应用中收藏");
        mMediaPrev = new GlyphView(context, GlyphView.PREV, Color.TRANSPARENT);
        mMediaPrev.setContentDescription("上一曲");
        mMediaPlay = new GlyphView(context, GlyphView.PLAY, BUTTON_BLUE);
        mMediaNext = new GlyphView(context, GlyphView.NEXT, Color.TRANSPARENT);
        mMediaNext.setContentDescription("下一曲");
        mMediaQueue = new GlyphView(context, GlyphView.QUEUE, Color.TRANSPARENT);
        mMediaQueue.setContentDescription("打开音乐应用播放列表");
        View[] buttons = {mMediaFavorite, mMediaPrev, mMediaPlay, mMediaNext, mMediaQueue};
        for (View button : buttons) {
            FrameLayout slot = new FrameLayout(context);
            int size = button == mMediaPlay ? dp(48) : dp(40);
            slot.addView(button, new FrameLayout.LayoutParams(size, size, Gravity.CENTER));
            controls.addView(slot, new LinearLayout.LayoutParams(0, LayoutParams.MATCH_PARENT, 1f));
        }

        mMediaPrev.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                handleMediaSkipClick(false);
            }
        });
        mMediaNext.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                handleMediaSkipClick(true);
            }
        });
        mMediaPlay.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                handleMediaPlayPauseClick();
            }
        });
        mMediaBar.setListener(new SeekView.Listener() {
            @Override
            public void onSeekMove(float fraction) {
                MediaSource.Snapshot s = mActiveThirdPartyShowing ? null : mMediaSnapshot;
                if (s != null && s.durationMs > 0) {
                    mDescribedSecond = -1;
                    mMediaBar.setContentDescription(MediaSource.formatTime(
                            (long) (fraction * s.durationMs)) + "/" + MediaSource.formatTime(s.durationMs));
                }
            }

            @Override
            public void onSeekEnd(float fraction) {
                MediaSource.Snapshot s = mActiveThirdPartyShowing ? null : mMediaSnapshot;
                if (Float.isNaN(fraction) || s == null || s.durationMs <= 0) {
                    tickMedia();
                    return;
                }
                long target = (long) (fraction * s.durationMs);
                // 本地先行：立即按目标位置显示，等数据源回读覆盖。
                s.positionMs = target;
                s.sampledAt = android.os.SystemClock.elapsedRealtime();
                if (mMediaSource != null) {
                    mMediaSource.seekTo(target);
                }
                tickMedia();
            }
        });
        OnClickListener openMediaApp = new OnClickListener() {
            @Override
            public void onClick(View v) {
                if (mActiveThirdPartyShowing && mActiveThirdPartyPkg.length() > 0) {
                    // The card wears the active third-party app's identity, so the tap opens it.
                    launchMediaPackage(mActiveThirdPartyPkg);
                    return;
                }
                boolean radio = !mActiveThirdPartyShowing && mMediaSnapshot != null
                        && mMediaSnapshot.origin == MediaSource.ORIGIN_RADIO;
                CarAppLauncher.launch(getContext(),
                        radio ? CarApps.TILE_RADIO : CarApps.TILE_MUSIC);
            }
        };
        cover.setOnClickListener(openMediaApp);
        header.setOnClickListener(openMediaApp);
        mMediaFavorite.setOnClickListener(openMediaApp);
        mMediaQueue.setOnClickListener(openMediaApp);
        card.setOnClickListener(openMediaApp);
        applyMedia(null);
        return card;
    }

    /** Pure resolved media card model, extracted so arbitration and UI state are unit-testable. */
    static final class ResolvedMedia {
        boolean thirdParty;
        String thirdPartyPkg = "";
        com.android.systemui.media.MediaNoticeHub.State thirdPartyState;
        boolean isRadio;
        boolean isBluetooth;
        boolean hasTrack;
        String title = "";
        String artist = "";
        Bitmap art;
        boolean playing;
        long durationMs;
    }

    private static boolean sameTitle(com.android.systemui.media.MediaNoticeHub.State notice,
            MediaSource.Snapshot oem) {
        return notice != null && oem != null
                && notice.title != null && notice.title.length() > 0
                && notice.title.equals(oem.title);
    }

    /**
     * Arbitrates between actively playing media, the session's last actively playing player,
     * and the user's configured default media app ({@code pickedPkg}).
     *
     * <p>Rules:
     * <ol>
     *   <li><b>Active playback always wins</b>: whichever player is actually playing right now
     *       (QQ音乐, 酷我, 酷狗, Bluetooth, Radio, ...) takes over BOTH display and controls,
     *       even if another app is configured as the default.</li>
     *   <li><b>Pause keeps the active player</b>: pausing the currently playing app keeps the card
     *       bound to it so Play resumes it and Prev/Next still control it.</li>
     *   <li><b>Idle default</b>: when nothing has played yet (e.g. cold boot with stale paused OEM
     *       QQ音乐), a configured third-party default (like 酷我) never leaks OEM QQ音乐 metadata or
     *       album art.</li>
     * </ol>
     */
    static ResolvedMedia resolveMedia(
            String pickedPkg,
            MediaSource.Snapshot oem,
            com.android.systemui.media.MediaNoticeHub.State pickedNotice,
            com.android.systemui.media.MediaNoticeHub.State playingThirdParty,
            com.android.systemui.media.MediaNoticeHub.State latestThirdParty,
            com.android.systemui.media.MediaNoticeHub.State anonymousRemote,
            boolean audioMusicActive,
            int lastActiveKind,
            com.android.systemui.media.MediaNoticeHub.State lastActiveThirdPartyState) {
        ResolvedMedia out = new ResolvedMedia();
        String picked = pickedPkg == null ? "" : pickedPkg.trim();
        boolean pickedIsThirdParty = picked.length() > 0 && !OEM_MUSIC_PKG.equals(picked);
        boolean oemPlaying = oem != null && oem.playing;
        boolean oemHasTrack = oem != null && oem.hasTrack();
        boolean thirdPartyAudioActive = audioMusicActive && !oemPlaying;

        // 1. Active playback always takes over both display and controls.
        if (playingThirdParty != null && playingThirdParty.hasTrack()) {
            boolean anonymousMatchesOem = playingThirdParty.pkg.length() == 0
                    && sameTitle(playingThirdParty, oem);
            if (!anonymousMatchesOem && (!oemPlaying || playingThirdParty.fromRemoteControl)) {
                fillFromThirdParty(out, playingThirdParty.pkg, playingThirdParty,
                        thirdPartyAudioActive);
                return out;
            }
        }
        if (oemPlaying) {
            fillFromOem(out, oem);
            return out;
        }
        if (pickedIsThirdParty && pickedNotice != null && pickedNotice.playing) {
            fillFromThirdParty(out, picked, pickedNotice, thirdPartyAudioActive);
            return out;
        }

        // 2. Nothing is actively playing: keep the player that was just playing so Pause → Resume
        //    and Prev/Next keep controlling the same player instead of snapping away.
        if (lastActiveKind == LAST_ACTIVE_OEM && oemHasTrack) {
            fillFromOem(out, oem);
            return out;
        }
        if (lastActiveKind == LAST_ACTIVE_THIRD_PARTY
                && lastActiveThirdPartyState != null && lastActiveThirdPartyState.hasTrack()) {
            fillFromThirdParty(out, lastActiveThirdPartyState.pkg, lastActiveThirdPartyState,
                    thirdPartyAudioActive);
            return out;
        }
        if (latestThirdParty != null && latestThirdParty.hasTrack()
                && latestThirdParty.fromRemoteControl) {
            boolean anonymousMatchesOem = latestThirdParty.pkg.length() == 0
                    && sameTitle(latestThirdParty, oem);
            if (!anonymousMatchesOem) {
                fillFromThirdParty(out, latestThirdParty.pkg, latestThirdParty,
                        thirdPartyAudioActive);
                return out;
            }
        }

        // 3. Idle default: show the user's configured default app (never leaking stale paused OEM
        //    QQ音乐 when a third-party default like 酷我 is configured).
        if (pickedIsThirdParty) {
            com.android.systemui.media.MediaNoticeHub.State notice = pickedNotice;
            if ((notice == null || !notice.hasTrack())
                    && anonymousRemote != null && anonymousRemote.hasTrack()
                    && !sameTitle(anonymousRemote, oem)) {
                notice = anonymousRemote;
            }
            fillFromThirdParty(out, picked, notice, thirdPartyAudioActive);
            return out;
        }

        // 4. "跟随系统" or explicitly picked com.wt.music.
        if (picked.length() == 0 && latestThirdParty != null && latestThirdParty.hasTrack()
                && (!oemHasTrack || thirdPartyAudioActive)) {
            boolean anonymousMatchesOem = latestThirdParty.pkg.length() == 0
                    && sameTitle(latestThirdParty, oem);
            if (!anonymousMatchesOem) {
                fillFromThirdParty(out, latestThirdParty.pkg, latestThirdParty,
                        thirdPartyAudioActive);
                return out;
            }
        }
        if (oemHasTrack) {
            fillFromOem(out, oem);
            return out;
        }
        if (OEM_MUSIC_PKG.equals(picked) && pickedNotice != null && pickedNotice.hasTrack()) {
            fillFromThirdParty(out, picked, pickedNotice, thirdPartyAudioActive);
            return out;
        }
        fillFromOem(out, oem);
        return out;
    }

    private static void fillFromThirdParty(ResolvedMedia out, String pkg,
            com.android.systemui.media.MediaNoticeHub.State notice,
            boolean thirdPartyAudioActive) {
        out.thirdParty = true;
        out.thirdPartyPkg = pkg == null ? "" : pkg;
        out.thirdPartyState = notice;
        if (notice != null && notice.hasTrack()) {
            out.hasTrack = true;
            out.title = notice.title;
            out.artist = notice.artist == null ? "" : notice.artist;
            out.art = notice.art;
            out.durationMs = notice.durationMs;
            out.playing = notice.playingAuthoritative
                    ? notice.playing : (notice.playing || thirdPartyAudioActive);
        } else {
            out.hasTrack = false;
            out.title = "";
            out.artist = "";
            out.art = null;
            out.durationMs = 0L;
            out.playing = (notice != null && notice.playing) || thirdPartyAudioActive;
        }
    }

    private static void fillFromOem(ResolvedMedia out, MediaSource.Snapshot oem) {
        out.thirdParty = false;
        out.thirdPartyPkg = "";
        out.thirdPartyState = null;
        out.isRadio = oem != null && oem.origin == MediaSource.ORIGIN_RADIO;
        out.isBluetooth = oem != null && oem.origin == MediaSource.ORIGIN_BT;
        out.hasTrack = oem != null && oem.hasTrack();
        out.title = out.hasTrack ? oem.title : "";
        out.artist = out.hasTrack && oem.artist != null ? oem.artist : "";
        out.art = oem != null ? oem.art : null;
        out.playing = oem != null && oem.playing;
        out.durationMs = oem != null ? oem.durationMs : 0L;
    }

    private void handleMediaSkipClick(boolean forward) {
        if (mActiveThirdPartyShowing) {
            int code = forward ? android.view.KeyEvent.KEYCODE_MEDIA_NEXT
                    : android.view.KeyEvent.KEYCODE_MEDIA_PREVIOUS;
            if (mActiveThirdPartyPkg.length() > 0) {
                com.android.systemui.media.MediaKeySender.sendTo(getContext(),
                        mActiveThirdPartyPkg, code);
            } else if (forward) {
                com.android.systemui.media.MediaKeySender.next(getContext());
            } else {
                com.android.systemui.media.MediaKeySender.previous(getContext());
            }
        } else if (mMediaSource != null) {
            mMediaSource.skip(forward);
        }
    }

    private void handleMediaPlayPauseClick() {
        boolean targetPlaying = !mMediaShownPlaying;
        mHasOptimisticPlay = true;
        mOptimisticPlaying = targetPlaying;
        mOptimisticUntilMs = android.os.SystemClock.uptimeMillis()
                + OPTIMISTIC_PLAY_HOLD_MS;
        applyMediaPlayVisual(targetPlaying);
        if (mActiveThirdPartyShowing) {
            sendThirdPartyPlayPause(mActiveThirdPartyPkg, targetPlaying);
        } else if (mMediaSource != null) {
            mMediaSource.playPause();
        }
        removeCallbacks(mReconcileMediaPlay);
        postDelayed(mReconcileMediaPlay, 600L);
        postDelayed(mReconcileMediaPlay, OPTIMISTIC_PLAY_HOLD_MS + 100L);
    }

    private boolean isAudioMusicActive() {
        try {
            if (mAudioManager == null) {
                mAudioManager = (android.media.AudioManager)
                        getContext().getSystemService(Context.AUDIO_SERVICE);
            }
            return mAudioManager != null && mAudioManager.isMusicActive();
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void setMediaAppIconResourceIfChanged(int resId) {
        if (mShownAppIconDrawable != null || mShownAppIconRes != resId) {
            mShownAppIconDrawable = null;
            mShownAppIconRes = resId;
            mMediaAppIcon.setImageResource(resId);
        }
    }

    private void setMediaAppIconDrawableIfChanged(android.graphics.drawable.Drawable drawable) {
        if (mShownAppIconDrawable != drawable) {
            mShownAppIconDrawable = drawable;
            mShownAppIconRes = Integer.MIN_VALUE;
            mMediaAppIcon.setImageDrawable(drawable);
        }
    }

    private void syncMediaStateCrossProcess(String title, String artist,
            long positionMs, long durationMs, boolean playing) {
        if (mPreviewMode) {
            return;
        }
        long posSec = Math.max(0L, positionMs) / 1000L;
        String sig = title + "|" + artist + "|" + playing + "|" + durationMs + "|" + posSec;
        if (sig.equals(mLastSyncedMediaSig)) {
            return;
        }
        try {
            android.content.Context ctx = getContext();
            android.content.Intent intent = new android.content.Intent(
                    com.android.systemui.CarDeckActions.ACTION_MEDIA_STATE_SYNC);
            intent.setPackage(ctx.getPackageName());
            intent.putExtra(com.android.systemui.CarDeckActions.EXTRA_MEDIA_TITLE, title);
            intent.putExtra(com.android.systemui.CarDeckActions.EXTRA_MEDIA_ARTIST, artist);
            intent.putExtra(com.android.systemui.CarDeckActions.EXTRA_MEDIA_POS,
                    Math.max(0L, positionMs));
            intent.putExtra(com.android.systemui.CarDeckActions.EXTRA_MEDIA_DURATION,
                    Math.max(0L, durationMs));
            intent.putExtra(com.android.systemui.CarDeckActions.EXTRA_MEDIA_PLAYING, playing);
            ctx.sendBroadcast(intent);
            mLastSyncedMediaSig = sig;
        } catch (Throwable ignored) {
            // SystemUI module may not be present in desktop-only builds.
        }
    }

    private void applyMediaPlayVisual(boolean playing) {
        mMediaShownPlaying = playing;
        mMediaPlay.setKind(playing ? GlyphView.PAUSE : GlyphView.PLAY);
        mMediaPlay.setContentDescription(playing ? "暂停" : "播放");
        updateMediaDescription();
    }

    private void applyMedia(MediaSource.Snapshot s) {
        mMediaSnapshot = s;
        ensureMediaAppIdentity();
        com.android.systemui.media.MediaNoticeHub.State pickedNotice = mMediaAppPkg.length() > 0
                ? com.android.systemui.media.MediaNoticeHub.stateFor(mMediaAppPkg) : null;
        com.android.systemui.media.MediaNoticeHub.State playingThirdParty =
                com.android.systemui.media.MediaNoticeHub.latestPlayingThirdParty(OEM_MUSIC_PKG);
        com.android.systemui.media.MediaNoticeHub.State latestThirdParty =
                com.android.systemui.media.MediaNoticeHub.latestThirdParty(OEM_MUSIC_PKG);
        com.android.systemui.media.MediaNoticeHub.State anonymousRemote =
                com.android.systemui.media.MediaNoticeHub.anonymousRemoteState();
        com.android.systemui.media.MediaNoticeHub.State lastActiveThirdPartyState =
                mLastActiveMediaKind == LAST_ACTIVE_THIRD_PARTY && mLastActiveThirdPartyPkg.length() > 0
                        ? com.android.systemui.media.MediaNoticeHub.stateFor(mLastActiveThirdPartyPkg)
                        : null;

        boolean needAudioCheck = (mMediaAppPkg.length() > 0 && !OEM_MUSIC_PKG.equals(mMediaAppPkg))
                || playingThirdParty != null || latestThirdParty != null
                || lastActiveThirdPartyState != null;
        boolean audioActive = needAudioCheck && isAudioMusicActive();

        ResolvedMedia r = resolveMedia(mMediaAppPkg, s, pickedNotice, playingThirdParty,
                latestThirdParty, anonymousRemote, audioActive,
                mLastActiveMediaKind, lastActiveThirdPartyState);

        if (r.playing) {
            if (r.thirdParty) {
                mLastActiveMediaKind = LAST_ACTIVE_THIRD_PARTY;
                mLastActiveThirdPartyPkg = r.thirdPartyPkg;
            } else {
                mLastActiveMediaKind = LAST_ACTIVE_OEM;
                mLastActiveThirdPartyPkg = "";
            }
        }

        mActiveThirdPartyShowing = r.thirdParty;
        mActiveThirdPartyPkg = r.thirdPartyPkg;
        mActiveThirdPartyState = r.thirdPartyState;

        String appLabel;
        android.graphics.drawable.Drawable appDrawable = null;
        if (r.isRadio) {
            appLabel = "收音机";
        } else if (r.isBluetooth) {
            appLabel = "蓝牙音乐";
        } else if (r.thirdParty) {
            if (r.thirdPartyPkg.length() > 0 && r.thirdPartyPkg.equals(mMediaAppPkg)) {
                appLabel = mMediaAppLabel.length() > 0 ? mMediaAppLabel : r.thirdPartyPkg;
                appDrawable = mMediaAppDrawable;
            } else if (r.thirdPartyPkg.length() > 0) {
                ensureDynamicMediaIdentity(r.thirdPartyPkg);
                appLabel = mDynamicMediaLabel.length() > 0 ? mDynamicMediaLabel : r.thirdPartyPkg;
                appDrawable = mDynamicMediaDrawable;
            } else {
                appLabel = "音乐";
            }
        } else {
            appLabel = "QQ音乐";
        }
        setTextIfChanged(mMediaAppName, appLabel);
        if (r.isRadio) {
            setMediaAppIconResourceIfChanged(CarApps.TILE_RADIO.icon);
        } else if (r.isBluetooth) {
            setMediaAppIconResourceIfChanged(CarApps.TILE_MUSIC.icon);
        } else if (r.thirdParty) {
            if (appDrawable != null) {
                setMediaAppIconDrawableIfChanged(appDrawable);
            } else {
                setMediaAppIconResourceIfChanged(CarApps.TILE_MUSIC.icon);
            }
        } else {
            setMediaAppIconResourceIfChanged(R.drawable.ic_oem_qqmusic);
        }

        boolean playing = r.playing;
        if (mHasOptimisticPlay) {
            long now = android.os.SystemClock.uptimeMillis();
            if (r.playing == mOptimisticPlaying) {
                mHasOptimisticPlay = false;
            } else if (now < mOptimisticUntilMs) {
                playing = mOptimisticPlaying;
            } else {
                mHasOptimisticPlay = false;
            }
        }

        String title = r.hasTrack ? r.title : "暂无播放";
        String artist;
        if (r.thirdParty) {
            artist = r.artist.length() > 0 ? r.artist
                    : (playing ? "正在播放" : (r.hasTrack ? "已暂停" : "未在播放"));
        } else {
            artist = r.hasTrack && r.artist.length() > 0 ? r.artist
                    : r.hasTrack ? "未知艺术家" : "未在播放";
        }
        setTextIfChanged(mMediaTitle, title);
        setTextIfChanged(mMediaArtist, artist);

        if (r.art != null) {
            if (mShownArt != r.art) {
                mMediaCover.setScaleType(ImageView.ScaleType.CENTER_CROP);
                mMediaCover.setImageBitmap(r.art);
                mShownArt = r.art;
                mShownFallbackIcon = Integer.MIN_VALUE;
            }
        } else {
            int icon = r.isRadio ? CarApps.TILE_RADIO.icon : CarApps.TILE_MUSIC.icon;
            if (mShownArt != null || mShownFallbackIcon != icon) {
                mMediaCover.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
                mMediaCover.setImageResource(icon);
                mShownArt = null;
                mShownFallbackIcon = icon;
            }
        }

        boolean seekable = !r.thirdParty && r.hasTrack && r.durationMs > 0;
        mMediaBar.setEnabled(seekable);
        boolean canSkip = r.hasTrack || r.thirdParty;
        mMediaPrev.setEnabled(canSkip);
        mMediaPrev.setAlpha(canSkip ? 1f : 0.3f);
        mMediaNext.setEnabled(canSkip);
        mMediaNext.setAlpha(canSkip ? 1f : 0.3f);
        applyMediaPlayVisual(playing);
        long syncPos = currentMediaPosition(android.os.SystemClock.elapsedRealtime());
        syncMediaStateCrossProcess(r.hasTrack ? r.title : "", r.hasTrack ? artist : "",
                syncPos, r.durationMs, playing);
        tickMedia();
    }

    private long currentMediaPosition(long now) {
        if (!mActiveThirdPartyShowing) {
            return mMediaSnapshot == null ? 0L : mMediaSnapshot.positionAt(now);
        }
        com.android.systemui.media.MediaNoticeHub.State st = mActiveThirdPartyState;
        return st == null ? 0L : com.android.systemui.media.MediaStateHub.playbackPosition(
                st.positionMs, st.durationMs, mMediaShownPlaying, st.sampledAt, now);
    }

    /** 刷新进度条 + 当前时间；播放中且未在拖动时每 500 ms 重排一次。 */
    private void tickMedia() {
        removeCallbacks(mMediaTicker);
        if (!mPageActive || mQuietWhileSwiping || mPaused) return;
        if (!mMediaBar.isDragging()) {
            long now = android.os.SystemClock.elapsedRealtime();
            long pos = currentMediaPosition(now);
            long dur = 0L;
            if (mActiveThirdPartyShowing) {
                com.android.systemui.media.MediaNoticeHub.State st = mActiveThirdPartyState;
                if (st != null && st.durationMs > 0) {
                    dur = st.durationMs;
                }
            } else if (mMediaSnapshot != null) {
                dur = mMediaSnapshot.durationMs;
            }
            mMediaBar.setFraction(dur > 0 ? (float) pos / dur : 0f);
            if (mDescribedSecond != pos / 1000L || mDescribedDuration != dur) {
                mDescribedSecond = pos / 1000L;
                mDescribedDuration = dur;
                mMediaBar.setContentDescription(MediaSource.formatTime(pos) + "/"
                        + (dur > 0 ? MediaSource.formatTime(dur) : "--:--"));
                updateMediaDescription();
            }
        }
        boolean hasProgressTick = mMediaShownPlaying
                && ((!mActiveThirdPartyShowing && mMediaSnapshot != null)
                        || (mActiveThirdPartyShowing && mActiveThirdPartyState != null
                                && mActiveThirdPartyState.durationMs > 0));
        if (hasProgressTick && getWindowToken() != null) {
            postDelayed(mMediaTicker, 500);
        }
    }

    private void updateMediaDescription() {
        if (mCards[MEDIA] != null) {
            mCards[MEDIA].setContentDescription(mMediaTitle.getText() + " " + mMediaArtist.getText()
                    + " " + mMediaBar.getContentDescription()
                    + (mMediaShownPlaying ? " 播放中" : " 已暂停"));
        }
    }

    /** Package-private test hooks for media card UI verification. */
    void applyMediaForTest(MediaSource.Snapshot snapshot) {
        applyMedia(snapshot);
    }

    String getMediaAppNameForTest() {
        return mMediaAppName == null ? "" : mMediaAppName.getText().toString();
    }

    String getMediaTitleForTest() {
        return mMediaTitle == null ? "" : mMediaTitle.getText().toString();
    }

    String getMediaArtistForTest() {
        return mMediaArtist == null ? "" : mMediaArtist.getText().toString();
    }

    Bitmap getMediaCoverArtForTest() {
        return mShownArt;
    }

    boolean isMediaShowingPlayingForTest() {
        return mMediaShownPlaying
                && mMediaPlay != null
                && mMediaPlay.getContentDescription() != null
                && "暂停".equals(mMediaPlay.getContentDescription().toString());
    }

    View getMediaPlayButtonForTest() {
        return mMediaPlay;
    }

    boolean isActiveThirdPartyShowingForTest() {
        return mActiveThirdPartyShowing;
    }

    String getActiveThirdPartyPkgForTest() {
        return mActiveThirdPartyPkg;
    }

    /** Skips setText when the glyphs already match. API 19 relayouts on every setText. */
    private static void setTextIfChanged(TextView view, CharSequence next) {
        if (view == null) return;
        String incoming = next == null ? "" : next.toString();
        CharSequence current = view.getText();
        if (current != null && incoming.contentEquals(current)) return;
        view.setText(incoming);
    }

    // ------------------------------------------------------------------ 空调 / 媒体：自绘控件

    /** Rounded artwork clipping supported by the API 19 hardware renderer. */
    private static final class MediaCoverFrame extends FrameLayout {
        private final Path mClip = new Path();
        private final RectF mBounds = new RectF();
        private final float mRadius;

        MediaCoverFrame(Context context, float radius) {
            super(context);
            mRadius = radius;
        }

        @Override
        protected void onSizeChanged(int w, int h, int oldw, int oldh) {
            super.onSizeChanged(w, h, oldw, oldh);
            mBounds.set(0, 0, w, h);
            mClip.reset();
            mClip.addRoundRect(mBounds, mRadius, mRadius, Path.Direction.CW);
        }

        @Override
        protected void dispatchDraw(Canvas canvas) {
            int save = canvas.save();
            canvas.clipPath(mClip);
            super.dispatchDraw(canvas);
            canvas.restoreToCount(save);
        }
    }

    private static final class LocationPinView extends View {
        private final Paint mPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path mPath = new Path();

        LocationPinView(Context context) {
            super(context);
            mPaint.setColor(0xF2FFFFFF);
            mPaint.setStyle(Paint.Style.FILL);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float unit = Math.min(getWidth(), getHeight()) / 24f;
            float cx = getWidth() * 0.5f;
            float cy = getHeight() * 0.5f - unit * 3f;
            mPath.reset();
            mPath.moveTo(cx, cy - 7f * unit);
            mPath.cubicTo(cx - 4f * unit, cy - 7f * unit,
                    cx - 7f * unit, cy - 4f * unit, cx - 7f * unit, cy);
            mPath.cubicTo(cx - 7f * unit, cy + 4f * unit,
                    cx - 3.2f * unit, cy + 8f * unit, cx - 1.2f * unit, cy + 10f * unit);
            mPath.quadTo(cx, cy + 11.2f * unit, cx + 1.2f * unit, cy + 10f * unit);
            mPath.cubicTo(cx + 3.2f * unit, cy + 8f * unit,
                    cx + 7f * unit, cy + 4f * unit, cx + 7f * unit, cy);
            mPath.cubicTo(cx + 7f * unit, cy - 4f * unit,
                    cx + 4f * unit, cy - 7f * unit, cx, cy - 7f * unit);
            mPath.close();
            mPath.setFillType(Path.FillType.EVEN_ODD);
            mPath.addCircle(cx, cy, unit * 2.6f, Path.Direction.CW);
            canvas.drawPath(mPath, mPaint);
        }
    }

    private static final class WeatherMetricIcon extends View {
        static final int HUMIDITY = 0;
        static final int WIND = 1;
        static final int AQI = 2;

        private final int mKind;
        private final Paint mPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path mPath = new Path();
        private final RectF mArc = new RectF();

        WeatherMetricIcon(Context context, int kind) {
            super(context);
            mKind = kind;
            mPaint.setColor(0xF2FFFFFF);
            mPaint.setStrokeCap(Paint.Cap.ROUND);
            mPaint.setStrokeJoin(Paint.Join.ROUND);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float size = Math.min(getWidth(), getHeight());
            float u = size / 24f;
            float left = (getWidth() - size) * 0.5f;
            float top = (getHeight() - size) * 0.5f;
            mPaint.setStrokeWidth(2.1f * u);
            if (mKind == HUMIDITY) {
                mPaint.setStyle(Paint.Style.FILL);
                mPath.reset();
                mPath.moveTo(left + 12f * u, top + 2f * u);
                mPath.cubicTo(left + 9f * u, top + 7f * u,
                        left + 5f * u, top + 10f * u, left + 5f * u, top + 14f * u);
                mPath.cubicTo(left + 5f * u, top + 19f * u,
                        left + 8f * u, top + 22f * u, left + 12f * u, top + 22f * u);
                mPath.cubicTo(left + 16f * u, top + 22f * u,
                        left + 19f * u, top + 19f * u, left + 19f * u, top + 14f * u);
                mPath.cubicTo(left + 19f * u, top + 10f * u,
                        left + 15f * u, top + 7f * u, left + 12f * u, top + 2f * u);
                mPath.close();
                canvas.drawPath(mPath, mPaint);
                mPaint.setColor(0x5532485F);
                canvas.drawCircle(left + 10f * u, top + 16f * u, 2f * u, mPaint);
                mPaint.setColor(0xF2FFFFFF);
                return;
            }
            if (mKind == WIND) {
                mPaint.setStyle(Paint.Style.STROKE);
                canvas.drawLine(left + 3f * u, top + 8f * u,
                        left + 16f * u, top + 8f * u, mPaint);
                mArc.set(left + 12f * u, top + 4f * u,
                        left + 21f * u, top + 13f * u);
                canvas.drawArc(mArc, -90f, 180f, false, mPaint);
                canvas.drawLine(left + 3f * u, top + 14f * u,
                        left + 12f * u, top + 14f * u, mPaint);
                mArc.set(left + 9f * u, top + 10f * u,
                        left + 17f * u, top + 19f * u);
                canvas.drawArc(mArc, -90f, 180f, false, mPaint);
                canvas.drawLine(left + 3f * u, top + 20f * u,
                        left + 8f * u, top + 20f * u, mPaint);
                return;
            }
            mPaint.setStyle(Paint.Style.FILL);
            mPath.reset();
            mPath.moveTo(left + 12f * u, top + 20f * u);
            mPath.cubicTo(left + 5f * u, top + 19f * u,
                    left + 3f * u, top + 14f * u, left + 5f * u, top + 8f * u);
            mPath.cubicTo(left + 12f * u, top + 7f * u,
                    left + 17f * u, top + 10f * u, left + 18f * u, top + 16f * u);
            mPath.cubicTo(left + 16f * u, top + 19f * u,
                    left + 14f * u, top + 20f * u, left + 12f * u, top + 20f * u);
            mPath.close();
            canvas.drawPath(mPath, mPaint);
            mPaint.setColor(0x5532485F);
            mPaint.setStyle(Paint.Style.STROKE);
            canvas.drawLine(left + 7f * u, top + 17f * u,
                    left + 17f * u, top + 8f * u, mPaint);
            mPaint.setColor(0xF2FFFFFF);
        }
    }

    private static final class GlyphView extends View {
        static final int MINUS = 0;
        static final int PLUS = 1;
        static final int PREV = 2;
        static final int NEXT = 3;
        static final int PLAY = 4;
        static final int PAUSE = 5;
        static final int HEART = 6;
        static final int QUEUE = 7;

        private final android.graphics.Paint mFg =
                new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        private final android.graphics.Path mPath = new android.graphics.Path();
        private final RectF mPauseRectL = new RectF();
        private final RectF mPauseRectR = new RectF();
        private GlassSurface mNormalOrb;
        private GlassSurface mPressedOrb;
        private CarDeckTheme.Palette mPalette;
        private boolean mAccentFill;
        private int mKind;
        private final boolean mBare;

        GlyphView(Context context, int kind, int bgColor) {
            super(context);
            mKind = kind;
            mBare = bgColor == Color.TRANSPARENT;
            mFg.setColor(Color.WHITE);
            mFg.setStrokeCap(android.graphics.Paint.Cap.ROUND);
            setClickable(true);
            applyTheme(CarDeckTheme.current(context), bgColor == BUTTON_BLUE);
        }

        void applyTheme(CarDeckTheme.Palette palette, boolean accentFill) {
            if (palette == null) return;
            if (mPalette == palette && mAccentFill == accentFill) return;
            mPalette = palette;
            mAccentFill = accentFill;
            if (!mBare) {
                mNormalOrb = GlassSurface.forLiquidOrb(palette, accentFill, false);
                mPressedOrb = GlassSurface.forLiquidOrb(palette, accentFill, true);
            }
            mFg.setColor(accentFill ? Color.WHITE : palette.textPrimary);
            invalidate();
        }

        void setKind(int kind) {
            if (mKind != kind) {
                mKind = kind;
                invalidate();
            }
        }

        @Override
        protected void drawableStateChanged() {
            super.drawableStateChanged();
            invalidate();
        }

        @Override
        protected void onDraw(android.graphics.Canvas canvas) {
            float w = getWidth();
            float h = getHeight();
            if (w <= 0f || h <= 0f) return;
            float cx = w / 2f;
            float cy = h / 2f;
            float r = Math.min(w, h) / 2f;
            boolean pressed = isPressed();
            int save = canvas.save();
            if (pressed) {
                canvas.scale(0.94f, 0.94f, cx, cy);
            }
            GlassSurface orb = pressed ? mPressedOrb : mNormalOrb;
            if (!mBare && orb != null) {
                orb.setBounds(0, 0, Math.round(w), Math.round(h));
                orb.draw(canvas);
            }
            float u = r / 10f;
            mPath.reset();
            switch (mKind) {
                case HEART:
                    mPath.moveTo(cx, cy + 4.5f * u);
                    mPath.cubicTo(cx - 8f * u, cy - 1f * u,
                            cx - 4f * u, cy - 7f * u, cx, cy - 3f * u);
                    mPath.cubicTo(cx + 4f * u, cy - 7f * u,
                            cx + 8f * u, cy - 1f * u, cx, cy + 4.5f * u);
                    mPath.close();
                    break;
                case QUEUE:
                    mFg.setStyle(Paint.Style.STROKE);
                    mFg.setStrokeWidth(1.05f * u);
                    for (int i = -1; i <= 1; i++) {
                        float rowY = cy + i * 3.3f * u;
                        canvas.drawLine(cx - 1.5f * u, rowY, cx + 4.5f * u, rowY, mFg);
                        canvas.drawPoint(cx - 4.4f * u, rowY, mFg);
                    }
                    canvas.restoreToCount(save);
                    return;
                case MINUS:
                case PLUS:
                    mFg.setStyle(android.graphics.Paint.Style.STROKE);
                    mFg.setStrokeWidth(u * 1.15f);
                    canvas.drawLine(cx - 3.8f * u, cy, cx + 3.8f * u, cy, mFg);
                    if (mKind == PLUS) {
                        canvas.drawLine(cx, cy - 3.8f * u, cx, cy + 3.8f * u, mFg);
                    }
                    canvas.restoreToCount(save);
                    return;
                case PLAY:
                    mPath.moveTo(cx - 2.4f * u, cy - 4.0f * u);
                    mPath.lineTo(cx + 4.3f * u, cy);
                    mPath.lineTo(cx - 2.4f * u, cy + 4.0f * u);
                    mPath.close();
                    break;
                case PAUSE:
                    mFg.setStyle(android.graphics.Paint.Style.FILL);
                    mPauseRectL.set(cx - 3.4f * u, cy - 3.9f * u, cx - 1.1f * u, cy + 3.9f * u);
                    mPauseRectR.set(cx + 1.1f * u, cy - 3.9f * u, cx + 3.4f * u, cy + 3.9f * u);
                    canvas.drawRoundRect(mPauseRectL, u * 0.7f, u * 0.7f, mFg);
                    canvas.drawRoundRect(mPauseRectR, u * 0.7f, u * 0.7f, mFg);
                    canvas.restoreToCount(save);
                    return;
                case PREV:
                    mPath.moveTo(cx + 3.5f * u, cy - 3.6f * u);
                    mPath.lineTo(cx - 1.9f * u, cy);
                    mPath.lineTo(cx + 3.5f * u, cy + 3.6f * u);
                    mPath.close();
                    mPath.addRect(cx - 3.9f * u, cy - 3.6f * u, cx - 2.3f * u, cy + 3.6f * u,
                            android.graphics.Path.Direction.CW);
                    break;
                case NEXT:
                default:
                    mPath.moveTo(cx - 3.5f * u, cy - 3.6f * u);
                    mPath.lineTo(cx + 1.9f * u, cy);
                    mPath.lineTo(cx - 3.5f * u, cy + 3.6f * u);
                    mPath.close();
                    mPath.addRect(cx + 2.3f * u, cy - 3.6f * u, cx + 3.9f * u, cy + 3.6f * u,
                            android.graphics.Path.Direction.CW);
                    break;
            }
            mFg.setStyle(android.graphics.Paint.Style.FILL);
            canvas.drawPath(mPath, mFg);
            canvas.restoreToCount(save);
        }
    }

    /** Thin progress track with a small thumb and a full-height touch target. */
    private static final class SeekView extends View {
        interface Listener {
            void onSeekMove(float fraction);

            void onSeekEnd(float fraction);
        }

        private final android.graphics.Paint mTrack =
                new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        private final android.graphics.Paint mFill =
                new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        private final android.graphics.Paint mThumb =
                new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        private final android.graphics.RectF mRect = new android.graphics.RectF();
        private float mFraction;
        private boolean mDragging;
        private Listener mListener;
        private int mAccentColor = 0xFF4A86B9;
        private int mAccentBright = 0xFF76A4CA;
        private float mLastFillW = -1f;
        private boolean mFillDirty = true;

        SeekView(Context context) {
            super(context);
            mTrack.setColor(0x2EFFFFFF);
            mFill.setColor(0xFF6B9DFF);
            mThumb.setStyle(Paint.Style.FILL);
            mThumb.setColor(Color.WHITE);
        }

        void applyTheme(CarDeckTheme.Palette palette) {
            if (palette == null) return;
            mTrack.setColor(Color.argb(0x30, Color.red(palette.textPrimary),
                    Color.green(palette.textPrimary), Color.blue(palette.textPrimary)));
            mAccentColor = palette.accent;
            mAccentBright = palette.accentBright;
            mFillDirty = true;
            invalidate();
        }

        void setListener(Listener listener) {
            mListener = listener;
        }

        boolean isDragging() {
            return mDragging;
        }

        void setFraction(float fraction) {
            float f = Math.max(0f, Math.min(1f, fraction));
            if (f != mFraction) {
                mFraction = f;
                invalidate();
            }
        }

        private float fractionAt(float x) {
            float pad = 4f;
            float span = getWidth() - 2 * pad;
            return span <= 0 ? 0f : Math.max(0f, Math.min(1f, (x - pad) / span));
        }

        @Override
        public boolean onTouchEvent(android.view.MotionEvent ev) {
            if (!isEnabled()) {
                return false;
            }
            switch (ev.getActionMasked()) {
                case android.view.MotionEvent.ACTION_DOWN:
                    if (getParent() != null) {
                        getParent().requestDisallowInterceptTouchEvent(true);
                    }
                    mDragging = true;
                    setFraction(fractionAt(ev.getX()));
                    invalidate();
                    if (mListener != null) {
                        mListener.onSeekMove(mFraction);
                    }
                    return true;
                case android.view.MotionEvent.ACTION_MOVE:
                    setFraction(fractionAt(ev.getX()));
                    if (mListener != null) {
                        mListener.onSeekMove(mFraction);
                    }
                    return true;
                case android.view.MotionEvent.ACTION_UP:
                    setFraction(fractionAt(ev.getX()));
                    mDragging = false;
                    invalidate();
                    if (mListener != null) {
                        mListener.onSeekEnd(mFraction);
                    }
                    return true;
                case android.view.MotionEvent.ACTION_CANCEL:
                    mDragging = false;
                    invalidate();
                    if (mListener != null) {
                        mListener.onSeekEnd(Float.NaN);
                    }
                    return true;
                default:
                    return true;
            }
        }

        @Override
        protected void onDraw(android.graphics.Canvas canvas) {
            float w = getWidth();
            float h = getHeight();
            if (w <= 0f || h <= 0f) return;
            float cy = h * 0.5f;
            float pad = 4f;
            float left = pad;
            float right = Math.max(left + 1f, w - pad);
            float span = right - left;
            float x = left + span * mFraction;
            float half = 1.5f;

            mRect.set(left, cy - half, right, cy + half);
            canvas.drawRoundRect(mRect, half, half, mTrack);

            if (mFillDirty || Math.abs(w - mLastFillW) > 0.5f || mFill.getShader() == null) {
                mFill.setShader(new android.graphics.LinearGradient(
                        left, cy, right, cy,
                        mAccentColor, mAccentBright, android.graphics.Shader.TileMode.CLAMP));
                mLastFillW = w;
                mFillDirty = false;
            }
            if (x > left + 1f) {
                mRect.set(left, cy - half, x, cy + half);
                canvas.drawRoundRect(mRect, half, half, mFill);
            }

            if (isEnabled()) {
                float thumbR = mDragging ? 3.5f : 2.5f;
                canvas.drawCircle(x, cy, thumbR, mThumb);
            }
        }
    }

    // ------------------------------------------------------------------ 手机 / CarPlay

    private View buildPhoneCard(Context context) {
        PhoneCard card = new PhoneCard(context, mStartupTiming != null);
        if (mStartupTiming != null) {
            mDeferredGlassCards.add(card);
            mDeferredGlassRadii.add(Integer.valueOf(GlassSurface.RADIUS_LARGE_CARD));
        }
        return card;
    }

    // ------------------------------------------------------------------ 导航

    /** 只留 1dp 让卡片描边透出来，地图与其它卡片的填充一样贴到卡片边缘。 */
    private static final int NAV_INSET = 1;
    /** 与卡片圆角（RADIUS_LARGE_CARD = 24）同心（24 - 1 = 23）。 */
    private static final int NAV_MAP_RADIUS = GlassSurface.RADIUS_LARGE_CARD - NAV_INSET;
    private static final int NAV_ONLINE = CarDeckTheme.SEMANTIC_OK;

    // 导航卡：圆角裁剪容器 + TextureView（原车 AIDL Surface）/ AppWidget 容器（高德 9.1 公众版）
    // + 占位底图 + 极小状态点。数据见 NavSource / NavAppWidgetHost。
    private NavMapFrame mNavMap;
    private TextureView mNavTexture;
    private Surface mNavTextureSurface;
    private FrameLayout mNavWidgetContainer;
    private NavAppWidgetHost mNavAppWidgetHost;
    private NavPlaceholderView mNavPlaceholder;
    private TextView mNavStatus;
    private GradientDrawable mNavStatusDot;
    private NavSource mNavSource;
    /** 上次给腾讯卡片发重绘广播的时间（uptimeMillis），用于 1.5s 限流。 */
    private long mLastTencentPokeMs;
    private NavSource.Snapshot mNavSnapshot;

    /**
     * 无顶栏导航卡（734 × 528）：地图区铺满卡片、四边内缩 1dp，同心圆角裁切。
     * <ul>
     *   <li>原车 AutoMap：经 {@link TextureView} 提供 {@link Surface} 给 {@link NavSource}（tx6/tx1），
     *       触摸换算到地图区坐标后 tx5 回灌；TextureView 支持 API 19 圆角裁切、流畅跟手翻页，
     *       且 {@code Surface.toString()} 含 {@code SurfaceTexture@} 匹配原车 {@code removedSurface}。</li>
     *   <li>高德 9.1 公众版：直接由 {@link NavAppWidgetHost} 宿主 {@code AutoWidgetProvider} 实时卡片，
     *       交互直接交给 AppWidget 内部 PendingIntent。</li>
     *   <li>离线/无高德：显示自绘占位底图，点击按 {@code navi_app} 拉起地图。</li>
     * </ul>
     */
    private View buildNavCard(Context context) {
        FrameLayout card = new FrameLayout(context);
        installCardBackground(card, GlassSurface.RADIUS_LARGE_CARD); // 地图区 NAV_MAP_RADIUS=19 与之同心

        mNavMap = new NavMapFrame(context, dp(NAV_MAP_RADIUS));
        FrameLayout.LayoutParams mapParams = new FrameLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT);
        mapParams.setMargins(dp(NAV_INSET), dp(NAV_INSET), dp(NAV_INSET), dp(NAV_INSET));
        card.addView(mNavMap, mapParams);

        mNavTexture = new TextureView(context);
        mNavTexture.setOpaque(false);
        mNavTexture.setVisibility(GONE); // 仅在 AIDL Surface 路径挂出
        mNavTexture.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override
            public void onSurfaceTextureAvailable(SurfaceTexture surfaceTexture, int width,
                    int height) {
                releaseNavTextureSurface();
                mNavTextureSurface = new Surface(surfaceTexture);
                if (mNavSource != null) {
                    mNavSource.surfaceChanged(mNavTextureSurface, width, height);
                }
            }

            @Override
            public void onSurfaceTextureSizeChanged(SurfaceTexture surfaceTexture, int width,
                    int height) {
                if (mNavTextureSurface == null || !mNavTextureSurface.isValid()) {
                    releaseNavTextureSurface();
                    mNavTextureSurface = new Surface(surfaceTexture);
                }
                if (mNavSource != null) {
                    mNavSource.surfaceChanged(mNavTextureSurface, width, height);
                }
            }

            @Override
            public boolean onSurfaceTextureDestroyed(SurfaceTexture surfaceTexture) {
                Surface surface = mNavTextureSurface;
                mNavTextureSurface = null;
                boolean accepted = mNavSource != null && mNavSource.surfaceDestroyed();
                if (!accepted && surface != null) {
                    try {
                        surface.release();
                    } catch (Throwable ignored) {
                    }
                }
                return true;
            }

            @Override
            public void onSurfaceTextureUpdated(SurfaceTexture surfaceTexture) {
                // High-frequency callback on every frame; no per-frame work needed.
            }
        });
        mNavMap.addView(mNavTexture, new FrameLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));

        // 高德 9.1 公众版 AppWidgetHostView 容器（与 TextureView 互斥）。
        mNavWidgetContainer = new FrameLayout(context);
        mNavWidgetContainer.setVisibility(GONE);
        mNavWidgetContainer.addOnLayoutChangeListener(new OnLayoutChangeListener() {
            @Override
            public void onLayoutChange(View v, int left, int top, int right, int bottom,
                    int oldLeft, int oldTop, int oldRight, int oldBottom) {
                int w = right - left;
                int h = bottom - top;
                if (w > 0 && h > 0 && (w != oldRight - oldLeft || h != oldBottom - oldTop)
                        && mNavAppWidgetHost != null && mNavAppWidgetHost.isAttached()) {
                    mNavAppWidgetHost.updateSize(w, h);
                }
            }
        });
        mNavMap.addView(mNavWidgetContainer, new FrameLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));

        // 占位底图叠在地图画面之上：离线 / 首帧前盖住，在线即 GONE。
        mNavPlaceholder = new NavPlaceholderView(context);
        mNavMap.addView(mNavPlaceholder, new FrameLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));

        LinearLayout status = new LinearLayout(context);
        status.setOrientation(LinearLayout.HORIZONTAL);
        status.setGravity(Gravity.CENTER_VERTICAL);
        status.setBackgroundDrawable(GlassSurface.forStatusPill(
                mPalette != null ? mPalette : CarDeckTheme.current(context)));
        status.setPadding(dp(10), dp(4), dp(12), dp(4));
        View dot = new View(context);
        mNavStatusDot = new GradientDrawable();
        mNavStatusDot.setShape(GradientDrawable.OVAL);
        mNavStatusDot.setColor(DOT_OFF);
        dot.setBackgroundDrawable(mNavStatusDot);
        status.addView(dot, new LinearLayout.LayoutParams(dp(6), dp(6)));
        mNavStatus = text(context, "离线·占位", 12, TEXT_MUTED);
        LinearLayout.LayoutParams statusTextParams = new LinearLayout.LayoutParams(
                LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
        statusTextParams.leftMargin = dp(5);
        status.addView(mNavStatus, statusTextParams);
        FrameLayout.LayoutParams statusParams = new FrameLayout.LayoutParams(
                LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.LEFT | Gravity.BOTTOM);
        statusParams.setMargins(dp(14), 0, 0, dp(14));
        mNavMap.addView(status, statusParams);

        card.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                launchNaviApp();
            }
        });
        card.setOnTouchListener(new OnTouchListener() {
            @Override
            public boolean onTouch(View v, MotionEvent event) {
                if (!isNavForwarding()) {
                    return false; // 离线交给 onClick 拉起高德；AppWidget 模式交给内部子视图点击
                }
                if (event.getActionMasked() == MotionEvent.ACTION_DOWN && v.getParent() != null) {
                    v.getParent().requestDisallowInterceptTouchEvent(true); // 地图拖动不翻页
                }
                MotionEvent copy = MotionEvent.obtain(event);
                copy.offsetLocation(-mNavMap.getLeft(), -mNavMap.getTop()); // → 地图区 / Surface 坐标
                mNavSource.dispatchTouchEvent(copy);
                return true;
            }
        });
        applyNav(null);
        return card;
    }

    private void releaseNavTextureSurface() {
        Surface s = mNavTextureSurface;
        mNavTextureSurface = null;
        if (s == null) {
            return;
        }
        if (mNavSource != null && mNavSource.retireSurface(s)) {
            return;
        }
        try {
            s.release();
        } catch (Throwable ignored) {
            // already released
        }
    }

    /**
     * 只有高德接受触控透传（tx5）。腾讯跨屏的 Surface 不接输入，若也返回 true 会把卡上的手势
     * 全吃掉：既翻不了页，点击也到不了 onClick。所以腾讯后端一律不拦触摸，交给系统按普通卡片处理。
     */
    private boolean isNavForwarding() {
        NavSource.Snapshot s = mNavSnapshot;
        if (mNavSource == null || s == null || !s.online || s.hostAppWidget
                || mNavTexture.getVisibility() != VISIBLE) {
            return false;
        }
        return !com.android.systemui.ui.CarDeckSettings.NAV_PROVIDER_TENCENT.equals(s.providerPref);
    }

    /**
     * 导航卡点击：开「导航卡当前选用的那家」。设备上选了腾讯就开腾讯，选高德（默认）开高德；
     * 选的那家起不来时才退另一家，两家都没有则什么也不做（卡片本来就在占位）。
     */
    private void launchNaviApp() {
        Context context = getContext();
        boolean wantTencent = com.android.systemui.ui.CarDeckSettings.NAV_PROVIDER_TENCENT
                .equals(com.android.systemui.ui.CarDeckSettings.getNavProvider(context));
        int target = naviTarget(orderAmapFirst(wantTencent),
                isNaviInstalled(context, CarPackages.NAVI_AMAP),
                isNaviInstalled(context, CarPackages.NAVI_TENCENT));
        if (target == NAVI_TARGET_AMAP) {
            CarAppLauncher.launch(context, CarApps.TILE_AMAP, "launcher_widget");
        } else if (target == NAVI_TARGET_TENCENT) {
            CarAppLauncher.launch(context, CarApps.RAIL_NAVI_TENCENT, "launcher_widget");
        }
    }

    /** 选腾讯时把腾讯排在高德前面，其余仍按「高德优先」的老规矩。 */
    static boolean orderAmapFirst(boolean wantTencent) {
        return !wantTencent;
    }

    static final int NAVI_TARGET_AMAP = 0;
    static final int NAVI_TARGET_TENCENT = 1;
    static final int NAVI_TARGET_NONE = 2;

    /**
     * 首选那家优先，另一家兜底。默认 {@code amapFirst}，即老规矩「装了高德就开高德」；
     * 导航卡设成腾讯时反过来，腾讯优先、高德兜底。纯函数，便于单测。
     */
    static int naviTarget(boolean amapFirst, boolean amapInstalled, boolean tencentInstalled) {
        if (amapFirst) {
            if (amapInstalled) {
                return NAVI_TARGET_AMAP;
            }
            return tencentInstalled ? NAVI_TARGET_TENCENT : NAVI_TARGET_NONE;
        }
        if (tencentInstalled) {
            return NAVI_TARGET_TENCENT;
        }
        return amapInstalled ? NAVI_TARGET_AMAP : NAVI_TARGET_NONE;
    }

    /** 兼容老调用（默认高德优先）。 */
    static int naviTarget(boolean amapInstalled, boolean tencentInstalled) {
        return naviTarget(true, amapInstalled, tencentInstalled);
    }

    private static boolean isNaviInstalled(Context context, String pkg) {
        try {
            return context.getPackageManager().getLaunchIntentForPackage(pkg) != null;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 腾讯车机版的导航卡靠原厂桌面的 {@code WIDGETS_SHOW_STATE} 广播重绘（它自己 updateAppWidget
     * 周期是 24h）。CSOS 自己就是桌面，所以挂上腾讯卡片后要替原厂发一次，之后限流 1.5s 防刷。
     */
    private void pokeTencentNavWidget() {
        String provider = mNavAppWidgetHost == null
                ? "" : mNavAppWidgetHost.describeProvider();
        if (!provider.startsWith(CarPackages.NAVI_TENCENT)) {
            return;
        }
        long now = android.os.SystemClock.uptimeMillis();
        if (now - mLastTencentPokeMs < 1500L) {
            return;
        }
        mLastTencentPokeMs = now;
        try {
            android.content.Intent intent =
                    new android.content.Intent(NavSource.TENCENT_WIDGETS_SHOW_STATE)
                            .setPackage(CarPackages.NAVI_TENCENT);
            getContext().sendBroadcast(intent);
            com.android.systemui.Diag.data(getContext(), "NAV.tencent.showState", "sent=true");
        } catch (Throwable t) {
            android.util.Log.w("WidgetsPage", "poke tencent widget failed: " + t);
        }
    }

    private void applyNav(NavSource.Snapshot s) {
        applyNav(s, true);
    }

    private void applyNav(NavSource.Snapshot s, boolean allowWidgetRetry) {
        mNavSnapshot = s;
        boolean forced = s == null || NavSource.MODE_PLACEHOLDER.equals(s.mode);
        boolean wantWidget = !forced && s.hostAppWidget;
        boolean widgetAttached = false;
        if (wantWidget) {
            if (mNavAppWidgetHost == null) {
                mNavAppWidgetHost = new NavAppWidgetHost(getContext());
            }
            int w = mNavMap.getWidth() > 0 ? mNavMap.getWidth() : dp(mW[NAV] - NAV_INSET * 2);
            int h = mNavMap.getHeight() > 0 ? mNavMap.getHeight() : dp(mH[NAV] - NAV_INSET * 2);
            widgetAttached = mNavAppWidgetHost.attach(mNavWidgetContainer, w, h,
                    allowWidgetRetry ? () -> applyNav(mNavSnapshot, false) : null,
                    s.providerPref);
            if (!widgetAttached && !mNavAppWidgetHost.isRetryPending() && mNavSource != null) {
                mNavSource.reportAppWidgetUnavailable();
            }
            if (widgetAttached) {
                pokeTencentNavWidget();
            }
        } else if (mNavAppWidgetHost != null) {
            mNavAppWidgetHost.detach(mNavWidgetContainer);
        }

        int widgetVis = widgetAttached ? VISIBLE : GONE;
        boolean widgetChanged = mNavWidgetContainer.getVisibility() != widgetVis;
        if (widgetChanged) {
            mNavWidgetContainer.setVisibility(widgetVis);
        }

        // 探测跨屏时卡片和 TextureView 同时在线：Surface 必须可见才拿得到帧，AppWidget 在上层盖住它。
        boolean hostSurface = !forced && s != null && s.hostSurface;
        int surfaceVis = hostSurface ? VISIBLE : GONE;
        boolean surfaceChanged = mNavTexture.getVisibility() != surfaceVis;
        if (surfaceChanged) {
            mNavTexture.setVisibility(surfaceVis);
            if (surfaceVis == VISIBLE && mNavTexture.isAvailable() && mNavSource != null) {
                SurfaceTexture st = mNavTexture.getSurfaceTexture();
                if (st != null && (mNavTextureSurface == null || !mNavTextureSurface.isValid())) {
                    releaseNavTextureSurface();
                    mNavTextureSurface = new Surface(st);
                }
                int w = mNavTexture.getWidth();
                int h = mNavTexture.getHeight();
                if (mNavTextureSurface != null && w > 0 && h > 0) {
                    mNavSource.surfaceChanged(mNavTextureSurface, w, h);
                }
            }
        }

        boolean online = widgetAttached || (hostSurface && s.online);
        boolean painted = widgetAttached
                || NavSource.shouldClearPlaceholder(
                        s == null ? NavSource.MODE_AUTO : s.mode,
                        hostSurface && s.online,
                        s != null && s.frameReady,
                        s == null ? null : s.legacy);
        boolean paintChanged = mNavPlaceholder.getVisibility() != (painted ? GONE : VISIBLE);
        mNavPlaceholder.setVisibility(painted ? GONE : VISIBLE);
        // TextureView 设为 non-opaque，不打黑洞；因此无需把占位图切实心黑底。
        mNavPlaceholder.setOpaqueBackdrop(false);
        // 交了 Surface 但还没首帧：地图引擎正在启动，比“离线·占位”更贴近现场感知（高德冷启动要几十秒）。
        String navStatus = online ? "在线" : (hostSurface ? "地图启动中" : "离线·占位");
        boolean statusChanged = !navStatus.contentEquals(mNavStatus.getText());
        if (statusChanged) {
            mNavStatus.setText(navStatus);
            mNavStatusDot.setColor(online ? NAV_ONLINE : DOT_OFF);
        }
        String detail = widgetAttached
                ? "appwidget " + mNavAppWidgetHost.describeProvider()
                : (s == null || s.detail == null ? "" : s.detail);
        mNavMap.setContentDescription("导航地图 " + (online ? "在线" : "离线")
                + (detail.isEmpty() ? "" : " · " + detail));
        com.android.systemui.Diag.data(getContext(), "NAV.card", "mode="
                + (s == null ? "null" : s.mode) + " host=" + hostSurface
                + " widget=" + widgetAttached + " online=" + online
                + " legacy=" + (s == null ? "null" : s.legacy)
                + " frameReady=" + (s != null && s.frameReady)
                + " surface=" + (surfaceVis == VISIBLE ? "VISIBLE" : "GONE")
                + " placeholder=" + (painted ? "GONE" : "VISIBLE")
                + " detail=" + detail);
        // 只有挂载/可见性真的变了才重排：AppWidgetHostView 每次 layout 都会重新 apply RemoteViews，
        // 高频 requestLayout 会把高德的快照管线一直重置成“刚出图”的旧帧。
        if (widgetChanged || surfaceChanged || paintChanged) {
            mNavMap.requestLayout();
        }
        if (widgetChanged || surfaceChanged || paintChanged || statusChanged) {
            mNavMap.invalidate();
        }
    }

    /** 地图区容器：按同心圆角裁切子 view（API18+ 硬件加速支持 clipPath）。 */    private static final class NavMapFrame extends FrameLayout {
        private final float mRadius;
        private final Path mClip = new Path();
        private final RectF mRect = new RectF();

        NavMapFrame(Context context, float radius) {
            super(context);
            mRadius = radius;
        }

        @Override
        protected void onSizeChanged(int w, int h, int oldw, int oldh) {
            super.onSizeChanged(w, h, oldw, oldh);
            mRect.set(0, 0, w, h);
            mClip.reset();
            mClip.addRoundRect(mRect, mRadius, mRadius, Path.Direction.CW);
        }

        @Override
        protected void dispatchDraw(Canvas canvas) {
            int save = canvas.save();
            canvas.clipPath(mClip);
            super.dispatchDraw(canvas);
            canvas.restoreToCount(save);
        }
    }

    /** 占位底图：透明底（透出卡片磨砂）+ 淡网格 + 三条道路折线 + 中心定位箭头。不出任何大字。 */
    private static final class NavPlaceholderView extends View {
        private final Paint mGrid = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mRoad = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mRoadMain = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mHalo = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mArrow = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mArrowEdge = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path mPath = new Path();
        private final float mDensity;
        private final int[] mHaloColors = new int[3];
        private static final float[] HALO_STOPS = {0f, 0.55f, 1f};
        private static final float[] ROAD_TOP = {-0.05f, 0.22f, 0.30f, 0.30f, 0.62f, 0.12f, 1.05f, 0.18f};
        private static final float[] ROAD_CROSS = {0.18f, 1.05f, 0.26f, 0.70f, 0.74f, 0.58f, 0.86f, -0.05f};
        private static final float[] ROAD_MAIN = {-0.05f, 0.86f, 0.32f, 0.62f, 0.50f, 0.50f, 1.05f, 0.40f};
        private int mAccentColor = 0xFF4C8DFF;
        private int mAccentBright = 0xFF76A4CA;
        private boolean mHaloDirty = true;

        private boolean mOpaque;

        NavPlaceholderView(Context context) {
            super(context);
            mDensity = 1f; // 设计基准=物理像素, 不再乘 density
            mGrid.setColor(0x0FFFFFFF);
            mGrid.setStrokeWidth(Math.max(1f, mDensity));
            mRoad.setStyle(Paint.Style.STROKE);
            mRoad.setColor(0x2EFFFFFF);
            mRoad.setStrokeWidth(6 * mDensity);
            mRoad.setStrokeCap(Paint.Cap.ROUND);
            mRoad.setStrokeJoin(Paint.Join.ROUND);
            mRoadMain.set(mRoad);
            mRoadMain.setColor(0x594C8DFF);
            mRoadMain.setStrokeWidth(10 * mDensity);
            mHalo.setStyle(Paint.Style.FILL);
            mHalo.setColor(0x334C8DFF);
            mArrow.setColor(0xFF4C8DFF);
            mArrowEdge.setStyle(Paint.Style.STROKE);
            mArrowEdge.setColor(Color.WHITE);
            mArrowEdge.setStrokeWidth(2 * mDensity);
            mArrowEdge.setStrokeJoin(Paint.Join.ROUND);
        }

        void applyTheme(CarDeckTheme.Palette palette) {
            if (palette == null) return;
            int strokeRgb = palette.carArtStroke & 0x00FFFFFF;
            mGrid.setColor((palette.night ? 0x12000000 : 0x16000000) | strokeRgb);
            mRoad.setColor((palette.night ? 0x2E000000 : 0x33000000) | strokeRgb);
            mAccentColor = palette.accent;
            mAccentBright = palette.accentBright;
            int accentRgb = palette.accent & 0x00FFFFFF;
            mRoadMain.setColor(0x66000000 | accentRgb);
            mArrow.setColor(palette.accent);
            mArrowEdge.setColor(Color.WHITE);
            mHaloDirty = true;
            invalidate();
        }

        @Override
        protected void onSizeChanged(int w, int h, int oldw, int oldh) {
            super.onSizeChanged(w, h, oldw, oldh);
            mHaloDirty = true;
        }

        private void ensureHaloShader(float cx, float cy, float haloR) {
            if (!mHaloDirty && mHalo.getShader() != null) {
                return;
            }
            int r = Color.red(mAccentBright);
            int g = Color.green(mAccentBright);
            int b = Color.blue(mAccentBright);
            mHaloColors[0] = Color.argb(0x66, r, g, b);
            mHaloColors[1] = Color.argb(0x28, r, g, b);
            mHaloColors[2] = Color.argb(0x00, r, g, b);
            mHalo.setShader(new android.graphics.RadialGradient(
                    cx, cy, Math.max(1f, haloR), mHaloColors, HALO_STOPS,
                    android.graphics.Shader.TileMode.CLAMP));
            mHaloDirty = false;
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float w = getWidth();
            float h = getHeight();
            if (mOpaque) {
                // Hide the undealt SurfaceView's black window; matches the card's dark glass tone.
                canvas.drawColor(0xFF16202A);
            }

            float step = 44 * mDensity;
            for (float x = step; x < w; x += step) {
                canvas.drawLine(x, 0, x, h, mGrid);
            }
            for (float y = step; y < h; y += step) {
                canvas.drawLine(0, y, w, y, mGrid);
            }

            // 两条次干道 + 一条穿过中心的主路（比例坐标，任意尺寸都铺满）。
            road(canvas, mRoad, w, h, ROAD_TOP);
            road(canvas, mRoad, w, h, ROAD_CROSS);
            road(canvas, mRoadMain, w, h, ROAD_MAIN);

            float cx = w * 0.5f;
            float cy = h * 0.5f;
            float r = 14 * mDensity;
            float haloR = r * 2.4f;
            ensureHaloShader(cx, cy, haloR);
            canvas.drawCircle(cx, cy, haloR, mHalo);
            mPath.reset();
            mPath.moveTo(cx, cy - r * 1.25f);
            mPath.lineTo(cx + r, cy + r);
            mPath.lineTo(cx, cy + r * 0.45f);
            mPath.lineTo(cx - r, cy + r);
            mPath.close();
            canvas.drawPath(mPath, mArrow);
            canvas.drawPath(mPath, mArrowEdge);
        }

        void setOpaqueBackdrop(boolean opaque) {
            if (mOpaque != opaque) {
                mOpaque = opaque;
                invalidate();
            }
        }

        private void road(Canvas canvas, Paint paint, float w, float h, float[] pts) {
            mPath.reset();
            mPath.moveTo(pts[0] * w, pts[1] * h);
            for (int i = 2; i + 1 < pts.length; i += 2) {
                mPath.lineTo(pts[i] * w, pts[i + 1] * h);
            }
            canvas.drawPath(mPath, paint);
        }
    }

    // ------------------------------------------------------------------ layout

    /** Design baseline width when the full 1920 px canvas is available (cardeck_nav_rail == 0). */
    static final int DESIGN_PAGE_WIDTH = 1920;
    /** Total horizontal span of all 6 cards on the 1920 px baseline: 80..1840 = 1760 px. */
    private static final int DESIGN_CONTENT_LEFT = 80;
    private static final int DESIGN_CONTENT_SPAN = 1760;
    /** Minimum left/right breathing margin when cards fit inside a narrower page (e.g. 1776 px). */
    private static final int COMPACT_EDGE_MARGIN = 20;

    private final int[] mLayoutX = new int[COUNT];
    private final int[] mLayoutW = new int[COUNT];
    private final int[] mLayoutY = new int[COUNT];
    private final int[] mLayoutH = new int[COUNT];

    /**
     * Computes horizontal card positions/widths for {@code pageW} so cards use the exact factory
     * coordinates ({@code 80..1840}) on a 1920 px page and fit cleanly without clipping inside a
     * 1776 px page when the embedded 144 px left rail is visible.
     */
    static void computeHorizontalLayout(int pageW, int[] outX, int[] outW) {
        if (pageW <= 0 || pageW >= DESIGN_CONTENT_LEFT * 2 + DESIGN_CONTENT_SPAN) {
            int offset = pageW > DESIGN_PAGE_WIDTH ? (pageW - DESIGN_PAGE_WIDTH) / 2 : 0;
            for (int i = 0; i < COUNT; i++) {
                outX[i] = mX[i] + offset;
                outW[i] = mW[i];
            }
            return;
        }
        int usableW = Math.max(320, pageW - COMPACT_EDGE_MARGIN * 2);
        if (usableW >= DESIGN_CONTENT_SPAN) {
            int margin = (pageW - DESIGN_CONTENT_SPAN) / 2;
            int shift = DESIGN_CONTENT_LEFT - margin;
            for (int i = 0; i < COUNT; i++) {
                outX[i] = mX[i] - shift;
                outW[i] = mW[i];
            }
            return;
        }
        float scale = (float) usableW / (float) DESIGN_CONTENT_SPAN;
        for (int i = 0; i < COUNT; i++) {
            int relLeft = mX[i] - DESIGN_CONTENT_LEFT;
            int relRight = relLeft + mW[i];
            int left = COMPACT_EDGE_MARGIN + Math.round(relLeft * scale);
            int right = COMPACT_EDGE_MARGIN + Math.round(relRight * scale);
            outX[i] = left;
            outW[i] = Math.max(1, right - left);
        }
    }

    /**
     * Computes vertical card bounds for {@code pageH}. The factory design is 720 px tall; when the
     * page is shorter (status/navigation bars of a stock emulator eating insets) only the lower row
     * and the full-height nav card shrink, so the marker strip never ends up on top of the cards.
     */
    static void computeVerticalLayout(int pageH, int[] outY, int[] outH) {
        int baseBottom = mY[NAV] + mH[NAV];
        int availBottom = pageH > 0 ? pageH - BOTTOM_STRIP : baseBottom;
        if (pageH <= 0 || availBottom >= baseBottom) {
            for (int i = 0; i < COUNT; i++) {
                outY[i] = mY[i];
                outH[i] = mH[i];
            }
            return;
        }
        int row2Bottom = Math.max(mY[4] + 160, availBottom);
        for (int i = 0; i < COUNT; i++) {
            outY[i] = mY[i];
            if (mH[i] >= mH[NAV]) {
                // Full-height card (nav map): spans the adapted content height.
                outH[i] = Math.max(160, availBottom - mY[i]);
            } else if (mY[i] == mY[AC]) {
                outH[i] = Math.max(160, row2Bottom - mY[i]);
            } else {
                outH[i] = mH[i];
            }
        }
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int width = MeasureSpec.getSize(widthMeasureSpec);
        int height = MeasureSpec.getSize(heightMeasureSpec);
        setMeasuredDimension(width, height);
        computeHorizontalLayout(width, mLayoutX, mLayoutW);
        computeVerticalLayout(height, mLayoutY, mLayoutH);
        com.android.systemui.Diag.data(getContext(), "NAV.page", "width=" + width
                + " height=" + height + " navRight=" + dp(mLayoutX[NAV] + mLayoutW[NAV])
                + " navBottom=" + dp(mLayoutY[NAV] + mLayoutH[NAV]));
        for (int i = 0; i < COUNT; i++) {
            mCards[i].measure(MeasureSpec.makeMeasureSpec(dp(mLayoutW[i]), MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(dp(mLayoutH[i]), MeasureSpec.EXACTLY));
        }
    }

    @Override
    protected void onLayout(boolean changed, int l, int t, int r, int b) {
        int pageW = r - l;
        int pageH = b - t;
        computeHorizontalLayout(pageW, mLayoutX, mLayoutW);
        computeVerticalLayout(pageH, mLayoutY, mLayoutH);
        for (int i = 0; i < COUNT; i++) {
            int left = dp(mLayoutX[i]);
            int top = dp(mLayoutY[i]);
            View card = mCards[i];
            int right = Math.min(pageW, left + dp(mLayoutW[i]));
            int bottom = Math.min(pageH, top + card.getMeasuredHeight());
            card.layout(left, top, Math.max(left, right), Math.max(top, bottom));
        }
        com.android.systemui.Diag.data(getContext(), "NAV.clip", "page=" + pageW + "x" + pageH
                + " nav=" + mCards[NAV].getLeft() + ".." + mCards[NAV].getRight()
                + " clipped=" + (dp(mLayoutX[NAV] + mLayoutW[NAV]) > pageW));
    }

    private int dp(int value) {
        return value;
    }
}
