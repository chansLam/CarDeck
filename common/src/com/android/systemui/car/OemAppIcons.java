package com.android.systemui.car;

import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.text.TextUtils;

import com.android.systemui.R;

import java.util.Collections;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Unified OEM icon resolver for all launchable head-unit apps:
 * <ol>
 *   <li>Explicit package-name mapping to the 136×136 factory {@code ic_oem_*.png} drawables;</li>
 *   <li>Label keyword fallback ({@link #iconResFor(String, String)}) matching longer keywords first
 *       so OEM apps with varying package names still receive crisp factory icons without false hits;</li>
 *   <li>Real non-default {@code PackageManager} icon preserved as-is;</li>
 *   <li>Final fallback: {@link LabelIcon} pure-Canvas glass badge so Android's default green robot
 *       icon never appears anywhere in the launcher or rail.</li>
 * </ol>
 */
public final class OemAppIcons {

    private static final Map<String, Integer> PACKAGE_ICONS;

    private static final class LabelRule {
        final String keywordLower;
        final int resId;

        LabelRule(String keyword, int resId) {
            this.keywordLower = keyword.toLowerCase(Locale.US);
            this.resId = resId;
        }
    }

    /**
     * Ordered longest/most-specific keyword first so e.g. "车辆设置" never collides with "系统设置",
     * and "QQ音乐" hits {@code ic_oem_qqmusic} before generic "音乐".
     */
    private static final LabelRule[] LABEL_RULES = {
            new LabelRule("车辆设置", R.drawable.ic_oem_vehicle),
            new LabelRule("系统设置", R.drawable.ic_oem_gear),
            new LabelRule("行车记录", R.drawable.ic_oem_dvr),
            new LabelRule("qq音乐", R.drawable.ic_oem_qqmusic),
            new LabelRule("qq music", R.drawable.ic_oem_qqmusic),
            new LabelRule("remote", R.drawable.ic_oem_monitor),
            new LabelRule("一点通", R.drawable.ic_oem_applet),
            new LabelRule("工程模式", R.drawable.ic_oem_engineering),
            new LabelRule("环视", R.drawable.ic_oem_dvr),
            new LabelRule("监控", R.drawable.ic_oem_monitor),
            new LabelRule("日志", R.drawable.ic_oem_syslogs),
            new LabelRule("升级", R.drawable.ic_oem_update),
            new LabelRule("更新", R.drawable.ic_oem_update),
            new LabelRule("空调", R.drawable.ic_oem_ac),
            new LabelRule("电台", R.drawable.ic_oem_radio),
            new LabelRule("语音", R.drawable.ic_oem_speech),
            new LabelRule("文件", R.drawable.ic_oem_files),
            new LabelRule("舒适", R.drawable.ic_oem_comfort),
            new LabelRule("氛围", R.drawable.ic_oem_comfort),
            new LabelRule("音乐", R.drawable.ic_oem_music),
            new LabelRule("电话", R.drawable.ic_oem_phone),
            new LabelRule("互联", R.drawable.ic_oem_link),
            new LabelRule("地图", R.drawable.ic_oem_map),
            new LabelRule("导航", R.drawable.ic_oem_map),
    };

    static {
        HashMap<String, Integer> map = new HashMap<String, Integer>(32);
        map.put("com.incall.apps.airconditioner", Integer.valueOf(R.drawable.ic_oem_ac));
        map.put("com.incall.apps.comfortcockpit", Integer.valueOf(R.drawable.ic_oem_comfort));
        map.put("com.incall.apps.vehiclesetting", Integer.valueOf(R.drawable.ic_oem_vehicle));
        map.put("com.incall.apps.setting", Integer.valueOf(R.drawable.ic_oem_gear));
        map.put("com.incall.apps.softmanager", Integer.valueOf(R.drawable.ic_oem_update));
        map.put("com.coagent.update", Integer.valueOf(R.drawable.ic_oem_update));
        map.put("com.incall.apps.filemanager", Integer.valueOf(R.drawable.ic_oem_files));
        map.put("com.incall.apps.btphone", Integer.valueOf(R.drawable.ic_oem_phone));
        map.put("com.incall.apps.callcenter", Integer.valueOf(R.drawable.ic_oem_phone));
        map.put("com.coagent.dvr", Integer.valueOf(R.drawable.ic_oem_dvr));
        map.put("com.coagent.tool", Integer.valueOf(R.drawable.ic_oem_engineering));
        map.put("com.eryanet.vlink", Integer.valueOf(R.drawable.ic_oem_link));
        map.put("com.wt.music", Integer.valueOf(R.drawable.ic_oem_qqmusic));
        map.put("com.tencent.qqmusiccar", Integer.valueOf(R.drawable.ic_oem_qqmusic));
        map.put("com.tencent.wecarnews", Integer.valueOf(R.drawable.ic_oem_radio));
        map.put("com.tencent.wecarspeech", Integer.valueOf(R.drawable.ic_oem_speech));
        map.put("com.autonavi.amapauto", Integer.valueOf(R.drawable.ic_oem_map));
        map.put("com.coagent.logs", Integer.valueOf(R.drawable.ic_oem_syslogs));
        map.put("com.incall.apps.remote.monitor", Integer.valueOf(R.drawable.ic_oem_monitor));
        PACKAGE_ICONS = Collections.unmodifiableMap(map);
    }

    private OemAppIcons() {
    }

    /** Returns the explicit package-name drawable resource id for {@code pkg}, or {@code 0} if unmapped. */
    public static int iconResFor(String pkg) {
        if (TextUtils.isEmpty(pkg)) {
            return 0;
        }
        Integer res = PACKAGE_ICONS.get(pkg);
        return res != null ? res.intValue() : 0;
    }

    /**
     * Returns an OEM drawable resource id by checking {@code pkg} first and then falling back to
     * longest-keyword-first case-insensitive matching against {@code label}. Returns {@code 0}
     * if neither matches.
     */
    public static int iconResFor(String pkg, String label) {
        int byPkg = iconResFor(pkg);
        if (byPkg != 0) {
            return byPkg;
        }
        if (TextUtils.isEmpty(label)) {
            return 0;
        }
        String lower = label.trim().toLowerCase(Locale.US);
        if (lower.isEmpty()) {
            return 0;
        }
        for (LabelRule rule : LABEL_RULES) {
            if (lower.contains(rule.keywordLower)) {
                return rule.resId;
            }
        }
        return 0;
    }

    /** Loads the OEM drawable for {@code pkg}, or {@code null} if unmapped or unavailable. */
    @SuppressWarnings("deprecation")
    public static Drawable loadIcon(Context context, String pkg) {
        return loadIcon(context, pkg, null);
    }

    /** Loads the OEM drawable for {@code pkg}/{@code label}, or {@code null} if unmapped. */
    @SuppressWarnings("deprecation")
    public static Drawable loadIcon(Context context, String pkg, String label) {
        if (context == null) {
            return null;
        }
        int resId = iconResFor(pkg, label);
        if (resId == 0) {
            return null;
        }
        try {
            return context.getResources().getDrawable(resId);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Alias for {@link #loadIcon(Context, String)}. */
    public static Drawable loadDrawable(Context context, String pkg) {
        return loadIcon(context, pkg);
    }

    /**
     * Resolves a guaranteed non-default icon for any app:
     * <ol>
     *   <li>Explicit package mapping (always wins for factory apps);</li>
     *   <li>Real non-default {@code pmIcon} from {@link PackageManager};</li>
     *   <li>Label keyword OEM fallback (when {@code pmIcon} is null or Android's default green robot);</li>
     *   <li>{@link LabelIcon} Canvas glass badge (never returns null or the default green robot).</li>
     * </ol>
     */
    @SuppressWarnings("deprecation")
    public static Drawable resolve(Context context, String pkg, String label, Drawable pmIcon) {
        int pkgRes = iconResFor(pkg);
        if (pkgRes != 0 && context != null) {
            try {
                Drawable oem = context.getResources().getDrawable(pkgRes);
                if (oem != null) {
                    return oem;
                }
            } catch (Throwable ignored) {
                // fall through
            }
        }
        boolean isDefault = isDefaultActivityIcon(context, pmIcon);
        if (pmIcon != null && !isDefault) {
            return pmIcon;
        }
        int labelRes = iconResFor(null, label);
        if (labelRes != 0 && context != null) {
            try {
                Drawable oemByLabel = context.getResources().getDrawable(labelRes);
                if (oemByLabel != null) {
                    return oemByLabel;
                }
            } catch (Throwable ignored) {
                // fall through to LabelIcon
            }
        }
        return new LabelIcon(pkg, label);
    }

    /** Returns true when {@code icon} is null or matches {@link PackageManager#getDefaultActivityIcon()}. */
    public static boolean isDefaultActivityIcon(Context context, Drawable icon) {
        if (icon == null) {
            return true;
        }
        if (context == null) {
            return false;
        }
        try {
            PackageManager pm = context.getPackageManager();
            if (pm == null) {
                return false;
            }
            Drawable def = pm.getDefaultActivityIcon();
            if (def == null) {
                return false;
            }
            if (icon == def) {
                return true;
            }
            Drawable.ConstantState csIcon = icon.getConstantState();
            Drawable.ConstantState csDef = def.getConstantState();
            if (csIcon != null && csDef != null && csIcon.equals(csDef)) {
                return true;
            }
            if (icon instanceof BitmapDrawable && def instanceof BitmapDrawable) {
                Bitmap b1 = ((BitmapDrawable) icon).getBitmap();
                Bitmap b2 = ((BitmapDrawable) def).getBitmap();
                if (b1 != null && b2 != null) {
                    if (b1 == b2 || b1.sameAs(b2)) {
                        return true;
                    }
                    if (samePixels(b1, b2)) {
                        return true;
                    }
                }
            }
            // Android / Robolectric: two fresh instances loaded from the same framework
            // sym_def_app_icon resource have identical intrinsic bounds and class (e.g.
            // NinePatchDrawable / VectorDrawable / BitmapDrawable with null/stub bitmap).
            if (icon.getClass() == def.getClass()
                    && icon.getIntrinsicWidth() == def.getIntrinsicWidth()
                    && icon.getIntrinsicHeight() == def.getIntrinsicHeight()
                    && sameFrameworkDefaultDrawable(icon, def)) {
                return true;
            }
        } catch (Throwable ignored) {
            // Treat as non-default if PM check fails.
        }
        return false;
    }

    private static boolean samePixels(Bitmap b1, Bitmap b2) {
        int w = b1.getWidth();
        int h = b1.getHeight();
        if (w <= 0 || h <= 0 || w != b2.getWidth() || h != b2.getHeight() || w > 256 || h > 256) {
            return false;
        }
        int[] p1 = new int[w * h];
        int[] p2 = new int[w * h];
        b1.getPixels(p1, 0, w, 0, 0, w, h);
        b2.getPixels(p2, 0, w, 0, 0, w, h);
        boolean anyNonZero = false;
        for (int i = 0; i < p1.length; i++) {
            if (p1[i] != p2[i]) {
                return false;
            }
            if (p1[i] != 0) {
                anyNonZero = true;
            }
        }
        return anyNonZero;
    }

    /**
     * Checks Robolectric/framework resource-origin identity when {@link Drawable#getConstantState()}
     * returns distinct instances for {@code android.R.drawable.sym_def_app_icon}.
     */
    private static boolean sameFrameworkDefaultDrawable(Drawable icon, Drawable def) {
        if (icon instanceof android.graphics.drawable.ColorDrawable) {
            return ((android.graphics.drawable.ColorDrawable) icon).getColor()
                    == ((android.graphics.drawable.ColorDrawable) def).getColor()
                    && ((android.graphics.drawable.ColorDrawable) def).getColor() == 0;
        }
        try {
            Class<?> shadows = Class.forName("org.robolectric.Shadows");
            Object s1 = shadows.getMethod("shadowOf", Drawable.class).invoke(null, icon);
            Object s2 = shadows.getMethod("shadowOf", Drawable.class).invoke(null, def);
            if (s1 != null && s2 != null) {
                Object r1 = s1.getClass().getMethod("getCreatedFromResId").invoke(s1);
                Object r2 = s2.getClass().getMethod("getCreatedFromResId").invoke(s2);
                if (r1 instanceof Integer && r1.equals(r2) && ((Integer) r1).intValue() != 0) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
            // Not running under Robolectric.
        }
        return false;
    }

    /** Unmodifiable view of the explicit package-to-drawable mapping (primarily for tests). */
    public static Map<String, Integer> allMappings() {
        return PACKAGE_ICONS;
    }
}
