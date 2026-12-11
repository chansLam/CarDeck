package com.android.systemui.ui;

import android.content.ContentResolver;
import android.content.Context;
import android.database.ContentObserver;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.provider.Settings;

import com.android.systemui.core.ui.ThemeGradient;

import java.lang.reflect.Method;
import java.util.Calendar;

/**
 * Cockpit theme registry for CarDeck.
 *
 * <p>Three factory themes ({@link #THEME_CLASSIC}, {@link #THEME_SPORT}, {@link #THEME_SIMPLE}),
 * each with Day and Night palettes. By default ({@link #KEY_THEME_FOLLOW_FACTORY} = {@code 1}),
 * active theme follows the head unit's driving-mode theme protocol ({@code incall.setting.service}
 * {@code getTheme()}, {@link #KEY_HU_THEME}, {@link #KEY_THEME_MONITOR}, mapping
 * {@code 1=经典, 2=运动, 3=简约}) just like the factory launcher; manual selection persists in
 * {@link #KEY_THEME_ID} ({@code 0..2}) and sets {@link #KEY_THEME_FOLLOW_FACTORY} to {@code 0}.
 * In {@link #MODE_AUTO}, day/night follows the head unit's headlight theme keys
 * ({@link #KEY_COAGENT_THEME} / {@link #KEY_COAGENT_THEME_FACTORY}) when set, otherwise falls back
 * to local hour.
 */
public final class CarDeckTheme {

    public static final String KEY_THEME_ID = "cardeck_theme_id";
    /** {@code 1} (default): follow factory driving-mode theme; {@code 0}: use manual {@link #KEY_THEME_ID}. */
    public static final String KEY_THEME_FOLLOW_FACTORY = "cardeck_theme_follow_factory";
    public static final String KEY_THEME_MODE = "cardeck_theme_mode";
    public static final String KEY_COAGENT_THEME = "coagent_theme_mode";
    /** Factory S311 headlight day/night key ({@code "NightTheme"} / {@code "DayTheme"}). */
    public static final String KEY_COAGENT_THEME_FACTORY = "coagent_theme";
    /** Factory S311 driving-mode theme key ({@code 1=经典, 2=运动, 3=简约}). */
    public static final String KEY_HU_THEME = "HU_THEME";
    /** Factory S311 secondary driving-mode theme key ({@code 1=经典, 2=运动, 3=简约}). */
    public static final String KEY_THEME_MONITOR = "ThemeMonitorKey";

    private static final String FACTORY_SETTING_SERVICE = "incall.setting.service";
    private static final String FACTORY_SETTING_IFACE =
            "com.incall.apps.service.setting.ISettingService";
    private static final int TX_FACTORY_GET_THEME = 4;

    public static final String MODE_AUTO = "auto";
    public static final String MODE_DAY = "day";
    public static final String MODE_NIGHT = "night";

    public static final String COAGENT_DAY = "day";
    public static final String COAGENT_NIGHT = "night";

    /** Factory theme IDs (preserve Settings values 0 / 1 / 2). */
    public static final int THEME_CLASSIC = 0;
    public static final int THEME_SPORT = 1;
    public static final int THEME_SIMPLE = 2;

    public static final int THEME_COUNT = 3;

    /** Hour window (local time) considered daytime when mode is {@link #MODE_AUTO} without headlight key. */
    public static final int AUTO_DAY_START_HOUR = 6;
    public static final int AUTO_DAY_END_HOUR = 18;

    public static final String[] THEME_NAMES = {
            "经典",
            "运动",
            "简约",
    };

    public static final String[] MODE_KEYS = {
            MODE_AUTO,
            MODE_DAY,
            MODE_NIGHT,
    };

    public static final String[] MODE_NAMES = {
            "环境光",
            "日间",
            "夜间",
    };

    /** Semantic status colors (theme-invariant per style-ref.md). */
    public static final int SEMANTIC_OK = 0xFF3DD68C;
    public static final int SEMANTIC_WARN = 0xFFF2B33D;
    public static final int SEMANTIC_DANGER = 0xFFF25555;
    public static final int SEMANTIC_INFO = 0xFF4A86B9;

    /** Returns the active accent color: {@code accentBright} only at night, falling back to {@code accent} in day mode. */
    public static int activeAccent(Palette palette) {
        if (palette == null) return SEMANTIC_INFO;
        return palette.night ? palette.accentBright : palette.accent;
    }

    /** Returns the display name for a theme mode key ({@code auto/day/night}). */
    public static String modeDisplayName(String mode) {
        String norm = normalizeMode(mode);
        for (int i = 0; i < MODE_KEYS.length; i++) {
            if (MODE_KEYS[i].equals(norm)) {
                return MODE_NAMES[i];
            }
        }
        return MODE_NAMES[0];
    }

    /** Returns the display name for a theme id ({@code 0..2}). */
    public static String themeDisplayName(int themeId) {
        return THEME_NAMES[normalizeThemeId(themeId)];
    }

    /**
     * Immutable color tokens and single-pass {@link ThemeGradient} spec for one
     * {@code (theme, day/night)} pair.
     */
    public static final class Palette {
        public final int id;
        public final int themeId;
        public final boolean night;
        public final String name;
        public final ThemeGradient gradient;

        public final int glassTint;
        public final int cardFill;
        public final int cardStroke;
        public final int cardSheenTop;
        public final int chipFill;
        public final int textPrimary;
        public final int textSecondary;
        public final int textMuted;
        public final int carArtStroke;
        public final int accent;
        public final int accentBright;
        public final int accentSoft;
        public final int statusInk;
        public final int statusInkSub;
        public final int markerActive;
        public final int markerInactive;

        Palette(int id, boolean night, String name,
                ThemeGradient gradient,
                int glassTint,
                int cardFill, int cardStroke, int cardSheenTop, int chipFill,
                int textPrimary, int textSecondary, int textMuted, int carArtStroke,
                int accent, int accentBright, int accentSoft, int statusInk, int statusInkSub,
                int markerActive, int markerInactive) {
            this.id = id;
            this.themeId = id;
            this.night = night;
            this.name = name;
            this.gradient = gradient;
            this.glassTint = glassTint;
            this.cardFill = cardFill;
            this.cardStroke = cardStroke;
            this.cardSheenTop = cardSheenTop;
            this.chipFill = chipFill;
            this.textPrimary = textPrimary;
            this.textSecondary = textSecondary;
            this.textMuted = textMuted;
            this.carArtStroke = carArtStroke;
            this.accent = accent;
            this.accentBright = accentBright;
            this.accentSoft = accentSoft;
            this.statusInk = statusInk;
            this.statusInkSub = statusInkSub;
            this.markerActive = markerActive;
            this.markerInactive = markerInactive;
        }
    }

    // ---- Shared monochrome glass & ink constants ----
    /** Day frosted glass tint: black 18% (0x2E = 46/255). 与背景暗图统一，避免灰白卡片浮在暗底上。 */
    public static final int TINT_DAY = 0x2E000000;
    /** Night frosted glass tint: black 18% (0x2E = 46/255). */
    public static final int TINT_NIGHT = 0x2E000000;
    private static final int TEXT_SECONDARY_DAY = 0xCCE6EDF5;
    private static final int TEXT_SECONDARY_NIGHT = 0xCCE6EDF5;
    private static final int TEXT_MUTED_DAY = 0xA6DCE6F2;
    private static final int TEXT_MUTED_NIGHT = 0xA6DCE6F2;
    private static final int CAR_ART_STROKE_DAY = 0x59FFFFFF;
    private static final int CAR_ART_STROKE_NIGHT = 0x59FFFFFF;

    // ---- Factory WT-Launcher exact gradients (Night = factory pixels, Day = same hue, S*0.55, L 0.90/0.84/0.76) ----
    // Classic (0): Linear 135° diagonal (top-center -> bottom-right), accent #4A86B9
    private static final ThemeGradient CLASSIC_GRADIENT_DAY = ThemeGradient.linear(
            135f,
            new ThemeGradient.Stop(0f, 0xFFE0E6EB),
            new ThemeGradient.Stop(0.5f, 0xFFD7D5D6),
            new ThemeGradient.Stop(1f, 0xFFD2B1B7));
    private static final ThemeGradient CLASSIC_GRADIENT_NIGHT = ThemeGradient.linear(
            135f,
            new ThemeGradient.Stop(0f, 0xFF4880B1),
            new ThemeGradient.Stop(0.5f, 0xFF2B2728),
            new ThemeGradient.Stop(1f, 0xFF9C3548));

    // Sport (1): Radial from bottom-center (0.5, 1.0) to top/edges, accent #B73F0B
    private static final ThemeGradient SPORT_GRADIENT_DAY = ThemeGradient.radial(
            0.5f, 1.0f,
            new ThemeGradient.Stop(0f, 0xFFF2E1D9),
            new ThemeGradient.Stop(0.5f, 0xFFE4D1C8),
            new ThemeGradient.Stop(1f, 0xFFC2C2C2));
    private static final ThemeGradient SPORT_GRADIENT_NIGHT = ThemeGradient.radial(
            0.5f, 1.0f,
            new ThemeGradient.Stop(0f, 0xFFB9400A),
            new ThemeGradient.Stop(0.5f, 0xFF73351A),
            new ThemeGradient.Stop(1f, 0xFF050505));

    // Simple (2): Linear 90° vertical (top -> bottom), accent #096683
    private static final ThemeGradient SIMPLE_GRADIENT_DAY = ThemeGradient.linear(
            90f,
            new ThemeGradient.Stop(0f, 0xFFD9ECF2),
            new ThemeGradient.Stop(0.5f, 0xFFC4D5E8),
            new ThemeGradient.Stop(1f, 0xFFA5BBDF));
    private static final ThemeGradient SIMPLE_GRADIENT_NIGHT = ThemeGradient.linear(
            90f,
            new ThemeGradient.Stop(0f, 0xFF096784),
            new ThemeGradient.Stop(0.5f, 0xFF051930),
            new ThemeGradient.Stop(1f, 0xFF020B1A));

    // ------------------------------------------------------------------ Classic (0): Steel/Cobalt Blue #4A86B9
    // accent=#4A86B9, accentBright=#76A4CA (+12% L), accentSoft=#334A86B9 (20% alpha)
    private static final Palette CLASSIC_DAY = new Palette(
            THEME_CLASSIC, false, "经典·日间",
            CLASSIC_GRADIENT_DAY,
            TINT_DAY,
            TINT_DAY, 0x47FFFFFF, 0x8CFFFFFF, 0x1F141820,
            0xFFF2F6FC, TEXT_SECONDARY_DAY, TEXT_MUTED_DAY, CAR_ART_STROKE_DAY,
            0xFF4A86B9, 0xFF76A4CA, 0x334A86B9, 0xFFF4F7FC, TEXT_SECONDARY_NIGHT,
            0xFF4A86B9, 0x4D0E141E
    );

    private static final Palette CLASSIC_NIGHT = new Palette(
            THEME_CLASSIC, true, "经典·夜间",
            CLASSIC_GRADIENT_NIGHT,
            TINT_NIGHT,
            TINT_NIGHT, 0x38FFFFFF, 0x59FFFFFF, 0x24FFFFFF,
            0xFFF4F7FC, TEXT_SECONDARY_NIGHT, TEXT_MUTED_NIGHT, CAR_ART_STROKE_NIGHT,
            0xFF4A86B9, 0xFF76A4CA, 0x334A86B9, 0xFFF4F7FC, TEXT_SECONDARY_NIGHT,
            0xFF76A4CA, 0x4DFFFFFF
    );

    // ------------------------------------------------------------------ Sport (1): Flame Orange #B73F0B
    // accent=#B73F0B, accentBright=#F1530F (+12% L), accentSoft=#33B73F0B (20% alpha)
    private static final Palette SPORT_DAY = new Palette(
            THEME_SPORT, false, "运动·日间",
            SPORT_GRADIENT_DAY,
            TINT_DAY,
            TINT_DAY, 0x47FFFFFF, 0x8CFFFFFF, 0x1F1A1410,
            0xFFF5F7FA, TEXT_SECONDARY_DAY, TEXT_MUTED_DAY, CAR_ART_STROKE_DAY,
            0xFFB73F0B, 0xFFF1530F, 0x33B73F0B, 0xFFF7F4EE, TEXT_SECONDARY_NIGHT,
            0xFFB73F0B, 0x4D14110E
    );

    private static final Palette SPORT_NIGHT = new Palette(
            THEME_SPORT, true, "运动·夜间",
            SPORT_GRADIENT_NIGHT,
            TINT_NIGHT,
            TINT_NIGHT, 0x38FFFFFF, 0x59FFFFFF, 0x24FFFFFF,
            0xFFF7F4EE, TEXT_SECONDARY_NIGHT, TEXT_MUTED_NIGHT, CAR_ART_STROKE_NIGHT,
            0xFFB73F0B, 0xFFF1530F, 0x33B73F0B, 0xFFF7F4EE, TEXT_SECONDARY_NIGHT,
            0xFFF1530F, 0x4DFFFFFF
    );

    // ------------------------------------------------------------------ Simple (2): Deep Teal #096683
    // accent=#096683, accentBright=#0D93BC (+12% L), accentSoft=#33096683 (20% alpha)
    private static final Palette SIMPLE_DAY = new Palette(
            THEME_SIMPLE, false, "简约·日间",
            SIMPLE_GRADIENT_DAY,
            TINT_DAY,
            TINT_DAY, 0x47FFFFFF, 0x8CFFFFFF, 0x1F0E1820,
            0xFFF2F7FA, TEXT_SECONDARY_DAY, TEXT_MUTED_DAY, CAR_ART_STROKE_DAY,
            0xFF096683, 0xFF0D93BC, 0x33096683, 0xFFF4F7FC, TEXT_SECONDARY_NIGHT,
            0xFF096683, 0x4D0E141E
    );

    private static final Palette SIMPLE_NIGHT = new Palette(
            THEME_SIMPLE, true, "简约·夜间",
            SIMPLE_GRADIENT_NIGHT,
            TINT_NIGHT,
            TINT_NIGHT, 0x38FFFFFF, 0x59FFFFFF, 0x24FFFFFF,
            0xFFF4F7FC, TEXT_SECONDARY_NIGHT, TEXT_MUTED_NIGHT, CAR_ART_STROKE_NIGHT,
            0xFF096683, 0xFF0D93BC, 0x33096683, 0xFFF4F7FC, TEXT_SECONDARY_NIGHT,
            0xFF0D93BC, 0x4DFFFFFF
    );

    private static final Palette[][] PALETTES = {
            { CLASSIC_DAY, CLASSIC_NIGHT },
            { SPORT_DAY, SPORT_NIGHT },
            { SIMPLE_DAY, SIMPLE_NIGHT },
    };

    private CarDeckTheme() {}

    /** Clears all cached gradient {@link android.graphics.Shader} instances across all themes. */
    public static void clearGradientCaches() {
        for (int i = 0; i < PALETTES.length; i++) {
            PALETTES[i][0].gradient.clearCache();
            PALETTES[i][1].gradient.clearCache();
        }
    }

    /** Clamps any integer into {@code [0, THEME_COUNT - 1]}. */
    public static int normalizeThemeId(int rawId) {
        return (rawId >= 0 && rawId < THEME_COUNT) ? rawId : THEME_CLASSIC;
    }

    /** Normalizes any mode string into {@link #MODE_AUTO}, {@link #MODE_DAY}, or {@link #MODE_NIGHT}. */
    public static String normalizeMode(String raw) {
        if (MODE_DAY.equalsIgnoreCase(raw)) return MODE_DAY;
        if (MODE_NIGHT.equalsIgnoreCase(raw)) return MODE_NIGHT;
        return MODE_AUTO;
    }

    /** Resolves whether night mode is active for the given mode string and hour-of-day (0..23). */
    public static boolean isNight(String mode, int hourOfDay) {
        String normalized = normalizeMode(mode);
        if (MODE_DAY.equals(normalized)) return false;
        if (MODE_NIGHT.equals(normalized)) return true;
        return hourOfDay < AUTO_DAY_START_HOUR || hourOfDay >= AUTO_DAY_END_HOUR;
    }

    /** Direct palette lookup by theme id and day/night flag. */
    public static Palette palette(int themeId, boolean night) {
        int id = normalizeThemeId(themeId);
        return PALETTES[id][night ? 1 : 0];
    }

    /** Maps factory S311 theme index ({@code 1=经典, 2=运动, 3=简约}) to CarDeck theme id ({@code 0..2}), or {@code -1}. */
    public static int factoryThemeToCarDeckId(int factoryTheme) {
        if (factoryTheme == 1) return THEME_CLASSIC;
        if (factoryTheme == 2) return THEME_SPORT;
        if (factoryTheme == 3) return THEME_SIMPLE;
        return -1;
    }

    /** Returns true when active theme follows the head unit's driving-mode theme (default true). */
    public static boolean isFollowFactoryTheme(Context context) {
        if (context == null) return true;
        return CarDeckSettings.getInt(context, KEY_THEME_FOLLOW_FACTORY, 1) != 0;
    }

    /** Enables or disables following the head unit's driving-mode theme. */
    public static void setFollowFactoryTheme(Context context, boolean follow) {
        if (context == null) return;
        CarDeckSettings.putInt(context, KEY_THEME_FOLLOW_FACTORY, follow ? 1 : 0);
        clearGradientCaches();
    }

    /**
     * Resolves the factory driving-mode theme id ({@code 0..2}) from {@code incall.setting.service}
     * ({@code getTheme()}), {@link #KEY_HU_THEME}, or {@link #KEY_THEME_MONITOR}, returning
     * {@code -1} when unavailable (e.g. on an emulator or non-S311 ROM).
     */
    public static int resolveFactoryThemeId(Context context) {
        int binderRaw = queryFactoryThemeViaBinder();
        int hu = 0;
        int monitor = 0;
        if (context != null) {
            try {
                hu = CarDeckSettings.getInt(context, KEY_HU_THEME, 0);
                monitor = CarDeckSettings.getInt(context, KEY_THEME_MONITOR, 0);
            } catch (Throwable ignored) {
            }
        }
        if (!hasFactoryThemeSignal(binderRaw, hu, monitor)) {
            return -1;
        }
        int manual = context == null ? THEME_CLASSIC
                : normalizeThemeId(CarDeckSettings.getInt(context, KEY_THEME_ID, THEME_CLASSIC));
        return followedThemeId(binderRaw, hu, monitor, manual);
    }

    /**
     * Theme to show while following the head unit. A positive code outside
     * {@code 1=经典, 2=运动, 3=简约} is a driving mode with no artwork of its own
     * (the mode that sits between 运动 and 经典). That mode always lands on classic,
     * even when another source still holds the theme the driver just left.
     * A raw value of {@code 0} means that source did not answer.
     */
    public static int followedThemeId(int binderRaw, int settingsHu, int settingsMonitor,
            int manualId) {
        if (isUnmappedDrivingMode(binderRaw) || isUnmappedDrivingMode(settingsHu)
                || isUnmappedDrivingMode(settingsMonitor)) {
            return THEME_CLASSIC;
        }
        int mapped = factoryThemeToCarDeckId(binderRaw);
        if (mapped >= 0) {
            return mapped;
        }
        mapped = factoryThemeToCarDeckId(settingsHu);
        if (mapped >= 0) {
            return mapped;
        }
        mapped = factoryThemeToCarDeckId(settingsMonitor);
        if (mapped >= 0) {
            return mapped;
        }
        return normalizeThemeId(manualId);
    }

    /** Positive factory code that is not classic / sport / simple. */
    public static boolean isUnmappedDrivingMode(int raw) {
        return raw > 0 && factoryThemeToCarDeckId(raw) < 0;
    }

    private static boolean hasFactoryThemeSignal(int binderRaw, int settingsHu, int settingsMonitor) {
        return binderRaw > 0 || settingsHu > 0 || settingsMonitor > 0;
    }

    private static volatile IBinder sFactorySettingBinder;
    private static final long FACTORY_THEME_TTL_MS = 5_000L;
    private static volatile int sCachedFactoryTheme;
    private static volatile long sCachedFactoryThemeAtMs;

    /** Clears cached factory theme binder/result (called on theme change or tests). */
    public static void invalidateFactoryThemeCache() {
        sCachedFactoryThemeAtMs = 0L;
    }

    private static int queryFactoryThemeViaBinder() {
        long now = android.os.SystemClock.uptimeMillis();
        long cachedAt = sCachedFactoryThemeAtMs;
        if (cachedAt != 0L && (now - cachedAt) >= 0L && (now - cachedAt) < FACTORY_THEME_TTL_MS) {
            return sCachedFactoryTheme;
        }
        Parcel data = null;
        Parcel reply = null;
        try {
            IBinder binder = sFactorySettingBinder;
            if (binder == null || !binder.isBinderAlive()) {
                binder = com.android.systemui.core.ipc.HiddenApiBridge.getService(FACTORY_SETTING_SERVICE);
                sFactorySettingBinder = binder;
            }
            if (binder == null) {
                sCachedFactoryTheme = 0;
                sCachedFactoryThemeAtMs = now;
                return 0;
            }
            data = Parcel.obtain();
            reply = Parcel.obtain();
            data.writeInterfaceToken(FACTORY_SETTING_IFACE);
            if (!binder.transact(TX_FACTORY_GET_THEME, data, reply, 0)) {
                sCachedFactoryTheme = 0;
                sCachedFactoryThemeAtMs = now;
                return 0;
            }
            reply.readException();
            int result = reply.readInt();
            sCachedFactoryTheme = result;
            sCachedFactoryThemeAtMs = now;
            return result;
        } catch (Throwable ignored) {
            sFactorySettingBinder = null;
            sCachedFactoryTheme = 0;
            sCachedFactoryThemeAtMs = now;
            return 0;
        } finally {
            if (data != null) {
                try { data.recycle(); } catch (Throwable ignored) {}
            }
            if (reply != null) {
                try { reply.recycle(); } catch (Throwable ignored) {}
            }
        }
    }

    /**
     * Reads the active theme id ({@code 0..2}). When {@link #isFollowFactoryTheme(Context)} is
     * enabled and the head unit exposes a driving-mode code. Codes {@code 1..3} map to
     * classic / sport / simple. Any other positive code is a mode with no theme and resolves
     * to classic, so it does not keep the theme of the mode the driver just left.
     * When no factory code is available, falls back to {@link #KEY_THEME_ID}.
     */
    public static int getThemeId(Context context) {
        if (context == null) return THEME_CLASSIC;
        if (isFollowFactoryTheme(context)) {
            int manual = normalizeThemeId(CarDeckSettings.getInt(context, KEY_THEME_ID, THEME_CLASSIC));
            int hu = 0;
            int monitor = 0;
            try {
                hu = CarDeckSettings.getInt(context, KEY_HU_THEME, 0);
                monitor = CarDeckSettings.getInt(context, KEY_THEME_MONITOR, 0);
            } catch (Throwable ignored) {
            }
            return followedThemeId(queryFactoryThemeViaBinder(), hu, monitor, manual);
        }
        return normalizeThemeId(CarDeckSettings.getInt(context, KEY_THEME_ID, THEME_CLASSIC));
    }

    /** Writes a manual {@link #KEY_THEME_ID} selection (turns off driving-mode auto-follow). */
    public static void setThemeId(Context context, int themeId) {
        if (context == null) return;
        CarDeckSettings.putInt(context, KEY_THEME_FOLLOW_FACTORY, 0);
        CarDeckSettings.putInt(context, KEY_THEME_ID, normalizeThemeId(themeId));
        clearGradientCaches();
    }

    /** Reads {@link #KEY_THEME_MODE} from CarDeck settings. */
    public static String getThemeMode(Context context) {
        if (context == null) return MODE_AUTO;
        return normalizeMode(CarDeckSettings.getString(context, KEY_THEME_MODE));
    }

    /** Alias for {@link #getThemeMode(Context)}. */
    public static String getMode(Context context) {
        return getThemeMode(context);
    }

    /** Writes {@link #KEY_THEME_MODE} to CarDeck settings. */
    public static void setThemeMode(Context context, String mode) {
        if (context == null) return;
        CarDeckSettings.putString(context, KEY_THEME_MODE, normalizeMode(mode));
        clearGradientCaches();
    }

    /** Alias for {@link #setThemeMode(Context, String)}. */
    public static void setMode(Context context, String mode) {
        setThemeMode(context, mode);
    }

    /** Resolves whether night mode is active using theme mode, headlight key, or local hour. */
    public static boolean isNight(Context context, int fallbackHour) {
        String mode = getThemeMode(context);
        if (MODE_DAY.equals(mode)) return false;
        if (MODE_NIGHT.equals(mode)) return true;
        if (context != null) {
            try {
                String coagent = CarDeckSettings.getString(context, KEY_COAGENT_THEME);
                if (COAGENT_DAY.equalsIgnoreCase(coagent)) return false;
                if (COAGENT_NIGHT.equalsIgnoreCase(coagent)) return true;
                String factoryTheme = CarDeckSettings.getString(context, KEY_COAGENT_THEME_FACTORY);
                if ("NightTheme".equalsIgnoreCase(factoryTheme)) return true;
                if ("DayTheme".equalsIgnoreCase(factoryTheme)) return false;
            } catch (Throwable ignored) {}
        }
        return fallbackHour < AUTO_DAY_START_HOUR || fallbackHour >= AUTO_DAY_END_HOUR;
    }

    /** Computes local hour-of-day (0..23) without allocating a {@link Calendar} instance. */
    public static int currentLocalHourOfDay() {
        long now = System.currentTimeMillis();
        long localMs = now + java.util.TimeZone.getDefault().getOffset(now);
        long dayMs = localMs % 86_400_000L;
        if (dayMs < 0L) {
            dayMs += 86_400_000L;
        }
        return (int) (dayMs / 3_600_000L);
    }

    /** Resolves the active {@link Palette} for the current clock / headlight state. */
    public static Palette current(Context context) {
        return current(context, currentLocalHourOfDay());
    }

    /** Resolves the active {@link Palette} for an explicit hour-of-day (deterministic for tests). */
    public static Palette current(Context context, int hourOfDay) {
        int id = getThemeId(context);
        boolean night = isNight(context, hourOfDay);
        return palette(id, night);
    }

    /** Listener notified on the main thread whenever theme id or day/night mode changes. */
    public interface Listener {
        void onThemeChanged(Palette palette);
    }

    /** Lifecycle-managed observer watching theme id, theme mode, and headlight day/night keys. */
    public static final class Watcher {
        private final Context mContext;
        private final ContentObserver mObserver;
        private boolean mStarted;

        Watcher(Context context, Handler handler, final Runnable onChange) {
            mContext = context.getApplicationContext() != null
                    ? context.getApplicationContext() : context;
            Handler h = handler != null ? handler : new Handler(Looper.getMainLooper());
            mObserver = new ContentObserver(h) {
                @Override
                public void onChange(boolean selfChange) {
                    invalidateFactoryThemeCache();
                    clearGradientCaches();
                    if (onChange != null) {
                        onChange.run();
                    }
                }
            };
        }

        public void start() {
            if (mStarted) return;
            mStarted = true;
            registerThemeObservers(mContext, mObserver);
        }

        public void stop() {
            if (!mStarted) return;
            mStarted = false;
            com.android.systemui.core.perf.MainThreadAndObservers
                    .unregisterObserverSafe(mContext, mObserver);
        }
    }

    private static void registerThemeObservers(Context context, ContentObserver observer) {
        try {
            CarDeckSettings.registerObserver(context, KEY_THEME_ID, observer);
            CarDeckSettings.registerObserver(context, KEY_THEME_FOLLOW_FACTORY, observer);
            CarDeckSettings.registerObserver(context, KEY_THEME_MODE, observer);
            CarDeckSettings.registerObserver(context, KEY_COAGENT_THEME, observer);
            CarDeckSettings.registerObserver(context, KEY_COAGENT_THEME_FACTORY, observer);
            CarDeckSettings.registerObserver(context, KEY_HU_THEME, observer);
            CarDeckSettings.registerObserver(context, KEY_THEME_MONITOR, observer);
        } catch (Throwable ignored) {}
    }

    /** Creates a {@link Watcher} (call {@link Watcher#start()} / {@link Watcher#stop()}). */
    public static Watcher watch(Context context, Handler handler, Runnable onChange) {
        return new Watcher(context, handler, onChange);
    }

    /** Registers and starts a {@link ContentObserver} watching theme settings keys. */
    public static ContentObserver watch(final Context context, final Listener listener) {
        if (context == null || listener == null) return null;
        ContentObserver observer = new ContentObserver(
                com.android.systemui.core.perf.MainThreadAndObservers.mainHandler()) {
            @Override
            public void onChange(boolean selfChange) {
                invalidateFactoryThemeCache();
                clearGradientCaches();
                listener.onThemeChanged(current(context));
            }
        };
        registerThemeObservers(context, observer);
        return observer;
    }

    /** Unregisters a watcher previously returned by {@link #watch(Context, Listener)}. */
    public static void unwatch(Context context, ContentObserver observer) {
        com.android.systemui.core.perf.MainThreadAndObservers
                .unregisterObserverSafe(context, observer);
    }
}
