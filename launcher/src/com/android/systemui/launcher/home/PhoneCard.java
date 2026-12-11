package com.android.systemui.launcher.home;

import android.app.Activity;
import android.content.Context;
import android.content.ContextWrapper;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.Space;
import android.widget.TextView;

import com.android.systemui.carplay.CarPlayCore;
import com.android.systemui.ui.CarDeckTheme;
import com.android.systemui.ui.GlassSurface;

import java.util.List;

/**
 * 桌面「手机 / CarPlay」卡（317 × 252）—— 状态 1：蓝牙与 USB 均未连接；状态 2：USB 插着 iPhone。
 *
 * <p>无标题；中部 {@link PhoneLinkIconView}，下方一行状态字，底部满宽主按钮。
 * 状态 1：断开图标 /「未连接手机」/「连接手机」→ {@link BtPickerDialog}。
 * 状态 2：USB 图标 /「USB 已连接」/「连接CarPlay」→ {@link PhoneLinkSource#connectUsb()}。
 * CarPlay 连接广播只更新状态字与图标状态；连接失败时状态字红色显示原因，3 秒后回落空态
 * （{@link #applyIdleState()}）。数据见 {@link PhoneLinkSource}。
 */
public final class PhoneCard extends LinearLayout
        implements PhoneLinkSource.Listener, PhoneLinkSource.UsbListener,
        PhoneLinkSource.PairedListener, PhoneLinkSource.NameListener {

    private static final String TAG = "CarDeck.PhoneCard";

    private static final int TEXT_PRIMARY = 0xFFFFFFFF;
    private static final int TEXT_MUTED = 0x8AFFFFFF;
    private static final int BUTTON_BLUE = 0x666B9DFF;
    private static final int ERROR = CarDeckTheme.SEMANTIC_DANGER;
    private static final int CARD_FILL = 0x40121518;
    private static final int CARD_STROKE = 0x33FFFFFF;

    private static final String TEXT_IDLE = "未连接手机";
    private static final String TEXT_USB = "USB 已连接";
    private static final String TEXT_CONNECTED = "已连接";
    private static final String BUTTON_IDLE = "连接手机";
    private static final String BUTTON_USB = "连接CarPlay";
    private static final String BUTTON_DISCONNECT = "断开连接";
    private static final long ERROR_HOLD_MS = 3000L;

    /** 台架验收用：AVD 无 Apple USB 设备，置 1 可强制「连接中」画 USB 符文（真机不受影响）。 */
    private static final String KEY_SIM_USB = "cardeck_sim_phone_usb";
    /** Defer Bluetooth/USB IPC until after the desktop first frame has painted. */
    private static final long SOURCE_START_DELAY_MS = 3000L;
    private static final int BUTTON_GHOST = 0x33FFFFFF;

    private final PhoneLinkSource mSource;
    /** 图标槽位（承载 {@link #mIcon} 与 {@link #mOrb}），显示 {@link #mOverlay} 时必须隐藏以免把覆盖层往下挤。 */
    private final FrameLayout mIconSlot;
    private final PhoneLinkIconView mIcon;
    /** 状态 4 的圆形 CarPlay 入口，与 {@link #mIcon} 共用同一个竖直槽位（互斥）。 */
    private final CarPlayOrbView mOrb;
    private final TextView mStatus;
    private final TextView mButton;
    private final GradientDrawable mButtonBg;
    /** 状态 3 面板（蓝牙已配对 + 未插 USB + 空闲）。 */
    private final PhoneConnectedPanel mPanel;
    /** 覆盖层：{{@link #mPanel} 与 {@link #mConnecting} 共用一个满卡槽位，二者互斥。 */
    private final FrameLayout mOverlay;
    /** 「正在连接 CarPlay」整卡视图（连接动画 + 阶段文案 + 取消连接）。 */
    private final PhoneConnectingView mConnecting;

    /** USB 上是否插着 iPhone（来自 {@link PhoneLinkSource.UsbListener#onUsbChanged}）。 */
    private boolean mUsb;
    /** 蓝牙侧是否「已连接」（有已配对设备即算，来自 {@link PhoneLinkSource.PairedListener}）。 */
    private boolean mBtLinked;
    /** CarPlay 处于「正在连接 / 已连接」时为 true；此时 USB 变化不覆盖显示。 */
    private boolean mBusy;
    /** 状态 4：CarPlay 已连接（圆形入口 + 断开连接）。 */
    private boolean mConnected;
    /** 取消连接的时刻：之后 1.5s 内到达的残留进度广播不再把卡片拉回「连接中」。 */
    private long mCanceledAt;

    private boolean mAttached;
    private boolean mSourceStarted;
    private CarDeckTheme.Palette mPalette;
    private boolean mThemeApplied;

    private final Runnable mRevert = new Runnable() {
        @Override
        public void run() {
            applyIdleState();
        }
    };

    private final Runnable mStartSourceRunnable = new Runnable() {
        @Override
        public void run() {
            if (!mAttached || mSourceStarted) {
                return;
            }
            mSourceStarted = true;
            mSource.addListener(PhoneCard.this);
            mSource.start();
            mUsb = mSource.isUsbPhonePresent();
            if (!mBusy) {
                applyIdleState();
            }
        }
    };

    public PhoneCard(Context context) {
        this(context, false);
    }

    /** {@code deferGlass} paints a flat fill until {@link #installGlassBackground()}. */
    PhoneCard(Context context, boolean deferGlass) {
        super(context);
        mPalette = CarDeckTheme.current(context);
        setOrientation(VERTICAL);
        if (deferGlass) {
            android.graphics.drawable.GradientDrawable flat =
                    new android.graphics.drawable.GradientDrawable();
            flat.setCornerRadius(dp(GlassSurface.RADIUS_LARGE_CARD));
            flat.setColor(mPalette != null && mPalette.night ? 0xE6101622 : 0xF4F7FBFF);
            setBackgroundDrawable(flat);
        } else {
            setBackgroundDrawable(cardBackground(context));
        }
        setPadding(dp(20), dp(14), dp(20), dp(16));
        setClipChildren(false);

        mSource = new PhoneLinkSource(context);

        mIcon = new PhoneLinkIconView(context);
        mIcon.setState(PhoneLinkIconView.STATE_OFF);

        // 图标槽位：占满按钮以上的全部竖直空间（weight=1），手机图与圆形 CarPlay 入口互斥且严格居中。
        mIconSlot = new FrameLayout(context);
        LayoutParams slotParams = new LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f);
        slotParams.gravity = Gravity.CENTER;
        mIconSlot.addView(mIcon, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.CENTER));

        mOrb = new CarPlayOrbView(context);
        mOrb.setVisibility(GONE);
        mOrb.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                openCarPlayHost();
            }
        });
        FrameLayout.LayoutParams orbParams = new FrameLayout.LayoutParams(
                dp(104), dp(104), Gravity.CENTER);
        mIconSlot.addView(mOrb, orbParams);
        addView(mIconSlot, slotParams);

        mStatus = new TextView(context);
        mStatus.setText(TEXT_IDLE);
        mStatus.setTextColor(TEXT_MUTED);
        mStatus.setTextSize(TypedValue.COMPLEX_UNIT_PX, dp(13));
        mStatus.setSingleLine(true);
        mStatus.setEllipsize(android.text.TextUtils.TruncateAt.END);
        mStatus.setGravity(Gravity.CENTER_HORIZONTAL);
        // 空态不显示状态文案（见 applyIdleState），先隐藏。
        mStatus.setVisibility(GONE);
        LayoutParams statusParams = new LayoutParams(
                LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
        statusParams.gravity = Gravity.CENTER_HORIZONTAL;
        statusParams.topMargin = dp(6);
        addView(mStatus, statusParams);

        mButton = new TextView(context);
        mButton.setText(BUTTON_IDLE);
        mButton.setTextColor(TEXT_PRIMARY);
        mButton.setTextSize(TypedValue.COMPLEX_UNIT_PX, dp(18));
        mButton.setGravity(Gravity.CENTER);
        mButton.setSingleLine(true);
        mButtonBg = new GradientDrawable();
        mButtonBg.setColor(BUTTON_BLUE);
        mButtonBg.setCornerRadius(dp(22));
        mButton.setClickable(true);
        mButton.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                if (mConnected) {
                    disconnectCarPlay();
                    return;
                }
                if (mUsb) {
                    // USB 直连：先切「连接中」整卡视图（屏内画 USB 符文），再发起连接。
                    beginConnecting(null, true);
                    mSource.connectUsb();
                } else {
                    openPicker();
                }
            }
        });
        addView(mButton, new LayoutParams(LayoutParams.MATCH_PARENT, dp(44)));

        // 覆盖层：状态 3 面板 与 「连接中」视图 共用一个满卡槽位（互斥显示），初始隐藏。
        mOverlay = new FrameLayout(context);
        mOverlay.setVisibility(GONE);
        addView(mOverlay, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));

        mPanel = new PhoneConnectedPanel(context);
        mPanel.setVisibility(GONE);
        mPanel.setOnConnectRequested(new Runnable() {
            @Override
            public void run() {
                // 这个入口只在未插 USB 的三模式面板里出现，按无线 CarPlay 画 Wi-Fi 符文。
                beginConnecting(null, false);
                mPanel.connectCarPlay(mSource.selectedPhoneAddress(), mSource.selectedPhoneName());
            }
        });
        mPanel.setOnSwitchDeviceRequested(new Runnable() {
            @Override
            public void run() {
                openPicker(true);
            }
        });
        mOverlay.addView(mPanel, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        mConnecting = new PhoneConnectingView(context);
        mConnecting.setVisibility(GONE);
        mConnecting.setOnCancel(new Runnable() {
            @Override
            public void run() {
                cancelConnecting();
            }
        });
        mOverlay.addView(mConnecting, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        setContentDescription("手机 " + TEXT_IDLE);
        applyTheme(mPalette);
    }

    /** Re-tints the card glass surface, status text, buttons and sub-panels on theme change. */
    public void applyTheme(CarDeckTheme.Palette palette) {
        if (palette == null) {
            return;
        }
        if (mThemeApplied && mPalette == palette) {
            return;
        }
        mPalette = palette;
        mThemeApplied = true;
        Drawable bg = getBackground();
        if (bg instanceof GlassSurface) {
            ((GlassSurface) bg).applyTheme(palette);
        }
        if (mStatus.getCurrentTextColor() != ERROR) {
            mStatus.setTextColor(palette.textSecondary);
        }
        if (mConnected) {
            mButton.setBackgroundDrawable(GlassSurface.pillButtonDrawable(palette, false, dp(22)));
            mButton.setTextColor(palette.textPrimary);
        } else {
            mButton.setBackgroundDrawable(GlassSurface.pillButtonDrawable(palette, true, dp(22)));
            mButton.setTextColor(0xFFFFFFFF);
        }
        mIcon.applyTheme(palette);
        mOrb.applyTheme(palette);
        mPanel.applyTheme(palette);
        mConnecting.applyTheme(palette);
    }

    // ------------------------------------------------------------------ lifecycle

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        mAttached = true;
        removeCallbacks(mStartSourceRunnable);
        postDelayed(mStartSourceRunnable, SOURCE_START_DELAY_MS);
    }

    @Override
    protected void onDetachedFromWindow() {
        mAttached = false;
        removeCallbacks(mStartSourceRunnable);
        removeCallbacks(mRevert);
        if (mSourceStarted) {
            mSourceStarted = false;
            mSource.removeListener(this);
            mSource.stop();
        }
        super.onDetachedFromWindow();
    }

    private void openPicker() {
        openPicker(false);
    }

    private void openPicker(boolean selectOnly) {
        // User tapped "连接手机" / device switcher before the deferred startup timer fired: start now.
        if (mAttached && !mSourceStarted) {
            removeCallbacks(mStartSourceRunnable);
            mStartSourceRunnable.run();
        }
        mSource.requestCarPlayState();
        Context host = findActivity(getContext());
        try {
            new BtPickerDialog(host, mSource, selectOnly).show();
        } catch (Throwable t) {
            Log.w(TAG, "open BtPickerDialog failed: " + t);
        }
    }

    /** 沿 {@link ContextWrapper#getBaseContext()} 找 Activity，找不到返回原 context。 */
    private static Context findActivity(Context context) {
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

    // ------------------------------------------------------------------ 连接中

    /**
     * 切到「正在连接 CarPlay」整卡视图：隐藏旧三件套与状态 3 面板，显示动画 + 阶段文案 + 取消连接。
     * {@code usb} 决定屏内符文（有线→USB 三叉，无线→Wi-Fi 扇弧）。
     */
    private void beginConnecting(String stage, boolean usb) {
        removeCallbacks(mRevert);
        mBusy = true;
        mConnected = false;
        mIconSlot.setVisibility(GONE);
        mIcon.setVisibility(GONE);
        mOrb.setVisibility(GONE);
        mStatus.setVisibility(GONE);
        mButton.setVisibility(GONE);
        mOverlay.setVisibility(VISIBLE);
        mPanel.setVisibility(GONE);
        mConnecting.setVisibility(VISIBLE);
        mConnecting.start(stage, usb || simUsbGlyph());
        setContentDescription("手机 正在连接 CarPlay");
    }

    /** 台架强制开关：见 {@link #KEY_SIM_USB}，真机默认 0 时不生效。 */
    private boolean simUsbGlyph() {
        return Settings.System.getInt(getContext().getContentResolver(), KEY_SIM_USB, 0) != 0;
    }

    /** 收起「连接中」视图（不决定后续形态，由 {@link #applyIdleState()} 或连接结果决定）。 */
    private void endConnecting() {
        mConnecting.stop();
        mConnecting.setVisibility(GONE);
    }

    /** 点《取消连接》：断连 + 立刻回落空闲态（残留进度广播 1.5s 内忽略）。 */
    private void cancelConnecting() {
        mCanceledAt = SystemClock.uptimeMillis();
        mBusy = false;
        endConnecting();
        removeCallbacks(mRevert);
        applyIdleState();
        try {
            CarPlayCore.disconnect(getContext());
        } catch (Throwable t) {
            Log.w(TAG, "CarPlayCore.disconnect failed: " + t);
        }
    }

    /**
     * 连接成功后自动拉起 CarPlay 画面（{@link CarPlayCore#openHost}：内部校验
     * {@code CarPlayBackgroundSession.hasSession()}，无会话时只记日志不启动）。
     */
    private void openCarPlayHost() {
        try {
            CarPlayCore.openHost(getContext());
            Log.i(TAG, "openHost requested");
        } catch (Throwable t) {
            Log.w(TAG, "CarPlayCore.openHost failed: " + t);
        }
    }

    /** 状态 4：已连接。中部换成圆形 CarPlay 入口，底部按钮变《断开连接》。 */
    private void showConnectedState() {
        mBusy = true;
        mConnected = true;
        endConnecting();
        showPanel(false);
        mIcon.setVisibility(GONE);
        mOrb.setVisibility(VISIBLE);
        mStatus.setVisibility(GONE);
        mButton.setVisibility(VISIBLE);
        mButton.setText(BUTTON_DISCONNECT);
        mButton.setBackgroundDrawable(GlassSurface.pillButtonDrawable(
                mPalette != null ? mPalette : CarDeckTheme.current(getContext()), false, dp(22)));
        mButton.setTextColor(mPalette != null ? mPalette.textPrimary : TEXT_PRIMARY);
        setContentDescription("手机 CarPlay 已连接");
    }

    /** 点《断开连接》：断连并回落到状态 3（蓝牙已配对面板）或空态。 */
    private void disconnectCarPlay() {
        Log.i(TAG, "disconnect requested");
        mCanceledAt = SystemClock.uptimeMillis();
        mConnected = false;
        mBusy = false;
        endConnecting();
        applyIdleState();
        try {
            CarPlayCore.disconnect(getContext());
        } catch (Throwable t) {
            Log.w(TAG, "CarPlayCore.disconnect failed: " + t);
        }
    }

    // ------------------------------------------------------------------ PhoneLinkSource.Listener

    @Override
    public void onDevices(List<PhoneLinkSource.Device> devices, boolean scanning) {
        // 状态 1/2 不在卡片上展示设备列表。
    }

    @Override
    public void onCarPlayState(String state, String detail) {
        removeCallbacks(mRevert);
        mStatus.setTextColor(mPalette != null ? mPalette.textSecondary : TEXT_MUTED);
        if (PhoneLinkSource.STATE_CONNECTING.equals(state)) {
            if (SystemClock.uptimeMillis() - mCanceledAt < 1500L) {
                return; // 刚取消，忽略残留进度
            }
            if (mConnecting.getVisibility() == VISIBLE) {
                mConnecting.setStage(detail); // 同一次连接内的阶段推进，动画不重来
            } else {
                beginConnecting(detail, mUsb);
            }
            return;
        }
        if (PhoneLinkSource.STATE_CONNECTED.equals(state)) {
            showConnectedState();
            // Passive state queries (e.g. from Settings CarPlay tab) only sync card state and must
            // NEVER jump into CarPlayHostActivity; also guard recent cancel/disconnect.
            if (!"query_only".equals(detail) && SystemClock.uptimeMillis() - mCanceledAt >= 1500L) {
                openCarPlayHost();
            } else {
                Log.i(TAG, "openHost skipped: detail=" + detail);
            }
            return;
        }
        mBusy = false;
        mConnected = false;
        endConnecting();
        applyIdleState();
    }

    @Override
    public void onConnectResult(boolean ok, String message) {
        if (ok) {
            return;
        }
        removeCallbacks(mRevert);
        mBusy = false;
        mConnected = false;
        mOrb.setVisibility(GONE);
        endConnecting();
        // 照 CarDeck 的 friendlyStage：底层串映射成人话再显示。
        String shown = PhoneConnectText.friendly(message);
        if (!mUsb && mBtLinked) {
            // 状态 3：失败原因在面板底部红字显示 3 秒，面板保持可见。
            applyIdleState();
            mPanel.showError(shown);
            return;
        }
        showPanel(false);
        mStatus.setText(shown);
        mStatus.setTextColor(ERROR);
        mStatus.setVisibility(VISIBLE);
        mIcon.setState(mUsb ? PhoneLinkIconView.STATE_USB : PhoneLinkIconView.STATE_OFF);
        mButton.setText(mUsb ? BUTTON_USB : BUTTON_IDLE);
        setContentDescription("手机 " + mStatus.getText());
        postDelayed(mRevert, ERROR_HOLD_MS);
    }

    // ------------------------------------------------------------------ PhoneLinkSource.UsbListener

    @Override
    public void onUsbChanged(boolean present) {
        mUsb = present;
        if (!mBusy) {
            removeCallbacks(mRevert);
            applyIdleState();
        }
    }

    // ------------------------------------------------------------------ PhoneLinkSource.PairedListener

    @Override
    public void onBtLinked(boolean linked) {
        mBtLinked = linked;
        if (!mBusy) {
            removeCallbacks(mRevert);
            applyIdleState();
        }
    }

    @Override
    public void onBtName(String name, boolean connected) {
        mPanel.setDeviceName(connected ? name : "", connected);
        if (mPanel.getVisibility() == VISIBLE) {
            mPanel.refresh();
        }
    }

    /**
     * 空态显示，优先级 USB &gt; 蓝牙已配对 &gt; 未连接（与 CarDeck 一致：有已配对设备就算已连接）：
     * <ul>
     *   <li>USB → USB 图标 +「连接CarPlay」，不显示状态字；</li>
     *   <li>蓝牙已配对 → 绿色已连接图标 +「已连接」+「连接手机」；</li>
     *   <li>都没有 → 断开图标（蓝牙/USB 竖圆 + 红斜线）+「连接手机」，不显示状态字。</li>
     * </ul>
     */
    private void applyIdleState() {
        mStatus.setTextColor(mPalette != null ? mPalette.textSecondary : TEXT_MUTED);
        mConnected = false;
        mOrb.setVisibility(GONE);
        mButton.setText(BUTTON_IDLE);
        mButton.setBackgroundDrawable(GlassSurface.pillButtonDrawable(
                mPalette != null ? mPalette : CarDeckTheme.current(getContext()), true, dp(22)));
        mButton.setTextColor(0xFFFFFFFF);
        // 状态 3：蓝牙已配对 + 未插 USB + 空闲 → 三模式面板，旧三件套全部隐藏。
        boolean panel = !mUsb && mBtLinked && !mBusy;
        showPanel(panel);
        if (panel) {
            setContentDescription("手机 " + TEXT_CONNECTED);
            return;
        }
        if (mUsb) {
            mIcon.setState(PhoneLinkIconView.STATE_USB);
            mStatus.setVisibility(GONE);
            mButton.setText(BUTTON_USB);
            setContentDescription("手机 USB 已连接");
        } else if (mBtLinked) {
            mIcon.setState(PhoneLinkIconView.STATE_ON);
            mStatus.setText(TEXT_CONNECTED);
            mStatus.setVisibility(VISIBLE);
            mButton.setText(BUTTON_IDLE);
            setContentDescription("手机 " + TEXT_CONNECTED);
        } else {
            mIcon.setState(PhoneLinkIconView.STATE_OFF);
            mStatus.setVisibility(GONE);
            mButton.setText(BUTTON_IDLE);
            setContentDescription("手机未连接");
        }
        // 按钮底色在构造时已设为 BUTTON_BLUE（0x666B9DFF），各状态共用，不需改动。
    }

    /**
     * 切换状态 3 面板与旧视图（图标 / 状态字 / 按钮）的可见性。显示旧视图时只恢复图标与按钮，
     * 状态字由调用方决定。进入状态 3 时刷新面板内容。
     */
    private void showPanel(boolean panel) {
        if (panel) {
            mIconSlot.setVisibility(GONE);
            mIcon.setVisibility(GONE);
            mOrb.setVisibility(GONE);
            mStatus.setVisibility(GONE);
            mButton.setVisibility(GONE);
            mConnecting.stop();
            mConnecting.setVisibility(GONE);
            mOverlay.setVisibility(VISIBLE);
            mPanel.setVisibility(VISIBLE);
            mPanel.refresh();
        } else {
            mPanel.setVisibility(GONE);
            mConnecting.stop();
            mConnecting.setVisibility(GONE);
            mOverlay.setVisibility(GONE);
            mIconSlot.setVisibility(VISIBLE);
            if (!mConnected) {
                mIcon.setVisibility(VISIBLE);
                mOrb.setVisibility(GONE);
            }
            mButton.setVisibility(VISIBLE);
        }
    }

    /** Replaces the cold-start flat fill with the frosted card surface. */
    void installGlassBackground() {
        setBackgroundDrawable(cardBackground(getContext()));
    }

    // ------------------------------------------------------------------ helpers

    /** 统一半透明磨砂玻璃卡底（{@link GlassSurface}，内容卡片档位 alpha 0.12）。 */
    private Drawable cardBackground(Context context) {
        return GlassSurface.forCard(mPalette != null ? mPalette : CarDeckTheme.current(context),
                dp(GlassSurface.RADIUS_LARGE_CARD));
    }

    private int dp(int value) {
        return value;
    }
}
