package com.android.systemui.launcher.home;

import android.app.Activity;
import android.content.Context;
import android.content.ContextWrapper;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.text.TextUtils;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.android.systemui.carplay.AirPlayPersistence;
import com.android.systemui.carplay.CarPlayCore;
import com.android.systemui.carplay.CarPlayTransport;
import com.android.systemui.carplay.model.WirelessHotspotMode;
import com.android.systemui.ui.CarDeckTheme;
import com.android.systemui.ui.GlassSurface;

import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * 手机卡状态 3「已连接（非 USB）」面板，占满卡片内容区（317×252 卡减去 padding 后约 277×222），
 * 自身背景透明（卡底由外部 {@link GlassSurface} 画）。
 *
 * <pre>
 * ┌ [小手机图] 设备名……………… [模式 ▾] ┐  顶行 64dp
 * │ 中区（直连 / 热点 / 局域网三选一）    │  weight=1，topMargin 8dp
 * └ [        连接CarPlay        ]       ┘  44dp
 * </pre>
 *
 * 数据全部经 {@link PhoneWifiSource}。{@link #refresh()} 重读设备名 / 模式并重建中区。
 */
public final class PhoneConnectedPanel extends LinearLayout {

    private static final String TAG = "CarDeck.PhonePanel";

    private static final int WHITE = 0xFFFFFFFF;
    private static final int TITLE = 0xA8FFFFFF;
    private static final int ARROW = 0xB3FFFFFF;
    private static final int DEVICE_PRESSED = 0x26FFFFFF;
    private static final int BUTTON_BLUE = 0x666B9DFF;
    private static final int BUTTON_BLUE_PRESSED = 0x996B9DFF;
    private static final int GHOST = 0x33FFFFFF;
    private static final int GHOST_PRESSED = 0x4DFFFFFF;
    private static final int ERROR = CarDeckTheme.SEMANTIC_DANGER;
    private static final int GREEN = CarDeckTheme.SEMANTIC_OK;
    private static final int WARN = CarDeckTheme.SEMANTIC_WARN;
    private static final long ERROR_HOLD_MS = 3000L;

    private static final String NO_DEVICE = "未连接";
    private static final String LABEL_DIRECT = "直连";
    private static final String LABEL_HOTSPOT = "热点";
    private static final String LABEL_LAN = "局域网";

    private final PhoneWifiSource mWifi;
    private final LinearLayout mDeviceTrigger;
    private final PhoneMiniIconView mMiniIcon;
    private final TextView mName;
    private final DownChevronView mChevron;
    private final PhoneTagView mModeTag;
    private final FrameLayout mMiddle;
    private final TextView mError;
    private final TextView mConnect;
    private CarDeckTheme.Palette mPalette;
    private boolean mThemeApplied;

    private WirelessHotspotMode mMode = WirelessHotspotMode.WIFI_P2P;
    private boolean mAttached;
    /** Guards one-shot auto-open when entering MANUAL hotspot mode so a failure won't spin. */
    private boolean mAutoHotspotAttempted;
    private boolean mAutoHotspotInFlight;
    /** 底部《连接CarPlay》被点击后的回调（卡片用它切到「连接中」整卡视图再发起连接）。 */
    private Runnable mOnConnectRequested;
    /** 顶行设备名区域被点击后的回调（打开蓝牙设备选择弹窗切换设备）。 */
    private Runnable mOnSwitchDeviceRequested;
    /** Live name pushed by {@code coagent.bluetooth}; empty means "fall back to prefs". */
    private String mDeviceName = "";
    private boolean mDeviceConnected;
    private boolean mDeviceKnown;

    private final Runnable mHideError = new Runnable() {
        @Override
        public void run() {
            mError.setVisibility(GONE);
        }
    };

    private final Runnable mRefreshRunnable = new Runnable() {
        @Override
        public void run() {
            if (mAttached) {
                refresh();
            }
        }
    };

    public PhoneConnectedPanel(Context context) {
        super(context);
        mPalette = CarDeckTheme.current(context);
        setOrientation(VERTICAL);
        setBackgroundDrawable(null);
        mWifi = new PhoneWifiSource(context);

        // 1. 顶行
        LinearLayout top = new LinearLayout(context);
        top.setOrientation(HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        addView(top, new LayoutParams(LayoutParams.MATCH_PARENT, dp(44)));

        // 左侧蓝牙设备入口（小手机图标 + 设备名 + 下三角）：点击打开蓝牙设备选择弹窗切换设备。
        mDeviceTrigger = new LinearLayout(context);
        mDeviceTrigger.setOrientation(HORIZONTAL);
        mDeviceTrigger.setGravity(Gravity.CENTER_VERTICAL);
        mDeviceTrigger.setBackgroundDrawable(pill(0x00000000, DEVICE_PRESSED, 10));
        mDeviceTrigger.setPadding(0, 0, dp(6), 0);
        mDeviceTrigger.setClickable(true);
        mDeviceTrigger.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                if (mOnSwitchDeviceRequested != null) {
                    mOnSwitchDeviceRequested.run();
                }
            }
        });
        LayoutParams triggerLp = new LayoutParams(0, LayoutParams.MATCH_PARENT, 1f);
        triggerLp.rightMargin = dp(8);
        top.addView(mDeviceTrigger, triggerLp);

        mMiniIcon = new PhoneMiniIconView(context);
        LayoutParams miniLp = new LayoutParams(dp(26), dp(44));
        miniLp.gravity = Gravity.CENTER_VERTICAL;
        mDeviceTrigger.addView(mMiniIcon, miniLp);

        mName = new TextView(context);
        mName.setTextColor(WHITE);
        mName.setTextSize(TypedValue.COMPLEX_UNIT_PX, dp(16));
        mName.setMaxLines(1);
        mName.setSingleLine(true);
        mName.setEllipsize(TextUtils.TruncateAt.END);
        mName.setGravity(Gravity.CENTER_VERTICAL);
        LayoutParams nameLp = new LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f);
        nameLp.leftMargin = dp(10);
        mDeviceTrigger.addView(mName, nameLp);

        LayoutParams chevronLp = new LayoutParams(dp(10), dp(10));
        chevronLp.leftMargin = dp(4);
        mChevron = new DownChevronView(context);
        mDeviceTrigger.addView(mChevron, chevronLp);

        mModeTag = new PhoneTagView(context);
        mModeTag.setOnTagClick(new Runnable() {
            @Override
            public void run() {
                openModePicker();
            }
        });
        top.addView(mModeTag, new LayoutParams(LayoutParams.WRAP_CONTENT,
                LayoutParams.WRAP_CONTENT));

        // 2. 中区 + 叠加在底部的红字错误行
        FrameLayout middleBox = new FrameLayout(context);
        LayoutParams midLp = new LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f);
        midLp.topMargin = dp(8);
        addView(middleBox, midLp);
        mMiddle = new FrameLayout(context);
        middleBox.addView(mMiddle, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        mError = new TextView(context);
        mError.setTextColor(ERROR);
        mError.setTextSize(TypedValue.COMPLEX_UNIT_PX, dp(12));
        mError.setSingleLine(true);
        mError.setEllipsize(TextUtils.TruncateAt.END);
        mError.setGravity(Gravity.CENTER);
        mError.setVisibility(GONE);
        FrameLayout.LayoutParams errLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM);
        errLp.bottomMargin = dp(4);
        middleBox.addView(mError, errLp);

        // 3. 底部按钮
        mConnect = new TextView(context);
        mConnect.setText("连接CarPlay");
        mConnect.setTextColor(WHITE);
        mConnect.setTextSize(TypedValue.COMPLEX_UNIT_PX, dp(18));
        mConnect.setGravity(Gravity.CENTER);
        mConnect.setSingleLine(true);
        mConnect.setClickable(true);
        mConnect.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                requestConnect();
            }
        });
        addView(mConnect, new LayoutParams(LayoutParams.MATCH_PARENT, dp(44)));
        applyTheme(mPalette);
    }

    public void applyTheme(CarDeckTheme.Palette palette) {
        if (palette == null) return;
        if (mThemeApplied && mPalette == palette) return;
        mPalette = palette;
        mThemeApplied = true;
        mMiniIcon.applyTheme(palette);
        mName.setTextColor(palette.textPrimary);
        mChevron.setColor(palette.textSecondary);
        mModeTag.applyTheme(palette);
        mConnect.setBackgroundDrawable(GlassSurface.pillButtonDrawable(palette, true, dp(22)));
        mConnect.setTextColor(WHITE);
        // Hidden panels are populated by refresh() when the card shows them. Avoid Wi-Fi IPC
        // and creating rows that would be discarded before their first display.
        if (isShown()) {
            rebuildMiddle();
        }
    }

    // ------------------------------------------------------------------ lifecycle

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        mAttached = true;
        if (getVisibility() == VISIBLE) {
            refresh();
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        mAttached = false;
        removeCallbacks(mHideError);
        removeCallbacks(mRefreshRunnable);
        super.onDetachedFromWindow();
    }

    /** 重读设备名 / 模式，重建中区。主线程调用。 */
    public void refresh() {
        String name = deviceName();
        mName.setText(name);
        mDeviceTrigger.setContentDescription("切换蓝牙设备 " + name);
        mMode = mWifi.mode();
        if (mMode != WirelessHotspotMode.MANUAL) {
            mAutoHotspotAttempted = false;
            mAutoHotspotInFlight = false;
        }
        mModeTag.setValue(modeLabel(mMode));
        rebuildMiddle();
        maybeAutoOpenHotspot("panel_refresh");
        setContentDescription("手机 已连接 " + mName.getText() + " " + modeLabel(mMode));
    }

    /**
     * When the selected wireless mode is MANUAL (车机热点) and SoftAP is not yet up, trigger a
     * single automatic enable attempt via {@link PhoneWifiSource#openHotspotAsync} instead of
     * waiting for the user to tap the fallback button.
     */
    private void maybeAutoOpenHotspot(final String source) {
        if (mMode != WirelessHotspotMode.MANUAL) {
            return;
        }
        if (mAutoHotspotAttempted || mAutoHotspotInFlight) {
            return;
        }
        if (mWifi.isHotspotEnabled()) {
            mAutoHotspotAttempted = true;
            return;
        }
        mAutoHotspotAttempted = true;
        mAutoHotspotInFlight = true;
        Log.i(TAG, "HOTSPOT.auto triggering auto-open source=" + source);
        mWifi.openHotspotAsync(source, new PhoneWifiSource.DetailedResultCallback() {
            @Override
            public void onResult(boolean ok, String diagnostic) {
                mAutoHotspotInFlight = false;
                if (!mAttached) {
                    return;
                }
                rebuildMiddle();
                if (!ok && !mWifi.isHotspotEnabled()) {
                    showError("热点打开失败");
                }
            }
        });
    }

    /** 面板底部红字提示 3 秒（CarPlay 失败 / 热点保存失败）。 */
    public void showError(String message) {
        removeCallbacks(mHideError);
        mError.setText(message == null || message.length() == 0 ? "连接失败" : message);
        mError.setVisibility(VISIBLE);
        postDelayed(mHideError, ERROR_HOLD_MS);
    }

    /** 底部《连接CarPlay》被点击时先回调卡片（卡片切「连接中」视图），由卡片决定何时真正发起连接。 */
    public void setOnConnectRequested(Runnable r) {
        mOnConnectRequested = r;
    }

    /** 顶行设备名区域被点击时回调卡片（打开蓝牙设备选择弹窗切换蓝牙设备）。 */
    public void setOnSwitchDeviceRequested(Runnable r) {
        mOnSwitchDeviceRequested = r;
    }

    // ------------------------------------------------------------------ 模式

    private void openModePicker() {
        List<WirelessHotspotMode> values = Arrays.asList(WirelessHotspotMode.WIFI_P2P,
                WirelessHotspotMode.MANUAL, WirelessHotspotMode.EXISTING_WIFI);
        List<String> labels = Arrays.asList(LABEL_DIRECT, LABEL_HOTSPOT, LABEL_LAN);
        new TagDropdownDialog(host(), "连接方式", values, labels, mMode,
                new TagDropdownDialog.OnPick() {
                    @Override
                    public void onPick(Object value, String label) {
                        switchMode((WirelessHotspotMode) value);
                    }
                }).showSafely();
    }

    private void switchMode(WirelessHotspotMode mode) {
        if (mode == null) {
            return;
        }
        // 照 CarDeck saveHomeConnectionTab + prepareHomeConnectionRadio：先存 tab（mode +
        // wireless_enabled 一起写），再由后台编排电台 —— 热点 tab 开热点，直连/局域网 tab
        // 先关热点（释放射频）再确保 Wi‑Fi 打开。
        String tab = tabOf(mode);
        mMode = mode;
        mAutoHotspotAttempted = (mode == WirelessHotspotMode.MANUAL);
        mAutoHotspotInFlight = (mode == WirelessHotspotMode.MANUAL);
        mWifi.setMode(mode);
        mWifi.saveHomeTab(tab);
        Log.i("CarDeck.PhonePanel", "switch mode=" + mode + " tab=" + tab);
        rebuildMiddle();
        mModeTag.setValue(modeLabel(mode));
        mWifi.prepareRadio(tab, new Runnable() {
            @Override
            public void run() {
                mAutoHotspotInFlight = false;
                if (!mAttached) {
                    return;
                }
                refresh();
                if (WirelessHotspotMode.MANUAL == mode && !mWifi.isHotspotEnabled()) {
                    showError("热点打开失败");
                }
            }
        });
    }

    private static String tabOf(WirelessHotspotMode mode) {
        if (mode == WirelessHotspotMode.MANUAL) {
            return "hotspot";
        }
        if (mode == WirelessHotspotMode.EXISTING_WIFI) {
            return "lan";
        }
        return "direct";
    }

    // ------------------------------------------------------------------ 中区

    private void rebuildMiddle() {
        mMiddle.removeAllViews();
        Context context = getContext();
        View content;
        if (mMode == WirelessHotspotMode.MANUAL) {
            content = buildHotspot(context);
        } else if (mMode == WirelessHotspotMode.EXISTING_WIFI) {
            content = buildLan(context);
        } else {
            content = buildDirect(context);
        }
        mMiddle.addView(content, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.CENTER));
    }

    /** 直连：两行 ——「车机 Wi-Fi」开关状态 +「Wi-Fi Direct 信道」下拉（照 CarDeck 顺序）。 */
    private View buildDirect(Context context) {
        LinearLayout col = column(context);
        final boolean on = mWifi.isWifiEnabled();
        View wifiRow = row(context, "车机 Wi-Fi", on ? "已开启" : "未开启",
                new Runnable() {
                    @Override
                    public void run() {
                        if (mWifi.isWifiEnabled()) {
                            // CarDeck：已开时点击不做事。
                            return;
                        }
                        mWifi.enableWifiAsync(new PhoneWifiSource.ResultCallback() {
                            @Override
                            public void onResult(boolean ok) {
                                if (!mAttached) {
                                    return;
                                }
                                refresh();
                                if (!ok) {
                                    showError("打开 Wi-Fi 失败");
                                }
                            }
                        });
                    }
                }, false, on ? GREEN : WARN);
        col.addView(wifiRow);

        final int current = mWifi.channel();
        col.addView(row(context, "网络信道", PhoneWifiSource.channelLabel(current),
                new Runnable() {
                    @Override
                    public void run() {
                        openChannelPicker();
                    }
                }, true, mPalette != null ? mPalette.textPrimary : WHITE));
        return col;
    }

    private void openChannelPicker() {
        List<Integer> values = PhoneWifiSource.channelChoices();
        List<String> labels = new ArrayList<String>();
        for (Integer ch : values) {
            labels.add(PhoneWifiSource.channelLabel(ch));
        }
        new TagDropdownDialog(host(), "网络信道", values, labels, Integer.valueOf(mWifi.channel()),
                new TagDropdownDialog.OnPick() {
                    @Override
                    public void onPick(Object value, String label) {
                        mWifi.setChannel(((Integer) value).intValue());
                        refresh();
                    }
                }).showSafely();
    }

    /**
     * 热点：
     *  - 未开 → 显示「打开车载热点」按钮（点击重试并记 HOTSPOT.auto）；
     *  - 已开 → 显示置灰不可点的「热点已开启」状态按钮 + WiFi 名称 / WiFi 密码。
     */
    private View buildHotspot(Context context) {
        if (!mWifi.isHotspotEnabled()) {
            return centered(ghostButton(context, "打开车载热点", new Runnable() {
                @Override
                public void run() {
                    mWifi.openHotspotAsync("panel_manual_retry",
                            new PhoneWifiSource.DetailedResultCallback() {
                                @Override
                                public void onResult(boolean ok, String diagnostic) {
                                    if (!mAttached) {
                                        return;
                                    }
                                    refresh();
                                    if (!ok && !mWifi.isHotspotEnabled()) {
                                        showError("热点打开失败");
                                    }
                                }
                            });
                }
            }));
        }
        LinearLayout col = column(context);
        int primary = mPalette != null ? mPalette.textPrimary : WHITE;
        TextView enabledBtn = disabledGhostButton(context, "热点已开启");
        LayoutParams btnLp = new LayoutParams(dp(140), dp(30));
        btnLp.gravity = Gravity.CENTER_HORIZONTAL;
        btnLp.bottomMargin = dp(4);
        col.addView(enabledBtn, btnLp);
        col.addView(row(context, "WiFi 名称", mWifi.hotspotSsid(), new Runnable() {
            @Override
            public void run() {
                editHotspot(false);
            }
        }, false, primary));
        View passRow = row(context, "WiFi 密码", mWifi.hotspotPass(), new Runnable() {
            @Override
            public void run() {
                editHotspot(true);
            }
        }, false, primary);
        ((LayoutParams) passRow.getLayoutParams()).topMargin = dp(4);
        col.addView(passRow);
        return col;
    }

    private TextView disabledGhostButton(Context context, String text) {
        TextView button = new TextView(context);
        button.setText(text);
        button.setTextColor(mPalette != null ? mPalette.textSecondary : TITLE);
        button.setTextSize(TypedValue.COMPLEX_UNIT_PX, dp(14));
        button.setGravity(Gravity.CENTER);
        button.setSingleLine(true);
        button.setBackgroundDrawable(GlassSurface.pillButtonDrawable(
                mPalette != null ? mPalette : CarDeckTheme.current(context), false, dp(16)));
        button.setEnabled(false);
        button.setClickable(false);
        button.setAlpha(0.55f);
        return button;
    }

    private void editHotspot(final boolean password) {
        final String ssid = mWifi.hotspotSsid();
        final String pass = mWifi.hotspotPass();
        ValueEditDialog.Validator validator = password
                ? new ValueEditDialog.Validator() {
                    @Override
                    public String validate(String value) {
                        int len = value == null ? 0 : value.length();
                        return len < 8 || len > 63 ? "密码需为 8–63 位" : null;
                    }
                }
                : new ValueEditDialog.Validator() {
                    @Override
                    public String validate(String value) {
                        if (value == null || value.length() == 0) {
                            return "WiFi 名称不能为空";
                        }
                        if (value.indexOf('\u0000') >= 0) {
                            return "WiFi 名称包含非法字符";
                        }
                        if (value.getBytes(Charset.forName("UTF-8")).length > 32) {
                            return "WiFi 名称不能超过 32 字节";
                        }
                        return null;
                    }
                };
        new ValueEditDialog(host(), password ? "WiFi 密码" : "WiFi 名称",
                password ? pass : ssid, password ? "8–63 位密码" : "热点名称", password,
                validator, new ValueEditDialog.OnConfirm() {
                    @Override
                    public boolean onConfirm(String value) {
                        String newSsid = password ? ssid : value;
                        String newPass = password ? value : pass;
                        mWifi.saveHotspot(newSsid, newPass, new PhoneWifiSource.ResultCallback() {
                            @Override
                            public void onResult(boolean ok) {
                                if (!mAttached) {
                                    return;
                                }
                                refresh();
                                if (!ok) {
                                    showError("热点重启失败");
                                }
                            }
                        });
                        refresh();
                        return true;
                    }
                }).showSafely();
    }

    /** 局域网：已连 →「已连接 Wi-Fi」+「选择其它 Wi-Fi」按钮；未连 → 警告文案 +「连接 Wi-Fi」。 */
    private View buildLan(Context context) {
        final String ssid = mWifi.currentSsid();
        Runnable open = new Runnable() {
            @Override
            public void run() {
                openWifiPicker(ssid);
            }
        };
        if (ssid.length() > 0) {
            LinearLayout col = column(context);
            col.addView(row(context, "已连接 Wi-Fi", ssid, null, false, GREEN));
            View btn = ghostButton(context, "选择其它 Wi-Fi", open);
            LinearLayout.LayoutParams lp =
                    new LinearLayout.LayoutParams(dp(140), dp(34));
            lp.topMargin = dp(10);
            lp.gravity = Gravity.CENTER_HORIZONTAL;
            col.addView(btn, lp);
            return col;
        }
        LinearLayout col = column(context);
        TextView warn = new TextView(context);
        warn.setText("车机未连接 Wi-Fi");
        warn.setTextColor(WARN);
        warn.setTextSize(TypedValue.COMPLEX_UNIT_PX, dp(13));
        warn.setSingleLine(true);
        LinearLayout.LayoutParams warnLp =
                new LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT,
                        LayoutParams.WRAP_CONTENT);
        warnLp.gravity = Gravity.CENTER_HORIZONTAL;
        col.addView(warn, warnLp);
        View btn = ghostButton(context, "连接 Wi-Fi", open);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(140), dp(34));
        lp.topMargin = dp(10);
        lp.gravity = Gravity.CENTER_HORIZONTAL;
        col.addView(btn, lp);
        return col;
    }

    private View centered(View child) {
        FrameLayout box = new FrameLayout(getContext());
        box.addView(child, new FrameLayout.LayoutParams(dp(140), dp(34), Gravity.CENTER));
        return box;
    }

    private View ghostButton(Context context, String text, final Runnable action) {
        TextView button = new TextView(context);
        button.setText(text);
        button.setTextColor(mPalette != null ? mPalette.textPrimary : WHITE);
        button.setTextSize(TypedValue.COMPLEX_UNIT_PX, dp(15));
        button.setGravity(Gravity.CENTER);
        button.setSingleLine(true);
        button.setBackgroundDrawable(GlassSurface.pillButtonDrawable(
                mPalette != null ? mPalette : CarDeckTheme.current(context), false, dp(22)));
        button.setClickable(true);
        button.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                action.run();
            }
        });
        return button;
    }

    private void openWifiPicker(String currentSsid) {
        // 卡片里保留「当前网络高亮」（用户明确要求），因此不排除已连项；CarDeck 的「排除当前」
        // 是它独立设置页的取舍，这里以高亮为准。
        WifiPickerDialog dialog = new WifiPickerDialog(host(), mWifi);
        dialog.setOnConnected(mRefreshRunnable);
        dialog.showSafely();
    }

    // ------------------------------------------------------------------ CarPlay

    /** 局域网模式前置校验：必须已连 Wi-Fi 且具备该 SSID 的密码；通过后才回调卡片进入「连接中」。 */
    private void requestConnect() {
        if (mMode == WirelessHotspotMode.EXISTING_WIFI) {
            final String curSsid = mWifi.currentSsid();
            if (curSsid.length() == 0) {
                showError("请先连接 Wi-Fi");
                return;
            }
            String savedSsid = mWifi.savedExistingSsid();
            String savedPass = mWifi.savedExistingPass();
            if (!curSsid.equals(savedSsid) || savedPass.length() == 0) {
                promptLanPassword(curSsid);
                return;
            }
        }
        proceedToConnect();
    }

    private void promptLanPassword(final String ssid) {
        new ValueEditDialog(host(), "Wi-Fi 密码 · " + ssid, "", "请输入该 Wi-Fi 密码（无密码可直接确定）",
                true, null, new ValueEditDialog.OnConfirm() {
            @Override
            public boolean onConfirm(String value) {
                String pass = value == null ? "" : value;
                try {
                    AirPlayPersistence.INSTANCE.saveExistingWifiCredentials(getContext(), ssid, pass);
                } catch (Throwable t) {
                    Log.w(TAG, "save existing wifi credentials failed: " + t);
                }
                proceedToConnect();
                return true;
            }
        }).showSafely();
    }

    private void proceedToConnect() {
        if (mOnConnectRequested != null) {
            mOnConnectRequested.run();
        } else {
            connectCarPlay(null, null);
        }
    }

    /** 按当前模式发起 CarPlay 连接（卡片在「连接中」视图显示后调用）。 */
    void connectCarPlay() {
        connectCarPlay(null, null);
    }

    /** 按当前模式发起 CarPlay 连接，并透传已选手机的蓝牙 MAC/名称给 `:carplay`。 */
    void connectCarPlay(String phoneAddress, String phoneName) {
        CarPlayTransport.Mode mode;
        if (mMode == WirelessHotspotMode.MANUAL) {
            mode = CarPlayTransport.Mode.HOTSPOT;
        } else if (mMode == WirelessHotspotMode.EXISTING_WIFI) {
            mode = CarPlayTransport.Mode.LAN;
        } else {
            mode = CarPlayTransport.Mode.DIRECT;
        }
        Log.i(TAG, "connect CarPlay mode=" + mode + " (hotspotMode=" + mMode + ")");
        try {
            CarPlayCore.connect(getContext(), mode, phoneAddress, phoneName);
        } catch (Throwable t) {
            Log.w(TAG, "CarPlayCore.connect(" + mode + ") failed: " + t);
            showError("CarPlay 启动失败");
        }
    }

    // ------------------------------------------------------------------ helpers

    private String deviceName() {
        if (mDeviceConnected && mDeviceName != null && mDeviceName.trim().length() > 0) {
            return mDeviceName.trim();
        }
        return NO_DEVICE;
    }

    /** Called from {@link PhoneLinkSource.NameListener}; {@code connected=false} clears the name. */
    public void setDeviceName(String name, boolean connected) {
        mDeviceName = connected && name != null ? name : "";
        mDeviceConnected = connected;
        mDeviceKnown = true;
    }

    private static String modeLabel(WirelessHotspotMode mode) {
        if (mode == WirelessHotspotMode.MANUAL) {
            return LABEL_HOTSPOT;
        }
        if (mode == WirelessHotspotMode.EXISTING_WIFI) {
            return LABEL_LAN;
        }
        return LABEL_DIRECT;
    }

    private LinearLayout column(Context context) {
        LinearLayout col = new LinearLayout(context);
        col.setOrientation(VERTICAL);
        // 行按剩余高度居中排布，水平与竖直双向居中，避免内容挤在顶部或偏左。
        col.setGravity(Gravity.CENTER);
        return col;
    }

    /** 一行（34dp 高，整列垂直居中）：左标题 13sp {@code 0xA8FFFFFF}，右侧值标签（靠右）。 */
    private View row(Context context, String title, String value, Runnable onClick,
            boolean arrow, int valueColor) {
        LinearLayout row = new LinearLayout(context);
        row.setOrientation(HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setLayoutParams(new LayoutParams(LayoutParams.MATCH_PARENT, dp(34)));

        TextView t = new TextView(context);
        t.setText(title);
        t.setTextColor(mPalette != null ? mPalette.textSecondary : TITLE);
        t.setTextSize(TypedValue.COMPLEX_UNIT_PX, dp(13));
        t.setSingleLine(true);
        row.addView(t, new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT));

        // 标签放在 weight=1 的右对齐容器里：长值时被压缩并省略，不挤掉标题。
        LinearLayout right = new LinearLayout(context);
        right.setOrientation(HORIZONTAL);
        right.setGravity(Gravity.RIGHT | Gravity.CENTER_VERTICAL);
        LayoutParams rightLp = new LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f);
        rightLp.leftMargin = dp(12);
        row.addView(right, rightLp);

        PhoneTagView tag = new PhoneTagView(context);
        tag.setShowArrow(arrow);
        tag.setTextColor(valueColor);
        tag.setValue(value);
        if (onClick != null) {
            tag.setOnTagClick(onClick);
        } else {
            tag.setClickable(false);
        }
        right.addView(tag, new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT));
        return row;
    }

    private StateListDrawable pill(int fill, int pressedFill, int radiusDp) {
        StateListDrawable states = new StateListDrawable();
        GradientDrawable pressed = new GradientDrawable();
        pressed.setColor(pressedFill);
        pressed.setCornerRadius(dp(radiusDp));
        states.addState(new int[]{android.R.attr.state_pressed}, pressed);
        GradientDrawable normal = new GradientDrawable();
        normal.setColor(fill);
        normal.setCornerRadius(dp(radiusDp));
        states.addState(new int[]{}, normal);
        return states;
    }

    /** 弹窗需要 Activity 窗口令牌：沿 ContextWrapper 找 Activity，找不到返回原 context。 */
    private Context host() {
        Context context = getContext();
        Context c = context;
        int guard = 0;
        while (c != null && guard++ < 16) {
            if (c instanceof Activity) {
                return c;
            }
            if (c instanceof ContextWrapper) {
                Context base = ((ContextWrapper) c).getBaseContext();
                if (base == c) {
                    break;
                }
                c = base;
            } else {
                break;
            }
        }
        return context;
    }

    private int dp(float value) {
        return (int) value;
    }

    /** 与 {@link PhoneTagView} 同风格的小下三角，提示顶行蓝牙设备可点击切换。 */
    private static final class DownChevronView extends View {
        private final Paint mPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path mPath = new Path();

        DownChevronView(Context context) {
            super(context);
            mPaint.setStyle(Paint.Style.FILL);
            mPaint.setColor(ARROW);
        }

        void setColor(int color) {
            mPaint.setColor(color);
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float w = getWidth();
            float h = getHeight();
            if (w <= 0 || h <= 0) {
                return;
            }
            float aw = Math.min(w, 7f);
            float ah = 4f;
            float cx = w / 2f;
            float cy = h / 2f;
            mPath.reset();
            mPath.moveTo(cx - aw / 2f, cy - ah / 2f);
            mPath.lineTo(cx + aw / 2f, cy - ah / 2f);
            mPath.lineTo(cx, cy + ah / 2f);
            mPath.close();
            canvas.drawPath(mPath, mPaint);
        }
    }
}
