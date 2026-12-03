package com.android.systemui.statusbar.phone;

/**
 * Owns the SystemUI floating-plate mutual exclusion rule.
 *
 * <p>Every plate has the same window type and baseline, so showing a second plate while the
 * first one is still visible produces a ghosted overlap. The gate dismisses only already-created
 * peers and therefore does not eagerly inflate every panel on a cold start.</p>
 */
public final class PlateGate {
    public static final int AIR = 1;
    public static final int VOLUME = 2;
    public static final int BRIGHTNESS = 3;
    public static final int LIGHT = 4;
    public static final int VENTILATE = 5;

    private PlateGate() {
    }

    /** Dismisses all existing floating plates except the plate about to be shown. */
    public static void showOnly(int plate) {
        if (plate != AIR) {
            AirConditionPanel.dismissIfCreated();
        }
        if (plate != VOLUME) {
            WTVolumePanel.dismissIfCreated();
        }
        if (plate != BRIGHTNESS) {
            BrightnessHud.dismissIfCreated();
        }
        if (plate != LIGHT) {
            OptionLightPanel.dismissIfCreated();
        }
        if (plate != VENTILATE) {
            SmartVentilatePanel.dismissIfCreated();
        }
    }

    /** Used when the shade expands because the shade occupies the same visual layer. */
    public static void dismissAll() {
        showOnly(0);
    }
}
