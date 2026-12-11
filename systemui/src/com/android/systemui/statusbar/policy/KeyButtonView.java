package com.android.systemui.statusbar.policy;

import android.animation.ValueAnimator;
import android.content.Context;
import android.content.res.TypedArray;
import android.graphics.Canvas;
import android.graphics.drawable.Drawable;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.AttributeSet;
import android.util.Log;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.ViewConfiguration;
import android.widget.ImageView;

import com.android.systemui.R;
import com.android.systemui.bridge.InputBridge;

/**
 * Navigation bar key. Rewrites the factory behaviour:
 * <ul>
 *   <li>quiescent alpha 0.7 and a glow drawable scaled to the key height</li>
 *   <li>EDGE_DOWN injects a real {@link KeyEvent} through {@code InputManager}</li>
 *   <li>a hold longer than the long-press timeout injects the key again with
 *       {@link KeyEvent#FLAG_LONG_PRESS}</li>
 * </ul>
 */
public class KeyButtonView extends ImageView {
    private static final String TAG = "CarDeck.KeyButtonView";
    private static final float DEFAULT_QUIESCENT_ALPHA = 0.7f;
    private static final float GLOW_MAX_SCALE_FACTOR = 1.8f;

    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private final int mTouchSlop;

    private int mCode;
    private boolean mSupportsLongpress = true;
    private Drawable mGlowBG;
    private int mGlowWidth;
    private int mGlowHeight;
    private float mDrawingAlpha = 1f;
    private float mQuiescentAlpha = DEFAULT_QUIESCENT_ALPHA;
    private float mGlowAlpha;
    private float mGlowScale = 1f;
    private long mDownTime;
    private boolean mHadLongPress;

    private ValueAnimator mGlowAnimator;
    private ValueAnimator mGlowScaleAnimator;

    private final Runnable mCheckLongPress = new Runnable() {
        @Override
        public void run() {
            if (!isPressed() || mCode == 0) {
                return;
            }
            mHadLongPress = true;
            sendEvent(KeyEvent.ACTION_DOWN, KeyEvent.FLAG_LONG_PRESS);
            sendAccessibilityEvent(android.view.accessibility.AccessibilityEvent.TYPE_VIEW_LONG_CLICKED);
        }
    };

    public KeyButtonView(Context context) {
        this(context, null);
    }

    public KeyButtonView(Context context, AttributeSet attrs) {
        this(context, attrs, 0);
    }

    public KeyButtonView(Context context, AttributeSet attrs, int defStyle) {
        super(context, attrs, defStyle);
        TypedArray a = context.obtainStyledAttributes(attrs, R.styleable.KeyButtonView, defStyle, 0);
        mCode = a.getInteger(R.styleable.KeyButtonView_keyCode, 0);
        mSupportsLongpress = a.getBoolean(R.styleable.KeyButtonView_keyRepeat, false);
        // keyRepeat in the factory means "send repeat events"; the long-press flag remains on
        // for every coded key, matching NavigationBarView's usage.
        mSupportsLongpress = true;
        mGlowBG = a.getDrawable(R.styleable.KeyButtonView_glowBackground);
        a.recycle();

        if (mGlowBG != null) {
            mGlowWidth = mGlowBG.getIntrinsicWidth();
            mGlowHeight = mGlowBG.getIntrinsicHeight();
        }
        setClickable(true);
        setDrawingAlpha(mQuiescentAlpha);
        mTouchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        if (mGlowBG != null && mGlowHeight > 0) {
            int w = getWidth();
            int h = getHeight();
            float aspect = (float) mGlowWidth / mGlowHeight;
            int drawW = (int) (h * aspect);
            int margin = (drawW - w) / 2;
            canvas.save();
            canvas.scale(mGlowScale, mGlowScale, w * 0.5f, h * 0.5f);
            mGlowBG.setBounds(-margin, 0, drawW - margin, h);
            mGlowBG.setAlpha((int) (mDrawingAlpha * mGlowAlpha * 255f));
            mGlowBG.draw(canvas);
            canvas.restore();
        }
        super.onDraw(canvas);
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        final int action = event.getAction();
        if (action == MotionEvent.ACTION_DOWN) {
            Log.d(TAG, "down code=" + mCode);
            mDownTime = SystemClock.uptimeMillis();
            mHadLongPress = false;
            setPressed(true);
            setGlow(1f, true);
            sendEvent(KeyEvent.ACTION_DOWN, 0);
            mHandler.postDelayed(mCheckLongPress, ViewConfiguration.getLongPressTimeout());
            return true;
        }
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            mHandler.removeCallbacks(mCheckLongPress);
            setPressed(false);
            setGlow(0f, true);
            if (!mHadLongPress) {
                sendEvent(KeyEvent.ACTION_UP, 0);
                if (action == MotionEvent.ACTION_UP) {
                    performClick();
                }
            } else {
                sendEvent(KeyEvent.ACTION_UP, 0);
            }
            return true;
        }
        return super.onTouchEvent(event);
    }

    @Override
    protected void onDetachedFromWindow() {
        mHandler.removeCallbacks(mCheckLongPress);
        if (mGlowAnimator != null) {
            mGlowAnimator.cancel();
            mGlowAnimator = null;
        }
        if (mGlowScaleAnimator != null) {
            mGlowScaleAnimator.cancel();
            mGlowScaleAnimator = null;
        }
        super.onDetachedFromWindow();
    }

    @Override
    public boolean performClick() {
        return super.performClick();
    }

    public void setQuiescentAlpha(float alpha, boolean animate) {
        float clamped = Math.min(Math.max(alpha, 0f), 1f);
        if (clamped == mQuiescentAlpha && clamped == mDrawingAlpha) {
            return;
        }
        mQuiescentAlpha = clamped;
        if (animate) {
            animateDrawingAlpha(clamped, 100);
        } else {
            setDrawingAlpha(clamped);
        }
    }

    public void setGlow(float alpha, boolean animate) {
        mGlowAlpha = alpha;
        if (animate) {
            animateDrawingAlpha(alpha == 0f ? mQuiescentAlpha : 1f, 150);
            animateGlowScale(alpha == 0f ? 1f : GLOW_MAX_SCALE_FACTOR);
        } else {
            mGlowScale = alpha == 0f ? 1f : GLOW_MAX_SCALE_FACTOR;
            invalidate();
        }
    }

    private void setDrawingAlpha(float alpha) {
        mDrawingAlpha = alpha;
        if (mGlowBG != null) {
            mGlowBG.setAlpha((int) (mDrawingAlpha * mGlowAlpha * 255f));
        }
        invalidate();
    }

    private void animateDrawingAlpha(float target, long duration) {
        if (mGlowAnimator != null) {
            mGlowAnimator.cancel();
        }
        mGlowAnimator = ValueAnimator.ofFloat(mDrawingAlpha, target);
        mGlowAnimator.setDuration(duration);
        mGlowAnimator.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override
            public void onAnimationUpdate(ValueAnimator animation) {
                setDrawingAlpha((Float) animation.getAnimatedValue());
            }
        });
        mGlowAnimator.start();
    }

    private void animateGlowScale(float target) {
        if (mGlowScaleAnimator != null) {
            mGlowScaleAnimator.cancel();
        }
        mGlowScaleAnimator = ValueAnimator.ofFloat(mGlowScale, target);
        mGlowScaleAnimator.setDuration(150);
        mGlowScaleAnimator.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override
            public void onAnimationUpdate(ValueAnimator animation) {
                mGlowScale = (Float) animation.getAnimatedValue();
                invalidate();
            }
        });
        mGlowScaleAnimator.start();
    }

    void sendEvent(int action, int flags) {
        sendEvent(action, flags, SystemClock.uptimeMillis());
    }

    void sendEvent(int action, int flags, long when) {
        if (mCode == 0) {
            return;
        }
        boolean ok = InputBridge.injectKeyEvent(action, mCode, 0, when, flags);
        if (!ok) {
            android.util.Log.w(TAG, "inject code=" + mCode + " action=" + action + " failed");
        }
    }
}


