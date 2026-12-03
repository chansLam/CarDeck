package com.android.systemui.launcher.home;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.Region;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.view.View;

/**
 * Colour weather glyph for the 天气 card, drawn with Canvas + gradients only (no bitmaps, no
 * {@code BlurMaskFilter}; API19-safe under hardware acceleration). Soft glows are radial gradients.
 *
 * <p>All geometry lives in a 100 × 100 design box centred in the view; paths and shaders are rebuilt
 * in {@link #onSizeChanged} / {@link #setKind(int)} only, so {@link #onDraw} allocates nothing.
 *
 * <p>Kinds and mapping (also used by {@link WeatherSource}):
 * <ul>
 *   <li>中文：含「雷」→ 雷雨；「雨」→ 雨；「雪」→ 雪；「雾/霾/沙/尘」→ 雾霾；「阴」→ 阴；「云」→ 多云；
 *       「晴」→ 晴；其他 → 未知。</li>
 *   <li>WMO {@code weather_code}：0 晴；1–3 多云；45/48 雾；51–67、80–82 雨；71–77、85–86 雪；
 *       95–99 雷雨；其余未知。</li>
 * </ul>
 */
public final class WeatherIconView extends View {

    public static final int KIND_UNKNOWN = 0;
    public static final int KIND_SUNNY = 1;
    public static final int KIND_CLOUDY = 2;
    public static final int KIND_OVERCAST = 3;
    public static final int KIND_RAIN = 4;
    public static final int KIND_SNOW = 5;
    public static final int KIND_THUNDER = 6;
    public static final int KIND_FOG = 7;

    private static final String[] KIND_NAMES = {
            "未知", "晴", "多云", "阴", "雨", "雪", "雷雨", "雾霾"};

    // ------------------------------------------------------------------ mapping

    /** 中文天气描述 → kind（关键词优先级：雷 &gt; 雨 &gt; 雪 &gt; 雾霾 &gt; 阴 &gt; 云 &gt; 晴）。 */
    public static int kindForText(String text) {
        if (text == null) {
            return KIND_UNKNOWN;
        }
        String t = text.trim();
        if (t.length() == 0) {
            return KIND_UNKNOWN;
        }
        if (t.contains("雷")) return KIND_THUNDER;
        if (t.contains("雨")) return KIND_RAIN;
        if (t.contains("雪")) return KIND_SNOW;
        if (t.contains("雾") || t.contains("霾") || t.contains("沙") || t.contains("尘")) {
            return KIND_FOG;
        }
        if (t.contains("阴")) return KIND_OVERCAST;
        if (t.contains("云")) return KIND_CLOUDY;
        if (t.contains("晴")) return KIND_SUNNY;
        return KIND_UNKNOWN;
    }

    /** Open-Meteo / WMO {@code weather_code} → kind. */
    public static int kindForCode(int code) {
        if (code == 0) return KIND_SUNNY;
        if (code >= 1 && code <= 3) return KIND_CLOUDY;
        if (code == 45 || code == 48) return KIND_FOG;
        if (code >= 51 && code <= 67) return KIND_RAIN;
        if (code >= 71 && code <= 77) return KIND_SNOW;
        if (code >= 80 && code <= 82) return KIND_RAIN;
        if (code >= 85 && code <= 86) return KIND_SNOW;
        if (code >= 95 && code <= 99) return KIND_THUNDER;
        return KIND_UNKNOWN;
    }

    /** Parses a pure integer (weather code), else -1. */
    static int parseCode(String value) {
        if (value == null) {
            return -1;
        }
        String v = value.trim();
        if (v.length() == 0 || v.length() > 3) {
            return -1;
        }
        for (int i = 0; i < v.length(); i++) {
            if (v.charAt(i) < '0' || v.charAt(i) > '9') {
                return -1;
            }
        }
        return Integer.parseInt(v);
    }

    /** 中文描述或天气码字符串 → kind。 */
    public static int kindForValue(String value) {
        int code = parseCode(value);
        return code >= 0 ? kindForCode(code) : kindForText(value);
    }

    public static String nameOf(int kind) {
        return kind >= 0 && kind < KIND_NAMES.length ? KIND_NAMES[kind] : KIND_NAMES[0];
    }

    // ------------------------------------------------------------------ drawing state

    private int mKind = KIND_UNKNOWN;
    private float mU;
    private float mOx;
    private float mOy;

    private final Paint mGlow = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mSun = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mRay = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mShadow = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mCloudBack = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mCloud = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mDrop = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mFlake = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mBolt = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mBoltGlow = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mFog = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mText = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mOutline = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mOutlineBack = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mOutlineGlow = new Paint(Paint.ANTI_ALIAS_FLAG);

    private final Path mCloudPath = new Path();
    private final Path mCloudBackPath = new Path();
    private final Path mShadowPath = new Path();
    private final Path mShadowBackPath = new Path();
    private final Path mBoltPath = new Path();
    private final Path mOutlineCloudPath = new Path();
    private final RectF mTmp = new RectF();

    private boolean mHasSun;
    private boolean mHasRays;
    private boolean mHasCloud;
    private boolean mHasCloudBack;
    private float mSunX;
    private float mSunY;
    private float mSunR;
    private float mGlowR;
    private float[] mRayPts = new float[0];
    private float[] mDropPts = new float[0];
    private float[] mFlakePts = new float[0];
    private float[] mFogPts = new float[0];
    private boolean mHasBolt;
    private boolean mHasQuestion;
    private boolean mHasOutlineCloud;
    private boolean mOutlinedStyle;
    private float[] mOutlineRayPts = new float[0];
    private float mOutlineSunX;
    private float mOutlineSunY;
    private float mOutlineSunR;
    private float mOutlineGlowR;
    private float mTextX;
    private float mTextY;

    public WeatherIconView(Context context) {
        super(context);
        mGlow.setStyle(Paint.Style.FILL);
        mSun.setStyle(Paint.Style.FILL);
        mRay.setStyle(Paint.Style.STROKE);
        mRay.setStrokeCap(Paint.Cap.ROUND);
        mRay.setColor(0xFFFFC34D);
        mShadow.setStyle(Paint.Style.FILL);
        mShadow.setColor(0x300A1A33);
        mCloudBack.setStyle(Paint.Style.FILL);
        mCloud.setStyle(Paint.Style.FILL);
        mDrop.setStyle(Paint.Style.STROKE);
        mDrop.setStrokeCap(Paint.Cap.ROUND);
        mFlake.setStyle(Paint.Style.STROKE);
        mFlake.setStrokeCap(Paint.Cap.ROUND);
        mFlake.setColor(0xFFCFEBFF);
        mBolt.setStyle(Paint.Style.FILL);
        mBoltGlow.setStyle(Paint.Style.STROKE);
        mBoltGlow.setStrokeJoin(Paint.Join.ROUND);
        mBoltGlow.setColor(0x55FFD54F);
        mFog.setStyle(Paint.Style.STROKE);
        mFog.setStrokeCap(Paint.Cap.ROUND);
        mText.setColor(0xF2FFFFFF);
        mText.setTextAlign(Paint.Align.CENTER);
        mText.setTypeface(Typeface.DEFAULT_BOLD);
        mOutline.setStyle(Paint.Style.STROKE);
        mOutline.setStrokeCap(Paint.Cap.ROUND);
        mOutline.setStrokeJoin(Paint.Join.ROUND);
        mOutline.setColor(0xFFF8FFFF);
        mOutlineBack.setStyle(Paint.Style.STROKE);
        mOutlineBack.setStrokeCap(Paint.Cap.ROUND);
        mOutlineBack.setColor(0xFFC4E4FF);
        mOutlineGlow.setStyle(Paint.Style.FILL);
        setLayerType(LAYER_TYPE_SOFTWARE, null);
        setContentDescription(nameOf(mKind));
    }

    /** Switches the glyph (KIND_*); out-of-range values fall back to 未知. */
    public void setKind(int kind) {
        if (kind < KIND_UNKNOWN || kind > KIND_FOG) {
            kind = KIND_UNKNOWN;
        }
        if (kind == mKind) {
            return;
        }
        mKind = kind;
        setContentDescription(nameOf(kind));
        if (mOutlinedStyle && (kind == KIND_SUNNY || kind == KIND_CLOUDY)) {
            useOutlinedStyle();
            return;
        }
        rebuild();
        invalidate();
    }

    public int getKind() {
        return mKind;
    }

    /** Uses the reference outline style while preserving the live weather kind. */
    public void useOutlinedStyle() {
        mOutlinedStyle = true;
        if (getWidth() <= 0 || getHeight() <= 0) {
            return;
        }
        if (mKind != KIND_SUNNY && mKind != KIND_CLOUDY) {
            rebuild();
            invalidate();
            return;
        }
        mHasSun = false;
        mHasRays = false;
        mHasCloud = false;
        mHasCloudBack = false;
        mHasBolt = false;
        mHasQuestion = false;
        mRayPts = new float[0];
        mDropPts = new float[0];
        mFlakePts = new float[0];
        mFogPts = new float[0];
        mCloudPath.reset();
        mCloudBackPath.reset();
        mShadowPath.reset();
        mShadowBackPath.reset();
        mBoltPath.reset();
        mOutlineCloudPath.reset();
        if (mKind == KIND_SUNNY) {
            outlinedSunny();
        } else {
            outlinedCloudy();
        }
        invalidate();
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        rebuild();
    }

    private float x(float v) {
        return mOx + v * mU;
    }

    private float y(float v) {
        return mOy + v * mU;
    }

    private void rebuild() {
        int cw = getWidth() - getPaddingLeft() - getPaddingRight();
        int ch = getHeight() - getPaddingTop() - getPaddingBottom();
        if (cw <= 0 || ch <= 0) {
            return;
        }
        float s = Math.min(cw, ch);
        mU = s / 100f;
        mOx = getPaddingLeft() + (cw - s) / 2f;
        mOy = getPaddingTop() + (ch - s) / 2f;

        mHasSun = false;
        mHasRays = false;
        mHasCloud = false;
        mHasCloudBack = false;
        mHasBolt = false;
        mHasQuestion = false;
        mHasOutlineCloud = false;
        mRayPts = new float[0];
        mOutlineRayPts = new float[0];
        mDropPts = new float[0];
        mFlakePts = new float[0];
        mFogPts = new float[0];
        mCloudPath.reset();
        mCloudBackPath.reset();
        mShadowPath.reset();
        mShadowBackPath.reset();
        mBoltPath.reset();
        mOutlineCloudPath.reset();

        mRay.setStrokeWidth(4.2f * mU);
        mDrop.setStrokeWidth(4.6f * mU);
        mFlake.setStrokeWidth(2.8f * mU);
        mFog.setStrokeWidth(7f * mU);
        mBoltGlow.setStrokeWidth(4f * mU);
        mOutline.setStrokeWidth(4.5f * mU);
        mOutlineBack.setStrokeWidth(4.5f * mU);

        switch (mKind) {
            case KIND_SUNNY:
                if (mOutlinedStyle) {
                    outlinedSunny();
                } else {
                    sun(50, 50, 21, 49, true);
                }
                break;
            case KIND_CLOUDY:
                if (mOutlinedStyle) {
                    outlinedCloudy();
                } else {
                    sun(36, 36, 18, 36, false);
                    cloud(20, 40, 93, 83, 0xFFFFFFFF, 0xFFCADDF4);
                }
                break;
            case KIND_OVERCAST:
                cloudBack(32, 16, 95, 58, 0xFFB6BFCA, 0xFF87929F);
                cloud(5, 34, 82, 84, 0xFFF0F2F5, 0xFFB2BBC6);
                break;
            case KIND_RAIN:
                cloud(12, 14, 88, 62, 0xFFEAF0F6, 0xFFA8B6C7);
                drops(new float[] {36, 70, 54, 75, 72, 70}, 14f);
                break;
            case KIND_SNOW:
                cloud(12, 14, 88, 62, 0xFFFFFFFF, 0xFFCFE0F2);
                flakes(new float[] {31, 77, 51, 87, 71, 77}, 7.5f);
                break;
            case KIND_THUNDER:
                cloud(12, 12, 88, 60, 0xFFC9D1DB, 0xFF7B8796);
                drops(new float[] {28, 68, 78, 68}, 11f);
                bolt();
                break;
            case KIND_FOG:
                fog();
                break;
            default:
                cloud(10, 24, 90, 76, 0xFFA4ABB4, 0xFF717983);
                mHasQuestion = true;
                mText.setTextSize(34f * mU);
                Paint.FontMetrics fm = mText.getFontMetrics();
                mTextX = x(52);
                mTextY = y(55) - (fm.ascent + fm.descent) / 2f;
                break;
        }
    }

    private void sun(float cx, float cy, float r, float glow, boolean rays) {
        mHasSun = true;
        mHasRays = rays;
        mSunX = x(cx);
        mSunY = y(cy);
        mSunR = r * mU;
        mGlowR = glow * mU;
        mGlow.setShader(new RadialGradient(mSunX, mSunY, mGlowR,
                new int[] {0x88FFD54F, 0x40FFB300, 0x00FFA000},
                new float[] {0.32f, 0.62f, 1f}, Shader.TileMode.CLAMP));
        mSun.setShader(new LinearGradient(x(cx - r), y(cy - r), x(cx + r), y(cy + r),
                0xFFFFEB7A, 0xFFFF9A1F, Shader.TileMode.CLAMP));
        if (rays) {
            float[] pts = new float[8 * 4];
            float inner = r + 7;
            float outer = r + 14;
            for (int i = 0; i < 8; i++) {
                double a = Math.PI / 4 * i + Math.PI / 8;
                float c = (float) Math.cos(a);
                float sn = (float) Math.sin(a);
                pts[i * 4] = x(cx + c * inner);
                pts[i * 4 + 1] = y(cy + sn * inner);
                pts[i * 4 + 2] = x(cx + c * outer);
                pts[i * 4 + 3] = y(cy + sn * outer);
            }
            mRayPts = pts;
        }
    }

    /** Glass-card icon theme: a pale blue outlined sun, optionally masked by a white cloud. */
    private void outlineSun(float sunX, float sunY) {
        float radius = 20f;
        mOutlineSunX = x(sunX);
        mOutlineSunY = y(sunY);
        mOutlineSunR = radius * mU;

        float inner = 27f;
        float outer = 34f;
        mOutlineRayPts = new float[8 * 4];
        for (int i = 0; i < 8; i++) {
            double angle = Math.PI / 4 * i;
            float c = (float) Math.cos(angle);
            float sn = (float) Math.sin(angle);
            mOutlineRayPts[i * 4] = x(sunX + c * inner);
            mOutlineRayPts[i * 4 + 1] = y(sunY + sn * inner);
            mOutlineRayPts[i * 4 + 2] = x(sunX + c * outer);
            mOutlineRayPts[i * 4 + 3] = y(sunY + sn * outer);
        }

        mOutlineGlowR = 48f * mU;
        mOutlineGlow.setShader(new RadialGradient(x(50), y(52), mOutlineGlowR,
                new int[] {0x307FC8FF, 0x1457A0E0, 0x00305080},
                new float[] {0.3f, 0.65f, 1f}, Shader.TileMode.CLAMP));
    }

    /** Pale outlined sun matching the glass-card reference. */
    private void outlinedSunny() {
        outlineSun(50f, 48f);
        mOutlineCloudPath.reset();
        mHasOutlineCloud = true;
    }

    /** Pale outlined sun behind a white outlined cloud, matching the desktop weather reference. */
    private void outlinedCloudy() {
        outlineSun(65f, 39f);
        mHasOutlineCloud = true;
        float left = x(10);
        float right = x(88);
        float bottom = y(88);
        mOutlineCloudPath.moveTo(left + 9f * mU, bottom);
        mOutlineCloudPath.cubicTo(left - 2f * mU, bottom, left - 2f * mU, bottom - 24f * mU,
                left + 8f * mU, bottom - 27f * mU);
        mOutlineCloudPath.cubicTo(left + 7f * mU, bottom - 47f * mU,
                left + 31f * mU, bottom - 55f * mU, left + 42f * mU, bottom - 40f * mU);
        mOutlineCloudPath.cubicTo(left + 54f * mU, bottom - 52f * mU,
                left + 76f * mU, bottom - 44f * mU, left + 74f * mU, bottom - 25f * mU);
        mOutlineCloudPath.cubicTo(right + 4f * mU, bottom - 23f * mU,
                right + 3f * mU, bottom, right - 9f * mU, bottom);
        mOutlineCloudPath.close();
    }

    /** Cloud silhouette in design units: flat rounded base + one big and two small bumps. */
    private void cloudShape(Path p, float l, float t, float r, float b) {
        float w = r - l;
        float h = b - t;
        float baseTop = t + h * 0.45f;
        float baseH = b - baseTop;
        mTmp.set(x(l), y(baseTop), x(r), y(b));
        p.addRoundRect(mTmp, baseH / 2f * mU, baseH / 2f * mU, Path.Direction.CW);
        p.addCircle(x(l + w * 0.58f), y(t + h * 0.45f), h * 0.45f * mU, Path.Direction.CW);
        p.addCircle(x(l + w * 0.32f), y(t + h * 0.60f), h * 0.32f * mU, Path.Direction.CW);
        p.addCircle(x(l + w * 0.80f), y(t + h * 0.68f), h * 0.30f * mU, Path.Direction.CW);
    }

    private void cloud(float l, float t, float r, float b, int top, int bottom) {
        mHasCloud = true;
        cloudShape(mCloudPath, l, t, r, b);
        mCloudPath.offset(0, 2.6f * mU, mShadowPath);
        mCloud.setShader(new LinearGradient(0, y(t), 0, y(b), top, bottom,
                Shader.TileMode.CLAMP));
    }

    private void cloudBack(float l, float t, float r, float b, int top, int bottom) {
        mHasCloudBack = true;
        cloudShape(mCloudBackPath, l, t, r, b);
        mCloudBackPath.offset(0, 2.6f * mU, mShadowBackPath);
        mCloudBack.setShader(new LinearGradient(0, y(t), 0, y(b), top, bottom,
                Shader.TileMode.CLAMP));
    }

    /** Slanted rain streaks; {@code starts} = x,y pairs (top end). */
    private void drops(float[] starts, float len) {
        int n = starts.length / 2;
        float[] pts = new float[n * 4];
        float minY = Float.MAX_VALUE;
        float maxY = 0;
        for (int i = 0; i < n; i++) {
            float sx = starts[i * 2];
            float sy = starts[i * 2 + 1];
            pts[i * 4] = x(sx);
            pts[i * 4 + 1] = y(sy);
            pts[i * 4 + 2] = x(sx - len * 0.36f);
            pts[i * 4 + 3] = y(sy + len);
            minY = Math.min(minY, sy);
            maxY = Math.max(maxY, sy + len);
        }
        mDropPts = pts;
        mDrop.setShader(new LinearGradient(0, y(minY), 0, y(maxY), 0xFF9BDAFF, 0xFF2F7BEA,
                Shader.TileMode.CLAMP));
    }

    /** Six-armed flakes; {@code centers} = x,y pairs. */
    private void flakes(float[] centers, float arm) {
        int n = centers.length / 2;
        float[] pts = new float[n * 3 * 4];
        int k = 0;
        for (int i = 0; i < n; i++) {
            float cx = centers[i * 2];
            float cy = centers[i * 2 + 1];
            for (int j = 0; j < 3; j++) {
                double a = Math.PI / 3 * j + Math.PI / 2;
                float dx = (float) Math.cos(a) * arm;
                float dy = (float) Math.sin(a) * arm;
                pts[k++] = x(cx - dx);
                pts[k++] = y(cy - dy);
                pts[k++] = x(cx + dx);
                pts[k++] = y(cy + dy);
            }
        }
        mFlakePts = pts;
    }

    private void bolt() {
        mHasBolt = true;
        float[] p = {56, 48, 40, 74, 51, 74, 45, 97, 69, 65, 57, 65, 64, 48};
        mBoltPath.moveTo(x(p[0]), y(p[1]));
        for (int i = 2; i < p.length; i += 2) {
            mBoltPath.lineTo(x(p[i]), y(p[i + 1]));
        }
        mBoltPath.close();
        mBolt.setShader(new LinearGradient(0, y(48), 0, y(97), 0xFFFFF27A, 0xFFFFA800,
                Shader.TileMode.CLAMP));
    }

    private void fog() {
        mFogPts = new float[] {
                x(16), y(28), x(84), y(28),
                x(26), y(43), x(90), y(43),
                x(10), y(58), x(76), y(58),
                x(22), y(73), x(86), y(73),
        };
        mFog.setShader(new LinearGradient(x(10), 0, x(90), 0, 0xFFF4F6F9, 0xFFA9B2BD,
                Shader.TileMode.CLAMP));
    }

    @Override
    protected void onDraw(Canvas canvas) {
        if (mU <= 0f) {
            return;
        }
        if (mHasOutlineCloud) {
            canvas.drawCircle(x(50), y(52), mOutlineGlowR, mOutlineGlow);
            if (mKind == KIND_SUNNY) {
                canvas.drawCircle(mOutlineSunX, mOutlineSunY, mOutlineSunR, mOutlineBack);
                canvas.drawLines(mOutlineRayPts, mOutlineBack);
            } else {
                int save = canvas.save();
                mOutline.setStyle(Paint.Style.FILL);
                mOutline.setColor(0x263C5A73);
                canvas.drawPath(mOutlineCloudPath, mOutline);
                mOutline.setStyle(Paint.Style.STROKE);
                mOutline.setColor(0xFFF8FFFF);
                canvas.clipPath(mOutlineCloudPath, Region.Op.DIFFERENCE);
                canvas.drawCircle(mOutlineSunX, mOutlineSunY, mOutlineSunR, mOutlineBack);
                canvas.drawLines(mOutlineRayPts, mOutlineBack);
                canvas.restoreToCount(save);
                canvas.drawPath(mOutlineCloudPath, mOutline);
            }
            return;
        }
        if (mHasSun) {
            canvas.drawCircle(mSunX, mSunY, mGlowR, mGlow);
            if (mHasRays) {
                canvas.drawLines(mRayPts, mRay);
            }
            canvas.drawCircle(mSunX, mSunY, mSunR, mSun);
        }
        if (mHasCloudBack) {
            canvas.drawPath(mCloudBackPath, mCloudBack);
        }
        if (mDropPts.length > 0) {
            canvas.drawLines(mDropPts, mDrop);
        }
        if (mFlakePts.length > 0) {
            canvas.drawLines(mFlakePts, mFlake);
        }
        if (mHasCloud) {
            canvas.drawPath(mCloudPath, mCloud);
        }
        if (mHasBolt) {
            canvas.drawPath(mBoltPath, mBoltGlow);
            canvas.drawPath(mBoltPath, mBolt);
        }
        if (mFogPts.length > 0) {
            canvas.drawLines(mFogPts, mFog);
        }
        if (mHasQuestion) {
            canvas.drawText("?", mTextX, mTextY, mText);
        }
    }
}
