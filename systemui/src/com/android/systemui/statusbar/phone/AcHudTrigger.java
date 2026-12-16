package com.android.systemui.statusbar.phone;

/** Delta fallback for snapshots without an explicit factory wind callback. */
final class AcHudTrigger {

    /** Nothing the plate reacts to changed. */
    static final int NONE = 0;
    /** First sample after start-up: it only establishes the baseline, the plate stays down. */
    static final int BASELINE = 1;
    /** Fan level moved: a manual override, so it also bypasses the high/medium AUTO mute. */
    static final int FAN = 2;
    /** Left/right set point moved while the fan stayed put. */
    static final int SET_POINT = 3;

    static final int WIND_MODE = 4;

    private AcHudTrigger() {}

    static int classify(int previousWind, int wind, float previousLeft, float previousRight,
            float left, float right) {
        if (previousWind == Integer.MIN_VALUE) {
            return BASELINE;
        }
        if (wind != previousWind) {
            return FAN;
        }
        if (Float.compare(left, previousLeft) != 0 || Float.compare(right, previousRight) != 0) {
            return SET_POINT;
        }
        return NONE;
    }
}
