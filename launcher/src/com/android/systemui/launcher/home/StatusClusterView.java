package com.android.systemui.launcher.home;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.database.ContentObserver;
import android.os.Handler;
import android.provider.Settings;
import android.text.format.DateFormat;
import android.util.TypedValue;
import android.view.Gravity;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import com.android.systemui.R;
import com.android.systemui.car.CarStateHub;
import com.android.systemui.ui.CarDeckSettings;
import com.android.systemui.ui.HomeMetrics;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Factory {@code TopRightView}: air / usb / dvr / wifi / bt / mute / signal / clock in one row.
 * Every car/hardware signal comes from the shared {@link CarStateHub}, so this widget no longer
 * keeps its own broadcast receiver or its own copy of the wifi/bluetooth rules.
 */
public final class StatusClusterView extends LinearLayout implements CarStateHub.Listener {
    /** Fallback only; the clock's main path is the TIME_TICK / TIME_SET / TIMEZONE broadcasts. */
    private static final long CLOCK_TICK_MS = 30_000L;
    /** Delay hardware/CAN/Settings bindings on cold start so Frame 1 paints the clock immediately. */
    private static final long HARDWARE_BIND_DELAY_MS = 1500L;

    // ---- factory S311DvrImpl
    private static final String ACTION_DVR_CAMERA = "com.incall.apps.setting.camera";
    private static final String KEY_CAMERA_STATUS = "camera_status";
    private static final int DVR_DEFAULT = -1;

    // ---- AVD simulation overrides (Settings.System); unset → real source
    static final String KEY_SIM_CAMERA = "cardeck_status_sim_camera"; // DVR status (1 = recording)
    static final String KEY_SIM_WIFI = "cardeck_status_sim_wifi";     // 0 off / 1 on, not connected / 2 connected
    static final String KEY_SIM_BT = "cardeck_status_sim_bt";         // 0 off / 1 on, not connected / 2 connected
    static final String KEY_SIM_MUTE = "cardeck_status_sim_mute";     // 1 muted / 0 not muted
    static final String KEY_SIM_SIGNAL = "cardeck_status_sim_signal"; // "type,level", e.g. "3,4"

    /** Factory SignalUtil.JG_SIGNAL_STRENGTH: [0]=no signal, [1]=edge, [2]=3G, [3]=4G; levels 0..4. */
    private static final int[][] JG_SIGNAL_STRENGTH = {
            {R.drawable.jg_ic_no_signal, R.drawable.jg_ic_no_signal_1, R.drawable.jg_ic_no_signal_2,
                    R.drawable.jg_ic_no_signal_3, R.drawable.jg_ic_no_signal_4},
            {R.drawable.jg_ic_signal_edge_0, R.drawable.jg_ic_signal_edge_1, R.drawable.jg_ic_signal_edge_2,
                    R.drawable.jg_ic_signal_edge_3, R.drawable.jg_ic_signal_edge_4},
            {R.drawable.jg_ic_signal_3g_0, R.drawable.jg_ic_signal_3g_1, R.drawable.jg_ic_signal_3g_2,
                    R.drawable.jg_ic_signal_3g_3, R.drawable.jg_ic_signal_3g_4},
            {R.drawable.jg_ic_signal_4g_0, R.drawable.jg_ic_signal_4g_1, R.drawable.jg_ic_signal_4g_2,
                    R.drawable.jg_ic_signal_4g_3, R.drawable.jg_ic_signal_4g_4},
    };
    private final SignalSource mSignalSource;
    private int mSignalType;   // real feed, default (0, 0) until coagent.tbox reports
    private int mSignalLevel;

    private final Handler mHandler = new Handler();
    private CarStateHub mCarState;
    private int mDvrStatus = DVR_DEFAULT;
    private boolean mDvrReceiverRegistered;
    private boolean mHardwareBound;
    private boolean mHardwareEverBound;
    private boolean mResumed;
    private boolean mClockAttached;
    private final Runnable mBindHardwareRunnable = new Runnable() {
        @Override
        public void run() {
            if (mResumed) {
                bindHardware();
            }
        }
    };
    private final BroadcastReceiver mDvrReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent != null && ACTION_DVR_CAMERA.equals(intent.getAction())) {
                mDvrStatus = intent.getIntExtra("status", DVR_DEFAULT);
                refreshSignals();
            }
        }
    };
    private final BroadcastReceiver mClockReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            updateClock();
        }
    };
    private final ContentObserver mSimObserver = new ContentObserver(new Handler()) {
        @Override
        public void onChange(boolean selfChange) {
            refreshSignals();
        }
    };
    private final Runnable mTicker = new Runnable() {
        @Override
        public void run() {
            refresh();
            mHandler.postDelayed(this, CLOCK_TICK_MS);
        }
    };

    private ImageView mUsb;
    private ImageView mDvr;
    private ImageView mWifi;
    private ImageView mBluetooth;
    private ImageView mMute;
    private ImageView mSignal;
    private int mLastDvrVis = -1;
    private int mLastDvrRes = 0;
    private int mLastWifiVis = -1;
    private int mLastWifiRes = 0;
    private int mLastBtVis = -1;
    private int mLastBtRes = 0;
    private int mLastMuteVis = -1;
    private int mLastSignalRes = 0;
    /** Enabled-state ink / disabled-state muted ink for the wifi, bluetooth and signal glyphs. */
    private int mInkTint = 0xFFFFFFFF;
    private int mMutedTint = 0xFF8A929B;
    private int mLastWifiTint = -1;
    private int mLastBtTint = -1;
    private int mLastSignalTint = -1;
    /** Last (type, level) actually painted, used only to pick the signal glyph's ink. */
    private int mLastSignalType = 0;
    private int mLastSignalLevel = 0;
    private final Date mClockNow = new Date();
    private final java.util.Calendar mClockCal = java.util.Calendar.getInstance();
    private SimpleDateFormat mFmt24;
    private SimpleDateFormat mFmt12;
    private Locale mFmtLocale;
    private java.util.TimeZone mFmtTz;
    private final android.text.TextPaint mMeasurePaint = new android.text.TextPaint();
    private final android.graphics.Rect mInkRect = new android.graphics.Rect();
    private String mLastTimeText = "";
    private String mLastDateText = "";
    private LinearLayout mClockBox;
    private TextView mClockTime;
    private TextView mClockDate;
    /** Date line: same light ink as the time (subdued alpha). */
    private static final int CLOCK_DATE_COLOR = 0xCCE6EDF5;
    private static final int CLOCK_DATE_MIN = 12;
    private static final int CLOCK_DATE_MAX = 18;
    private static final float CLOCK_SCALE_MIN = 0.75f;
    private static final float CLOCK_SCALE_MAX = 1.15f;
    private static final int CLOCK_LINE_GAP = 1; // px
    private static final String[] WEEK_CN = {"周日", "周一", "周二", "周三", "周四", "周五", "周六"};

    // ---- 空调状态段 (factory AirConditionView + air_condition_layout)
    private static final String DEGREE = "\u2103";
    private static final String ELECTRIC_LEVEL = "\u6863"; // air_electric_level "档"
    private static final String OFF_TEXT = "off";
    static final String KEY_SIM_CARTYPE = "cardeck_status_sim_cartype";
    static final String CARTYPE_DOUBLE = "CHANGAN_S311_CARTYPE_10";
    private static final int AC_TEXT_SIZE = 14;
    private static final int AC_DIVIDER_MARGIN = 8;

    private AcSource mAc;
    private AcSource.Snapshot mAcSnapshot;
    private String mReflectedCarType;
    private boolean mCarTypeResolved;
    private final ContentObserver mCarTypeObserver = new ContentObserver(new Handler()) {
        @Override
        public void onChange(boolean selfChange) {
            refreshAc();
            refreshSignals(); // DVR visibility also depends on car type (hasDvrDevice)
        }
    };
    private LinearLayout mAcGroup;
    private ImageView mAcIcon;
    private TextView mAcTemp;
    private ImageView mAcDivider;
    private ImageView mAcLevelIcon;
    private TextView mAcFan;
    private ImageView mAcPurifier;
    private TextView mAcOff;

    public StatusClusterView(Context context) {
        super(context);
        mSignalSource = new SignalSource(new SignalSource.Listener() {
            @Override
            public void onSignal(int type, int level) {
                mSignalType = type;
                mSignalLevel = level;
                refreshSignal();
            }
        });
        setOrientation(HORIZONTAL);
        setGravity(Gravity.CENTER_VERTICAL);
        setPadding(0, 0, 0, 0);
        setBackgroundDrawable(null);

        buildAcGroup(context);
        mUsb = icon(R.drawable.sw_ic_usb, R.string.home_status_usb);
        mDvr = icon(R.drawable.jg_dvr_status_record, R.string.home_status_dvr);
        mWifi = icon(R.drawable.jg_ic_wifi_full_3, R.string.home_status_wifi);
        mBluetooth = icon(R.drawable.jg_ic_bt, R.string.home_status_bt);
        mMute = icon(R.drawable.jp_horn_mute, R.string.home_status_mute);
        mSignal = icon(R.drawable.jg_ic_no_signal, R.string.home_status_signal);

        mClockBox = new LinearLayout(context);
        mClockBox.setOrientation(VERTICAL);
        mClockBox.setGravity(Gravity.CENTER_HORIZONTAL);
        mClockTime = clockLine(context, HomeMetrics.CLUSTER_CLOCK_COLOR, dp(HomeMetrics.CLUSTER_CLOCK_TEXT));
        mClockDate = clockLine(context, CLOCK_DATE_COLOR, dp(CLOCK_DATE_MAX));
        mClockBox.addView(mClockTime, new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT));
        LayoutParams dateParams = new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
        dateParams.topMargin = CLOCK_LINE_GAP;
        mClockBox.addView(mClockDate, dateParams);
        LayoutParams clockParams = new LayoutParams(
                LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
        clockParams.leftMargin = dp(HomeMetrics.CLUSTER_ICON_GAP);
        clockParams.gravity = Gravity.CENTER_VERTICAL;
        addView(mClockBox, clockParams);

        // Paint clock and cheap default visibility immediately; defer all Binder/Settings/CAN
        // lookups until after Frame 1 in bindHardware().
        applyDefaultVisibility();
        applyTheme(com.android.systemui.ui.CarDeckTheme.current(context));
        updateClock();
    }

    public void applyTheme(com.android.systemui.ui.CarDeckTheme.Palette palette) {
        if (palette == null) {
            return;
        }
        if (mClockTime != null) {
            mClockTime.setTextColor(palette.statusInk);
            mClockTime.setShadowLayer(0f, 0f, 0f, 0);
        }
        if (mClockDate != null) {
            mClockDate.setTextColor(palette.statusInkSub);
            mClockDate.setShadowLayer(0f, 0f, 0f, 0);
        }
        int iconTint = palette.statusInk;
        int iconMutedTint = palette.textMuted;
        tintIcon(mAcIcon, iconTint);
        tintIcon(mAcDivider, iconMutedTint);
        tintIcon(mAcLevelIcon, iconTint);
        tintIcon(mAcPurifier, iconTint);
        tintIcon(mUsb, iconTint);
        tintIcon(mDvr, iconMutedTint);
        // Wi-Fi / Bluetooth / signal: factory PNGs are dark grey, which reads as "disabled" on the
        // glass bar. Enabled → same white ink as the other status glyphs; off / no signal → muted.
        mInkTint = iconTint;
        mMutedTint = iconMutedTint;
        mLastWifiTint = -1;
        mLastBtTint = -1;
        mLastSignalTint = -1;
        applySignalTints();
        tintIcon(mMute, iconTint);
        if (mAcTemp != null) {
            mAcTemp.setTextColor(palette.statusInk);
            mAcTemp.setShadowLayer(0f, 0f, 0f, 0);
        }
        if (mAcFan != null) {
            mAcFan.setTextColor(palette.statusInk);
            mAcFan.setShadowLayer(0f, 0f, 0f, 0);
        }
        if (mAcOff != null) {
            mAcOff.setTextColor(palette.statusInkSub);
            mAcOff.setShadowLayer(0f, 0f, 0f, 0);
        }
    }

    private static void tintIcon(ImageView view, int color) {
        if (view != null) {
            view.setColorFilter(color, android.graphics.PorterDuff.Mode.SRC_IN);
        }
    }

    /** Enabled glyphs take the white status ink, disabled / no-signal glyphs stay muted grey. */
    private void applySignalTints() {
        int wifi = mLastWifiVis == VISIBLE ? mInkTint : mMutedTint;
        if (mWifi != null && wifi != mLastWifiTint) {
            mLastWifiTint = wifi;
            tintIcon(mWifi, wifi);
        }
        int bt = mLastBtVis == VISIBLE ? mInkTint : mMutedTint;
        if (mBluetooth != null && bt != mLastBtTint) {
            mLastBtTint = bt;
            tintIcon(mBluetooth, bt);
        }
        boolean phoneSignal = mLastSignalType > 0 && mLastSignalLevel > 0;
        int signal = phoneSignal ? mInkTint : mMutedTint;
        if (mSignal != null && signal != mLastSignalTint) {
            mLastSignalTint = signal;
            tintIcon(mSignal, signal);
        }
    }

    private void applyDefaultVisibility() {
        mAcOff.setVisibility(VISIBLE);
        mAcLevelIcon.setVisibility(GONE);
        mAcPurifier.setVisibility(GONE);
        mAcDivider.setVisibility(GONE);
        mAcTemp.setVisibility(GONE);
        mAcFan.setVisibility(GONE);
        mUsb.setVisibility(GONE);
        mDvr.setVisibility(GONE);
        mWifi.setVisibility(GONE);
        mBluetooth.setVisibility(GONE);
        mMute.setVisibility(GONE);
        try {
            mSignal.setImageResource(JG_SIGNAL_STRENGTH[0][0]);
        } catch (Throwable ignored) {
        }
        mSignal.setVisibility(VISIBLE);
    }

    /** One clock line: no font padding so the two rows sit tight (line gap 0–1dp). */
    private static TextView clockLine(Context context, int color, float sizePx) {
        TextView view = new TextView(context);
        view.setTextColor(color);
        view.setTextSize(TypedValue.COMPLEX_UNIT_PX, sizePx);
        view.setGravity(Gravity.CENTER_HORIZONTAL);
        view.setSingleLine(true);
        view.setIncludeFontPadding(false);
        return view;
    }

    private ImageView icon(int res, int description) {
        ImageView view = new ImageView(getContext());
        try {
            view.setImageResource(res);
        } catch (Throwable ignored) {
        }
        try {
            view.setContentDescription(getContext().getString(description));
        } catch (Throwable ignored) {
        }
        LayoutParams params = new LayoutParams(dp(HomeMetrics.CLUSTER_ICON), dp(HomeMetrics.CLUSTER_ICON));
        params.rightMargin = dp(HomeMetrics.CLUSTER_ICON_GAP);
        params.gravity = Gravity.CENTER_VERTICAL;
        addView(view, params);
        return view;
    }

    /**
     * air_condition_layout order: iv_aircondition_icon, tv_temp, iv_divider, iv_air_level_icon (gone),
     * tv_fun, iv_purifer, tv_off (gone). First child of the row; right edge keeps CLUSTER_ICON_GAP.
     */
    private void buildAcGroup(Context context) {
        mAcGroup = new LinearLayout(context);
        mAcGroup.setOrientation(HORIZONTAL);
        mAcGroup.setGravity(Gravity.CENTER_VERTICAL);
        LayoutParams groupParams = new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
        groupParams.rightMargin = dp(HomeMetrics.CLUSTER_ICON_GAP);
        groupParams.gravity = Gravity.CENTER_VERTICAL;
        addView(mAcGroup, groupParams);

        mAcIcon = acImage(R.drawable.jg_ic_aircondition,
                dp(HomeMetrics.CLUSTER_ICON), dp(HomeMetrics.CLUSTER_ICON), 0, 0);
        mAcTemp = acText();
        mAcDivider = acImage(R.drawable.jg_aircondition_line, dp(1), LayoutParams.WRAP_CONTENT,
                dp(AC_DIVIDER_MARGIN), dp(AC_DIVIDER_MARGIN));
        mAcDivider.setScaleType(ImageView.ScaleType.FIT_XY);
        mAcLevelIcon = acImage(R.drawable.jg_ic_aircondition_level, LayoutParams.WRAP_CONTENT,
                LayoutParams.WRAP_CONTENT, 0, dp(4));
        mAcFan = acText();
        mAcPurifier = acImage(R.drawable.air_condition_purifer, LayoutParams.WRAP_CONTENT,
                LayoutParams.WRAP_CONTENT, dp(4), 0);
        mAcOff = acText();
        mAcOff.setText(OFF_TEXT);
        mAcIcon.setContentDescription("air condition");
    }

    private ImageView acImage(int res, int w, int h, int left, int right) {
        ImageView view = new ImageView(getContext());
        try {
            view.setImageResource(res);
        } catch (Throwable ignored) {
        }
        LayoutParams params = new LayoutParams(w, h);
        params.leftMargin = left;
        params.rightMargin = right;
        params.gravity = Gravity.CENTER_VERTICAL;
        mAcGroup.addView(view, params);
        return view;
    }

    private TextView acText() {
        TextView view = new TextView(getContext());
        view.setTextColor(HomeMetrics.CLUSTER_CLOCK_COLOR);
        view.setTextSize(TypedValue.COMPLEX_UNIT_PX, dp(AC_TEXT_SIZE));
        view.setGravity(Gravity.CENTER_VERTICAL);
        view.setSingleLine(true);
        LayoutParams params = new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
        params.gravity = Gravity.CENTER_VERTICAL;
        mAcGroup.addView(view, params);
        return view;
    }

    public void onResume() {
        mResumed = true;
        updateClock();
        mHandler.removeCallbacks(mBindHardwareRunnable);
        if (mHardwareEverBound) {
            bindHardware();
        } else {
            mHandler.postDelayed(mBindHardwareRunnable, HARDWARE_BIND_DELAY_MS);
        }
    }

    private void bindHardware() {
        if (mHardwareBound) {
            return;
        }
        mHardwareBound = true;
        mHardwareEverBound = true;
        if (mCarState == null) {
            mCarState = CarStateHub.get(getContext());
        }
        mCarState.addListener(this);
        mCarState.start();
        com.android.systemui.core.perf.MainThreadAndObservers.registerSystemObserversSafe(
                getContext(), mCarTypeObserver, KEY_SIM_CARTYPE);
        com.android.systemui.core.perf.MainThreadAndObservers.registerSystemObserversSafe(
                getContext(), mSimObserver,
                KEY_SIM_CAMERA, KEY_SIM_WIFI, KEY_SIM_BT, KEY_SIM_MUTE, KEY_SIM_SIGNAL);
        // S311DvrImpl.initDvrStatus() + initReceiver().
        try {
            mDvrStatus = CarDeckSettings.getInt(getContext(), KEY_CAMERA_STATUS, DVR_DEFAULT);
        } catch (Throwable t) {
            mDvrStatus = DVR_DEFAULT;
        }
        if (!mDvrReceiverRegistered) {
            mDvrReceiverRegistered = com.android.systemui.core.perf.MainThreadAndObservers
                    .registerReceiverSafe(getContext(), mDvrReceiver, new IntentFilter(ACTION_DVR_CAMERA));
        }
        if (mAc == null) {
            mAc = new AcSource(getContext(), new AcSource.Listener() {
                @Override
                public void onAcSnapshot(AcSource.Snapshot snapshot) {
                    mAcSnapshot = snapshot;
                    refreshAc();
                }
            });
        }
        mAc.start();
        mSignalSource.start();
        mHandler.removeCallbacks(mTicker);
        mHandler.post(mTicker);
    }

    public void onPause() {
        mResumed = false;
        mHandler.removeCallbacks(mBindHardwareRunnable);
        mHandler.removeCallbacks(mTicker);
        if (!mHardwareBound) {
            return;
        }
        mHardwareBound = false;
        if (mAc != null) {
            mAc.stop();
            mAc = null;
        }
        mSignalSource.stop();
        if (mDvrReceiverRegistered) {
            com.android.systemui.core.perf.MainThreadAndObservers
                    .unregisterReceiverSafe(getContext(), mDvrReceiver);
            mDvrReceiverRegistered = false;
        }
        com.android.systemui.core.perf.MainThreadAndObservers
                .unregisterObserverSafe(getContext(), mSimObserver);
        com.android.systemui.core.perf.MainThreadAndObservers
                .unregisterObserverSafe(getContext(), mCarTypeObserver);
        if (mCarState != null) {
            mCarState.removeListener(this);
            mCarState.stop();
        }
    }

    /** Factory {@code Clock.onAttachedToWindow()}: TIME_TICK / TIME_SET / TIMEZONE / CONFIGURATION. */
    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (!mClockAttached) {
            IntentFilter filter = new IntentFilter();
            filter.addAction(Intent.ACTION_TIME_TICK);
            filter.addAction(Intent.ACTION_TIME_CHANGED);
            filter.addAction(Intent.ACTION_TIMEZONE_CHANGED);
            filter.addAction(Intent.ACTION_CONFIGURATION_CHANGED);
            mClockAttached = com.android.systemui.core.perf.MainThreadAndObservers
                    .registerReceiverSafe(getContext(), mClockReceiver, filter, getHandler());
        }
        updateClock();
    }

    @Override
    protected void onDetachedFromWindow() {
        onPause();
        super.onDetachedFromWindow();
        if (mClockAttached) {
            com.android.systemui.core.perf.MainThreadAndObservers
                    .unregisterReceiverSafe(getContext(), mClockReceiver);
            mClockAttached = false;
        }
    }

    @Override
    public void onCarStateChanged() {
        refreshSignals();
    }

    private void refresh() {
        updateClock();
        refreshSignals();
        refreshAc();
    }

    /**
     * Factory {@code Clock.getSmallTime()}: 24h → {@code HH:mm}; 12h → {@code am_time/pm_time + " " + hh:mm}
     * (am when hour &lt; 12). Second line: {@code 周X MM/dd}, sized + X-scaled to the time's ink width.
     */
    private void updateClock() {
        Context context = getContext();
        boolean is24 = DateFormat.is24HourFormat(context);
        long nowMs = System.currentTimeMillis();
        mClockNow.setTime(nowMs);
        java.util.TimeZone tz = java.util.TimeZone.getDefault();
        Locale locale = Locale.getDefault();
        if (mFmt24 == null || !locale.equals(mFmtLocale) || !tz.equals(mFmtTz)) {
            mFmtLocale = locale;
            mFmtTz = tz;
            mFmt24 = new SimpleDateFormat("HH:mm", locale);
            mFmt24.setTimeZone(tz);
            mFmt12 = new SimpleDateFormat("hh:mm", locale);
            mFmt12.setTimeZone(tz);
        }
        mClockCal.setTimeZone(tz);
        mClockCal.setTimeInMillis(nowMs);
        String time = (is24 ? mFmt24 : mFmt12).format(mClockNow);
        if (!is24) {
            boolean am = mClockCal.get(java.util.Calendar.HOUR_OF_DAY) < 12;
            String ampm;
            try {
                ampm = context.getString(am ? R.string.am_time : R.string.pm_time);
            } catch (Throwable ignored) {
                ampm = am ? "AM" : "PM";
            }
            time = ampm + " " + time;
        }
        int dow = mClockCal.get(java.util.Calendar.DAY_OF_WEEK); // SUNDAY=1 .. SATURDAY=7
        int month = mClockCal.get(java.util.Calendar.MONTH) + 1;
        int day = mClockCal.get(java.util.Calendar.DAY_OF_MONTH);
        StringBuilder dateSb = new StringBuilder(9);
        dateSb.append(WEEK_CN[(dow - 1) % 7]).append(' ');
        if (month < 10) dateSb.append('0');
        dateSb.append(month).append('/');
        if (day < 10) dateSb.append('0');
        dateSb.append(day);
        String date = dateSb.toString();
        if (time.equals(mLastTimeText) && date.equals(mLastDateText)) {
            return;
        }
        mLastTimeText = time;
        mLastDateText = date;
        mClockTime.setText(time);
        mClockDate.setText(date);
        alignDateWidth(time, date);
    }

    /**
     * Width match: pick the date size so its natural width ≈ the time's ({@code clamp 12..18}),
     * then cover the remainder with {@code textScaleX} ({@code clamp 0.75..1.15}). Time stays natural.
     */
    private void alignDateWidth(String time, String date) {
        mMeasurePaint.set(mClockTime.getPaint());
        float timeSize = dp(HomeMetrics.CLUSTER_CLOCK_TEXT);
        mMeasurePaint.setTextSize(timeSize);
        mMeasurePaint.setTextScaleX(1f);
        float timeW = mMeasurePaint.measureText(time);
        float dateW = mMeasurePaint.measureText(date);
        if (timeW <= 0f || dateW <= 0f) {
            return;
        }
        float size = timeSize * timeW / dateW;
        size = Math.max(dp(CLOCK_DATE_MIN), Math.min(dp(CLOCK_DATE_MAX), size));
        mMeasurePaint.setTextSize(size);
        float dateW2 = mMeasurePaint.measureText(date);
        // Advance widths include side bearings (e.g. the wide bearings of "1"), so the X-scale is
        // matched on ink bounds — that is what the eye (and the pixel check) compares.
        mMeasurePaint.getTextBounds(date, 0, date.length(), mInkRect);
        float dateInk = mInkRect.width();
        mMeasurePaint.setTextSize(timeSize);
        mMeasurePaint.getTextBounds(time, 0, time.length(), mInkRect);
        float timeInk = mInkRect.width();
        float scaleX = dateInk > 0f && timeInk > 0f ? timeInk / dateInk
                : (dateW2 > 0f ? timeW / dateW2 : 1f);
        scaleX = Math.max(CLOCK_SCALE_MIN, Math.min(CLOCK_SCALE_MAX, scaleX));
        mClockDate.setTextSize(TypedValue.COMPLEX_UNIT_PX, size);
        mClockDate.setTextScaleX(scaleX);
    }

    /** Factory {@code AirConditionView.updatViews()}. */
    private void refreshAc() {
        AcSource.Snapshot s = mAcSnapshot;
        if (!isAcOpen(s)) {
            setVisibilityIfChanged(mAcOff, VISIBLE);
            setVisibilityIfChanged(mAcLevelIcon, GONE);
            setVisibilityIfChanged(mAcPurifier, GONE);
            setVisibilityIfChanged(mAcDivider, GONE);
            setVisibilityIfChanged(mAcTemp, GONE);
            setVisibilityIfChanged(mAcFan, GONE);
            return;
        }
        String fanText = String.valueOf(s.windLevel);
        String carType = carType(s);
        String tempText;
        int levelVis = GONE;
        int purifierVis = GONE;
        if (CARTYPE_DOUBLE.equals(carType)) {
            // hasDoubleAirCondition(): float concatenation exactly like the factory ("25.0~26.0℃").
            tempText = factoryTemp(s.leftTemp) + "~" + factoryTemp(s.rightTemp) + DEGREE;
            purifierVis = s.ionizerOn ? VISIBLE : GONE;
        } else if (isAutoAirCondition(carType)) {
            tempText = factoryTemp(s.leftTemp) + DEGREE;
        } else {
            levelVis = VISIBLE;
            // 0 on this channel means "no electric level", never a real gear.
            tempText = s.electricTemperature > 0
                    ? s.electricTemperature + ELECTRIC_LEVEL : OFF_TEXT;
        }
        setVisibilityIfChanged(mAcOff, GONE);
        setVisibilityIfChanged(mAcFan, VISIBLE);
        setTextIfChanged(mAcFan, fanText);
        setVisibilityIfChanged(mAcTemp, VISIBLE);
        setTextIfChanged(mAcTemp, tempText);
        setVisibilityIfChanged(mAcDivider, VISIBLE);
        setVisibilityIfChanged(mAcLevelIcon, levelVis);
        setVisibilityIfChanged(mAcPurifier, purifierVis);
    }

    private static void setVisibilityIfChanged(android.view.View view, int visibility) {
        if (view != null && view.getVisibility() != visibility) {
            view.setVisibility(visibility);
        }
    }

    private static void setTextIfChanged(TextView view, String text) {
        if (view == null) return;
        CharSequence cur = view.getText();
        if (cur == null || !text.contentEquals(cur)) {
            view.setText(text);
        }
    }

    /**
     * Factory S311AirConditionImpl: open = {@code windLevel > 0 && windLevel != 255}. The simulated
     * channel never drops the wind level, so there {@code cardeck_ac_sim_on} (frontMain) also gates it.
     */
    private static boolean isAcOpen(AcSource.Snapshot s) {
        if (s == null || !s.valid) {
            return false;
        }
        boolean windOpen = s.windLevel > 0 && s.windLevel != 255;
        if (windOpen && (s.real || s.on)) {
            return true;
        }
        return s.on && s.real;
    }

    /** {@code -1} → 17.5, {@code -2} → 32.5 (getAirConditionValue / onACTempChanged). */
    private static float factoryTemp(float t) {
        if (t == -1.0f) {
            return 17.5f;
        }
        if (t == -2.0f) {
            return 32.5f;
        }
        return t;
    }

    /** AppGlobal.isAutoAirCondition(): not CARTYPE_1/2/3/6. */
    private static boolean isAutoAirCondition(String carType) {
        return !"CHANGAN_S311_CARTYPE_1".equals(carType)
                && !"CHANGAN_S311_CARTYPE_2".equals(carType)
                && !"CHANGAN_S311_CARTYPE_3".equals(carType)
                && !"CHANGAN_S311_CARTYPE_6".equals(carType);
    }

    /**
     * {@code cardeck_status_sim_cartype} override first; otherwise the factory value from {@link
     * com.android.systemui.car.CarTypeProvider} ({@code persist.sys.cartype}, else the MCU offline
     * config). Falls back to the simulated default only when nothing was configured and the feed is
     * simulated.
     */
    private String carType(AcSource.Snapshot s) {
        String sim = CarDeckSettings.getString(getContext(), KEY_SIM_CARTYPE);
        if (sim != null && sim.trim().length() > 0) {
            return sim.trim();
        }
        String factory = reflectCarType();
        if (factory != null && factory.length() > 0) {
            return factory;
        }
        return s != null && s.real ? "" : CARTYPE_DOUBLE;
    }

    private String reflectCarType() {
        if (mCarTypeResolved) {
            return mReflectedCarType;
        }
        mCarTypeResolved = true;
        String value = com.android.systemui.car.CarTypeProvider.get();
        mReflectedCarType = value == null || value.length() == 0 ? null : value;
        return mReflectedCarType;
    }

    /** Factory order: (air) → USB → DVR → WIFI → BT → MUTE → (signal) → clock. */
    private void refreshSignals() {
        // USB: factory S311UsbImpl.getUsbStatus() always returns false, so UsbView never shows on
        // S311. Kept in the row (layout order) but permanently GONE on purpose.
        if (mUsb.getVisibility() != GONE) {
            mUsb.setVisibility(GONE);
        }

        // DVR: hasDvrDevice() (car type == CARTYPE_10) → always visible; icon follows status == 1.
        boolean showDvr = CARTYPE_DOUBLE.equals(carType(mAcSnapshot));
        int dvrVis = showDvr ? VISIBLE : GONE;
        if (dvrVis != mLastDvrVis) {
            mLastDvrVis = dvrVis;
            mDvr.setVisibility(dvrVis);
        }
        if (showDvr) {
            int dvrRes = dvrStatus() == 1
                    ? R.drawable.jg_dvr_status_record : R.drawable.jg_dvr_status_record_disable;
            if (dvrRes != mLastDvrRes) {
                mLastDvrRes = dvrRes;
                mDvr.setImageResource(dvrRes);
            }
        }

        // WIFI: visible only when wifi is enabled; connected → full_3, otherwise full_1.
        CarStateHub carState = mCarState;
        int wifi = simInt(KEY_SIM_WIFI, -1);
        boolean wifiOn = wifi >= 0 ? wifi > 0 : (carState != null && carState.isWifiEnabled());
        boolean wifiConnected = wifi >= 0 ? wifi == 2 : (carState != null && carState.isWifiConnected());
        int wifiVis = wifiOn ? VISIBLE : GONE;
        if (wifiVis != mLastWifiVis) {
            mLastWifiVis = wifiVis;
            mWifi.setVisibility(wifiVis);
        }
        int wifiRes = wifiConnected ? R.drawable.jg_ic_wifi_full_3 : R.drawable.jg_ic_wifi_full_1;
        if (wifiRes != mLastWifiRes) {
            mLastWifiRes = wifiRes;
            mWifi.setImageResource(wifiRes);
        }

        // BT: factory BtPhoneManager power == 12 → visible; hfp == 2 → jg_ic_bt else jg_ic_bt_noconn.
        int bt = simInt(KEY_SIM_BT, -1);
        boolean btOn = bt >= 0 ? bt > 0 : (carState != null && carState.isBluetoothEnabled());
        boolean btConnected = bt >= 0 ? bt == 2 : (carState != null && carState.isBluetoothConnected());
        int btVis = btOn ? VISIBLE : GONE;
        if (btVis != mLastBtVis) {
            mLastBtVis = btVis;
            mBluetooth.setVisibility(btVis);
        }
        int btRes = btConnected ? R.drawable.jg_ic_bt : R.drawable.jg_ic_bt_noconn;
        if (btRes != mLastBtRes) {
            mLastBtRes = btRes;
            mBluetooth.setImageResource(btRes);
        }

        // MUTE: factory S311MuteImpl (SettingManager.getSettingsInfo().isMute) → show only when muted.
        int mute = simInt(KEY_SIM_MUTE, -1);
        boolean muted = mute >= 0 ? mute == 1 : (carState != null && carState.isMuted());
        int muteVis = muted ? VISIBLE : GONE;
        if (muteVis != mLastMuteVis) {
            mLastMuteVis = muteVis;
            mMute.setVisibility(muteVis);
        }

        applySignalTints();
        refreshSignal();
    }

    /**
     * Factory {@code SignalView}: always visible, default {@code jg_ic_no_signal}; matrix pick by
     * (type, level). {@code cardeck_status_sim_signal="type,level"} is used while coagent.tbox is not
     * connected (AVD); unset / unparsable → real feed (default 0,0).
     */
    private void refreshSignal() {
        int type = mSignalType;
        int level = mSignalLevel;
        int[] sim = mSignalSource.isConnected() ? null : simSignal();
        if (sim != null) {
            type = sim[0];
            level = sim[1];
        }
        int id = JG_SIGNAL_STRENGTH[0][0];
        if (type > 0 && level >= 0) {
            if (type < JG_SIGNAL_STRENGTH.length && level < JG_SIGNAL_STRENGTH[type].length) {
                id = JG_SIGNAL_STRENGTH[type][level];
            }
        } else if (type < 0) {
            if (level >= 0 && level < JG_SIGNAL_STRENGTH[0].length) {
                id = JG_SIGNAL_STRENGTH[0][level];
            }
        }
        if (id != mLastSignalRes) {
            mLastSignalRes = id;
            mSignal.setImageResource(id);
        }
        if (mSignal.getVisibility() != VISIBLE) {
            mSignal.setVisibility(VISIBLE);
        }
        mLastSignalType = type;
        mLastSignalLevel = level;
        applySignalTints();
        mSignal.setContentDescription(signalDescription(type, level));
        if (mBluetooth != null) {
            mBluetooth.setContentDescription(mBluetooth.getVisibility() == VISIBLE
                    ? (mLastBtRes == R.drawable.jg_ic_bt ? "蓝牙已连接" : "蓝牙未连接")
                    : "蓝牙已关闭");
        }
    }

    /** Spoken / hovered meaning for the factory signal glyph, which is otherwise just grey bars. */
    private static String signalDescription(int type, int level) {
        String kind = type <= 0 ? "无网络" : type == 1 ? "2G" : type == 2 ? "3G" : "4G";
        if (type <= 0 && level <= 0) {
            return "无移动信号";
        }
        return kind + " 信号 " + Math.max(0, level) + " 格";
    }

    private int[] simSignal() {
        String value = CarDeckSettings.getString(getContext(), KEY_SIM_SIGNAL);
        if (value == null) {
            return null;
        }
        String[] parts = value.split(",");
        if (parts.length != 2) {
            return null;
        }
        try {
            return new int[] {Integer.parseInt(parts[0].trim()), Integer.parseInt(parts[1].trim())};
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private int dvrStatus() {
        int sim = simInt(KEY_SIM_CAMERA, Integer.MIN_VALUE);
        return sim != Integer.MIN_VALUE ? sim : mDvrStatus;
    }

    private int simInt(String key, int fallback) {
        String value = CarDeckSettings.getString(getContext(), key);
        if (value == null || value.trim().length() == 0) {
            return fallback;
        }
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private int dp(int value) {
        return value;
    }
}
