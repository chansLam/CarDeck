package com.incall.proxy.can;

import android.os.Bundle;
import android.os.Parcel;
import android.os.Parcelable;

/**
 * Wire copy of the factory {@code com.incall.proxy.can.MaintainInfo}: a Bundle holding the raw
 * MCU byte array {@code "mParam"}.
 *
 * <p>Verified from {@code S311WT_SystemUI}:
 * <ul>
 *   <li>Total mileage: {@code ((mParam[8]&0xFF)<<16 | (mParam[7]&0xFF)<<8 | (mParam[6]&0xFF)) * 0.1} km.</li>
 *   <li>Remaining range (DTE): {@code (mParam[11]&0xFF)<<16 | (mParam[10]&0xFF)<<8 | (mParam[9]&0xFF)} km.</li>
 *   <li>Remaining maintenance mileage: {@code (mParam[13]&0xFF)<<8 | (mParam[12]&0xFF)} km.</li>
 * </ul>
 */
public class MaintainInfo implements Parcelable {

    public static final int INVALID_DTE_24 = 0xFFFFFF;
    public static final int MAX_PLAUSIBLE_RANGE_KM = 3000;
    public static final int MAX_PLAUSIBLE_ODOMETER_KM = 1500000;

    public static final Parcelable.Creator<MaintainInfo> CREATOR =
            new Parcelable.Creator<MaintainInfo>() {
                @Override
                public MaintainInfo createFromParcel(Parcel in) {
                    Bundle bundle = (Bundle) in.readParcelable(Bundle.class.getClassLoader());
                    return new MaintainInfo(bundle == null ? null : bundle.getByteArray("mParam"));
                }

                @Override
                public MaintainInfo[] newArray(int size) {
                    return new MaintainInfo[size];
                }
            };

    public final byte[] mParam;

    public MaintainInfo(byte[] param) {
        mParam = param;
    }

    public boolean isValid() {
        return mParam != null && mParam.length >= 12;
    }

    /** Total odometer in km, or -1 if unavailable. */
    public int getTotalityMileageInformation() {
        if (mParam == null || mParam.length < 9) {
            return -1;
        }
        int raw = ((mParam[8] & 0xFF) << 16) | ((mParam[7] & 0xFF) << 8) | (mParam[6] & 0xFF);
        if (raw == INVALID_DTE_24) {
            return -1;
        }
        return (int) (raw * 0.1d);
    }

    /** Plausible total odometer in km, filtering 0, CAN invalid sentinel ({@code 0xFFFFFF}), and out-of-range values. */
    public int getValidOdometerKm() {
        int km = getTotalityMileageInformation();
        if (km <= 0 || km > MAX_PLAUSIBLE_ODOMETER_KM) {
            return -1;
        }
        return km;
    }

    /** Raw 24-bit little-endian remaining range (DTE) in km, or -1 when frame is too short. */
    public int getRemainderMileageInformation() {
        if (!isValid()) {
            return -1;
        }
        return ((mParam[11] & 0xFF) << 16) | ((mParam[10] & 0xFF) << 8) | (mParam[9] & 0xFF);
    }

    /** Plausible remaining range in km, filtering CAN invalid sentinels ({@code 0xFFFFFF}, etc.). */
    public int getValidRangeKm() {
        int raw = getRemainderMileageInformation();
        if (raw <= 0 || raw == INVALID_DTE_24 || raw == 0xFFFF || raw == 0xFFFE
                || raw > MAX_PLAUSIBLE_RANGE_KM) {
            return -1;
        }
        return raw;
    }

    public int getRemainderMaintainMileageInformation() {
        if (mParam == null || mParam.length < 14) {
            return -1;
        }
        return ((mParam[13] & 0xFF) << 8) | (mParam[12] & 0xFF);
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
