package com.android.systemui.launcher.home;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.View;

import com.android.systemui.ui.CarDeckTheme;

/**
 * 手机卡中部的自绘图标：竖屏手机外框 + 屏幕内框 + Home 条，屏幕中央一个状态符号。
 *
 * <p>几何按 96×96dp 槽位设计；父布局给的尺寸更小时按最小边等比缩放全部几何。
 * {@link #setState(int)}：OFF 屏幕内「蓝牙 + USB」两个符号（表示两种连接方式都未连）；
 * ON 主描边与三段弧改成成功绿；CONNECTING 弧为主蓝；
 * USB 屏幕内只画 USB 三叉符号，手机外框保持标准尺寸（不再画机身外的线缆与插头）。
 */
public final class PhoneLinkIconView extends View {

    public static final int STATE_OFF = 0;
    public static final int STATE_CONNECTING = 1;
    public static final int STATE_ON = 2;
    public static final int STATE_USB = 3;

    private static final float SLOT_DP = 96f;

    /** 胶囊内符号类型：蓝牙 / USB。 */
    private static final int GLYPH_BT = 0;
    private static final int GLYPH_USB = 1;

    private static final int FRAME_OFF = 0xCCFFFFFF;
    private static final int SCREEN = 0x2EFFFFFF;
    private static final int HOME_BAR = 0x66FFFFFF;
    private static final int ARC_OFF = 0x99FFFFFF;
    private static final int GLYPH = 0xD9FFFFFF;
    private static final int PILL_BT = 0x666B9DFF;
    private static final int PILL_USB = 0x33FFFFFF;
    private static final int FORBID = CarDeckTheme.SEMANTIC_DANGER;
    private static final int GREEN = CarDeckTheme.SEMANTIC_OK;
    private static final int BLUE = CarDeckTheme.SEMANTIC_INFO;

    /** 三段同心弧半径（dp）。 */
    private static final float[] ARC_RADII = {7f, 12f, 17f};
    /** 数学角 145° → 35°（逆时针为正）在 Canvas（y 向下、顺时针为正）里是 215° 起扫 110°。 */
    private static final float ARC_START = 215f;
    private static final float ARC_SWEEP = 110f;
    private static final float SQRT_HALF = (float) Math.sqrt(0.5d);
    private static final float[] WIFI_ARC_RADII = {5.4f, 9.8f, 14.2f};
    private static final RectF WIFI_ARC_RECT = new RectF();

    private final Paint mFrame = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mScreen = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mHome = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mArc = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mGlyph = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mGlyphFill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mPillBt = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mPillUsb = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mForbid = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mGlow = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final int[] mGlowColors = new int[3];
    private static final float[] GLOW_STOPS = {0f, 0.55f, 1f};
    private boolean mGlowDirty = true;
    private final RectF mRect = new RectF();
    private final float mDensity;
    private int mFrameOffColor = FRAME_OFF;
    private int mArcOffColor = ARC_OFF;
    private int mAccentColor = 0xFF4A86B9;
    private int mAccentBright = 0xFF76A4CA;
    private int mState = STATE_OFF;

    public PhoneLinkIconView(Context context) {
        super(context);
        mDensity = 1f; // 设计基准=物理像素, 不再乘 density
        setupStroke(mFrame);
        setupStroke(mScreen);
        setupStroke(mArc);
        setupStroke(mGlyph);
        setupStroke(mGlyphFill);
        setupStroke(mForbid);
        mPillBt.setStyle(Paint.Style.FILL);
        mPillUsb.setStyle(Paint.Style.FILL);
        mGlow.setStyle(Paint.Style.FILL);
        mForbid.setColor(FORBID);
        mHome.setStyle(Paint.Style.FILL);
        mHome.setStrokeCap(Paint.Cap.ROUND);
        mGlyphFill.setStyle(Paint.Style.FILL);
        applyTheme(CarDeckTheme.current(context));
    }

    public void applyTheme(CarDeckTheme.Palette palette) {
        if (palette == null) return;
        int ink = palette.textPrimary;
        int r = Color.red(ink);
        int g = Color.green(ink);
        int b = Color.blue(ink);
        mFrameOffColor = Color.argb(0xCC, r, g, b);
        mArcOffColor = Color.argb(0x99, r, g, b);
        mAccentColor = palette.accent;
        mAccentBright = palette.accentBright;
        mScreen.setColor(Color.argb(0x2E, r, g, b));
        mHome.setColor(Color.argb(0x66, r, g, b));
        int glyphColor = Color.argb(0xD9, r, g, b);
        mGlyph.setColor(glyphColor);
        mGlyphFill.setColor(glyphColor);
        mPillBt.setColor(Color.argb(0x66,
                Color.red(palette.accent), Color.green(palette.accent), Color.blue(palette.accent)));
        mPillUsb.setColor(Color.argb(0x33, r, g, b));
        mGlowDirty = true;
        applyColors();
        invalidate();
    }

    private static void setupStroke(Paint paint) {
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeJoin(Paint.Join.ROUND);
    }

    /** {@link #STATE_OFF} / {@link #STATE_CONNECTING} / {@link #STATE_ON} / {@link #STATE_USB}。 */
    public void setState(int state) {
        if (state != STATE_CONNECTING && state != STATE_ON && state != STATE_USB) {
            state = STATE_OFF;
        }
        if (mState == state) {
            return;
        }
        mState = state;
        mGlowDirty = true;
        applyColors();
        invalidate();
    }

    public int getState() {
        return mState;
    }

    private void applyColors() {
        switch (mState) {
            case STATE_ON:
                mFrame.setColor(GREEN);
                mArc.setColor(GREEN);
                setContentDescription("手机已连接");
                break;
            case STATE_CONNECTING:
                mFrame.setColor(mFrameOffColor);
                mArc.setColor(mAccentColor);
                setContentDescription("正在连接手机");
                break;
            case STATE_USB:
                mFrame.setColor(mFrameOffColor);
                mArc.setColor(mArcOffColor);
                setContentDescription("USB 已连接");
                break;
            case STATE_OFF:
            default:
                mFrame.setColor(mFrameOffColor);
                mArc.setColor(mArcOffColor);
                setContentDescription("手机未连接");
                break;
        }
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int fallback = Math.round(SLOT_DP * mDensity);
        int wSize = MeasureSpec.getSize(widthMeasureSpec);
        int hSize = MeasureSpec.getSize(heightMeasureSpec);
        // 正方形槽：取父布局给到的可用宽高里的较小值（不带 96dp 上限），没有约束时回退 96dp。
        int size = Math.min(wSize > 0 ? wSize : fallback, hSize > 0 ? hSize : fallback);
        if (size <= 0) {
            size = fallback;
        }
        setMeasuredDimension(size, size);
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        mGlowDirty = true;
    }

    private void ensureGlowShader(float cx, float cy, float radius) {
        if (!mGlowDirty && mGlow.getShader() != null) {
            return;
        }
        int base = mState == STATE_ON ? GREEN : mAccentBright;
        int r = Color.red(base);
        int g = Color.green(base);
        int b = Color.blue(base);
        mGlowColors[0] = Color.argb(0x4A, r, g, b);
        mGlowColors[1] = Color.argb(0x1C, r, g, b);
        mGlowColors[2] = Color.argb(0x00, r, g, b);
        mGlow.setShader(new android.graphics.RadialGradient(
                cx, cy, Math.max(1f, radius), mGlowColors, GLOW_STOPS,
                android.graphics.Shader.TileMode.CLAMP));
        mGlowDirty = false;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        float w = getWidth();
        float h = getHeight();
        if (w <= 0 || h <= 0) {
            return;
        }
        float slot = SLOT_DP * mDensity;
        // 槽位基准 96dp：父布局给的尺寸大于 96dp 时同样等比放大（不封顶），小于时等比缩小。
        float scale = Math.min(w, h) / slot;
        float u = mDensity * scale; // 1dp（已按槽位缩放）对应的像素
        float cx = w / 2f;
        float cy = h / 2f;

        if (mState == STATE_ON || mState == STATE_CONNECTING) {
            float glowR = Math.min(cx, cy);
            ensureGlowShader(cx, cy, glowR);
            canvas.drawCircle(cx, cy, glowR, mGlow);
        }

        drawPhone(canvas, u, cx, cy, 1f);

        if (mState == STATE_USB) {
            // 只有手机框 + 屏幕内 USB 三叉符号（标准 24dp 尺寸，居屏幕中央）。
            drawUsbGlyph(canvas, u, cx, cy, 1f);
            return;
        }

        if (mState == STATE_OFF) {
            // 未连接：屏幕内上下排列两个竖圆胶囊底（上蓝牙蓝、下 USB 白），各压一道禁止斜线。
            drawGlyphPill(canvas, u, cx, cy - 15.5f * u, mPillBt, GLYPH_BT);
            drawGlyphPill(canvas, u, cx, cy + 15.5f * u, mPillUsb, GLYPH_USB);
            return;
        }

        // 已连接 / 连接中：34dp 见方的信号弧，弧心在符号底部中点。
        float half = 17f * u;
        float arcCx = cx;
        float arcCy = cy + half;
        mArc.setStrokeWidth(2.5f * u);
        for (float r : ARC_RADII) {
            float rr = r * u;
            mRect.set(arcCx - rr, arcCy - rr, arcCx + rr, arcCy + rr);
            canvas.drawArc(mRect, ARC_START, ARC_SWEEP, false, mArc);
        }
    }

    /**
     * 手机外框（46×84dp，圆角 10，描边 2）+ 屏幕内框（内缩 4dp，描边 1，圆角 8）+ Home 条（14×3dp，
     * 距外框底 6dp）。{@code k} 为外框几何的等比缩放（描边宽度不缩），中心在 (px, py)。
     */
    private void drawPhone(Canvas canvas, float u, float px, float py, float k) {
        float s = u * k;
        mFrame.setStrokeWidth(2f * u);
        mRect.set(px - 23f * s, py - 42f * s, px + 23f * s, py + 42f * s);
        canvas.drawRoundRect(mRect, 10f * s, 10f * s, mFrame);

        mScreen.setStrokeWidth(1f * u);
        mRect.set(px - 19f * s, py - 38f * s, px + 19f * s, py + 38f * s);
        canvas.drawRoundRect(mRect, 8f * s, 8f * s, mScreen);

        float homeBottom = py + 42f * s - 6f * s;
        mRect.set(px - 7f * s, homeBottom - 3f * s, px + 7f * s, homeBottom);
        canvas.drawRoundRect(mRect, 1.5f * s, 1.5f * s, mHome);
    }

    /**
     * USB 三叉符号。基准尺寸 24dp 见方（含底端箭头），中心在 (sx, sy)；{@code k} 为整体等比缩放。
     * 竖干线宽 2dp，圆点半径 2dp，右分叉端点画实心方块以区分。
     */
    private void drawUsbGlyph(Canvas canvas, float u, float sx, float sy, float k) {
        float s = u * k;
        float dot = 2f * s;
        mGlyph.setStrokeWidth(2f * s);
        // 竖干
        canvas.drawLine(sx, sy + 9f * s, sx, sy - 7f * s, mGlyph);
        // 顶端圆点
        canvas.drawCircle(sx, sy - 7f * s, dot, mGlyphFill);
        // 左分叉 → 实心圆
        canvas.drawLine(sx, sy + 1f * s, sx - 7f * s, sy - 4f * s, mGlyph);
        canvas.drawCircle(sx - 7f * s, sy - 4f * s, dot, mGlyphFill);
        // 右分叉 → 实心方块（边长 3.5dp）
        canvas.drawLine(sx, sy + 1f * s, sx + 7f * s, sy - 4f * s, mGlyph);
        float sq = 1.75f * s;
        canvas.drawRect(sx + 7f * s - sq, sy - 4f * s - sq, sx + 7f * s + sq, sy - 4f * s + sq,
                mGlyphFill);
        // 底端向下箭头：两条 3dp 斜线，尖端 (sx, sy+11)
        float tipY = sy + 11f * s;
        float a = 3f * SQRT_HALF * s;
        canvas.drawLine(sx, tipY, sx - a, tipY - a, mGlyph);
        canvas.drawLine(sx, tipY, sx + a, tipY - a, mGlyph);
    }

    /**
     * 共用的 Wi-Fi 符文绘制（连接中视图用它表示无线 CarPlay）：底部圆点 + 三道自下向上张开的圆弧，
     * 按 {@code min(w / 22, h / 17)} 等比缩放到给定的 w×h 包围盒，参考点 (cx, cy) 是包围盒中心。
     * 只改 {@code paint} 的样式/线宽/端点，颜色由调用方预先设好。
     */
    static void drawWifi(Canvas canvas, float cx, float cy, float w, float h, Paint paint) {
        float s = Math.min(w / 22f, h / 17f);
        if (s <= 0f) {
            return;
        }
        float dotY = cy + 6.6f * s;
        paint.setStyle(Paint.Style.FILL);
        canvas.drawCircle(cx, dotY, 1.9f * s, paint);

        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeWidth(2f * s);
        for (float r : WIFI_ARC_RADII) {
            float rr = r * s;
            WIFI_ARC_RECT.set(cx - rr, dotY - rr, cx + rr, dotY + rr);
            // 225° 起扫 90°：Canvas 里正好是顶端居中、向下张开的一段扇弧。
            canvas.drawArc(WIFI_ARC_RECT, 225f, 90f, false, paint);
        }
    }

    /**
     * 共用的 USB 三叉符文绘制（连接中视图用它表示有线 CarPlay），基准 24dp 见方，
     * 中心 (cx, cy)；点/方块用 {@code fill}，线段用 {@code stroke}。
     */
    static void drawUsb(Canvas canvas, float cx, float cy, float w, float h,
            Paint stroke, Paint fill) {
        float s = Math.min(w / 24f, h / 24f);
        if (s <= 0f) {
            return;
        }
        float dot = 2f * s;
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeCap(Paint.Cap.ROUND);
        stroke.setStrokeWidth(2f * s);
        fill.setStyle(Paint.Style.FILL);
        canvas.drawLine(cx, cy + 9f * s, cx, cy - 7f * s, stroke);
        canvas.drawCircle(cx, cy - 7f * s, dot, fill);
        canvas.drawLine(cx, cy + 1f * s, cx - 7f * s, cy - 4f * s, stroke);
        canvas.drawCircle(cx - 7f * s, cy - 4f * s, dot, fill);
        canvas.drawLine(cx, cy + 1f * s, cx + 7f * s, cy - 4f * s, stroke);
        float sq = 1.75f * s;
        canvas.drawRect(cx + 7f * s - sq, cy - 4f * s - sq, cx + 7f * s + sq, cy - 4f * s + sq,
                fill);
        float tipY = cy + 11f * s;
        float a = 3f * SQRT_HALF * s;
        canvas.drawLine(cx, tipY, cx - a, tipY - a, stroke);
        canvas.drawLine(cx, tipY, cx + a, tipY - a, stroke);
    }

    /**
     * 长圆形（竖圆）胶囊底 + 居中符号 + 一道斜线禁止符。竖圆 14×24dp（圆角 7 即左右半圆），
     * 中心 (cx, cy)。{@code kind} 取 {@link #GLYPH_BT} 或 {@link #GLYPH_USB}。
     */
    private void drawGlyphPill(Canvas canvas, float u, float cx, float cy, Paint fill, int kind) {
        float w = 14f * u;
        float h = 24f * u;
        mRect.set(cx - w / 2f, cy - h / 2f, cx + w / 2f, cy + h / 2f);
        canvas.drawRoundRect(mRect, 7f * u, 7f * u, fill);

        if (kind == GLYPH_BT) {
            drawBtGlyph(canvas, u, cx, cy, 0.68f);
        } else {
            // USB 符号的几何中心比传入的 sy 偏下 1dp（竖向 -9..+11），上提 1dp 使其视觉居中。
            drawUsbGlyph(canvas, u, cx, cy - 1f * u * 0.52f, 0.52f);
        }

        // 一条贯穿竖圆长轴的斜线（细线压在上面，符号仍可辨），线宽 1.6dp。
        mForbid.setStrokeWidth(1.6f * u);
        canvas.drawLine(cx - 4f * u, cy + 10f * u, cx + 4f * u, cy - 10f * u, mForbid);
    }

    /**
     * 蓝牙符文（按 Material bluetooth 图标的几何比例重画）：中竖线 + 右侧自上而下两道折线
     * （右上尖 → 中心 → 右下尖，端点落在竖线顶端与底端）+ 左侧只在中段的两道折线。
     * 半高 10dp、右尖 6.2dp、左尖 4.6dp，线宽 2dp；{@code k} 为整体等比缩放。
     */
    private void drawBtGlyph(Canvas canvas, float u, float cx, float cy, float k) {
        float s = u * k;
        drawBluetooth(canvas, cx, cy, BT_BOX_W * s, BT_BOX_H * s, mGlyph);
    }

    /** 蓝牙符文的设计包围盒（单位 dp，含 2dp 线宽）：x −5.6‥7.2，y −11‥11。 */
    private static final float BT_BOX_W = 13f;
    private static final float BT_BOX_H = 22f;

    /**
     * 共用的蓝牙符文绘制（{@link PhoneMiniIconView} 也用它）：几何与 {@link #drawBtGlyph} 完全一致，
     * 按 {@code min(w / 13, h / 22)} 等比缩放到给定的 w×h 包围盒，参考点 (cx, cy) 与原实现相同。
     * 只改 {@code paint} 的线宽，样式（STROKE / ROUND）由调用方预先设好。
     */
    static void drawBluetooth(Canvas canvas, float cx, float cy, float w, float h, Paint paint) {
        float s = Math.min(w / BT_BOX_W, h / BT_BOX_H);
        if (s <= 0f) {
            return;
        }
        Paint mGlyph = paint;  // 保留原实现的变量名，几何代码逐行不变
        float sx = 0.6f * s;   // 竖线相对中心的 x（与右侧顶/底端点对齐）
        float half = 10f * s;  // 半高
        mGlyph.setStrokeWidth(2f * s);

        // 中竖线
        canvas.drawLine(cx + sx, cy - half, cx + sx, cy + half, mGlyph);

        // 右侧：顶 → 右上尖 → 中心 → 右下尖 → 底
        float bX = 6.2f * s;
        float bY = 4.3f * s;
        float cX = 1.9f * s;
        canvas.drawLine(cx + sx, cy - half, cx + bX, cy - bY, mGlyph);
        canvas.drawLine(cx + bX, cy - bY, cx + cX, cy, mGlyph);
        canvas.drawLine(cx + cX, cy, cx + bX, cy + bY, mGlyph);
        canvas.drawLine(cx + bX, cy + bY, cx + sx, cy + half, mGlyph);

        // 左侧：只从中段起笔，形成「交叉」的层次（上尖 → 中心 → 下尖）
        float gX = -4.6f * s;
        float gY = 7f * s;
        float fY = 2.4f * s;
        canvas.drawLine(cx, cy - fY, cx + gX, cy - gY, mGlyph);
        canvas.drawLine(cx + gX, cy - gY, cx, cy, mGlyph);
        canvas.drawLine(cx, cy, cx + gX, cy + gY, mGlyph);
        canvas.drawLine(cx + gX, cy + gY, cx, cy + fY, mGlyph);
    }
}
