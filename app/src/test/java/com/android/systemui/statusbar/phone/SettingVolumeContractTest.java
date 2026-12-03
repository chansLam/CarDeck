package com.android.systemui.statusbar.phone;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Head-unit {@code ISettingInterface} volume map: channel index, absolute transaction,
 * seek-bar slip, and the factory window flag that CarDeck must not raise.
 */
public class SettingVolumeContractTest {

    @Test
    public void channelIndexesMatchFactoryCallbackOrder() {
        assertEquals(0, SettingVolumeContract.INDEX_MEDIA);
        assertEquals(1, SettingVolumeContract.INDEX_PHONE);
        assertEquals(2, SettingVolumeContract.INDEX_NAVI);
        assertEquals(3, SettingVolumeContract.INDEX_TTS);
    }

    @Test
    public void absoluteWritesUsePerChannelTransactions() {
        assertEquals(2, SettingVolumeContract.absoluteTransaction(SettingVolumeContract.INDEX_MEDIA));
        assertEquals(3, SettingVolumeContract.absoluteTransaction(SettingVolumeContract.INDEX_PHONE));
        assertEquals(4, SettingVolumeContract.absoluteTransaction(SettingVolumeContract.INDEX_NAVI));
        assertEquals(6, SettingVolumeContract.absoluteTransaction(SettingVolumeContract.INDEX_TTS));
    }

    @Test
    public void seekBarUsesSlipAndNeverOpensTheFactoryWindow() {
        assertEquals(43, SettingVolumeContract.TX_SET_VOLUME_SLIP);
        assertEquals(44, SettingVolumeContract.TX_SET_VOLUME_SHOW);
        assertFalse(SettingVolumeContract.opensFactoryWindow(
                SettingVolumeContract.absoluteTransaction(SettingVolumeContract.INDEX_NAVI)));
        assertFalse(SettingVolumeContract.opensFactoryWindow(SettingVolumeContract.TX_SET_VOLUME_SLIP));
        assertTrue(SettingVolumeContract.opensFactoryWindow(SettingVolumeContract.TX_SET_VOLUME_SHOW));
    }

    @Test
    public void slipPacksIndexAndClampedLevel() {
        assertEquals((2 << 16) | 40, SettingVolumeContract.packSlip(2, 99));
        assertEquals((0 << 16) | 0, SettingVolumeContract.packSlip(-1, -4));
        assertEquals(2, SettingVolumeContract.slipIndex((2 << 16) | 17));
        assertEquals(17, SettingVolumeContract.slipVolume((2 << 16) | 17));
    }
}
