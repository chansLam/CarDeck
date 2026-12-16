package com.android.systemui.softsettings;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.android.systemui.BuildConfig;
import com.android.systemui.CarDeckActions;
import com.android.systemui.Diag;
import com.android.systemui.net.Net;
import com.android.systemui.ui.CarDeckSettings;
import com.android.systemui.ui.CarDeckTheme;
import com.android.systemui.ui.HomeMetrics;

import java.io.File;
import java.util.List;

/**
 * Tab 0 — 「桌面」: borderless Liquid Glass single-screen layout:
 * <pre>
 *   Top row    (~370 px): [ Col 1 (4 settings) | Col 2 (4 settings) ] | [ Real Swipeable 16:6 Preview ]
 *   ---------------------------------------------------------------------------------------------------
 *   Bottom row (~304 px): [ Full-Width 背景设置 (主题选择 + 来源 + 分类/搜索 + 横向壁纸画廊)                ]
 * </pre>
 */
final class DesktopTabController {

    private static final String TAG = "CarDeck.DesktopPrefs";

    /** Theme dropdown labels: index 0 = follow factory driving mode, 1..3 = manual themes. */
    private static final String[] THEME_DROPDOWN_LABELS = {
            "跟随驾驶模式",
            CarDeckTheme.THEME_NAMES[0],
            CarDeckTheme.THEME_NAMES[1],
            CarDeckTheme.THEME_NAMES[2],
    };

    /** Display order: 日间 / 夜间 / 环境光 (maps to MODE_DAY / MODE_NIGHT / MODE_AUTO). */
    private static final String[] MODE_ORDER_KEYS = {
            CarDeckTheme.MODE_DAY, CarDeckTheme.MODE_NIGHT, CarDeckTheme.MODE_AUTO
    };
    private static final String[] MODE_ORDER_LABELS = {
            "日间", "夜间", CarDeckTheme.MODE_NAMES[0]
    };

    private static final String[] BG_SOURCE_KEYS = {
            CarDeckSettings.BG_DEFAULT, CarDeckSettings.BG_LOCAL, CarDeckSettings.BG_ONLINE
    };
    private static final String[] BG_SOURCE_LABELS = {"默认", "本地", "在线"};

    private static final String[] ONLINE_MODE_KEYS = {
            CarDeckSettings.ONLINE_RECOMMEND, CarDeckSettings.ONLINE_DAILY, CarDeckSettings.ONLINE_SEARCH
    };
    private static final String[] ONLINE_MODE_LABELS = {"推荐", "每日", "搜索"};

    interface Host {
        void onThemeOrAppearanceChanged();
        void launchLocalBgPicker();
    }

    private final Activity mActivity;
    private final SettingsUiKit mUi;
    private final Host mHost;

    private SettingsUiKit.DropdownTrigger mThemeDropdown;
    private SettingsUiKit.DropdownTrigger mModeDropdown;
    private SettingsUiKit.DropdownTrigger mBgThemeDropdown;
    private SettingsUiKit.GlassSlider mIconSizeSlider;
    private TextView mIconSizeValue;
    private SettingsUiKit.GlassSlider mRowsSlider;
    private TextView mRowsValue;
    private SettingsUiKit.GlassSlider mColsSlider;
    private TextView mColsValue;
    private final TextView[] mBgSourceChips = new TextView[BG_SOURCE_KEYS.length];
    private final TextView[] mOnlineModeChips = new TextView[ONLINE_MODE_KEYS.length];
    private final TextView[] mCategoryChips = new TextView[OnlineGallery.CATEGORY_LABELS.length];
    private int mSelectedCategoryIndex = 0;

    /** Which theme's background is currently being edited (follows active theme until user overrides). */
    private int mBgTargetThemeId;
    private boolean mBgTargetPinnedByUser;
    private String mLoadedOnlineKey = "";

    private LinearLayout mDefaultBgRow;
    private View mDefaultSwatch;
    private TextView mDefaultTitleText;
    private TextView mDefaultHintText;

    private LinearLayout mLocalPanel;
    private ImageView mLocalThumb;
    private TextView mLocalPathText;
    private Bitmap mLocalThumbBitmap;
    private String mLocalThumbPath = "";
    private int mLocalThumbSeq;
    private final android.util.SparseArray<Object> mWallpaperRequests = new android.util.SparseArray<>();

    private LinearLayout mOnlineControlsRow;
    private HorizontalScrollView mCategoryScroll;
    private LinearLayout mSearchBar;
    private EditText mSearchInput;
    private TextView mOnlineStatus;
    private HorizontalScrollView mOnlineGalleryScroll;
    private LinearLayout mOnlineRowSingle;
    private String mPendingOnlineKey = "";
    private int mOnlineRequestSeq;

    private DesktopPreviewView mPreview;
    private TextView mPreviewCaption;
    /** Container and current instance of the media-source row, so installs refresh it in place. */
    private LinearLayout mMediaAppCol;
    private View mMediaAppRow;
    private android.content.BroadcastReceiver mPkgReceiver;
    private int mLastPreviewIconSize = HomeMetrics.ICON_SIZE;
    private int mLastPreviewRows = HomeMetrics.ROWS;
    private int mLastPreviewCols = HomeMetrics.COLUMNS;

    DesktopTabController(Activity activity, SettingsUiKit ui, Host host) {
        mActivity = activity;
        mUi = ui;
        mHost = host;
        Net.init(activity);
        OnlineGallery.init(activity);
    }

    /**
     * Borderless single-screen layout (~1720x688 px):
     * <ul>
     *   <li>Top row (~368 px): 2 compact setting columns + real swipeable 16:6 desktop preview;</li>
     *   <li>Bottom row (~304 px): full-width background settings & horizontal wallpaper gallery.</li>
     * </ul>
     */
    View buildView() {
        LinearLayout root = new LinearLayout(mActivity);
        root.setOrientation(LinearLayout.VERTICAL);

        // Top row: two columns of settings + live preview on the same horizontal row
        LinearLayout topRow = new LinearLayout(mActivity);
        topRow.setOrientation(LinearLayout.HORIZONTAL);

        topRow.addView(buildSettingsTwoColumns(), new LinearLayout.LayoutParams(
                mUi.dp(748), ViewGroup.LayoutParams.MATCH_PARENT));

        View vDiv = mUi.divider();
        LinearLayout.LayoutParams vDivLp = new LinearLayout.LayoutParams(
                mUi.dp(1), ViewGroup.LayoutParams.MATCH_PARENT);
        vDivLp.leftMargin = mUi.dp(16);
        vDivLp.rightMargin = mUi.dp(18);
        vDivLp.topMargin = mUi.dp(4);
        vDivLp.bottomMargin = mUi.dp(4);
        topRow.addView(vDiv, vDivLp);

        topRow.addView(buildPreviewSection(), new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));

        root.addView(topRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, mUi.dp(370)));

        // Horizontal hairline divider separating top settings+preview from full-width background bar
        View hDiv = mUi.divider();
        LinearLayout.LayoutParams hDivLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, mUi.dp(1));
        hDivLp.topMargin = mUi.dp(10);
        hDivLp.bottomMargin = mUi.dp(10);
        root.addView(hDiv, hDivLp);

        // Bottom row: full-width background selection
        root.addView(buildBackgroundSection(), new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        return root;
    }

    /** Two compact columns (4 rows each) separated by a hairline vertical divider. */
    private LinearLayout buildSettingsTwoColumns() {
        LinearLayout pair = new LinearLayout(mActivity);
        pair.setOrientation(LinearLayout.HORIZONTAL);

        // ---- Column 1: 主题 / 模式 / 图标大小 / 行数 ----
        LinearLayout col1 = new LinearLayout(mActivity);
        col1.setOrientation(LinearLayout.VERTICAL);

        SettingsUiKit.DropdownTrigger[] themeOut = new SettingsUiKit.DropdownTrigger[1];
        LinearLayout themeRow = mUi.flatDropdownRow("主题", THEME_DROPDOWN_LABELS, themeOut,
                new SettingsUiKit.OnOptionSelected() {
                    @Override
                    public void onSelected(int index) {
                        if (index == 0) {
                            CarDeckTheme.setFollowFactoryTheme(mActivity, true);
                            mBgTargetPinnedByUser = false;
                            mBgTargetThemeId = CarDeckTheme.getThemeId(mActivity);
                        } else {
                            int tid = CarDeckTheme.normalizeThemeId(index - 1);
                            mBgTargetPinnedByUser = false;
                            mBgTargetThemeId = tid;
                            CarDeckTheme.setThemeId(mActivity, tid);
                        }
                        mHost.onThemeOrAppearanceChanged();
                        if (CarDeckSettings.BG_ONLINE.equals(
                                CarDeckSettings.getBgSource(mActivity, resolveBgTargetThemeId()))) {
                            fetchOnlineGallery(false);
                        }
                    }
                });
        mThemeDropdown = themeOut[0];
        col1.addView(themeRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        col1.addView(mUi.divider(), new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, mUi.dp(1)));

        SettingsUiKit.DropdownTrigger[] modeOut = new SettingsUiKit.DropdownTrigger[1];
        LinearLayout modeRow = mUi.flatDropdownRow("模式", MODE_ORDER_LABELS, modeOut,
                new SettingsUiKit.OnOptionSelected() {
                    @Override
                    public void onSelected(int index) {
                        if (index < 0 || index >= MODE_ORDER_KEYS.length) return;
                        CarDeckTheme.setThemeMode(mActivity, MODE_ORDER_KEYS[index]);
                        mHost.onThemeOrAppearanceChanged();
                    }
                });
        mModeDropdown = modeOut[0];
        col1.addView(modeRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        col1.addView(mUi.divider(), new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, mUi.dp(1)));

        SettingsUiKit.GlassSlider[] iconOut = new SettingsUiKit.GlassSlider[1];
        TextView[] iconValOut = new TextView[1];
        LinearLayout iconRow = mUi.flatSliderRow(
                "图标大小",
                CarDeckSettings.MIN_ICON_SIZE,
                CarDeckSettings.MAX_ICON_SIZE,
                CarDeckSettings.getIconSize(mActivity),
                iconOut,
                iconValOut,
                new SettingsUiKit.GlassSlider.OnSlideListener() {
                    @Override
                    public void onValueChanged(int value, boolean fromUser) {
                        if (mIconSizeValue != null) {
                            mIconSizeValue.setText(value + "px");
                        }
                        updateLivePreview(value,
                                mRowsSlider != null ? mRowsSlider.getValue() : CarDeckSettings.getGridRows(mActivity),
                                mColsSlider != null ? mColsSlider.getValue() : CarDeckSettings.getGridCols(mActivity));
                    }

                    @Override
                    public void onStopTracking(int value) {
                        CarDeckSettings.putInt(mActivity, CarDeckSettings.KEY_ICON_SIZE, value);
                        HomeMetrics.apply(mActivity);
                        mHost.onThemeOrAppearanceChanged();
                    }
                });
        mIconSizeSlider = iconOut[0];
        mIconSizeValue = iconValOut[0];
        col1.addView(iconRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        col1.addView(mUi.divider(), new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, mUi.dp(1)));

        SettingsUiKit.GlassSlider[] rowsOut = new SettingsUiKit.GlassSlider[1];
        TextView[] rowsValOut = new TextView[1];
        LinearLayout rowsRow = mUi.flatSliderRow(
                "行数",
                2,
                4,
                CarDeckSettings.getGridRows(mActivity),
                rowsOut,
                rowsValOut,
                new SettingsUiKit.GlassSlider.OnSlideListener() {
                    @Override
                    public void onValueChanged(int value, boolean fromUser) {
                        if (mRowsValue != null) {
                            mRowsValue.setText(value + " 行");
                        }
                        updateLivePreview(
                                mIconSizeSlider != null ? mIconSizeSlider.getValue() : CarDeckSettings.getIconSize(mActivity),
                                value,
                                mColsSlider != null ? mColsSlider.getValue() : CarDeckSettings.getGridCols(mActivity));
                    }

                    @Override
                    public void onStopTracking(int value) {
                        CarDeckSettings.putInt(mActivity, CarDeckSettings.KEY_GRID_ROWS, value);
                        HomeMetrics.apply(mActivity);
                        mHost.onThemeOrAppearanceChanged();
                    }
                });
        mRowsSlider = rowsOut[0];
        mRowsValue = rowsValOut[0];
        col1.addView(rowsRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // ---- Column 2: 列数 / 应用名称 / 手势导航 / 左侧悬浮栏 ----
        LinearLayout col2 = new LinearLayout(mActivity);
        col2.setOrientation(LinearLayout.VERTICAL);

        SettingsUiKit.GlassSlider[] colsOut = new SettingsUiKit.GlassSlider[1];
        TextView[] colsValOut = new TextView[1];
        LinearLayout colsRow = mUi.flatSliderRow(
                "列数",
                4,
                6,
                CarDeckSettings.getGridCols(mActivity),
                colsOut,
                colsValOut,
                new SettingsUiKit.GlassSlider.OnSlideListener() {
                    @Override
                    public void onValueChanged(int value, boolean fromUser) {
                        if (mColsValue != null) {
                            mColsValue.setText(value + " 列");
                        }
                        updateLivePreview(
                                mIconSizeSlider != null ? mIconSizeSlider.getValue() : CarDeckSettings.getIconSize(mActivity),
                                mRowsSlider != null ? mRowsSlider.getValue() : CarDeckSettings.getGridRows(mActivity),
                                value);
                    }

                    @Override
                    public void onStopTracking(int value) {
                        CarDeckSettings.putInt(mActivity, CarDeckSettings.KEY_GRID_COLS, value);
                        HomeMetrics.apply(mActivity);
                        mHost.onThemeOrAppearanceChanged();
                    }
                });
        mColsSlider = colsOut[0];
        mColsValue = colsValOut[0];
        col2.addView(colsRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        col2.addView(mUi.divider(), new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, mUi.dp(1)));

        col2.addView(mUi.flatToggleRow(
                "应用名称",
                CarDeckSettings.KEY_DESKTOP_LABELS,
                CarDeckSettings.DEFAULT_LABELS,
                new Runnable() {
                    @Override
                    public void run() {
                        HomeMetrics.apply(mActivity);
                        mHost.onThemeOrAppearanceChanged();
                    }
                }), new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        col2.addView(mUi.divider(), new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, mUi.dp(1)));

        if (BuildConfig.HAS_SYSTEMUI) {
            col2.addView(mUi.flatToggleRow(
                    "手势导航",
                    CarDeckSettings.KEY_GESTURE_NAV,
                    1,
                    null), new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
            col2.addView(mUi.divider(), new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, mUi.dp(1)));
        }

        col2.addView(mUi.flatToggleRow(
                "左侧悬浮栏",
                CarDeckSettings.KEY_NAV_RAIL,
                1,
                new Runnable() {
                    @Override
                    public void run() {
                        boolean enabled = CarDeckSettings.getInt(mActivity, CarDeckSettings.KEY_NAV_RAIL, 1) != 0;
                        try {
                            Intent intent = new Intent(CarDeckActions.ACTION_RAIL_CHANGED);
                            intent.setPackage(mActivity.getPackageName());
                            intent.putExtra(CarDeckActions.EXTRA_RAIL_ENABLED, enabled);
                            mActivity.sendBroadcast(intent);
                        } catch (Throwable ignored) {
                        }
                        mHost.onThemeOrAppearanceChanged();
                    }
                }), new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        col2.addView(mUi.divider(), new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, mUi.dp(1)));

        col2.addView(mUi.flatToggleRow(
                "底部指示条",
                CarDeckSettings.KEY_PAGE_INDICATOR,
                CarDeckSettings.DEFAULT_PAGE_INDICATOR,
                new Runnable() {
                    @Override
                    public void run() {
                        mHost.onThemeOrAppearanceChanged();
                    }
                }), new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        col2.addView(mUi.divider(), new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, mUi.dp(1)));

        col2.addView(buildNavSourceRow(), new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        col2.addView(mUi.divider(), new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, mUi.dp(1)));

        View mediaAppRow = buildMediaAppRow();
        mMediaAppCol = col2;
        mMediaAppRow = mediaAppRow;
        if (mediaAppRow != null) {
            col2.addView(mediaAppRow, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        }
        watchPackageChanges();

        pair.addView(col1, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));

        View midDiv = mUi.divider();
        LinearLayout.LayoutParams midLp = new LinearLayout.LayoutParams(
                mUi.dp(1), ViewGroup.LayoutParams.MATCH_PARENT);
        midLp.leftMargin = mUi.dp(14);
        midLp.rightMargin = mUi.dp(14);
        midLp.topMargin = mUi.dp(4);
        midLp.bottomMargin = mUi.dp(4);
        pair.addView(midDiv, midLp);

        pair.addView(col2, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));
        return pair;
    }

    /**
     * Media card source picker. Options are the installed players that expose a media-button
     * receiver or an audio view (酷我 / 酷狗 car builds do), plus "跟随系统" for the factory
     * WT / Bluetooth / radio arbitration.
     */
    private static String describeMediaApps(List<com.android.systemui.media.MusicApps.App> apps) {
        StringBuilder sb = new StringBuilder();
        for (com.android.systemui.media.MusicApps.App app : apps) {
            if (sb.length() > 0) {
                sb.append(',');
            }
            sb.append(app.pkg).append('=').append(app.label);
        }
        return sb.toString();
    }

    /**
     * Rebuilds the source picker in place: a player installed (or removed) while the page is open
     * should appear (or disappear) without closing the settings tab.
     */
    private void refreshMediaAppRow() {
        if (mMediaAppCol == null || mMediaAppRow == null) {
            return;
        }
        int index = mMediaAppCol.indexOfChild(mMediaAppRow);
        if (index < 0) {
            return;
        }
        LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) mMediaAppRow.getLayoutParams();
        mMediaAppCol.removeView(mMediaAppRow);
        View fresh = buildMediaAppRow();
        mMediaAppRow = fresh;
        if (fresh != null) {
            mMediaAppCol.addView(fresh, index, lp);
        }
    }

    /** Watches installs/removals while this tab is alive so the candidate list stays truthful. */
    private void watchPackageChanges() {
        if (mPkgReceiver != null) {
            return;
        }
        mPkgReceiver = new android.content.BroadcastReceiver() {
            @Override
            public void onReceive(android.content.Context context, Intent intent) {
                if (intent == null || mActivity.isFinishing() || mActivity.isDestroyed()) {
                    return;
                }
                String pkg = intent.getData() == null
                        ? null : intent.getData().getSchemeSpecificPart();
                if (pkg != null && pkg.equals(mActivity.getPackageName())) {
                    return;     // our own update, not a new player
                }
                final View decor = mActivity.getWindow() == null
                        ? null : mActivity.getWindow().getDecorView();
                if (decor == null) {
                    return;
                }
                decor.post(new Runnable() {
                    @Override
                    public void run() {
                        refreshMediaAppRow();
                    }
                });
            }
        };
        android.content.IntentFilter filter = new android.content.IntentFilter();
        filter.addAction(Intent.ACTION_PACKAGE_ADDED);
        filter.addAction(Intent.ACTION_PACKAGE_REMOVED);
        filter.addAction(Intent.ACTION_PACKAGE_CHANGED);
        filter.addAction(Intent.ACTION_PACKAGE_REPLACED);
        filter.addDataScheme("package");
        try {
            mActivity.registerReceiver(mPkgReceiver, filter);
        } catch (Throwable t) {
            Log.w(TAG, "cannot watch package changes: " + t);
            mPkgReceiver = null;
        }
    }

    private static final String[] NAV_SOURCE_LABELS = {
            "高德", "腾讯"};

    /**
     * 导航卡数据源，只让用户选“用哪家导航”。路线由 NavSource 自己决定：该家跨屏服务在就用跨屏
     * （实时画面），不在才退它自己的卡片；选高德但车机没装高德时自动改用腾讯。
     * 写 {@code cardeck_nav_provider}（amap / tencent），同时把 {@code cardeck_nav_source} 置 auto，
     * 清掉以前遗留的 surface / widget / surface_tencent 值。
     */
    private View buildNavSourceRow() {
        String provider = CarDeckSettings.getNavProvider(mActivity);
        int selected = CarDeckSettings.NAV_PROVIDER_TENCENT.equals(provider) ? 1 : 0;
        SettingsUiKit.DropdownTrigger[] trigger = new SettingsUiKit.DropdownTrigger[1];
        LinearLayout row = mUi.flatDropdownRow("导航卡", NAV_SOURCE_LABELS, trigger,
                new SettingsUiKit.OnOptionSelected() {
                    @Override
                    public void onSelected(int index) {
                        String newProvider = index == 1
                                ? CarDeckSettings.NAV_PROVIDER_TENCENT
                                : CarDeckSettings.NAV_PROVIDER_AMAP;
                        CarDeckSettings.putString(mActivity, CarDeckSettings.KEY_NAV_SOURCE, "auto");
                        CarDeckSettings.putString(mActivity, CarDeckSettings.KEY_NAV_PROVIDER, newProvider);
                        try {
                            Intent intent = new Intent(CarDeckActions.ACTION_NAV_SOURCE_CHANGED);
                            intent.setPackage(mActivity.getPackageName());
                            mActivity.sendBroadcast(intent);
                        } catch (Throwable ignored) {
                        }
                        com.android.systemui.Diag.data(mActivity, TAG + ".navSource",
                                "source=auto provider=" + newProvider);
                    }
                });
        if (trigger[0] != null) {
            trigger[0].setValue(NAV_SOURCE_LABELS[selected], selected);
        }
        return row;
    }

    private View buildMediaAppRow() {
        List<com.android.systemui.media.MusicApps.App> apps =
                com.android.systemui.media.MusicApps.installed(mActivity);
        Diag.data(mActivity, TAG + ".mediaApp", "candidates=" + describeMediaApps(apps));
        if (apps.isEmpty()) {
            LinearLayout empty = new LinearLayout(mActivity);
            empty.setGravity(Gravity.CENTER_VERTICAL);
            empty.setOrientation(LinearLayout.HORIZONTAL);
            TextView title = mUi.primaryText("媒体卡音乐", 16);
            empty.addView(title, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            TextView hint = mUi.secondaryText("装好音乐应用后会自动出现在这里", 13);
            LinearLayout.LayoutParams hintLp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            hintLp.leftMargin = mUi.dp(12);
            empty.addView(hint, hintLp);
            return empty;
        }
        String current = CarDeckSettings.getMediaApp(mActivity);
        final String[] labels = new String[apps.size() + 1];
        labels[0] = "跟随系统";
        int selected = 0;
        for (int i = 0; i < apps.size(); i++) {
            labels[i + 1] = apps.get(i).label;
            if (apps.get(i).pkg.equals(current)) {
                selected = i + 1;
            }
        }
        final List<com.android.systemui.media.MusicApps.App> options = apps;
        SettingsUiKit.DropdownTrigger[] trigger = new SettingsUiKit.DropdownTrigger[1];
        LinearLayout row = mUi.flatDropdownRow("媒体卡音乐", labels, trigger,
                new SettingsUiKit.OnOptionSelected() {
                    @Override
                    public void onSelected(int index) {
                        String pkg = index <= 0 ? "" : options.get(index - 1).pkg;
                        CarDeckSettings.putString(mActivity, CarDeckSettings.KEY_MEDIA_APP, pkg);
                        try {
                            Intent intent = new Intent(CarDeckActions.ACTION_MEDIA_APP_CHANGED);
                            intent.setPackage(mActivity.getPackageName());
                            intent.putExtra(CarDeckActions.EXTRA_MEDIA_APP, pkg);
                            mActivity.sendBroadcast(intent);
                        } catch (Throwable ignored) {
                        }
                        mHost.onThemeOrAppearanceChanged();
                    }
                });
        if (trigger[0] != null) {
            trigger[0].setValue(labels[selected], selected);
        }
        return row;
    }

    private LinearLayout buildPreviewSection() {
        LinearLayout section = new LinearLayout(mActivity);
        section.setOrientation(LinearLayout.VERTICAL);

        LinearLayout head = new LinearLayout(mActivity);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.addView(mUi.primaryText("实时预览", 16), new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        mPreviewCaption = mUi.secondaryText("", 13);
        mPreviewCaption.setSingleLine(true);
        mPreviewCaption.setEllipsize(TextUtils.TruncateAt.END);
        mPreviewCaption.setGravity(Gravity.RIGHT | Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams capLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        capLp.leftMargin = mUi.dp(12);
        head.addView(mPreviewCaption, capLp);
        section.addView(head, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout previewWrap = new LinearLayout(mActivity);
        previewWrap.setOrientation(LinearLayout.VERTICAL);
        previewWrap.setGravity(Gravity.CENTER);

        mPreview = new DesktopPreviewView(mActivity);
        mPreview.setPageListener(new DesktopPreviewView.PageListener() {
            @Override
            public void onPageInfoChanged(int currentPage, int totalPages) {
                updatePreviewCaption(mLastPreviewIconSize, mLastPreviewRows, mLastPreviewCols);
            }
        });
        LinearLayout.LayoutParams prevLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        previewWrap.addView(mPreview, prevLp);

        LinearLayout.LayoutParams wrapLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        wrapLp.topMargin = mUi.dp(6);
        section.addView(previewWrap, wrapLp);
        return section;
    }

    /** Full-width bottom background settings with target-theme selector + S311 online categories. */
    private LinearLayout buildBackgroundSection() {
        LinearLayout section = new LinearLayout(mActivity);
        section.setOrientation(LinearLayout.VERTICAL);

        // Header line: "背景设置" + [目标主题下拉] + [默认][本地][在线] + [推荐][每日][搜索] + [分类/搜索栏]
        LinearLayout topBar = new LinearLayout(mActivity);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);

        TextView title = mUi.primaryText("背景设置", 17);
        topBar.addView(title, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        mBgThemeDropdown = mUi.compactDropdown(CarDeckTheme.THEME_NAMES,
                new SettingsUiKit.OnOptionSelected() {
                    @Override
                    public void onSelected(int themeId) {
                        int active = CarDeckTheme.getThemeId(mActivity);
                        mBgTargetThemeId = CarDeckTheme.normalizeThemeId(themeId);
                        mBgTargetPinnedByUser = (mBgTargetThemeId != active);
                        refresh();
                        if (CarDeckSettings.BG_ONLINE.equals(
                                CarDeckSettings.getBgSource(mActivity, mBgTargetThemeId))) {
                            fetchOnlineGallery(false);
                        }
                    }
                });
        LinearLayout.LayoutParams bgThemeLp = new LinearLayout.LayoutParams(mUi.dp(116), mUi.dp(36));
        bgThemeLp.leftMargin = mUi.dp(14);
        topBar.addView(mBgThemeDropdown.container, bgThemeLp);

        LinearLayout bgSourceGroup = new LinearLayout(mActivity);
        bgSourceGroup.setOrientation(LinearLayout.HORIZONTAL);
        for (int i = 0; i < BG_SOURCE_KEYS.length; i++) {
            final String source = BG_SOURCE_KEYS[i];
            TextView c = mUi.chip(BG_SOURCE_LABELS[i], false);
            c.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, 14);
            c.setPadding(mUi.dp(12), 0, mUi.dp(12), 0);
            c.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    int tid = resolveBgTargetThemeId();
                    if (!CarDeckSettings.BG_ONLINE.equals(source)) mWallpaperRequests.remove(tid);
                    CarDeckSettings.putString(mActivity, CarDeckSettings.bgSourceKey(tid), source);
                    mHost.onThemeOrAppearanceChanged();
                    if (CarDeckSettings.BG_ONLINE.equals(source)) {
                        fetchOnlineGallery(false);
                    }
                }
            });
            mBgSourceChips[i] = c;
            LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, mUi.dp(34));
            if (i > 0) cLp.leftMargin = mUi.dp(6);
            bgSourceGroup.addView(c, cLp);
        }
        LinearLayout.LayoutParams grpLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        grpLp.leftMargin = mUi.dp(14);
        topBar.addView(bgSourceGroup, grpLp);

        // Online sub-modes + quick category chips / search box on the same wide header bar
        mOnlineControlsRow = buildOnlineTopControls();
        LinearLayout.LayoutParams onlineTopLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        onlineTopLp.leftMargin = mUi.dp(16);
        topBar.addView(mOnlineControlsRow, onlineTopLp);

        section.addView(topBar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // Body area below header (spans the full 1720px width!)
        LinearLayout body = new LinearLayout(mActivity);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setGravity(Gravity.CENTER_VERTICAL);

        // 1) Default procedural wallpaper info + swatch
        mDefaultBgRow = buildDefaultBgRow();
        body.addView(mDefaultBgRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 2) Local image picker row
        mLocalPanel = buildLocalBgPanel();
        body.addView(mLocalPanel, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 3) Online status / full-width horizontal wallpaper strip
        mOnlineStatus = mUi.secondaryText("正在准备在线壁纸…", 15);
        mOnlineStatus.setGravity(Gravity.CENTER_VERTICAL);
        mOnlineStatus.setPadding(mUi.dp(4), mUi.dp(12), mUi.dp(4), mUi.dp(12));
        mOnlineStatus.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                fetchOnlineGallery(true);
            }
        });
        mOnlineStatus.setVisibility(View.GONE);
        body.addView(mOnlineStatus, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        mOnlineGalleryScroll = new HorizontalScrollView(mActivity);
        mOnlineGalleryScroll.setHorizontalScrollBarEnabled(false);
        mOnlineRowSingle = new LinearLayout(mActivity);
        mOnlineRowSingle.setOrientation(LinearLayout.HORIZONTAL);
        mOnlineRowSingle.setGravity(Gravity.CENTER_VERTICAL);
        mOnlineGalleryScroll.addView(mOnlineRowSingle, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT));
        mOnlineGalleryScroll.setVisibility(View.GONE);
        body.addView(mOnlineGalleryScroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, mUi.dp(208)));

        LinearLayout.LayoutParams bodyLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        bodyLp.topMargin = mUi.dp(10);
        section.addView(body, bodyLp);
        return section;
    }

    private LinearLayout buildDefaultBgRow() {
        LinearLayout row = new LinearLayout(mActivity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, mUi.dp(8), 0, mUi.dp(8));

        mDefaultSwatch = new View(mActivity);
        row.addView(mDefaultSwatch, new LinearLayout.LayoutParams(mUi.dp(320), mUi.dp(130)));

        LinearLayout info = new LinearLayout(mActivity);
        info.setOrientation(LinearLayout.VERTICAL);
        mDefaultTitleText = mUi.primaryText("", 18);
        info.addView(mDefaultTitleText);
        mDefaultHintText = mUi.secondaryText("使用当前主题自带的流光渐变背景，随日间 / 夜间模式自动切换光影", 14);
        mDefaultHintText.setPadding(0, mUi.dp(8), 0, 0);
        info.addView(mDefaultHintText);
        LinearLayout.LayoutParams infoLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        infoLp.leftMargin = mUi.dp(24);
        row.addView(info, infoLp);
        return row;
    }

    private LinearLayout buildLocalBgPanel() {
        LinearLayout panel = new LinearLayout(mActivity);
        panel.setOrientation(LinearLayout.HORIZONTAL);
        panel.setGravity(Gravity.CENTER_VERTICAL);
        panel.setPadding(0, mUi.dp(8), 0, mUi.dp(8));

        mLocalThumb = new ImageView(mActivity);
        mLocalThumb.setScaleType(ImageView.ScaleType.CENTER_CROP);
        GradientDrawable ph = new GradientDrawable();
        ph.setColor(0x22FFFFFF);
        ph.setCornerRadius(14);
        mLocalThumb.setBackgroundDrawable(ph);
        panel.addView(mLocalThumb, new LinearLayout.LayoutParams(mUi.dp(280), mUi.dp(130)));

        mLocalPathText = mUi.secondaryText("尚未选择本地图片", 15);
        mLocalPathText.setSingleLine(true);
        mLocalPathText.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        LinearLayout.LayoutParams pathLp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        pathLp.leftMargin = mUi.dp(20);
        pathLp.rightMargin = mUi.dp(20);
        panel.addView(mLocalPathText, pathLp);

        TextView pick = mUi.actionChip("选择本地图片");
        pick.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, 15);
        pick.setPadding(mUi.dp(22), 0, mUi.dp(22), 0);
        pick.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                mHost.launchLocalBgPicker();
            }
        });
        panel.addView(pick, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, mUi.dp(40)));
        return panel;
    }

    private LinearLayout buildOnlineTopControls() {
        LinearLayout row = new LinearLayout(mActivity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);

        for (int i = 0; i < ONLINE_MODE_KEYS.length; i++) {
            final String mode = ONLINE_MODE_KEYS[i];
            TextView c = mUi.chip(ONLINE_MODE_LABELS[i], false);
            c.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, 13);
            c.setPadding(mUi.dp(10), 0, mUi.dp(10), 0);
            c.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    int tid = resolveBgTargetThemeId();
                    CarDeckSettings.putString(mActivity, CarDeckSettings.bgOnlineModeKey(tid), mode);
                    refresh();
                }
            });
            mOnlineModeChips[i] = c;
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(mUi.dp(62), mUi.dp(32));
            if (i > 0) lp.leftMargin = mUi.dp(6);
            row.addView(c, lp);
        }

        // S311 quick category pills (visible in 推荐 mode)
        mCategoryScroll = new HorizontalScrollView(mActivity);
        mCategoryScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout catStrip = new LinearLayout(mActivity);
        catStrip.setOrientation(LinearLayout.HORIZONTAL);
        catStrip.setGravity(Gravity.CENTER_VERTICAL);
        for (int i = 0; i < OnlineGallery.CATEGORY_LABELS.length; i++) {
            final int catIdx = i;
            TextView chip = mUi.chip(OnlineGallery.CATEGORY_LABELS[i], false);
            chip.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, 13);
            chip.setPadding(mUi.dp(12), 0, mUi.dp(12), 0);
            chip.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    mSelectedCategoryIndex = catIdx;
                    styleCategoryChips(mUi.palette);
                    fetchOnlineGallery(true);
                }
            });
            mCategoryChips[i] = chip;
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, mUi.dp(32));
            if (i > 0) lp.leftMargin = mUi.dp(6);
            catStrip.addView(chip, lp);
        }
        mCategoryScroll.addView(catStrip, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams catLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        catLp.leftMargin = mUi.dp(14);
        row.addView(mCategoryScroll, catLp);

        // Search input + button (visible in 搜索 mode)
        mSearchBar = new LinearLayout(mActivity);
        mSearchBar.setOrientation(LinearLayout.HORIZONTAL);
        mSearchBar.setGravity(Gravity.CENTER_VERTICAL);
        mSearchInput = mUi.input("输入关键词：风景 / 汽车 / 夜景 / cyberpunk…");
        mSearchInput.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, 14);
        mSearchInput.setPadding(mUi.dp(14), mUi.dp(4), mUi.dp(14), mUi.dp(4));
        mSearchBar.addView(mSearchInput, new LinearLayout.LayoutParams(0, mUi.dp(34), 1f));

        TextView searchBtn = mUi.actionChip("搜图");
        searchBtn.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, 13);
        searchBtn.setPadding(mUi.dp(16), 0, mUi.dp(16), 0);
        searchBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                fetchOnlineGallery(true);
            }
        });
        LinearLayout.LayoutParams sbLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, mUi.dp(34));
        sbLp.leftMargin = mUi.dp(8);
        mSearchBar.addView(searchBtn, sbLp);

        LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        barLp.leftMargin = mUi.dp(14);
        row.addView(mSearchBar, barLp);
        return row;
    }

    private void styleCategoryChips(CarDeckTheme.Palette p) {
        for (int i = 0; i < mCategoryChips.length; i++) {
            if (mCategoryChips[i] != null) {
                mUi.styleSelectableChip(mCategoryChips[i], i == mSelectedCategoryIndex, p);
            }
        }
    }

    private int resolveBgTargetThemeId() {
        if (!mBgTargetPinnedByUser) {
            mBgTargetThemeId = CarDeckTheme.getThemeId(mActivity);
        }
        return CarDeckTheme.normalizeThemeId(mBgTargetThemeId);
    }

    private void updateLivePreview(int iconSize, int rows, int cols) {
        mLastPreviewIconSize = iconSize;
        mLastPreviewRows = rows;
        mLastPreviewCols = cols;
        if (mPreview == null) return;
        int previewThemeId = resolveBgTargetThemeId();
        CarDeckTheme.Palette previewPalette = CarDeckTheme.palette(previewThemeId, mUi.palette.night);
        String bgSource = CarDeckSettings.getBgSource(mActivity, previewThemeId);
        String effectivePath = CarDeckSettings.getEffectiveBgPath(mActivity, previewThemeId);
        boolean labels = CarDeckSettings.showDesktopLabels(mActivity);
        boolean railOn = CarDeckSettings.getInt(mActivity, CarDeckSettings.KEY_NAV_RAIL, 1) != 0;
        mPreview.update(previewPalette, bgSource, effectivePath, rows, cols, iconSize, labels, railOn);
        updatePreviewCaption(iconSize, rows, cols);
    }

    private void updatePreviewCaption(int iconSize, int rows, int cols) {
        if (mPreviewCaption == null) return;
        int activeThemeId = CarDeckTheme.getThemeId(mActivity);
        int previewThemeId = resolveBgTargetThemeId();
        boolean followFactory = CarDeckTheme.isFollowFactoryTheme(mActivity);
        String mode = CarDeckTheme.getThemeMode(mActivity);
        String themeTag;
        if (previewThemeId == activeThemeId) {
            themeTag = CarDeckTheme.themeDisplayName(previewThemeId)
                    + (followFactory ? "(跟随驾驶模式)" : "");
        } else {
            themeTag = CarDeckTheme.themeDisplayName(previewThemeId) + "背景";
        }
        String pageStr = "";
        if (mPreview != null) {
            int cur = mPreview.getCurrentPage() + 1;
            int total = Math.max(2, mPreview.getPageCount());
            String hint = cur == 1 ? " · 可滑动/点击切换" : "";
            pageStr = " · 第 " + cur + "/" + total + " 页" + hint;
        }
        mPreviewCaption.setText(themeTag
                + " · " + CarDeckTheme.modeDisplayName(mode)
                + " · " + cols + "×" + rows
                + " · " + iconSize + "px"
                + pageStr);
    }

    void onLocalBgPicked(String path) {
        if (TextUtils.isEmpty(path)) return;
        int tid = resolveBgTargetThemeId();
        mWallpaperRequests.remove(tid);
        CarDeckSettings.putString(mActivity, CarDeckSettings.bgImageKey(tid), path);
        CarDeckSettings.putString(mActivity, CarDeckSettings.bgSourceKey(tid), CarDeckSettings.BG_LOCAL);
        mHost.onThemeOrAppearanceChanged();
        mUi.toast("已为「" + CarDeckTheme.themeDisplayName(tid) + "」应用本地背景");
    }

    void refresh() {
        CarDeckTheme.Palette p = mUi.palette;
        int activeThemeId = CarDeckTheme.getThemeId(mActivity);
        boolean followFactory = CarDeckTheme.isFollowFactoryTheme(mActivity);
        int bgThemeId = resolveBgTargetThemeId();
        String mode = CarDeckTheme.getThemeMode(mActivity);
        String bgSource = CarDeckSettings.getBgSource(mActivity, bgThemeId);
        String onlineMode = CarDeckSettings.getBgOnlineMode(mActivity, bgThemeId);
        int iconSize = CarDeckSettings.getIconSize(mActivity);
        int rows = CarDeckSettings.getGridRows(mActivity);
        int cols = CarDeckSettings.getGridCols(mActivity);

        if (mThemeDropdown != null) {
            if (followFactory) {
                mThemeDropdown.setValue(
                        "跟随(" + CarDeckTheme.themeDisplayName(activeThemeId) + ")", 0);
            } else {
                int idx = Math.max(0, Math.min(CarDeckTheme.THEME_NAMES.length - 1, activeThemeId));
                mThemeDropdown.setValue(CarDeckTheme.THEME_NAMES[idx], idx + 1);
            }
        }
        if (mModeDropdown != null) {
            int modeIdx = 2;
            for (int i = 0; i < MODE_ORDER_KEYS.length; i++) {
                if (MODE_ORDER_KEYS[i].equals(mode)) {
                    modeIdx = i;
                    break;
                }
            }
            mModeDropdown.setValue(MODE_ORDER_LABELS[modeIdx], modeIdx);
        }
        if (mBgThemeDropdown != null) {
            int idx = Math.max(0, Math.min(CarDeckTheme.THEME_NAMES.length - 1, bgThemeId));
            mBgThemeDropdown.setValue(CarDeckTheme.THEME_NAMES[idx], idx);
        }
        for (int i = 0; i < mBgSourceChips.length; i++) {
            mUi.styleSelectableChip(mBgSourceChips[i], BG_SOURCE_KEYS[i].equals(bgSource), p);
        }
        for (int i = 0; i < mOnlineModeChips.length; i++) {
            mUi.styleSelectableChip(mOnlineModeChips[i], ONLINE_MODE_KEYS[i].equals(onlineMode), p);
        }
        styleCategoryChips(p);

        if (mIconSizeSlider != null) {
            mIconSizeSlider.setValue(iconSize);
        }
        if (mIconSizeValue != null) {
            mIconSizeValue.setText(iconSize + "px");
        }
        if (mRowsSlider != null) {
            mRowsSlider.setValue(rows);
        }
        if (mRowsValue != null) {
            mRowsValue.setText(rows + " 行");
        }
        if (mColsSlider != null) {
            mColsSlider.setValue(cols);
        }
        if (mColsValue != null) {
            mColsValue.setText(cols + " 列");
        }

        boolean isDefault = CarDeckSettings.BG_DEFAULT.equals(bgSource);
        boolean isLocal = CarDeckSettings.BG_LOCAL.equals(bgSource);
        boolean isOnline = CarDeckSettings.BG_ONLINE.equals(bgSource);

        mDefaultBgRow.setVisibility(isDefault ? View.VISIBLE : View.GONE);
        if (isDefault) {
            CarDeckTheme.Palette targetPal = CarDeckTheme.palette(bgThemeId, p.night);
            mDefaultSwatch.setBackgroundDrawable(
                    new ThemeSwatchDrawable(targetPal.gradient, mUi.dp(14)));
            mDefaultTitleText.setText(CarDeckTheme.themeDisplayName(bgThemeId) + " · 默认主题背景");
        }

        mLocalPanel.setVisibility(isLocal ? View.VISIBLE : View.GONE);
        mOnlineControlsRow.setVisibility(isOnline ? View.VISIBLE : View.GONE);
        mCategoryScroll.setVisibility(isOnline && CarDeckSettings.ONLINE_RECOMMEND.equals(onlineMode)
                ? View.VISIBLE : View.GONE);
        mSearchBar.setVisibility(isOnline && CarDeckSettings.ONLINE_SEARCH.equals(onlineMode)
                ? View.VISIBLE : View.GONE);

        if (isLocal) {
            String localPath = CarDeckSettings.getBgImagePath(mActivity, bgThemeId);
            updateLocalThumb(localPath);
        }

        if (isOnline) {
            boolean hasItems = mOnlineRowSingle.getChildCount() > 0;
            String expectedKey = buildOnlineRequestKey(onlineMode);
            if (!hasItems || !expectedKey.equals(mLoadedOnlineKey)) {
                fetchOnlineGallery(false);
            } else {
                mOnlineGalleryScroll.setVisibility(View.VISIBLE);
                mOnlineStatus.setVisibility(View.GONE);
            }
        } else {
            // Cancel any in-flight online gallery callback so a stale response can never
            // unhide the online strip while Default or Local background mode is active.
            ++mOnlineRequestSeq;
            mPendingOnlineKey = "";
            mOnlineGalleryScroll.setVisibility(View.GONE);
            mOnlineStatus.setVisibility(View.GONE);
        }

        updateLivePreview(iconSize, rows, cols);
    }

    private String resolveActiveOnlineQuery(String onlineMode) {
        if (CarDeckSettings.ONLINE_SEARCH.equals(onlineMode)) {
            return mSearchInput != null ? mSearchInput.getText().toString().trim() : "";
        }
        if (CarDeckSettings.ONLINE_RECOMMEND.equals(onlineMode)) {
            int idx = Math.max(0, Math.min(OnlineGallery.CATEGORY_LABELS.length - 1, mSelectedCategoryIndex));
            return OnlineGallery.CATEGORY_LABELS[idx];
        }
        return "";
    }

    private String buildOnlineRequestKey(String onlineMode) {
        String base = OnlineGallery.normalizeBase(
                CarDeckSettings.getString(mActivity, CarDeckSettings.KEY_ONLINE_BASE));
        return base + "|" + onlineMode + "|" + resolveActiveOnlineQuery(onlineMode);
    }

    private void updateLocalThumb(final String path) {
        if (TextUtils.isEmpty(path)) {
            mLocalThumbSeq++;
            mLocalThumbPath = "";
            recycleLocalThumb();
            mLocalPathText.setText("尚未选择本地图片，点击右侧选择");
            mLocalThumb.setImageBitmap(null);
            return;
        }
        mLocalPathText.setText(path);
        if (path.equals(mLocalThumbPath) && mLocalThumbBitmap != null && !mLocalThumbBitmap.isRecycled()) {
            return;
        }
        final int seq = ++mLocalThumbSeq;
        mLocalThumb.setImageBitmap(null);
        recycleLocalThumb();
        mLocalThumbPath = path;
        com.android.systemui.perf.CarDeckBgPool.execute(new Runnable() {
            @Override
            public void run() {
                File f = new File(path);
                if (!f.isFile() || !f.canRead()) {
                    mActivity.runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            if (seq != mLocalThumbSeq || mActivity.isFinishing()) return;
                            recycleLocalThumb();
                            mLocalThumbPath = "";
                            mLocalPathText.setText("文件不可读：" + path);
                            mLocalThumb.setImageBitmap(null);
                        }
                    });
                    return;
                }
                Bitmap decoded = com.android.systemui.core.ui.CarDeckBitmapUtils.decodeSampledFile(
                        path, 280, 130, Bitmap.Config.RGB_565, true);
                final Bitmap bmp = decoded;
                mActivity.runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (seq != mLocalThumbSeq || mActivity.isFinishing()) {
                            if (bmp != null && !bmp.isRecycled()) {
                                try {
                                    bmp.recycle();
                                } catch (Throwable ignored) {
                                }
                            }
                            return;
                        }
                        recycleLocalThumb();
                        mLocalThumbBitmap = bmp;
                        mLocalThumb.setImageBitmap(bmp);
                    }
                });
            }
        });
    }

    void fetchOnlineGallery(boolean force) {
        int tid = resolveBgTargetThemeId();
        String mode = CarDeckSettings.getBgOnlineMode(mActivity, tid);
        String base = CarDeckSettings.getString(mActivity, CarDeckSettings.KEY_ONLINE_BASE);
        String query = resolveActiveOnlineQuery(mode);
        final String reqKey = buildOnlineRequestKey(mode);
        if (reqKey.equals(mPendingOnlineKey)) return;
        if (!force && reqKey.equals(mLoadedOnlineKey) && mOnlineRowSingle.getChildCount() > 0) {
            mOnlineStatus.setVisibility(View.GONE);
            mOnlineGalleryScroll.setVisibility(View.VISIBLE);
            return;
        }

        final int seq = ++mOnlineRequestSeq;
        mPendingOnlineKey = reqKey;
        mLoadedOnlineKey = "";
        clearOnlineThumbs();
        OnlineGallery.markGalleryOpened();
        mOnlineGalleryScroll.setVisibility(View.GONE);
        mOnlineStatus.setText("正在加载在线壁纸…");
        mOnlineStatus.setVisibility(View.VISIBLE);

        OnlineGallery.fetchList(base, mode, query, new OnlineGallery.ListCallback() {
            @Override
            public void onResult(List<OnlineGallery.GalleryItem> items, String statusMessage) {
                if (seq != mOnlineRequestSeq || mActivity.isFinishing()) return;
                mPendingOnlineKey = "";
                if (!CarDeckSettings.BG_ONLINE.equals(
                        CarDeckSettings.getBgSource(mActivity, resolveBgTargetThemeId()))) {
                    return;
                }
                clearOnlineThumbs();
                if (items == null || items.isEmpty()) {
                    mLoadedOnlineKey = "";
                    mOnlineGalleryScroll.setVisibility(View.GONE);
                    mOnlineStatus.setText(TextUtils.isEmpty(statusMessage)
                            ? "暂无图片，点击重试" : statusMessage);
                    mOnlineStatus.setVisibility(View.VISIBLE);
                    return;
                }
                mOnlineStatus.setVisibility(View.GONE);
                mOnlineGalleryScroll.setVisibility(View.VISIBLE);
                mLoadedOnlineKey = reqKey;
                for (int i = 0; i < items.size(); i++) {
                    View tile = buildOnlineThumbTile(items.get(i));
                    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                            mUi.dp(256), mUi.dp(194));
                    if (i > 0) {
                        lp.leftMargin = mUi.dp(14);
                    }
                    mOnlineRowSingle.addView(tile, lp);
                }
            }
        });
    }

    private View buildOnlineThumbTile(final OnlineGallery.GalleryItem item) {
        LinearLayout tile = new LinearLayout(mActivity);
        tile.setOrientation(LinearLayout.VERTICAL);
        tile.setClickable(true);
        tile.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                final int targetTid = resolveBgTargetThemeId();
                // A later selection for the same theme supersedes this download.
                final Object request = new Object();
                mWallpaperRequests.put(targetTid, request);
                mUi.toast("正在下载壁纸…");
                OnlineGallery.downloadWallpaper(mActivity, item, new OnlineGallery.DownloadCallback() {
                    @Override
                    public void onResult(File file, String statusMessage) {
                        if (mWallpaperRequests.get(targetTid) != request) return;
                        mWallpaperRequests.remove(targetTid);
                        if (mActivity.isFinishing() || mActivity.isDestroyed()) return;
                        if (file == null) {
                            mUi.toast(TextUtils.isEmpty(statusMessage) ? "下载失败" : statusMessage);
                            return;
                        }
                        CarDeckSettings.putString(mActivity,
                                CarDeckSettings.bgOnlinePickKey(targetTid), file.getAbsolutePath());
                        CarDeckSettings.putString(mActivity,
                                CarDeckSettings.bgSourceKey(targetTid), CarDeckSettings.BG_ONLINE);
                        mHost.onThemeOrAppearanceChanged();
                        mUi.toast("已为「" + CarDeckTheme.themeDisplayName(targetTid) + "」应用："
                                + (TextUtils.isEmpty(item.title) ? item.id : item.title));
                        Log.i(TAG, "applied online wallpaper theme=" + targetTid
                                + " path=" + file.getAbsolutePath());
                    }
                });
            }
        });

        final ImageView iv = new ImageView(mActivity);
        iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
        GradientDrawable ph = new GradientDrawable();
        ph.setColor(0x22FFFFFF);
        ph.setCornerRadius(14);
        iv.setBackgroundDrawable(ph);
        tile.addView(iv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, mUi.dp(162)));

        TextView tv = mUi.text(
                TextUtils.isEmpty(item.title) ? "在线壁纸" : item.title,
                13, mUi.palette.textSecondary);
        tv.setSingleLine(true);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        tv.setPadding(mUi.dp(2), mUi.dp(6), mUi.dp(2), 0);
        tile.addView(tv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        OnlineGallery.loadThumb(item.thumb, new OnlineGallery.ThumbCallback() {
            @Override
            public void onBitmap(Bitmap bitmap) {
                if (bitmap == null || bitmap.isRecycled()) return;
                if (mActivity.isFinishing() || tile.getParent() != mOnlineRowSingle) return;
                iv.setImageBitmap(bitmap);
            }
        });
        return tile;
    }

    private void recycleLocalThumb() {
        if (mLocalThumbBitmap != null) {
            try {
                if (!mLocalThumbBitmap.isRecycled()) {
                    mLocalThumbBitmap.recycle();
                }
            } catch (Throwable ignored) {
            }
            mLocalThumbBitmap = null;
        }
    }

    private void clearOnlineThumbs() {
        if (mOnlineRowSingle != null) mOnlineRowSingle.removeAllViews();
        // Do NOT recycle bitmaps here: they live in OnlineGallery's 8 MB memory LRU cache.
    }

    void destroy() {
        ++mLocalThumbSeq;
        ++mOnlineRequestSeq;
        mWallpaperRequests.clear();
        recycleLocalThumb();
        clearOnlineThumbs();
        if (mPkgReceiver != null) {
            try {
                mActivity.unregisterReceiver(mPkgReceiver);
            } catch (Throwable ignored) {
            }
            mPkgReceiver = null;
        }
        mMediaAppCol = null;
        mMediaAppRow = null;
    }

    /** Rounded single-pass gradient swatch backed directly by {@link com.android.systemui.core.ui.ThemeGradient}. */
    private static final class ThemeSwatchDrawable extends android.graphics.drawable.Drawable {
        private final com.android.systemui.core.ui.ThemeGradient mGradient;
        private final float mCornerRadius;
        private final android.graphics.Paint mPaint =
                new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG | android.graphics.Paint.DITHER_FLAG);
        private final android.graphics.RectF mRect = new android.graphics.RectF();

        ThemeSwatchDrawable(com.android.systemui.core.ui.ThemeGradient gradient, float cornerRadius) {
            mGradient = gradient;
            mCornerRadius = cornerRadius;
        }

        @Override
        public void draw(android.graphics.Canvas canvas) {
            android.graphics.Rect b = getBounds();
            int w = b.width();
            int h = b.height();
            if (w <= 0 || h <= 0 || mGradient == null) return;
            android.graphics.Shader shader = mGradient.shader(w, h);
            if (shader == null) return;
            mPaint.setShader(shader);
            mRect.set(b);
            canvas.drawRoundRect(mRect, mCornerRadius, mCornerRadius, mPaint);
        }

        @Override
        public void setAlpha(int alpha) {
            mPaint.setAlpha(alpha);
        }

        @Override
        public void setColorFilter(android.graphics.ColorFilter colorFilter) {
            mPaint.setColorFilter(colorFilter);
        }

        @Override
        public int getOpacity() {
            return android.graphics.PixelFormat.TRANSLUCENT;
        }
    }
}
