package com.android.systemui.statusbar.policy;

import android.content.Context;
import android.content.res.TypedArray;
import android.util.AttributeSet;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import com.android.systemui.R;

/**
 * Vertical stack of notification rows, declared with {@code systemui:rowHeight}.
 *
 * <p>Used by {@code layout/notification_usb_state.xml} and by the expanded panel. The factory
 * class also owns drag-to-dismiss and expansion state; P3 provides the layout contract
 * (row height, add/remove, measurement) that the rows themselves rely on.
 */
public class NotificationRowLayout extends FrameLayout {
    private int mRowHeight;

    public NotificationRowLayout(Context context) {
        this(context, null);
    }

    public NotificationRowLayout(Context context, AttributeSet attrs) {
        this(context, attrs, 0);
    }

    public NotificationRowLayout(Context context, AttributeSet attrs, int defStyle) {
        super(context, attrs, defStyle);
        TypedArray a = context.obtainStyledAttributes(attrs, R.styleable.NotificationRowLayout,
                defStyle, 0);
        mRowHeight = a.getDimensionPixelSize(R.styleable.NotificationRowLayout_rowHeight, 0);
        a.recycle();
    }

    public int getRowHeight() {
        return mRowHeight;
    }

    public void setRowHeight(int rowHeight) {
        mRowHeight = rowHeight;
        requestLayout();
    }

    @Override
    public void addView(View child, int index, android.view.ViewGroup.LayoutParams params) {
        if (params != null && mRowHeight > 0) {
            params.height = mRowHeight;
        }
        super.addView(child, index, params);
    }

    /** Removes every row; the factory keeps a row pool, P3 keeps it simple. */
    public void removeAllRows() {
        removeAllViews();
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int widthMode = MeasureSpec.getMode(widthMeasureSpec);
        int widthSize = MeasureSpec.getSize(widthMeasureSpec);
        int heightMode = MeasureSpec.getMode(heightMeasureSpec);
        int heightSize = MeasureSpec.getSize(heightMeasureSpec);
        int padX = getPaddingLeft() + getPaddingRight();
        int padY = getPaddingTop() + getPaddingBottom();
        int innerWidth = widthMode == MeasureSpec.UNSPECIFIED
                ? 0 : Math.max(0, widthSize - padX);

        int totalHeight = padY;
        int maxChildWidth = 0;
        int count = getChildCount();
        for (int i = 0; i < count; i++) {
            View child = getChildAt(i);
            if (child.getVisibility() == GONE) continue;
            ViewGroup.LayoutParams lp = child.getLayoutParams();
            int ml = 0;
            int mt = 0;
            int mr = 0;
            int mb = 0;
            if (lp instanceof ViewGroup.MarginLayoutParams) {
                ViewGroup.MarginLayoutParams mlp = (ViewGroup.MarginLayoutParams) lp;
                ml = mlp.leftMargin;
                mt = mlp.topMargin;
                mr = mlp.rightMargin;
                mb = mlp.bottomMargin;
            }
            int childWidth = Math.max(0, innerWidth - ml - mr);
            int childWidthSpec = widthMode == MeasureSpec.UNSPECIFIED
                    ? MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
                    : MeasureSpec.makeMeasureSpec(childWidth, MeasureSpec.EXACTLY);
            int row = mRowHeight > 0 ? mRowHeight
                    : (lp != null && lp.height > 0 ? lp.height : 0);
            int childHeightSpec = row > 0
                    ? MeasureSpec.makeMeasureSpec(row, MeasureSpec.EXACTLY)
                    : MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED);
            child.measure(childWidthSpec, childHeightSpec);
            maxChildWidth = Math.max(maxChildWidth, child.getMeasuredWidth() + ml + mr);
            totalHeight += mt + child.getMeasuredHeight() + mb;
        }

        int measuredWidth;
        if (widthMode == MeasureSpec.EXACTLY) {
            measuredWidth = widthSize;
        } else if (widthMode == MeasureSpec.AT_MOST) {
            measuredWidth = Math.min(widthSize, maxChildWidth + padX);
        } else {
            measuredWidth = maxChildWidth + padX;
        }
        int measuredHeight;
        if (heightMode == MeasureSpec.EXACTLY) {
            measuredHeight = heightSize;
        } else if (heightMode == MeasureSpec.AT_MOST) {
            measuredHeight = Math.min(heightSize, totalHeight);
        } else {
            measuredHeight = totalHeight;
        }
        setMeasuredDimension(measuredWidth, measuredHeight);
    }

    @Override
    protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
        int x = getPaddingLeft();
        int y = getPaddingTop();
        int parentRight = right - left - getPaddingRight();
        int count = getChildCount();
        for (int i = 0; i < count; i++) {
            View child = getChildAt(i);
            if (child.getVisibility() == GONE) continue;
            ViewGroup.LayoutParams lp = child.getLayoutParams();
            int ml = 0;
            int mt = 0;
            int mr = 0;
            int mb = 0;
            if (lp instanceof ViewGroup.MarginLayoutParams) {
                ViewGroup.MarginLayoutParams mlp = (ViewGroup.MarginLayoutParams) lp;
                ml = mlp.leftMargin;
                mt = mlp.topMargin;
                mr = mlp.rightMargin;
                mb = mlp.bottomMargin;
            }
            int childLeft = x + ml;
            int childTop = y + mt;
            int childRight = lp != null && lp.width == ViewGroup.LayoutParams.MATCH_PARENT
                    ? parentRight - mr
                    : childLeft + child.getMeasuredWidth();
            int childBottom = childTop + child.getMeasuredHeight();
            child.layout(childLeft, childTop, childRight, childBottom);
            y = childBottom + mb;
        }
    }
}
