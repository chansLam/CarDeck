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
    /** Swipe distance, in px, that commits a dismissal on the 1920 wide cockpit panel. */
    private static final int SWIPE_COMMIT_PX = 220;
    private static final int SWIPE_ANIM_MS = 140;

    private static final Object TIME_LOCK = new Object();
    private static java.util.Calendar sCalThen;
    private static java.util.Calendar sCalNow;
    private static java.util.Date sDate;
    private static java.text.SimpleDateFormat sTimeFmt;
    private static java.text.SimpleDateFormat sDateFmt;
    private static java.util.Locale sFmtLocale;
    private static java.util.TimeZone sFmtTz;

    private static final android.util.LruCache<String, Drawable.ConstantState> ICON_CACHE =
            new android.util.LruCache<String, Drawable.ConstantState>(32);

    /** Factory row behaviour the shade has to honour: open on tap, drop on veto/swipe. */
    public interface Actions {
        /** The row fired its content intent, so the panel can fold away. */
        void onOpened(NotificationRecord record);

        /** The row was vetoed or swiped away and is no longer part of the stack. */
        void onDismissed(NotificationRecord record);
    }

    /** Mirrors the factory veto rule: ongoing / user-locked notifications cannot be cleared. */
    public static boolean clearable(NotificationRecord record) {
        if (record == null || record.notification == null) {
            return false;
        }
        int flags = record.notification.flags;
        return (flags & Notification.FLAG_ONGOING_EVENT) == 0
                && (flags & Notification.FLAG_NO_CLEAR) == 0;
    }

    private NotificationRowBinder() {
    }

    public static View createRow(Context context, NotificationRecord record, int rowHeight) {
        return createRow(context, record, rowHeight, null);
    }

    public static View createRow(Context context, NotificationRecord record, int rowHeight,
            Actions actions) {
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
                    if (actions != null) {
                        actions.onOpened(record);
                    }
                }
            });
            if (clearable(record)) {
                attachSwipe(context, row, content, record, actions);
            }
        }
        View veto = row.findViewById(R.id.veto);
        if (veto != null) {
            // The factory row ships a 0 x 0 veto button, so the car never shows a per-row X: a
            // left swipe is the only way to drop one row.
            veto.setOnClickListener(null);
            veto.setVisibility(View.GONE);
        }
        return row;
    }

    private static void dismiss(NotificationRecord record, Actions actions) {
        if (actions != null) {
            actions.onDismissed(record);
        }
    }

    /**
     * Horizontal drag that drops one row, the factory's swipe-to-clear. A tap still opens the
     * notification because the movement threshold decides which one it was.
     */
    private static void attachSwipe(final Context context, final View row, final View content,
            final NotificationRecord record, final Actions actions) {
        final int slop = android.view.ViewConfiguration.get(context).getScaledTouchSlop();
        content.setOnTouchListener(new View.OnTouchListener() {
            private float mDownX;
            private float mDownY;
            private boolean mDragging;

            @Override
            public boolean onTouch(View v, android.view.MotionEvent event) {
                switch (event.getActionMasked()) {
                    case android.view.MotionEvent.ACTION_DOWN:
                        mDownX = event.getRawX();
                        mDownY = event.getRawY();
                        mDragging = false;
                        row.animate().cancel();
                        return true;
                    case android.view.MotionEvent.ACTION_MOVE: {
                        float dx = event.getRawX() - mDownX;
                        float dy = event.getRawY() - mDownY;
                        if (!mDragging && Math.abs(dx) > slop
                                && Math.abs(dx) > Math.abs(dy) * 1.5f) {
                            mDragging = true;
                            android.view.ViewParent parent = v.getParent();
                            if (parent != null) {
                                parent.requestDisallowInterceptTouchEvent(true);
                            }
                        }
                        if (mDragging) {
                            row.setTranslationX(Math.min(0f, dx));
                        }
                        return true;
                    }
                    case android.view.MotionEvent.ACTION_UP: {
                        android.view.ViewParent parent = v.getParent();
                        if (parent != null) {
                            parent.requestDisallowInterceptTouchEvent(false);
                        }
                        float dx = event.getRawX() - mDownX;
                        if (mDragging && dx < -SWIPE_COMMIT_PX) {
                            row.animate().translationX(-row.getWidth())
                                    .setDuration(SWIPE_ANIM_MS).start();
                            Log.i(TAG, "swipe dismissed " + record.key + " dx=" + (int) dx);
                            dismiss(record, actions);
                        } else {
                            row.animate().translationX(0f).setDuration(SWIPE_ANIM_MS).start();
                            if (!mDragging) {
                                content.performClick();
                            }
                        }
                        mDragging = false;
                        return true;
                    }
                    case android.view.MotionEvent.ACTION_CANCEL: {
                        android.view.ViewParent parent = v.getParent();
                        if (parent != null) {
                            parent.requestDisallowInterceptTouchEvent(false);
                        }
                        row.animate().translationX(0f).setDuration(SWIPE_ANIM_MS).start();
                        mDragging = false;
                        return true;
                    }
                    default:
                        return false;
                }
            }
        });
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

        // Factory rows carry the posting time on the right of the header line.
        TextView when = new TextView(context);
        when.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, CAPTION_PX);
        when.setTextColor(palette.textSecondary);
        when.setSingleLine(true);
        when.setText(formatWhen(record.postTime));
        LinearLayout.LayoutParams whenLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        whenLp.leftMargin = 16;
        when.setLayoutParams(whenLp);
        column.addView(when);
        return column;
    }

    /** Same day → HH:mm, otherwise MM-dd, which is how the factory stamps its rows. */
    private static String formatWhen(long postTime) {
        synchronized (TIME_LOCK) {
            java.util.Locale locale = java.util.Locale.getDefault();
            java.util.TimeZone tz = java.util.TimeZone.getDefault();
            if (sCalThen == null || !locale.equals(sFmtLocale) || !tz.equals(sFmtTz)) {
                sCalThen = java.util.Calendar.getInstance(tz, locale);
                sCalNow = java.util.Calendar.getInstance(tz, locale);
                sDate = new java.util.Date();
                sTimeFmt = new java.text.SimpleDateFormat("HH:mm", locale);
                sTimeFmt.setTimeZone(tz);
                sDateFmt = new java.text.SimpleDateFormat("MM-dd", locale);
                sDateFmt.setTimeZone(tz);
                sFmtLocale = locale;
                sFmtTz = tz;
            }
            sCalThen.setTimeInMillis(postTime);
            sCalNow.setTimeInMillis(System.currentTimeMillis());
            boolean sameDay = sCalThen.get(java.util.Calendar.YEAR) == sCalNow.get(java.util.Calendar.YEAR)
                    && sCalThen.get(java.util.Calendar.DAY_OF_YEAR) == sCalNow.get(java.util.Calendar.DAY_OF_YEAR);
            sDate.setTime(postTime);
            return (sameDay ? sTimeFmt : sDateFmt).format(sDate);
        }
    }

    private static Drawable loadIcon(Context context, NotificationRecord record) {
        Notification n = record.notification;
        if (n == null) {
            return context.getResources().getDrawable(R.drawable.ic_notifications);
        }
        if (n.largeIcon != null) {
            return new android.graphics.drawable.BitmapDrawable(context.getResources(), n.largeIcon);
        }
        int iconId = n.icon;
        if (iconId != 0) {
            String cacheKey = record.pkg + ":" + iconId;
            Drawable.ConstantState cached = ICON_CACHE.get(cacheKey);
            if (cached != null) {
                Drawable d = cached.newDrawable(context.getResources());
                if (d != null) {
                    return d;
                }
            }
            Drawable loaded = null;
            try {
                PackageManager pm = context.getPackageManager();
                loaded = pm.getResourcesForApplication(record.pkg).getDrawable(iconId);
            } catch (Throwable t) {
                Log.d(TAG, "icon " + iconId + " of " + record.pkg + " unavailable: " + t);
            }
            if (loaded == null) {
                try {
                    loaded = context.getResources().getDrawable(iconId);
                } catch (Throwable ignored) {
                    // not our resource
                }
            }
            if (loaded != null) {
                Drawable.ConstantState state = loaded.getConstantState();
                if (state != null) {
                    ICON_CACHE.put(cacheKey, state);
                }
                return loaded;
            }
        }
        return context.getResources().getDrawable(R.drawable.ic_notifications);
    }

    private static int dp(Context context, int value) {
        return value;
    }
}
