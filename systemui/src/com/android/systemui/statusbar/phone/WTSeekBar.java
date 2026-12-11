package com.android.systemui.statusbar.phone;

import android.content.Context;
import android.content.res.TypedArray;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.Rect;
import android.graphics.RectF;
import android.util.AttributeSet;
import android.view.MotionEvent;
import android.widget.SeekBar;

import com.android.systemui.R;
import com.android.systemui.ui.CarDeckTheme;

/**
 * SeekBar with a floating progress bubble, used by the factory brightness and volume strips.
 *
 * <p>Rewrites {@code WTSeekBar}: the bubble is drawn only while the user drags
 * ({@link #setMoveStatus(boolean)}), it is positioned over the current progress and shows the
 * raw progress value. {@code textSize / textColor / textBackground / textOrientation} come from
 * the {@code WTSeekBar} styleable.
 */
public class WTSeekBar extends SeekBar {
    private static final int ORIENTATION_TOP = 1;
    private static final int ORIENTATION_BOTTOM = 2;
    private static final float BUBBLE_WIDTH = 45f;
    private static final float BUBBLE_HEIGHT = 36f;

    private final Paint mPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mBubblePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mBubbleStrokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mTickPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mTrackFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mEndGlowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint.FontMetrics mFontMetrics = new Paint.FontMetrics();
    private final RectF mBubbleRect = new RectF();
    private final RectF mBubbleStrokeRect = new RectF();
    private final RectF mFillRect = new RectF();
    private final int[] mGlowColors = new int[3];
    private final int[] mBubbleFillColors = new int[3];
    private final int[] mBubbleStrokeColors = new int[3];
    private static final float[] GRADIENT_STOPS = {0f, 0.5f, 1f};
    private int mAccentColor = 0xFF4A86B9;
    private int mAccentBright = 0xFF76A4CA;
    private int mGlassTint;
    private int mCardStroke;
    private int mThemeTextPrimary;
    private boolean mThemeApplied;
    private boolean mShadersDirty = true;
    private float mLastTrackW = -1f;
    private float mBgWidth = BUBBLE_WIDTH;
    private float mBgHeight = BUBBLE_HEIGHT;
    private float mTextSize;
    private int mTextColor = -1;
    private int mTextOrientation = ORIENTATION_TOP;
    private int mLastProgress = Integer.MIN_VALUE;
    private String mText = "";
    private float mTextWidth;
    private float mTextBaseLineY;
    private boolean mMoving;
    private boolean mSeekEnabled = true;
    private final Runnable mHideBubbleRunnable = new Runnable() {
        @Override
        public void run() {
            setMoveStatus(false);
        }
    };

    public WTSeekBar(Context context) {
        this(context, null);
    }

    public WTSeekBar(Context context, AttributeSet attrs) {
        this(context, attrs, 0);
    }

    public WTSeekBar(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        TypedArray a = context.obtainStyledAttributes(attrs, R.styleable.WTSeekBar, defStyleAttr, 0);
        mTextSize = a.getDimension(R.styleable.WTSeekBar_textSize, 15f);
        mTextColor = a.getColor(R.styleable.WTSeekBar_textColor, -1);
        int backgroundColor = a.getColor(R.styleable.WTSeekBar_textBackground, 0xFF5F5F59);
        mTextOrientation = a.getInt(R.styleable.WTSeekBar_textOrientation, ORIENTATION_TOP);
        a.recycle();

        mBubblePaint.setStyle(Paint.Style.FILL);
        mBubblePaint.setColor(0x2E000000);
        mBubbleStrokePaint.setStyle(Paint.Style.STROKE);
        mBubbleStrokePaint.setStrokeWidth(2.0f);
        mBubbleStrokePaint.setColor(0x8C4A86B9);
        mTickPaint.setStyle(Paint.Style.STROKE);
        mTickPaint.setStrokeWidth(1.2f);
        mTickPaint.setColor(0x45FFFFFF);
        mTrackFillPaint.setStyle(Paint.Style.FILL);
        mEndGlowPaint.setStyle(Paint.Style.FILL);

        mPaint.setColor(mTextColor);
        mPaint.setTextSize(mTextSize);
        mPaint.getFontMetrics(mFontMetrics);
        mTextBaseLineY = (mBgHeight / 2f) - mFontMetrics.descent
                + ((mFontMetrics.descent - mFontMetrics.ascent) / 2f);
        applyTheme(CarDeckTheme.current(context));

        int halfBubble = (int) Math.ceil(mBgWidth) / 2;
        // Keep vertical padding symmetric and modest so the 8 px track + thumb stay vertically
        // centered inside 88 px control pills instead of getting pushed to the bottom edge.
        int vPad = 14;
        setPadding(halfBubble, vPad, halfBubble, vPad);
    }

    /** Re-tints the floating progress bubble and gradient track/ticks to the active HUD palette. */
    public void applyTheme(CarDeckTheme.Palette palette) {
        if (palette == null) {
            return;
        }
        if (mThemeApplied
                && mAccentColor == palette.accent
                && mAccentBright == palette.accentBright
                && mGlassTint == palette.glassTint
                && mCardStroke == palette.cardStroke
                && mThemeTextPrimary == palette.textPrimary) {
            return;
        }
        mThemeApplied = true;
        mAccentColor = palette.accent;
        mAccentBright = palette.accentBright;
        mGlassTint = palette.glassTint;
        mCardStroke = palette.cardStroke;
        mThemeTextPrimary = palette.textPrimary;
        mBubblePaint.setColor(palette.glassTint);
        mBubbleStrokePaint.setColor(palette.cardStroke);
        mPaint.setColor(palette.textPrimary);
        mShadersDirty = true;
        invalidate();
    }

    @Override
    public void setProgressDrawable(android.graphics.drawable.Drawable d) {
        super.setProgressDrawable(d);
        if (getWidth() > 0 && getHeight() > 0) {
            centerTrackBounds(getWidth(), getHeight());
        }
        mShadersDirty = true;
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        centerTrackBounds(w, h);
        mShadersDirty = true;
    }

    private void ensureHudShaders(Rect trackBounds) {
        int tw = trackBounds != null ? trackBounds.width() : 0;
        if (!mShadersDirty && Math.abs(tw - mLastTrackW) < 0.5f && mTrackFillPaint.getShader() != null) {
            return;
        }
        mLastTrackW = tw;
        float span = Math.max(1f, tw);
        mTrackFillPaint.setShader(new android.graphics.LinearGradient(
                0f, 0f, span, 0f, mAccentColor, mAccentBright, android.graphics.Shader.TileMode.CLAMP));

        int br = android.graphics.Color.red(mAccentBright);
        int bg = android.graphics.Color.green(mAccentBright);
        int bb = android.graphics.Color.blue(mAccentBright);
        int ar = android.graphics.Color.red(mAccentColor);
        int ag = android.graphics.Color.green(mAccentColor);
        int ab = android.graphics.Color.blue(mAccentColor);

        mGlowColors[0] = android.graphics.Color.argb(0x70, br, bg, bb);
        mGlowColors[1] = android.graphics.Color.argb(0x28, br, bg, bb);
        mGlowColors[2] = android.graphics.Color.argb(0x00, br, bg, bb);
        mEndGlowPaint.setShader(new android.graphics.RadialGradient(
                0f, 0f, 8f, mGlowColors, GRADIENT_STOPS, android.graphics.Shader.TileMode.CLAMP));

        mBubbleFillColors[0] = 0x29FFFFFF;
        mBubbleFillColors[1] = 0x1A000000;
        mBubbleFillColors[2] = android.graphics.Color.argb(0x42, (int) (ar * 0.19f), (int) (ag * 0.19f), (int) (ab * 0.19f));
        mBubblePaint.setShader(new android.graphics.LinearGradient(
                0f, 0f, 0f, mBgHeight, mBubbleFillColors, GRADIENT_STOPS, android.graphics.Shader.TileMode.CLAMP));

        mBubbleStrokeColors[0] = android.graphics.Color.argb(0x99, br, bg, bb);
        mBubbleStrokeColors[1] = android.graphics.Color.argb(0x59, ar, ag, ab);
        mBubbleStrokeColors[2] = android.graphics.Color.argb(0x2E, ar, ag, ab);
        mBubbleStrokePaint.setShader(new android.graphics.LinearGradient(
                0f, 0f, 0f, mBgHeight, mBubbleStrokeColors, GRADIENT_STOPS, android.graphics.Shader.TileMode.CLAMP));

        mShadersDirty = false;
    }

    private void centerTrackBounds(int w, int h) {
        android.graphics.drawable.Drawable d = getProgressDrawable();
        if (d == null) {
            return;
        }
        int contentH = Math.max(8, h - getPaddingTop() - getPaddingBottom());
        int trackH = Math.min(8, contentH);
        int top = (contentH - trackH) / 2;
        int trackW = Math.max(0, w - getPaddingLeft() - getPaddingRight());
        d.setBounds(0, top, trackW, top + trackH);
    }

    @Override
    protected synchronized void onDraw(Canvas canvas) {
        if (getWidth() > 0 && getHeight() > 0) {
            android.graphics.drawable.Drawable pd = getProgressDrawable();
            if (pd != null) {
                Rect b = pd.getBounds();
                int expectedW = Math.max(0, getWidth() - getPaddingLeft() - getPaddingRight());
                if (b.left != 0 || b.width() != expectedW || b.height() <= 0) {
                    centerTrackBounds(getWidth(), getHeight());
                }
            }
        }
        super.onDraw(canvas);

        android.graphics.drawable.Drawable pd = getProgressDrawable();
        if (pd != null) {
            Rect tb = pd.getBounds();
            if (tb.width() > 0 && tb.height() > 0) {
                ensureHudShaders(tb);
                float frac = getMax() > 0 ? (float) getProgress() / (float) getMax() : 0f;
                float fillW = tb.width() * frac;
                int padL = getPaddingLeft();
                int padT = getPaddingTop();
                float trackTop = padT + tb.top;
                float trackBot = padT + tb.bottom;
                float trackCy = (trackTop + trackBot) * 0.5f;
                float radius = tb.height() * 0.5f;

                // Accent gradient filled track + 8 px radial end glow (inside bounds)
                if (fillW > 1f) {
                    canvas.save();
                    canvas.translate(padL, trackTop);
                    mFillRect.set(0f, 0f, fillW, tb.height());
                    canvas.drawRoundRect(mFillRect, radius, radius, mTrackFillPaint);
                    canvas.restore();

                    float tipX = padL + fillW;
                    float maxGlowR = Math.min(8f, Math.min(trackCy, getHeight() - trackCy));
                    if (maxGlowR > 2f) {
                        canvas.save();
                        canvas.translate(tipX, trackCy);
                        canvas.drawCircle(0f, 0f, maxGlowR, mEndGlowPaint);
                        canvas.restore();
                    }
                }

                // 0..10 short tick marks along bottom of track (#8)
                float tickTop = trackBot + 3f;
                float tickBot = Math.min(getHeight() - 1f, tickTop + 4f);
                if (tickBot > tickTop) {
                    for (int i = 0; i <= 10; i++) {
                        float tx = padL + (tb.width() * i) / 10f;
                        mTickPaint.setColor(tx <= padL + fillW + 0.5f ? mAccentBright : 0x45FFFFFF);
                        canvas.drawLine(tx, tickTop, tx, tickBot, mTickPaint);
                    }
                }
            }
        }

        if (!mMoving) {
            return;
        }
        int progress = getProgress();
        if (progress != mLastProgress) {
            mLastProgress = progress;
            mText = String.valueOf(progress);
            mTextWidth = mPaint.measureText(mText);
        }

        if (pd == null) {
            return;
        }
        Rect bgRect = pd.getBounds();
        float bgX = (bgRect.width() * progress) / Math.max(1, getMax());
        float bgY = mTextOrientation == ORIENTATION_BOTTOM ? mBgHeight + 10f : 0f;
        float textX = bgX + (mBgWidth - mTextWidth) / 2f;
        float textY = mTextBaseLineY + bgY + (float) ((0.16d * mBgHeight) / 2d) - 2f;
        canvas.save();
        canvas.translate(bgX, bgY);
        mBubbleRect.set(0f, 0f, mBgWidth, mBgHeight);
        canvas.drawRoundRect(mBubbleRect, 10f, 10f, mBubblePaint);
        mBubbleStrokeRect.set(1f, 1f, mBgWidth - 1f, mBgHeight - 1f);
        canvas.drawRoundRect(mBubbleStrokeRect, 9f, 9f, mBubbleStrokePaint);
        canvas.restore();
        canvas.drawText(mText, textX, textY, mPaint);
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (!mSeekEnabled) {
            return false;
        }
        int action = event.getAction();
        if (action == MotionEvent.ACTION_DOWN) {
            removeCallbacks(mHideBubbleRunnable);
            setMoveStatus(true);
        } else if (action == MotionEvent.ACTION_UP
                || action == MotionEvent.ACTION_CANCEL) {
            removeCallbacks(mHideBubbleRunnable);
            postDelayed(mHideBubbleRunnable, 600);
        }
        invalidate();
        return super.onTouchEvent(event);
    }

    @Override
    protected void onDetachedFromWindow() {
        removeCallbacks(mHideBubbleRunnable);
        super.onDetachedFromWindow();
    }

    public void setMoveStatus(boolean moving) {
        mMoving = moving;
        invalidate();
    }

    public boolean getMoveStatus() {
        return mMoving;
    }

    public void setSeekBarEnable(boolean enabled) {
        mSeekEnabled = enabled;
    }
}
