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

    /** Sent when {@code cardeck_media_app} changed so the desktop media card re-binds at once. */
    public static final String ACTION_MEDIA_APP_CHANGED =
            "com.android.systemui.cardeck.action.MEDIA_APP_CHANGED";
    /** Package carried by {@link #ACTION_MEDIA_APP_CHANGED}; empty means "follow the system". */
    public static final String EXTRA_MEDIA_APP = "mediaApp";

    /** Sent when the nav card source / provider preference changed so the card re-routes at once. */
    public static final String ACTION_NAV_SOURCE_CHANGED =
            "com.android.systemui.cardeck.action.NAV_SOURCE_CHANGED";

    private CarDeckActions() {
    }
}
