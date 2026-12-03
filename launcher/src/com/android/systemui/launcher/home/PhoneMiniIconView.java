package com.android.systemui.launcher.home;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.View;

import com.android.systemui.ui.CarDeckTheme;

/**
 * 状态 3 面板顶行左侧的小手机图标：30×56dp 手机框（圆角 8、描边 1.5dp）+ 内缩 3dp 的屏幕
 * （圆角 6、浅填充）+ 屏幕中央 14×24dp 蓝色蓝牙符号（复用 {@link PhoneLinkIconView#drawBluetooth}）。
 *
 * <p>几何按手机框 30×56dp 设计，实际尺寸按 {@code min(w/30, h/56)} 等比缩放：给和行等高的槽位时，
 * 手机框正好填满行高（不再留多余空白）。
 */
public final class PhoneMiniIconView extends View {

    private static final float BASE_W = 30f;
    private static final float BASE_H = 56f;

    private static final int FRAME = 0xCCFFFFFF;
    private static final int SCREEN = 0x14FFFFFF;
    private static final int BT = 0xFF6B9DFF;

    private final Paint mFrame = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mScreen = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mBt = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF mRect = new RectF();
    private final float mDensity;

    public PhoneMiniIconView(Context context) {
        super(context);
        mDensity = 1f; // 设计基准=物理像素, 不再乘 density
        mFrame.setStyle(Paint.Style.STROKE);
        mScreen.setStyle(Paint.Style.FILL);
        mBt.setStyle(Paint.Style.STROKE);
        mBt.setStrokeCap(Paint.Cap.ROUND);
        mBt.setStrokeJoin(Paint.Join.ROUND);
        applyTheme(CarDeckTheme.current(context));
        setContentDescription("手机已通过蓝牙连接");
    }

    public void applyTheme(CarDeckTheme.Palette palette) {
        if (palette == null) return;
        int ink = palette.textPrimary;
        int r = Color.red(ink);
        int g = Color.green(ink);
        int b = Color.blue(ink);
        mFrame.setColor(Color.argb(0xCC, r, g, b));
        mScreen.setColor(Color.argb(0x18, r, g, b));
        mBt.setColor(palette.accent);
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        float w = getWidth();
        float h = getHeight();
        if (w <= 0 || h <= 0) {
            return;
        }
        float u = Math.min(w / (BASE_W * mDensity), h / (BASE_H * mDensity)) * mDensity;
        float cx = w / 2f;
        float cy = h / 2f;

        // 手机外框 30×56，圆角 8，描边 1.5（描边居中于路径）
        float stroke = 1.5f * u;
        mFrame.setStrokeWidth(stroke);
        mRect.set(cx - 15f * u, cy - 28f * u, cx + 15f * u, cy + 28f * u);
        mRect.inset(stroke / 2f, stroke / 2f);
        canvas.drawRoundRect(mRect, 8f * u, 8f * u, mFrame);

        // 屏幕：内缩 3dp，圆角 6
        mRect.set(cx - 12f * u, cy - 25f * u, cx + 12f * u, cy + 25f * u);
        canvas.drawRoundRect(mRect, 6f * u, 6f * u, mScreen);

        // 蓝牙符号 14×24
        PhoneLinkIconView.drawBluetooth(canvas, cx, cy, 14f * u, 24f * u, mBt);
    }
}
