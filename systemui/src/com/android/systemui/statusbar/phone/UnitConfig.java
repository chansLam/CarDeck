package com.android.systemui.statusbar.phone;

import android.content.Context;
import android.os.IBinder;
import android.os.Parcel;
import android.util.Log;

import com.android.systemui.Diag;
import com.android.systemui.perf.CarDeckBgPool;

import java.lang.reflect.Method;

/**
 * Reads the factory vehicle configuration from {@code coagent.settings}.
 *
 * <p>The pull-down HVAC strip is not chosen by capability but by the car model string the
 * firmware ships with: {@code getCurCarType()} (ISettingInterface tx45). The factory
 * {@code PhoneStatusBar.initACAndBrightness()} maps it as
 * <ul>
 *   <li>{@code "10"} → dual zone ({@code drop_down_air_high})</li>
 *   <li>{@code 4/5/7/8/9} → single zone ({@code drop_down_air_medium})</li>
 *   <li>{@code 1/2/3/6} → electric level ({@code drop_down_air_low})</li>
 * </ul>
 * Guessing from live signals instead is what put this fuel S401 into the electric layout: its
 * {@code coagent.ac} callback carries {@code electric=0}, which is "no electric AC", not a level.
 */
public final class UnitConfig {
    private static final String TAG = "CarDeck.UnitConfig";
    private static final String SERVICE_NAME = "coagent.settings";
    private static final String IFACE_DESCRIPTOR = "com.coagent.proxy.binder.service.ISettingInterface";
    private static final int TX_GET_CUR_CAR_TYPE = 45;

    private static volatile String sCarType;
    private static volatile boolean sCarTypeRead;

    private UnitConfig() {
    }

    /** Warms up {@link #carType(Context)} on a background thread so first shade open never blocks. */
    public static void prefetchAsync(final Context context) {
        if (sCarTypeRead || context == null) {
            return;
        }
        final Context app = context.getApplicationContext() != null
                ? context.getApplicationContext() : context;
        CarDeckBgPool.execute(new Runnable() {
            @Override
            public void run() {
                carType(app);
            }
        });
    }

    /** Factory car type string, or null when the settings service cannot answer. */
    public static String carType(Context context) {
        if (sCarTypeRead) {
            return sCarType;
        }
        sCarTypeRead = true;
        IBinder binder = com.android.systemui.core.ipc.HiddenApiBridge.getService(SERVICE_NAME);
        if (binder == null) {
            Diag.data(context, "UNIT.carType", SERVICE_NAME + " missing");
            return null;
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(IFACE_DESCRIPTOR);
            binder.transact(TX_GET_CUR_CAR_TYPE, data, reply, 0);
            reply.readException();
            String value = reply.readString();
            sCarType = value;
            Diag.data(context, "UNIT.carType", "getCurCarType=" + value);
            return value;
        } catch (Throwable t) {
            Log.w(TAG, "getCurCarType failed: " + t);
            Diag.data(context, "UNIT.carType", "read failed: " + t.getClass().getSimpleName());
            return null;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    /**
     * Factory layout key for the car type: {@code "high"}, {@code "medium"}, {@code "low"}, or
     * null when the string is empty / not one of the shipped models.
     */
    public static String airVariant(Context context) {
        return airVariantFor(carType(context));
    }

    public static String airVariantFor(String carType) {
        if (carType == null || carType.trim().isEmpty()) {
            return null;
        }
        String t = carType.trim();
        if (t.contains("10")) {
            return "high";
        }
        if (t.contains("4") || t.contains("5") || t.contains("7") || t.contains("8")
                || t.contains("9")) {
            return "medium";
        }
        if (t.contains("1") || t.contains("2") || t.contains("3") || t.contains("6")) {
            return "low";
        }
        return null;
    }
}
