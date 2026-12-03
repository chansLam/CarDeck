package com.android.systemui.statusbar.phone;

import android.content.Context;
import android.util.AttributeSet;
import android.widget.ScrollView;

/**
 * Scroll container for the quick settings grid (factory {@code flip_settings.xml} root).
 * The factory makes it fill the viewport so the grid can stretch; P3 keeps that contract.
 */
public class QuickSettingsScrollView extends ScrollView {
    public QuickSettingsScrollView(Context context) {
        this(context, null);
    }

    public QuickSettingsScrollView(Context context, AttributeSet attrs) {
        super(context, attrs);
        setFillViewport(true);
        setVerticalScrollBarEnabled(false);
        setOverScrollMode(OVER_SCROLL_IF_CONTENT_SCROLLS);
    }
}
