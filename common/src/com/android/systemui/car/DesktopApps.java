package com.android.systemui.car;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.util.Log;

import com.android.systemui.Diag;
import com.android.systemui.core.ui.CarDeckBitmapUtils;
import com.android.systemui.core.util.CarDeckUtils;
import com.android.systemui.ui.CarDeckSettings;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Builds the all-apps grid directly from {@link android.content.pm.PackageManager} LAUNCHER
 * enumeration via {@link AppCatalog#loadLaunchableApps(Context, AppCatalog.IconNormalizer)}.
 *
 * <p>Factory desktop slot tables, whitelist ordering, and theme icon-engine replacement are
 * intentionally disconnected: only the 4 explicit OEM app icons in {@link OemAppIcons} override
 * package icons, while every other app renders its raw system icon with zero tinting/stroking.
 */
public final class DesktopApps {

    private static final String TAG = "CarDeck.Desktop";

    /** Legacy Settings key kept as a constant only for source compatibility. */
    public static final String KEY_WHITELIST = "cardeck_desktop_whitelist";

    /** Kept for backwards-compatibility with any external Settings observers; all apps always show. */
    public static final String KEY_ALL_APPS = "cardeck_desktop_all_apps";

    /** Ordered tile ids, comma separated, so a drag survives a reboot and can be reset by adb. */
    public static final String KEY_ORDER = "cardeck_desktop_order";
    /** Ids the user removed from the desktop; kept apart from the order so they stay gone. */
    public static final String KEY_HIDDEN = "cardeck_desktop_hidden";

    /** Snapshot of ordered visible desktop tiles plus hidden tile ids. */
    public static final class OrderSnapshot {
        public final List<CarApp> order;
        public final List<String> hidden;

        public OrderSnapshot(List<CarApp> order, List<String> hidden) {
            this.order = order;
            this.hidden = hidden;
        }
    }

    private DesktopApps() {
    }

    /** Factory slot tokens are disabled; returns an empty list. */
    public static List<String> tokens(Context context) {
        return Collections.emptyList();
    }

    /**
     * All launchable apps enumerated directly from {@code PackageManager} (sorted by display label),
     * plus CarDeck's own desktop settings entry (and TV entry when compiled in). No factory desktop
     * slot list, no whitelist filtering, and no theme icon replacement are applied.
     */
    public static List<CarApp> load(Context context) {
        return load(context, true);
    }

    /**
     * @param completeScan when false, only MAIN/LAUNCHER activities are enumerated. The desktop
     *                     uses that for the cold catalog and passes true after the user opens
     *                     the app grid.
     */
    public static List<CarApp> load(Context context, boolean completeScan) {
        return load(context, completeScan, false);
    }

    private static List<CarApp> load(Context context, boolean completeScan, boolean requireCompleteScan) {
        List<CarApp> installed = completeScan
                ? AppCatalog.loadLaunchableAppsWithDiagnostics(context, null, requireCompleteScan).apps
                : AppCatalog.loadLauncherIntentApps(context);
        ArrayList<CarApp> tiles = new ArrayList<CarApp>(installed.size() + 2);
        tiles.addAll(installed);
        // Factory launcher gate: AppsConfig.mDisableCarTypeList disables com.coagent.dvr
        // (环视行车记录仪) for every S311 config except CARTYPE_10. Unknown type keeps the tile.
        if (!CarTypeProvider.isDvr360Visible()) {
            for (int i = tiles.size() - 1; i >= 0; i--) {
                if (CarPackages.CAR_DVR.equals(tiles.get(i).pkg)) {
                    tiles.remove(i);
                    Diag.data(context, "TILE.dvr", "hidden: carType=" + CarTypeProvider.get());
                    Log.i(TAG, "desktop tile " + CarPackages.CAR_DVR + " hidden for carType "
                            + CarTypeProvider.get());
                }
            }
        }
        tiles.add(desktopSettingsTile(context));
        if (com.android.systemui.BuildConfig.HAS_TV) {
            tiles.add(tvTile(context));
        }

        // Default order follows the factory desktop (AppsConfig.mClassicConfigAppMap); apps the
        // factory does not list keep their label order after the known ones.
        CarApps.sortByFactoryOrder(tiles);

        Diag.data(context, "TILE.set", tiles.size() + " tiles / "
                + installed.size() + " installed launchable (pure PackageManager)");
        Log.i(TAG, "desktop tiles: " + tiles.size() + " of "
                + installed.size() + " installed launchable");
        return tiles;
    }

    /** Loads visible desktop tiles in saved user order, filtering out hidden ids. */
    public static OrderSnapshot loadOrderSnapshot(Context context) {
        return loadOrderSnapshot(context, true);
    }

    public static OrderSnapshot loadOrderSnapshot(Context context, boolean completeScan) {
        return loadOrderSnapshot(context, completeScan, false);
    }

    public static OrderSnapshot loadOrderSnapshot(
            Context context, boolean completeScan, boolean requireCompleteScan) {
        List<CarApp> all = load(context, completeScan, requireCompleteScan);
        ArrayList<String> hiddenList = new ArrayList<String>();
        for (String trimmed : CarDeckUtils.splitCsv(CarDeckSettings.getString(context, KEY_HIDDEN))) {
            if (!hiddenList.contains(trimmed)) {
                hiddenList.add(trimmed);
            }
        }
        ArrayList<CarApp> visible = new ArrayList<CarApp>();
        for (CarApp app : all) {
            if (!hiddenList.contains(app.id)) {
                visible.add(app);
            }
        }

        String raw = CarDeckSettings.getString(context, KEY_ORDER);
        if (raw == null || raw.trim().isEmpty()) {
            return new OrderSnapshot(visible, hiddenList);
        }
        ArrayList<CarApp> ordered = new ArrayList<CarApp>();
        for (String trimmed : CarDeckUtils.splitCsv(raw)) {
            for (CarApp app : visible) {
                if (app.id.equals(trimmed) && !ordered.contains(app)) {
                    ordered.add(app);
                }
            }
        }
        // Newly installed apps not yet present in KEY_ORDER still show up at the end.
        for (CarApp app : visible) {
            if (!ordered.contains(app)) {
                ordered.add(app);
            }
        }
        return new OrderSnapshot(ordered, hiddenList);
    }

    /** Public ordered desktop app list snapshot (shared between desktop and live preview). */
    public static List<CarApp> loadOrdered(Context context) {
        return loadOrderSnapshot(context).order;
    }

    /** Decodes a local image file as a raw bitmap drawable, or null on failure. */
    public static Drawable loadCustomIcon(Context context, String path, int targetPx) {
        if (context == null || path == null || path.trim().isEmpty()) {
            return null;
        }
        try {
            int maxDim = Math.max(targetPx * 2, 160);
            Bitmap bmp = CarDeckBitmapUtils.decodeSampledFile(path, maxDim, maxDim, null, false);
            if (bmp == null) {
                return null;
            }
            return new BitmapDrawable(context.getResources(), bmp);
        } catch (Throwable t) {
            Log.w(TAG, "loadCustomIcon failed for " + path + ": " + t);
            return null;
        }
    }

    /** Returns raw launchable apps (theme/custom icon replacement disabled). */
    public static List<CarApp> launchableAppsWithCustomIcons(Context context) {
        return new ArrayList<CarApp>(launchableApps(context));
    }

    /**
     * The desktop's own settings entry. Launches {@code SettingsActivity} in {@code :softsettings}.
     */
    @SuppressWarnings("deprecation")
    private static CarApp desktopSettingsTile(Context context) {
        Drawable icon = null;
        try {
            icon = context.getResources().getDrawable(com.android.systemui.R.drawable.desktop_settings);
        } catch (Throwable ignored) {
            icon = null;
        }
        return new CarApp("act:desktop_settings", "桌面设置", context.getPackageName(),
                "com.android.systemui.softsettings.SettingsActivity",
                com.android.systemui.R.drawable.desktop_settings, icon);
    }

    /**
     * Lazy IPTV live player entry (mainland China + HK/MO/TW). Launches {@code TvActivity} in
     * isolated {@code :tv} process only when tapped.
     */
    @SuppressWarnings("deprecation")
    private static CarApp tvTile(Context context) {
        int iconRes = context.getResources().getIdentifier(
                "desktop_tv", "drawable", context.getPackageName());
        Drawable icon = null;
        if (iconRes != 0) {
            try {
                icon = context.getResources().getDrawable(iconRes);
            } catch (Throwable ignored) {
                icon = null;
            }
        }
        return new CarApp("act:cardeck_tv", "电视直播", context.getPackageName(),
                "com.android.systemui.tv.TvActivity", iconRes, icon);
    }

    /** Every installed launchable app (without synthetic tiles), shared with Settings & Rail. */
    public static List<CarApp> launchableApps(Context context) {
        return AppCatalog.loadLaunchableApps(context, null);
    }
}
