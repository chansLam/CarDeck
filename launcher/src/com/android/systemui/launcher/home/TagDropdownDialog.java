package com.android.systemui.launcher.home;

import android.content.Context;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

/**
 * 标签下拉弹窗：宽 360dp，高度自适应（最多 8 项可见，超出滚动），项高 48dp、文字 14sp；
 * 当前项底色 {@code 0x1A6B9DFF} + 文字 {@code 0xFF6B9DFF}。点击回调 {@code (value, label)} 并关闭。
 */
public final class TagDropdownDialog extends RoundPanelDialog {

    public interface OnPick {
        void onPick(Object value, String label);
    }

    private static final int MAX_VISIBLE = 8;
    private static final int SELECTED_FILL = 0x1A6B9DFF;
    private static final int PRESSED_FILL = 0x14FFFFFF;

    private final List<Object> mValues = new ArrayList<Object>();
    private final List<String> mLabels = new ArrayList<String>();

    /**
     * @param values  选项值（与 labels 一一对应）
     * @param current 当前值（用 equals 比较高亮）
     */
    public TagDropdownDialog(Context context, String title, List<?> values, List<String> labels,
            Object current, final OnPick onPick) {
        super(context);
        if (values != null) {
            mValues.addAll(values);
        }
        if (labels != null) {
            mLabels.addAll(labels);
        }
        LinearLayout root = panelRoot(context);
        root.addView(header(context, title, "关闭", 13, mPalette.textSecondary, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dismiss();
            }
        }));
        root.addView(divider(context));

        LinearLayout list = new LinearLayout(context);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setPadding(dp(8), dp(6), dp(8), dp(10));
        int n = Math.min(mValues.size(), mLabels.size());
        for (int i = 0; i < n; i++) {
            final Object value = mValues.get(i);
            final String label = mLabels.get(i);
            boolean selected = value != null && value.equals(current);
            TextView item = text(context, label, 14,
                    selected ? com.android.systemui.ui.CarDeckTheme.activeAccent(mPalette) : mPalette.textPrimary);
            item.setEllipsize(TextUtils.TruncateAt.END);
            item.setGravity(Gravity.CENTER_VERTICAL);
            item.setPadding(dp(16), 0, dp(16), 0);
            item.setBackgroundDrawable(itemBackground(selected));
            item.setClickable(true);
            item.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    dismiss();
                    if (onPick != null) {
                        onPick.onPick(value, label);
                    }
                }
            });
            list.addView(item, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(48)));
        }

        ScrollView scroll = new ScrollView(context);
        scroll.setVerticalFadingEdgeEnabled(false);
        scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        scroll.addView(list, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        int visible = Math.min(MAX_VISIBLE, Math.max(1, n));
        int height = n > MAX_VISIBLE ? dp(visible * 48 + 16)
                : ViewGroup.LayoutParams.WRAP_CONTENT;
        root.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, height));

        install(root, 360);
        // 选中项滚到可见处
        final int selectedIndex = mValues.indexOf(current);
        if (selectedIndex > 0 && n > MAX_VISIBLE) {
            final ScrollView s = scroll;
            s.post(new Runnable() {
                @Override
                public void run() {
                    s.scrollTo(0, Math.max(0, dp(selectedIndex * 48 - 96)));
                }
            });
        }
    }

    private StateListDrawable itemBackground(boolean selected) {
        StateListDrawable states = new StateListDrawable();
        states.addState(new int[]{android.R.attr.state_pressed},
                com.android.systemui.ui.GlassSurface.forTile(mPalette, selected, true, dp(16)));
        if (selected) {
            states.addState(new int[]{},
                    com.android.systemui.ui.GlassSurface.forTile(mPalette, true, false, dp(16)));
        } else {
            states.addState(new int[]{}, new ColorDrawable(0x00000000));
        }
        return states;
    }
}
