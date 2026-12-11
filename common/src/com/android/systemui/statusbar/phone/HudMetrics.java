package com.android.systemui.statusbar.phone;

import android.content.Context;
import android.graphics.Point;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;

import com.android.systemui.Diag;

/**
 * The one geometry contract every floating SystemUI HUD (volume, A/C, light height, smart
 * ventilation, brightness) is built on, so the cockpit never shows two different plate sizes.
 *
 * <p>Canvas is the design sheet: 1920x720 px at 160 dpi, 1 dp = 1 px. A HUD is always:
 * <ul>
 *   <li>{@link #HUD_WIDTH} px wide (720, or a 720 multiple for the very wide ones)</li>
 *   <li>horizontally centred on the real display ({@code x = (realW - w) / 2})</li>
 *   <li>bottom-aligned to {@link #HUD_BOTTOM} = 630 px, which is the volume plate's own bottom
 *       edge (y = 502 + 128). Taller plates grow upwards from the same baseline.</li>
 *   <li>corner radius {@code cardeck_v2_radius_panel}, side padding {@link #PAD_X}, rows at
 *       {@link #ROW_H}</li>
 * </ul>
 */
public final class HudMetrics {
    /** Floating plate width: the volume HUD's 720 px, the single width for every HUD. */
    public static final int HUD_WIDTH = 720;
    /** Volume HUD height (the reference plate). */
    public static final int HUD_HEIGHT = 128;
    /** Volume HUD top edge; every HUD shares its bottom edge. */
    public static final int HUD_TOP = 502;
    /** Shared baseline: bottom edge of the volume plate (502 + 128). */
    public static final int HUD_BOTTOM = HUD_TOP + HUD_HEIGHT;
    /** Block inner padding, left and right. */
    public static final int PAD_X = 24;
    /** Row height baseline used inside cards and the shade stack. */
    public static final int ROW_H = 88;
    /** In/out motion: fade + a short vertical slide, identical for every HUD. */
    public static final long ANIM_MS = 150;

    // ------------------------------------------------- factory plate boxes (1:1 with the stock
    // S311WT_SystemUI dialogs). The volume plate and the A/C plates are drawn exactly where the
    // factory drew them: the driver compares the overlay against the stock unit, and a plate that
    // sits 20-90 px off reads as a bug. Values come from the decompiled panels themselves:
    // WTVolumePanel (862x172 @ 494), AirConditionPanel (848/744 x 172 @ 486).

    /** Volume plate width for every channel (media / phone / navi / tts). */
    public static final int FACTORY_VOLUME_W = 862;
    /** Volume plate height. */
    public static final int FACTORY_VOLUME_H = 172;
    /** Volume plate top edge, as the factory sets {@code lp.y}. */
    public static final int FACTORY_VOLUME_TOP = 494;
    /** A/C plate top edge (all three layouts). */
    public static final int FACTORY_AC_TOP = 486;
    /** A/C dual-zone (high match) plate width. */
    public static final int FACTORY_AC_HIGH_W = 848;
    /** A/C single-zone and electric (medium / low match) plate width. */
    public static final int FACTORY_AC_MED_W = 744;
    /** A/C plate height (all three layouts). */
    public static final int FACTORY_AC_H = 172;

    // ------------------------------------------------------------- recents (task switcher)
    // The full-screen switcher is built in code (RecentsActivity), so its card geometry lives
    // here next to the plate geometry; design_tokens mirrors the same numbers for the layouts.

    /** Task card width; a 16:9 snapshot sits on top of an {@link #ROW_H} info row. */
    public static final int RECENTS_CARD_W = 560;
    /** 16:9 snapshot height (560 * 9 / 16). */
    public static final int RECENTS_THUMB_H = 315;
    /** Gap between the cards of the one row, on the shared block rhythm ({@link #PAD_X}). */
    public static final int RECENTS_GAP = PAD_X;
    /** App icon inside the card's info row. */
    public static final int RECENTS_ICON = 56;
    /** Close disc at the end of the info row (same size as the shade's toggle discs). */
    public static final int RECENTS_DISC = 44;
    /** Card corner radius: the {@code cardeck_v2_radius_card} token (iOS 26 Liquid Glass). */
    public static final int RECENTS_RADIUS = 24;
    /** Front-task marker: a 2 px accent bar along the card's top edge (progress-bar style). */
    public static final int RECENTS_ACCENT_H = 2;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private HudMetrics() {
    }

    /** Physical display width; falls back to the metrics (pin only fixes the dp density). */
    public static int screenWidth(Context ctx) {
        try {
            WindowManager wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
            if (wm != null) {
                Point size = new Point();
                wm.getDefaultDisplay().getRealSize(size);
                if (size.x > 0) {
                    return size.x;
                }
            }
        } catch (Throwable ignored) {
        }
        return ctx.getResources().getDisplayMetrics().widthPixels;
    }

    /** Left edge that centres a {@code width} px plate on the real display. */
    public static int centeredX(Context ctx, int width) {
        return Math.max(0, (screenWidth(ctx) - width) / 2);
    }

    /**
     * Places a WRAP_CONTENT dialog window on the shared baseline: top gravity, explicit width,
     * x centred, y derived from the measured height so the bottom lands on {@link #HUD_BOTTOM}.
     * Must be called on the main thread (layout measurement reads the view tree).
     */
    public static void applyBaseline(final Context ctx, final Window window,
                                     final View content, final int width, final String tag) {
        if (window == null || content == null) {
            return;
        }
        Runnable place = new Runnable() {
            @Override
            public void run() {
                int screenW = screenWidth(ctx);
                int screenH = ctx.getResources().getDisplayMetrics().heightPixels;
                int w = width > 0 ? width : HUD_WIDTH;
                int h = content.getHeight();
                if (h <= 0) {
                    h = HUD_HEIGHT;
                }
                WindowManager.LayoutParams lp = window.getAttributes();
                // KitKat centres a TOP-gravity dialog horizontally on its own; x stays 0 and the
                // measured width decides the left edge, which is exactly (realW - w) / 2.
                lp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
                lp.width = w;
                lp.height = h;
                lp.x = 0;
                lp.y = HUD_BOTTOM - h;
                if (screenH > 0 && lp.y + h > screenH) {
                    lp.y = Math.max(0, screenH - h);
                }
                window.setAttributes(lp);
                Diag.data(ctx, "PANEL " + tag, "w=" + w + " h=" + h
                        + " x=" + Math.max(0, (screenW - w) / 2) + " y=" + lp.y
                        + " radius=20 bottom=" + HUD_BOTTOM);
            }
        };
        content.post(place);
        // The dialog window is not measured until after show(); re-place once the layout settled.
        MAIN.postDelayed(place, 80L);
    }

    /** Fade + short rise from below, the one entry animation for every HUD. */
    public static void animateIn(final View content) {
        if (content == null) {
            return;
        }
        content.setAlpha(0f);
        content.setTranslationY(16f);
        content.animate().alpha(1f).translationY(0f).setDuration(ANIM_MS).start();
    }

    /** Mirrors {@link #animateIn}: fade out with the same 16 px slide. */
    public static void animateOut(final View content) {
        if (content == null) {
            return;
        }
        content.animate().alpha(0f).translationY(16f).setDuration(ANIM_MS).start();
    }
}
