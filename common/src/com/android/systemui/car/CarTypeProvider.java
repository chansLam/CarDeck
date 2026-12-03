package com.android.systemui.car;

import android.content.Context;
import android.text.TextUtils;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.lang.reflect.Method;

/**
 * Vehicle configuration ("carType") the factory software runs on, resolved the same way the OEM
 * does instead of from build identity.
 *
 * <p>OEM reference: {@code com.incall.proxy.setting.SettingManager#getCurCarType()} shipped inside
 * the factory SystemUI dex:
 * <ol>
 *   <li>read {@code persist.sys.cartype}; when it is non-empty that string is authoritative;</li>
 *   <li>otherwise read the 16-byte offline MCU config {@code /sdcard/mcu_bakdate/oflineconfig.ini},
 *       take {@code data[15] & 31} as the config index and map it per customer. For S311 the table
 *       is {@code index 0..7 -> CHANGAN_S311_CARTYPE_1..8};</li>
 *   <li>write the resolved string back to {@code persist.sys.cartype} so every other factory
 *       component (launcher DVR gate, SystemUI dual-zone A/C panel) sees the same value.</li>
 * </ol>
 *
 * <p>Our APK cannot load {@code com.incall.proxy.setting.SettingManager} (its classes only exist
 * in the factory dex), so this class reimplements the two data sources directly. That is why the
 * 「车机类型」row used to fall back to {@code Build.MODEL}: the property is often still empty and
 * the reflection throws ClassNotFoundException.
 *
 * <p>Consumers:
 * <ul>
 *   <li>{@link #isDvr360Visible(String)} — factory launcher {@code AppsConfig.mDisableCarTypeList}
 *       shows {@code com.coagent.dvr} (环视行车记录仪) for CARTYPE_10 only;</li>
 *   <li>{@link #airConditionProfile(String)} — factory {@code AirConditionPanel} picks the
 *       dual-zone / mid / low A/C layout from the same string.</li>
 * </ul>
 */
public final class CarTypeProvider {

    private static final String TAG = "CarType";

    /** OEM property; also the value the factory reads first. */
    public static final String PROP_CARTYPE = "persist.sys.cartype";
    /** Factory offline MCU configuration (16 bytes, big-endian flag bytes). */
    public static final String OFFLINE_REL_PATH = "mcu_bakdate/oflineconfig.ini";

    /** {@code SettingsConstantsDef.strCA_S311_CarType_N} prefix. */
    private static final String S311_PREFIX = "CHANGAN_S311_CARTYPE_";
    /** S311 offline table: index 0..7 -> CARTYPE_1..8 (SettingManager#setCarTypeByOffLine). */
    private static final int S311_MAX_INDEX = 7;
    /** Factory fallback written when no customer matches. */
    private static final String CARTYPE_UNCONFIGURED = "wz";

    private static final String[] OFFLINE_CANDIDATES = {
            "/sdcard/" + OFFLINE_REL_PATH,
            "/storage/sdcard0/" + OFFLINE_REL_PATH,
            "/mnt/sdcard/" + OFFLINE_REL_PATH,
            "/storage/emulated/0/" + OFFLINE_REL_PATH,
    };

    private static String sCachedRaw;
    private static String sSource = "none";
    private static Method sSysPropGet;
    private static Method sSysPropSet;

    private CarTypeProvider() {
    }

    /**
     * Resolved factory carType, e.g. {@code CHANGAN_S311_CARTYPE_10}; empty string when neither the
     * property nor the offline config yields a value.
     */
    public static String get() {
        String raw = sCachedRaw;
        if (!TextUtils.isEmpty(raw)) {
            return raw;
        }
        String prop = systemPropertyGet(PROP_CARTYPE);
        String normalized = normalize(prop);
        if (normalized != null) {
            sSource = "prop";
            sCachedRaw = normalized;
            return normalized;
        }
        byte[] offline = readOfflineConfig();
        String fromFile = parseOffline(offline);
        if (fromFile != null) {
            // Same write-back the factory performs, so the launcher/SystemUI gates agree with us.
            systemPropertySet(PROP_CARTYPE, fromFile);
            sSource = "offline";
            sCachedRaw = fromFile;
            Log.i(TAG, "carType from offline config: " + fromFile + " (prop was '" + prop + "')");
            return fromFile;
        }
        sSource = TextUtils.isEmpty(prop) ? "none" : "unusable-prop:" + prop;
        return "";
    }

    /** Where {@link #get()} got its value: {@code prop}, {@code offline}, {@code none}. */
    public static String source() {
        return sSource;
    }

    /** Drops the process cache (call after the MCU rewrites the offline config). */
    public static void invalidate() {
        sCachedRaw = null;
        sSource = "none";
    }

    /** Display string for the about page / diagnostic report. */
    public static String describe(Context ctx) {
        String value = get();
        if (TextUtils.isEmpty(value)) {
            return "未知（未读到 " + PROP_CARTYPE + "，离线配置不可读）";
        }
        return value;
    }

    /**
     * Factory {@code AppsConfig.mDisableCarTypeList} = CARTYPE_1..9, 11..14, i.e. the 环视行车记录仪
     * tile is offered only on CARTYPE_10. Unknown type keeps the tile (the factory does the same
     * when the list has no match) instead of hiding an app that may well exist.
     */
    public static boolean isDvr360Visible(String carType) {
        String value = normalize(carType);
        if (value == null || !value.startsWith(S311_PREFIX)) {
            return true;
        }
        return (S311_PREFIX + "10").equals(value);
    }

    /** Convenience for callers that do not hold a cached copy. */
    public static boolean isDvr360Visible() {
        return isDvr360Visible(get());
    }

    /**
     * Factory {@code AirConditionPanel#initAirConditionDialog} tiers:
     * <ul>
     *   <li>{@code contains("10")} -> 2, high config with dual-zone A/C;</li>
     *   <li>{@code contains 4/5/7/8/9} -> 1, mid config;</li>
     *   <li>{@code contains 1/2/3/6} -> 0, low config.</li>
     * </ul>
     * Unknown/empty type -> 2, matching the factory "auto air-condition" default.
     */
    public static int airConditionProfile(String carType) {
        String value = normalize(carType);
        if (value == null) {
            return 2;
        }
        if (value.contains("10")) {
            return 2;
        }
        if (value.contains("4") || value.contains("5") || value.contains("7")
                || value.contains("8") || value.contains("9")) {
            return 1;
        }
        if (value.contains("1") || value.contains("2") || value.contains("3")
                || value.contains("6")) {
            return 0;
        }
        return 2;
    }

    // ---- testable pure helpers ----------------------------------------------------------------

    /** {@code SettingsConstantsDef.strCA_S311_CarType_N} for an offline config index. */
    public static String mapS311Index(int index) {
        if (index < 0 || index > S311_MAX_INDEX) {
            return null;
        }
        return S311_PREFIX + (index + 1);
    }

    /** Decodes the 16-byte offline config exactly like {@code setCarTypeByOffLine} for S311. */
    public static String parseOffline(byte[] data) {
        if (data == null || data.length < 16) {
            return null;
        }
        boolean allZero = true;
        for (int i = 0; i < 16; i++) {
            if (data[i] != 0) {
                allZero = false;
                break;
            }
        }
        if (allZero) {
            // An unwritten / erased file would otherwise claim CARTYPE_1 (low config) and hide the
            // 环视记录仪 tile, so treat it as "no configuration" rather than guess.
            return null;
        }
        return mapS311Index((data[15] & 255) & 31);
    }

    /** Trims and rejects the property values the factory treats as "not decided". */
    public static String normalize(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        if (trimmed.isEmpty() || "null".equalsIgnoreCase(trimmed)
                || "unknown".equalsIgnoreCase(trimmed) || "未知".equals(trimmed)
                || "-".equals(trimmed) || "0".equals(trimmed)
                || "n/a".equalsIgnoreCase(trimmed) || CARTYPE_UNCONFIGURED.equals(trimmed)) {
            return null;
        }
        return trimmed;
    }

    // ---- plumbing ----------------------------------------------------------------------------

    private static byte[] readOfflineConfig() {
        for (String path : OFFLINE_CANDIDATES) {
            byte[] data = readBytes(path);
            if (data != null) {
                return data;
            }
        }
        return null;
    }

    private static byte[] readBytes(String path) {
        File file = new File(path);
        if (!file.isFile()) {
            return null;
        }
        FileInputStream in = null;
        try {
            in = new FileInputStream(file);
            byte[] buffer = new byte[16];
            int read = 0;
            while (read < buffer.length) {
                int step = in.read(buffer, read, buffer.length - read);
                if (step <= 0) {
                    break;
                }
                read += step;
            }
            if (read < buffer.length) {
                return null;
            }
            return buffer;
        } catch (IOException e) {
            Log.w(TAG, "read " + path + " failed: " + e);
            return null;
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    private static String systemPropertyGet(String key) {
        if (TextUtils.isEmpty(key)) {
            return "";
        }
        try {
            if (sSysPropGet == null) {
                Class<?> sp = Class.forName("android.os.SystemProperties");
                sSysPropGet = sp.getMethod("get", String.class);
            }
            Object value = sSysPropGet.invoke(null, key);
            return value == null ? "" : String.valueOf(value).trim();
        } catch (Throwable t) {
            Log.w(TAG, "SystemProperties.get(" + key + ") failed: " + t);
            return "";
        }
    }

    private static void systemPropertySet(String key, String value) {
        try {
            if (sSysPropSet == null) {
                Class<?> sp = Class.forName("android.os.SystemProperties");
                sSysPropSet = sp.getMethod("set", String.class, String.class);
            }
            sSysPropSet.invoke(null, key, value);
        } catch (Throwable t) {
            // Not fatal: the value still reaches the UI, only the write-back is lost.
            Log.w(TAG, "SystemProperties.set(" + key + "," + value + ") failed: " + t);
        }
    }
}
