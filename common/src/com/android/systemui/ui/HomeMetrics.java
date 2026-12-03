package com.android.systemui.ui;

import android.content.Context;

import com.android.systemui.perf.CarDeckBgPool;
import com.android.systemui.perf.DiskCacheStore;

import java.util.concurrent.Executor;

/** Factory {@code AppsConfig} metrics, in physical px (1920x720 canvas, 1:1). */
public final class HomeMetrics {
    public static final int PAGE_PAD_LEFT = 80;
    public static final int PAGE_PAD_RIGHT = 80;
    public static final int PAGE_PAD_TOP = 60;
    public static final int PAGE_PAD_BOTTOM = 84;

    public static final int COLUMNS = 5;
    public static final int ROWS = 2;
    public static final int CELL_WIDTH = 236;
    public static final int CELL_HEIGHT = 260;
    public static final int CELL_MARGIN_LEFT = 56;
    public static final int CELL_MARGIN_RIGHT = 32;
    public static final int CELL_MARGIN_TOP = 24;

    public static final int ICON_SIZE = 100;
    public static final int ICON_TOP_MARGIN = 18;
    public static final int LABEL_TEXT_SIZE = 28;
    public static final int LABEL_TOP_MARGIN = 16;

    /** App-grid card bounds. The label sits below this card on the page. */
    public static final int APP_CARD_PADDING = 10;
    public static final int APP_CARD_WIDTH = ICON_SIZE + 2 * APP_CARD_PADDING;
    public static final int APP_CARD_HEIGHT = ICON_SIZE + 2 * APP_CARD_PADDING;

    public static final int MARKER_HEIGHT = 23;
    public static final int MARKER_STROKE = 4;
    public static final int MARKER_LONG = 100;
    public static final int MARKER_SHORT = 50;
    public static final int MARKER_GAP = 50;
    public static final int MARKER_ACTIVE = 0xFFFFFFFF;
    public static final int MARKER_INACTIVE = 0x6FFFFFFF;

    public static final int CLUSTER_HEIGHT = 52;
    public static final int CLUSTER_TOP = 0;
    public static final int CLUSTER_RIGHT = 24;
    /** Vertical top offset reserved for the borderless top-edge status bar. */
    public static final int STATUS_BAR_RESERVED_HEIGHT = 60;
    public static final int CLUSTER_ICON = 40;
    public static final int CLUSTER_ICON_GAP = 12;
    public static final int CLUSTER_CLOCK_TEXT = 24;
    public static final int CLUSTER_CLOCK_COLOR = 0xB3000000;

    /** Screen canvas baseline for dynamic grid computations. */
    public static final int CANVAS_WIDTH = 1920;
    public static final int CANVAS_HEIGHT = 720;

    /**
     * Returns the horizontal breathing margin used by the home-card layout for a desktop page.
     * The compact rail layout keeps a 20 px edge, while the full 1920 px canvas keeps the factory
     * 80 px edge around the 1760 px card span.
     */
    public static int edgeMarginForPage(int pageWidth) {
        if (pageWidth >= CANVAS_WIDTH) {
            return PAGE_PAD_LEFT + (pageWidth - CANVAS_WIDTH) / 2;
        }
        int compactWidth = CANVAS_WIDTH - PAGE_PAD_LEFT * 2;
        if (pageWidth >= compactWidth + 40) {
            return (pageWidth - compactWidth) / 2;
        }
        return 20;
    }

    /** Dynamic active grid metrics (default to factory 5x2). */
    public static volatile int columns = COLUMNS;
    public static volatile int rows = ROWS;
    public static volatile int cellWidth = CELL_WIDTH;
    public static volatile int cellHeight = CELL_HEIGHT;
    public static volatile int cellMarginLeft = CELL_MARGIN_LEFT;
    public static volatile int cellMarginRight = CELL_MARGIN_RIGHT;
    public static volatile int cellMarginTop = CELL_MARGIN_TOP;
    public static volatile int iconSize = ICON_SIZE;
    public static volatile boolean showLabels = true;

    private static final Executor METRICS_LOADER = CarDeckBgPool.newSerialExecutor();
    private static volatile String sLoadedKey;
    private static volatile GridLayout sLoadedGrid;

    private HomeMetrics() {
    }

    /** Pure layout result for a given grid configuration (unit-testable without Context). */
    public static final class GridLayout {
        public final int columns;
        public final int rows;
        public final int cellWidth;
        public final int cellHeight;
        public final int marginLeft;
        public final int marginRight;
        public final int marginTop;
        public final int cardWidth;
        public final int cardHeight;
        public final int columnStep;
        public final int rowStep;

        public GridLayout(int columns, int rows, int cellWidth, int cellHeight,
                          int marginLeft, int marginRight, int marginTop) {
            this.columns = columns;
            this.rows = rows;
            this.cellWidth = cellWidth;
            this.cellHeight = cellHeight;
            this.marginLeft = marginLeft;
            this.marginRight = marginRight;
            this.marginTop = marginTop;
            this.cardWidth = ICON_SIZE + 2 * APP_CARD_PADDING;
            this.cardHeight = ICON_SIZE + 2 * APP_CARD_PADDING;
            this.columnStep = cellWidth + marginLeft + marginRight;
            this.rowStep = cellHeight + marginTop;
        }

        public int left(int column) {
            return PAGE_PAD_LEFT + marginLeft + column * (cellWidth + marginLeft + marginRight);
        }

        public int top(int row) {
            return PAGE_PAD_TOP + marginTop + row * (cellHeight + marginTop);
        }

        public int totalSpanWidth() {
            return left(columns - 1) + cellWidth - left(0);
        }

        public int totalBottom() {
            return top(rows - 1) + cellHeight;
        }

        public int pageCapacity() {
            return columns * rows;
        }
    }

    /**
     * Computes grid metrics for {@code (cols, rows)} so total width stays inside
     * {@code [PAGE_PAD_LEFT, CANVAS_WIDTH - PAGE_PAD_RIGHT]} and total height stays inside
     * {@code [PAGE_PAD_TOP, CANVAS_HEIGHT - PAGE_PAD_BOTTOM]}. Default 5x2 preserves exact
     * factory numbers.
     */
    public static GridLayout computeGrid(int colsRaw, int rowsRaw) {
        int c = CarDeckSettings.normalizeGridCols(colsRaw);
        int r = CarDeckSettings.normalizeGridRows(rowsRaw);
        if (c == COLUMNS && r == ROWS) {
            return new GridLayout(COLUMNS, ROWS, CELL_WIDTH, CELL_HEIGHT,
                    CELL_MARGIN_LEFT, CELL_MARGIN_RIGHT, CELL_MARGIN_TOP);
        }
        int availW = CANVAS_WIDTH - PAGE_PAD_LEFT - PAGE_PAD_RIGHT; // 1760
        int availH = CANVAS_HEIGHT - PAGE_PAD_TOP - PAGE_PAD_BOTTOM; // 576
        // Keep horizontal margins compact when columns == 6 so cells stay generous, and also
        // ensure total span fits inside the 1776 px rail-reduced desktop width (~1680 px inner).
        int maxSpan = 1660;
        int gapX = c >= 6 ? 24 : (c == 5 ? 44 : 64);
        int ml = gapX / 2;
        int mr = gapX - ml;
        int cw = Math.min(CELL_WIDTH, (Math.min(availW, maxSpan) - c * gapX) / c);
        cw = Math.max(140, cw);

        int mt = r >= 4 ? 10 : (r == 3 ? 16 : CELL_MARGIN_TOP);
        int ch = Math.min(CELL_HEIGHT, (availH - (r + 1) * mt) / r);
        ch = Math.max(112, ch);
        return new GridLayout(c, r, cw, ch, ml, mr, mt);
    }

    /** Reads grid / icon / label settings from {@code Settings.System} and updates active metrics. */
    public static void apply(Context context) {
        int c = CarDeckSettings.getGridCols(context);
        int r = CarDeckSettings.getGridRows(context);
        int icon = CarDeckSettings.getIconSize(context);
        boolean labels = CarDeckSettings.showDesktopLabels(context);
        String key = cacheKey(context, c, r, icon, labels);
        GridLayout loaded = sLoadedGrid;
        if (loaded != null && key.equals(sLoadedKey)) {
            applyLoaded(loaded, icon, labels);
            return;
        }
        applyValues(c, r, icon, labels);
        final GridLayout computed = new GridLayout(columns, rows, cellWidth, cellHeight,
                cellMarginLeft, cellMarginRight, cellMarginTop);
        persistAsync(context, key, computed);
    }

    /** Applies explicit values directly (used by {@link #apply(Context)} and tests). */
    public static void applyValues(int colsRaw, int rowsRaw, int iconSizeRaw, boolean labels) {
        GridLayout g = computeGrid(colsRaw, rowsRaw);
        columns = g.columns;
        rows = g.rows;
        cellWidth = g.cellWidth;
        cellHeight = g.cellHeight;
        cellMarginLeft = g.marginLeft;
        cellMarginRight = g.marginRight;
        cellMarginTop = g.marginTop;
        iconSize = CarDeckSettings.normalizeIconSize(iconSizeRaw);
        showLabels = labels;
    }

    /** Resets dynamic metrics back to factory defaults (5x2, 100px icon, labels shown). */
    public static void resetDefaults() {
        applyValues(COLUMNS, ROWS, ICON_SIZE, true);
    }

    public static int pageCapacity() {
        return Math.max(1, columns * rows);
    }

    public static int gridLeft(int column) {
        return PAGE_PAD_LEFT + cellMarginLeft + column * (cellWidth + cellMarginLeft + cellMarginRight);
    }

    public static int gridTop(int row) {
        return PAGE_PAD_TOP + cellMarginTop + row * (cellHeight + cellMarginTop);
    }

    /** Starts a non-blocking read of the metrics for the current display and theme. */
    public static void preloadAsync(final Context context) {
        if (context == null) {
            return;
        }
        final Context app = context.getApplicationContext() != null
                ? context.getApplicationContext() : context;
        METRICS_LOADER.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    int c = CarDeckSettings.getGridCols(app);
                    int r = CarDeckSettings.getGridRows(app);
                    int icon = CarDeckSettings.getIconSize(app);
                    boolean labels = CarDeckSettings.showDesktopLabels(app);
                    String key = cacheKey(app, c, r, icon, labels);
                    byte[] bytes = new DiskCacheStore(app, "warmcache/metrics").get(key);
                    GridLayout grid = parse(bytes);
                    if (grid == null) {
                        grid = computeGrid(c, r);
                        persistAsync(app, key, grid);
                    }
                    sLoadedKey = key;
                    sLoadedGrid = grid;
                } catch (Throwable ignored) {
                    // The synchronous computation in apply() remains the fallback.
                }
            }
        });
    }

    /** Clears the in-process preload after an explicit theme/settings invalidation. */
    public static void clearPreloadForTest() {
        sLoadedKey = null;
        sLoadedGrid = null;
    }

    private static void applyLoaded(GridLayout grid, int icon, boolean labels) {
        columns = grid.columns;
        rows = grid.rows;
        cellWidth = grid.cellWidth;
        cellHeight = grid.cellHeight;
        cellMarginLeft = grid.marginLeft;
        cellMarginRight = grid.marginRight;
        cellMarginTop = grid.marginTop;
        iconSize = CarDeckSettings.normalizeIconSize(icon);
        showLabels = labels;
    }

    private static String cacheKey(Context context, int cols, int rows, int icon, boolean labels) {
        android.util.DisplayMetrics dm = context.getResources().getDisplayMetrics();
        CarDeckTheme.Palette palette = CarDeckTheme.current(context);
        return "metrics|" + dm.widthPixels + "x" + dm.heightPixels + "|dpi=" + dm.densityDpi
                + "|theme=" + palette.themeId + "|night=" + (palette.night ? 1 : 0)
                + "|grid=" + cols + "x" + rows + "|icon=" + icon + "|labels=" + (labels ? 1 : 0);
    }

    private static void persistAsync(final Context context, final String key,
                                     final GridLayout grid) {
        final String value = grid.columns + "|" + grid.rows + "|" + grid.cellWidth + "|"
                + grid.cellHeight + "|" + grid.marginLeft + "|" + grid.marginRight + "|"
                + grid.marginTop + "|" + grid.cardWidth + "|" + grid.cardHeight + "|"
                + grid.columnStep + "|" + grid.rowStep + "|" + grid.totalBottom();
        METRICS_LOADER.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    new DiskCacheStore(context, "warmcache/metrics")
                            .put(key, value.getBytes("UTF-8"));
                } catch (Throwable ignored) {
                }
            }
        });
    }

    private static GridLayout parse(byte[] bytes) {
        if (bytes == null) {
            return null;
        }
        try {
            String[] fields = new String(bytes, "UTF-8").split("\\|", -1);
            if (fields.length < 7) {
                return null;
            }
            int c = Integer.parseInt(fields[0]);
            int r = Integer.parseInt(fields[1]);
            int cw = Integer.parseInt(fields[2]);
            int ch = Integer.parseInt(fields[3]);
            int ml = Integer.parseInt(fields[4]);
            int mr = Integer.parseInt(fields[5]);
            int mt = Integer.parseInt(fields[6]);
            GridLayout expected = computeGrid(c, r);
            if (expected.columns != c || expected.rows != r || cw <= 0 || ch <= 0) {
                return null;
            }
            return new GridLayout(c, r, cw, ch, ml, mr, mt);
        } catch (Throwable ignored) {
            return null;
        }
    }
}
