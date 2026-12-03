package com.android.systemui.statusbar;

import com.android.systemui.glass.Frost;

import android.app.Notification;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.drawable.Drawable;
import android.util.Log;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.android.systemui.R;
import com.android.systemui.notification.NotificationRecord;
import com.android.systemui.ui.CarDeckTheme;

/**
 * Builds one {@code status_bar_wt_notification_row.xml} row for a live notification.
 *
 * <p>The factory renders rows through {@code SizeAdaptiveLayout} with a {@code RemoteViews}
 * content view; CarDeck fills the same adaptive slot with an icon/title/text column, which keeps the
 * factory row chrome (top/bottom glow, veto button, WT width rules) while showing real content.
 */
public final class NotificationRowBinder {
    private static final String TAG = "CarDeck.NotificationRow";
    /** Design pixels: 24 px block inset (row card supplies the 20 px page inset). */
    private static final int ROW_PAD_X = 24;
    private static final int ICON_PX = 40;
    private static final float TITLE_PX = 28f;
    private static final float CAPTION_PX = 20f;

    private NotificationRowBinder() {
    }

    public static View createRow(Context context, NotificationRecord record, int rowHeight) {
        View row = LayoutInflater.from(context)
                .inflate(R.layout.status_bar_wt_notification_row, null, false);
        Frost.bindAll(row);
        if (row instanceof ExpandableNotificationRow) {
            ((ExpandableNotificationRow) row).setRowHeight(rowHeight);
        }
        if (rowHeight > 0) {
            ViewGroup.LayoutParams lp = row.getLayoutParams();
            if (lp == null) {
                lp = new ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, rowHeight);
            } else {
                lp.height = rowHeight;
            }
            row.setLayoutParams(lp);
        }

        ViewGroup adaptive = (ViewGroup) row.findViewById(R.id.adaptive);
        View content = row.findViewById(R.id.content);
        if (adaptive == null) {
            Log.w(TAG, "adaptive slot missing in WT row");
            return row;
        }
        adaptive.removeAllViews();
        // SizeAdaptiveLayout derives its single/multi decision from child LayoutParams, and its
        // own defaults measure to 0 — pass a frame-style params object explicitly.
        ViewGroup.LayoutParams contentLp = new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        adaptive.addView(buildContent(context, record), contentLp);
        if (content != null) {
            content.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    try {
                        if (record.notification.contentIntent != null) {
                            record.notification.contentIntent.send();
                        }
                    } catch (Throwable t) {
                        Log.w(TAG, "contentIntent send failed: " + t);
                    }
                }
            });
        }
        View veto = row.findViewById(R.id.veto);
        if (veto != null) {
            veto.setOnClickListener(null);
            veto.setVisibility(View.GONE);
        }
        return row;
    }

    /**
     * Row body on the cockpit type ramp: 40 px icon, 28 px title, 20 px caption at 66 % white.
     * Lengths are design pixels (the process runs at the pinned 160 dpi canvas).
     */
    private static View buildContent(Context context, NotificationRecord record) {
        LinearLayout column = new LinearLayout(context);
        column.setOrientation(LinearLayout.HORIZONTAL);
        column.setGravity(android.view.Gravity.CENTER_VERTICAL);
        column.setPadding(ROW_PAD_X, 0, ROW_PAD_X, 0);

        ImageView icon = new ImageView(context);
        LinearLayout.LayoutParams iconLp = new LinearLayout.LayoutParams(ICON_PX, ICON_PX);
        iconLp.rightMargin = 16;
        icon.setLayoutParams(iconLp);
        icon.setImageDrawable(loadIcon(context, record));
        icon.setAlpha(0.92f);
        column.addView(icon);

        LinearLayout texts = new LinearLayout(context);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.setLayoutParams(new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        CarDeckTheme.Palette palette = CarDeckTheme.current(context);

        TextView title = new TextView(context);
        title.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, TITLE_PX);
        title.setTextColor(palette.textPrimary);
        title.setSingleLine(true);
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        CharSequence t = record.title();
        title.setText(t == null ? record.pkg : t);
        texts.addView(title);

        TextView text = new TextView(context);
        text.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, CAPTION_PX);
        text.setTextColor(palette.textSecondary);
        text.setSingleLine(true);
        text.setEllipsize(android.text.TextUtils.TruncateAt.END);
        CharSequence body = record.text();
        if (body != null && body.length() > 0) {
            text.setText(body);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            lp.topMargin = 6;
            text.setLayoutParams(lp);
            texts.addView(text);
        }
        column.addView(texts);
        return column;
    }

    private static Drawable loadIcon(Context context, NotificationRecord record) {
        Notification n = record.notification;
        if (n.largeIcon != null) {
            return new android.graphics.drawable.BitmapDrawable(context.getResources(), n.largeIcon);
        }
        int iconId = n.icon;
        if (iconId != 0) {
            try {
                PackageManager pm = context.getPackageManager();
                return pm.getResourcesForApplication(record.pkg).getDrawable(iconId);
            } catch (Throwable t) {
                Log.d(TAG, "icon " + iconId + " of " + record.pkg + " unavailable: " + t);
            }
            try {
                return context.getResources().getDrawable(iconId);
            } catch (Throwable ignored) {
                // not our resource
            }
        }
        return context.getResources().getDrawable(R.drawable.ic_notifications);
    }

    private static int dp(Context context, int value) {
        return value;
    }
}
