package com.android.systemui;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.IntentFilter;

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

    /** Cross-process sync of arbitrated media state from :launcher to SystemUI shade controls. */
    public static final String ACTION_MEDIA_STATE_SYNC =
            "com.android.systemui.cardeck.action.MEDIA_STATE_SYNC";
    public static final String ACTION_MEDIA_STATE_REQUEST =
            "com.android.systemui.cardeck.action.MEDIA_STATE_REQUEST";
    public static final String EXTRA_MEDIA_TITLE = "title";
    public static final String EXTRA_MEDIA_ARTIST = "artist";
    public static final String EXTRA_MEDIA_POS = "positionMs";
    public static final String EXTRA_MEDIA_DURATION = "durationMs";
    public static final String EXTRA_MEDIA_PLAYING = "playing";

    /** Cross-process transport control from SystemUI shade media strip to :launcher media card. */
    public static final String ACTION_MEDIA_CONTROL =
            "com.android.systemui.cardeck.action.MEDIA_CONTROL";
    public static final String EXTRA_MEDIA_KEYCODE = "keyCode";

    /** The launcher and shade can run in separate processes of the same application. */
    public static void registerInternalMediaReceiver(Context context, BroadcastReceiver receiver,
            String... actions) {
        registerInternalReceiver(context, receiver, actions);
    }

    /** Only for actions sent by another component of this installation. */
    public static void registerInternalReceiver(Context context, BroadcastReceiver receiver,
            String... actions) {
        IntentFilter filter = new IntentFilter();
        for (String action : actions) filter.addAction(action);
        context.registerReceiver(receiver, filter,
                context.getPackageName() + ".permission.INTERNAL_MEDIA", null);
    }

    private CarDeckActions() {
    }
}
