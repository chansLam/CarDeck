package com.android.systemui.launcher.home;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.net.wifi.WifiManager;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.List;

/**
 * 「选择 WiFi」弹窗：宽 520dp，右上「刷新」（14sp 主蓝）。列表项高 56dp：SSID 15sp 白（单行省略）
 * + 可选 8dp 小锁 + 右侧 4 格信号条；已连接项 SSID 绿、整行底 {@code 0x1A4CD964}、右侧「已连接」。
 * 空列表 13sp「未扫描到 WiFi」。
 *
 * <p>选网：加密且无保存密码（{@code loadExistingWifiSsid} 与目标不同或为空）先弹 {@link ValueEditDialog}；
 * 连接成功 → 关闭弹窗 + {@link #setOnConnected} 回调；失败 → 弹窗内红字「连接失败」。
 */
public final class WifiPickerDialog extends RoundPanelDialog {

    private static final int ROW_CONNECTED = 0x2E3DD68C;
    private static final int ROW_PRESSED = 0x14FFFFFF;
    private static final int LOCK = 0x99FFFFFF;
    private static final int BAR_ON = 0xE6FFFFFF;
    private static final int BAR_OFF = 0x33FFFFFF;
    private static final int STATUS = 0x8AFFFFFF;
    private static final int MAX_VISIBLE_ROWS = 6;

    private final PhoneWifiSource mSource;
    private final List<PhoneWifiSource.Net> mNets = new ArrayList<PhoneWifiSource.Net>();
    private final LinearLayout mList;
    private final TextView mEmpty;
    private final TextView mStatus;
    private final FrameLayout mListBox;
    private Runnable mOnConnected;
    private boolean mScanning;
    private String mConnecting;
    private ValueEditDialog mPassDialog;

    private RefreshIconView mRefreshIcon;

    public WifiPickerDialog(Context context, PhoneWifiSource source) {
        super(context);
        mSource = source;
        LinearLayout root = panelRoot(context);
        mRefreshIcon = new RefreshIconView(context);
        mRefreshIcon.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                refresh();
            }
        });
        root.addView(header(context, "选择 WiFi", mRefreshIcon));
        root.addView(divider(context));

        mStatus = text(context, "", 12, mPalette.textSecondary);
        mStatus.setPadding(dp(24), dp(8), dp(24), 0);
        mStatus.setEllipsize(TextUtils.TruncateAt.END);
        mStatus.setVisibility(View.GONE);
        root.addView(mStatus, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        mListBox = new FrameLayout(context);
        root.addView(mListBox, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(3 * 56 + 16)));

        ScrollView scroll = new ScrollView(context);
        // 列表超过可视高度时上下淡出，提示还能继续滚。
        scroll.setVerticalFadingEdgeEnabled(true);
        scroll.setFadingEdgeLength(dp(24));
        scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        mList = new LinearLayout(context);
        mList.setOrientation(LinearLayout.VERTICAL);
        mList.setPadding(dp(12), dp(8), dp(12), dp(8));
        scroll.addView(mList, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        mListBox.addView(scroll, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        mEmpty = text(context, "未扫描到 WiFi", 13, mPalette.textMuted);
        mEmpty.setGravity(Gravity.CENTER);
        mEmpty.setVisibility(View.GONE);
        mListBox.addView(mEmpty, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        View bottomPad = new View(context);
        root.addView(bottomPad, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(8)));

        install(root, 520);
    }

    public void setOnConnected(Runnable r) {
        mOnConnected = r;
    }

    @Override
    public void show() {
        super.show();
        // 只画现有缓存，不自动重扫；列表更新完全由右上刷新图标触发。
        reloadFromCache();
        if (mNets.isEmpty()) {
            refresh();
        }
    }

    @Override
    public void dismiss() {
        if (mPassDialog != null && mPassDialog.isShowing()) {
            mPassDialog.dismiss();
        }
        mPassDialog = null;
        super.dismiss();
    }

    /** 结果广播到达：用缓存重画（此时 getScanResults() 已是新结果）。 */
    void onScanResultsAvailable() {
        reloadFromCache();
    }

    private void reloadFromCache() {
        List<PhoneWifiSource.Net> cached = mSource.cachedScanResults();
        mNets.clear();
        mNets.addAll(cached);
        if (mNets.isEmpty()) {
            showStatus("正在扫描…", mPalette.textSecondary);
        } else if (mConnecting == null) {
            mStatus.setVisibility(View.GONE);
        }
        rebuild();
    }

    // ------------------------------------------------------------------ data

    private void refresh() {
        if (mScanning) {
            return;
        }
        mScanning = true;
        if (mRefreshIcon != null) {
            mRefreshIcon.startSpin();
        }
        showStatus("正在扫描…", mPalette.textSecondary);
        mSource.scan(new PhoneWifiSource.ScanCallback() {
            @Override
            public void onScan(List<PhoneWifiSource.Net> nets) {
                mScanning = false;
                if (mRefreshIcon != null) {
                    mRefreshIcon.stopSpin();
                }
                mNets.clear();
                if (nets != null) {
                    mNets.addAll(nets);
                }
                if (mConnecting == null) {
                    mStatus.setVisibility(View.GONE);
                }
                rebuild();
            }
        });
    }

    private void rebuild() {
        Context context = getContext();
        mList.removeAllViews();
        String current = mSource.currentSsid();
        for (final PhoneWifiSource.Net net : mNets) {
            boolean connected = current.length() > 0 && current.equals(net.ssid);
            mList.addView(buildRow(context, net, connected), new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(56)));
        }
        mEmpty.setVisibility(mNets.isEmpty() ? View.VISIBLE : View.GONE);
        int rows = Math.max(3, Math.min(MAX_VISIBLE_ROWS, mNets.size()));
        ViewGroup.LayoutParams lp = mListBox.getLayoutParams();
        int height = dp(rows * 56 + 16);
        if (lp != null && lp.height != height) {
            lp.height = height;
            mListBox.setLayoutParams(lp);
        }
    }

    private View buildRow(Context context, final PhoneWifiSource.Net net, final boolean connected) {
        LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(14), 0, dp(14), 0);
        row.setBackgroundDrawable(rowBackground(connected));
        row.setClickable(true);
        boolean busyOther = mConnecting != null && !mConnecting.equals(net.ssid);
        row.setAlpha(busyOther ? 0.5f : 1f);

        TextView name = text(context, net.ssid, 15, connected ? GREEN : mPalette.textPrimary);
        name.setEllipsize(TextUtils.TruncateAt.END);
        // nameBox 用 weight 撑满行内剩余宽度；SSID 单行省略，锁紧跟在 SSID 右侧。
        LinearLayout nameBox = new LinearLayout(context);
        nameBox.setOrientation(LinearLayout.HORIZONTAL);
        nameBox.setGravity(Gravity.CENTER_VERTICAL);
        nameBox.addView(name, shrinkable(name, net.secured));
        if (net.secured) {
            LockView lock = new LockView(context);
            LinearLayout.LayoutParams lockLp = new LinearLayout.LayoutParams(dp(8), dp(11));
            lockLp.leftMargin = dp(6);
            nameBox.addView(lock, lockLp);
        }
        row.addView(nameBox, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        if (mConnecting != null && mConnecting.equals(net.ssid)) {
            TextView ing = text(context, "连接中…", 12, mPalette.accent);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.leftMargin = dp(10);
            row.addView(ing, lp);
        } else if (connected) {
            TextView tag = text(context, "已连接", 12, GREEN);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.leftMargin = dp(10);
            row.addView(tag, lp);
        }

        WifiSignalView signal = new WifiSignalView(context);
        signal.setLevel(WifiManager.calculateSignalLevel(net.level, 4));
        LinearLayout.LayoutParams signalLp = new LinearLayout.LayoutParams(dp(24), dp(18));
        signalLp.leftMargin = dp(12);
        row.addView(signal, signalLp);

        row.setContentDescription(net.ssid + (net.secured ? " 加密" : "")
                + (connected ? " 已连接" : ""));
        row.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                onPick(net, connected);
            }
        });
        return row;
    }

    /** SSID 文本：有锁时 wrap_content + 允许压缩（maxWidth 由父宽决定），无锁时直接占满。 */
    private LinearLayout.LayoutParams shrinkable(TextView name, boolean hasLock) {
        if (!hasLock) {
            return new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        }
        // LinearLayout 先量非 weight 子项：wrap_content 的 SSID 过长时会被 AT_MOST 父宽截断并省略，
        // 锁随后紧贴其右；为给锁留位，给 SSID 设置 maxWidth（行宽 520 - 边距/信号/状态的余量）。
        name.setMaxWidth(dp(520 - 24 - 28 - 30 - 12 - 60 - 14));
        return new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private void onPick(final PhoneWifiSource.Net net, boolean connected) {
        if (mConnecting != null) {
            return;
        }
        if (connected) {
            // 已是当前网络：照 CarDeck 锁到 LAN tab 并收起。
            mSource.saveHomeTab("lan");
            finishSuccess();
            return;
        }
        if (!net.secured) {
            connect(net, "");
            return;
        }
        String savedSsid = mSource.savedExistingSsid();
        String savedPass = mSource.savedExistingPass();
        if (savedSsid != null && savedSsid.equals(net.ssid)
                && savedPass != null && savedPass.length() > 0) {
            connect(net, savedPass);
            return;
        }
        askPassword(net);
    }

    private void askPassword(final PhoneWifiSource.Net net) {
        if (mPassDialog != null && mPassDialog.isShowing()) {
            return;
        }
        mPassDialog = new ValueEditDialog(getContext(), "输入「" + net.ssid + "」的密码", "",
                "8–63 位密码", true, new ValueEditDialog.Validator() {
                    @Override
                    public String validate(String value) {
                        int len = value == null ? 0 : value.length();
                        return len < 8 || len > 63 ? "密码需为 8–63 位" : null;
                    }
                }, new ValueEditDialog.OnConfirm() {
                    @Override
                    public boolean onConfirm(String value) {
                        connect(net, value);
                        return true;
                    }
                });
        mPassDialog.showSafely();
    }

    private void connect(final PhoneWifiSource.Net net, final String pass) {
        mConnecting = net.ssid;
        showStatus("正在连接 " + net.ssid + "…", mPalette.textSecondary);
        rebuild();
        mSource.connectAsync(net.ssid, pass, net.secured, new PhoneWifiSource.ResultCallback() {
            @Override
            public void onResult(boolean ok) {
                mConnecting = null;
                if (ok) {
                    finishSuccess();
                } else {
                    // 照 CarDeck：失败只清刚保存的那条密码（在线网络不误伤）。
                    if (net.secured) {
                        mSource.clearSavedPass(net.ssid);
                    }
                    showStatus("连接失败", ERROR);
                    rebuild();
                }
            }
        });
    }

    private void finishSuccess() {
        dismiss();
        if (mOnConnected != null) {
            mOnConnected.run();
        }
    }

    private void showStatus(String text, int color) {
        mStatus.setText(text);
        mStatus.setTextColor(color);
        mStatus.setVisibility(View.VISIBLE);
    }

    private StateListDrawable rowBackground(boolean connected) {
        StateListDrawable states = new StateListDrawable();
        states.addState(new int[]{android.R.attr.state_pressed},
                com.android.systemui.ui.GlassSurface.forPillButton(mPalette, false, dp(16), true));
        if (connected) {
            GradientDrawable normal = new GradientDrawable();
            normal.setColor(ROW_CONNECTED);
            normal.setCornerRadius(dp(16));
            states.addState(new int[]{}, normal);
        } else {
            states.addState(new int[]{}, new ColorDrawable(0x00000000));
        }
        return states;
    }

    /** SSID UTF‑8 字节数（供外部校验复用）。 */
    static int utf8Length(String s) {
        return s == null ? 0 : s.getBytes(Charset.forName("UTF-8")).length;
    }

    // ------------------------------------------------------------------ small views

    /**
     * 右上「刷新」图标按钮：40dp 触摸区，中心画 13dp 直径的顺时针圆弧箭头（主蓝 {@code 0xFF6B9DFF}）。
     * 扫描期间整体匀速自转（{@link #startSpin()}），结果到达后停在原位（{@link #stopSpin()}）。
     */
    static final class RefreshIconView extends View {
        private static final float RADIUS_DP = 8.6f;
        private static final float STROKE_DP = 1.9f;
        private static final float ARC_START = 30f;
        private static final float ARC_SWEEP = 295f;

        private final Paint mPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF mOval = new RectF();
        private final android.graphics.Path mHead = new android.graphics.Path();
        private final float mDensity;
        private final Handler mHandler = new Handler(Looper.getMainLooper());
        private boolean mSpinning;
        private float mAngle;
        private int mAccent = 0xFF6B9DFF;
        private boolean mAccentLatched;

        private final Runnable mTick = new Runnable() {
            @Override
            public void run() {
                mAngle = (mAngle + 18f) % 360f;
                setRotation(mAngle);
                if (mSpinning) {
                    mHandler.postDelayed(this, 18);
                }
            }
        };

        RefreshIconView(Context context) {
            super(context);
            mDensity = 1f; // 设计基准=物理像素, 不再乘 density
            mPaint.setStyle(Paint.Style.STROKE);
            mPaint.setStrokeCap(Paint.Cap.BUTT);
            setClickable(true);
        }

        void startSpin() {
            if (mSpinning) {
                return;
            }
            mSpinning = true;
            mAccentLatched = false;
            mHandler.removeCallbacks(mTick);
            mHandler.post(mTick);
        }

        void stopSpin() {
            mSpinning = false;
            mHandler.removeCallbacks(mTick);
            mAngle = 0f;
            setRotation(0f);
        }

        @Override
        protected void onDetachedFromWindow() {
            stopSpin();
            super.onDetachedFromWindow();
        }

        @Override
        protected void onMeasure(int widthSpec, int heightSpec) {
            setMeasuredDimension(dp(40), dp(40));
        }

        private int dp(float v) {
            return Math.round(v * mDensity);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float u = mDensity;
            float cx = getWidth() / 2f;
            float cy = getHeight() / 2f;
            float r = RADIUS_DP * u;
            // Theme reads hit Settings on every call. Latch the color for the spin,
            // and refresh it on the first frame of each spin and on the idle draw.
            if (!mSpinning || !mAccentLatched) {
                mAccent = com.android.systemui.ui.CarDeckTheme.current(getContext()).accent;
                mAccentLatched = mSpinning;
            }
            mPaint.setColor(mAccent);
            mPaint.setAlpha(isPressed() ? 150 : 255);
            mPaint.setStrokeWidth(STROKE_DP * u);

            mOval.set(cx - r, cy - r, cx + r, cy + r);
            canvas.drawArc(mOval, ARC_START, ARC_SWEEP, false, mPaint);

            // 箭头画在圆弧末端（顺时针方向的终点），三角指向切线方向。
            float end = ARC_START + ARC_SWEEP;
            double rad = Math.toRadians(end);
            float ex = (float) (cx + r * Math.cos(rad));
            float ey = (float) (cy + r * Math.sin(rad));
            float tx = (float) -Math.sin(rad);
            float ty = (float) Math.cos(rad);
            float tipX = ex + tx * 4.2f * u;
            float tipY = ey + ty * 4.2f * u;
            float backX = ex - tx * 0.6f * u;
            float backY = ey - ty * 0.6f * u;
            float px = -ty;
            float py = tx;
            mHead.reset();
            mHead.moveTo(tipX, tipY);
            mHead.lineTo(backX + px * 3.2f * u, backY + py * 3.2f * u);
            mHead.lineTo(backX - px * 3.2f * u, backY - py * 3.2f * u);
            mHead.close();
            mPaint.setStyle(Paint.Style.FILL);
            canvas.drawPath(mHead, mPaint);
            mPaint.setStyle(Paint.Style.STROKE);
        }
    }

    /**
     * WiFi 扇形信号图标（24×18dp）：底部圆点 + 3 段同心圆弧（开口朝上，半张角 45°）。
     * 半径 5.5 / 10.5 / 15.5dp，线宽 2.2dp；亮起的段数按信号等级，未达段的弧用 20% 白描出轮廓。
     */
    static final class WifiSignalView extends View {
        private static final float[] RADII = {5.5f, 10.5f, 15.5f};
        private static final float STROKE = 2.2f;
        private static final float HALF_SWEEP = 45f;
        private static final float DOT_RADIUS = 1.4f;
        private final Paint mPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF mRect = new RectF();
        private final float mDensity;
        private int mLevel;
        private int mBarOn;
        private int mBarOff;

        WifiSignalView(Context context) {
            super(context);
            mDensity = 1f; // 设计基准=物理像素, 不再乘 density
            mPaint.setStrokeWidth(STROKE * mDensity);
            mPaint.setStrokeCap(Paint.Cap.BUTT);
            com.android.systemui.ui.CarDeckTheme.Palette p =
                    com.android.systemui.ui.CarDeckTheme.current(context);
            mBarOn = p.accentBright;
            mBarOff = p.markerInactive;
        }

        void setLevel(int level) {
            mLevel = Math.max(0, Math.min(3, level));
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float u = mDensity;
            float cx = getWidth() / 2f;
            float base = getHeight() - STROKE * u;
            int lit = Math.min(3, mLevel + 1);

            int barOn = mBarOn;
            int barOff = mBarOff;

            // 底部圆点
            mPaint.setStyle(Paint.Style.FILL);
            mPaint.setColor(barOn);
            canvas.drawCircle(cx, base - DOT_RADIUS * u, DOT_RADIUS * u, mPaint);

            // 三段同心圆弧：已达段亮、未达段淡
            mPaint.setStyle(Paint.Style.STROKE);
            for (int i = 0; i < RADII.length; i++) {
                float r = RADII[i] * u;
                mPaint.setColor(i < lit ? barOn : barOff);
                mRect.set(cx - r, base - r, cx + r, base + r);
                canvas.drawArc(mRect, 270f - HALF_SWEEP, HALF_SWEEP * 2f, false, mPaint);
            }
        }
    }

    /** 8dp 宽的小锁：上半弧形锁梁 + 下半圆角锁体。 */
    static final class LockView extends View {
        private final Paint mStroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mFill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF mRect = new RectF();
        private final float mDensity;

        LockView(Context context) {
            super(context);
            mDensity = 1f; // 设计基准=物理像素, 不再乘 density
            int lockColor = com.android.systemui.ui.CarDeckTheme.current(context).textSecondary;
            mStroke.setStyle(Paint.Style.STROKE);
            mStroke.setColor(lockColor);
            mStroke.setStrokeCap(Paint.Cap.ROUND);
            mFill.setStyle(Paint.Style.FILL);
            mFill.setColor(lockColor);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float u = mDensity;
            float cx = getWidth() / 2f;
            float cy = getHeight() / 2f;
            // 锁体 8×5.5dp
            mRect.set(cx - 4f * u, cy - 0.5f * u, cx + 4f * u, cy + 5f * u);
            canvas.drawRoundRect(mRect, 1.2f * u, 1.2f * u, mFill);
            // 锁梁：半径 2.5dp 的上半圆 + 两条短竖
            mStroke.setStrokeWidth(1.2f * u);
            mRect.set(cx - 2.5f * u, cy - 5f * u, cx + 2.5f * u, cy);
            canvas.drawArc(mRect, 180f, 180f, false, mStroke);
            canvas.drawLine(cx - 2.5f * u, cy - 2.5f * u, cx - 2.5f * u, cy - 0.5f * u, mStroke);
            canvas.drawLine(cx + 2.5f * u, cy - 2.5f * u, cx + 2.5f * u, cy - 0.5f * u, mStroke);
        }
    }
}
