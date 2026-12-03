package com.android.systemui.car;

import android.graphics.drawable.Drawable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * One launchable head-unit entry: label, package, optional explicit activity and tile icon.
 * Shared by the desktop grid and the SystemUI rail so both name/locate the same target.
 *
 * <p>Desktop tiles built from installed packages carry the application's own icon in
 * {@link #iconDrawable} and leave {@link #icon} at 0; the factory rail constants keep using the
 * drawable resource id.
 */
public final class CarApp {

    public final String id;
    public final String label;
    public final String pkg;
    public final String cls;
    public final int icon;
    public final Drawable iconDrawable;

    public CarApp(String id, String label, String pkg, String cls, int icon) {
        this(id, label, pkg, cls, icon, null);
    }

    public CarApp(String id, String label, String pkg, String cls, int icon,
            Drawable iconDrawable) {
        this.id = id;
        this.label = label;
        this.pkg = pkg;
        this.cls = cls;
        this.icon = icon;
        this.iconDrawable = iconDrawable;
    }

    public static List<CarApp> list(CarApp... apps) {
        List<CarApp> list = new ArrayList<>();
        Collections.addAll(list, apps);
        return list;
    }
}
