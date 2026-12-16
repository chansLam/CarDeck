package com.android.systemui.recent;

import com.android.systemui.glass.Frost;

import android.app.Activity;
import android.app.ActivityManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PorterDuff;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.LayerDrawable;
import android.os.Bundle;
import android.os.Process;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.android.systemui.Diag;
import com.android.systemui.R;
import com.android.systemui.perf.CarDeckBgPool;
import com.android.systemui.statusbar.phone.HudMetrics;
import com.android.systemui.ui.CarDeckTheme;
import com.android.systemui.ui.GlassSurface;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Recent-tasks switcher, v2 "Cockpit Glass" (CarDeck surface on factory data).
 *
 * <p>Data comes from {@link ActivityManager#getRecentTasks}; the task snapshot comes from the
 * hidden {@code getTaskTopThumbnail} / {@code getTaskThumbnail} calls the factory also uses
 * (platform signature grants {@code READ_FRAME_BUFFER}). One 16:9 card per task: tap brings it
 * forward, long-press or an upward fling removes it, "全部清除" empties the stack.
 *
 * <p>The stage is one large snapshot per task, scrolled sideways. The focused card is centred
 * and almost screen-sized; the neighbour only peeks in from the side. The app icon sits above
 * that card and the task name sits below it. Tap brings the task forward, an upward fling or a
 * long-press removes it, and "全部清除" empties the stack.
 */
public class RecentsActivity extends Activity {
    public static final String TOGGLE_RECENTS_INTENT = "com.android.systemui.recent.action.TOGGLE_RECENTS";
    public static final String CLOSE_RECENTS_INTENT = "com.android.systemui.recent.action.CLOSE";
    public static final String PRELOAD_INTENT = "com.android.systemui.recent.action.PRELOAD";
    private static final String TAG = "CarDeck.Recents";

    /** Empty-state glyph; the notification card's empty state uses the same icon + caption. */
    private static final int EMPTY_ICON_PX = 96;
    /** Empty-state caption, the size the notification card's empty state uses. */
    private static final int EMPTY_TEXT_PX = 24;
    /** "全部清除" pill label, the size the shade's clear-all pill uses. */
    private static final int PILL_TEXT_PX = 22;
    /** Cap: the row entry animation never starts later than this (ms). */
    private static final int MAX_STAGGER_MS = 120;

    private static final int STAGE_ICON_PX = 64;
    private static final int STAGE_LABEL_PX = 40;
    private static final int STAGE_RADIUS = 28;
    private static final int STAGE_GAP = 40;

    private View mRoot;
    private ViewGroup mContent;
    private HorizontalScrollView mScroll;
    private LinearLayout mStrip;
    private LinearLayout mEmpty;
    private TextView mTitle;
    private ImageView mEmptyIcon;
    private TextView mEmptyCaption;
    private TextView mClearAll;
    private GlassSurface mClearAllBg;

    private int mCardW;
    private int mThumbH;
    private int mInfoH;
    private int mCardH;
    private int mGap;

    private final AtomicInteger mLoadGen = new AtomicInteger(0);
    private final List<Bitmap> mOwnedThumbs = new ArrayList<Bitmap>();
    private List<ActivityManager.RecentTaskInfo> mLastLoadedTasks =
            new ArrayList<ActivityManager.RecentTaskInfo>();
    private volatile boolean mDestroyed;
    private int mLastAppliedThemeKey = Integer.MIN_VALUE;

    private static final int MAX_THUMB_DECODE_W = 720;
    private static final int MAX_THUMB_DECODE_H = 270;
    private static final Object REFLECT_LOCK = new Object();
    private static volatile Method sRemoveTask2;
    private static volatile Method sRemoveTask1;
    private static volatile boolean sRemoveTaskResolved;
    private static volatile Method sForceStop;
    private static volatile boolean sForceStopResolved;
    private static volatile Method sGetTaskTopThumbnail;
    private static volatile Method sGetTaskThumbnail;
    private static volatile Field sMainThumbnailField;
    private static volatile boolean sThumbMethodsResolved;
    private static volatile Field sPersistentIdField;
    private static volatile boolean sPersistentIdResolved;

    private static final class TaskCardData {
        final ActivityManager.RecentTaskInfo info;
        final String label;
        final Drawable icon;
        final Bitmap thumbnail;

        TaskCardData(ActivityManager.RecentTaskInfo info, String label, Drawable icon,
                Bitmap thumbnail) {
            this.info = info;
            this.label = label;
            this.icon = icon;
            this.thumbnail = thumbnail;
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // Frosted like the desktop cards: the switcher hangs on the shared blurred-wallpaper
        // slice (the same blur cache the launcher cards use) plus a 35% cockpit scrim.
        mRoot = buildContent();
        setContentView(mRoot);
        applyThemeUi();
        refresh(false);
        HudMetrics.animateIn(mContent);
    }

    @Override
    protected void onResume() {
        super.onResume();
        applyThemeUi();
        final Context appCtx = getApplicationContext();
        CarDeckBgPool.execute(new Runnable() {
            @Override
            public void run() {
                com.android.systemui.ui.CarDeckSettings.putInt(appCtx, "cardeck_home_foreground", 0);
            }
        });
        android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
        Diag.data(this, "RAIL.recents", "home_foreground=0"
                + " display metrics=" + dm.widthPixels + "x" + dm.heightPixels);
    }

    @Override
    protected void onDestroy() {
        mDestroyed = true;
        mLoadGen.incrementAndGet();
        recycleOwnedThumbs();
        super.onDestroy();
    }

    private void recycleOwnedThumbs() {
        for (int i = 0; i < mOwnedThumbs.size(); i++) {
            Bitmap b = mOwnedThumbs.get(i);
            if (b != null && !b.isRecycled()) {
                b.recycle();
            }
        }
        mOwnedThumbs.clear();
    }

    private void applyThemeUi() {
        CarDeckTheme.Palette p = CarDeckTheme.current(this);
        int themeKey = (p.themeId << 2) | (p.night ? 1 : 0);
        if (themeKey == mLastAppliedThemeKey) {
            return;
        }
        mLastAppliedThemeKey = themeKey;
        if (mRoot != null) {
            mRoot.setBackground(Frost.scrim(this));
            Frost.applyTheme(mRoot, p);
        }
        if (mTitle != null) {
            mTitle.setTextColor(p.textPrimary);
        }
        if (mClearAll != null) {
            mClearAll.setTextColor(p.textPrimary);
            if (mClearAllBg != null) {
                mClearAllBg.applyTheme(p);
            }
        }
        if (mEmptyIcon != null) {
            mEmptyIcon.setColorFilter(p.textPrimary, PorterDuff.Mode.SRC_IN);
        }
        if (mEmptyCaption != null) {
            mEmptyCaption.setTextColor(p.textPrimary);
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (intent != null && TOGGLE_RECENTS_INTENT.equals(intent.getAction())) {
            finish();
            return;
        }
        refresh(false);
    }

    @Override
    public void onBackPressed() {
        finish();
    }

    // ------------------------------------------------------------------ layout

    private View buildContent() {
        measureStage();

        FrameLayout root = new FrameLayout(this);
        root.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                finish();
            }
        });

        mContent = new FrameLayout(this);
        root.addView(mContent, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        CarDeckTheme.Palette palette = CarDeckTheme.current(this);

        mTitle = new TextView(this);
        mTitle.setVisibility(View.GONE);

        mScroll = new TaskStripScroll(this);
        mStrip = new LinearLayout(this);
        mStrip.setOrientation(LinearLayout.HORIZONTAL);
        mStrip.setClipToPadding(false);
        mStrip.setGravity(Gravity.CENTER_VERTICAL);
        mScroll.addView(mStrip, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, mCardH));
        FrameLayout.LayoutParams scrollLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, mCardH);
        scrollLp.gravity = Gravity.CENTER_VERTICAL;
        mContent.addView(mScroll, scrollLp);

        mEmpty = buildEmpty();
        mContent.addView(mEmpty, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        mClearAll = new TextView(this);
        mClearAll.setText(R.string.cardeck_v2_clear_all);
        mClearAll.setTextSize(TypedValue.COMPLEX_UNIT_PX, PILL_TEXT_PX);
        mClearAll.setTextColor(palette.textPrimary);
        mClearAll.setGravity(Gravity.CENTER);
        mClearAllBg = GlassSurface.forGlassButton(palette, false, false, 999f);
        mClearAll.setBackground(mClearAllBg);
        mClearAll.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                clearAll();
            }
        });
        FrameLayout.LayoutParams pillLp = new FrameLayout.LayoutParams(
                px(R.dimen.cardeck_v2_recents_pill_w), px(R.dimen.cardeck_v2_recents_pill_h));
        pillLp.gravity = Gravity.TOP | Gravity.RIGHT;
        pillLp.topMargin = 16;
        pillLp.rightMargin = 24;
        mContent.addView(mClearAll, pillLp);
        return root;
    }

    /** One centred snapshot, with room on both sides for the next task to peek in. */
    private void measureStage() {
        int screenW = getResources().getDisplayMetrics().widthPixels;
        int screenH = getResources().getDisplayMetrics().heightPixels;
        mGap = STAGE_GAP;
        int side = Math.max(160, screenW / 8);
        mCardW = Math.max(480, screenW - side * 2);
        int chrome = 16 + STAGE_ICON_PX + 12 + 12 + STAGE_LABEL_PX + 16;
        int maxThumb = Math.max(240, screenH - chrome);
        int aspectThumb = mCardW * screenH / Math.max(1, screenW);
        mThumbH = Math.min(maxThumb, aspectThumb);
        mInfoH = STAGE_LABEL_PX;
        mCardH = STAGE_ICON_PX + 12 + mThumbH + 12 + STAGE_LABEL_PX;
    }

    /** Empty state: the notification card's layout (icon over caption), centred. */
    private LinearLayout buildEmpty() {
        CarDeckTheme.Palette palette = CarDeckTheme.current(this);
        LinearLayout empty = new LinearLayout(this);
        empty.setOrientation(LinearLayout.VERTICAL);
        empty.setGravity(Gravity.CENTER);

        mEmptyIcon = new ImageView(this);
        mEmptyIcon.setImageResource(android.R.drawable.ic_menu_recent_history);
        mEmptyIcon.setColorFilter(palette.textPrimary, PorterDuff.Mode.SRC_IN);
        empty.addView(mEmptyIcon, new LinearLayout.LayoutParams(EMPTY_ICON_PX, EMPTY_ICON_PX));

        mEmptyCaption = new TextView(this);
        mEmptyCaption.setText(R.string.cardeck_v2_recents_empty);
        mEmptyCaption.setTextSize(TypedValue.COMPLEX_UNIT_PX, EMPTY_TEXT_PX);
        mEmptyCaption.setTextColor(palette.textPrimary);
        LinearLayout.LayoutParams captionLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        captionLp.topMargin = 16;
        empty.addView(mEmptyCaption, captionLp);
        empty.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                finish();
            }
        });
        return empty;
    }

    private void refresh(final boolean animate) {
        final int gen = mLoadGen.incrementAndGet();
        final long t0 = SystemClock.uptimeMillis();
        final int cardW = mCardW;
        final int thumbH = mThumbH;
        CarDeckBgPool.execute(new Runnable() {
            @Override
            public void run() {
                List<ActivityManager.RecentTaskInfo> tasks = loadTasks();
                final List<TaskCardData> cards = new ArrayList<TaskCardData>(tasks.size());
                long thumbBytes = 0L;
                for (int i = 0; i < tasks.size(); i++) {
                    if (mLoadGen.get() != gen || mDestroyed) {
                        recycleCardList(cards);
                        return;
                    }
                    ActivityManager.RecentTaskInfo info = tasks.get(i);
                    TaskCardData item = loadTaskCardData(info, cardW, thumbH);
                    if (item.thumbnail != null) {
                        thumbBytes += item.thumbnail.getRowBytes() * (long) item.thumbnail.getHeight();
                    }
                    cards.add(item);
                }
                final long loadMs = SystemClock.uptimeMillis() - t0;
                final long totalThumbBytes = thumbBytes;
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (mDestroyed || mLoadGen.get() != gen) {
                            recycleCardList(cards);
                            return;
                        }
                        applyLoadedCards(cards, animate, loadMs, totalThumbBytes);
                    }
                });
            }
        });
    }

    private static void recycleCardList(List<TaskCardData> cards) {
        for (int i = 0; i < cards.size(); i++) {
            Bitmap b = cards.get(i).thumbnail;
            if (b != null && !b.isRecycled()) {
                b.recycle();
            }
        }
    }

    private void applyLoadedCards(List<TaskCardData> cards, boolean animate,
            long loadMs, long totalThumbBytes) {
        mStrip.removeAllViews();
        recycleOwnedThumbs();
        mLastLoadedTasks = new ArrayList<ActivityManager.RecentTaskInfo>(cards.size());
        CarDeckTheme.Palette palette = CarDeckTheme.current(this);
        int count = cards.size();
        for (int i = 0; i < count; i++) {
            TaskCardData data = cards.get(i);
            mLastLoadedTasks.add(data.info);
            if (data.thumbnail != null) {
                mOwnedThumbs.add(data.thumbnail);
            }
            View card = buildCard(data, i == 0, palette);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(mCardW, mCardH);
            if (i < count - 1) {
                lp.rightMargin = mGap;
            }
            card.setLayoutParams(lp);
            mStrip.addView(card);
            if (animate) {
                card.setAlpha(0f);
                card.setTranslationY(16f);
                card.animate().alpha(1f).translationY(0f)
                        .setStartDelay(Math.min(MAX_STAGGER_MS, i * 30))
                        .setDuration(HudMetrics.ANIM_MS).start();
            }
        }
        layoutStrip(count);
        showEmpty(count == 0);
        mClearAll.setVisibility(count == 0 ? View.GONE : View.VISIBLE);

        int screenW = getResources().getDisplayMetrics().widthPixels;
        int screenH = getResources().getDisplayMetrics().heightPixels;
        Diag.data(this, "PERF.recents.load", "cards=" + count + " ms=" + loadMs);
        Diag.data(this, "MEM.recents.thumbs", "cards=" + count + " bytes=" + totalThumbBytes);
        Diag.data(this, "PANEL recents", "w=" + screenW + " h=" + screenH + " cards=" + count
                + " cardW=" + mCardW + " cardH=" + mCardH + " gap=" + mGap
                + " radius=" + STAGE_RADIUS + " thumbH=" + mThumbH);
        Log.d(TAG, "recents cards: " + count + " loadMs=" + loadMs + " thumbBytes=" + totalThumbBytes);
    }

    /** The empty caption fills the stage so a tap anywhere on it leaves recents. */
    private void showEmpty(boolean empty) {
        mEmpty.setVisibility(empty ? View.VISIBLE : View.GONE);
        if (mScroll != null) {
            mScroll.setVisibility(empty ? View.GONE : View.VISIBLE);
        }
    }

    /** Pads the strip so the first card sits in the centre and the next one peeks in. */
    private void layoutStrip(int count) {
        int screenW = getResources().getDisplayMetrics().widthPixels;
        int pad = Math.max(0, (screenW - mCardW) / 2);
        mStrip.setPadding(pad, 0, pad, 0);
        if (count > 0 && mScroll != null) {
            mScroll.scrollTo(0, 0);
        }
    }

    // ------------------------------------------------------------------ cards

    private View buildCard(final TaskCardData data, boolean front, CarDeckTheme.Palette palette) {
        final ActivityManager.RecentTaskInfo info = data.info;
        final RecentsCardView card = new RecentsCardView(this, STAGE_RADIUS, palette);
        card.setFront(front);

        ImageView icon = new ImageView(this);
        icon.setImageDrawable(data.icon);
        FrameLayout.LayoutParams iconLp = new FrameLayout.LayoutParams(
                STAGE_ICON_PX, STAGE_ICON_PX, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        card.addView(icon, iconLp);

        RoundThumbView thumb = new RoundThumbView(this, STAGE_RADIUS, palette);
        thumb.setBitmap(data.thumbnail);
        thumb.setFallbackIcon(data.icon);
        card.setThumb(thumb, data.thumbnail);
        FrameLayout.LayoutParams thumbLp = new FrameLayout.LayoutParams(
                mCardW, mThumbH, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        thumbLp.topMargin = STAGE_ICON_PX + 12;
        card.addView(thumb, thumbLp);

        TextView name = new TextView(this);
        name.setText(data.label);
        name.setTextSize(TypedValue.COMPLEX_UNIT_PX, 22);
        name.setTextColor(palette.textPrimary);
        name.setGravity(Gravity.CENTER);
        name.setSingleLine(true);
        name.setEllipsize(android.text.TextUtils.TruncateAt.END);
        FrameLayout.LayoutParams nameLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, STAGE_LABEL_PX, Gravity.BOTTOM);
        card.addView(name, nameLp);

        card.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                bringForward(info);
            }
        });
        card.setOnLongClickListener(new View.OnLongClickListener() {
            @Override
            public boolean onLongClick(View v) {
                removeWithFade(card, info);
                return true;
            }
        });
        installFlingToRemove(card, info);
        return card;
    }

    /** Swipe a card up past 60 dp to drop it from the stack. */
    private void installFlingToRemove(final RecentsCardView card,
            final ActivityManager.RecentTaskInfo info) {
        final int threshold = dp(60);
        card.setOnTouchListener(new View.OnTouchListener() {
            private float mDownY;

            @Override
            public boolean onTouch(View v, MotionEvent ev) {
                switch (ev.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        mDownY = ev.getY();
                        return false;
                    case MotionEvent.ACTION_UP:
                        if (mDownY - ev.getY() > threshold) {
                            removeWithFade(card, info);
                            return true;
                        }
                        return false;
                    default:
                        return false;
                }
            }
        });
    }

    /**
     * Immediately removes the card from UI (< 1 s), drops the task from ActivityManager, and kills
     * its target process (including isolated CarDeck module child processes while never touching
     * {@code com.android.systemui} or {@code :launcher}).
     */
    private void removeWithFade(final RecentsCardView card,
            final ActivityManager.RecentTaskInfo info) {
        if (!card.markLeaving()) {
            return;
        }
        // Remove the card immediately from the strip so UI feedback is instant (< 1 s).
        mStrip.removeView(card);
        Bitmap cardThumb = card.detachThumb();
        if (cardThumb != null) {
            mOwnedThumbs.remove(cardThumb);
            if (!cardThumb.isRecycled()) {
                cardThumb.recycle();
            }
        }
        mLastLoadedTasks.remove(info);
        int remaining = mStrip.getChildCount();
        layoutStrip(remaining);
        showEmpty(remaining == 0);
        mClearAll.setVisibility(remaining == 0 ? View.GONE : View.VISIBLE);
        CarDeckBgPool.execute(new Runnable() {
            @Override
            public void run() {
                killTaskAndProcess(info);
            }
        });
    }

    private void clearAll() {
        final List<ActivityManager.RecentTaskInfo> tasks =
                new ArrayList<ActivityManager.RecentTaskInfo>(mLastLoadedTasks);
        mLastLoadedTasks.clear();
        mStrip.removeAllViews();
        recycleOwnedThumbs();
        layoutStrip(0);
        showEmpty(true);
        mClearAll.setVisibility(View.GONE);
        CarDeckBgPool.execute(new Runnable() {
            @Override
            public void run() {
                List<ActivityManager.RecentTaskInfo> toKill =
                        tasks.isEmpty() ? loadTasks() : tasks;
                for (ActivityManager.RecentTaskInfo info : toKill) {
                    killTaskAndProcess(info);
                }
            }
        });
    }

    private void killTaskAndProcess(ActivityManager.RecentTaskInfo info) {
        if (info == null) return;
        removeTaskById(taskId(info));
        ComponentName comp = info.baseIntent != null ? info.baseIntent.getComponent() : null;
        if (comp == null) return;
        ActivityManager am = (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
        if (am == null) return;
        String pkg = comp.getPackageName();
        String selfPkg = getPackageName();
        if (selfPkg != null && selfPkg.equals(pkg)) {
            String childSuffix = resolveKillableChildProcessSuffix(comp);
            if (childSuffix == null) {
                return;
            }
            int killedPid = killChildProcessBySuffix(am, selfPkg, childSuffix);
            Log.i(TAG, "RECENTS.kill component=" + comp.flattenToShortString()
                    + " process=" + selfPkg + childSuffix + " pid=" + killedPid);
            return;
        }
        try {
            am.killBackgroundProcesses(pkg);
        } catch (Throwable ignored) {
        }
        try {
            if (!sForceStopResolved) {
                synchronized (REFLECT_LOCK) {
                    if (!sForceStopResolved) {
                        Method resolved = null;
                        try {
                            resolved = ActivityManager.class.getMethod("forceStopPackage", String.class);
                        } catch (Throwable ignored) {
                        }
                        sForceStop = resolved;
                        sForceStopResolved = true;
                    }
                }
            }
            if (sForceStop != null) {
                sForceStop.invoke(am, pkg);
            }
        } catch (Throwable ignored) {
        }
        Log.i(TAG, "RECENTS.kill component=" + comp.flattenToShortString()
                + " process=" + pkg + " pid=-1");
    }

    /**
     * Resolves an isolated CarDeck child process suffix for a task component, or {@code null} for
     * resident core components ({@code com.android.systemui} / {@code :launcher}) that must never
     * be killed from Recents.
     */
    static String resolveKillableChildProcessSuffix(ComponentName comp) {
        if (comp == null) return null;
        String cls = comp.getClassName();
        if (cls == null) return null;
        if (cls.contains(".tv.")) return ":tv";
        if (cls.contains(".softsettings.")) return ":softsettings";
        if (cls.contains(".carplay.")) return ":carplay";
        return null;
    }

    /**
     * Determines whether a recent task should be visible in Recents.
     * Excludes ONLY {@code HomeActivity} and {@code RecentsActivity}; all CarDeck on-demand modules
     * ({@code TvActivity}, {@code SettingsActivity}, {@code CarPlayHostActivity}) and external apps
     * remain visible and killable.
     */
    static boolean shouldIncludeTask(ComponentName comp, String selfPkg) {
        if (comp == null) return false;
        String cls = comp.getClassName();
        if (cls == null || cls.isEmpty()) return false;
        if (cls.endsWith(".HomeActivity") || cls.endsWith(".RecentsActivity")
                || cls.endsWith(".LocalImagePicker") || cls.endsWith(".UsbPermissionActivity")) {
            return false;
        }
        return true;
    }

    private int killChildProcessBySuffix(ActivityManager am, String selfPkg, String suffix) {
        String targetProc = selfPkg + suffix;
        int myPid = Process.myPid();
        try {
            List<ActivityManager.RunningAppProcessInfo> procs = am.getRunningAppProcesses();
            if (procs == null) return -1;
            for (ActivityManager.RunningAppProcessInfo proc : procs) {
                if (proc != null && targetProc.equals(proc.processName) && proc.pid > 0
                        && proc.pid != myPid) {
                    Process.killProcess(proc.pid);
                    return proc.pid;
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "killChildProcessBySuffix(" + targetProc + ") failed: " + t);
        }
        return -1;
    }

    /**
     * Running-task id on API 19. {@code persistentId} is only read by reflection because the
     * field does not exist on this head unit and a direct access throws {@code NoSuchFieldError}.
     */
    private static int taskId(ActivityManager.RecentTaskInfo info) {
        if (info == null) {
            return -1;
        }
        if (info.id >= 0) {
            return info.id;
        }
        if (!sPersistentIdResolved) {
            synchronized (REFLECT_LOCK) {
                if (!sPersistentIdResolved) {
                    Field resolved = null;
                    try {
                        resolved = ActivityManager.RecentTaskInfo.class.getField("persistentId");
                    } catch (Throwable ignored) {
                    }
                    sPersistentIdField = resolved;
                    sPersistentIdResolved = true;
                }
            }
        }
        Field field = sPersistentIdField;
        if (field == null) {
            return info.id;
        }
        try {
            return field.getInt(info);
        } catch (Throwable ignored) {
            return info.id;
        }
    }

    /** {@code ActivityManager#removeTask} is {@code @hide} on API 19, so it goes through reflection. */
    private void removeTaskById(int taskId) {
        ActivityManager am = (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
        if (!sRemoveTaskResolved) {
            synchronized (REFLECT_LOCK) {
                if (!sRemoveTaskResolved) {
                    Method m2 = null;
                    Method m1 = null;
                    try {
                        m2 = ActivityManager.class.getMethod("removeTask", int.class, int.class);
                    } catch (Throwable ignored) {
                    }
                    if (m2 == null) {
                        try {
                            m1 = ActivityManager.class.getMethod("removeTask", int.class);
                        } catch (Throwable ignored) {
                        }
                    }
                    sRemoveTask2 = m2;
                    sRemoveTask1 = m1;
                    sRemoveTaskResolved = true;
                }
            }
        }
        try {
            if (sRemoveTask2 != null) {
                // Factory signature: removeTask(taskId, flags); flags 1 removes & kills task.
                sRemoveTask2.invoke(am, taskId, 1);
                return;
            }
            if (sRemoveTask1 != null) {
                sRemoveTask1.invoke(am, taskId);
            }
        } catch (Throwable t) {
            Log.w(TAG, "removeTask(" + taskId + ") failed: " + t);
        }
    }

    // ------------------------------------------------------------------ data

    private List<ActivityManager.RecentTaskInfo> loadTasks() {
        List<ActivityManager.RecentTaskInfo> result = new ArrayList<ActivityManager.RecentTaskInfo>();
        try {
            ActivityManager am = (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
            List<ActivityManager.RecentTaskInfo> tasks =
                    am.getRecentTasks(24, ActivityManager.RECENT_IGNORE_UNAVAILABLE);
            String selfPkg = getPackageName();
            for (ActivityManager.RecentTaskInfo info : tasks) {
                if (info.baseIntent == null || info.baseIntent.getComponent() == null) {
                    continue;
                }
                if (!shouldIncludeTask(info.baseIntent.getComponent(), selfPkg)) {
                    continue;
                }
                result.add(info);
            }
        } catch (Throwable t) {
            Log.w(TAG, "getRecentTasks failed: " + t);
        }
        return result;
    }

    private TaskCardData loadTaskCardData(ActivityManager.RecentTaskInfo info,
            int targetW, int targetH) {
        ComponentName comp = info.baseIntent.getComponent();
        PackageManager pm = getPackageManager();
        String label = null;
        Drawable icon = null;
        if (isCarPlayComponent(comp)) {
            label = "CarPlay";
        }
        try {
            ActivityInfo ai = pm.getActivityInfo(comp, 0);
            if (ai != null) {
                CharSequence actLabel = ai.loadLabel(pm);
                if (label == null && actLabel != null && actLabel.length() > 0) {
                    label = actLabel.toString();
                }
                icon = ai.loadIcon(pm);
            }
        } catch (Throwable ignored) {
        }
        if (label == null || icon == null) {
            try {
                android.content.pm.ApplicationInfo appInfo =
                        pm.getApplicationInfo(comp.getPackageName(), 0);
                if (label == null) {
                    CharSequence appLabel = pm.getApplicationLabel(appInfo);
                    if (appLabel != null && appLabel.length() > 0) {
                        label = appLabel.toString();
                    }
                }
                if (icon == null) {
                    icon = pm.getApplicationIcon(appInfo);
                }
            } catch (Throwable ignored) {
            }
        }
        if (label == null) {
            label = comp.getPackageName();
        }
        if (icon == null) {
            icon = getResources().getDrawable(android.R.drawable.ic_menu_recent_history);
        }
        Bitmap rawThumb = loadThumbnail(info);
        Bitmap scaledThumb = downsampleThumbRgb565(rawThumb, targetW, targetH);
        return new TaskCardData(info, label, icon, scaledThumb);
    }

    static boolean isCarPlayComponent(ComponentName component) {
        if (component == null) {
            return false;
        }
        String cls = component.getClassName();
        return cls != null && (cls.endsWith(".CarPlayHostActivity")
                || cls.contains(".carplay."));
    }

    /**
     * Downsamples task snapshot to at most {@value #MAX_THUMB_DECODE_W}x{@value #MAX_THUMB_DECODE_H}
     * in RGB_565 (never upscaling smaller thumbnails; {@link RoundThumbView} scales via
     * {@link BitmapShader} matrix).
     */
    private static Bitmap downsampleThumbRgb565(Bitmap raw, int targetW, int targetH) {
        if (raw == null || raw.isRecycled()) {
            return null;
        }
        int rw = raw.getWidth();
        int rh = raw.getHeight();
        if (rw <= 0 || rh <= 0 || targetW <= 0 || targetH <= 0) {
            return raw;
        }
        int capW = Math.min(targetW, MAX_THUMB_DECODE_W);
        int capH = Math.min(targetH, MAX_THUMB_DECODE_H);
        float downScale = Math.min(capW / (float) rw, capH / (float) rh);
        int outW;
        int outH;
        if (downScale < 1f) {
            outW = Math.max(1, Math.round(rw * downScale));
            outH = Math.max(1, Math.round(rh * downScale));
        } else {
            outW = rw;
            outH = rh;
        }
        if (rw == outW && rh == outH && raw.getConfig() == Bitmap.Config.RGB_565) {
            return raw;
        }
        try {
            Bitmap dst = Bitmap.createBitmap(outW, outH, Bitmap.Config.RGB_565);
            Canvas c = new Canvas(dst);
            Paint p = new Paint(Paint.FILTER_BITMAP_FLAG);
            c.drawBitmap(raw, new Rect(0, 0, rw, rh),
                    new Rect(0, 0, outW, outH), p);
            raw.recycle();
            return dst;
        } catch (Throwable t) {
            return raw;
        }
    }

    private static void ensureThumbMethodsResolved() {
        if (sThumbMethodsResolved) {
            return;
        }
        synchronized (REFLECT_LOCK) {
            if (sThumbMethodsResolved) {
                return;
            }
            Method topThumb = null;
            Method thumb = null;
            try {
                topThumb = ActivityManager.class.getMethod("getTaskTopThumbnail", int.class);
            } catch (Throwable ignored) {
            }
            try {
                thumb = ActivityManager.class.getMethod("getTaskThumbnail", int.class);
            } catch (Throwable ignored) {
            }
            sGetTaskTopThumbnail = topThumb;
            sGetTaskThumbnail = thumb;
            sThumbMethodsResolved = true;
        }
    }

    /** Hidden API also used by the factory: {@code ActivityManager#getTaskTopThumbnail(int)}. */
    private Bitmap loadThumbnail(ActivityManager.RecentTaskInfo info) {
        ensureThumbMethodsResolved();
        Bitmap bitmap = invokeTopThumbnail(taskId(info));
        if (bitmap == null) {
            bitmap = invokeTopThumbnail(info.id);
        }
        if (bitmap != null) {
            return bitmap;
        }
        if (sGetTaskThumbnail == null) {
            return null;
        }
        try {
            // Older frameworks expose the snapshot through ActivityManager$TaskThumbnail.
            ActivityManager am = (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
            Object holder = sGetTaskThumbnail.invoke(am, info.id);
            if (holder == null) {
                return null;
            }
            Field field = sMainThumbnailField;
            if (field == null) {
                field = holder.getClass().getField("mainThumbnail");
                sMainThumbnailField = field;
            }
            return (Bitmap) field.get(holder);
        } catch (Throwable t) {
            Log.d(TAG, "thumbnail unavailable for task " + info.id + ": " + t);
            return null;
        }
    }

    private Bitmap invokeTopThumbnail(int taskId) {
        if (sGetTaskTopThumbnail == null) {
            return null;
        }
        try {
            ActivityManager am = (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
            Object result = sGetTaskTopThumbnail.invoke(am, taskId);
            if (result instanceof Bitmap) {
                return (Bitmap) result;
            }
        } catch (Throwable t) {
            Log.d(TAG, "getTaskTopThumbnail(" + taskId + ") unavailable: " + t);
        }
        return null;
    }

    private void bringForward(ActivityManager.RecentTaskInfo info) {
        boolean moved = false;
        // RecentTaskInfo.id is -1 once the task has no live activities (process killed and its
        // records dropped); moveTaskToFront(persistentId) is then a silent no-op on 4.4, exactly
        // like AOSP RecentsPanelView, relaunch it from its base intent instead.
        if (info.id >= 0) {
            try {
                ActivityManager am = (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
                int taskId = taskId(info);
                Log.d(TAG, "bringForward id=" + info.id + " taskId=" + taskId
                        + " pkg=" + info.baseIntent.getComponent().getPackageName());
                am.moveTaskToFront(taskId, ActivityManager.MOVE_TASK_WITH_HOME);
                moved = true;
                Log.d(TAG, "moveTaskToFront ok for " + taskId);
            } catch (Throwable t) {
                Log.w(TAG, "moveTaskToFront failed: " + t);
            }
        }
        if (!moved) {
            relaunchFromBaseIntent(info);
        }
        finish();
    }

    private void relaunchFromBaseIntent(ActivityManager.RecentTaskInfo info) {
        if (info == null || info.baseIntent == null) {
            return;
        }
        try {
            Intent intent = new Intent(info.baseIntent);
            if (info.origActivity != null) {
                intent.setComponent(info.origActivity);
            }
            intent.addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY
                    | Intent.FLAG_ACTIVITY_TASK_ON_HOME
                    | Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(intent);
            Log.d(TAG, "relaunched task from baseIntent " + intent.getComponent());
        } catch (Throwable t) {
            Log.w(TAG, "relaunch from baseIntent failed: " + t);
        }
    }

    private int dp(int value) {
        return value;
    }

    /** Design token in physical pixels of the 1920x720 canvas (no density scaling). */
    private int px(int dimenId) {
        return getResources().getDimensionPixelSize(dimenId);
    }

    /** Transparent column: icon, snapshot, name. The snapshot draws its own rim. */
    private static final class RecentsCardView extends FrameLayout {
        private boolean mFront;
        private boolean mLeaving;
        private RoundThumbView mThumbView;
        private Bitmap mThumbBitmap;

        RecentsCardView(Context context, int radius, CarDeckTheme.Palette palette) {
            super(context);
            setBackgroundColor(0);
        }

        void setThumb(RoundThumbView view, Bitmap bitmap) {
            mThumbView = view;
            mThumbBitmap = bitmap;
        }

        Bitmap detachThumb() {
            if (mThumbView != null) {
                mThumbView.setBitmap(null);
            }
            Bitmap b = mThumbBitmap;
            mThumbBitmap = null;
            return b;
        }

        /** Marks the task that is in front right now. */
        void setFront(boolean front) {
            mFront = front;
            invalidate();
        }

        /** Only the first of the fade-out requests wins, so a double tap cannot crash the stack. */
        boolean markLeaving() {
            if (mLeaving) {
                return false;
            }
            mLeaving = true;
            return true;
        }

    }

    /** Horizontal strip that settles on a card after a fling. */
    private final class TaskStripScroll extends HorizontalScrollView {
        private static final long SETTLE_POLL_MS = 48L;
        private int mLastPolledX = Integer.MIN_VALUE;
        /**
         * Waits for the inertial fling started by {@code super.onTouchEvent(ACTION_UP)} to come to
         * rest before snapping; snapping right away aborted the fling and bounced the strip back.
         */
        private final Runnable mSnap = new Runnable() {
            @Override
            public void run() {
                int x = getScrollX();
                if (x != mLastPolledX) {
                    mLastPolledX = x;
                    postDelayed(this, SETTLE_POLL_MS);
                    return;
                }
                mLastPolledX = Integer.MIN_VALUE;
                snapToNearest();
            }
        };

        TaskStripScroll(Context context) {
            super(context);
            setHorizontalScrollBarEnabled(false);
            setClipToPadding(false);
            setOverScrollMode(OVER_SCROLL_NEVER);
        }

        @Override
        public boolean onTouchEvent(MotionEvent ev) {
            boolean handled = super.onTouchEvent(ev);
            int action = ev.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                removeCallbacks(mSnap);
                mLastPolledX = Integer.MIN_VALUE;
            } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                removeCallbacks(mSnap);
                mLastPolledX = getScrollX();
                postDelayed(mSnap, SETTLE_POLL_MS);
            }
            return handled;
        }

        @Override
        protected void onDetachedFromWindow() {
            removeCallbacks(mSnap);
            super.onDetachedFromWindow();
        }

        private void snapToNearest() {
            int stride = mCardW + mGap;
            if (stride <= 0 || mStrip.getChildCount() == 0) {
                return;
            }
            int index = Math.round(getScrollX() / (float) stride);
            int max = mStrip.getChildCount() - 1;
            if (index < 0) {
                index = 0;
            } else if (index > max) {
                index = max;
            }
            smoothScrollTo(index * stride, 0);
        }
    }

    /**
     * Full snapshot with every corner rounded and a thin light rim. Falls back to the app icon
     * when the platform refuses to hand out a thumbnail.
     */
    private static final class RoundThumbView extends View {
        private final Paint mBitmapPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        private final Paint mFill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mStroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path mRoundedPath = new Path();
        private final RectF mBounds = new RectF();
        private final Matrix mShaderMatrix = new Matrix();
        private final float[] mRadii = new float[8];
        private Bitmap mBitmap;
        private BitmapShader mShader;
        private Drawable mIcon;

        RoundThumbView(Context context, int radius, CarDeckTheme.Palette palette) {
            super(context);
            mFill.setColor(0xF0141820);
            mStroke.setStyle(Paint.Style.STROKE);
            mStroke.setStrokeWidth(2f);
            mStroke.setColor(0x66FFFFFF);
            float r = radius;
            for (int i = 0; i < mRadii.length; i++) {
                mRadii[i] = r;
            }
        }

        void setBitmap(Bitmap bitmap) {
            mBitmap = bitmap;
            if (bitmap != null && !bitmap.isRecycled()) {
                mShader = new BitmapShader(bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
                mBitmapPaint.setShader(mShader);
                updateShaderMatrix(getWidth(), getHeight());
            } else {
                mShader = null;
                mBitmapPaint.setShader(null);
            }
            invalidate();
        }

        void setFallbackIcon(Drawable icon) {
            // The same drawable is shown by the card's header ImageView; draw a private copy so
            // changing its bounds here never disturbs that view.
            Drawable copy = icon;
            if (icon != null && icon.getConstantState() != null) {
                copy = icon.getConstantState().newDrawable(getResources());
            }
            mIcon = copy;
            invalidate();
        }

        @Override
        protected void onSizeChanged(int w, int h, int oldw, int oldh) {
            super.onSizeChanged(w, h, oldw, oldh);
            mBounds.set(0f, 0f, w, h);
            mRoundedPath.reset();
            mRoundedPath.addRoundRect(mBounds, mRadii, Path.Direction.CW);
            updateShaderMatrix(w, h);
        }

        private void updateShaderMatrix(int w, int h) {
            if (mShader == null || mBitmap == null || mBitmap.isRecycled() || w <= 0 || h <= 0) {
                return;
            }
            int bw = mBitmap.getWidth();
            int bh = mBitmap.getHeight();
            if (bw <= 0 || bh <= 0) {
                return;
            }
            float scale = Math.max(w / (float) bw, h / (float) bh);
            float dx = (w - bw * scale) * 0.5f;
            float dy = (h - bh * scale) * 0.5f;
            mShaderMatrix.setScale(scale, scale);
            mShaderMatrix.postTranslate(dx, dy);
            mShader.setLocalMatrix(mShaderMatrix);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0) {
                return;
            }
            if (mBitmap != null && !mBitmap.isRecycled() && mShader != null) {
                canvas.drawPath(mRoundedPath, mBitmapPaint);
            } else {
                canvas.drawPath(mRoundedPath, mFill);
                drawFallbackIcon(canvas, w, h);
            }
            canvas.drawRoundRect(mBounds, mRadii[0], mRadii[0], mStroke);
        }

        /** No snapshot (protected window, cold task): centre the app icon on the dark plate. */
        private void drawFallbackIcon(Canvas canvas, int w, int h) {
            Drawable icon = mIcon;
            if (icon == null) {
                return;
            }
            int size = Math.min(Math.min(w, h) / 2, 128);
            if (size <= 0) {
                return;
            }
            int left = (w - size) / 2;
            int top = (h - size) / 2;
            icon.setBounds(left, top, left + size, top + size);
            icon.draw(canvas);
        }
    }
}
