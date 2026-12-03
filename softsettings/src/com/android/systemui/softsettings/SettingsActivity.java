package com.android.systemui.softsettings;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.android.systemui.CarDeckApplication;
import com.android.systemui.Diag;
import com.android.systemui.perf.IdleProcessExitController;
import com.android.systemui.perf.MemoryBudgetMonitor;
import com.android.systemui.ui.CarDeckSettings;
import com.android.systemui.ui.CarDeckTheme;
import com.android.systemui.ui.GlassSurface;
import com.android.systemui.ui.WallpaperView;

/**
 * 桌面设置 — CarDeck four-tab settings center ({@code 桌面 / 应用 / CarPlay / 关于}) with a
 * borderless left navigation column separated by a hairline vertical divider and independent
 * per-tab {@link ScrollView} content panels.
 */
public class SettingsActivity extends Activity implements
        DesktopTabController.Host, AppsTabController.Host, AboutTabController.Host {

    private static final String TAG = "CarDeck.Settings";

    private static final int TAB_DESKTOP = 0;
    private static final int TAB_APPS = 1;
    private static final int TAB_CARPLAY = 2;
    private static final int TAB_ABOUT = 3;

    private static final String[] TAB_TITLES = {"桌面", "应用", "CarPlay", "关于"};

    private static final int REQ_PICK_BG = 1001;
    private static final int REQ_PICK_ICON = 1002;

    private SettingsUiKit mUi;
    private WallpaperView mWallpaper;

    private final TextView[] mNavItems = new TextView[TAB_TITLES.length];
    private final View[] mTabPanels = new View[TAB_TITLES.length];
    private TextView mVersionBadge;

    private DesktopTabController mDesktopTab;
    private AppsTabController mAppsTab;
    private CarPlayTabController mCarPlayTab;
    private AboutTabController mAboutTab;

    private int mCurrentTab = TAB_DESKTOP;
    private String mPendingIconPkg;
    private CarDeckTheme.Watcher mThemeWatcher;
    private IdleProcessExitController mIdleExitController;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Log.i(CarDeckApplication.TAG, "SettingsActivity onCreate");
        mIdleExitController = new IdleProcessExitController(
                this,
                MemoryBudgetMonitor.MODULE_SOFTSETTINGS,
                new Runnable() {
                    @Override
                    public void run() {
                        if (!isFinishing()) {
                            finish();
                        }
                    }
                },
                new IdleProcessExitController.ExitGuard() {
                    @Override
                    public boolean canExitNow() {
                        return !isChangingConfigurations() && mPendingIconPkg == null;
                    }
                });
        mUi = new SettingsUiKit(this, CarDeckTheme.current(this));
        mDesktopTab = new DesktopTabController(this, mUi, this);
        mAppsTab = new AppsTabController(this, mUi, this);
        mCarPlayTab = new CarPlayTabController(this, mUi);
        mAboutTab = new AboutTabController(this, mUi, this);
        setContentView(buildRoot());
        selectTab(TAB_DESKTOP);
        MemoryBudgetMonitor.checkAsync(this, MemoryBudgetMonitor.MODULE_SOFTSETTINGS, 2500L);
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (mIdleExitController != null) {
            mIdleExitController.cancel();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (mIdleExitController != null) {
            mIdleExitController.cancel();
        }
        CarDeckSettings.putInt(this, "cardeck_home_foreground", 0);
        DisplayMetrics dm = getResources().getDisplayMetrics();
        Diag.data(this, "RAIL.settings", "home_foreground=0"
                + " display metrics=" + dm.widthPixels + "x" + dm.heightPixels);
        if (mThemeWatcher == null) {
            mThemeWatcher = CarDeckTheme.watch(this, new android.os.Handler(android.os.Looper.getMainLooper()),
                    new Runnable() {
                        @Override
                        public void run() {
                            if (!isFinishing()) {
                                refreshThemeUi();
                            }
                        }
                    });
        }
        mThemeWatcher.start();
        mUi.syncAllToggles();
        refreshThemeUi();
        mAppsTab.reloadAndRender();
        mAboutTab.refresh();
        mCarPlayTab.setActive(mCurrentTab == TAB_CARPLAY);
    }

    @Override
    protected void onPause() {
        if (mThemeWatcher != null) {
            mThemeWatcher.stop();
        }
        mCarPlayTab.setActive(false);
        if (mIdleExitController != null && !isChangingConfigurations() && mPendingIconPkg == null) {
            mIdleExitController.onPause();
        }
        super.onPause();
    }

    @Override
    protected void onStop() {
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        if (mIdleExitController != null) {
            mIdleExitController.cancel();
        }
        mCarPlayTab.setActive(false);
        if (mWallpaper != null) {
            mWallpaper.release();
        }
        mDesktopTab.destroy();
        mAboutTab.destroy();
        super.onDestroy();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null) return;
        String path = data.getStringExtra(LocalImagePicker.EXTRA_PATH);
        if (path == null || path.trim().isEmpty()) return;
        if (requestCode == REQ_PICK_BG) {
            mDesktopTab.onLocalBgPicked(path.trim());
        } else if (requestCode == REQ_PICK_ICON && mPendingIconPkg != null) {
            mAppsTab.onCustomIconPicked(mPendingIconPkg, path.trim());
            mPendingIconPkg = null;
        }
    }

    // ------------------------------------------------------------------ shell layout

    private View buildRoot() {
        FrameLayout root = new FrameLayout(this);

        mWallpaper = new WallpaperView(this);
        mWallpaper.setFrostedBackdrop(true);
        root.addView(mWallpaper, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout split = new LinearLayout(this);
        split.setOrientation(LinearLayout.HORIZONTAL);
        split.setPadding(mUi.dp(16), mUi.dp(16), mUi.dp(20), mUi.dp(16));
        root.addView(split, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Left navigation column: compact, borderless, no title, separated from right by a divider
        split.addView(buildLeftNav(), new LinearLayout.LayoutParams(
                mUi.dp(136), ViewGroup.LayoutParams.MATCH_PARENT));

        // Vertical hairline divider between left nav and right content
        View splitDivider = mUi.divider();
        LinearLayout.LayoutParams divLp = new LinearLayout.LayoutParams(
                mUi.dp(1), ViewGroup.LayoutParams.MATCH_PARENT);
        divLp.leftMargin = mUi.dp(10);
        divLp.rightMargin = mUi.dp(16);
        divLp.topMargin = mUi.dp(4);
        divLp.bottomMargin = mUi.dp(4);
        split.addView(splitDivider, divLp);

        // Right content area: 4 independent panels directly (no top title/subtitle header)
        FrameLayout pageStack = new FrameLayout(this);
        split.addView(pageStack, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));

        View[] tabBodies = {
                mDesktopTab.buildView(),
                mAppsTab.buildView(),
                mCarPlayTab.buildView(),
                mAboutTab.buildView()
        };
        for (int i = 0; i < tabBodies.length; i++) {
            // Every tab fills the exact viewport height (MATCH_PARENT x MATCH_PARENT); internal
            // lists inside TAB_APPS scroll independently so the two columns always expand to full
            // screen height above the bottom action bar with no dead space.
            View panel = tabBodies[i];
            panel.setVisibility(i == TAB_DESKTOP ? View.VISIBLE : View.GONE);
            mTabPanels[i] = panel;
            pageStack.addView(panel, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }

        return root;
    }

    private View buildLeftNav() {
        LinearLayout nav = new LinearLayout(this);
        nav.setOrientation(LinearLayout.VERTICAL);
        nav.setPadding(mUi.dp(2), mUi.dp(4), mUi.dp(2), mUi.dp(4));

        for (int i = 0; i < TAB_TITLES.length; i++) {
            final int idx = i;
            TextView item = mUi.text(TAB_TITLES[i], 20, mUi.palette.textSecondary);
            item.setGravity(Gravity.CENTER_VERTICAL | Gravity.LEFT);
            item.setPadding(mUi.dp(18), 0, mUi.dp(14), 0);
            item.setClickable(true);
            item.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    selectTab(idx);
                }
            });
            mNavItems[i] = item;
            LinearLayout.LayoutParams itemLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, mUi.dp(50));
            if (i > 0) itemLp.topMargin = mUi.dp(8);
            nav.addView(item, itemLp);
        }

        // Spacer pushing close button & version text to bottom
        nav.addView(new View(this), new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        TextView close = mUi.actionChip("关闭");
        close.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                finish();
            }
        });
        LinearLayout.LayoutParams closeLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, mUi.dp(44));
        closeLp.bottomMargin = mUi.dp(8);
        nav.addView(close, closeLp);

        mVersionBadge = mUi.mutedText("CarDeck " + versionName(), 12);
        mVersionBadge.setGravity(Gravity.CENTER);
        mVersionBadge.setPadding(mUi.dp(4), mUi.dp(2), mUi.dp(4), mUi.dp(2));
        nav.addView(mVersionBadge, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        return nav;
    }

    private void selectTab(int index) {
        if (index < 0 || index >= TAB_TITLES.length) return;
        mCurrentTab = index;

        for (int i = 0; i < mTabPanels.length; i++) {
            mTabPanels[i].setVisibility(i == index ? View.VISIBLE : View.GONE);
        }
        updateNavStyles();

        mCarPlayTab.setActive(index == TAB_CARPLAY);
        if (index == TAB_DESKTOP) {
            mDesktopTab.refresh();
        } else if (index == TAB_APPS) {
            mAppsTab.reloadAndRender();
        } else if (index == TAB_ABOUT) {
            mAboutTab.refresh();
        }
    }

    private void updateNavStyles() {
        CarDeckTheme.Palette p = mUi.palette;
        for (int i = 0; i < mNavItems.length; i++) {
            TextView tv = mNavItems[i];
            if (tv == null) continue;
            boolean selected = (i == mCurrentTab);
            if (selected) {
                tv.setTextColor(Color.WHITE);
                tv.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
                tv.setBackgroundDrawable(GlassSurface.forGlassButtonSelector(p, true, 999f));
            } else {
                tv.setTextColor(p.textPrimary);
                tv.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.NORMAL));
                tv.setBackgroundDrawable(null);
            }
        }
    }

    private void refreshThemeUi() {
        CarDeckTheme.Palette p = CarDeckTheme.current(this);
        mUi.applyTheme(p);
        if (mWallpaper != null) {
            mWallpaper.applyTheme(p);
        }
        updateNavStyles();
        mDesktopTab.refresh();
        mAppsTab.refreshTheme();
        mCarPlayTab.refresh();
        mAboutTab.refresh();
    }

    // ------------------------------------------------------------------ Host callbacks

    @Override
    public void onThemeOrAppearanceChanged() {
        refreshThemeUi();
    }

    @Override
    public void launchLocalBgPicker() {
        Intent intent = new Intent(this, LocalImagePicker.class);
        intent.putExtra(LocalImagePicker.EXTRA_TITLE, "选择桌面背景图片");
        startActivityForResult(intent, REQ_PICK_BG);
    }

    @Override
    public void launchLocalIconPicker(String pkg, String label) {
        mPendingIconPkg = pkg;
        Intent intent = new Intent(this, LocalImagePicker.class);
        intent.putExtra(LocalImagePicker.EXTRA_TITLE, "为「" + label + "」选择自定义图标");
        startActivityForResult(intent, REQ_PICK_ICON);
    }

    @Override
    public void onAllSettingsReset() {
        mUi.syncAllToggles();
        refreshThemeUi();
        mAppsTab.reloadAndRender();
        mCarPlayTab.refresh();
        mAboutTab.refresh();
    }

    private String versionName() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Throwable t) {
            return "-";
        }
    }
}
