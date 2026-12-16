package com.android.systemui.bridge;

import android.app.Dialog;
import android.util.Log;
import android.view.Window;
import android.view.WindowManager;

/**
 * Hidden WindowManager window type constants (KitKat / API 19 values).
 *
 * <p>{@code WindowManager.LayoutParams.TYPE_STATUS_BAR} and friends are marked
 * {@code @hide} in the public SDK, so they are mirrored here as plain ints.
 * Values match {@code android.view.WindowManager.LayoutParams} on API 19.
 */
public final class WindowTypes {
    private static final String TAG = "CarDeck.WindowTypes";

    private WindowTypes() {}

    public static final int TYPE_STATUS_BAR = 2000;
    public static final int TYPE_SEARCH_BAR = 2001;
    public static final int TYPE_PHONE = 2002;
    public static final int TYPE_SYSTEM_ALERT = 2003;
    public static final int TYPE_KEYGUARD = 2004;
    public static final int TYPE_TOAST = 2005;
    public static final int TYPE_SYSTEM_OVERLAY = 2006;
    public static final int TYPE_PRIORITY_PHONE = 2007;
    public static final int TYPE_SYSTEM_DIALOG = 2008;
    public static final int TYPE_STATUS_BAR_PANEL = 2009;
    public static final int TYPE_KEYGUARD_DIALOG = WindowManager.LayoutParams.TYPE_KEYGUARD_DIALOG;
    public static final int TYPE_SYSTEM_ERROR = WindowManager.LayoutParams.TYPE_SYSTEM_ERROR;
    /** Public overlay a non-system process (the AVD build) is allowed to add. */
    public static final int TYPE_APPLICATION_OVERLAY = 2038;

    /**
     * Privileged system types first, then the public overlay. The head unit accepts the first
     * type; an emulator rejects 2000–2010 and succeeds on {@link #TYPE_APPLICATION_OVERLAY}.
     */
    public static final int[] OVERLAY_TYPE_CHAIN = new int[] {
            TYPE_SYSTEM_ERROR,
            TYPE_SYSTEM_ALERT,
            TYPE_PHONE,
            TYPE_APPLICATION_OVERLAY
    };

    /** Shows a system HUD dialog, stepping down the overlay chain when a type is rejected. */
    public static void show(Dialog dialog) {
        if (dialog == null) {
            return;
        }
        Window window = dialog.getWindow();
        int first = TYPE_SYSTEM_ERROR;
        if (window != null) {
            first = window.getAttributes().type;
        }
        Throwable last = null;
        int[] types = new int[OVERLAY_TYPE_CHAIN.length + 1];
        types[0] = first;
        int n = 1;
        for (int i = 0; i < OVERLAY_TYPE_CHAIN.length; i++) {
            if (OVERLAY_TYPE_CHAIN[i] != first) {
                types[n++] = OVERLAY_TYPE_CHAIN[i];
            }
        }
        for (int i = 0; i < n; i++) {
            if (window != null) {
                WindowManager.LayoutParams lp = window.getAttributes();
                lp.type = types[i];
                window.setAttributes(lp);
            }
            try {
                if (dialog.isShowing()) {
                    dialog.dismiss();
                }
            } catch (Throwable ignored) {
            }
            try {
                dialog.show();
                return;
            } catch (Throwable t) {
                last = t;
                Log.w(TAG, "dialog type=" + types[i] + " rejected: " + t);
            }
        }
        if (last != null) {
            Log.e(TAG, "dialog failed on every window type", last);
        }
    }
    public static final int TYPE_INPUT_METHOD = 2011;
    public static final int TYPE_INPUT_METHOD_DIALOG = 2012;
    public static final int TYPE_WALLPAPER = 2013;
    public static final int TYPE_STATUS_BAR_SUB_PANEL = 2014;
    public static final int TYPE_SEARCH_BAR_SUB_PANEL = 2015;
    public static final int TYPE_NAVIGATION_BAR = 2019;
    public static final int TYPE_NAVIGATION_BAR_PANEL = 2024;
    public static final int TYPE_VOLUME_OVERLAY = 2020;
    public static final int TYPE_BOOT_PROGRESS = 2021;
    public static final int TYPE_POINTER = 2022;
    public static final int TYPE_DISPLAY_OVERLAY = 2026;
    public static final int TYPE_MAGNIFICATION_OVERLAY = 2027;
    public static final int TYPE_DREAM = 2023;
}
