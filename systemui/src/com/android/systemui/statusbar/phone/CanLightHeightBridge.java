package com.android.systemui.statusbar.phone;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Handler;
import android.util.Log;

/**
 * Factory headlight HUD trigger from {@code S311WT_SystemUI} {@code OptionLightPanel}.
 *
 * <p>{@code coagent.can} ({@code ICanInterface} tx10 {@code registerCallBack}) pushes
 * {@code ICanCallBackInterface.onCarSettingsChangeNotify} (callback tx14) with
 * {@code Option_LightHeight} and a {@code CanManager.LightHeight} name
 * ({@code One}..{@code Eleven} → progress 0..10). The factory shows the plate on that
 * callback; {@code Settings.System.light_height} is never written by the knob.
 *
 * <p>The proxy keeps one callback slot per service, and the launcher is the client that actually
 * receives it (TPMS keeps refreshing through the same binder). SystemUI therefore never registers
 * a second callback — doing so risks displacing the launcher's slot — and instead consumes the
 * relay the launcher broadcasts for every {@code onCarSettingsChangeNotify}.
 */
public final class CanLightHeightBridge {
    private static final String TAG = "CarDeck.LightHeight";
    /** Relay sent by the launcher after it receives {@code onCarSettingsChangeNotify}. */
    static final String ACTION_CAN_CAR_SETTINGS =
            "com.android.systemui.cardeck.action.CAN_CAR_SETTINGS";
    static final String EXTRA_CAN_OPTION = "option";
    static final String EXTRA_CAN_VALUE = "value";
    static final String OPTION_LIGHT_HEIGHT = "Option_LightHeight";
    static final String OPTION_SMART_VENTILATE = "Option_SmartVentilate";

    /** {@code CanManager.LightHeight} declaration order. {@code value} is the ordinal. */
    private static final String[] STEPS = {
            "One", "Two", "Three", "Four", "Five", "Six",
            "Seven", "Eight", "Nine", "Ten", "Eleven"
    };

    private static Context sContext;
    private static BroadcastReceiver sRelay;

    private CanLightHeightBridge() {}

    /** {@code One}→0 … {@code Eleven}→10. Numeric 0..10 is accepted. {@code Invalid} is ignored. */
    public static Integer stepFor(String value) {
        if (value == null) {
            return null;
        }
        String name = value.trim();
        if (name.length() == 0 || "Invalid".equals(name)) {
            return null;
        }
        for (int i = 0; i < STEPS.length; i++) {
            if (STEPS[i].equals(name)) {
                return Integer.valueOf(i);
            }
        }
        try {
            int parsed = Integer.parseInt(name);
            if (parsed >= 0 && parsed < STEPS.length) {
                return Integer.valueOf(parsed);
            }
        } catch (NumberFormatException ignored) {
            // not a numeric step
        }
        return null;
    }

    /** Factory {@code SmartVentilate.ON}. Anything else, including {@code OFF}, stays quiet. */
    public static boolean ventilateOn(String value) {
        return value != null && "ON".equals(value.trim());
    }

    public static void start(Context context) {
        if (context == null) {
            return;
        }
        sContext = context.getApplicationContext() != null
                ? context.getApplicationContext() : context;
        registerRelay(sContext);
    }

    public static void stop() {
        final BroadcastReceiver relay = sRelay;
        final Context context = sContext;
        sRelay = null;
        sContext = null;
        if (relay == null || context == null) {
            return;
        }
        try {
            context.unregisterReceiver(relay);
        } catch (Throwable ignored) {
            // already gone with the process
        }
    }

    private static void registerRelay(Context context) {
        if (context == null || sRelay != null) {
            return;
        }
        try {
            BroadcastReceiver relay = new BroadcastReceiver() {
                @Override
                public void onReceive(Context ctx, Intent intent) {
                    if (intent == null) {
                        return;
                    }
                    dispatch(intent.getStringExtra(EXTRA_CAN_OPTION),
                            intent.getStringExtra(EXTRA_CAN_VALUE));
                }
            };
            context.registerReceiver(relay, new IntentFilter(ACTION_CAN_CAR_SETTINGS));
            sRelay = relay;
            Log.i(TAG, "car-setting relay registered");
        } catch (Throwable t) {
            Log.w(TAG, "car-setting relay failed: " + t);
        }
    }

    /** One entry for every delivery path, so both options share the same routing. */
    private static void dispatch(String option, String value) {
        if (OPTION_LIGHT_HEIGHT.equals(option)) {
            showLight(value);
        } else if (OPTION_SMART_VENTILATE.equals(option)) {
            showVentilate(value);
        }
    }

    private static void showLight(final String value) {
        final Integer step = stepFor(value);
        final Context context = sContext;
        if (step == null || context == null) {
            Log.i(TAG, "ignore " + value);
            return;
        }
        new Handler(context.getMainLooper()).post(new Runnable() {
            @Override
            public void run() {
                OptionLightPanel.getInstance(context).show(step.intValue());
            }
        });
    }

    private static void showVentilate(final String value) {
        final Context context = sContext;
        if (!ventilateOn(value) || context == null) {
            Log.i(TAG, "ignore ventilate " + value);
            return;
        }
        new Handler(context.getMainLooper()).post(new Runnable() {
            @Override
            public void run() {
                SmartVentilatePanel.getInstance(context).show();
            }
        });
    }
}
