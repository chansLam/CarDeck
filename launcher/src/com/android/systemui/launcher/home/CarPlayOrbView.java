package com.android.systemui.launcher.home;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.RectF;
import android.graphics.Shader;
import android.view.View;

import com.android.systemui.ui.CarDeckTheme;

/**
 * 状态 4（CarPlay 已连接）的圆形玻璃入口按钮：18% 黑玻璃底（#2E000000）+ 2 px 主题 cardStroke 描边
 * + 顶部 1 px cardSheenTop 渐变高光 + 正中间镂空圆角等边三角形，完全无阴影。所有 Shader 按尺寸缓存。
 */
public final class CarPlayOrbView extends View {

    private static final float DISC_DIAMETER_DP = 92f;
    private static final float TRI_SIDE_DP = 38f;
    private static final float TRI_RADIUS_DP = 5f;
    private static final float STROKE_PX = 2f;
    private static final float[] FILL_STOPS = {0f, 0.48f, 1f};
    private static final float[] STROKE_STOPS = {0f, 0.50f, 1f};
    private static final float[] GLOW_STOPS = {0f, 0.55f, 1f};

    private final Paint mGlass = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mGlow = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mSheen = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mHole = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mRim = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mSpecRim = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path mTriangle = new Path();
    private final RectF mSheenClip = new RectF();
    private final int[] mFillColors = new int[3];
    private final int[] mStrokeColors = new int[3];
    private final int[] mGlowColors = new int[3];

    private Shader mFillNormalShader;
    private Shader mFillPressedShader;
    private Shader mGlowShader;
    private Shader mStrokeShader;
    private Shader mSheenShader;
    private int mAccent = 0xFF4A86B9;
    private int mAccentBright = 0xFF76A4CA;
    private int mCardStroke = 0x8C4A86B9;
    private int mCardSheenTop = 0x59FFFFFF;
    private int mLastW = -1;
    private int mLastH = -1;
    private boolean mShaderDirty = true;

    public CarPlayOrbView(Context context) {
        super(context);
        setClickable(true);
        setFocusable(true);
        setContentDescription("打开 CarPlay");
        setBackground(null);
        // 镂空依赖 CLEAR 混合，需要软件层。
        setLayerType(LAYER_TYPE_SOFTWARE, null);
        mGlass.setStyle(Paint.Style.FILL);
        mGlow.setStyle(Paint.Style.FILL);
        mSheen.setStyle(Paint.Style.FILL);
        mHole.setStyle(Paint.Style.FILL);
        mHole.setColor(0xFFFFFFFF);
        mHole.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.CLEAR));
        mRim.setStyle(Paint.Style.STROKE);
        mSpecRim.setStyle(Paint.Style.STROKE);
        mSpecRim.setStrokeWidth(STROKE_PX);
        applyTheme(CarDeckTheme.current(context));
    }

    public void applyTheme(CarDeckTheme.Palette palette) {
        if (palette == null) return;
        mAccent = palette.accent;
        mAccentBright = palette.accentBright;
        mCardStroke = palette.cardStroke;
        mCardSheenTop = palette.cardSheenTop;
        mShaderDirty = true;
        invalidate();
    }

    private void ensureShaders(int w, int h) {
        if (w == mLastW && h == mLastH && !mShaderDirty && mSheenShader != null) {
            return;
        }
        mLastW = w;
        mLastH = h;
        mShaderDirty = false;
        float cx = w / 2f;
        float cy = h / 2f;
        float r = dp(DISC_DIAMETER_DP) / 2f;
        float topY = cy - r;
        float botY = cy + r;

        int accR = Color.red(mAccent);
        int accG = Color.green(mAccent);
        int accB = Color.blue(mAccent);
        int bR = Color.red(mAccentBright);
        int bG = Color.green(mAccentBright);
        int bB = Color.blue(mAccentBright);

        // Vertical glass gradient (#1): top white 16% -> mid black 10% -> bottom black 26% + accent 5%
        mFillColors[0] = 0x29FFFFFF;
        mFillColors[1] = 0x1A000000;
        mFillColors[2] = Color.argb(0x45, Math.round(accR * 0.16f), Math.round(accG * 0.16f), Math.round(accB * 0.16f));
        mFillNormalShader = new LinearGradient(0f, topY, 0f, botY, mFillColors, FILL_STOPS, Shader.TileMode.CLAMP);

        mFillColors[0] = Color.argb(0x38, accR, accG, accB);
        mFillColors[1] = 0x29000000;
        mFillColors[2] = Color.argb(0x54, Math.round(accR * 0.22f), Math.round(accG * 0.22f), Math.round(accB * 0.22f));
        mFillPressedShader = new LinearGradient(0f, topY, 0f, botY, mFillColors, FILL_STOPS, Shader.TileMode.CLAMP);

        // Soft inner accent radial glow (#4)
        mGlowColors[0] = Color.argb(0x00, bR, bG, bB);
        mGlowColors[1] = Color.argb(0x16, bR, bG, bB);
        mGlowColors[2] = Color.argb(0x33, bR, bG, bB);
        mGlowShader = new android.graphics.RadialGradient(cx, cy, Math.max(4f, r), mGlowColors, GLOW_STOPS, Shader.TileMode.CLAMP);
        mGlow.setShader(mGlowShader);

        // Vertical gradient border stroke (#2): top accentBright 60% -> mid accent 35% -> bottom accent 18%
        mStrokeColors[0] = Color.argb(0x99, bR, bG, bB);
        mStrokeColors[1] = Color.argb(0x59, accR, accG, accB);
        mStrokeColors[2] = Color.argb(0x2E, accR, accG, accB);
        mStrokeShader = new LinearGradient(0f, topY, 0f, botY, mStrokeColors, STROKE_STOPS, Shader.TileMode.CLAMP);
        mSpecRim.setShader(mStrokeShader);

        // 8 px top highlight band (#3): white 60% -> transparent
        mSheenShader = new LinearGradient(
                0f, topY, 0f, topY + 8.0f,
                0x99FFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP);
        mSheen.setShader(mSheenShader);

        float side = dp(TRI_SIDE_DP);
        float depth = (float) (side * Math.sqrt(3) / 2);
        float rad = dp(TRI_RADIUS_DP);
        float left = cx - (depth - rad) / 2f;
        float top = cy - side / 2f;
        buildRoundedTriangle(mTriangle, left, top, left, top + side, left + depth, cy, rad);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) {
            return;
        }
        ensureShaders(w, h);

        float cx = w / 2f;
        float cy = h / 2f;
        float r = dp(DISC_DIAMETER_DP) / 2f;
        float scale = isPressed() ? 0.94f : 1f;

        canvas.save();
        canvas.scale(scale, scale, cx, cy);

        // 1) Vertical glass gradient body + soft inner accent rim glow
        mGlass.setShader(isPressed() ? mFillPressedShader : mFillNormalShader);
        canvas.drawCircle(cx, cy, r, mGlass);
        canvas.drawCircle(cx, cy, r, mGlow);

        // 2) 镂空圆角等边三角形 + 渐变主题描边切口
        canvas.drawPath(mTriangle, mHole);
        mRim.setStrokeWidth(dp(1.5f));
        mRim.setColor(Color.argb(0xB3, Color.red(mAccentBright), Color.green(mAccentBright), Color.blue(mAccentBright)));
        canvas.drawPath(mTriangle, mRim);

        // 3) 内缩 2 px 垂直渐变主题环边
        canvas.drawCircle(cx, cy, Math.max(0f, r - STROKE_PX * 0.5f), mSpecRim);

        // 4) 顶部 8 px 衰减高光带
        mSheenClip.set(cx - r, cy - r, cx + r, cy - r + 8.0f);
        int sheenSave = canvas.save();
        canvas.clipRect(mSheenClip);
        canvas.drawCircle(cx, cy, r, mSheen);
        canvas.restoreToCount(sheenSave);

        canvas.restore();
    }

    private void buildRoundedTriangle(Path path, float ax, float ay, float bx, float by, float cx,
            float cy, float radius) {
        float minEdge = Math.min(dist(ax, ay, bx, by),
                Math.min(dist(bx, by, cx, cy), dist(cx, cy, ax, ay)));
        float rad = Math.min(radius, minEdge * 0.33f);
        float[] px = {ax, bx, cx};
        float[] py = {ay, by, cy};
        float[] entryX = new float[3];
        float[] entryY = new float[3];
        float[] exitX = new float[3];
        float[] exitY = new float[3];
        for (int i = 0; i < 3; i++) {
            int prev = (i + 2) % 3;
            int next = (i + 1) % 3;
            float ux = px[prev] - px[i];
            float uy = py[prev] - py[i];
            float vx = px[next] - px[i];
            float vy = py[next] - py[i];
            float lu = (float) Math.sqrt(ux * ux + uy * uy);
            float lv = (float) Math.sqrt(vx * vx + vy * vy);
            entryX[i] = px[i] + (lu == 0f ? 0f : ux / lu) * rad;
            entryY[i] = py[i] + (lu == 0f ? 0f : uy / lu) * rad;
            exitX[i] = px[i] + (lv == 0f ? 0f : vx / lv) * rad;
            exitY[i] = py[i] + (lv == 0f ? 0f : vy / lv) * rad;
        }
        path.reset();
        path.moveTo(exitX[0], exitY[0]);
        for (int i = 1; i <= 3; i++) {
            int k = i % 3;
            path.lineTo(entryX[k], entryY[k]);
            path.quadTo(px[k], py[k], exitX[k], exitY[k]);
        }
        path.close();
    }

    private float dist(float x1, float y1, float x2, float y2) {
        float dx = x2 - x1;
        float dy = y2 - y1;
        return (float) Math.sqrt(dx * dx + dy * dy);
    }

    @Override
    protected void drawableStateChanged() {
        super.drawableStateChanged();
        invalidate();
    }

    private float dp(float value) {
        return value;
    }
}
