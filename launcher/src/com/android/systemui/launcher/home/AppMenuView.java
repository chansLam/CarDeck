package com.android.systemui.launcher.home;

import android.content.Context;
import android.graphics.Color;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.android.systemui.ui.CarDeckTheme;
import com.android.systemui.ui.GlassSurface;

/**
 * Long-press menu for a desktop cell: a frosted card with a title row and three actions, drawn
 * inside the desktop (not a {@link android.widget.PopupWindow}) so it uses the same glass style
 * as the cards and can be positioned exactly over the icon it belongs to.
 */
public final class AppMenuView extends FrameLayout {

    public interface Listener {
        void onPin();

        void onUninstall();

        void onRemove();

        void onAppInfo();
    }

    private static final int CARD_WIDTH_DP = 320;
    private static final int RADIUS_DP = GlassSurface.RADIUS_DIALOG;
    private static final int ROW_HEIGHT_DP = 64;
    private static final int TITLE_HEIGHT_DP = 54;
    private static final int ROW_TEXT_DP = 28;
    private static final int TITLE_TEXT_DP = 24;
    private static final int SCREEN_MARGIN_DP = 20;
    private static final int ANCHOR_GAP_DP = 12;

    private final LinearLayout mCard;
    private final Listener mListener;
    private final Runnable mDismiss;
    private final int mWidthPx;
    private final int mScrimColor = 0x33000000;

    private boolean mDismissed;

    /**
     * @param appInstalled whether the package exists, so the two package actions (uninstall and
     *                     app info) can be greyed out for tiles that only hold a stub entry
     */
    public AppMenuView(Context context, String title, boolean appInstalled,
            Listener listener, Runnable dismiss) {
        super(context);
        mListener = listener;
        mDismiss = dismiss;
        mWidthPx = dp(CARD_WIDTH_DP);
        setClickable(true);
        setFocusable(true);
        setBackgroundColor(mScrimColor);
        setAlpha(0f);

        CarDeckTheme.Palette palette = CarDeckTheme.current(context);
        mCard = new LinearLayout(context);
        mCard.setOrientation(LinearLayout.VERTICAL);
        mCard.setBackground(GlassSurface.forDialog(palette, dp(RADIUS_DP)));
        mCard.setClickable(true);
        mCard.setPadding(dp(8), dp(8), dp(8), dp(10));

        TextView header = new TextView(context);
        header.setText(title);
        header.setTextColor(palette.textSecondary);
        header.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, dp(TITLE_TEXT_DP));
        header.setSingleLine(true);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(22), 0, dp(22), 0);
        mCard.addView(header, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(TITLE_HEIGHT_DP)));

        addRow("置顶", true, new OnClickListener() {
            @Override
            public void onClick(View v) {
                if (mListener != null) {
                    mListener.onPin();
                }
                dismiss();
            }
        });
        addRow("卸载", appInstalled, new OnClickListener() {
            @Override
            public void onClick(View v) {
                if (mListener != null) {
                    mListener.onUninstall();
                }
                dismiss();
            }
        });
        addRow("移除", true, new OnClickListener() {
            @Override
            public void onClick(View v) {
                if (mListener != null) {
                    mListener.onRemove();
                }
                dismiss();
            }
        });
        addRow("应用信息", appInstalled, new OnClickListener() {
            @Override
            public void onClick(View v) {
                if (mListener != null) {
                    mListener.onAppInfo();
                }
                dismiss();
            }
        });

        addView(mCard, new LayoutParams(mWidthPx, ViewGroup.LayoutParams.WRAP_CONTENT));

        setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                dismiss();
            }
        });
    }

    /**
     * Places the card next to the cell that opened it, flipping above when there is no room
     * below and clamping inside the screen.
     *
     * @param anchor cell bounds in this view's coordinates
     */
    public void showAt(int anchorLeft, int anchorTop, int anchorRight, int anchorBottom) {
        mCard.measure(
                MeasureSpec.makeMeasureSpec(mWidthPx, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
        int cardHeight = mCard.getMeasuredHeight();
        int[] screen = realScreenSize();
        int screenWidth = screen[0];
        int screenHeight = screen[1];
        int margin = dp(SCREEN_MARGIN_DP);
        int gap = dp(ANCHOR_GAP_DP);

        int x = (anchorLeft + anchorRight) / 2 - mWidthPx / 2;
        x = Math.max(margin, Math.min(x, screenWidth - mWidthPx - margin));
        int y = anchorBottom + gap;
        if (y + cardHeight > screenHeight - margin) {
            y = anchorTop - gap - cardHeight;
        }
        y = Math.max(margin, Math.min(y, screenHeight - cardHeight - margin));

        LayoutParams params = (LayoutParams) mCard.getLayoutParams();
        params.width = mWidthPx;
        params.height = ViewGroup.LayoutParams.WRAP_CONTENT;
        params.leftMargin = x;
        params.topMargin = y;
        mCard.setLayoutParams(params);

        animate().alpha(1f).setDuration(120).start();
        mCard.setScaleX(0.92f);
        mCard.setScaleY(0.92f);
        mCard.animate().scaleX(1f).scaleY(1f).setDuration(160).start();
    }

    /** Idempotent: a scrim tap and an action both end here. */
    public void dismiss() {
        if (mDismissed) {
            return;
        }
        mDismissed = true;
        animate().alpha(0f).setDuration(100).withEndAction(new Runnable() {
            @Override
            public void run() {
                if (mDismiss != null) {
                    mDismiss.run();
                }
            }
        }).start();
    }

    public boolean isOpen() {
        return !mDismissed;
    }

    private void addRow(String label, boolean enabled, OnClickListener click) {
        CarDeckTheme.Palette palette = CarDeckTheme.current(getContext());
        TextView row = new TextView(getContext());
        row.setText(label);
        row.setTextColor(enabled ? palette.textPrimary : palette.textMuted);
        row.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, dp(ROW_TEXT_DP));
        row.setSingleLine(true);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(22), 0, dp(22), 0);
        if (enabled) {
            row.setClickable(true);
            row.setFocusable(true);
            android.graphics.drawable.StateListDrawable rowBg = new android.graphics.drawable.StateListDrawable();
            rowBg.addState(new int[]{android.R.attr.state_pressed},
                    GlassSurface.forPillButton(palette, false, dp(16), true));
            rowBg.addState(new int[]{}, new android.graphics.drawable.ColorDrawable(0x00000000));
            row.setBackgroundDrawable(rowBg);
            row.setOnClickListener(click);
        } else {
            row.setClickable(false);
        }
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(ROW_HEIGHT_DP));
        params.topMargin = dp(2);
        mCard.addView(row, params);
    }

    /**
     * Real panel size: {@code getDisplayMetrics()} reports 1920x672 here because the navigation
     * bar is subtracted, which made the card flip above the cell when there was room below.
     */
    private int[] realScreenSize() {
        int[] size = new int[2];
        try {
            android.graphics.Point point = new android.graphics.Point();
            android.view.WindowManager wm =
                    (android.view.WindowManager) getContext()
                            .getSystemService(android.content.Context.WINDOW_SERVICE);
            wm.getDefaultDisplay().getRealSize(point);
            size[0] = point.x;
            size[1] = point.y;
        } catch (Throwable t) {
            size[0] = 0;
            size[1] = 0;
        }
        if (size[0] <= 0 || size[1] <= 0) {
            size[0] = getResources().getDisplayMetrics().widthPixels;
            size[1] = getResources().getDisplayMetrics().heightPixels;
        }
        return size;
    }

    private int dp(int value) {
        return value;
    }
}
