package com.android.systemui.statusbar.phone;

import android.content.Context;
import android.util.AttributeSet;

import com.android.systemui.R;

/**
 * Tile with the standard icon + label body (factory {@code quick_settings_tile_basic.xml}).
 */
public class QuickSettingsBasicTile extends QuickSettingsTileView {
    public QuickSettingsBasicTile(Context context) {
        this(context, null);
    }

    public QuickSettingsBasicTile(Context context, AttributeSet attrs) {
        super(context, attrs);
        setContentView(R.layout.quick_settings_tile_basic);
        int pad = 4;
        setPadding(pad, pad, pad, pad);
    }

    public static QuickSettingsBasicTile create(Context context) {
        QuickSettingsBasicTile tile = new QuickSettingsBasicTile(context);
        tile.setBackgroundResource(R.drawable.qs_tile_background);
        return tile;
    }
}
