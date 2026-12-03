package com.android.systemui.statusbar;

import android.content.Context;
import android.util.AttributeSet;
import android.view.ViewGroup;
import android.widget.FrameLayout;

/**
 * Row container behind {@code status_bar_wt_notification_row.xml}; owns the collapsed row
 * height and the expand/collapse transition used by {@link com.android.systemui.statusbar.policy.NotificationRowLayout}.
 */
public class ExpandableNotificationRow extends FrameLayout {
    private boolean mExpandable;
    private int mRowHeight;
    private boolean mUserExpanded;
    private boolean mUserLocked;

    public ExpandableNotificationRow(Context context, AttributeSet attrs) {
        super(context, attrs);
    }

    public int getRowHeight() {
        return mRowHeight;
    }

    public void setRowHeight(int rowHeight) {
        mRowHeight = rowHeight;
    }

    public boolean isExpandable() {
        return mExpandable;
    }

    public void setExpandable(boolean expandable) {
        mExpandable = expandable;
    }

    public boolean isUserExpanded() {
        return mUserExpanded;
    }

    public void setUserExpanded(boolean userExpanded) {
        mUserExpanded = userExpanded;
    }

    public boolean isUserLocked() {
        return mUserLocked;
    }

    public void setUserLocked(boolean userLocked) {
        mUserLocked = userLocked;
    }

    public void setExpanded(boolean expand) {
        ViewGroup.LayoutParams lp = getLayoutParams();
        if (lp == null) {
            return;
        }
        lp.height = (expand && mExpandable) ? ViewGroup.LayoutParams.WRAP_CONTENT : mRowHeight;
        setLayoutParams(lp);
    }
}
