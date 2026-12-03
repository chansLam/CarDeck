package com.android.systemui.ui;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Verifies Issue 9 landscape IME geometry policy for 1920x720@240dpi head unit.
 */
public class ImeLayoutPolicyTest {

    @Test
    public void policyAt720pBoundsHeightTo42PercentAndPreserves5FullKeyRows() {
        ImeLayoutPolicy.Metrics m = ImeLayoutPolicy.compute(720, 420);
        int maxAllowed = (int) Math.floor(720 * 0.42f); // 302 px
        assertEquals(720, m.screenHeightPx);
        assertTrue("IME height must be <= 42% of 720px (" + maxAllowed + "), got " + m.imeHeightPx,
                m.imeHeightPx <= maxAllowed);
        assertEquals("must preserve 4 alpha rows + 1 function row", 5, m.rows);
        assertTrue("each key row must be >= 44px, got " + m.keyHeightPx,
                m.keyHeightPx >= 44);
        int totalUsed = m.candidateBarPx + m.rows * m.keyHeightPx
                + (m.rows - 1) * ImeLayoutPolicy.ROW_GAP_PX + m.bottomSafePx;
        assertTrue("candidate + 5 key rows + gaps + bottom safe must fit inside imeHeightPx ("
                + totalUsed + " <= " + m.imeHeightPx + ")", totalUsed <= m.imeHeightPx);
        assertTrue("visible content height remains usable", m.visibleContentHeightPx >= 418);
        String log = m.toLogLine();
        assertTrue(log.contains("IME.size h=" + m.imeHeightPx));
        assertTrue(log.contains("rows=5"));
        assertTrue(log.contains("keyH=" + m.keyHeightPx));
        assertTrue(log.contains("screenH=720"));
    }
}
