package com.android.systemui.ui;

import com.android.systemui.PlatformSdk;

import android.content.ContentResolver;
import android.content.Context;
import android.database.ContentObserver;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Centralized Settings.System keys and pure parsing/normalization helpers shared by
 * {@code SettingsActivity}, {@code WallpaperView}, {@code HomeMetrics}, {@code DesktopApps},
 * {@code AppCell}, and {@code PhoneLinkSource}.
 */
public final class CarDeckSettings {

    public static final String KEY_DESKTOP_LABELS = "cardeck_desktop_labels";
    public static final String KEY_ICON_SIZE = "cardeck_icon_size";
    public static final String KEY_GRID_ROWS = "cardeck_grid_rows";
    public static final String KEY_GRID_COLS = "cardeck_grid_cols";

    public static final String KEY_BG_SOURCE_PREFIX = "cardeck_bg_source_t";
    public static final String KEY_BG_IMAGE_PREFIX = "cardeck_bg_image_t";
    public static final String KEY_BG_ONLINE_MODE_PREFIX = "cardeck_bg_online_mode_t";
    public static final String KEY_BG_ONLINE_PICK_PREFIX = "cardeck_bg_online_pick_t";

    public static final String KEY_ONLINE_BASE = "cardeck_online_base";
    public static final String KEY_UPDATE_BASE = "cardeck_update_base";
    /** 1: prompt when a newer release exists. 0: manual check only. */
    public static final String KEY_UPDATE_PROMPT = "cardeck_update_prompt";
    public static final String KEY_UPDATE_CHECKED_AT = "cardeck_update_checked_at";
    public static final String KEY_CERT_UPDATE_URL = "cardeck_cert_update_url";
    public static final String KEY_CERT_INSTALLED_VERSION = "cardeck_cert_installed_version";
    public static final String KEY_CERT_LAST_UPDATE_TIME = "cardeck_cert_last_update_time";
    public static final String KEY_CERT_LAST_UPDATE_RESULT = "cardeck_cert_last_update_result";
    public static final String KEY_ICON_MAP = "cardeck_icon_map";

    public static final String KEY_CARPLAY_AUTOCONNECT = "cardeck_carplay_autoconnect";
    public static final String KEY_CARPLAY_USB_AUTO = "cardeck_carplay_usb_auto";
    public static final String KEY_CARPLAY_CONNECTION_MODE = "cardeck_carplay_connection_mode";
    public static final String KEY_CARPLAY_DISPLAY_SIZE = "cardeck_carplay_display_size";
    public static final String KEY_CARPLAY_DISPLAY_SCALE = "cardeck_carplay_display_scale";
    public static final String KEY_CARPLAY_FPS = "cardeck_carplay_fps";
    public static final String KEY_CARPLAY_DOCK = "cardeck_carplay_dock";
    public static final String KEY_CARPLAY_MEDIA_CHANNEL = "cardeck_carplay_media_channel";
    public static final String KEY_CARPLAY_NAV_CHANNEL = "cardeck_carplay_nav_channel";
    public static final String KEY_CARPLAY_CALL_CHANNEL = "cardeck_carplay_call_channel";
    public static final String KEY_CARPLAY_CALL_ECHO = "cardeck_carplay_call_echo";
    public static final String KEY_CARPLAY_SMOOTH_VIDEO = "cardeck_carplay_smooth_video";
    public static final String KEY_DIAG_ON = "cardeck_diag_on";
    /** Scratch key used by {@link #canWrite(Context)}; never read by any feature. */
    private static final String KEY_WRITE_PROBE = "cardeck_write_probe";

    public static final String KEY_NAV_RAIL = "cardeck_nav_rail";
    public static final String KEY_GESTURE_NAV = "cardeck_gesture_nav";
    /** Bottom pager dots/pill row under the app grid (1 = show, 0 = hide). */
    public static final String KEY_PAGE_INDICATOR = "cardeck_page_indicator";
    /** Package the media card should follow; empty = factory arbitration (WT / BT / radio). */
    public static final String KEY_MEDIA_APP = "cardeck_media_app";
    /** 导航卡数据源（NavSource 读同名 Settings.System 键）：auto / surface / surface_tencent / widget / placeholder。 */
    public static final String KEY_NAV_SOURCE = "cardeck_nav_source";
    /** {@link #KEY_NAV_SOURCE} 的取值：把 Surface 交给腾讯车机版渲染（实时地图，非快照）。 */
    public static final String NAV_SOURCE_SURFACE_TENCENT = "surface_tencent";
    /** 导航卡 AppWidget provider 偏好：auto / amap / tencent。 */
    public static final String KEY_NAV_PROVIDER = "cardeck_nav_provider";
    public static final String NAV_PROVIDER_AUTO = "auto";
    public static final String NAV_PROVIDER_AMAP = "amap";
    public static final String NAV_PROVIDER_TENCENT = "tencent";
    public static final int DEFAULT_PAGE_INDICATOR = 1;
    public static final String KEY_DESKTOP_ORDER = "cardeck_desktop_order";
    public static final String KEY_DESKTOP_HIDDEN = "cardeck_desktop_hidden";
    public static final String KEY_RAIL_APPS = "cardeck_rail_apps";

    public static final String BG_DEFAULT = "default";
    public static final String BG_LOCAL = "local";
    public static final String BG_ONLINE = "online";

    public static final String ONLINE_RECOMMEND = "recommend";
    public static final String ONLINE_SEARCH = "search";
    public static final String ONLINE_DAILY = "daily";

    public static final int DEFAULT_LABELS = 1;
    public static final int DEFAULT_ICON_SIZE = 100;
    public static final int MIN_ICON_SIZE = 72;
    public static final int MAX_ICON_SIZE = 140;
    public static final int DEFAULT_GRID_ROWS = 2;
    public static final int DEFAULT_GRID_COLS = 5;

    public static final int[] ICON_SIZE_OPTIONS = {88, 100, 116, 132};
    public static final String[] ICON_SIZE_NAMES = {"小", "标准", "大", "特大"};
    public static final int[] GRID_ROW_OPTIONS = {2, 3, 4};
    public static final int[] GRID_COL_OPTIONS = {4, 5, 6};

    public static final String CARPLAY_CONN_AUTO = "auto";
    public static final String CARPLAY_CONN_WIRELESS = "wireless";
    public static final String CARPLAY_CONN_WIRED = "wired";
    public static final String[] CARPLAY_CONN_KEYS = {
            CARPLAY_CONN_AUTO, CARPLAY_CONN_WIRELESS, CARPLAY_CONN_WIRED
    };
    public static final String[] CARPLAY_CONN_NAMES = {"自动（蓝牙）", "无线", "有线"};

    public static final int[] CARPLAY_SIZE_OPTIONS = {250, 300, 350};
    public static final String[] CARPLAY_SIZE_NAMES = {"大", "中", "小"};
    public static final int DEFAULT_CARPLAY_DISPLAY_SIZE = 300;

    public static final int[] CARPLAY_SCALE_OPTIONS = {50, 75, 100, 125, 150};
    public static final int DEFAULT_CARPLAY_DISPLAY_SCALE = 100;

    public static final int[] CARPLAY_FPS_OPTIONS = {15, 30, 60};
    public static final int DEFAULT_CARPLAY_FPS = 30;

    public static final String CARPLAY_DOCK_AUTOMATIC = "AUTOMATIC";
    public static final String CARPLAY_DOCK_DRIVER_SIDE = "DRIVER_SIDE";
    public static final String CARPLAY_DOCK_BOTTOM = "BOTTOM";
    public static final String[] CARPLAY_DOCK_KEYS = {
            CARPLAY_DOCK_AUTOMATIC, CARPLAY_DOCK_DRIVER_SIDE, CARPLAY_DOCK_BOTTOM
    };
    public static final String[] CARPLAY_DOCK_NAMES = {"自动", "驾驶员一侧", "底部"};

    public static final int CARPLAY_CHANNEL_MIN = 0;
    public static final int CARPLAY_CHANNEL_MAX = 10;
    public static final int DEFAULT_CARPLAY_MEDIA_CHANNEL = 3;
    public static final int DEFAULT_CARPLAY_NAV_CHANNEL = 10;
    public static final int DEFAULT_CARPLAY_CALL_CHANNEL = 5;
    public static final int DEFAULT_CARPLAY_CALL_ECHO = 0;
    public static final int DEFAULT_CARPLAY_SMOOTH_VIDEO = 0;

    private static final String CONFIG_METHOD_GET = "get";
    private static final String CONFIG_METHOD_PUT = "put";
    private static final String CONFIG_METHOD_REMOVE = "remove";
    private static final String CONFIG_EXTRA_EXISTS = "exists";
    private static final String CONFIG_EXTRA_VALUE = "value";
    private static final String CONFIG_EXTRA_OK = "ok";

    private CarDeckSettings() {
    }

    public static String bgSourceKey(int themeId) {
        return KEY_BG_SOURCE_PREFIX + CarDeckTheme.normalizeThemeId(themeId);
    }

    public static String bgImageKey(int themeId) {
        return KEY_BG_IMAGE_PREFIX + CarDeckTheme.normalizeThemeId(themeId);
    }

    public static String bgOnlineModeKey(int themeId) {
        return KEY_BG_ONLINE_MODE_PREFIX + CarDeckTheme.normalizeThemeId(themeId);
    }

    public static String bgOnlinePickKey(int themeId) {
        return KEY_BG_ONLINE_PICK_PREFIX + CarDeckTheme.normalizeThemeId(themeId);
    }

    public static String normalizeBgSource(String raw) {
        if (BG_LOCAL.equalsIgnoreCase(raw)) return BG_LOCAL;
        if (BG_ONLINE.equalsIgnoreCase(raw)) return BG_ONLINE;
        return BG_DEFAULT;
    }

    public static String normalizeOnlineMode(String raw) {
        if (ONLINE_SEARCH.equalsIgnoreCase(raw)) return ONLINE_SEARCH;
        if (ONLINE_DAILY.equalsIgnoreCase(raw)) return ONLINE_DAILY;
        return ONLINE_RECOMMEND;
    }

    public static String bgSourceDisplayName(String source) {
        String norm = normalizeBgSource(source);
        if (BG_LOCAL.equals(norm)) return "本地图片";
        if (BG_ONLINE.equals(norm)) return "在线图库";
        return "默认渐变";
    }

    /** Resolves effective background image path for a theme (null when source is default or missing). */
    public static String resolveBackgroundPath(String source, String localPath, String onlinePickPath) {
        String norm = normalizeBgSource(source);
        if (BG_LOCAL.equals(norm)) {
            return trimToNull(localPath);
        }
        if (BG_ONLINE.equals(norm)) {
            return trimToNull(onlinePickPath);
        }
        return null;
    }

    public static int normalizeIconSize(int raw) {
        if (raw < MIN_ICON_SIZE) return MIN_ICON_SIZE;
        if (raw > MAX_ICON_SIZE) return MAX_ICON_SIZE;
        return raw;
    }

    public static int normalizeGridRows(int raw) {
        if (raw < 2) return 2;
        if (raw > 4) return 4;
        return raw;
    }

    public static int normalizeGridCols(int raw) {
        if (raw < 4) return 4;
        if (raw > 6) return 6;
        return raw;
    }

    public static boolean showDesktopLabels(Context context) {
        return getInt(context, KEY_DESKTOP_LABELS, DEFAULT_LABELS) != 0;
    }

    /** Bottom page indicator: on by default, can be switched off from the desktop tab. */
    public static boolean showPageIndicator(Context context) {
        return getInt(context, KEY_PAGE_INDICATOR, DEFAULT_PAGE_INDICATOR) != 0;
    }

    /** Selected third-party music package, or "" when the factory media arbitration is kept. */
    public static String getMediaApp(Context context) {
        return trimToEmpty(getString(context, KEY_MEDIA_APP));
    }

    /** 导航卡数据源：auto / surface / surface_tencent / widget / placeholder（NavSource 按此选路）。 */
    public static String getNavSourceMode(Context context) {
        String mode = trimToEmpty(getString(context, KEY_NAV_SOURCE));
        return mode.isEmpty() ? "auto" : mode;
    }

    /**
     * 导航卡 AppWidget provider 偏好：auto = 高德优先、拿不到再退腾讯；amap = 只用高德；
     * tencent = 只用腾讯车机版（等价于原厂 WT_Launcher 的导航卡）。
     */
    public static String getNavProvider(Context context) {
        String pref = trimToEmpty(getString(context, KEY_NAV_PROVIDER));
        if (NAV_PROVIDER_AMAP.equals(pref) || NAV_PROVIDER_TENCENT.equals(pref)) {
            return pref;
        }
        return NAV_PROVIDER_AUTO;
    }

    public static int getIconSize(Context context) {
        return normalizeIconSize(getInt(context, KEY_ICON_SIZE, DEFAULT_ICON_SIZE));
    }

    public static int getGridRows(Context context) {
        return normalizeGridRows(getInt(context, KEY_GRID_ROWS, DEFAULT_GRID_ROWS));
    }

    public static int getGridCols(Context context) {
        return normalizeGridCols(getInt(context, KEY_GRID_COLS, DEFAULT_GRID_COLS));
    }

    public static String getBgSource(Context context, int themeId) {
        return normalizeBgSource(getString(context, bgSourceKey(themeId)));
    }

    public static String getBgImagePath(Context context, int themeId) {
        return trimToEmpty(getString(context, bgImageKey(themeId)));
    }

    public static String getBgOnlineMode(Context context, int themeId) {
        return normalizeOnlineMode(getString(context, bgOnlineModeKey(themeId)));
    }

    public static String getBgOnlinePickPath(Context context, int themeId) {
        return trimToEmpty(getString(context, bgOnlinePickKey(themeId)));
    }

    public static String getEffectiveBgPath(Context context, int themeId) {
        String source = getBgSource(context, themeId);
        return resolveBackgroundPath(source,
                getBgImagePath(context, themeId),
                getBgOnlinePickPath(context, themeId));
    }

    public static boolean isCarPlayAutoConnect(Context context) {
        return getInt(context, KEY_CARPLAY_AUTOCONNECT, 1) != 0;
    }

    public static boolean isCarPlayUsbAuto(Context context) {
        return getInt(context, KEY_CARPLAY_USB_AUTO, 1) != 0;
    }

    public static int normalizeCarPlayDisplaySize(int raw) {
        int best = CARPLAY_SIZE_OPTIONS[0];
        int bestDiff = Math.abs(raw - best);
        for (int i = 1; i < CARPLAY_SIZE_OPTIONS.length; i++) {
            int candidate = CARPLAY_SIZE_OPTIONS[i];
            int diff = Math.abs(raw - candidate);
            if (diff < bestDiff) {
                best = candidate;
                bestDiff = diff;
            }
        }
        return best;
    }

    public static int normalizeCarPlayDisplayScale(int raw) {
        int best = CARPLAY_SCALE_OPTIONS[0];
        int bestDiff = Math.abs(raw - best);
        for (int i = 1; i < CARPLAY_SCALE_OPTIONS.length; i++) {
            int candidate = CARPLAY_SCALE_OPTIONS[i];
            int diff = Math.abs(raw - candidate);
            if (diff < bestDiff) {
                best = candidate;
                bestDiff = diff;
            }
        }
        return best;
    }

    public static int normalizeCarPlayFps(int raw) {
        if (raw <= 22) return 15;
        if (raw <= 45) return 30;
        return 60;
    }

    /**
     * Effective session frame rate for the current hardware. On i.MX6 / KitKat (API <= 19),
     * 60 fps automatically downgrades to 30 fps to prevent VPU overload while preserving
     * the 60 fps option in Settings with a clear hardware note.
     */
    public static int effectiveCarPlayFps(int raw, int sdkInt) {
        int normalized = normalizeCarPlayFps(raw);
        if (sdkInt <= 19 && normalized > 30) {
            return 30;
        }
        return normalized;
    }

    public static String normalizeCarPlayConnectionMode(String raw) {
        if (raw == null) return CARPLAY_CONN_AUTO;
        String trimmed = raw.trim();
        if (CARPLAY_CONN_WIRELESS.equalsIgnoreCase(trimmed)) return CARPLAY_CONN_WIRELESS;
        if (CARPLAY_CONN_WIRED.equalsIgnoreCase(trimmed) || "usb".equalsIgnoreCase(trimmed)) {
            return CARPLAY_CONN_WIRED;
        }
        return CARPLAY_CONN_AUTO;
    }

    public static String getCarPlayConnectionMode(Context context) {
        return normalizeCarPlayConnectionMode(getString(context, KEY_CARPLAY_CONNECTION_MODE));
    }

    public static String normalizeCarPlayDock(String raw) {
        if (CARPLAY_DOCK_DRIVER_SIDE.equalsIgnoreCase(raw)) return CARPLAY_DOCK_DRIVER_SIDE;
        if (CARPLAY_DOCK_BOTTOM.equalsIgnoreCase(raw)) return CARPLAY_DOCK_BOTTOM;
        return CARPLAY_DOCK_AUTOMATIC;
    }

    public static int normalizeCarPlayChannel(int raw, int fallback) {
        if (raw >= CARPLAY_CHANNEL_MIN && raw <= CARPLAY_CHANNEL_MAX) {
            return raw;
        }
        return fallback;
    }

    public static int getCarPlayDisplaySize(Context context) {
        return normalizeCarPlayDisplaySize(
                getInt(context, KEY_CARPLAY_DISPLAY_SIZE, DEFAULT_CARPLAY_DISPLAY_SIZE));
    }

    public static int getCarPlayDisplayScale(Context context) {
        return normalizeCarPlayDisplayScale(
                getInt(context, KEY_CARPLAY_DISPLAY_SCALE, DEFAULT_CARPLAY_DISPLAY_SCALE));
    }

    public static int getCarPlayFps(Context context) {
        return normalizeCarPlayFps(getInt(context, KEY_CARPLAY_FPS, DEFAULT_CARPLAY_FPS));
    }

    public static String getCarPlayDock(Context context) {
        return normalizeCarPlayDock(getString(context, KEY_CARPLAY_DOCK));
    }

    public static int getCarPlayMediaChannel(Context context) {
        return normalizeCarPlayChannel(
                getInt(context, KEY_CARPLAY_MEDIA_CHANNEL, DEFAULT_CARPLAY_MEDIA_CHANNEL),
                DEFAULT_CARPLAY_MEDIA_CHANNEL);
    }

    public static int getCarPlayNavChannel(Context context) {
        return normalizeCarPlayChannel(
                getInt(context, KEY_CARPLAY_NAV_CHANNEL, DEFAULT_CARPLAY_NAV_CHANNEL),
                DEFAULT_CARPLAY_NAV_CHANNEL);
    }

    public static int getCarPlayCallChannel(Context context) {
        return normalizeCarPlayChannel(
                getInt(context, KEY_CARPLAY_CALL_CHANNEL, DEFAULT_CARPLAY_CALL_CHANNEL),
                DEFAULT_CARPLAY_CALL_CHANNEL);
    }

    public static boolean isCarPlayCallEcho(Context context) {
        return getInt(context, KEY_CARPLAY_CALL_ECHO, DEFAULT_CARPLAY_CALL_ECHO) != 0;
    }

    public static boolean isCarPlaySmoothVideo(Context context) {
        return getInt(context, KEY_CARPLAY_SMOOTH_VIDEO, DEFAULT_CARPLAY_SMOOTH_VIDEO) != 0;
    }

    public static boolean isDiagEnabled(Context context) {
        return getInt(context, KEY_DIAG_ON, 1) != 0;
    }

    /** Automatic update prompts are on unless the driver turns them off. */
    public static boolean isUpdatePromptEnabled(Context context) {
        return getInt(context, KEY_UPDATE_PROMPT, 1) != 0;
    }

    public static long getUpdateCheckedAt(Context context) {
        String raw = getString(context, KEY_UPDATE_CHECKED_AT);
        if (raw == null || raw.trim().isEmpty()) return 0L;
        try {
            return Long.parseLong(raw.trim());
        } catch (Throwable ignored) {
            return 0L;
        }
    }

    public static void putUpdateCheckedAt(Context context, long epochMs) {
        putString(context, KEY_UPDATE_CHECKED_AT, String.valueOf(epochMs));
    }

    // ------------------------------------------------------------------ icon map (pkg=path;pkg=path)

    public static Map<String, String> parseIconMap(String raw) {
        Map<String, String> out = new LinkedHashMap<String, String>();
        if (raw == null || raw.trim().isEmpty()) {
            return out;
        }
        String[] entries = raw.split(";");
        for (String entry : entries) {
            if (entry == null) continue;
            int eq = entry.indexOf('=');
            if (eq <= 0 || eq >= entry.length() - 1) continue;
            String pkg = entry.substring(0, eq).trim();
            String path = entry.substring(eq + 1).trim();
            if (!pkg.isEmpty() && !path.isEmpty()) {
                out.put(pkg, path);
            }
        }
        return out;
    }

    public static String formatIconMap(Map<String, String> map) {
        if (map == null || map.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : map.entrySet()) {
            String k = e.getKey() == null ? "" : e.getKey().trim();
            String v = e.getValue() == null ? "" : e.getValue().trim();
            if (k.isEmpty() || v.isEmpty()) continue;
            if (sb.length() > 0) sb.append(';');
            sb.append(k).append('=').append(v);
        }
        return sb.toString();
    }

    public static Map<String, String> getIconMap(Context context) {
        return parseIconMap(getString(context, KEY_ICON_MAP));
    }

    public static void setCustomIcon(Context context, String pkg, String path) {
        if (context == null || pkg == null || pkg.trim().isEmpty()) return;
        Map<String, String> map = getIconMap(context);
        if (path == null || path.trim().isEmpty()) {
            map.remove(pkg.trim());
        } else {
            map.put(pkg.trim(), path.trim());
        }
        putString(context, KEY_ICON_MAP, formatIconMap(map));
    }

    // ------------------------------------------------------------------ order / hidden merge helpers

    /** Splits a comma-separated Settings string into unique trimmed tokens. */
    public static List<String> parseCsv(String raw) {
        List<String> out = new ArrayList<String>();
        if (raw == null || raw.trim().isEmpty()) {
            return out;
        }
        for (String part : raw.split(",")) {
            String trimmed = part.trim();
            if (!trimmed.isEmpty() && !out.contains(trimmed)) {
                out.add(trimmed);
            }
        }
        return out;
    }

    public static String joinCsv(List<String> items) {
        if (items == null || items.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (String item : items) {
            if (item == null) continue;
            String trimmed = item.trim();
            if (trimmed.isEmpty()) continue;
            if (sb.length() > 0) sb.append(',');
            sb.append(trimmed);
        }
        return sb.toString();
    }

    /**
     * Pure visible-order merge used by both DesktopView and SettingsActivity:
     * filters out {@code hiddenIds}, keeps {@code savedOrderIds} in order, and appends any
     * remaining ids from {@code allIds} in their default order.
     */
    public static List<String> mergeVisibleOrder(
            List<String> allIds, List<String> savedOrderIds, List<String> hiddenIds) {
        List<String> visible = new ArrayList<String>();
        if (allIds != null) {
            for (String id : allIds) {
                if (id != null && !visible.contains(id)
                        && (hiddenIds == null || !hiddenIds.contains(id))) {
                    visible.add(id);
                }
            }
        }
        if (savedOrderIds == null || savedOrderIds.isEmpty()) {
            return visible;
        }
        List<String> ordered = new ArrayList<String>(visible.size());
        for (String id : savedOrderIds) {
            if (visible.contains(id) && !ordered.contains(id)) {
                ordered.add(id);
            }
        }
        for (String id : visible) {
            if (!ordered.contains(id)) {
                ordered.add(id);
            }
        }
        return ordered;
    }

    // ------------------------------------------------------------------ Settings I/O

    public static Uri configAuthorityUri(Context context) {
        return Uri.parse("content://" + context.getPackageName() + ".config");
    }

    public static Uri configUriFor(Context context, String key) {
        return Uri.parse("content://" + context.getPackageName() + ".config/key/" + key);
    }

    /**
     * Registers {@code observer} on both {@code Settings.System} and the local
     * {@code ConfigProvider} fallback URI so cross-process edits propagate on both API 19 system
     * builds and API 23+ non-system AVD builds.
     */
    public static void registerObserver(Context context, String key, ContentObserver observer) {
        if (context == null || key == null || observer == null) return;
        ContentResolver cr = context.getContentResolver();
        try {
            cr.registerContentObserver(Settings.System.getUriFor(key), false, observer);
        } catch (Throwable ignored) {
        }
        try {
            cr.registerContentObserver(configUriFor(context, key), false, observer);
        } catch (Throwable ignored) {
        }
    }

    private static String configGet(Context context, String key) {
        try {
            Bundle res = context.getContentResolver().call(
                    configAuthorityUri(context), CONFIG_METHOD_GET, key, null);
            if (res != null && res.getBoolean(CONFIG_EXTRA_EXISTS, false)) {
                return res.getString(CONFIG_EXTRA_VALUE, "");
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static boolean configPut(Context context, String key, String value) {
        try {
            Bundle extras = new Bundle();
            extras.putString(CONFIG_EXTRA_VALUE, value == null ? "" : value);
            Bundle res = context.getContentResolver().call(
                    configAuthorityUri(context), CONFIG_METHOD_PUT, key, extras);
            return res != null && res.getBoolean(CONFIG_EXTRA_OK, false);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void configRemove(Context context, String key) {
        try {
            context.getContentResolver().call(
                    configAuthorityUri(context), CONFIG_METHOD_REMOVE, key, null);
        } catch (Throwable ignored) {
        }
    }

    private static volatile boolean sConfigFallbackWritten;

    /**
     * Process-local view of settings reads. Desktop startup and the status rail hit the same
     * keys many times; each uncached read is a binder call into the settings provider.
     * Unit tests talk to {@code Settings.System} directly and share this static map, so the
     * cache stays off when Robolectric is on the classpath.
     */
    private static final boolean ROBOLECTRIC_PRESENT = detectRobolectric();
    private static volatile boolean sReadCacheEnabled = !ROBOLECTRIC_PRESENT;
    private static final Map<String, Cached> READ_CACHE = new HashMap<String, Cached>();
    private static int sReadGeneration;
    private static volatile boolean sReadObserverRegistered;
    private static volatile Context sReadObserverContext;

    private static boolean detectRobolectric() {
        try {
            Class.forName("org.robolectric.Robolectric");
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** Unit tests opt in so production caching can be checked without affecting other tests. */
    static void setReadCacheEnabledForTest(boolean enabled) {
        sReadCacheEnabled = enabled;
        invalidateReadCache();
    }

    private static boolean useSystemFirstFastPath() {
        return PlatformSdk.get() < 23 && !sConfigFallbackWritten;
    }

    public static int getInt(Context context, String key, int def) {
        if (context == null) return def;
        if (sReadCacheEnabled && key != null) {
            String raw = readCached(context, key);
            if (raw == null) return def;
            try {
                return Integer.parseInt(raw.trim());
            } catch (Throwable ignored) {
                return def;
            }
        }
        return getIntUncached(context, key, def);
    }

    public static String getString(Context context, String key) {
        if (context == null) return null;
        if (sReadCacheEnabled && key != null) {
            return readCached(context, key);
        }
        return getStringUncached(context, key);
    }

    private static int getIntUncached(Context context, String key, int def) {
        if (useSystemFirstFastPath()) {
            try {
                String raw = Settings.System.getString(context.getContentResolver(), key);
                if (raw != null) {
                    try {
                        return Integer.parseInt(raw.trim());
                    } catch (Throwable ignored) {
                        return def;
                    }
                }
            } catch (Throwable ignored) {
            }
            return def;
        }
        String fallback = configGet(context, key);
        if (fallback != null) {
            try {
                return Integer.parseInt(fallback.trim());
            } catch (Throwable ignored) {
                return def;
            }
        }
        try {
            return Settings.System.getInt(context.getContentResolver(), key, def);
        } catch (Throwable ignored) {
            return def;
        }
    }

    private static String getStringUncached(Context context, String key) {
        if (useSystemFirstFastPath()) {
            try {
                return Settings.System.getString(context.getContentResolver(), key);
            } catch (Throwable ignored) {
                return null;
            }
        }
        String fallback = configGet(context, key);
        if (fallback != null) {
            return fallback;
        }
        try {
            return Settings.System.getString(context.getContentResolver(), key);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** @return stored text, or null when the key is absent or the provider call failed */
    private static String readCached(Context context, String key) {
        ensureReadObserver(context);
        for (int attempt = 0; attempt < 2; attempt++) {
            int generation;
            synchronized (READ_CACHE) {
                Cached hit = READ_CACHE.get(key);
                if (hit != null) {
                    return hit.raw;
                }
                generation = sReadGeneration;
            }
            Cached loaded = loadForCache(context, key);
            if (loaded == null) {
                return null;
            }
            synchronized (READ_CACHE) {
                if (sReadGeneration == generation) {
                    READ_CACHE.put(key, loaded);
                    return loaded.raw;
                }
                Cached hit = READ_CACHE.get(key);
                if (hit != null) {
                    return hit.raw;
                }
            }
        }
        Cached loaded = loadForCache(context, key);
        return loaded == null ? null : loaded.raw;
    }

    /** @return cached row, or null when the read threw and must not be cached */
    private static Cached loadForCache(Context context, String key) {
        try {
            if (useSystemFirstFastPath()) {
                String raw = Settings.System.getString(context.getContentResolver(), key);
                return raw == null ? Cached.ABSENT : new Cached(raw);
            }
            String fallback = configGet(context, key);
            if (fallback != null) {
                return new Cached(fallback);
            }
            String raw = Settings.System.getString(context.getContentResolver(), key);
            return raw == null ? Cached.ABSENT : new Cached(raw);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void ensureReadObserver(Context context) {
        final Context app = context.getApplicationContext() != null
                ? context.getApplicationContext() : context;
        if (sReadObserverRegistered && sReadObserverContext == app) {
            return;
        }
        synchronized (CarDeckSettings.class) {
            if (sReadObserverRegistered && sReadObserverContext == app) {
                return;
            }
            // A new process context (or a new Robolectric application) must not keep
            // values loaded for the previous one.
            if (sReadObserverContext != app) {
                invalidateReadCache();
            }
            ContentObserver observer = new ContentObserver(null) {
                @Override
                public void onChange(boolean selfChange) {
                    invalidateReadCache();
                }

                @Override
                public void onChange(boolean selfChange, Uri uri) {
                    // Any settings or config notification drops the whole map. A single key
                    // change is rare next to the burst of reads during startup, and parent
                    // URIs (content://settings/system) do not name the key.
                    invalidateReadCache();
                }
            };
            ContentResolver resolver = app.getContentResolver();
            try {
                resolver.registerContentObserver(Settings.System.CONTENT_URI, true, observer);
            } catch (Throwable ignored) {
            }
            try {
                resolver.registerContentObserver(configAuthorityUri(app), true, observer);
            } catch (Throwable ignored) {
            }
            sReadObserverContext = app;
            sReadObserverRegistered = true;
        }
    }

    private static void publishReadCache(String key, String raw) {
        if (!sReadCacheEnabled || key == null) {
            return;
        }
        synchronized (READ_CACHE) {
            sReadGeneration++;
            READ_CACHE.put(key, raw == null ? Cached.ABSENT : new Cached(raw));
        }
    }

    private static void invalidateReadCache() {
        synchronized (READ_CACHE) {
            sReadGeneration++;
            READ_CACHE.clear();
        }
    }

    private static final class Cached {
        static final Cached ABSENT = new Cached(null);
        final String raw;

        Cached(String raw) {
            this.raw = raw;
        }
    }

    public static void putInt(Context context, String key, int value) {
        if (context == null) return;
        if (KEY_DIAG_ON.equals(key)) {
            com.android.systemui.Diag.onDiagToggleChanged(value != 0);
        }
        boolean wroteSystem = false;
        try {
            wroteSystem = Settings.System.putInt(context.getContentResolver(), key, value);
        } catch (Throwable ignored) {
        }
        if (wroteSystem) {
            if (!useSystemFirstFastPath()) {
                configRemove(context, key);
            }
            publishReadCache(key, String.valueOf(value));
            return;
        }
        if (configPut(context, key, String.valueOf(value))) {
            noteConfigFallback();
            publishReadCache(key, String.valueOf(value));
        } else {
            android.util.Log.w("CarDeck.Settings", "write " + key + " failed (system + config provider)");
        }
    }

    public static void putString(Context context, String key, String value) {
        if (context == null) return;
        String safe = value == null ? "" : value;
        boolean wroteSystem = false;
        try {
            wroteSystem = Settings.System.putString(context.getContentResolver(), key, safe);
        } catch (Throwable ignored) {
        }
        if (wroteSystem) {
            if (!useSystemFirstFastPath()) {
                configRemove(context, key);
            }
            publishReadCache(key, safe);
            return;
        }
        if (configPut(context, key, safe)) {
            noteConfigFallback();
            publishReadCache(key, safe);
        } else {
            android.util.Log.w("CarDeck.Settings", "write " + key + " failed (system + config provider)");
        }
    }

    /** Config values outrank Settings.System, so a first fallback write drops system-only hits. */
    private static void noteConfigFallback() {
        if (!sConfigFallbackWritten) {
            sConfigFallbackWritten = true;
            invalidateReadCache();
        }
    }

    /**
     * True when this process may persist CarDeck settings values (either directly to
     * {@code Settings.System} on API 19 system builds or via {@code ConfigProvider}).
     */
    public static boolean canWrite(Context context) {
        if (context == null) return false;
        ContentResolver cr = context.getContentResolver();
        try {
            String probe = Settings.System.getString(cr, KEY_WRITE_PROBE);
            if (probe == null) {
                probe = "";
            }
            if (Settings.System.putString(cr, KEY_WRITE_PROBE, probe + "")) {
                return true;
            }
        } catch (Throwable ignored) {
        }
        return configPut(context, KEY_WRITE_PROBE, "1");
    }

    private static String trimToNull(String s) {
        if (s == null) return null;
        String t = s.trim();
        return t.isEmpty() ? null : t;
    }

    private static String trimToEmpty(String s) {
        return s == null ? "" : s.trim();
    }
}

