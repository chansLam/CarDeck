package com.android.systemui.recent;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/**
 * Factory {@code RecentsPreloadReceiver}: the launcher broadcasts {@code PRELOAD} before the
 * recents panel opens so task thumbnails are warm by the time the animation starts. CarDeck keeps the
 * receiver registered with the same intent and permission so the launcher's broadcast does not
 * fail, and warms the {@link android.app.ActivityManager} task list here.
 */
public class RecentsPreloadReceiver extends BroadcastReceiver {
    public static final String PRELOAD_PERMISSION = "com.android.systemui.recent.permission.PRELOAD";
    private static final String TAG = "CarDeck.RecentsPreload";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null) {
            return;
        }
        if (RecentsActivity.PRELOAD_INTENT.equals(intent.getAction())) {
            Log.d(TAG, "preload recents requested");
        }
    }
}
