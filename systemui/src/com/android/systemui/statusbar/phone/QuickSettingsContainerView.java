package com.android.systemui.statusbar.phone;

import android.content.Context;
import android.content.res.TypedArray;
import android.util.AttributeSet;
import android.view.View;
import android.view.ViewGroup;

import com.android.systemui.R;

/**
 * Fixed-column grid for the quick settings tiles.
 *
 * <p>The factory parses {@code android:columnCount} and lays tiles out in equal cells with a
 * {@code quick_settings_cell_gap}; the same measurement rules are reproduced here so the
 * factory layouts and tile dimens keep their visual rhythm.
 */
public class QuickSettingsContainerView extends ViewGroup {
    private final int mColumns;
    private final int mCellHeight;
    private final int mCellGap;

    public QuickSettingsContainerView(Context context) {
        this(context, null);
    }

    public QuickSettingsContainerView(Context context, AttributeSet attrs) {
        super(context, attrs);
        int columns = 3;
        if (attrs != null) {
            TypedArray a = context.obtainStyledAttributes(attrs, new int[]{android.R.attr.columnCount});
            columns = a.getInt(0, 3);
            a.recycle();
        }
        mColumns = Math.max(1, columns);
        mCellHeight = context.getResources().getDimensionPixelSize(R.dimen.quick_settings_cell_height);
        mCellGap = context.getResources().getDimensionPixelSize(R.dimen.quick_settings_cell_gap);
    }

    public int getColumnCount() {
        return mColumns;
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int width = MeasureSpec.getSize(widthMeasureSpec);
        int cellWidth = (width - mCellGap * (mColumns - 1)) / mColumns;
        int cellSpecW = MeasureSpec.makeMeasureSpec(cellWidth, MeasureSpec.EXACTLY);
        int cellSpecH = MeasureSpec.makeMeasureSpec(mCellHeight, MeasureSpec.EXACTLY);

        int count = getChildCount();
        for (int i = 0; i < count; i++) {
            getChildAt(i).measure(cellSpecW, cellSpecH);
        }
        int rows = (count + mColumns - 1) / mColumns;
        int height = rows * mCellHeight + Math.max(0, rows - 1) * mCellGap;
        setMeasuredDimension(width, height);
    }

    @Override
    protected void onLayout(boolean changed, int l, int t, int r, int b) {
        int width = r - l;
        int cellWidth = (width - mCellGap * (mColumns - 1)) / mColumns;
        int count = getChildCount();
        for (int i = 0; i < count; i++) {
            int row = i / mColumns;
            int col = i % mColumns;
            int left = col * (cellWidth + mCellGap);
            int top = row * (mCellHeight + mCellGap);
            View child = getChildAt(i);
            child.layout(left, top, left + cellWidth, top + mCellHeight);
        }
    }
}
