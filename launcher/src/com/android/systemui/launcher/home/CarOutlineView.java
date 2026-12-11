package com.android.systemui.launcher.home;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.BitmapRegionDecoder;
import android.graphics.Canvas;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.RadialGradient;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.util.Log;
import android.view.View;

import com.android.systemui.R;
import com.android.systemui.core.perf.MainThreadAndObservers;
import com.android.systemui.perf.CarDeckBgPool;
import com.android.systemui.ui.CarDeckTheme;

import java.io.IOException;
import java.io.InputStream;

/** Original reference artwork for each TPMS theme, composited over the live card. */
public final class CarOutlineView extends View {
    public static final int WHEEL_FL = 0;
    public static final int WHEEL_FR = 1;
    public static final int WHEEL_RL = 2;
    public static final int WHEEL_RR = 3;
    public static final int WHEEL_COUNT = 4;

    public static final int STATE_NORMAL = 0;
    public static final int STATE_WARNING = 1;
    public static final int STATE_ALARM = 2;
    public static final int STATE_NO_SIGNAL = 3;

    public static int colorFor(int state) {
        return colorFor(state, null);
    }

    public static int colorFor(int state, CarDeckTheme.Palette palette) {
        switch (state) {
            case STATE_WARNING:
                return CarDeckTheme.SEMANTIC_WARN;
            case STATE_ALARM:
                return CarDeckTheme.SEMANTIC_DANGER;
            case STATE_NO_SIGNAL:
                return palette != null ? palette.textMuted : 0xA6DCE6F2;
            default:
                return CarDeckTheme.SEMANTIC_OK;
        }
    }

    private final int[] mStates = new int[WHEEL_COUNT];
    private final Paint mArtworkPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Paint mPlatformPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mHalo = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mSimpleShadow = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path mFrontTicks = new Path();
    private final Path mRearTicks = new Path();
    private final Path mGauge = new Path();
    private final Path mGaugeTicks = new Path();
    private final Path mGaugeMinorTicks = new Path();
    private final Shader mGaugeShader = new LinearGradient(0f, 44f, 0f, 130f,
            0xA06FA9B6, 0x10445B68, Shader.TileMode.CLAMP);
    private final Shader mGaugeTickShader = new LinearGradient(0f, 54f, 0f, 136f,
            0xB8C3D0D5, 0x186B818E, Shader.TileMode.CLAMP);
    private final RectF mPlatform = new RectF(16f, 148f, 484f, 260f);
    private final RectF mPlatformInner = new RectF(30f, 153f, 470f, 255f);
    private final Rect mSourceRegion = new Rect();
    private final RectF mArtworkBounds = new RectF();
    private final Bitmap[] mArtworkCache = new Bitmap[CarDeckTheme.THEME_COUNT];
    private final boolean[] mArtworkRequested = new boolean[CarDeckTheme.THEME_COUNT];
    private int mArtStroke;
    private int mAccent;
    private int mThemeId = -1;
    private int mArtResource;
    private float mScale;
    private float mOffsetX;
    private float mOffsetY;

    public CarOutlineView(Context context) {
        super(context);
        mPlatformPaint.setStyle(Paint.Style.STROKE);
        mPlatformPaint.setStrokeWidth(1.3f);
        mSimpleShadow.setShader(new RadialGradient(0f, 0f, 180f,
                new int[] {0xC0000000, 0x60000000, 0x00000000},
                new float[] {0f, 0.7f, 1f}, Shader.TileMode.CLAMP));
        buildPlatformGeometry();
        applyTheme(CarDeckTheme.current(context));
    }

    public void applyTheme(CarDeckTheme.Palette palette) {
        if (palette == null) return;
        if (mThemeId != palette.themeId) {
            mThemeId = palette.themeId;
            switch (mThemeId) {
                case CarDeckTheme.THEME_SPORT:
                    mArtResource = R.drawable.tpms_car_sport_reference;
                    mSourceRegion.set(264, 185, 549, 332);
                    setArtworkMatte(164f, 255f, 244f, 234f);
                    break;
                case CarDeckTheme.THEME_SIMPLE:
                    mArtResource = R.drawable.tpms_car_simple_reference;
                    mSourceRegion.set(249, 216, 648, 351);
                    mArtworkPaint.setColorFilter(null);
                    break;
                default:
                    mArtResource = R.drawable.tpms_car_classic_reference;
                    mSourceRegion.set(270, 247, 608, 386);
                    setArtworkMatte(48f, 245f, 249f, 255f);
                    break;
            }
            float maxWidth = mThemeId == CarDeckTheme.THEME_SIMPLE ? 338f : 360f;
            float centerY = mThemeId == CarDeckTheme.THEME_SIMPLE ? 176f : 150f;
            float scale = Math.min(maxWidth / mSourceRegion.width(),
                    160f / mSourceRegion.height());
            float width = mSourceRegion.width() * scale;
            float height = mSourceRegion.height() * scale;
            mArtworkBounds.set(250f - width * 0.5f, centerY - height * 0.5f,
                    250f + width * 0.5f, centerY + height * 0.5f);
        }
        mArtStroke = palette.carArtStroke;
        mAccent = palette.accentBright & 0x00FFFFFF;
        mHalo.setShader(new RadialGradient(0f, 0f, 230f,
                new int[] {0x28000000 | mAccent, 0x10000000 | mAccent, mAccent},
                new float[] {0f, 0.65f, 1f}, Shader.TileMode.CLAMP));
        if (getWindowToken() != null) {
            loadArtworkAsync();
        }
        invalidate();
    }

    /** Lift the photographed card background into alpha while retaining the original line pixels. */
    private void setArtworkMatte(float background, float red, float green, float blue) {
        float gain = 255f / (255f - background);
        mArtworkPaint.setColorFilter(new ColorMatrixColorFilter(new float[] {
                0f, 0f, 0f, 0f, red,
                0f, 0f, 0f, 0f, green,
                0f, 0f, 0f, 0f, blue,
                0.299f * gain, 0.587f * gain, 0.114f * gain, 0f, -background * gain
        }));
    }

    private void loadArtworkAsync() {
        final int themeId = mThemeId;
        if (mArtworkRequested[themeId]) return;
        mArtworkRequested[themeId] = true;
        final int resource = mArtResource;
        final Rect sourceRegion = new Rect(mSourceRegion);
        CarDeckBgPool.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    final Bitmap bitmap = decodeArtwork(resource, sourceRegion,
                            themeId == CarDeckTheme.THEME_SIMPLE);
                    if (bitmap == null) {
                        return;
                    }
                    MainThreadAndObservers.mainHandler().post(new Runnable() {
                        @Override
                        public void run() {
                            if (bitmap.isRecycled()) {
                                return;
                            }
                            mArtworkCache[themeId] = bitmap;
                            invalidate();
                        }
                    });
                } catch (Throwable e) {
                    Log.w("CarDeck.TpmsArt", "Unable to decode car artwork for theme " + themeId, e);
                }
            }
        });
    }

    /** Decode and mask on the shared worker so JPEG I/O never blocks a desktop frame. */
    private Bitmap decodeArtwork(int resource, Rect sourceRegion, boolean simple) throws IOException {
        try (InputStream stream = getResources().openRawResource(resource)) {
            BitmapRegionDecoder decoder = BitmapRegionDecoder.newInstance(stream, false);
            if (decoder == null) {
                return null;
            }
            try {
                BitmapFactory.Options options = new BitmapFactory.Options();
                options.inPreferredConfig = Bitmap.Config.ARGB_8888;
                options.inScaled = false;
                Bitmap bitmap = decoder.decodeRegion(sourceRegion, options);
                if (bitmap == null) {
                    return null;
                }
                if (simple) {
                    Bitmap masked = maskSimpleArtwork(bitmap, sourceRegion);
                    bitmap.recycle();
                    bitmap = masked;
                }
                return bitmap;
            } finally {
                decoder.recycle();
            }
        }
    }

    /** Mask only the exterior, preserving the reference's body fill and silver wheel pixels. */
    private static Bitmap maskSimpleArtwork(Bitmap source, Rect sourceRegion) {
        // Outline in the reference's 2048-wide display coordinates. The JPEG is 2412 wide.
        Path silhouette = new Path();
        silhouette.moveTo(217f, 217f);
        silhouette.cubicTo(239f, 215f, 259f, 202f, 280f, 195f);
        silhouette.cubicTo(306f, 180f, 358f, 184f, 385f, 191f);
        silhouette.cubicTo(401f, 197f, 417f, 207f, 429f, 214f);
        silhouette.cubicTo(469f, 217f, 511f, 223f, 534f, 233f);
        silhouette.quadTo(545f, 237f, 548f, 247f);
        silhouette.lineTo(545f, 259f);
        silhouette.quadTo(542f, 264f, 546f, 270f);
        silhouette.quadTo(545f, 276f, 533f, 277f);
        silhouette.lineTo(512f, 278f);
        silhouette.cubicTo(508f, 290f, 500f, 296f, 486f, 296f);
        silhouette.cubicTo(469f, 296f, 459f, 287f, 457f, 279f);
        silhouette.lineTo(307f, 279f);
        silhouette.cubicTo(303f, 290f, 293f, 296f, 278f, 296f);
        silhouette.cubicTo(261f, 296f, 251f, 285f, 249f, 277f);
        silhouette.lineTo(223f, 273f);
        silhouette.quadTo(214f, 270f, 214f, 260f);
        silhouette.lineTo(216f, 251f);
        silhouette.quadTo(213f, 247f, 217f, 237f);
        silhouette.lineTo(219f, 229f);
        silhouette.close();

        Bitmap masked = Bitmap.createBitmap(source.getWidth(), source.getHeight(),
                Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(masked);
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        int save = canvas.save();
        canvas.translate(-sourceRegion.left, -sourceRegion.top);
        canvas.scale(2412f / 2048f, 2412f / 2048f);
        canvas.drawPath(silhouette, paint);
        canvas.restoreToCount(save);
        paint.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.SRC_IN));
        canvas.drawBitmap(source, 0f, 0f, paint);
        return masked;
    }

    public int getArtStrokeColor() {
        return mArtStroke;
    }

    public void setTireState(int wheel, int state) {
        if (wheel >= 0 && wheel < WHEEL_COUNT) mStates[wheel] = state;
    }

    public void setTireStates(int[] states) {
        if (states == null) return;
        System.arraycopy(states, 0, mStates, 0, Math.min(states.length, WHEEL_COUNT));
    }

    public int getTireState(int wheel) {
        return mStates[wheel];
    }

    private void buildPlatformGeometry() {
        for (int i = 0; i < 100; i++) {
            double angle = i * Math.PI / 50d;
            float cos = (float) Math.cos(angle);
            float sin = (float) Math.sin(angle);
            float length = i % 5 == 0 ? 15f : 8f;
            Path ticks = sin >= 0f ? mFrontTicks : mRearTicks;
            ticks.moveTo(250f + cos * 231f, 204f + sin * 55f);
            ticks.lineTo(250f + cos * (231f - length),
                    204f + sin * (55f - length * 0.35f));
        }
        mGauge.addArc(new RectF(48f, 44f, 452f, 280f), 200f, 140f);
        for (int i = 0; i <= 40; i++) {
            double angle = Math.toRadians(200f + i * 3.5f);
            float cos = (float) Math.cos(angle);
            float sin = (float) Math.sin(angle);
            boolean major = i % 10 == 0;
            float length = major ? 14f : 4f;
            Path ticks = major ? mGaugeTicks : mGaugeMinorTicks;
            ticks.moveTo(250f + cos * 190f, 162f + sin * 106f);
            ticks.lineTo(250f + cos * (190f - length),
                    162f + sin * (106f - length));
        }
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        loadArtworkAsync();
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        mScale = Math.min(w / 500f, h / 300f);
        mOffsetX = (w - 500f * mScale) * 0.5f;
        mOffsetY = (h - 300f * mScale) * 0.5f;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        if (mScale <= 0f) return;
        int save = canvas.save();
        canvas.translate(mOffsetX, mOffsetY);
        canvas.scale(mScale, mScale);

        if (mThemeId == CarDeckTheme.THEME_SIMPLE) {
            int shadowSave = canvas.save();
            canvas.translate(250f, 233f);
            canvas.scale(1f, 0.08f);
            canvas.drawCircle(0f, 0f, 180f, mSimpleShadow);
            canvas.restoreToCount(shadowSave);
            mPlatformPaint.setColor(0xFFFFFFFF);
            mPlatformPaint.setShader(mGaugeShader);
            mPlatformPaint.setStrokeWidth(4f);
            canvas.drawPath(mGauge, mPlatformPaint);
            mPlatformPaint.setShader(mGaugeTickShader);
            mPlatformPaint.setStrokeWidth(3f);
            canvas.drawPath(mGaugeTicks, mPlatformPaint);
            mPlatformPaint.setShader(null);
            mPlatformPaint.setStrokeWidth(0.8f);
            mPlatformPaint.setColor(0x3C64808C);
            canvas.drawPath(mGaugeMinorTicks, mPlatformPaint);
        } else {
            int haloSave = canvas.save();
            canvas.translate(250f, 204f);
            canvas.scale(1f, 0.25f);
            canvas.drawCircle(0f, 0f, 230f, mHalo);
            canvas.restoreToCount(haloSave);
            mPlatformPaint.setStrokeWidth(1.3f);
            mPlatformPaint.setColor(0x48000000 | mAccent);
            canvas.drawOval(mPlatform, mPlatformPaint);
            canvas.drawOval(mPlatformInner, mPlatformPaint);
            canvas.drawPath(mRearTicks, mPlatformPaint);
            mPlatformPaint.setColor(0xBF000000 | mAccent);
            canvas.drawPath(mFrontTicks, mPlatformPaint);
        }
        Bitmap artwork = mArtworkCache[mThemeId];
        if (artwork != null) {
            canvas.drawBitmap(artwork, null, mArtworkBounds, mArtworkPaint);
        } else {
            // Detached settings previews also request their artwork when first rendered.
            loadArtworkAsync();
        }
        canvas.restoreToCount(save);
    }
}
