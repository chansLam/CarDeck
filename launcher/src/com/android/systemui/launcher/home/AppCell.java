package com.android.systemui.launcher.home;

import android.content.Context;
import android.graphics.ColorFilter;
import android.graphics.PixelFormat;
import android.graphics.drawable.Drawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.android.systemui.car.CarApp;
import com.android.systemui.car.CarAppLauncher;
import com.android.systemui.ui.GlassSurface;
import com.android.systemui.ui.HomeMetrics;

/**
 * One desktop cell: a shared glass app card, then a centered white label below it.
 *
 * <p>The cell also owns the gesture that turns a long press into a drag: the menu shows at the
 * platform long-press timeout, and keeping the finger down and moving hands the stroke to
 * {@link GridPage}. The {@code requestDisallowInterceptTouchEvent} call is what stops the pager
 * from turning the same stroke into a page swipe.
 */
public final class AppCell extends LinearLayout {

    public final CarApp entry;

    private final ImageView mIcon;
    private final TextView mLabel;
    private final CellBackdrop mBackdrop;
    private final GridPage mPage;
    private final int mSlop;
    private boolean mLongPressed;
    private boolean mDragging;
    private float mDownRawX;
    private float mDownRawY;

    public AppCell(Context context, CarApp entry, GridPage page) {
        this(context, entry, page,
                HomeMetrics.cellWidth, HomeMetrics.cellHeight,
                HomeMetrics.iconSize, HomeMetrics.showLabels);
    }

    /** Explicit-metrics constructor used by live desktop preview without mutating static HomeMetrics. */
    public AppCell(Context context, CarApp entry, GridPage page,
                   int cellWidthPx, int cellHeightPx, int iconSizePx, boolean showLabel) {
        super(context);
        this.entry = entry;
        mPage = page;
        mSlop = Math.max(16, ViewConfiguration.get(context).getScaledTouchSlop() * 2);
        setOrientation(VERTICAL);

        int cellH = Math.max(80, cellHeightPx);
        int cellW = Math.max(80, cellWidthPx);
        int labelTextSize = cellH < 160 ? 20 : (cellH < 200 ? 24 : HomeMetrics.LABEL_TEXT_SIZE);
        int labelTopMargin = cellH < 160 ? 8 : (cellH < 200 ? 14 : HomeMetrics.LABEL_TOP_MARGIN);
        int maxCardHeight = showLabel
                ? Math.max(64, cellH - labelTextSize - labelTopMargin)
                : Math.max(64, cellH);
        int maxIconSize = Math.min(
                cellW - 2 * HomeMetrics.APP_CARD_PADDING,
                maxCardHeight - 2 * HomeMetrics.APP_CARD_PADDING);
        int iconSize = Math.min(dp(iconSizePx), maxIconSize);
        iconSize = Math.max(48, iconSize);
        int cardWidth = Math.min(cellW, iconSize + 2 * HomeMetrics.APP_CARD_PADDING);
        int cardHeight = Math.min(maxCardHeight, iconSize + 2 * HomeMetrics.APP_CARD_PADDING);

        setGravity(showLabel ? Gravity.CENTER_HORIZONTAL : Gravity.CENTER);

        mIcon = new ImageView(context);
        mIcon.setScaleType(ImageView.ScaleType.FIT_CENTER);
        android.graphics.drawable.Drawable resolvedIcon = entry.iconDrawable;
        if (resolvedIcon == null && entry.icon != 0) {
            try {
                resolvedIcon = context.getResources().getDrawable(entry.icon);
            } catch (Throwable ignored) {
                resolvedIcon = null;
            }
        }
        if (resolvedIcon == null || com.android.systemui.car.OemAppIcons.isDefaultActivityIcon(context, resolvedIcon)) {
            resolvedIcon = com.android.systemui.car.OemAppIcons.resolve(
                    context, entry.pkg, entry.label, resolvedIcon);
        }
        mIcon.setImageDrawable(resolvedIcon);
        com.android.systemui.ui.CarDeckTheme.Palette initPalette =
                com.android.systemui.ui.CarDeckTheme.current(context);
        FrameLayout card = new FrameLayout(context);
        float cardRadius = Math.min(cardWidth, cardHeight) * 0.1f;
        card.setBackgroundDrawable(mBackdrop = new CellBackdrop(initPalette, cardRadius));
        LayoutParams cardParams = new LayoutParams(cardWidth, cardHeight);
        cardParams.gravity = Gravity.CENTER_HORIZONTAL;
        card.addView(mIcon, new FrameLayout.LayoutParams(
                iconSize, iconSize, Gravity.CENTER));
        addView(card, cardParams);

        mLabel = new TextView(context);
        mLabel.setText(entry.label);
        mLabel.setTextColor(0xFFFFFFFF);
        mLabel.setTextSize(TypedValue.COMPLEX_UNIT_PX, dp(labelTextSize));
        mLabel.setSingleLine(true);
        mLabel.setEllipsize(android.text.TextUtils.TruncateAt.END);
        mLabel.setGravity(Gravity.CENTER_HORIZONTAL);
        mLabel.setVisibility(showLabel ? VISIBLE : GONE);
        LayoutParams labelParams = new LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        labelParams.gravity = Gravity.CENTER_HORIZONTAL;
        labelParams.topMargin = dp(labelTopMargin);
        addView(mLabel, labelParams);
        mBackdrop.applyTheme(initPalette);

        setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(android.view.View v) {
                CarAppLauncher.launch(getContext(), entry);
            }
        });
    }

    /** Refreshes the shared card surface and keeps the reference white label. */
    public void applyTheme(com.android.systemui.ui.CarDeckTheme.Palette palette) {
        if (palette == null) {
            return;
        }
        if (mBackdrop != null) {
            mBackdrop.applyTheme(palette);
        }
        if (mLabel != null) {
            mLabel.setTextColor(0xFFFFFFFF);
        }
    }

    /** Set by the page's long-click listener: from now on the stroke may become a drag. */
    void markLongPressed() {
        mLongPressed = true;
    }

    /**
     * The long press is what unlocks reordering, so it must also stop the pager from turning the
     * follow-up stroke into a page swipe — otherwise the ancestor intercepts the first MOVE and
     * the cell never sees a drag at all.
     */
    @Override
    public boolean performLongClick() {
        mLongPressed = true;
        requestDisallowInterceptTouchEvent(true);
        boolean handled = super.performLongClick();
        android.util.Log.d("CarDeck.Desktop", "longClick " + entry.label + " handled=" + handled);
        return handled;
    }

    @Override
    public boolean onTouchEvent(MotionEvent ev) {
        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                mDownRawX = ev.getRawX();
                mDownRawY = ev.getRawY();
                mLongPressed = false;
                mDragging = false;
                break;
            case MotionEvent.ACTION_MOVE:
                if (mDragging) {
                    mPage.moveDrag(ev.getRawX(), ev.getRawY());
                    return true;
                }
                if (mLongPressed) {
                    float dx = ev.getRawX() - mDownRawX;
                    float dy = ev.getRawY() - mDownRawY;
                    if (dx * dx + dy * dy > (float) mSlop * mSlop) {
                        mDragging = true;
                        mLongPressed = false;
                        setPressed(false);
                        // The pager would otherwise treat this as a page swipe.
                        requestDisallowInterceptTouchEvent(true);
                        mPage.beginDrag(this, ev.getRawX(), ev.getRawY());
                        return true;
                    }
                }
                break;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                if (mDragging) {
                    mDragging = false;
                    mLongPressed = false;
                    requestDisallowInterceptTouchEvent(false);
                    mPage.endDrag();
                    return true;
                }
                if (mLongPressed) {
                    // Menu-only gesture: give the pager its interception back for the next stroke.
                    requestDisallowInterceptTouchEvent(false);
                }
                mLongPressed = false;
                break;
            default:
                break;
        }
        return super.onTouchEvent(ev);
    }

    @Override
    public void setPressed(boolean pressed) {
        super.setPressed(pressed);
        float scale = pressed ? 0.94f : 1f;
        setScaleX(scale);
        setScaleY(scale);
        setAlpha(pressed ? 0.82f : 1f);
    }

    private int dp(int value) {
        return value;
    }

    /** Per-cell card backed by the shared GlassSurface app-grid drawing style. */
    private static final class CellBackdrop extends Drawable implements Drawable.Callback {

        private final GlassSurface mGlass;
        private boolean mPressed;

        CellBackdrop(com.android.systemui.ui.CarDeckTheme.Palette palette, float cornerRadius) {
            mGlass = GlassSurface.forAppCell(palette, cornerRadius);
            mGlass.setCallback(this);
        }

        void applyTheme(com.android.systemui.ui.CarDeckTheme.Palette palette) {
            mGlass.applyTheme(palette);
            invalidateSelf();
        }

        @Override
        public boolean isStateful() {
            return true;
        }

        @Override
        protected boolean onStateChange(int[] state) {
            boolean pressed = false;
            for (int i = 0; i < state.length; i++) {
                if (state[i] == android.R.attr.state_pressed) {
                    pressed = true;
                    break;
                }
            }
            if (pressed != mPressed) {
                mPressed = pressed;
                mGlass.setSelected(pressed);
                invalidateSelf();
            }
            return true;
        }

        @Override
        public void draw(android.graphics.Canvas canvas) {
            mGlass.setBounds(getBounds());
            mGlass.draw(canvas);
        }

        @Override
        public void setAlpha(int alpha) {
            mGlass.setAlpha(alpha);
        }

        @Override
        public void setColorFilter(ColorFilter cf) {
            mGlass.setColorFilter(cf);
        }

        @Override
        public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }

        @Override
        public void invalidateDrawable(Drawable who) {
            invalidateSelf();
        }

        @Override
        public void scheduleDrawable(Drawable who, Runnable what, long when) {
            scheduleSelf(what, when);
        }

        @Override
        public void unscheduleDrawable(Drawable who, Runnable what) {
            unscheduleSelf(what);
        }
    }
}
