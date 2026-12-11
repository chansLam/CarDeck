package com.android.systemui.launcher.home;

import com.incall.proxy.can.CarComputerInfo;
import com.incall.proxy.can.MaintainInfo;
import com.incall.proxy.constant.RadioConstantsDef;
import com.incall.proxy.radio.RadioInfo;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

public class VehicleAndMediaSourceTest {
    @Test
    public void tirePressureRequiresFinitePhysicalValue() {
        int ok = CarOutlineView.STATE_NORMAL;
        assertEquals(null, TireSignalSource.pressureRejection(0.8f, ok));
        assertEquals(null, TireSignalSource.pressureRejection(3.2f, ok));
        for (float raw : new float[] {350f, 350f, 350f, 350f, 3.5f, 0.79f, 3.21f}) {
            assertEquals("out-of-range",
                    TireSignalSource.pressureRejection(TireSignalSource.toBar(raw), ok));
        }
        assertEquals("non-finite", TireSignalSource.pressureRejection(Float.NaN, ok));
        assertEquals("non-finite", TireSignalSource.pressureRejection(Float.POSITIVE_INFINITY, ok));
        // Real low/high readings keep their number; only a lost sensor drops it.
        assertEquals(null, TireSignalSource.pressureRejection(
                2.4f, CarOutlineView.STATE_WARNING));
        assertEquals(null, TireSignalSource.pressureRejection(
                2.4f, CarOutlineView.STATE_ALARM));
        assertEquals("wheel-status", TireSignalSource.pressureRejection(
                2.4f, CarOutlineView.STATE_NO_SIGNAL));
    }

    @Test
    public void carComputerDecodesRangeAndFiltersInvalidSentinel() {
        // The factory class exposes fuel bytes, but this device does not provide a reliable
        // consumption frame. The range bytes remain usable when the frame is present.
        CarComputerInfo invalid = new CarComputerInfo(new byte[]{0, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF});
        assertEquals(-1, invalid.getIpDte());

        // Valid range: 520 km (0x02, 0x08).
        CarComputerInfo valid = new CarComputerInfo(new byte[]{0, 74, 0x02, 0x08});
        assertEquals(520, valid.getIpDte());
    }

    @Test
    public void ecoCacheKeepsOnlyFactoryRange() {
        TireSignalSource.Snapshot snap = new TireSignalSource.Snapshot();
        assertEquals("eco short len=3", TireSignalSource.applyEcoBytes(snap, new byte[]{0, 0, 0}));

        // getEcoInfo bytes use the same range layout as CarComputerInfo.
        TireSignalSource.applyEcoBytes(snap, new byte[]{0, 74, 0x02, 0x08});
        assertEquals(520, snap.rangeKm);
    }

    @Test
    public void maintainInfoDecodes24BitRangeAndFiltersSentinel() {
        byte[] valid = new byte[14];
        // Odometer = 73120.0 km -> raw = 731200 = 0x0B2840 (little-endian at bytes 6,7,8)
        valid[6] = 0x40;
        valid[7] = 0x28;
        valid[8] = 0x0B;
        // DTE = 468 km = 0x0001D4 (little-endian at bytes 9,10,11)
        valid[9] = (byte) 0xD4;
        valid[10] = 0x01;
        valid[11] = 0x00;
        MaintainInfo info = new MaintainInfo(valid);
        assertEquals(468, info.getValidRangeKm());
        assertEquals(73120, info.getTotalityMileageInformation());
        assertEquals(73120, info.getValidOdometerKm());

        byte[] sentinel = new byte[14];
        sentinel[6] = (byte) 0xFF;
        sentinel[7] = (byte) 0xFF;
        sentinel[8] = (byte) 0xFF;
        sentinel[9] = (byte) 0xFF;
        sentinel[10] = (byte) 0xFF;
        sentinel[11] = (byte) 0xFF;
        MaintainInfo sentinelInfo = new MaintainInfo(sentinel);
        assertEquals(-1, sentinelInfo.getValidRangeKm());
        assertEquals(-1, sentinelInfo.getTotalityMileageInformation());
        assertEquals(-1, sentinelInfo.getValidOdometerKm());
    }

    @Test
    public void tireSignalSourceOdometerAndRangeValidationAndNoStaleFallback() {
        TireSignalSource.Snapshot snap = new TireSignalSource.Snapshot();

        // 1. Valid odometer (73120 km) + valid range (203 km).
        byte[] maintainValid = new byte[14];
        maintainValid[6] = 0x40;
        maintainValid[7] = 0x28;
        maintainValid[8] = 0x0B;
        maintainValid[9] = (byte) 0xCB;
        maintainValid[10] = 0x00;
        maintainValid[11] = 0x00;
        TireSignalSource.applyMaintainInfo(snap, new MaintainInfo(maintainValid));
        TireSignalSource.applyCarComputer(snap, new CarComputerInfo(new byte[]{0, 74, 0x00, (byte) 0xCB}));
        assertEquals(73120, snap.odometerKm);
        assertEquals(203, snap.rangeKm);
        assertTrue(snap.real);
        assertEquals(73120, snap.copy().odometerKm);

        // 2. Invalid sentinels (0 / 0xFF / 0xFFFFFF) clear stale readings instead of keeping old values.
        byte[] maintainZero = new byte[14];
        TireSignalSource.applyMaintainInfo(snap, new MaintainInfo(maintainZero));
        TireSignalSource.applyCarComputer(snap, new CarComputerInfo(new byte[]{0, 0x00, 0x00, 0x00}));
        assertEquals(-1, snap.odometerKm);

        byte[] maintainMaxSentinel = new byte[14];
        maintainMaxSentinel[6] = (byte) 0xFF;
        maintainMaxSentinel[7] = (byte) 0xFF;
        maintainMaxSentinel[8] = (byte) 0xFF;
        TireSignalSource.applyMaintainInfo(snap, new MaintainInfo(maintainMaxSentinel));
        TireSignalSource.applyCarComputer(snap, new CarComputerInfo(new byte[]{0, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF}));
        assertEquals(-1, snap.odometerKm);

        // 3. Out-of-range odometer values are rejected.
        // 0xFFFFFE * 0.1 = 1677721 km > 1,500,000 km.
        byte[] maintainOverflow = new byte[14];
        maintainOverflow[6] = (byte) 0xFE;
        maintainOverflow[7] = (byte) 0xFF;
        maintainOverflow[8] = (byte) 0xFF;
        TireSignalSource.applyMaintainInfo(snap, new MaintainInfo(maintainOverflow));
        assertEquals(-1, snap.odometerKm);
        assertEquals(-1, TireSignalSource.sanitizeOdometerKm(MaintainInfo.MAX_PLAUSIBLE_ODOMETER_KM + 1));
        assertFalse(TireSignalSource.applyTotalOdometerFloat(snap, Float.NaN));
        assertFalse(TireSignalSource.applyTotalOdometerFloat(snap, 0f));
        assertFalse(TireSignalSource.applyTotalOdometerFloat(snap, MaintainInfo.MAX_PLAUSIBLE_ODOMETER_KM + 10f));
        assertTrue(TireSignalSource.applyTotalOdometerFloat(snap, 73120.4f));
        assertEquals(73120, snap.odometerKm);

        // Footer formatting contains only the verified range and odometer fields.
        assertEquals("续航 203 · 里程 73120 km", WidgetsPage.formatTireFooter(203, 73120));
        assertEquals("续航 — · 里程 — km", WidgetsPage.formatTireFooter(-1, -1));
    }

    @Test
    public void mcuProtocolDteMatchesAutoMapPacketLayout() {
        byte[] pkt = new byte[20];
        pkt[3] = 21;
        pkt[7] = 8;
        // 395 km = 0x00018B
        pkt[17] = (byte) 0x8B;
        pkt[18] = 0x01;
        pkt[19] = 0x00;
        assertEquals(395, TireSignalSource.extractMcuProtocolDte(pkt));

        pkt[17] = (byte) 0xFF;
        pkt[18] = (byte) 0xFF;
        pkt[19] = (byte) 0xFF;
        assertEquals(-1, TireSignalSource.extractMcuProtocolDte(pkt));

        assertEquals(2.4f, TireSignalSource.toBar(240f), 0.01f);
        assertEquals(2.4f, TireSignalSource.toBar(2.4f), 0.01f);
    }

    @Test
    public void radioInfoFormatsFmAndAmFrequencies() {
        RadioInfo fm10k = new RadioInfo(10390, 0, 0,
                RadioConstantsDef.RadioBand.FM1, RadioConstantsDef.RadioState.PLAY, true, false);
        assertEquals("FM 103.9 MHz", fm10k.formatFrequency());
        assertEquals("FM1 收音机", fm10k.bandLabel());

        RadioInfo fm1k = new RadioInfo(87500, 0, 0,
                RadioConstantsDef.RadioBand.FM2, RadioConstantsDef.RadioState.PAUSE, false, false);
        assertEquals("FM 87.5 MHz", fm1k.formatFrequency());

        RadioInfo am = new RadioInfo(1008, 0, 0,
                RadioConstantsDef.RadioBand.AM1, RadioConstantsDef.RadioState.PLAY, false, false);
        assertEquals("AM 1008 kHz", am.formatFrequency());
    }

    @Test
    public void mediaSourceArbitrationFollowsCoagentSourceAndPlaybackState() {
        MediaSource.Snapshot wt = snap(MediaSource.ORIGIN_WT_MUSIC, "青花瓷", "周杰伦", false);
        MediaSource.Snapshot bt = snap(MediaSource.ORIGIN_BT, "稻香", "周杰伦", true);
        MediaSource.Snapshot radio = snap(MediaSource.ORIGIN_RADIO, "FM 103.9 MHz", "FM1 收音机", false);

        // TUNER source picks radio even if BT has stale playing flag.
        assertSame(radio, MediaSource.selectSnapshot("TUNER", wt, bt, radio, null, null, null, null));
        // BTAUDIO source picks BT.
        assertSame(bt, MediaSource.selectSnapshot("BTAUDIO", wt, bt, radio, null, null, null, null));
        // MUSIC_ONLINE picks WT Music.
        assertSame(wt, MediaSource.selectSnapshot("MUSIC_ONLINE", wt, bt, radio, null, null, null, null));
        // Unknown/AVOFF falls back to actively playing real channel (BT).
        assertSame(bt, MediaSource.selectSnapshot("AVOFF", wt, bt, radio, null, null, null, null));
        // No tracks returns null.
        assertNull(MediaSource.selectSnapshot("AVOFF", null, null, null, null, null, null, null));
        assertFalse(snap(MediaSource.ORIGIN_WT_MUSIC, "", "", false).hasTrack());
    }

    private static MediaSource.Snapshot snap(int origin, String title, String artist, boolean playing) {
        MediaSource.Snapshot s = new MediaSource.Snapshot();
        s.origin = origin;
        s.title = title;
        s.artist = artist;
        s.playing = playing;
        return s;
    }
}
