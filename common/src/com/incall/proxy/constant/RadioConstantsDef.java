package com.incall.proxy.constant;

/**
 * Wire copy of {@code com.incall.proxy.constant.RadioConstantsDef} so
 * {@link com.incall.proxy.radio.RadioInfo} can deserialize {@code RadioBand} and {@code RadioState}
 * enums written via {@code Parcel.writeSerializable()} by {@code coagent.radio}.
 */
public final class RadioConstantsDef {

    private RadioConstantsDef() {
    }

    public enum RadioState {
        PLAY,
        PAUSE,
        SEEK,
        SEARCH,
        SCAN
    }

    public enum RadioBand {
        FM1((byte) 1),
        FM2((byte) 2),
        FM3((byte) 3),
        AM1((byte) 4),
        AM2((byte) 5);

        public final byte index;

        RadioBand(byte idx) {
            this.index = idx;
        }

        public static RadioBand valueOf(byte index) {
            for (RadioBand radioBand : values()) {
                if (radioBand.index == index) {
                    return radioBand;
                }
            }
            return null;
        }
    }
}
