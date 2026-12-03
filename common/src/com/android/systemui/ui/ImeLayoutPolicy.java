package com.android.systemui.ui;

import android.content.Context;
import android.util.DisplayMetrics;
import android.util.Log;

import com.android.systemui.Diag;

/**
 * Landscape car-head-unit IME height & key-row geometry policy (1920x720@240dpi, API 19 safe).
 *
 * <p>On Android 4.4.2 1920x720 screens, unguarded IME windows or fullscreen host windows can
 * truncate the soft keyboard down to a single row ({@code q..p}). This policy computes a bounded
 * IME height budget {@code min(designHeight, floor(screenH * 0.42f))}, reserves candidate/toolbar
 * space, guarantees 4 letter rows + 1 function row (5 rows total) with {@code keyH >= 44px}, and
 * emits {@code IME.size h=<px> rows=<n> keyH=<px> screenH=<px>} diagnostics.
 */
public final class ImeLayoutPolicy {

    private static final String TAG = "CarDeck.IME";

    /** Max fraction of screen height the soft keyboard may occupy on landscape car screens. */
    public static final float MAX_SCREEN_HEIGHT_RATIO = 0.42f;
    /** Default design height for a 5-row compact landscape keyboard (px). */
    public static final int DEFAULT_DESIGN_HEIGHT_PX = 302;
    /** Required number of key rows: 4 alpha/digit rows + 1 space/enter function row. */
    public static final int REQUIRED_ROWS = 5;
    /** Minimum touchable key height in physical px on 1920x720@240dpi. */
    public static final int MIN_KEY_HEIGHT_PX = 44;
    /** Candidate / toolbar strip height reserved inside IME height (px). */
    public static final int CANDIDATE_BAR_HEIGHT_PX = 44;
    /** Vertical gap between key rows (px). */
    public static final int ROW_GAP_PX = 4;
    /** Bottom safe inset (px) so the bottom function row is never clipped by screen edge. */
    public static final int BOTTOM_SAFE_INSET_PX = 8;

    public static final class Metrics {
        public final int screenHeightPx;
        public final int imeHeightPx;
        public final int rows;
        public final int keyHeightPx;
        public final int candidateBarPx;
        public final int bottomSafePx;
        public final int visibleContentHeightPx;

        Metrics(int screenHeightPx, int imeHeightPx, int rows, int keyHeightPx,
                int candidateBarPx, int bottomSafePx, int visibleContentHeightPx) {
            this.screenHeightPx = screenHeightPx;
            this.imeHeightPx = imeHeightPx;
            this.rows = rows;
            this.keyHeightPx = keyHeightPx;
            this.candidateBarPx = candidateBarPx;
            this.bottomSafePx = bottomSafePx;
            this.visibleContentHeightPx = visibleContentHeightPx;
        }

        public String toLogLine() {
            return "IME.size h=" + imeHeightPx
                    + " rows=" + rows
                    + " keyH=" + keyHeightPx
                    + " screenH=" + screenHeightPx;
        }
    }

    private ImeLayoutPolicy() {}

    /**
     * Computes bounded IME metrics for the given screen height and desired design height.
     */
    public static Metrics compute(int screenHeightPx, int designHeightPx) {
        int safeScreenH = Math.max(480, screenHeightPx);
        int maxAllowed = (int) Math.floor(safeScreenH * MAX_SCREEN_HEIGHT_RATIO);
        int design = designHeightPx > 0 ? designHeightPx : DEFAULT_DESIGN_HEIGHT_PX;
        int imeHeight = Math.min(design, maxAllowed);

        int rows = REQUIRED_ROWS;
        int totalGaps = (rows - 1) * ROW_GAP_PX;
        int minKeysArea = rows * MIN_KEY_HEIGHT_PX + totalGaps;
        int candidateBar = CANDIDATE_BAR_HEIGHT_PX;
        int bottomSafe = BOTTOM_SAFE_INSET_PX;

        int availableForKeys = imeHeight - candidateBar - bottomSafe - totalGaps;
        if (availableForKeys < rows * MIN_KEY_HEIGHT_PX) {
            // Trim candidate bar down first (min 36px) and bottom inset (min 4px) so all 5 rows
            // stay >= 44px within the 0.42 * screenH budget.
            int deficit = rows * MIN_KEY_HEIGHT_PX - availableForKeys;
            int trimCand = Math.min(deficit, Math.max(0, candidateBar - 36));
            candidateBar -= trimCand;
            deficit -= trimCand;
            int trimBottom = Math.min(deficit, Math.max(0, bottomSafe - 4));
            bottomSafe -= trimBottom;
            availableForKeys = imeHeight - candidateBar - bottomSafe - totalGaps;
        }

        int keyHeight = Math.max(MIN_KEY_HEIGHT_PX, availableForKeys / rows);
        int usedHeight = candidateBar + rows * keyHeight + totalGaps + bottomSafe;
        if (usedHeight > imeHeight && imeHeight < minKeysArea + candidateBar + bottomSafe) {
            // Keep imeHeight bounded at maxAllowed while guaranteeing keyHeight >= 44 on 720p.
            keyHeight = Math.max(MIN_KEY_HEIGHT_PX,
                    (imeHeight - candidateBar - bottomSafe - totalGaps) / rows);
        }
        int visibleContentH = Math.max(200, safeScreenH - imeHeight);
        return new Metrics(safeScreenH, imeHeight, rows, keyHeight,
                candidateBar, bottomSafe, visibleContentH);
    }

    public static Metrics forContext(Context context) {
        int screenH = 720;
        if (context != null && context.getResources() != null) {
            DisplayMetrics dm = context.getResources().getDisplayMetrics();
            if (dm != null && dm.heightPixels > 0) {
                screenH = dm.heightPixels;
            }
        }
        return compute(screenH, DEFAULT_DESIGN_HEIGHT_PX);
    }

    public static Metrics logForContext(Context context, String source) {
        Metrics m = forContext(context);
        String line = m.toLogLine() + (source != null ? " src=" + source : "");
        Log.i(TAG, line);
        if (context != null) {
            Diag.data(context, TAG, line);
        }
        return m;
    }
}
