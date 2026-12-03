package com.android.systemui.ui;

import android.content.Context;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;

import com.android.systemui.R;
import com.android.systemui.statusbar.phone.RailController;

/**
 * Desktop-embedded left sidebar occupying {@code x = 0..144} inside the desktop.
 *
 * <p>Reuses {@link RailController} directly so the visual geometry and behavior remain identical
 * to the former system rail without creating any {@code TYPE_NAVIGATION_BAR} window:
 * <ul>
 *   <li>144 px left column ({@link #RAIL_WIDTH_PX}), transparent root;</li>
 *   <li>116 px frosted glass capsule ({@code R.id.cardeck_rail_plate}) centered horizontally with
 *       10 px top/bottom inset;</li>
 *   <li>Up to 5 icon slots of 84x84 px, active package highlight ({@code cardeck_rail_active_pkg}),
 *       tap to launch, drag to reorder, long-press to open the replace/remove app picker backed by
 *       {@code AppCatalog.loadLaunchableApps} (sanitized labels matching DesktopApps).</li>
 * </ul>
 */
public final class DesktopRailView extends FrameLayout {

    /** Left rail column width in physical pixels (144 + 1776 = 1920). */
    public static final int RAIL_WIDTH_PX = 144;
    /** Frosted capsule width inside the 144 px rail column. */
    public static final int PLATE_WIDTH_PX = RailController.PLATE_WIDTH_PX;
    /** Individual icon slot width/height in physical pixels. */
    public static final int SLOT_SIZE_PX = RailController.SLOT_SIZE_PX;

    private final LinearLayout mPlate;
    private RailController mController;
    private final boolean mWatchTheme;
    private final boolean mBindImmediately;
    private boolean mBound;

    public DesktopRailView(Context context) {
        this(context, true);
    }

    public DesktopRailView(Context context, boolean watchTheme) {
        this(context, watchTheme, true);
    }

    /**
     * Creates the rail shell without touching PackageManager until it is attached.  The live
     * desktop uses this form so the first frame can draw while the pinned-app list and icons are
     * loaded after attachment.  The two-argument constructor remains eager for previews and
     * callers that inspect the rail before it is attached.
     */
    public DesktopRailView(Context context, boolean watchTheme, boolean bindImmediately) {
        super(context);
        mWatchTheme = watchTheme;
        mBindImmediately = bindImmediately;
        setBackground(null);
        setClipChildren(false);
        setClipToPadding(false);

        mPlate = new LinearLayout(context);
        mPlate.setId(R.id.cardeck_rail_plate);
        LayoutParams plateLp = new LayoutParams(PLATE_WIDTH_PX, ViewGroup.LayoutParams.MATCH_PARENT);
        plateLp.gravity = Gravity.CENTER_HORIZONTAL | Gravity.TOP;
        plateLp.topMargin = RailController.PLATE_VERTICAL_INSET_PX;
        plateLp.bottomMargin = RailController.PLATE_VERTICAL_INSET_PX;
        addView(mPlate, plateLp);

        if (mBindImmediately) {
            bindIfNeeded();
        }
    }

    private void bindIfNeeded() {
        if (mController == null) {
            mController = new RailController(getContext());
        }
        if (!mBound) {
            mBound = true;
            mController.bind(mPlate, mWatchTheme);
        }
    }

    /** Refreshes pinned apps and active highlight (called on desktop resume / setting change). */
    public void refresh() {
        if (!mBound) {
            return;
        }
        mController.refresh();
    }

    /** Re-tints the rail glass capsule live when theme or day/night mode changes. */
    public void applyTheme(CarDeckTheme.Palette palette) {
        if (mBound) {
            mController.applyTheme(palette);
        }
    }

    public LinearLayout getPlateView() {
        return mPlate;
    }

    public RailController getController() {
        if (mController == null) {
            mController = new RailController(getContext());
        }
        return mController;
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (mBindImmediately) {
            bindIfNeeded();
        } else {
            // Let the desktop's first traversal submit its frame before PackageManager/icon work.
            post(new Runnable() {
                @Override
                public void run() {
                    if (getWindowToken() != null) {
                        bindIfNeeded();
                    }
                }
            });
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        if (mBound) {
            mBound = false;
            mController.unbind();
        }
        super.onDetachedFromWindow();
    }
}
