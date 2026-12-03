package com.android.systemui.statusbar.policy;

import android.content.Context;
import android.content.res.TypedArray;
import android.util.AttributeSet;
import android.view.MotionEvent;
import android.view.View;

import com.android.systemui.R;

/**
 * Dead zone overlay used by the factory navigation bar: touches landing within
 * {@code minSize} of the bar edge are swallowed so brushing the bar does not trigger a key.
 * Touches past {@code maxSize} are let through. {@code holdTime}/{@code decayTime} in the
 * factory refine the release timing; P2 keeps the binary accept/reject rule and leaves the
 * timing refinement for the tuning pass.
 */
public class DeadZone extends View {
    private final int mMinSize;
    private final int mMaxSize;
    private final int mOrientation;
    private boolean mConsumed;

    public DeadZone(Context context) {
        this(context, null);
    }

    public DeadZone(Context context, AttributeSet attrs) {
        this(context, attrs, 0);
    }

    public DeadZone(Context context, AttributeSet attrs, int defStyle) {
        super(context, attrs, defStyle);
        TypedArray a = context.obtainStyledAttributes(attrs, R.styleable.DeadZone, defStyle, 0);
        mMinSize = a.getDimensionPixelSize(R.styleable.DeadZone_minSize, 0);
        mMaxSize = a.getDimensionPixelSize(R.styleable.DeadZone_maxSize, mMinSize);
        mOrientation = a.getInt(R.styleable.DeadZone_orientation, 0);
        a.recycle();
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            mConsumed = inDeadZone(event);
            return mConsumed;
        }
        if (action == MotionEvent.ACTION_MOVE && mConsumed) {
            return true;
        }
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            boolean was = mConsumed;
            mConsumed = false;
            return was;
        }
        return false;
    }

    private boolean inDeadZone(MotionEvent event) {
        if (mMaxSize <= 0) {
            return false;
        }
        float pos = mOrientation == 0 ? event.getY() : event.getX();
        return pos <= mMaxSize && pos >= 0;
    }
}
