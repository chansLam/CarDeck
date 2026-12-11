package com.android.systemui.launcher.home;

import android.content.Context;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;

import com.android.systemui.car.CarApp;
import com.android.systemui.ui.CarDeckTheme;
import com.android.systemui.ui.HomeMetrics;

import java.util.ArrayList;
import java.util.List;

/**
 * One 5 x 2 page of cells, laid out with the factory paddings/margins.
 *
 * <p>Interactions:
 * <ul>
 *   <li><b>long-press menu</b> — a stationary press opens the cell menu;</li>
 *   <li><b>drag to reorder</b> — keep holding after the menu appears and move: the cell is lifted
 *       and follows the finger between slots. Horizontal strokes before a long press stay with
 *       the pager, so page swiping is untouched; once a drag starts the cell calls
 *       {@code requestDisallowInterceptTouchEvent(true)} so the pager cannot steal the stroke.</li>
 * </ul>
 *
 * <p>The page owns the entry order; every landed drag is reported to the host so the desktop can
 * persist the whole grid, not just this page.
 */
public final class GridPage extends ViewGroup {

    /** Desktop-side hooks: order persistence, the long-press menu and drag hand-off. */
    public interface PageHost {
        void onPageReordered(GridPage page, List<CarApp> order);

        void onCellMenuRequested(GridPage page, CarApp entry, View cell);

        void onDragStarted(GridPage page);
    }

    private static final long SLOT_ANIM_MS = 160L;
    private static final float DRAG_SCALE = 1.10f;

    private final int mPageIndex;
    private final ArrayList<CarApp> mEntries = new ArrayList<>();
    private final ArrayList<AppCell> mCells = new ArrayList<>();
    private final PageHost mHost;
    private final HomeMetrics.GridLayout mFixedGrid;
    private final int[] mLocation = new int[2];

    private int mDragSlot = -1;
    private AppCell mDragCell;
    private float mGrabX;
    private float mGrabY;
    private boolean mOrderChanged;

    public GridPage(Context context, int pageIndex, List<CarApp> entries, PageHost host) {
        this(context, pageIndex, entries, host, null, HomeMetrics.iconSize, HomeMetrics.showLabels);
    }

    /**
     * Explicit-metrics constructor for live desktop preview so dragging sliders updates preview
     * pages smoothly without mutating global {@link HomeMetrics}.
     */
    public GridPage(Context context, int pageIndex, List<CarApp> entries, PageHost host,
                    HomeMetrics.GridLayout fixedGrid, int iconSizePx, boolean showLabels) {
        super(context);
        mPageIndex = pageIndex;
        mHost = host;
        mFixedGrid = fixedGrid;
        mEntries.addAll(entries);
        int cw = fixedGrid != null ? fixedGrid.cellWidth : HomeMetrics.cellWidth;
        int ch = fixedGrid != null ? fixedGrid.cellHeight : HomeMetrics.cellHeight;
        for (final CarApp entry : entries) {
            AppCell cell = fixedGrid != null
                    ? new AppCell(context, entry, this, cw, ch, iconSizePx, showLabels)
                    : new AppCell(context, entry, this);
            if (mHost != null) {
                cell.setOnLongClickListener(new OnLongClickListener() {
                    @Override
                    public boolean onLongClick(View v) {
                        if (mHost != null) {
                            mHost.onCellMenuRequested(GridPage.this, entry, v);
                        }
                        return true;
                    }
                });
            } else {
                cell.setClickable(false);
                cell.setLongClickable(false);
            }
            addView(cell);
            mCells.add(cell);
        }
        setClipChildren(false);
    }

    public int getPageIndex() {
        return mPageIndex;
    }

    /** Re-tints every cell label on theme change. */
    public void applyTheme(CarDeckTheme.Palette palette) {
        for (AppCell cell : mCells) {
            cell.applyTheme(palette);
        }
    }

    /** Current order, after any drag that landed. */
    public List<CarApp> getEntries() {
        return new ArrayList<>(mEntries);
    }

    // ------------------------------------------------------------------ drag, driven by AppCell

    /** Called by the cell once the finger has moved far enough after a long press. */
    public void beginDrag(AppCell cell, float rawX, float rawY) {
        if (mDragSlot >= 0) {
            // A previous stroke ended without the cell seeing UP (menu/installer stole the focus).
            // Starting a new drag must clear that ghost, otherwise the page refuses to lift again.
            abortDrag();
        }
        mDragSlot = mCells.indexOf(cell);
        if (mDragSlot < 0) {
            return;
        }
        mDragCell = cell;
        mOrderChanged = false;
        toLocal(rawX, rawY);
        mGrabX = mLocation[0] - cell.getLeft();
        mGrabY = mLocation[1] - cell.getTop();
        cell.setPressed(false);
        cell.animate().cancel();
        cell.setAlpha(1f);
        cell.setScaleX(DRAG_SCALE);
        cell.setScaleY(DRAG_SCALE);
        cell.setTranslationX(0f);
        cell.setTranslationY(0f);
        bringChildToFront(cell);
        positionDragCell(rawX, rawY);
        if (mHost != null) {
            mHost.onDragStarted(this);
        }
    }

    public void moveDrag(float rawX, float rawY) {
        if (mDragSlot < 0) {
            return;
        }
        positionDragCell(rawX, rawY);
        int target = slotAt(mLocation[0], mLocation[1]);
        if (target >= 0 && target != mDragSlot) {
            swapSlots(mDragSlot, target);
        }
    }

    public void endDrag() {
        final AppCell cell = mDragCell;
        final boolean changed = mOrderChanged;
        if (cell != null) {
            cell.animate().cancel();
            cell.setTranslationX(0f);
            cell.setTranslationY(0f);
            cell.animate().scaleX(1f).scaleY(1f).setDuration(SLOT_ANIM_MS).start();
        }
        mDragCell = null;
        mDragSlot = -1;
        mOrderChanged = false;
        if (changed && mHost != null) {
            mHost.onPageReordered(this, getEntries());
        }
    }

    public boolean isDragging() {
        return mDragSlot >= 0;
    }

    /**
     * Clears a drag whose ending stroke never arrived (focus lost to the installer, a scrim, or a
     * pager steal). Called on a fresh ACTION_DOWN and before a new lift, so a stuck page recovers
     * on the very next touch instead of only after HOME is recreated.
     */
    public void abortDrag() {
        if (mDragSlot < 0) {
            return;
        }
        Log_i("abort stuck drag slot=" + mDragSlot);
        if (mDragCell != null) {
            mDragCell.animate().cancel();
            mDragCell.setTranslationX(0f);
            mDragCell.setTranslationY(0f);
            mDragCell.setScaleX(1f);
            mDragCell.setScaleY(1f);
        }
        mDragCell = null;
        mDragSlot = -1;
        mOrderChanged = false;
        requestLayout();
    }

    private static void Log_i(String message) {
        android.util.Log.i("CarDeck.Grid", message);
    }

    // ------------------------------------------------------------------ slots

    /** Keeps the lifted cell under the finger, accounting for the slot it currently occupies. */
    private void positionDragCell(float rawX, float rawY) {
        if (mDragCell == null) {
            return;
        }
        toLocal(rawX, rawY);
        mDragCell.setTranslationX(mLocation[0] - mGrabX - mDragCell.getLeft());
        mDragCell.setTranslationY(mLocation[1] - mGrabY - mDragCell.getTop());
    }

    private void swapSlots(int from, int to) {
        final ArrayList<AppCell> before = new ArrayList<>(mCells);
        final int[] beforeLeft = new int[before.size()];
        final int[] beforeTop = new int[before.size()];
        for (int i = 0; i < before.size(); i++) {
            beforeLeft[i] = before.get(i).getLeft();
            beforeTop[i] = before.get(i).getTop();
        }
        CarApp movedEntry = mEntries.remove(from);
        mEntries.add(to, movedEntry);
        AppCell movedCell = mCells.remove(from);
        mCells.add(to, movedCell);
        mDragSlot = to;
        mOrderChanged = true;
        requestLayout();
        // Displaced neighbours glide into their new slot; the lifted cell stays under the finger.
        final AppCell lifted = mDragCell;
        post(new Runnable() {
            @Override
            public void run() {
                for (int i = 0; i < mCells.size(); i++) {
                    AppCell cell = mCells.get(i);
                    if (cell == lifted) {
                        continue;
                    }
                    int old = before.indexOf(cell);
                    if (old < 0) {
                        continue;
                    }
                    cell.animate().cancel();
                    cell.setTranslationX(beforeLeft[old] - cell.getLeft());
                    cell.setTranslationY(beforeTop[old] - cell.getTop());
                    cell.animate().translationX(0f).translationY(0f)
                            .setDuration(SLOT_ANIM_MS).start();
                }
            }
        });
    }

    /** Nearest slot to a point: outside the grid the closest cell still wins, clamped. */
    private int slotAt(float x, float y) {
        int best = -1;
        float bestDistance = Float.MAX_VALUE;
        for (int i = 0; i < mCells.size(); i++) {
            AppCell cell = mCells.get(i);
            float cx = (cell.getLeft() + cell.getRight()) / 2f;
            float cy = (cell.getTop() + cell.getBottom()) / 2f;
            float distance = (x - cx) * (x - cx) + (y - cy) * (y - cy);
            if (distance < bestDistance) {
                bestDistance = distance;
                best = i;
            }
        }
        return best;
    }

    /** Screen-relative finger point -> coordinates inside this page. */
    private void toLocal(float rawX, float rawY) {
        getLocationOnScreen(mLocation);
        mLocation[0] = Math.round(rawX) - mLocation[0];
        mLocation[1] = Math.round(rawY) - mLocation[1];
    }

    @Override
    public boolean onInterceptTouchEvent(MotionEvent ev) {
        // Every gesture reaches a cell first; drags are started from there, so nothing is
        // intercepted here and a plain horizontal stroke stays a page swipe.
        if (ev.getActionMasked() == MotionEvent.ACTION_DOWN && isDragging()) {
            abortDrag();
        }
        return false;
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec),
                MeasureSpec.getSize(heightMeasureSpec));
        int cw = mFixedGrid != null ? mFixedGrid.cellWidth : HomeMetrics.cellWidth;
        int ch = mFixedGrid != null ? mFixedGrid.cellHeight : HomeMetrics.cellHeight;
        // measureChild() would re-derive AT_MOST from the child LayoutParams; cell size comes from HomeMetrics.
        int childWidth = MeasureSpec.makeMeasureSpec(dp(cw), MeasureSpec.EXACTLY);
        int childHeight = MeasureSpec.makeMeasureSpec(dp(ch), MeasureSpec.EXACTLY);
        int count = getChildCount();
        for (int i = 0; i < count; i++) {
            getChildAt(i).measure(childWidth, childHeight);
        }
    }

    @Override
    protected void onLayout(boolean changed, int l, int t, int r, int b) {
        // Slots come from the entry order, not from the child index: a lifted cell is moved to
        // the front of the child list so it draws above its neighbours.
        int cols = Math.max(1, mFixedGrid != null ? mFixedGrid.columns : HomeMetrics.columns);
        int maxRows = Math.max(1, mFixedGrid != null ? mFixedGrid.rows : HomeMetrics.rows);
        int cw = Math.max(1, dp(mFixedGrid != null ? mFixedGrid.cellWidth : HomeMetrics.cellWidth));
        int ch = Math.max(1, dp(mFixedGrid != null ? mFixedGrid.cellHeight : HomeMetrics.cellHeight));
        int pageW = Math.max(cw, r - l);
        int pageH = Math.max(ch, b - t);

        // Use the same outer edge as the home-card page, then distribute app cells between those
        // edges. This keeps the all-apps page visually attached to the home-card boundaries on
        // both the full canvas and the rail-reduced canvas.
        int outerX = Math.min(Math.max(0, pageW - cw), HomeMetrics.edgeMarginForPage(pageW));
        int innerSpanX = Math.max(0, pageW - 2 * outerX - cw);

        // Evenly distribute rows across the full vertical band between top status bar reserve and
        // bottom page indicator strip, while keeping row 0 anchored at the top slot even when a
        // page has only a single row or single app.
        int topBound = dp(HomeMetrics.STATUS_BAR_RESERVED_HEIGHT);
        int bottomBound = Math.max(topBound + ch, pageH - dp(WidgetsPage.BOTTOM_STRIP));
        int availH = Math.max(ch, bottomBound - topBound);
        int outerY = 0;
        int innerSpanY = Math.max(0, availH - ch);

        for (int i = 0; i < mCells.size(); i++) {
            AppCell child = mCells.get(i);
            int column = i % cols;
            int row = i / cols;
            int x = cols == 1
                    ? (pageW - cw) / 2
                    : outerX + Math.round(column * (float) innerSpanX / (cols - 1));
            int y = maxRows == 1
                    ? topBound + (availH - ch) / 2
                    : topBound + outerY + Math.round(row * (float) innerSpanY / (maxRows - 1));
            child.layout(x, y, x + child.getMeasuredWidth(), y + child.getMeasuredHeight());
        }
    }

    private int dp(int value) {
        return value;
    }
}
