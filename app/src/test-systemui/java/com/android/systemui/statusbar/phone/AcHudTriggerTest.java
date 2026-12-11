package com.android.systemui.statusbar.phone;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

/**
 * Factory trigger contract: {@code AirConditionPanel} only reacts to a real field delta, and the
 * first sample after start-up is a baseline instead of a popup.
 */
public class AcHudTriggerTest {

    private static final float NAN = Float.NaN;

    @Test
    public void firstSampleOnlyBaselines() {
        assertEquals(AcHudTrigger.BASELINE,
                AcHudTrigger.classify(Integer.MIN_VALUE, 3, NAN, NAN, 22.5f, 22.5f));
    }

    @Test
    public void identicalRepeatStaysQuiet() {
        assertEquals(AcHudTrigger.NONE, AcHudTrigger.classify(3, 3, 22.5f, 22.5f, 22.5f, 22.5f));
        assertEquals(AcHudTrigger.NONE, AcHudTrigger.classify(3, 3, NAN, NAN, NAN, NAN));
    }

    @Test
    public void fanDeltaIsAManualOverride() {
        assertEquals(AcHudTrigger.FAN, AcHudTrigger.classify(3, 4, 22.5f, 22.5f, 22.5f, 22.5f));
        assertEquals(AcHudTrigger.FAN, AcHudTrigger.classify(4, 0, 22.5f, 22.5f, 22.5f, 22.5f));
    }

    @Test
    public void setPointDeltaIsASetPointChange() {
        assertEquals(AcHudTrigger.SET_POINT, AcHudTrigger.classify(3, 3, 22.5f, 22.5f, 23.0f, 22.5f));
        assertEquals(AcHudTrigger.SET_POINT, AcHudTrigger.classify(3, 3, 22.5f, 22.5f, 22.5f, 23.0f));
    }

    @Test
    public void fanAndSetPointTogetherCountAsFan() {
        assertEquals(AcHudTrigger.FAN, AcHudTrigger.classify(3, 5, 22.5f, 22.5f, 24.0f, 24.0f));
    }
}
