package com.android.systemui;

import android.app.Activity;
import android.content.Intent;

/**
 * Shortcut/launcher activity that starts the screensaver, copied from the factory
 * {@code Somnambulator}: {@code CREATE_SHORTCUT} returns a dream shortcut, a desk-dock launch
 * starts the dream when docked, any other launch starts it immediately.
 */
public class Somnambulator extends Activity {
    private static final String ACTION_CREATE_SHORTCUT = "android.intent.action.CREATE_SHORTCUT";
    private static final String CATEGORY_DESK_DOCK = "android.intent.category.DESK_DOCK";

    @Override
    public void onStart() {
        super.onStart();
        Intent launchIntent = getIntent();
        String action = launchIntent != null ? launchIntent.getAction() : null;
        if (ACTION_CREATE_SHORTCUT.equals(action)) {
            Intent shortcutIntent = new Intent(this, Somnambulator.class);
            shortcutIntent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
            Intent resultIntent = new Intent();
            resultIntent.putExtra(Intent.EXTRA_SHORTCUT_INTENT, shortcutIntent);
            resultIntent.putExtra(Intent.EXTRA_SHORTCUT_NAME,
                    getString(R.string.start_dreams));
            setResult(RESULT_OK, resultIntent);
        } else if (launchIntent != null && launchIntent.hasCategory(CATEGORY_DESK_DOCK)) {
            startDream("startDreamWhenDockedIfAppropriate");
        } else {
            startDream("startDreamByUserRequest");
        }
        finish();
    }

    /** {@code android.service.dreams.Sandman} is hidden; the factory calls it as a system app. */
    private void startDream(String method) {
        try {
            Class<?> sandman = Class.forName("android.service.dreams.Sandman");
            sandman.getMethod(method, android.content.Context.class).invoke(null, this);
        } catch (Throwable t) {
            android.util.Log.w("Somnambulator", method + " failed: " + t);
        }
    }
}
