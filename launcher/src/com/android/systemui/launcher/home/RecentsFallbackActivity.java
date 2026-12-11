package com.android.systemui.launcher.home;

import android.app.Activity;
import android.app.ActivityManager;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * Recents screen for builds without the SystemUI module.
 *
 * <p>In a launcher-only package {@code com.android.systemui.recent.RecentsActivity} does not exist,
 * so the swipe-up-and-hold gesture had nothing to open. This screen lists the same tasks the
 * platform would show and switches between them with {@link ActivityManager#moveTaskToFront}.</p>
 */
public class RecentsFallbackActivity extends Activity {
    private static final int CARD_WIDTH_DP = 300;
    private static final int CARD_HEIGHT_DP = 250;
    private static final int MAX_TASKS = 12;

    private LinearLayout mStrip;
    private TextView mEmpty;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(buildContent());
    }

    @Override
    protected void onResume() {
        super.onResume();
        reload();
    }

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private View buildContent() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(0xF20A0D12);

        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        column.setPadding(dp(48), dp(28), dp(48), dp(24));
        root.addView(column, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);

        TextView title = new TextView(this);
        title.setText("最近任务");
        title.setTextColor(Color.WHITE);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 26);
        header.addView(title, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView hint = new TextView(this);
        hint.setText("点按切换 · 长按结束 · 下滑返回");
        hint.setTextColor(0x99FFFFFF);
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        header.addView(hint);

        column.addView(header, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        mEmpty = new TextView(this);
        mEmpty.setText("暂无最近任务");
        mEmpty.setTextColor(0x99FFFFFF);
        mEmpty.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        mEmpty.setGravity(Gravity.CENTER);
        mEmpty.setVisibility(View.GONE);
        column.addView(mEmpty, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        mStrip = new LinearLayout(this);
        mStrip.setOrientation(LinearLayout.HORIZONTAL);
        mStrip.setGravity(Gravity.CENTER_VERTICAL);

        HorizontalScrollView scroll = new HorizontalScrollView(this);
        scroll.setHorizontalScrollBarEnabled(false);
        scroll.setClipToPadding(false);
        scroll.addView(mStrip, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        column.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        return root;
    }

    /** Minimal task record so both the recents and the running-task queries can feed the list. */
    private static final class Entry {
        final int taskId;
        final android.content.ComponentName component;

        Entry(int taskId, android.content.ComponentName component) {
            this.taskId = taskId;
            this.component = component;
        }
    }

    private void reload() {
        if (mStrip == null) {
            return;
        }
        mStrip.removeAllViews();
        List<Entry> shown = new ArrayList<Entry>();
        ActivityManager am = null;
        try {
            am = (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
        } catch (Throwable ignored) {
            // Leave am null; the list stays empty.
        }
        if (am != null) {
            try {
                List<ActivityManager.RecentTaskInfo> tasks =
                        am.getRecentTasks(MAX_TASKS + 4, ActivityManager.RECENT_WITH_EXCLUDED);
                for (int i = 0; tasks != null && i < tasks.size() && shown.size() < MAX_TASKS; i++) {
                    ActivityManager.RecentTaskInfo info = tasks.get(i);
                    if (info.baseIntent == null || info.baseIntent.getComponent() == null) {
                        continue;
                    }
                    // persistentId is API 21. On 4.4 the running task id is RecentTaskInfo.id.
                    if (info.id < 0) {
                        continue;
                    }
                    collect(shown, info.id, info.baseIntent.getComponent());
                }
            } catch (Throwable ignored) {
                // Fall back to the running tasks below.
            }
            if (shown.isEmpty()) {
                // getRecentTasks is restricted on newer platforms; the running list still works and
                // covers what a head unit actually needs (the apps the driver left open).
                try {
                    List<ActivityManager.RunningTaskInfo> running = am.getRunningTasks(MAX_TASKS + 4);
                    for (int i = 0; running != null && i < running.size() && shown.size() < MAX_TASKS; i++) {
                        ActivityManager.RunningTaskInfo info = running.get(i);
                        android.content.ComponentName cn = info.topActivity != null
                                ? info.topActivity : info.baseActivity;
                        if (cn == null) {
                            continue;
                        }
                        collect(shown, info.id, cn);
                    }
                } catch (Throwable ignored) {
                    // Nothing else to try.
                }
            }
        }
        mEmpty.setVisibility(shown.isEmpty() ? View.VISIBLE : View.GONE);
        for (int i = 0; i < shown.size(); i++) {
            mStrip.addView(buildCard(shown.get(i)));
        }
    }

    private void collect(List<Entry> out, int taskId, android.content.ComponentName cn) {
        if (cn == null || getPackageName().equals(cn.getPackageName())) {
            return;
        }
        for (int i = 0; i < out.size(); i++) {
            if (out.get(i).taskId == taskId) {
                return;
            }
        }
        out.add(new Entry(taskId, cn));
    }

    private View buildCard(final Entry entry) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setGravity(Gravity.CENTER_HORIZONTAL);
        card.setPadding(dp(18), dp(20), dp(18), dp(18));

        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0x1AFFFFFF);
        bg.setCornerRadius(dp(20));
        bg.setStroke(dp(1), 0x33FFFFFF);
        card.setBackground(bg);

        PackageManager pm = getPackageManager();
        final String pkg = entry.component.getPackageName();
        ImageView icon = new ImageView(this);
        try {
            icon.setImageDrawable(pm.getApplicationIcon(pkg));
        } catch (Throwable t) {
            icon.setImageResource(android.R.drawable.sym_def_app_icon);
        }
        card.addView(icon, new LinearLayout.LayoutParams(dp(84), dp(84)));

        TextView name = new TextView(this);
        try {
            name.setText(pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)));
        } catch (Throwable t) {
            name.setText(pkg);
        }
        name.setTextColor(Color.WHITE);
        name.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        name.setGravity(Gravity.CENTER);
        name.setSingleLine(true);
        LinearLayout.LayoutParams nameParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        nameParams.topMargin = dp(16);
        card.addView(name, nameParams);

        LinearLayout.LayoutParams cardParams = new LinearLayout.LayoutParams(
                dp(CARD_WIDTH_DP), dp(CARD_HEIGHT_DP));
        cardParams.rightMargin = dp(24);
        card.setLayoutParams(cardParams);
        card.setTag(Integer.valueOf(entry.taskId));
        final int taskId = entry.taskId;
        card.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                switchTo(taskId);
            }
        });
        card.setOnLongClickListener(new View.OnLongClickListener() {
            @Override
            public boolean onLongClick(View v) {
                remove(taskId);
                reload();
                return true;
            }
        });
        return card;
    }

    private void switchTo(int taskId) {
        try {
            ActivityManager am = (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
            am.moveTaskToFront(taskId, ActivityManager.MOVE_TASK_NO_USER_ACTION);
        } catch (Throwable ignored) {
            // Fall through: finish so the previous card stays usable.
        }
        finish();
    }

    private void remove(int taskId) {
        try {
            ActivityManager am = (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
            // 4.4: removeTask(int taskId, int flags). API 21+: removeTask(int).
            try {
                ActivityManager.class.getMethod("removeTask", int.class, int.class)
                        .invoke(am, Integer.valueOf(taskId), Integer.valueOf(1));
                return;
            } catch (NoSuchMethodException newer) {
                ActivityManager.class.getMethod("removeTask", int.class)
                        .invoke(am, Integer.valueOf(taskId));
            }
        } catch (Throwable ignored) {
            // Nothing to do; the list refreshes on the next resume anyway.
        }
    }
}
