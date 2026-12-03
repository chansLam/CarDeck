package com.incall.proxy.can;

import android.os.Bundle;
import android.os.Parcel;
import android.os.Parcelable;

/**
 * Wire copy of the factory {@code com.incall.proxy.can.CarComputerInfo}: a Bundle holding the raw
 * MCU byte array {@code "mParam"}. {@code [1] * 0.1} is the average fuel consumption in L/100km
 * and {@code [2],[3]} (big endian) the remaining range in km.
 */
public class CarComputerInfo implements Parcelable {

    public static final Parcelable.Creator<CarComputerInfo> CREATOR =
            new Parcelable.Creator<CarComputerInfo>() {
                @Override
                public CarComputerInfo createFromParcel(Parcel in) {
                    Bundle bundle = (Bundle) in.readParcelable(Bundle.class.getClassLoader());
                    return new CarComputerInfo(bundle == null ? null : bundle.getByteArray("mParam"));
                }

                @Override
                public CarComputerInfo[] newArray(int size) {
                    return new CarComputerInfo[size];
                }
            };

    public final byte[] mParam;

    public CarComputerInfo(byte[] param) {
        mParam = param;
    }

    public boolean isValid() {
        return mParam != null && mParam.length >= 4;
    }

    public static final int MAX_PLAUSIBLE_RANGE_KM = 3000;

    /** {@code (mParam[1] & 0xFF) * 0.1} L/100km, NaN when unusable or CAN invalid sentinel (0xFF). */
    public float getAvgFuelConsumption() {
        if (!isValid()) {
            return Float.NaN;
        }
        int raw = mParam[1] & 0xFF;
        if (raw <= 0 || raw >= 0xFF) {
            return Float.NaN;
        }
        return raw * 0.1f;
    }

    /** {@code (mParam[2] << 8) | mParam[3]} km, -1 when unusable or CAN invalid sentinel (0xFFFF). */
    public int getIpDte() {
        if (!isValid()) {
            return -1;
        }
        int raw = ((mParam[2] & 0xFF) << 8) | (mParam[3] & 0xFF);
        if (raw <= 0 || raw >= 0xFFFE || raw > MAX_PLAUSIBLE_RANGE_KM) {
            return -1;
        }
        return raw;
    }

    @Override
    public int describeContents() {
        return 0;
    }

    @Override
    public void writeToParcel(Parcel dest, int flags) {
        Bundle bundle = new Bundle();
        bundle.putByteArray("mParam", mParam);
        dest.writeParcelable(bundle, flags);
    }
}
