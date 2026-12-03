package com.incall.proxy.can;

import android.os.Parcel;
import android.os.Parcelable;

/**
 * Wire copy of the factory {@code com.incall.proxy.can.TpmsInfo} parcelable.
 *
 * <p>The head unit's {@code coagent.can} service answers {@code ICanInterface.getTpmsInfo()} (tx4)
 * and pushes the same object on {@code ICanCallBackInterface.onTpmsInfoNotify} (callback tx4).
 * Decoding that parcel by hand (byte counting) drifted on the real unit and left every wheel at
 * "no signal", so the class is vendored here and read through its own CREATOR instead — the byte
 * order below is copied verbatim from {@code TpmsInfo.writeToParcel}.
 */
public class TpmsInfo implements Parcelable {

    public static final Parcelable.Creator<TpmsInfo> CREATOR = new Parcelable.Creator<TpmsInfo>() {
        @Override
        public TpmsInfo createFromParcel(Parcel in) {
            return new TpmsInfo(in);
        }

        @Override
        public TpmsInfo[] newArray(int size) {
            return new TpmsInfo[size];
        }
    };

    public final boolean systemFlag;
    public final boolean isFLT_warning;
    public final boolean isFRT_warning;
    public final boolean isRLT_warning;
    public final boolean isRRT_warning;
    public final Signal mStatus;
    public final float pressureFL;
    public final float pressureFR;
    public final float pressureRL;
    public final float pressureRR;
    public final float temperatureFL;
    public final float temperatureFR;
    public final float temperatureRL;
    public final float temperatureRR;
    public final TyreWarningState warningFL;
    public final TyreWarningState warningFR;
    public final TyreWarningState warningRL;
    public final TyreWarningState warningRR;
    public final int pressureWarnStatus;
    public final int pressureResetStatus;
    public final int pressureWarpStatus;
    public final boolean signalReliable;
    public final boolean tpmsOnlineStatus;

    private TpmsInfo(Parcel in) {
        systemFlag = in.readByte() == 1;
        isFLT_warning = in.readByte() == 1;
        isFRT_warning = in.readByte() == 1;
        isRLT_warning = in.readByte() == 1;
        isRRT_warning = in.readByte() == 1;
        mStatus = (Signal) in.readSerializable();
        pressureFL = in.readFloat();
        pressureFR = in.readFloat();
        pressureRL = in.readFloat();
        pressureRR = in.readFloat();
        temperatureFL = in.readFloat();
        temperatureFR = in.readFloat();
        temperatureRL = in.readFloat();
        temperatureRR = in.readFloat();
        warningFL = (TyreWarningState) in.readSerializable();
        warningFR = (TyreWarningState) in.readSerializable();
        warningRL = (TyreWarningState) in.readSerializable();
        warningRR = (TyreWarningState) in.readSerializable();
        pressureWarnStatus = in.readInt();
        pressureResetStatus = in.readInt();
        pressureWarpStatus = in.readInt();
        signalReliable = in.readByte() == 1;
        tpmsOnlineStatus = in.readByte() == 1;
    }

    @Override
    public int describeContents() {
        return 0;
    }

    @Override
    public void writeToParcel(Parcel dest, int flags) {
        dest.writeByte((byte) (systemFlag ? 1 : 0));
        dest.writeByte((byte) (isFLT_warning ? 1 : 0));
        dest.writeByte((byte) (isFRT_warning ? 1 : 0));
        dest.writeByte((byte) (isRLT_warning ? 1 : 0));
        dest.writeByte((byte) (isRRT_warning ? 1 : 0));
        dest.writeSerializable(mStatus);
        dest.writeFloat(pressureFL);
        dest.writeFloat(pressureFR);
        dest.writeFloat(pressureRL);
        dest.writeFloat(pressureRR);
        dest.writeFloat(temperatureFL);
        dest.writeFloat(temperatureFR);
        dest.writeFloat(temperatureRL);
        dest.writeFloat(temperatureRR);
        dest.writeSerializable(warningFL);
        dest.writeSerializable(warningFR);
        dest.writeSerializable(warningRL);
        dest.writeSerializable(warningRR);
        dest.writeInt(pressureWarnStatus);
        dest.writeInt(pressureResetStatus);
        dest.writeInt(pressureWarpStatus);
        dest.writeByte((byte) (signalReliable ? 1 : 0));
        dest.writeByte((byte) (tpmsOnlineStatus ? 1 : 0));
    }

    public enum Signal {
        CURRENT((byte) 0),
        LAST((byte) 1);

        public final byte index;

        Signal(byte index) {
            this.index = index;
        }
    }

    public enum TyreWarningState {
        NO_WARN((byte) 0),
        HIGH_PRESSURE_WARN((byte) 1),
        LOW_PRESSURE_WARN((byte) 2),
        QUICK_LEAK_WARN((byte) 3),
        LOST_SENSOR_WARN((byte) 4),
        BATTERY_LOW_WARN((byte) 5),
        SENSOR_FAILURE((byte) 6);

        public final byte index;

        TyreWarningState(byte index) {
            this.index = index;
        }
    }
}
