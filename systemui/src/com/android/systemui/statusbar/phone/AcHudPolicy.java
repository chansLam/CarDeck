package com.android.systemui.statusbar.phone;

import android.app.ActivityManager;
import android.content.Context;
import android.os.IBinder;
import android.os.Parcel;
import android.provider.Settings;
import android.util.Log;

import com.android.systemui.Diag;
import com.android.systemui.car.CarPackages;

import java.util.List;

/**
 * Factory {@code AirConditionPanel.setDialogShow} gates. The floating plate stays down when the
 * air-conditioner app is already in front, the source is Bluetooth phone or TBOX, ACC is off,
 * the screen is off, or the shade is open (factory {@code Prefs.IS_OPENED_STATUS}). High and medium cars also stay quiet in AUTO.
 */
public final class AcHudPolicy {
    private static final String TAG = "CarDeck.AcHud";
    static final int ACC_OFF_BIT = 32;
    private static final String SOURCE_SERVICE = "coagent.source";
    private static final String SOURCE_IFACE = "com.coagent.proxy.binder.service.ISourceInterface";
    private static final int TX_CURRENT_SOURCE = 3;
    private static final int TX_HOST_STATE = 4;
    private static final String PREFS = "status_bar";
    // Only the volume HUD uses this legacy boot flag. Factory AC checks the live shade.
    private static volatile boolean sShadeOpen;

    public static void setShadeOpen(boolean open) {
        sShadeOpen = open;
    }

    static boolean isShadeOpen() {
        return sShadeOpen;
    }

    private static final String KEY_READY = "is_opened_status";

    private AcHudPolicy() {}

    public static boolean allow(String topPackage, String source, int hostState, int screenState,
            boolean shadeClosed, String airVariant, boolean auto) {
        return allow(topPackage, source, hostState, screenState, shadeClosed, airVariant, auto, false);
    }

    /**
     * Same factory gates plus one deliberate addition: a manual fan-level change means the user
     * left AUTO, so the high/medium AUTO mute must not swallow that HUD. Turning the fan knob by
     * hand is exactly the case this policy exists to keep quiet-free.
     */
    public static boolean allow(String topPackage, String source, int hostState, int screenState,
            boolean shadeClosed, String airVariant, boolean auto, boolean manualFanChange) {
        if (!shadeClosed) {
            return false;
        }
        if (topPackage != null && CarPackages.AIR_CONDITIONER.equals(topPackage)) {
            return false;
        }
        if ("BTPHONE".equals(source) || "TBOX".equals(source)) {
            return false;
        }
        if ((hostState & ACC_OFF_BIT) != 0) {
            return false;
        }
        if (screenState == 0) {
            return false;
        }
        if (manualFanChange) {
            return true;
        }
        return !auto || (!"high".equals(airVariant) && !"medium".equals(airVariant));
    }

    public static boolean allowNow(Context context) {
        return allowNow(context, false);
    }

    /** Result sink for {@link #allowNowAsync}; always called on the main thread. */
    public interface Decision {
        void onDecision(boolean allowed);
    }

    private static final Object ASYNC_LOCK = new Object();
    private static java.util.concurrent.Executor sAsyncExecutor;
    private static android.os.Handler sMain;

    /**
     * {@link #allowNow(Context, boolean)} evaluated on a background thread: it performs
     * {@code getRunningTasks} plus two synchronous {@code coagent.source} transactions, which
     * must not run on the SystemUI main thread every time the AC knob ticks.
     */
    public static void allowNowAsync(final Context context, final boolean manualFanChange,
            final Decision decision) {
        if (decision == null) {
            return;
        }
        final java.util.concurrent.Executor executor;
        final android.os.Handler main;
        synchronized (ASYNC_LOCK) {
            if (sAsyncExecutor == null) {
                sAsyncExecutor = com.android.systemui.perf.CarDeckBgPool.newSerialExecutor();
                sMain = new android.os.Handler(android.os.Looper.getMainLooper());
            }
            executor = sAsyncExecutor;
            main = sMain;
        }
        executor.execute(new Runnable() {
            @Override
            public void run() {
                boolean ok;
                try {
                    ok = allowNow(context, manualFanChange);
                } catch (Throwable t) {
                    Log.w(TAG, "allowNow failed: " + t);
                    ok = false;
                }
                final boolean allowed = ok;
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        decision.onDecision(allowed);
                    }
                });
            }
        });
    }

    public static boolean allowNow(Context context, boolean manualFanChange) {
        if (context == null) {
            return false;
        }
        String top = topPackage(context);
        String source = null;
        int host = 0;
        IBinder sourceBinder = com.android.systemui.core.ipc.HiddenApiBridge.getService(SOURCE_SERVICE);
        if (sourceBinder != null) {
            source = readString(sourceBinder, TX_CURRENT_SOURCE);
            host = readInt(sourceBinder, TX_HOST_STATE);
        }
        int screen = 1;
        try {
            screen = Settings.System.getInt(context.getContentResolver(), "DISP_STATE", 1);
        } catch (Throwable ignored) {
        }
        boolean shadeClosed = !sShadeOpen;
        String variant = UnitConfig.airVariant(context);
        boolean auto = AcSignalBridge.get().isAutoOn();
        boolean ok = allow(top, source, host, screen, shadeClosed, variant, auto, manualFanChange);
        if (!ok) {
            Log.i(TAG, "hold top=" + top + " source=" + source + " host=" + host
                    + " screen=" + screen + " shadeClosed=" + shadeClosed + " variant=" + variant
                    + " auto=" + auto + " manualFan=" + manualFanChange);
            // Diagnostics are the only place a population report can show why no plate appeared.
            Diag.data(context, "AC.gate", "hold top=" + top + " source=" + source + " host=" + host
                    + " screen=" + screen + " shadeClosed=" + shadeClosed + " variant=" + variant
                    + " auto=" + auto + " manualFan=" + manualFanChange);
        }
        return ok;
    }

    /** Factory {@code Prefs.IS_OPENED_STATUS}: HUDs stay quiet until SystemUI finished booting. */
    public static boolean isReady(Context context) {
        if (context == null) {
            return false;
        }
        try {
            return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .getBoolean(KEY_READY, false);
        } catch (Throwable t) {
            return false;
        }
    }

    public static void markReady(Context context) {
        if (context == null) {
            return;
        }
        try {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit().putBoolean(KEY_READY, true).apply();
            Log.i(TAG, "ready flag written");
        } catch (Throwable t) {
            Log.w(TAG, "ready pref failed: " + t);
        }
    }

    private static String topPackage(Context context) {
        try {
            ActivityManager am = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
            if (am == null) {
                return null;
            }
            List<ActivityManager.RunningTaskInfo> tasks = am.getRunningTasks(1);
            if (tasks == null || tasks.isEmpty() || tasks.get(0).topActivity == null) {
                return null;
            }
            return tasks.get(0).topActivity.getPackageName();
        } catch (Throwable t) {
            return null;
        }
    }

    private static String readString(IBinder binder, int code) {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(SOURCE_IFACE);
            if (!binder.transact(code, data, reply, 0)) {
                return null;
            }
            reply.readException();
            return reply.readString();
        } catch (Throwable t) {
            Log.w(TAG, "source tx" + code + " failed: " + t);
            return null;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private static int readInt(IBinder binder, int code) {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(SOURCE_IFACE);
            if (!binder.transact(code, data, reply, 0)) {
                return 0;
            }
            reply.readException();
            return reply.readInt();
        } catch (Throwable t) {
            Log.w(TAG, "source tx" + code + " failed: " + t);
            return 0;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }
}
