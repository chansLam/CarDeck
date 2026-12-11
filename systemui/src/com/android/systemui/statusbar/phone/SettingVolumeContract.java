package com.android.systemui.statusbar.phone;

/**
 * Wire contract for the head unit {@code ISettingInterface} volume calls.
 *
 * <p>Indexes match {@code onCurrentVolumeNotify}: 0 media, 1 phone, 2 navi, 3 tts.
 * Absolute setters are transactions 2 / 3 / 4 / 6. The seek bar uses
 * {@code setVolume_slip(index, value)} (43). Transaction 44 {@code setVolumeShow}
 * opens the factory volume window, so CarDeck never sends it and draws its own HUD.
 */
public final class SettingVolumeContract {
    public static final int INDEX_MEDIA = 0;
    public static final int INDEX_PHONE = 1;
    public static final int INDEX_NAVI = 2;
    public static final int INDEX_TTS = 3;

    public static final int TX_SET_MEDIA_VOLUME = 2;
    public static final int TX_SET_PHONE_VOLUME = 3;
    public static final int TX_SET_NAVI_VOLUME = 4;
    public static final int TX_SET_TTS_VOLUME = 6;
    public static final int TX_SET_VOLUME_SLIP = 43;
    public static final int TX_SET_VOLUME_SHOW = 44;

    public static final int MAX_VOLUME = 40;

    /** Same-process hint so the CarDeck HUD can show a level CarDeck itself just wrote. */
    public static final String ACTION_HEAD_UNIT_VOLUME =
            "com.android.systemui.action.HEAD_UNIT_VOLUME";
    public static final String EXTRA_INDEX = "index";
    public static final String EXTRA_VOLUME = "volume";

    /**
     * Written by the CarPlay process while a telephony downlink is playing.
     * The HUD may title that as a call; the value written stays on the media channel.
     */
    public static final String CALL_AUDIBLE_SETTING = "carplay_call_audible";

    private SettingVolumeContract() {}

    /** Absolute per-channel transaction. Unknown indexes fall back to media. */
    public static int absoluteTransaction(int index) {
        switch (index) {
            case INDEX_PHONE:
                return TX_SET_PHONE_VOLUME;
            case INDEX_NAVI:
                return TX_SET_NAVI_VOLUME;
            case INDEX_TTS:
                return TX_SET_TTS_VOLUME;
            case INDEX_MEDIA:
            default:
                return TX_SET_MEDIA_VOLUME;
        }
    }

    public static boolean opensFactoryWindow(int transaction) {
        return transaction == TX_SET_VOLUME_SHOW;
    }

    public static int clamp(int volume) {
        if (volume < 0) {
            return 0;
        }
        return volume > MAX_VOLUME ? MAX_VOLUME : volume;
    }

    /** Packs a slip write. A negative index is the media channel. */
    public static int packSlip(int index, int volume) {
        int channel = index < 0 ? INDEX_MEDIA : index;
        return (channel << 16) | clamp(volume);
    }

    public static int slipIndex(int packed) {
        return (packed >> 16) & 0xffff;
    }

    public static int slipVolume(int packed) {
        return packed & 0xffff;
    }

    /**
     * The reported level wins on every channel, navigation included: the factory
     * {@code WTVolumePanel} draws {@code getStreamVolume(10)} against
     * {@code getStreamMaxVolume(10)} and never remaps navigation onto the MCU 0..40 media scale.
     * The snapshot is only a fallback when the callback carried no value.
     */
    public static int displayVolume(int index, int reported, int snapshotChannel) {
        if (reported >= 0) {
            return clamp(reported);
        }
        return snapshotChannel >= 0 ? clamp(snapshotChannel) : 0;
    }

    /**
     * A CarPlay call is heard through the media channel. The label can say call while
     * the number and the write stay on media. Navigation and the real phone channel keep
     * their own titles.
     */
    public static boolean labelMediaAsCall(int index, boolean callAudible) {
        return callAudible && (index < 0 || index == INDEX_MEDIA);
    }

    public static int titleRes(int index, boolean silent) {
        return titleRes(index, silent, false);
    }

    public static int titleRes(int index, boolean silent, boolean callAudible) {
        if (silent) {
            return com.android.systemui.R.string.mute;
        }
        if (labelMediaAsCall(index, callAudible)) {
            return com.android.systemui.R.string.vol_call;
        }
        switch (index) {
            case INDEX_PHONE:
                return com.android.systemui.R.string.vol_phone;
            case INDEX_NAVI:
                return com.android.systemui.R.string.vol_navi;
            case INDEX_TTS:
                return com.android.systemui.R.string.vo_tts;
            default:
                return com.android.systemui.R.string.vol_multimedia;
        }
    }
}
