package com.incall.proxy.radio;

import android.os.Parcel;
import android.os.Parcelable;

import com.incall.proxy.constant.RadioConstantsDef;

import java.util.Locale;

/**
 * Wire copy of the factory {@code com.incall.proxy.radio.RadioInfo} parcelable returned by
 * {@code coagent.radio} ({@code IRadioInterface.getRadioInfo()} tx11 and
 * {@code IRadioCallBackInterface.onRadioNotify()} callback tx2).
 */
public class RadioInfo implements Parcelable {

    public static final Parcelable.Creator<RadioInfo> CREATOR =
            new Parcelable.Creator<RadioInfo>() {
                @Override
                public RadioInfo createFromParcel(Parcel parcel) {
                    return new RadioInfo(parcel);
                }

                @Override
                public RadioInfo[] newArray(int size) {
                    return new RadioInfo[size];
                }
            };

    public final int frequent;
    public final int presetIndex;
    public final int highLightIndex;
    public final RadioConstantsDef.RadioBand band;
    public final RadioConstantsDef.RadioState state;
    public final boolean isStereo;
    public final boolean isLocal;

    public RadioInfo(int currentFrequent, int currentIndex, int highLightIndex,
            RadioConstantsDef.RadioBand currentBand, RadioConstantsDef.RadioState radioState,
            boolean stereo, boolean local) {
        this.frequent = currentFrequent;
        this.presetIndex = currentIndex;
        this.highLightIndex = highLightIndex;
        this.band = currentBand;
        this.state = radioState;
        this.isStereo = stereo;
        this.isLocal = local;
    }

    private RadioInfo(Parcel parcel) {
        this.frequent = parcel.readInt();
        this.presetIndex = parcel.readInt();
        this.highLightIndex = parcel.readInt();
        this.band = (RadioConstantsDef.RadioBand) parcel.readSerializable();
        this.state = (RadioConstantsDef.RadioState) parcel.readSerializable();
        this.isStereo = parcel.readInt() == 1;
        this.isLocal = parcel.readInt() == 1;
    }

    public boolean isBandAM() {
        return band == RadioConstantsDef.RadioBand.AM1 || band == RadioConstantsDef.RadioBand.AM2;
    }

    public boolean isBandFM() {
        return !isBandAM();
    }

    /** Formats the frequency for display (e.g. {@code "FM 103.9 MHz"} or {@code "AM 1008 kHz"}). */
    public String formatFrequency() {
        if (frequent <= 0) {
            return "";
        }
        if (isBandAM()) {
            int khz = frequent >= 50000 ? frequent / 1000 : frequent;
            return "AM " + khz + " kHz";
        }
        float mhz;
        if (frequent >= 50000) {
            mhz = frequent / 1000f;
        } else if (frequent >= 5000) {
            mhz = frequent / 100f;
        } else if (frequent >= 500) {
            mhz = frequent / 10f;
        } else {
            mhz = frequent;
        }
        return String.format(Locale.US, "FM %.1f MHz", mhz);
    }

    /** Human-readable band subtitle for the media card. */
    public String bandLabel() {
        if (band == null) {
            return "本地收音机";
        }
        return band.name() + " 收音机";
    }

    @Override
    public int describeContents() {
        return 0;
    }

    @Override
    public void writeToParcel(Parcel dest, int flags) {
        dest.writeInt(frequent);
        dest.writeInt(presetIndex);
        dest.writeInt(highLightIndex);
        dest.writeSerializable(band);
        dest.writeSerializable(state);
        dest.writeInt(isStereo ? 1 : 0);
        dest.writeInt(isLocal ? 1 : 0);
    }
}
