package com.android.systemui.launcher.home;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.text.TextUtils;
import android.view.MotionEvent;
import android.view.View;

import com.android.systemui.ui.CarDeckTheme;
import com.android.systemui.ui.GlassSurface;

/**
 * 胶囊标签：文本 13sp 白 + 右侧 6dp 间隔的 6×6dp 下三角（自绘 Path）。
 * 内边距左右 10dp / 上下 5dp，圆角 10dp，填充 {@code 0x33FFFFFF}（按下 {@code 0x4DFFFFFF}），
 * 1dp 描边 {@code 0x22FFFFFF}。宽度过窄时文字省略。
 */
public final class PhoneTagView extends View {

    private static final int FILL = 0x33FFFFFF;
    private static final int FILL_PRESSED = 0x4DFFFFFF;
    private static final int STROKE = 0x22FFFFFF;
    private static final int TEXT = 0xFFFFFFFF;
    private static final int ARROW = 0xB3FFFFFF;

    private final Paint mFill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mStroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final android.text.TextPaint mText =
            new android.text.TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mArrow = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path mPath = new Path();
    private final RectF mRect = new RectF();
    private final float mDensity;

    private String mValue = "";
    private Runnable mOnClick;
    private boolean mShowArrow = true;
    private int mTextColor = TEXT;
    private int mFillColor = FILL;
    private int mFillPressedColor = FILL_PRESSED;
    private boolean mHasCustomTextColor = false;
    private GlassSurface mNormalPill;
    private GlassSurface mPressedPill;
    private CarDeckTheme.Palette mPalette;
    private final Paint.FontMetrics mFontMetrics = new Paint.FontMetrics();
    private boolean mMetricsReady;
    private CharSequence mShown = "";
    private String mShownSource = "";
    private float mShownMax = Float.NaN;
    private float mShownWidth;

    public PhoneTagView(Context context) {
        super(context);
        mDensity = 1f; // 设计基准=物理像素, 不再乘 density
        mFill.setStyle(Paint.Style.FILL);
        mFill.setColor(FILL);
        mStroke.setStyle(Paint.Style.STROKE);
        mStroke.setColor(STROKE);
        mStroke.setStrokeWidth(dp(2));
        mText.setColor(TEXT);
        mText.setTextSize(dp(13));
        mArrow.setStyle(Paint.Style.FILL);
        mArrow.setColor(ARROW);
        setClickable(true);
        applyTheme(CarDeckTheme.current(context));
        setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                if (mOnClick != null) {
                    mOnClick.run();
                }
            }
        });
    }

    public void applyTheme(CarDeckTheme.Palette palette) {
        if (palette == null) return;
        if (mPalette == palette) return;
        mPalette = palette;
        mFillColor = palette.chipFill;
        mFillPressedColor = palette.accentSoft;
        mStroke.setColor(palette.cardStroke);
        mArrow.setColor(palette.textSecondary);
        mNormalPill = GlassSurface.forPillButton(palette, false, 999f, false);
        mPressedPill = GlassSurface.forPillButton(palette, false, 999f, true);
        if (!mHasCustomTextColor) {
            mTextColor = palette.textPrimary;
            mText.setColor(mTextColor);
        }
        invalidate();
    }

    public void setValue(String value) {
        String v = value == null ? "" : value;
        if (v.equals(mValue)) {
            return;
        }
        mValue = v;
        setContentDescription(v);
        requestLayout();
        invalidate();
    }

    public String getValue() {
        return mValue;
    }

    public void setOnTagClick(Runnable r) {
        mOnClick = r;
    }

    /** 只有会就地展开下拉列表的标签才显示右侧倒三角；弹窗/编辑类值不显示。 */
    public void setShowArrow(boolean show) {
        if (mShowArrow == show) {
            return;
        }
        mShowArrow = show;
        requestLayout();
        invalidate();
    }

    /** 只改文字颜色（状态值用绿色/黄色），填充、描边、三角不变。 */
    public void setTextColor(int color) {
        mHasCustomTextColor = true;
        if (mTextColor == color) {
            return;
        }
        mTextColor = color;
        mText.setColor(color);
        invalidate();
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        boolean handled = super.onTouchEvent(event);
        invalidate();
        return handled;
    }

    @Override
    protected void drawableStateChanged() {
        super.drawableStateChanged();
        invalidate();
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        if (!mMetricsReady) {
            mText.getFontMetrics(mFontMetrics);
            mMetricsReady = true;
        }
        float textH = mFontMetrics.descent - mFontMetrics.ascent;
        float arrowPart = mShowArrow ? dp(6) + dp(6) : 0f;
        int desiredW = (int) Math.ceil(dp(10) + mText.measureText(mValue) + arrowPart + dp(10));
        int desiredH = (int) Math.ceil(dp(5) + textH + dp(5));
        setMeasuredDimension(resolveSize(desiredW, widthMeasureSpec),
                resolveSize(desiredH, heightMeasureSpec));
    }

    @Override
    protected void onDraw(Canvas canvas) {
        float w = getWidth();
        float h = getHeight();
        if (w <= 0 || h <= 0) {
            return;
        }
        GlassSurface pill = isPressed() ? mPressedPill : mNormalPill;
        if (pill != null) {
            pill.setBounds(0, 0, Math.round(w), Math.round(h));
            pill.draw(canvas);
        } else {
            float half = mStroke.getStrokeWidth() / 2f;
            mRect.set(half, half, w - half, h - half);
            float r = (h - 2 * half) / 2f;
            mFill.setColor(isPressed() ? mFillPressedColor : mFillColor);
            canvas.drawRoundRect(mRect, r, r, mFill);
            canvas.drawRoundRect(mRect, r, r, mStroke);
        }

        float arrowW = dp(6);
        float gap = dp(6);
        float padL = dp(10);
        float padR = dp(10);
        float maxText = Math.max(0f, w - padL - padR - (mShowArrow ? gap + arrowW : 0f));
        if (!mShownSource.equals(mValue) || mShownMax != maxText) {
            mShown = TextUtils.ellipsize(mValue, mText, maxText, TextUtils.TruncateAt.END);
            mShownSource = mValue;
            mShownMax = maxText;
            mShownWidth = mText.measureText(mShown, 0, mShown.length());
        }
        if (!mMetricsReady) {
            mText.getFontMetrics(mFontMetrics);
            mMetricsReady = true;
        }
        float baseline = h / 2f - (mFontMetrics.ascent + mFontMetrics.descent) / 2f;
        canvas.drawText(mShown, 0, mShown.length(), padL, baseline, mText);

        if (mShowArrow) {
            // 下三角：6dp 宽、约 3.5dp 高，竖直居中，紧跟文本
            float ax = padL + mShownWidth + gap;
            float acy = h / 2f;
            float ah = dp(3.5f);
            mPath.reset();
            mPath.moveTo(ax, acy - ah / 2f);
            mPath.lineTo(ax + arrowW, acy - ah / 2f);
            mPath.lineTo(ax + arrowW / 2f, acy + ah / 2f);
            mPath.close();
            canvas.drawPath(mPath, mArrow);
        }
    }

    private float dp(float v) {
        return v * mDensity;
    }
}
