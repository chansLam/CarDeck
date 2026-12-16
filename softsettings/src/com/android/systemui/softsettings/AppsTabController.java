package com.android.systemui.softsettings;

import android.app.Activity;
import android.app.Dialog;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.Log;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.android.systemui.Diag;
import com.android.systemui.car.AppCatalog;
import com.android.systemui.car.CarApp;
import com.android.systemui.car.DesktopApps;
import com.android.systemui.ui.CarDeckSettings;
import com.android.systemui.ui.CarDeckTheme;
import com.android.systemui.ui.GlassSurface;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Tab 1 — 「应用」:
 * <ul>
 *   <li>Live search bar + segmented filter ({@code 全部 / 系统 / 第三方}) + right-aligned counter ({@code 桌面 X / 共 Y})</li>
 *   <li>Two equal scrollable columns with fixed headers: left = 桌面已显示 (touch drag-to-reorder handle + 侧栏 + 图标/还原 + 移除), right = 未显示 / 可加入 (侧栏 + 图标/还原 + 加入)</li>
 *   <li>Bottom bulk actions: 恢复默认顺序 / 恢复全部隐藏 / 全部加入（筛选结果） / 全部移除</li>
 * </ul>
 */
final class AppsTabController {

    private static final String TAG = "CarDeck.Settings.Apps";
    private static final int FILTER_ALL = 0;
    private static final int FILTER_SYSTEM = 1;
    private static final int FILTER_USER = 2;
    private static final int RAIL_MAX = 5;
    private static final int ROW_HEIGHT = 76;
    private static final int ROW_GAP = 8;
    /** Minimum spacing between the bottom of the two columns and the footer action bar (px). */
    private static final int COLUMNS_FOOTER_GAP_PX = 16;

    interface Host {
        void launchLocalIconPicker(String pkg, String label);
    }

    private final Activity mActivity;
    private final SettingsUiKit mUi;
    private final Host mHost;

    private LinearLayout mRoot;
    private LinearLayout mColumnsRow;
    private LinearLayout mBottomCard;
    private EditText mSearchEdit;
    private final TextView[] mFilterChips = new TextView[3];
    private TextView mCountText;
    private TextView mRailCountText;
    private TextView mDiagSummaryText;
    private ScrollView mLeftScroll;
    private LinearLayout mLeftList;
    private ScrollView mRightScroll;
    private LinearLayout mRightList;
    private Dialog mSkippedDialog;

    private int mFilterMode = FILTER_ALL;
    private String mQuery = "";
    private String mLastPageSizeLog = "";

    private final List<CarApp> mAllApps = new ArrayList<CarApp>();
    private final List<AppCatalog.SkippedApp> mSkippedApps = new ArrayList<AppCatalog.SkippedApp>();
    private final Map<String, CarApp> mById = new HashMap<String, CarApp>();
    private final Set<String> mSystemPkgs = new HashSet<String>();
    private final List<String> mVisibleIds = new ArrayList<String>();
    private final List<String> mHiddenIds = new ArrayList<String>();
    private final List<String> mRailSelected = new ArrayList<String>();
    private Map<String, String> mIconMap = new HashMap<String, String>();

    // Drag-to-reorder state inside left column
    private int mDragIndex = -1;
    private float mDragStartRawY;
    private int mReloadGeneration;
    private static final java.util.concurrent.Executor APPS_BG_LOADER =
            com.android.systemui.perf.CarDeckBgPool.newSerialExecutor();
    private static final android.os.Handler MAIN_HANDLER =
            new android.os.Handler(android.os.Looper.getMainLooper());

    AppsTabController(Activity activity, SettingsUiKit ui, Host host) {
        mActivity = activity;
        mUi = ui;
        mHost = host;
    }

    View buildView() {
        LinearLayout root = new LinearLayout(mActivity);
        root.setOrientation(LinearLayout.VERTICAL);

        // Top toolbar card
        LinearLayout toolbar = mUi.card();
        toolbar.setPadding(mUi.dp(18), mUi.dp(14), mUi.dp(18), mUi.dp(14));
        LinearLayout barRow = new LinearLayout(mActivity);
        barRow.setOrientation(LinearLayout.HORIZONTAL);
        barRow.setGravity(Gravity.CENTER_VERTICAL);

        mSearchEdit = mUi.input("搜索应用名或包名…");
        mSearchEdit.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
                mQuery = s == null ? "" : s.toString().trim().toLowerCase(Locale.US);
                renderColumns();
            }

            @Override
            public void afterTextChanged(Editable s) {
            }
        });
        barRow.addView(mSearchEdit, new LinearLayout.LayoutParams(0, mUi.dp(44), 1.3f));

        String[] filterLabels = {"全部", "系统", "第三方"};
        LinearLayout filterBox = new LinearLayout(mActivity);
        filterBox.setOrientation(LinearLayout.HORIZONTAL);
        for (int i = 0; i < 3; i++) {
            final int mode = i;
            TextView c = mUi.chip(filterLabels[i], i == FILTER_ALL);
            c.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    mFilterMode = mode;
                    updateFilterChips();
                    renderColumns();
                }
            });
            mFilterChips[i] = c;
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(mUi.dp(88), mUi.dp(42));
            if (i > 0) lp.leftMargin = mUi.dp(8);
            filterBox.addView(c, lp);
        }
        LinearLayout.LayoutParams fLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        fLp.leftMargin = mUi.dp(14);
        barRow.addView(filterBox, fLp);

        LinearLayout counts = new LinearLayout(mActivity);
        counts.setOrientation(LinearLayout.VERTICAL);
        counts.setGravity(Gravity.RIGHT | Gravity.CENTER_VERTICAL);
        mCountText = mUi.primaryText("桌面 0 / 共 0", 18);
        mCountText.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
        mCountText.setGravity(Gravity.RIGHT);
        counts.addView(mCountText);
        mRailCountText = mUi.secondaryText("侧栏 0/" + RAIL_MAX, 13);
        mRailCountText.setGravity(Gravity.RIGHT);
        mRailCountText.setPadding(0, mUi.dp(3), 0, 0);
        counts.addView(mRailCountText);

        LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cLp.leftMargin = mUi.dp(16);
        barRow.addView(counts, cLp);

        toolbar.addView(barRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // Diagnostic summary row: shows launchable vs skipped counts; clicking opens skip details
        mDiagSummaryText = mUi.secondaryText("共 0 个可启动应用，跳过 0 个（点此查看原因）", 13);
        mDiagSummaryText.setSingleLine(true);
        mDiagSummaryText.setEllipsize(TextUtils.TruncateAt.END);
        mDiagSummaryText.setPadding(mUi.dp(2), mUi.dp(8), mUi.dp(2), 0);
        mDiagSummaryText.setClickable(true);
        mDiagSummaryText.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showSkippedAppsDialog();
            }
        });
        toolbar.addView(mDiagSummaryText, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        root.addView(toolbar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // Two equal scrollable columns filling all remaining viewport height (weight=1f, never fixed 372px)
        LinearLayout cols = new LinearLayout(mActivity);
        cols.setOrientation(LinearLayout.HORIZONTAL);

        LinearLayout leftCol = buildColumnCard("桌面已显示", "按住左侧 ≡ 拖动排序", true);
        cols.addView(leftCol, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));

        LinearLayout rightCol = buildColumnCard("未显示 / 可加入", "点「加入」放回桌面，点「侧栏」固定到悬浮栏", false);
        LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
        rLp.leftMargin = mUi.dp(24);
        cols.addView(rightCol, rLp);

        LinearLayout.LayoutParams colsLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        colsLp.topMargin = mUi.dp(12);
        root.addView(cols, colsLp);
        mColumnsRow = cols;

        // Bottom bulk action bar anchored at bottom with >=16px gap below columns
        LinearLayout bottomCard = mUi.card();
        bottomCard.setPadding(mUi.dp(18), mUi.dp(10), mUi.dp(18), mUi.dp(10));
        LinearLayout actions = new LinearLayout(mActivity);
        actions.setOrientation(LinearLayout.HORIZONTAL);

        TextView resetOrder = mUi.actionChip("恢复默认顺序");
        resetOrder.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                CarDeckSettings.putString(mActivity, CarDeckSettings.KEY_DESKTOP_ORDER, "");
                reloadAndRender();
                mUi.toast("已恢复默认顺序");
            }
        });
        actions.addView(resetOrder, new LinearLayout.LayoutParams(0, mUi.dp(44), 1f));

        TextView restoreHidden = mUi.actionChip("恢复全部隐藏");
        restoreHidden.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                CarDeckSettings.putString(mActivity, CarDeckSettings.KEY_DESKTOP_HIDDEN, "");
                reloadAndRender();
                mUi.toast("已恢复全部隐藏应用");
            }
        });
        actions.addView(restoreHidden, spacedBtnLp());

        TextView addFiltered = mUi.actionChip("全部加入");
        addFiltered.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                bulkAddFiltered();
            }
        });
        actions.addView(addFiltered, spacedBtnLp());

        TextView removeAll = mUi.actionChip("全部移除");
        removeAll.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                bulkRemoveAll();
            }
        });
        actions.addView(removeAll, spacedBtnLp());

        bottomCard.addView(actions, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, mUi.dp(44)));
        LinearLayout.LayoutParams bottomLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bottomLp.topMargin = mUi.dp(COLUMNS_FOOTER_GAP_PX);
        root.addView(bottomCard, bottomLp);
        mBottomCard = bottomCard;
        mRoot = root;

        root.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            @Override
            public void onLayoutChange(View v, int left, int top, int right, int bottom,
                                       int oldLeft, int oldTop, int oldRight, int oldBottom) {
                logPageGeometry();
            }
        });

        return root;
    }

    private void logPageGeometry() {
        if (mRoot == null || mColumnsRow == null || mBottomCard == null) return;
        int w = mRoot.getWidth();
        int h = mRoot.getHeight();
        if (w <= 0 || h <= 0) return;
        int colsBottom = mColumnsRow.getBottom();
        int footerTop = mBottomCard.getTop();
        String msg = "page=" + w + "x" + h + " columnsBottom=" + colsBottom + " footerTop=" + footerTop;
        if (!msg.equals(mLastPageSizeLog)) {
            mLastPageSizeLog = msg;
            Log.i(TAG, "PAGE.size " + msg);
            Diag.data(mActivity, "PAGE.size", msg);
        }
    }

    /** Shows a scrollable dialog listing every skipped installed package and its exact reason. */
    private void showSkippedAppsDialog() {
        if (mActivity.isFinishing()) return;
        if (mSkippedDialog != null && mSkippedDialog.isShowing()) {
            try {
                mSkippedDialog.dismiss();
            } catch (Throwable ignored) {
            }
        }
        CarDeckTheme.Palette p = mUi.palette;
        final Dialog dialog = new Dialog(mActivity);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        Window win = dialog.getWindow();
        if (win != null) {
            win.setBackgroundDrawable(new ColorDrawable(0x00000000));
            win.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN);
        }

        LinearLayout card = new LinearLayout(mActivity);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(mUi.dp(24), mUi.dp(20), mUi.dp(24), mUi.dp(18));
        card.setBackgroundDrawable(GlassSurface.forOverlay(p, 24));

        TextView title = mUi.text("已跳过应用诊断（" + mSkippedApps.size() + " 个）", 20, p.textPrimary);
        title.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
        card.addView(title);

        TextView sub = mUi.text("列出未出现在桌面目录的已安装包及具体原因（同步记录于 APPCAT.skip 日志）", 13, p.textSecondary);
        sub.setPadding(0, mUi.dp(4), 0, mUi.dp(12));
        card.addView(sub);

        ScrollView scroll = new ScrollView(mActivity);
        LinearLayout list = new LinearLayout(mActivity);
        list.setOrientation(LinearLayout.VERTICAL);
        if (mSkippedApps.isEmpty()) {
            TextView none = mUi.text("当前未跳过任何已安装应用", 15, p.textSecondary);
            none.setPadding(0, mUi.dp(16), 0, mUi.dp(16));
            list.addView(none);
        } else {
            for (AppCatalog.SkippedApp item : mSkippedApps) {
                TextView row = mUi.text(
                        item.label + " (" + item.pkg + ") — " + formatSkipReason(item.reason),
                        14, p.textPrimary);
                row.setPadding(mUi.dp(8), mUi.dp(6), mUi.dp(8), mUi.dp(6));
                list.addView(row);
            }
        }
        scroll.addView(list, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        card.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, mUi.dp(340)));

        TextView close = mUi.actionChip("关闭");
        close.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
            }
        });
        LinearLayout.LayoutParams closeLp = new LinearLayout.LayoutParams(mUi.dp(140), mUi.dp(42));
        closeLp.gravity = Gravity.RIGHT;
        closeLp.topMargin = mUi.dp(12);
        card.addView(close, closeLp);

        dialog.setContentView(card, new ViewGroup.LayoutParams(mUi.dp(760), ViewGroup.LayoutParams.WRAP_CONTENT));
        dialog.show();
        mSkippedDialog = dialog;
    }

    private static String formatSkipReason(String reason) {
        if ("no_launcher_intent".equals(reason)) return "无 MAIN+LAUNCHER 入口";
        if ("disabled".equals(reason)) return "应用已停用 (enabled=false)";
        if ("self_host".equals(reason)) return "CarDeck 桌面宿主自身";
        if ("ime_service".equals(reason)) return "系统输入法服务";
        return reason == null ? "未知" : reason;
    }

    /** Exposed for layout unit tests. */
    LinearLayout getColumnsRowForTest() {
        return mColumnsRow;
    }

    /** Exposed for layout unit tests. */
    LinearLayout getBottomCardForTest() {
        return mBottomCard;
    }

    /** Exposed for unit tests. */
    TextView getDiagSummaryTextForTest() {
        return mDiagSummaryText;
    }

    private LinearLayout.LayoutParams spacedBtnLp() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, mUi.dp(44), 1f);
        lp.leftMargin = mUi.dp(12);
        return lp;
    }

    private LinearLayout buildColumnCard(String title, String sub, boolean isLeft) {
        LinearLayout card = mUi.card();
        card.setPadding(mUi.dp(16), mUi.dp(14), mUi.dp(16), mUi.dp(14));

        LinearLayout header = new LinearLayout(mActivity);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        TextView t = mUi.primaryText(title, 20);
        t.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
        header.addView(t);
        TextView s = mUi.secondaryText(sub, 13);
        s.setSingleLine(true);
        s.setEllipsize(TextUtils.TruncateAt.END);
        s.setPadding(mUi.dp(10), 0, 0, 0);
        header.addView(s, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        card.addView(header, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        View div = mUi.divider();
        LinearLayout.LayoutParams divLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, mUi.dp(1));
        divLp.topMargin = mUi.dp(10);
        divLp.bottomMargin = mUi.dp(10);
        card.addView(div, divLp);

        ScrollView scroll = new ScrollView(mActivity);
        scroll.setVerticalScrollBarEnabled(true);
        scroll.setFillViewport(true);
        LinearLayout list = new LinearLayout(mActivity);
        list.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(list, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        card.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        if (isLeft) {
            mLeftScroll = scroll;
            mLeftList = list;
        } else {
            mRightScroll = scroll;
            mRightList = list;
        }
        return card;
    }

    void reloadAndRender() {
        final int gen = ++mReloadGeneration;
        final android.content.Context appCtx = mActivity.getApplicationContext() != null
                ? mActivity.getApplicationContext() : mActivity;
        APPS_BG_LOADER.execute(new Runnable() {
            @Override
            public void run() {
                final Map<String, String> iconMap = CarDeckSettings.getIconMap(appCtx);
                final List<CarApp> loaded = DesktopApps.load(appCtx);
                final List<AppCatalog.SkippedApp> skipped = AppCatalog.getLastSkippedApps();
                final PackageManager pm = appCtx.getPackageManager();
                final Set<String> systemPkgs = new HashSet<String>();
                for (CarApp app : loaded) {
                    if (app != null && isSystemApp(pm, app.pkg)) {
                        systemPkgs.add(app.pkg);
                    }
                }
                final List<String> savedOrder = CarDeckSettings.parseCsv(
                        CarDeckSettings.getString(appCtx, CarDeckSettings.KEY_DESKTOP_ORDER));
                final List<String> savedHidden = CarDeckSettings.parseCsv(
                        CarDeckSettings.getString(appCtx, CarDeckSettings.KEY_DESKTOP_HIDDEN));
                final String rawRail = CarDeckSettings.getString(appCtx, CarDeckSettings.KEY_RAIL_APPS);
                MAIN_HANDLER.post(new Runnable() {
                    @Override
                    public void run() {
                        if (gen != mReloadGeneration || mActivity.isFinishing()) {
                            return;
                        }
                        applyLoadedApps(iconMap, loaded, skipped, systemPkgs, savedOrder, savedHidden, rawRail);
                    }
                });
            }
        });
    }

    private void applyLoadedApps(Map<String, String> iconMap,
                                 List<CarApp> loaded,
                                 List<AppCatalog.SkippedApp> skipped,
                                 Set<String> systemPkgs,
                                 List<String> savedOrder,
                                 List<String> savedHidden,
                                 String rawRail) {
        mAllApps.clear();
        mById.clear();
        mSystemPkgs.clear();
        mIconMap = iconMap != null ? iconMap : new HashMap<String, String>();

        mSkippedApps.clear();
        if (skipped != null) {
            mSkippedApps.addAll(skipped);
        }
        List<String> allIds = new ArrayList<String>(loaded.size());
        for (CarApp app : loaded) {
            if (app == null || mById.containsKey(app.id)) continue;
            mAllApps.add(app);
            mById.put(app.id, app);
            allIds.add(app.id);
        }
        if (systemPkgs != null) {
            mSystemPkgs.addAll(systemPkgs);
        }

        mHiddenIds.clear();
        for (String h : savedHidden) {
            if (mById.containsKey(h) && !mHiddenIds.contains(h)) {
                mHiddenIds.add(h);
            }
        }

        mVisibleIds.clear();
        mVisibleIds.addAll(CarDeckSettings.mergeVisibleOrder(allIds, savedOrder, mHiddenIds));

        mRailSelected.clear();
        if (rawRail != null) {
            for (String pkg : rawRail.split("\\|")) {
                String t = pkg.trim();
                if (!t.isEmpty() && !mRailSelected.contains(t) && mRailSelected.size() < RAIL_MAX) {
                    mRailSelected.add(t);
                }
            }
        }

        updateFilterChips();
        renderColumns();
    }

    void onCustomIconPicked(String pkg, String path) {
        if (TextUtils.isEmpty(pkg) || TextUtils.isEmpty(path)) return;
        CarDeckSettings.setCustomIcon(mActivity, pkg, path);
        reloadAndRender();
        mUi.toast("已替换应用图标");
    }

    void refreshTheme() {
        updateFilterChips();
        renderColumns();
    }

    private void updateFilterChips() {
        for (int i = 0; i < mFilterChips.length; i++) {
            mUi.styleSelectableChip(mFilterChips[i], i == mFilterMode, mUi.palette);
        }
    }

    private void renderColumns() {
        if (mLeftList == null || mRightList == null) return;
        mLeftList.removeAllViews();
        mRightList.removeAllViews();

        CarDeckTheme.Palette p = mUi.palette;
        mCountText.setText(String.format(Locale.US, "桌面 %d / 共 %d", mVisibleIds.size(), mAllApps.size()));
        mRailCountText.setText(String.format(Locale.US, "侧栏 %d/%d", mRailSelected.size(), RAIL_MAX));
        if (mDiagSummaryText != null) {
            mDiagSummaryText.setText(String.format(Locale.US,
                    "共 %d 个可启动应用，跳过 %d 个（点此查看原因）",
                    mAllApps.size(), mSkippedApps.size()));
        }

        int leftShown = 0;
        for (int i = 0; i < mVisibleIds.size(); i++) {
            CarApp app = mById.get(mVisibleIds.get(i));
            if (app == null || !matchesFilter(app)) continue;
            LinearLayout row = buildAppRow(app, true, i, p);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, mUi.dp(ROW_HEIGHT));
            if (leftShown > 0) lp.topMargin = mUi.dp(ROW_GAP);
            mLeftList.addView(row, lp);
            leftShown++;
        }
        if (leftShown == 0) {
            TextView empty = mUi.text("没有匹配的桌面应用", 16, p.textSecondary);
            empty.setGravity(Gravity.CENTER);
            empty.setPadding(0, mUi.dp(60), 0, mUi.dp(60));
            mLeftList.addView(empty, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }

        int rightShown = 0;
        for (CarApp app : mAllApps) {
            if (!mHiddenIds.contains(app.id)) continue;
            if (!matchesFilter(app)) continue;
            LinearLayout row = buildAppRow(app, false, -1, p);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, mUi.dp(ROW_HEIGHT));
            if (rightShown > 0) lp.topMargin = mUi.dp(ROW_GAP);
            mRightList.addView(row, lp);
            rightShown++;
        }
        if (rightShown == 0) {
            TextView empty = mUi.text(mHiddenIds.isEmpty() ? "所有应用都已在桌面显示" : "没有匹配的隐藏应用",
                    16, p.textSecondary);
            empty.setGravity(Gravity.CENTER);
            empty.setPadding(0, mUi.dp(60), 0, mUi.dp(60));
            mRightList.addView(empty, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }
    }

    private LinearLayout buildAppRow(final CarApp app, boolean isShownOnDesktop,
                                     final int visibleIdx, CarDeckTheme.Palette p) {
        final LinearLayout row = new LinearLayout(mActivity);
        row.setTag(app.id);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(mUi.dp(10), 0, mUi.dp(10), 0);
        row.setBackgroundDrawable(GlassSurface.forInset(p, 12));

        // Drag-to-reorder handle on left column
        if (isShownOnDesktop) {
            TextView handle = mUi.text("≡", 24, p.textSecondary);
            handle.setGravity(Gravity.CENTER);
            handle.setOnTouchListener(new View.OnTouchListener() {
                @Override
                public boolean onTouch(View v, MotionEvent event) {
                    return handleDragTouch(row, event);
                }
            });
            row.addView(handle, new LinearLayout.LayoutParams(mUi.dp(34), mUi.dp(56)));
        }

        // 48px app icon
        ImageView icon = new ImageView(mActivity);
        icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
        Drawable d = app.iconDrawable;
        if (d != null) {
            icon.setImageDrawable(d);
        } else if (app.icon != 0) {
            icon.setImageResource(app.icon);
        } else {
            icon.setImageResource(android.R.drawable.sym_def_app_icon);
        }
        LinearLayout.LayoutParams iconLp = new LinearLayout.LayoutParams(mUi.dp(48), mUi.dp(48));
        iconLp.leftMargin = isShownOnDesktop ? mUi.dp(4) : mUi.dp(6);
        row.addView(icon, iconLp);

        // Label + package name
        LinearLayout names = new LinearLayout(mActivity);
        names.setOrientation(LinearLayout.VERTICAL);
        TextView labelTv = mUi.text(app.label, 18, p.textPrimary);
        labelTv.setSingleLine(true);
        labelTv.setEllipsize(TextUtils.TruncateAt.END);
        names.addView(labelTv);

        TextView pkgTv = mUi.text(app.pkg, 12, p.textSecondary);
        pkgTv.setSingleLine(true);
        pkgTv.setEllipsize(TextUtils.TruncateAt.END);
        pkgTv.setPadding(0, mUi.dp(3), 0, 0);
        names.addView(pkgTv);

        LinearLayout.LayoutParams namesLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        namesLp.leftMargin = mUi.dp(10);
        namesLp.rightMargin = mUi.dp(6);
        row.addView(names, namesLp);

        // Rail pin toggle chip (migrated rail app selection)
        boolean canPinRail = !"act:desktop_settings".equals(app.id)
                && !"act:cardeck_tv".equals(app.id);
        if (canPinRail) {
            boolean inRail = mRailSelected.contains(app.pkg);
            TextView railChip = smallBtn(inRail ? "侧栏✓" : "侧栏", inRail, p);
            railChip.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    toggleRailApp(app.pkg);
                }
            });
            LinearLayout.LayoutParams rp = new LinearLayout.LayoutParams(mUi.dp(64), mUi.dp(36));
            row.addView(railChip, rp);
        }

        // Custom icon replace / restore button
        final boolean hasCustomIcon = mIconMap.containsKey(app.pkg);
        TextView iconBtn = smallBtn(hasCustomIcon ? "还原" : "图标", hasCustomIcon, p);
        iconBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (hasCustomIcon) {
                    CarDeckSettings.setCustomIcon(mActivity, app.pkg, "");
                    reloadAndRender();
                    mUi.toast("已还原默认图标");
                } else {
                    mHost.launchLocalIconPicker(app.pkg, app.label);
                }
            }
        });
        LinearLayout.LayoutParams ip = new LinearLayout.LayoutParams(mUi.dp(58), mUi.dp(36));
        ip.leftMargin = mUi.dp(6);
        row.addView(iconBtn, ip);

        // Remove / Add desktop action button
        TextView action = smallBtn(isShownOnDesktop ? "移除" : "加入", !isShownOnDesktop, p);
        action.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (isShownOnDesktop) {
                    removeFromDesktop(app.id);
                } else {
                    addToDesktop(app.id);
                }
            }
        });
        LinearLayout.LayoutParams ap = new LinearLayout.LayoutParams(mUi.dp(62), mUi.dp(36));
        ap.leftMargin = mUi.dp(6);
        row.addView(action, ap);

        return row;
    }

    private TextView smallBtn(String text, boolean highlight, CarDeckTheme.Palette p) {
        TextView tv = mUi.text(text, 14, highlight ? Color.WHITE : p.textPrimary);
        tv.setGravity(Gravity.CENTER);
        tv.setSingleLine(true);
        tv.setBackgroundDrawable(GlassSurface.forGlassButtonSelector(p, highlight, 14f));
        return tv;
    }

    /**
     * Touch drag-to-reorder within the left column. The dragged row is never detached: the
     * neighbouring rows are moved around it instead. Rebuilding the list (removeAllViews) on the
     * first swap destroyed the view that owned the touch stream, so a drag stopped after one cell.
     */
    private boolean handleDragTouch(View rowView, MotionEvent event) {
        if (!TextUtils.isEmpty(mQuery) || mFilterMode != FILTER_ALL) {
            if (event.getAction() == MotionEvent.ACTION_DOWN) {
                mUi.toast("清空搜索与筛选后可拖动排序");
            }
            return true;
        }
        int stepPx = mUi.dp(ROW_HEIGHT + ROW_GAP);
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                mDragIndex = mLeftList == null ? -1 : mLeftList.indexOfChild(rowView);
                mDragStartRawY = event.getRawY();
                if (mLeftScroll != null) {
                    mLeftScroll.requestDisallowInterceptTouchEvent(true);
                }
                rowView.setAlpha(0.72f);
                return true;
            case MotionEvent.ACTION_MOVE: {
                if (mDragIndex < 0 || mLeftList == null) return true;
                float dy = event.getRawY() - mDragStartRawY;
                int deltaSteps = (int) (dy / stepPx);
                if (deltaSteps == 0) return true;
                int moved = 0;
                int dir = deltaSteps > 0 ? 1 : -1;
                for (int s = 0; s < Math.abs(deltaSteps); s++) {
                    if (!moveDraggedRow(rowView, dir)) {
                        break;
                    }
                    moved += dir;
                }
                if (moved != 0) {
                    mDragIndex = mLeftList.indexOfChild(rowView);
                    mDragStartRawY += moved * stepPx;
                    fixRowMargins(mLeftList);
                }
                return true;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                rowView.setAlpha(1f);
                if (mLeftScroll != null) {
                    mLeftScroll.requestDisallowInterceptTouchEvent(false);
                }
                if (mDragIndex >= 0) {
                    saveOrderAndHidden();
                    mDragIndex = -1;
                }
                return true;
            default:
                return false;
        }
    }

    /**
     * Moves the neighbour of {@code rowView} (in direction {@code dir}) to the other side of it
     * and swaps the two ids in {@link #mVisibleIds}. Returns false at either end of the list.
     */
    private boolean moveDraggedRow(View rowView, int dir) {
        int from = mLeftList.indexOfChild(rowView);
        int neighborIdx = from + dir;
        if (from < 0 || neighborIdx < 0 || neighborIdx >= mLeftList.getChildCount()) {
            return false;
        }
        View neighbor = mLeftList.getChildAt(neighborIdx);
        Object draggedId = rowView.getTag();
        Object neighborId = neighbor.getTag();
        if (!(draggedId instanceof String) || !(neighborId instanceof String)) {
            return false;
        }
        int a = mVisibleIds.indexOf(draggedId);
        int b = mVisibleIds.indexOf(neighborId);
        if (a < 0 || b < 0) {
            return false;
        }
        Collections.swap(mVisibleIds, a, b);
        mLeftList.removeViewAt(neighborIdx);
        mLeftList.addView(neighbor, from);
        return true;
    }

    /** First row has no top gap, every other row keeps {@link #ROW_GAP}. */
    private void fixRowMargins(LinearLayout list) {
        int gap = mUi.dp(ROW_GAP);
        for (int i = 0; i < list.getChildCount(); i++) {
            View child = list.getChildAt(i);
            ViewGroup.LayoutParams raw = child.getLayoutParams();
            if (raw instanceof LinearLayout.LayoutParams) {
                LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) raw;
                int want = i > 0 ? gap : 0;
                if (lp.topMargin != want) {
                    lp.topMargin = want;
                    child.setLayoutParams(lp);
                }
            }
        }
    }

    private void removeFromDesktop(String appId) {
        mVisibleIds.remove(appId);
        if (!mHiddenIds.contains(appId)) {
            mHiddenIds.add(appId);
        }
        saveOrderAndHidden();
        renderColumns();
    }

    private void addToDesktop(String appId) {
        mHiddenIds.remove(appId);
        if (!mVisibleIds.contains(appId)) {
            mVisibleIds.add(appId);
        }
        saveOrderAndHidden();
        renderColumns();
    }

    private void bulkAddFiltered() {
        int added = 0;
        for (CarApp app : mAllApps) {
            if (mHiddenIds.contains(app.id) && matchesFilter(app)) {
                mHiddenIds.remove(app.id);
                if (!mVisibleIds.contains(app.id)) {
                    mVisibleIds.add(app.id);
                }
                added++;
            }
        }
        saveOrderAndHidden();
        renderColumns();
        mUi.toast(added > 0 ? ("已加入 " + added + " 个应用") : "没有可加入的筛选应用");
    }

    private void bulkRemoveAll() {
        int removed = 0;
        List<String> copy = new ArrayList<String>(mVisibleIds);
        for (String id : copy) {
            CarApp app = mById.get(id);
            if (app != null && matchesFilter(app)) {
                mVisibleIds.remove(id);
                if (!mHiddenIds.contains(id)) {
                    mHiddenIds.add(id);
                }
                removed++;
            }
        }
        saveOrderAndHidden();
        renderColumns();
        mUi.toast(removed > 0 ? ("已移除 " + removed + " 个应用") : "没有可移除的筛选应用");
    }

    private void toggleRailApp(String pkg) {
        boolean railOn = CarDeckSettings.getInt(mActivity, CarDeckSettings.KEY_NAV_RAIL, 1) != 0;
        if (!railOn) {
            mUi.toast("请先在「桌面」页打开左侧悬浮栏");
            return;
        }
        if (mRailSelected.contains(pkg)) {
            mRailSelected.remove(pkg);
        } else if (mRailSelected.size() >= RAIL_MAX) {
            mUi.toast("侧栏最多 " + RAIL_MAX + " 个应用，请先取消一个");
            return;
        } else {
            mRailSelected.add(pkg);
        }
        StringBuilder sb = new StringBuilder();
        for (String s : mRailSelected) {
            if (sb.length() > 0) sb.append('|');
            sb.append(s);
        }
        CarDeckSettings.putString(mActivity, CarDeckSettings.KEY_RAIL_APPS, sb.toString());
        renderColumns();
    }

    private void saveOrderAndHidden() {
        CarDeckSettings.putString(mActivity, CarDeckSettings.KEY_DESKTOP_ORDER, CarDeckSettings.joinCsv(mVisibleIds));
        CarDeckSettings.putString(mActivity, CarDeckSettings.KEY_DESKTOP_HIDDEN, CarDeckSettings.joinCsv(mHiddenIds));
    }

    private boolean matchesFilter(CarApp app) {
        if (mFilterMode == FILTER_SYSTEM && !mSystemPkgs.contains(app.pkg)) {
            return false;
        }
        if (mFilterMode == FILTER_USER && mSystemPkgs.contains(app.pkg)) {
            return false;
        }
        if (!mQuery.isEmpty()) {
            String l = app.label == null ? "" : app.label.toLowerCase(Locale.US);
            String p = app.pkg == null ? "" : app.pkg.toLowerCase(Locale.US);
            return l.contains(mQuery) || p.contains(mQuery);
        }
        return true;
    }

    private static boolean isSystemApp(PackageManager pm, String pkg) {
        if (pm == null || TextUtils.isEmpty(pkg)) return false;
        try {
            ApplicationInfo ai = pm.getApplicationInfo(pkg, 0);
            return (ai.flags & ApplicationInfo.FLAG_SYSTEM) != 0;
        } catch (Throwable ignored) {
            return false;
        }
    }
}

