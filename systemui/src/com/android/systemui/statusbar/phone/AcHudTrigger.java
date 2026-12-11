package com.android.systemui.statusbar.phone;

/**
 * Decides whether an incoming air-conditioner state is something the HUD should react to.
 *
 * <p>The factory {@code AirConditionPanel} raises its plate from {@code onAcStatusChanged}: the
 * status manager only forwards a callback when a field actually differs from the last one it
 * parsed, and the panel itself has no "same value" mute, no first-sample mute and no boot
 * warm-up window. This class carries exactly that comparison so the trigger can be unit tested
 * without a binder, a dialog or a car.
 *
 * <p>Kept free of Android types on purpose.
 */
final class AcHudTrigger {

    /** Nothing the plate reacts to changed. */
    static final int NONE = 0;
    /** First sample after start-up: it only establishes the baseline, the plate stays down. */
    static final int BASELINE = 1;
    /** Fan level moved: a manual override, so it also bypasses the high/medium AUTO mute. */
    static final int FAN = 2;
    /** Left/right set point moved while the fan stayed put. */
    static final int SET_POINT = 3;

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
