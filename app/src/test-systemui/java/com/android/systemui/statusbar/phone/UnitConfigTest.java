package com.android.systemui.statusbar.phone;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

/**
 * Factory {@code PhoneStatusBar.initACAndBrightness()} car-type mapping: the plate variant is
 * chosen by substring match on the model string, in the factory's own order, never by live HVAC
 * capabilities.
 */
public class UnitConfigTest {
    @Test
    public void factoryCarTypesPickTheirPlate() {
        assertEquals("high", UnitConfig.airVariantFor("CHANGAN_S311_CARTYPE_10"));
        assertEquals("high", UnitConfig.airVariantFor("10"));
        assertEquals("medium", UnitConfig.airVariantFor("CARTYPE_4"));
        assertEquals("medium", UnitConfig.airVariantFor("CARTYPE_5"));
        assertEquals("medium", UnitConfig.airVariantFor("CARTYPE_7"));
        assertEquals("medium", UnitConfig.airVariantFor("CARTYPE_8"));
        assertEquals("medium", UnitConfig.airVariantFor("CARTYPE_9"));
        assertEquals("low", UnitConfig.airVariantFor("CARTYPE_1"));
        assertEquals("low", UnitConfig.airVariantFor("CARTYPE_2"));
        assertEquals("low", UnitConfig.airVariantFor("CARTYPE_3"));
        assertEquals("low", UnitConfig.airVariantFor("CARTYPE_6"));
    }

    @Test
    public void tenWinsOverEverySingleDigit() {
        // "10" is checked first, exactly like the factory: otherwise 10 would fall into low.
        assertEquals("high", UnitConfig.airVariantFor("COOLRAY_10"));
        assertEquals("medium", UnitConfig.airVariantFor("COOLRAY_09"));
    }

    @Test
    public void unmappedStringsLeaveTheDecisionToTheSignalHeuristic() {
        assertNull(UnitConfig.airVariantFor(""));
        assertNull(UnitConfig.airVariantFor(null));
        assertNull(UnitConfig.airVariantFor("CHANGAN"));
        // No "10"/"4..9" match, but a leading 1 still selects the low plate, as on the factory.
        assertEquals("low", UnitConfig.airVariantFor("CARTYPE_11"));
    }

    @Test
    public void codeBehindTheLastSeparatorStillMaps() {
        assertEquals("high", UnitConfig.airVariantFor("CS75_10"));
        assertEquals("medium", UnitConfig.airVariantFor("CS75-9"));
        // Substring matching is the factory's own behaviour: the 5 in "CS75" wins over the 2.
        assertEquals("medium", UnitConfig.airVariantFor("CS75_2"));
    }
}
