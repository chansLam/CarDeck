package com.android.systemui.launcher.home;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.android.systemui.ui.CarDeckTheme;
import com.android.systemui.ui.GlassSurface;

/**
 * 手机卡的「正在连接 CarPlay」整卡视图：占满卡片内容区（与 {@link PhoneConnectedPanel} 共用一个覆盖层）。
 *
 * <pre>
 * ┌     ( 手机框 + 无线/Wi-Fi 或 USB 符文，四周蓝色波纹扩散 )    ┐  weight=1
 * │                 正在连接…（阶段文案）                 │  13sp
 * └ [               取消连接               ]             ┘  44dp
 * </pre>
 *
 * <p>符文跟连接方式走：有线（USB 插着 iPhone）画 USB 三叉，无线（Wi-Fi CarPlay）画 Wi-Fi 扇弧；
 * 不再统一画蓝牙符文——蓝牙只是配对通道，不代表本次连接走的路由。
 *
 * 阶段文案来自 CarPlay 的 {@code CONNECT_PROGRESS / connect_stage}（已是本地化中文），为空时显示
 * 「正在连接…」。底部《取消连接》触发 {@link #setOnCancel(Runnable)}，由卡片去做
 * {@code CarPlayCore.disconnect} 并回落空闲态。
 */
public final class PhoneConnectingView extends LinearLayout {

    private static final int WHITE = 0xFFFFFFFF;
    private static final int MUTED = 0x8AFFFFFF;
    private static final int GHOST = 0x33FFFFFF;
    private static final int GHOST_PRESSED = 0x4DFFFFFF;
    private static final int BLUE = CarDeckTheme.SEMANTIC_INFO;

    private static final String DEFAULT_STAGE = "正在连接…";
    private static final long TICK_MS = 33L;

    private final RippleView mRipple;
    private final TextView mStage;
    private final TextView mCancel;
    private Runnable mOnCancel;
    private boolean mRunning;
    private CarDeckTheme.Palette mPalette;

    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private final Runnable mTick = new Runnable() {
        @Override
        public void run() {
            mRipple.invalidate();
            if (mRunning) {
                mHandler.postDelayed(this, TICK_MS);
            }
        }
    };

    public PhoneConnectingView(Context context) {
        super(context);
        setOrientation(VERTICAL);
        setBackgroundDrawable(null);

        mRipple = new RippleView(context);
        addView(mRipple, new LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f));

        mStage = new TextView(context);
        mStage.setText(DEFAULT_STAGE);
        mStage.setTextColor(MUTED);
        mStage.setTextSize(TypedValue.COMPLEX_UNIT_PX, dp(13));
        mStage.setSingleLine(true);
        mStage.setEllipsize(TextUtils.TruncateAt.END);
        mStage.setGravity(Gravity.CENTER);
        LayoutParams stageLp = new LayoutParams(LayoutParams.MATCH_PARENT,
                LayoutParams.WRAP_CONTENT);
        stageLp.leftMargin = dp(4);
        stageLp.rightMargin = dp(4);
        stageLp.bottomMargin = dp(10);
        addView(mStage, stageLp);

        mCancel = new TextView(context);
        mCancel.setText("取消连接");
        mCancel.setTextColor(WHITE);
        mCancel.setTextSize(TypedValue.COMPLEX_UNIT_PX, dp(18));
        mCancel.setGravity(Gravity.CENTER);
        mCancel.setSingleLine(true);
        mCancel.setClickable(true);
        mCancel.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                if (mOnCancel != null) {
                    mOnCancel.run();
                }
            }
        });
        addView(mCancel, new LayoutParams(LayoutParams.MATCH_PARENT, dp(44)));

        setContentDescription("手机 正在连接 CarPlay");
        applyTheme(CarDeckTheme.current(context));
    }

    public void applyTheme(CarDeckTheme.Palette palette) {
        if (palette == null) return;
        if (mPalette == palette) return;
        mPalette = palette;
        mStage.setTextColor(palette.textSecondary);
        mCancel.setTextColor(palette.textPrimary);
        mCancel.setBackgroundDrawable(GlassSurface.pillButtonDrawable(palette, false, dp(22)));
        mRipple.applyTheme(palette);
    }

    /** 取消按钮回调（卡片负责断连 + 回落空闲态）。 */
    public void setOnCancel(Runnable r) {
        mOnCancel = r;
    }

    /** 开始动画；{@code stage} 为空时用「正在连接…」，{@code usb} 决定屏幕内画 USB 还是 Wi-Fi。 */
    public void start(String stage, boolean usb) {
        mRipple.setTransport(usb);
        mStage.setText(TextUtils.isEmpty(stage) ? DEFAULT_STAGE : stage);
        mRipple.reset();
        if (!mRunning) {
            mRunning = true;
            mHandler.removeCallbacks(mTick);
            mHandler.post(mTick);
        }
        mRipple.invalidate();
    }

    /** 阶段变化（{@code CONNECT_PROGRESS} 每次到达都会刷新文案，动画不重头开始）。 */
    public void setStage(String stage) {
        mStage.setText(TextUtils.isEmpty(stage) ? DEFAULT_STAGE : stage);
    }

    public void stop() {
        mRunning = false;
        mHandler.removeCallbacks(mTick);
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (getVisibility() == VISIBLE) {
            mRipple.reset();
            if (!mRunning) {
                mRunning = true;
                mHandler.post(mTick);
            }
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        stop();
        super.onDetachedFromWindow();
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

    private int dp(float value) {
        return (int) value;
    }

    /**
     * 连接动画：手机框（34×62dp，屏内画本次连接方式的符文）+ 三圈从中心向外扩散、逐渐淡出的
     * 蓝色圆环，每圈 2s 一轮、错开 1/3 周期，持续循环。
     */
    static final class RippleView extends View {
        private static final float PHONE_W_DP = 34f;
        private static final float PHONE_H_DP = 62f;
        private static final float RING_MIN_DP = 30f;
        private static final float RING_MAX_DP = 56f;
        private static final float RING_MS = 2000f;
        private static final float RING_MAX_ALPHA = 74f;

        private final Paint mPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        /** 实心点/方块（USB 端点、Wi-Fi 圆点）用的第二支画笔。 */
        private final Paint mGlyphFill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF mRect = new RectF();
        private final float mDensity;
        private long mStart;
        private int mAccent = BLUE;
        private int mStroke = 0xCCFFFFFF;
        private int mFill = 0x1AFFFFFF;
        /** 本次连接是否走 USB（否则按无线 CarPlay 画 Wi-Fi）。 */
        private boolean mUsb;

        RippleView(Context context) {
            super(context);
            mDensity = 1f; // 设计基准=物理像素, 不再乘 density
        }

        void setTransport(boolean usb) {
            if (mUsb == usb) {
                return;
            }
            mUsb = usb;
            invalidate();
        }

        void applyTheme(CarDeckTheme.Palette palette) {
            if (palette == null) return;
            mAccent = CarDeckTheme.activeAccent(palette);
            mStroke = palette.textPrimary;
            mFill = palette.chipFill;
            invalidate();
        }

        void reset() {
            mStart = 0L;
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float u = mDensity;
            float cx = getWidth() / 2f;
            float cy = getHeight() / 2f;
            long now = SystemClock.uptimeMillis();
            if (mStart == 0L) {
                mStart = now;
            }

            // 1. 扩散圆环（主题强调色，越远越淡）
            mPaint.setStyle(Paint.Style.STROKE);
            mPaint.setStrokeWidth(2f * u);
            for (int i = 0; i < 3; i++) {
                float t = ((now - mStart) + i * RING_MS / 3f) % RING_MS / RING_MS;
                float r = (RING_MIN_DP + (RING_MAX_DP - RING_MIN_DP) * t) * u;
                mPaint.setColor(mAccent);
                mPaint.setAlpha((int) (RING_MAX_ALPHA * (1f - t)));
                canvas.drawCircle(cx, cy, r, mPaint);
            }

            // 2. 手机框：淡填充 + 描边 + 圆角
            float pw = PHONE_W_DP * u;
            float ph = PHONE_H_DP * u;
            mRect.set(cx - pw / 2f, cy - ph / 2f, cx + pw / 2f, cy + ph / 2f);
            mPaint.setStyle(Paint.Style.FILL);
            mPaint.setColor(mFill);
            canvas.drawRoundRect(mRect, 9f * u, 9f * u, mPaint);
            mPaint.setStyle(Paint.Style.STROKE);
            mPaint.setStrokeWidth(1.8f * u);
            mPaint.setColor(mStroke);
            canvas.drawRoundRect(mRect, 9f * u, 9f * u, mPaint);

            // 3. 手机屏内本次连接方式的符文：有线→USB 三叉，无线→Wi-Fi 扇弧（主题强调色）
            mPaint.setColor(mAccent);
            mPaint.setAlpha(255);
            mGlyphFill.setColor(mAccent);
            mGlyphFill.setAlpha(255);
            mGlyphFill.setStyle(Paint.Style.FILL);
            if (mUsb) {
                PhoneLinkIconView.drawUsb(canvas, cx, cy, 20f * u, 20f * u, mPaint, mGlyphFill);
            } else {
                PhoneLinkIconView.drawWifi(canvas, cx, cy, 21f * u, 16f * u, mPaint);
            }
            mPaint.setStyle(Paint.Style.STROKE);
            mPaint.setStrokeCap(Paint.Cap.BUTT);
        }
    }
}
