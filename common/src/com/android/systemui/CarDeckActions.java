package com.android.systemui;

/**
 * Cross-module component names, broadcast actions, and service command extras shared between
 * the base desktop/settings modules and the optional SystemUI module.
 */
public final class CarDeckActions {
    public static final String SYSTEMUI_SERVICE_CLASS = "com.android.systemui.SystemUIService";

    public static final String ACTION_PANEL = "com.android.systemui.cardeck.action.PANEL";
    public static final String EXTRA_PANEL_SHOW = "show";

    public static final String ACTION_RAIL_CHANGED = "com.android.systemui.cardeck.action.RAIL_CHANGED";
    public static final String EXTRA_RAIL_ENABLED = "enabled";

    public static final String ACTION_VOLUME = "com.android.systemui.cardeck.action.VOLUME";
    public static final String EXTRA_VOLUME_DIR = "dir";

    public static final String ACTION_SYSTEMUI_READY =
            "com.android.systemui.cardeck.action.SYSTEMUI_READY";

    private CarDeckActions() {
    }
}
