package com.android.systemui.statusbar.policy;

import com.android.systemui.glass.Frost;

import android.animation.ObjectAnimator;
import android.app.Notification;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.AttributeSet;
import android.view.LayoutInflater;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.android.systemui.R;
import com.android.systemui.notification.NotificationRecord;
import com.android.systemui.ui.CarDeckTheme;

/**
 * Heads-up banner (factory {@code layout/heads_up.xml}).
 *
 * <p>P3 renders title / text directly from the notification extras instead of inflating the
 * app's RemoteViews: the factory does the same for its legacy ticker fallback, and it keeps
 * this view independent of cross-process RemoteViews permission edge cases.
 */
public class HeadsUpNotificationView extends LinearLayout {
    private static final long AUTO_DISMISS_MS = 5000L;

    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private FrameLayout mContentHolder;
    private NotificationRecord mRecord;

    private final Runnable mDismiss = new Runnable() {
        @Override
        public void run() {
            hide();
        }
    };

    public HeadsUpNotificationView(Context context) {
        this(context, null);
    }

    public HeadsUpNotificationView(Context context, AttributeSet attrs) {
        super(context, attrs);
        setOrientation(VERTICAL);
    }

    @Override
    protected void onFinishInflate() {
        super.onFinishInflate();
        mContentHolder = (FrameLayout) findViewById(R.id.content_holder);
        Frost.bindAll(this);
    }

    public void show(NotificationRecord record) {
        if (record == null || mContentHolder == null) {
            return;
        }
        mRecord = record;
        CarDeckTheme.Palette palette = CarDeckTheme.current(getContext());
        Frost.applyTheme(this, palette);
        mContentHolder.removeAllViews();
        mContentHolder.addView(buildContent(record, getContext(), palette));
        setVisibility(VISIBLE);
        mHandler.removeCallbacks(mDismiss);
        mHandler.postDelayed(mDismiss, AUTO_DISMISS_MS);

        post(new Runnable() {
            @Override
            public void run() {
                setTranslationY(-getHeight());
                ObjectAnimator.ofFloat(HeadsUpNotificationView.this, View.TRANSLATION_Y, 0f)
                        .setDuration(200)
                        .start();
            }
        });
    }

    public void hide() {
        mHandler.removeCallbacks(mDismiss);
        mRecord = null;
        ObjectAnimator anim = ObjectAnimator.ofFloat(this, View.TRANSLATION_Y, -getHeight());
        anim.setDuration(150);
        anim.start();
        postDelayed(new Runnable() {
            @Override
            public void run() {
                setVisibility(GONE);
                setTranslationY(0f);
            }
        }, 160);
    }

    public NotificationRecord getRecord() {
        return mRecord;
    }

    private static View buildContent(NotificationRecord record, Context context,
                                     CarDeckTheme.Palette palette) {
        CarDeckTheme.Palette p = palette != null ? palette : CarDeckTheme.current(context);
        LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        // 760 px card on the shared block rhythm: 24 px inset, 88 px row, 40 px icon.
        row.setPadding(24, 20, 24, 20);
        row.setMinimumHeight(88);

        ImageView icon = new ImageView(context);
        LinearLayout.LayoutParams iconLp = new LinearLayout.LayoutParams(40, 40);
        iconLp.rightMargin = 16;
        icon.setLayoutParams(iconLp);
        icon.setImageDrawable(loadIcon(record, context));
        icon.setAlpha(0.92f);
        row.addView(icon);

        LinearLayout column = new LinearLayout(context);
        column.setOrientation(LinearLayout.VERTICAL);
        column.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        CharSequence title = record.title();
        if (TextUtils.isEmpty(title)) {
            title = record.pkg;
        }
        TextView titleView = new TextView(context);
        titleView.setText(title);
        titleView.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, 28);
        titleView.setTextColor(p.textPrimary);
        titleView.setTag("fg_primary");
        titleView.setSingleLine(true);
        titleView.setEllipsize(TextUtils.TruncateAt.END);
        column.addView(titleView);

        CharSequence text = record.text();
        if (!TextUtils.isEmpty(text)) {
            TextView textView = new TextView(context);
            textView.setText(text);
            textView.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, 20);
            textView.setTextColor(p.textSecondary);
            textView.setTag("fg_secondary");
            textView.setMaxLines(2);
            textView.setEllipsize(TextUtils.TruncateAt.END);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            lp.topMargin = 6;
            textView.setLayoutParams(lp);
            column.addView(textView);
        }
        row.addView(column);
        row.setTag(record.key);
        return row;
    }

    /** Notification icons live in the posting package; fall back to a stock glyph. */
    private static android.graphics.drawable.Drawable loadIcon(NotificationRecord record,
                                                               Context context) {
        try {
            if (record.notification != null && record.notification.icon != 0) {
                return context.getPackageManager()
                        .getResourcesForApplication(record.pkg)
                        .getDrawable(record.notification.icon);
            }
        } catch (Throwable ignored) {
            // package gone, or the icon is a framework resource
        }
        return context.getResources().getDrawable(android.R.drawable.ic_dialog_info);
    }
}
