package com.android.systemui.car;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.util.Log;
import android.widget.Toast;

/**
 * The one place that opens a head-unit app: explicit component when known, otherwise the
 * package's launcher activity, and a factory-style toast when the app is missing. The desktop
 * and the SystemUI rail both go through here.
 */
public final class CarAppLauncher {

    private static final String TAG = "CarDeck.CarLaunch";

    private CarAppLauncher() {
    }

    public static boolean launch(Context context, CarApp app) {
        return launch(context, app, null);
    }

    public static boolean launch(Context context, CarApp app, String launchSource) {
        if (app == null) {
            return false;
        }
        return launch(context, app.pkg, app.cls, app.label, launchSource);
    }

    public static boolean launch(Context context, String pkg, String cls, String label,
            String launchSource) {
        Intent intent = resolve(context, pkg, cls, launchSource);
        if (intent == null) {
            toastMissing(context, label);
            return false;
        }
        try {
            context.startActivity(intent);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "launch " + pkg + " failed: " + t);
            toastMissing(context, label);
            return false;
        }
    }

    /** Builds the intent without starting anything; {@code null} when the target is missing. */
    public static Intent resolve(Context context, String pkg, String cls, String launchSource) {
        Intent intent = null;
        if (cls != null) {
            intent = new Intent(Intent.ACTION_MAIN);
            intent.setComponent(new ComponentName(pkg, cls));
        } else {
            PackageManager pm = context.getPackageManager();
            intent = pm.getLaunchIntentForPackage(pkg);
            if (intent == null) {
                intent = new Intent(Intent.ACTION_MAIN).setPackage(pkg);
            }
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
        if (launchSource != null) {
            intent.putExtra("fromNavigationbar", "true");
            intent.putExtra("launchSource", launchSource);
        }
        if (!isResolvable(context, intent)) {
            return null;
        }
        return intent;
    }

    /** Factory home button: the launcherWT activity, falling back to the platform HOME intent. */
    public static boolean launchHome(Context context) {
        Intent intent = new Intent(Intent.ACTION_MAIN);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        intent.putExtra("launchSource", "sys_naiv");
        intent.setComponent(new ComponentName(
                CarPackages.LAUNCHER_WT, CarPackages.LAUNCHER_WT_ACTIVITY));
        if (isResolvable(context, intent)) {
            try {
                context.startActivity(intent);
                return true;
            } catch (Throwable t) {
                Log.w(TAG, "launchHome(launcherWT) failed: " + t);
            }
        }
        Intent home = new Intent(Intent.ACTION_MAIN);
        home.addCategory(Intent.CATEGORY_HOME);
        home.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            context.startActivity(home);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "launchHome failed: " + t);
            return false;
        }
    }

    private static boolean isResolvable(Context context, Intent intent) {
        try {
            return context.getPackageManager().resolveActivity(
                    intent, PackageManager.MATCH_DEFAULT_ONLY) != null;
        } catch (Throwable t) {
            return false;
        }
    }

    private static void toastMissing(Context context, String label) {
        if (label == null || label.isEmpty()) {
            return;
        }
        Toast.makeText(context, label + " 未安装", Toast.LENGTH_SHORT).show();
    }
}
