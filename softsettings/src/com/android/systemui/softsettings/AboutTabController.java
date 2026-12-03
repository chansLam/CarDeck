package com.android.systemui.softsettings;

import android.app.Activity;
import android.app.Dialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.graphics.Bitmap;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.StatFs;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.android.systemui.carplay.CarPlayDiagnostics;
import com.android.systemui.carplay.DiagnosticExportStore;
import com.android.systemui.carplay.connect.DiagnosticDownloadServer;
import com.android.systemui.ui.CarDeckSettings;
import com.android.systemui.ui.CarDeckTheme;
import com.android.systemui.ui.HomeMetrics;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.lang.reflect.Method;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Tab 3 — 「关于」:
 * <ul>
 *   <li>Section A「软件信息」: versionName/versionCode, packageName, targetSdk/minSdk, build type, install time, live theme/mode/bg source</li>
 *   <li>Section B「硬件信息」: DisplayMetrics, CPU (/proc/cpuinfo + cores), Memory (/proc/meminfo), Storage (StatFs /data), CarType (reflection)</li>
 *   <li>Section C「在线更新」: checkUpdate + download APK to {@code /sdcard/Download/cardeck-<version>.apk}</li>
 *   <li>Section D「诊断」: export report to {@code /sdcard/cardeck-diag-<yyyyMMdd-HHmm>.txt} + copy path, 2-step Restart SystemUI, {@code cardeck_diag_on} toggle</li>
 *   <li>Section E「危险区 + 关于本机」: 2-step Reset All Defaults (preserves {@code cardeck_phone} SharedPreferences) + footer</li>
 * </ul>
 */
final class AboutTabController {

    private static final String TAG = "CarDeck.Settings.About";
    private static final long CONFIRM_WINDOW_MS = 3000L;
    /** In-app preview cap: avoids KitKat TextView layout freezes on huge reports. */
    private static final int REPORT_PREVIEW_CHARS = 100 * 1024;
    private static final int REPORT_PREVIEW_HEAD_CHARS = 24 * 1024;

    interface Host {
        void onAllSettingsReset();
    }

    private final Activity mActivity;
    private final SettingsUiKit mUi;
    private final Host mHost;
    private final Handler mMain = new Handler(Looper.getMainLooper());

    private TextView mLiveAppearanceValue;
    private TextView mUpdateStatusText;
    private TextView mDownloadApkBtn;
    private OnlineGallery.UpdateInfo mPendingUpdate;

    private TextView mDiagPathText;
    private TextView mCopyDiagBtn;
    private TextView mGenDiagBtn;
    private TextView mChooseLocationBtn;
    private String mLastDiagPath = "";
    private boolean mExportInProgress;
    private DiagnosticDownloadServer mActiveDownloadServer;
    private Dialog mActiveExportDialog;
    private Dialog mActivePreviewDialog;
    private TerminalDialogController mTerminal;

    private TextView mResetAllBtn;
    private boolean mResetAllArmed;
    private TextView mCacheInfoText;
    private TextView mCleanCacheBtn;
    private volatile boolean mCacheCleanInProgress;
    private final Runnable mDisarmResetAll = new Runnable() {
        @Override
        public void run() {
            mResetAllArmed = false;
            if (mResetAllBtn != null) {
                mResetAllBtn.setText("恢复全部默认设置");
                mUi.styleDangerChip(mResetAllBtn, false, mUi.palette);
            }
        }
    };

    AboutTabController(Activity activity, SettingsUiKit ui, Host host) {
        mActivity = activity;
        mUi = ui;
        mHost = host;
    }

    View buildView() {
        LinearLayout root = new LinearLayout(mActivity);
        root.setOrientation(LinearLayout.HORIZONTAL);
        root.setPadding(mUi.dp(8), mUi.dp(6), mUi.dp(12), mUi.dp(6));

        // Left column: 软件信息 + 硬件信息 (10 compact borderless rows, fits single screen)
        root.addView(buildSystemInfoColumn(), new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));

        // Center vertical hairline divider
        View vDiv = mUi.divider();
        LinearLayout.LayoutParams vDivLp = new LinearLayout.LayoutParams(
                mUi.dp(1), ViewGroup.LayoutParams.MATCH_PARENT);
        vDivLp.leftMargin = mUi.dp(30);
        vDivLp.rightMargin = mUi.dp(30);
        vDivLp.topMargin = mUi.dp(4);
        vDivLp.bottomMargin = mUi.dp(4);
        root.addView(vDiv, vDivLp);

        // Right column: 在线更新 / 系统诊断 / 恢复默认 + footer
        root.addView(buildOperationsColumn(), new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));
        return root;
    }

    private LinearLayout buildSystemInfoColumn() {
        LinearLayout col = new LinearLayout(mActivity);
        col.setOrientation(LinearLayout.VERTICAL);

        PackageInfo pi = getPackageInfo();
        String verStr = pi != null ? (pi.versionName + " (" + pi.versionCode + ")") : "-";
        int targetSdk = (pi != null && pi.applicationInfo != null) ? pi.applicationInfo.targetSdkVersion : 19;
        String buildType = (pi != null && pi.applicationInfo != null
                && (pi.applicationInfo.flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0)
                ? "debug" : "release";
        String installTime = pi != null && pi.firstInstallTime > 0
                ? new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(new Date(pi.firstInstallTime))
                : "未知";

        col.addView(groupHeader("软件信息"), groupHeaderLp(0));
        col.addView(mUi.flatKvRow("版本", mUi.primaryText(verStr, 16)), infoRowLp());
        col.addView(mUi.divider(), hDivLp());
        col.addView(mUi.flatKvRow("包名", mUi.primaryText(mActivity.getPackageName(), 15)), infoRowLp());
        col.addView(mUi.divider(), hDivLp());
        col.addView(mUi.flatKvRow("SDK / 构建",
                mUi.primaryText("minSdk 19 / targetSdk " + targetSdk + " · " + buildType
                        + " · " + com.android.systemui.BuildConfig.CarDeck_MODULES, 15)), infoRowLp());
        col.addView(mUi.divider(), hDivLp());
        col.addView(mUi.flatKvRow("安装时间", mUi.primaryText(installTime, 15)), infoRowLp());
        col.addView(mUi.divider(), hDivLp());

        mLiveAppearanceValue = mUi.primaryText("", 15);
        col.addView(mUi.flatKvRow("当前外观", mLiveAppearanceValue), infoRowLp());

        DisplayMetrics dm = mActivity.getResources().getDisplayMetrics();
        String screen = dm.widthPixels + "×" + dm.heightPixels + " @" + dm.densityDpi + "dpi";
        String cpu = readCpuSummary();
        String mem = readMemSummary();
        String storage = readStorageSummary();
        String carType = readCarType();

        col.addView(groupHeader("硬件信息"), groupHeaderLp(14));
        col.addView(mUi.flatKvRow("屏幕", mUi.primaryText(screen, 16)), infoRowLp());
        col.addView(mUi.divider(), hDivLp());
        col.addView(mUi.flatKvRow("处理器", mUi.primaryText(cpu, 15)), infoRowLp());
        col.addView(mUi.divider(), hDivLp());
        col.addView(mUi.flatKvRow("内存", mUi.primaryText(mem, 15)), infoRowLp());
        col.addView(mUi.divider(), hDivLp());
        col.addView(mUi.flatKvRow("存储 (/data)", mUi.primaryText(storage, 15)), infoRowLp());
        col.addView(mUi.divider(), hDivLp());
        col.addView(mUi.flatKvRow("车机类型", mUi.primaryText(carType, 15)), infoRowLp());
        return col;
    }

    private LinearLayout buildOperationsColumn() {
        LinearLayout col = new LinearLayout(mActivity);
        col.setOrientation(LinearLayout.VERTICAL);

        PackageInfo pi = getPackageInfo();
        final String curVer = pi != null && !TextUtils.isEmpty(pi.versionName)
                ? pi.versionName : com.android.systemui.BuildConfig.VERSION_NAME;
        final int curCode = pi != null ? pi.versionCode : com.android.systemui.BuildConfig.VERSION_CODE;

        // ---- Section 1: 在线更新 ----
        LinearLayout updateHeader = new LinearLayout(mActivity);
        updateHeader.setOrientation(LinearLayout.HORIZONTAL);
        updateHeader.setGravity(Gravity.CENTER_VERTICAL);
        updateHeader.addView(groupHeader("在线更新"),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        updateHeader.addView(mUi.secondaryText("当前 v" + curVer + " (" + curCode + ")", 14));
        col.addView(updateHeader, groupHeaderLp(0));

        col.addView(mUi.flatToggleRow("有更新时提示", CarDeckSettings.KEY_UPDATE_PROMPT, 1, null),
                mUi.topMargin(mUi.dp(46), 6));

        mUpdateStatusText = mUi.secondaryText("打开后，回到桌面时每天最多提示一次。关闭后只能在这里手动检查。", 14);
        mUpdateStatusText.setMaxLines(2);
        mUpdateStatusText.setEllipsize(TextUtils.TruncateAt.END);
        col.addView(mUpdateStatusText, mUi.topMargin(ViewGroup.LayoutParams.WRAP_CONTENT, 8));

        LinearLayout updateBtns = new LinearLayout(mActivity);
        updateBtns.setOrientation(LinearLayout.HORIZONTAL);
        updateBtns.setGravity(Gravity.CENTER_VERTICAL);

        TextView checkBtn = mUi.actionChip("检查更新");
        checkBtn.setPadding(mUi.dp(24), 0, mUi.dp(24), 0);
        checkBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                checkOnlineUpdate(curVer, curCode);
            }
        });
        updateBtns.addView(checkBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, mUi.dp(44)));

        mDownloadApkBtn = mUi.actionChip("下载更新");
        mDownloadApkBtn.setPadding(mUi.dp(24), 0, mUi.dp(24), 0);
        mDownloadApkBtn.setVisibility(View.GONE);
        mDownloadApkBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                downloadPendingUpdate();
            }
        });
        LinearLayout.LayoutParams dlLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, mUi.dp(44));
        dlLp.leftMargin = mUi.dp(12);
        updateBtns.addView(mDownloadApkBtn, dlLp);
        col.addView(updateBtns, mUi.topMargin(mUi.dp(44), 12));

        col.addView(mUi.divider(), sectionDivLp());

        // ---- Section 2: 系统诊断 ----
        col.addView(groupHeader("系统诊断"), groupHeaderLp(0));

        LinearLayout diagToggle = mUi.flatToggleRow("诊断日志开关", CarDeckSettings.KEY_DIAG_ON, 1, null);
        col.addView(diagToggle, mUi.topMargin(mUi.dp(46), 6));

        LinearLayout diagPathRow = new LinearLayout(mActivity);
        diagPathRow.setOrientation(LinearLayout.HORIZONTAL);
        diagPathRow.setGravity(Gravity.CENTER_VERTICAL);

        mDiagPathText = mUi.secondaryText("支持自动保存、U盘导出、局域网扫码下载与应用内预览（已脱敏）；导出成功后自动清理日志文件", 14);
        mDiagPathText.setSingleLine(true);
        mDiagPathText.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        diagPathRow.addView(mDiagPathText, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        mCopyDiagBtn = mUi.actionChip("复制路径");
        mCopyDiagBtn.setPadding(mUi.dp(16), 0, mUi.dp(16), 0);
        mCopyDiagBtn.setVisibility(View.GONE);
        mCopyDiagBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                copyDiagPath();
            }
        });
        LinearLayout.LayoutParams cpLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, mUi.dp(36));
        cpLp.leftMargin = mUi.dp(10);
        diagPathRow.addView(mCopyDiagBtn, cpLp);
        col.addView(diagPathRow, mUi.topMargin(mUi.dp(38), 4));

        LinearLayout diagBtns = new LinearLayout(mActivity);
        diagBtns.setOrientation(LinearLayout.HORIZONTAL);

        mGenDiagBtn = mUi.actionChip("生成诊断报告");
        mGenDiagBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                exportDiagnosticReport(null);
            }
        });
        diagBtns.addView(mGenDiagBtn, new LinearLayout.LayoutParams(0, mUi.dp(44), 1.15f));

        mChooseLocationBtn = mUi.actionChip("选择位置");
        mChooseLocationBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                chooseExportDestination();
            }
        });
        LinearLayout.LayoutParams locLp = new LinearLayout.LayoutParams(0, mUi.dp(44), 0.85f);
        locLp.leftMargin = mUi.dp(10);
        diagBtns.addView(mChooseLocationBtn, locLp);

        TextView terminalBtn = mUi.actionChip("打开终端");
        terminalBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openTerminal();
            }
        });
        LinearLayout.LayoutParams tLp = new LinearLayout.LayoutParams(0, mUi.dp(44), 0.9f);
        tLp.leftMargin = mUi.dp(10);
        diagBtns.addView(terminalBtn, tLp);
        col.addView(diagBtns, mUi.topMargin(mUi.dp(44), 12));

        col.addView(mUi.divider(), sectionDivLp());

        // ---- Section 3: 存储清理 ----
        col.addView(groupHeader("存储清理"), groupHeaderLp(0));

        mCacheInfoText = mUi.secondaryText("正在统计缓存…", 14);
        mCacheInfoText.setMaxLines(2);
        col.addView(mCacheInfoText, mUi.topMargin(ViewGroup.LayoutParams.WRAP_CONTENT, 6));

        mCleanCacheBtn = mUi.actionChip("清理应用缓存");
        mCleanCacheBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startCacheClean();
            }
        });
        LinearLayout.LayoutParams cleanLp = new LinearLayout.LayoutParams(mUi.dp(260), mUi.dp(44));
        cleanLp.topMargin = mUi.dp(12);
        col.addView(mCleanCacheBtn, cleanLp);
        refreshCacheInfoAsync();

        col.addView(mUi.divider(), sectionDivLp());

        // ---- Section 4: 恢复默认 & Footer ----
        col.addView(groupHeader("恢复默认"), groupHeaderLp(0));

        TextView note = mUi.secondaryText("清空所有 cardeck_* 设置并恢复出厂默认，已配对的 CarPlay 手机记录会保留。", 14);
        note.setMaxLines(2);
        col.addView(note, mUi.topMargin(ViewGroup.LayoutParams.WRAP_CONTENT, 8));

        mResetAllBtn = mUi.actionChip("恢复全部默认设置");
        mResetAllBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                onResetAllClicked();
            }
        });
        LinearLayout.LayoutParams resetLp = new LinearLayout.LayoutParams(mUi.dp(260), mUi.dp(44));
        resetLp.topMargin = mUi.dp(12);
        col.addView(mResetAllBtn, resetLp);

        // Push footer neatly to the bottom of the right column
        col.addView(new View(mActivity), new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        TextView footer = mUi.secondaryText("CarDeck " + curVer + " · 车机桌面 · 无第三方依赖", 14);
        footer.setGravity(Gravity.LEFT | Gravity.BOTTOM);
        col.addView(footer, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return col;
    }

    private TextView groupHeader(String title) {
        TextView tv = mUi.primaryText(title, 18);
        tv.setTypeface(android.graphics.Typeface.create(
                android.graphics.Typeface.DEFAULT, android.graphics.Typeface.BOLD));
        return tv;
    }

    private LinearLayout.LayoutParams groupHeaderLp(int marginTopDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = mUi.dp(marginTopDp);
        lp.bottomMargin = mUi.dp(6);
        return lp;
    }

    private LinearLayout.LayoutParams infoRowLp() {
        return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
    }

    private LinearLayout.LayoutParams hDivLp() {
        return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, mUi.dp(1));
    }

    private LinearLayout.LayoutParams sectionDivLp() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, mUi.dp(1));
        lp.topMargin = mUi.dp(18);
        lp.bottomMargin = mUi.dp(16);
        return lp;
    }

    void refresh() {
        if (mLiveAppearanceValue != null) {
            int tid = CarDeckTheme.getThemeId(mActivity);
            String mode = CarDeckTheme.getThemeMode(mActivity);
            String bg = CarDeckSettings.getBgSource(mActivity, tid);
            mLiveAppearanceValue.setText(CarDeckTheme.themeDisplayName(tid)
                    + " · " + CarDeckTheme.modeDisplayName(mode)
                    + " · " + CarDeckSettings.bgSourceDisplayName(bg));
        }
        if (mResetAllBtn != null) {
            mUi.styleDangerChip(mResetAllBtn, mResetAllArmed, mUi.palette);
        }
    }

    private void checkOnlineUpdate(String versionName, int versionCode) {
        mPendingUpdate = null;
        mDownloadApkBtn.setVisibility(View.GONE);
        mUpdateStatusText.setText("正在检查更新…");
        OnlineGallery.checkPreferredUpdate(mActivity, versionName, versionCode,
                new OnlineGallery.UpdateCallback() {
                    @Override
                    public void onResult(OnlineGallery.UpdateInfo info, String statusMessage) {
                        showUpdateResult(info, statusMessage);
                    }
                });
    }

    private void showUpdateResult(OnlineGallery.UpdateInfo info, String statusMessage) {
        if (mActivity.isFinishing()) return;
        if (info == null) {
            mUpdateStatusText.setText(TextUtils.isEmpty(statusMessage) ? "已是最新版本" : statusMessage);
            mDownloadApkBtn.setVisibility(View.GONE);
            return;
        }
        mPendingUpdate = info;
        String sizeText = info.size > 0 ? (" · " + formatBytes(info.size)) : "";
        String notesText = TextUtils.isEmpty(info.notes) ? "" : (" · " + info.notes);
        mUpdateStatusText.setText("发现新版本 " + info.version + sizeText + notesText);
        mDownloadApkBtn.setVisibility(View.VISIBLE);
    }

    private void downloadPendingUpdate() {
        if (mPendingUpdate == null) return;
        mUpdateStatusText.setText("正在下载 " + mPendingUpdate.version + " …");
        mDownloadApkBtn.setEnabled(false);
        OnlineGallery.downloadUpdateApk(mPendingUpdate, new OnlineGallery.DownloadCallback() {
            @Override
            public void onResult(File file, String statusMessage) {
                if (mActivity.isFinishing()) return;
                mDownloadApkBtn.setEnabled(true);
                if (file == null) {
                    mUpdateStatusText.setText(TextUtils.isEmpty(statusMessage) ? "下载失败" : statusMessage);
                    return;
                }
                mUpdateStatusText.setText("已下载到：" + file.getAbsolutePath() + "（请使用系统文件管理器安装）");
                mUi.toast("已下载：" + file.getAbsolutePath());
            }
        });
    }

    private void chooseExportDestination() {
        if (mExportInProgress) return;
        final List<File> usbVolumes = CarPlayDiagnostics.availableUsbVolumes(mActivity.getApplicationContext());
        if (usbVolumes.isEmpty()) {
            mUi.showConfirmDialog(
                    "保存诊断报告",
                    "未检测到可写入的 U 盘，报告将自动保存到下载目录（或应用私有目录），并生成局域网扫码下载链接。",
                    "生成诊断报告",
                    "取消",
                    new Runnable() {
                        @Override
                        public void run() {
                            exportDiagnosticReport(null);
                        }
                    },
                    null);
            return;
        }
        String[] labels = new String[usbVolumes.size() + 1];
        labels[0] = "自动保存到下载目录";
        for (int i = 0; i < usbVolumes.size(); i++) {
            labels[i + 1] = "U 盘：" + usbVolumes.get(i).getAbsolutePath();
        }
        mUi.showSingleChoiceDialog("选择保存位置", labels, 0, new SettingsUiKit.OnOptionSelected() {
            @Override
            public void onSelected(int index) {
                File chosen = (index > 0 && index - 1 < usbVolumes.size())
                        ? usbVolumes.get(index - 1) : null;
                exportDiagnosticReport(chosen);
            }
        });
    }

    private void exportDiagnosticReport(final File preferredRoot) {
        if (mExportInProgress) return;
        mExportInProgress = true;
        if (mGenDiagBtn != null) {
            mGenDiagBtn.setEnabled(false);
            mGenDiagBtn.setText("正在保存…");
        }
        if (mChooseLocationBtn != null) {
            mChooseLocationBtn.setEnabled(false);
        }
        mDiagPathText.setText("正在收集并脱敏诊断信息…");
        mCopyDiagBtn.setVisibility(View.GONE);

        final Context appCtx = mActivity.getApplicationContext();
        final String fileName = reportFileName();
        new Thread(new Runnable() {
            @Override
            public void run() {
                DiagnosticExportStore.SavedReport saved = null;
                String report = null;
                byte[] reportBytes = null;
                Throwable error = null;
                try {
                    CarPlayDiagnostics.requestFlushLogs(appCtx);
                    try {
                        Thread.sleep(120L);
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    }
                    report = buildUnifiedDiagnosticReport(appCtx);
                    saved = CarPlayDiagnostics.saveReport(appCtx, fileName, report, preferredRoot);
                    if (report != null) {
                        reportBytes = report.getBytes("UTF-8");
                    }
                } catch (Throwable t) {
                    error = t;
                    Log.w(TAG, "exportDiagnosticReport failed: " + t);
                }
                final DiagnosticExportStore.SavedReport finalSaved = saved;
                final String finalReport = report;
                final byte[] finalReportBytes = reportBytes;
                final Throwable finalError = error;
                mMain.post(new Runnable() {
                    @Override
                    public void run() {
                        mExportInProgress = false;
                        if (mGenDiagBtn != null) {
                            mGenDiagBtn.setEnabled(true);
                            mGenDiagBtn.setText("生成诊断报告");
                        }
                        if (mChooseLocationBtn != null) {
                            mChooseLocationBtn.setEnabled(true);
                        }
                        if (mActivity.isFinishing()) return;
                        if (finalError != null || finalSaved == null || finalReport == null) {
                            mDiagPathText.setText("诊断报告保存失败，请检查存储空间或选择其他位置");
                            mCopyDiagBtn.setVisibility(View.GONE);
                            mUi.showConfirmDialog(
                                    "无法保存诊断报告",
                                    "请确认存储空间可用，或尝试选择 U 盘等其他保存位置。",
                                    "选择位置",
                                    "关闭",
                                    new Runnable() {
                                        @Override
                                        public void run() {
                                            chooseExportDestination();
                                        }
                                    },
                                    null);
                            return;
                        }
                        onDiagnosticReportSaved(finalSaved, finalReport, finalReportBytes, fileName);
                    }
                });
            }
        }, "cardeck-diag-export").start();
    }

    /**
     * The saved report already embeds every log tail, so the source files are cleared now:
     * still-growing logs only cost /data and inflate the next export. Runs off the UI thread;
     * a failure never invalidates the report that was just written.
     */
    private void startLogCleanupAfterExport() {
        final android.content.Context app = mActivity.getApplicationContext();
        new Thread(new Runnable() {
            @Override
            public void run() {
                final LogFileCleaner.Result result = LogFileCleaner.clearAfterExport(app);
                mMain.post(new Runnable() {
                    @Override
                    public void run() {
                        if (mActivity.isFinishing()) return;
                        String freed = android.text.format.Formatter.formatFileSize(app, result.bytesCleared);
                        if (result.error != null) {
                            mUi.toast("日志清理未完成（" + result.error + "），报告本身不受影响");
                        } else if (result.filesCleared > 0) {
                            mUi.toast("已清理 " + result.filesCleared + " 个日志文件，释放 " + freed);
                            if (!TextUtils.isEmpty(mLastDiagPath)) {
                                mDiagPathText.setText("已保存：" + mLastDiagPath + "（日志已清理）");
                            }
                        }
                    }
                });
            }
        }, "cardeck-log-clean").start();
    }

    private void onDiagnosticReportSaved(DiagnosticExportStore.SavedReport saved,
                                         final String report,
                                         byte[] reportBytes,
                                         String fileName) {
        String displayPath = saved.getFilePath();
        if (TextUtils.isEmpty(displayPath)) {
            displayPath = "Download/CarDeck/" + fileName;
        }
        mLastDiagPath = displayPath;
        mDiagPathText.setText("已保存：" + displayPath);
        mCopyDiagBtn.setVisibility(View.VISIBLE);
        startLogCleanupAfterExport();

        String sizeLabel = formatBytes(report.length());
        String savedSummary;
        if (saved.getSavedInApp()) {
            savedSummary = "报告已保存到应用私有目录（约 " + sizeLabel + "）：\n" + displayPath;
        } else {
            savedSummary = "报告已保存（约 " + sizeLabel + "）：\n" + displayPath;
        }

        closeActiveDownloadServer();
        if (mActiveExportDialog != null && mActiveExportDialog.isShowing()) {
            try {
                mActiveExportDialog.dismiss();
            } catch (Throwable ignored) {
            }
        }

        DiagnosticDownloadServer server = null;
        Bitmap qrBitmap = null;
        String downloadUrl = null;
        String scanHint = "当前未连接局域网或车机热点，无法生成扫码链接；可直接查看报告或从上述路径拷出。";
        try {
            if (reportBytes == null) {
                reportBytes = report.getBytes("UTF-8");
            }
            final android.content.Context appCtx = mActivity.getApplicationContext();
            final boolean savedCopy = saved != null;
            server = CarPlayDiagnostics.startDownloadServer(reportBytes, fileName, new Runnable() {
                @Override
                public void run() {
                    // The phone now holds the report, so the on-unit copy is redundant. Delete it
                    // instead of leaving a stale export behind on /sdcard or the USB stick.
                    final boolean deleted = savedCopy && saved.delete(appCtx);
                    mMain.post(new Runnable() {
                        @Override
                        public void run() {
                            if (mActivity.isFinishing()) return;
                            if (deleted) {
                                mLastDiagPath = "";
                                mDiagPathText.setText("报告已通过扫码下载，本地文件已删除");
                                mCopyDiagBtn.setVisibility(View.GONE);
                                mUi.toast("手机已下载诊断报告，本地文件已删除");
                            } else {
                                mUi.toast(savedCopy
                                        ? "手机已下载诊断报告（本地文件删除失败）"
                                        : "手机已下载诊断报告");
                            }
                        }
                    });
                }
            });
            if (server != null) {
                downloadUrl = server.getUrl();
                qrBitmap = CarPlayDiagnostics.renderQrBitmap(downloadUrl, mUi.dp(208));
                scanHint = "手机连接车机热点或同一 Wi-Fi 后扫码下载，关闭此窗口或下载一次后链接自动失效。";
            }
        } catch (Throwable t) {
            Log.w(TAG, "QR download server unavailable: " + t);
            if (server != null) {
                server.close();
                server = null;
            }
            qrBitmap = null;
            downloadUrl = null;
        }

        mActiveDownloadServer = server;
        final DiagnosticDownloadServer boundServer = server;
        mActiveExportDialog = mUi.showDiagnosticExportDialog(
                "诊断报告已保存",
                savedSummary,
                qrBitmap,
                downloadUrl,
                scanHint,
                new Runnable() {
                    @Override
                    public void run() {
                        showReportPreview(report);
                    }
                },
                new Runnable() {
                    @Override
                    public void run() {
                        copyDiagPath();
                    }
                },
                new Runnable() {
                    @Override
                    public void run() {
                        if (boundServer != null) {
                            boundServer.close();
                        }
                        if (mActiveDownloadServer == boundServer) {
                            mActiveDownloadServer = null;
                        }
                    }
                });
    }

    private void showReportPreview(String report) {
        String preview;
        if (report.length() > REPORT_PREVIEW_CHARS) {
            int tailChars = Math.max(0, REPORT_PREVIEW_CHARS - REPORT_PREVIEW_HEAD_CHARS);
            preview = report.substring(0, REPORT_PREVIEW_HEAD_CHARS)
                    + "\n\n...（中间内容已省略，共约 " + formatBytes(report.length())
                    + "，完整内容请查看已保存的文件）...\n\n"
                    + report.substring(report.length() - tailChars);
        } else {
            preview = report;
        }
        try {
            if (mActivePreviewDialog != null && mActivePreviewDialog.isShowing()) {
                mActivePreviewDialog.dismiss();
            }
            mActivePreviewDialog = mUi.showReportPreviewDialog(
                    "查看诊断报告",
                    "以下内容已完成隐私脱敏，可上下滑动查看或长按复制。",
                    preview);
        } catch (Throwable t) {
            Log.w(TAG, "showReportPreview failed: " + t);
            mUi.toast("无法在应用内预览报告，请直接查看已保存的文件");
        }
    }

    static String reportFileName() {
        return "CarDeck-" + new SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.US).format(new Date()) + ".txt";
    }

    /**
     * Builds the comprehensive, privacy-redacted unified diagnostic report via
     * {@link DiagnosticReportBuilder}.
     */
    String buildUnifiedDiagnosticReport(Context ctx) {
        return DiagnosticReportBuilder.build(ctx);
    }

    private void closeActiveDownloadServer() {
        if (mActiveDownloadServer != null) {
            try {
                mActiveDownloadServer.close();
            } catch (Throwable ignored) {
            }
            mActiveDownloadServer = null;
        }
    }

    private void copyDiagPath() {
        if (TextUtils.isEmpty(mLastDiagPath)) return;
        try {
            ClipboardManager cm = (ClipboardManager) mActivity.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("cardeck-diag-path", mLastDiagPath));
                mUi.toast("已复制路径：" + mLastDiagPath);
            }
        } catch (Throwable t) {
            mUi.toast("复制失败");
        }
    }

    private void openTerminal() {
        if (mTerminal == null) {
            mTerminal = new TerminalDialogController(mActivity, mUi);
        }
        mTerminal.show();
    }

    private void startCacheClean() {
        if (mCacheCleanInProgress || mCleanCacheBtn == null) return;
        mCacheCleanInProgress = true;
        mCleanCacheBtn.setEnabled(false);
        mCleanCacheBtn.setText("清理中…");
        final android.content.Context app = mActivity.getApplicationContext();
        new Thread(new Runnable() {
            @Override
            public void run() {
                final CacheCleaner.Result result = CacheCleaner.clean(app);
                mMain.post(new Runnable() {
                    @Override
                    public void run() {
                        mCacheCleanInProgress = false;
                        if (mCleanCacheBtn != null) {
                            mCleanCacheBtn.setEnabled(true);
                            mCleanCacheBtn.setText("清理应用缓存");
                        }
                        String freed = android.text.format.Formatter.formatFileSize(app, result.freedBytes());
                        String msg = "已清理 " + freed + " 缓存";
                        if (!result.systemClearCompleted) {
                            msg += "（系统级缓存清理未完成）";
                        }
                        mUi.toast(msg);
                        refreshCacheInfoAsync();
                    }
                });
            }
        }, "cardeck-cache-clean").start();
    }

    private void refreshCacheInfoAsync() {
        final android.content.Context app = mActivity.getApplicationContext();
        new Thread(new Runnable() {
            @Override
            public void run() {
                final long own = CacheCleaner.ownCacheBytes(app);
                final long free = CacheCleaner.dataFreeBytes();
                final long total = CacheCleaner.dataTotalBytes();
                mMain.post(new Runnable() {
                    @Override
                    public void run() {
                        if (mCacheInfoText == null) return;
                        String ownStr = android.text.format.Formatter.formatFileSize(app, own);
                        String freeStr = android.text.format.Formatter.formatFileSize(app, free);
                        String totalStr = android.text.format.Formatter.formatFileSize(app, total);
                        mCacheInfoText.setText("本应用缓存 " + ownStr + " · /data 可用 " + freeStr
                                + " / " + totalStr + "（清理会同时清空各应用缓存，不影响已装应用与数据）");
                    }
                });
            }
        }, "cardeck-cache-size").start();
    }

    private void onResetAllClicked() {
        if (!mResetAllArmed) {
            mResetAllArmed = true;
            mResetAllBtn.setText("再次点击确认恢复默认");
            mUi.styleDangerChip(mResetAllBtn, true, mUi.palette);
            mMain.removeCallbacks(mDisarmResetAll);
            mMain.postDelayed(mDisarmResetAll, CONFIRM_WINDOW_MS);
            return;
        }
        mMain.removeCallbacks(mDisarmResetAll);
        mResetAllArmed = false;
        mResetAllBtn.setText("恢复全部默认设置");
        mUi.styleDangerChip(mResetAllBtn, false, mUi.palette);

        resetAllCarDeckSettings();
        mUi.toast("已恢复全部默认设置");
        mHost.onAllSettingsReset();
    }

    private void resetAllCarDeckSettings() {
        // Note: intentionally preserves cardeck_phone SharedPreferences!
        CarDeckTheme.setThemeId(mActivity, CarDeckTheme.THEME_CLASSIC);
        CarDeckTheme.setThemeMode(mActivity, CarDeckTheme.MODE_AUTO);
        for (int t = 0; t < CarDeckTheme.THEME_COUNT; t++) {
            CarDeckSettings.putString(mActivity, CarDeckSettings.bgSourceKey(t), CarDeckSettings.BG_DEFAULT);
            CarDeckSettings.putString(mActivity, CarDeckSettings.bgImageKey(t), "");
            CarDeckSettings.putString(mActivity, CarDeckSettings.bgOnlineModeKey(t), CarDeckSettings.ONLINE_RECOMMEND);
            CarDeckSettings.putString(mActivity, CarDeckSettings.bgOnlinePickKey(t), "");
        }
        CarDeckSettings.putInt(mActivity, CarDeckSettings.KEY_DESKTOP_LABELS, CarDeckSettings.DEFAULT_LABELS);
        CarDeckSettings.putInt(mActivity, CarDeckSettings.KEY_ICON_SIZE, CarDeckSettings.DEFAULT_ICON_SIZE);
        CarDeckSettings.putInt(mActivity, CarDeckSettings.KEY_GRID_ROWS, CarDeckSettings.DEFAULT_GRID_ROWS);
        CarDeckSettings.putInt(mActivity, CarDeckSettings.KEY_GRID_COLS, CarDeckSettings.DEFAULT_GRID_COLS);
        CarDeckSettings.putInt(mActivity, CarDeckSettings.KEY_NAV_RAIL, 1);
        CarDeckSettings.putInt(mActivity, CarDeckSettings.KEY_GESTURE_NAV, 1);
        CarDeckSettings.putString(mActivity, CarDeckSettings.KEY_DESKTOP_ORDER, "");
        CarDeckSettings.putString(mActivity, CarDeckSettings.KEY_DESKTOP_HIDDEN, "");
        CarDeckSettings.putString(mActivity, CarDeckSettings.KEY_RAIL_APPS, "");
        CarDeckSettings.putString(mActivity, CarDeckSettings.KEY_ICON_MAP, "");
        CarDeckSettings.putString(mActivity, CarDeckSettings.KEY_ONLINE_BASE, "");
        CarDeckSettings.putString(mActivity, CarDeckSettings.KEY_UPDATE_BASE, "");
        CarDeckSettings.putInt(mActivity, CarDeckSettings.KEY_UPDATE_PROMPT, 1);
        CarDeckSettings.putString(mActivity, CarDeckSettings.KEY_UPDATE_CHECKED_AT, "");
        CarDeckSettings.putInt(mActivity, CarDeckSettings.KEY_CARPLAY_AUTOCONNECT, 1);
        CarDeckSettings.putInt(mActivity, CarDeckSettings.KEY_CARPLAY_USB_AUTO, 1);
        CarDeckSettings.putInt(mActivity, CarDeckSettings.KEY_CARPLAY_DISPLAY_SIZE, CarDeckSettings.DEFAULT_CARPLAY_DISPLAY_SIZE);
        CarDeckSettings.putInt(mActivity, CarDeckSettings.KEY_CARPLAY_DISPLAY_SCALE, CarDeckSettings.DEFAULT_CARPLAY_DISPLAY_SCALE);
        CarDeckSettings.putInt(mActivity, CarDeckSettings.KEY_CARPLAY_FPS, CarDeckSettings.DEFAULT_CARPLAY_FPS);
        CarDeckSettings.putString(mActivity, CarDeckSettings.KEY_CARPLAY_DOCK, CarDeckSettings.CARPLAY_DOCK_AUTOMATIC);
        CarDeckSettings.putInt(mActivity, CarDeckSettings.KEY_CARPLAY_MEDIA_CHANNEL, CarDeckSettings.DEFAULT_CARPLAY_MEDIA_CHANNEL);
        CarDeckSettings.putInt(mActivity, CarDeckSettings.KEY_CARPLAY_NAV_CHANNEL, CarDeckSettings.DEFAULT_CARPLAY_NAV_CHANNEL);
        CarDeckSettings.putInt(mActivity, CarDeckSettings.KEY_CARPLAY_CALL_CHANNEL, CarDeckSettings.DEFAULT_CARPLAY_CALL_CHANNEL);
        CarDeckSettings.putInt(mActivity, CarDeckSettings.KEY_CARPLAY_CALL_ECHO, CarDeckSettings.DEFAULT_CARPLAY_CALL_ECHO);
        CarDeckSettings.putInt(mActivity, CarDeckSettings.KEY_CARPLAY_SMOOTH_VIDEO, CarDeckSettings.DEFAULT_CARPLAY_SMOOTH_VIDEO);
        try {
            com.android.systemui.carplay.CarPlayCore.applySettings(
                    mActivity,
                    CarDeckSettings.DEFAULT_CARPLAY_DISPLAY_SIZE,
                    CarDeckSettings.DEFAULT_CARPLAY_DISPLAY_SCALE,
                    CarDeckSettings.DEFAULT_CARPLAY_FPS,
                    CarDeckSettings.CARPLAY_DOCK_AUTOMATIC,
                    CarDeckSettings.DEFAULT_CARPLAY_MEDIA_CHANNEL,
                    CarDeckSettings.DEFAULT_CARPLAY_NAV_CHANNEL,
                    CarDeckSettings.DEFAULT_CARPLAY_CALL_CHANNEL,
                    false,
                    true,
                    false,
                    false);
        } catch (Throwable ignored) {
        }
        CarDeckSettings.putInt(mActivity, CarDeckSettings.KEY_DIAG_ON, 1);
        // Clear simulation keys too
        String[] simKeys = {
                "cardeck_phone_usb_sim", "cardeck_phone_sim", "cardeck_phone_wifi_sim", "cardeck_phone_mode",
                "cardeck_phone_hotspot_on", "cardeck_phone_wifi_enabled",
                "cardeck_status_sim_bt", "cardeck_status_sim_wifi", "cardeck_status_sim_signal",
                "cardeck_status_sim_cartype"
        };
        for (String k : simKeys) {
            CarDeckSettings.putString(mActivity, k, "");
        }
        HomeMetrics.resetDefaults();
    }

    private PackageInfo getPackageInfo() {
        try {
            return mActivity.getPackageManager().getPackageInfo(mActivity.getPackageName(), 0);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String readCpuSummary() {
        String model = null;
        BufferedReader br = null;
        try {
            br = new BufferedReader(new InputStreamReader(new FileInputStream("/proc/cpuinfo")));
            String line;
            while ((line = br.readLine()) != null) {
                int colon = line.indexOf(':');
                if (colon <= 0) continue;
                String k = line.substring(0, colon).trim();
                String v = line.substring(colon + 1).trim();
                if (("Hardware".equalsIgnoreCase(k) || "model name".equalsIgnoreCase(k)) && !v.isEmpty()) {
                    model = v;
                    break;
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (br != null) {
                try {
                    br.close();
                } catch (Throwable ignored) {
                }
            }
        }
        if (TextUtils.isEmpty(model)) {
            model = TextUtils.isEmpty(Build.HARDWARE) ? "未知" : Build.HARDWARE;
        }
        return model + " · " + Runtime.getRuntime().availableProcessors() + " 核";
    }

    private static String readMemSummary() {
        BufferedReader br = null;
        try {
            br = new BufferedReader(new InputStreamReader(new FileInputStream("/proc/meminfo")));
            String line;
            while ((line = br.readLine()) != null) {
                if (line.startsWith("MemTotal:")) {
                    String digits = line.replaceAll("[^0-9]", "");
                    if (!digits.isEmpty()) {
                        long kb = Long.parseLong(digits);
                        return formatBytes(kb * 1024L);
                    }
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (br != null) {
                try {
                    br.close();
                } catch (Throwable ignored) {
                }
            }
        }
        return "未知";
    }

    @SuppressWarnings("deprecation")
    private static String readStorageSummary() {
        try {
            StatFs stat = new StatFs("/data");
            long blockSize = stat.getBlockSizeLong();
            long total = stat.getBlockCountLong() * blockSize;
            long avail = stat.getAvailableBlocksLong() * blockSize;
            return "可用 " + formatBytes(avail) + " / 共 " + formatBytes(total);
        } catch (Throwable ignored) {
            return "未知";
        }
    }

    /**
     * Vehicle configuration shown as「车机类型」.
     *
     * <p>This is the factory value, not build identity: debug overrides ({@code
     * cardeck_status_sim_cartype} / {@code cardeck_cartype_override}) first, then {@link
     * com.android.systemui.car.CarTypeProvider} which reads {@code persist.sys.cartype} and, when
     * that is empty, decodes {@code /sdcard/mcu_bakdate/oflineconfig.ini} exactly like {@code
     * SettingManager#getCurCarType()} (S311: index 0..7 -> CHANGAN_S311_CARTYPE_1..8) and writes the
     * property back. The factory launcher uses this same string to decide whether the 环视行车记录仪
     * tile exists, and SystemUI uses it to pick the dual-zone A/C panel.
     */
    private String readCarType() {
        String sim = CarDeckSettings.getString(mActivity, "cardeck_status_sim_cartype");
        if (!TextUtils.isEmpty(sim) && !TextUtils.isEmpty(sim.trim())) {
            return sim.trim();
        }
        String user = CarDeckSettings.getString(mActivity, "cardeck_cartype_override");
        if (!TextUtils.isEmpty(user) && !TextUtils.isEmpty(user.trim())) {
            return user.trim();
        }
        return com.android.systemui.car.CarTypeProvider.describe(mActivity);
    }

    static String formatBytes(long bytes) {
        return com.android.systemui.core.util.CarDeckUtils.formatBytes(bytes);
    }

    void destroy() {
        mMain.removeCallbacks(mDisarmResetAll);
        closeActiveDownloadServer();
        if (mTerminal != null) {
            mTerminal.dismiss();
            mTerminal = null;
        }
        if (mActiveExportDialog != null && mActiveExportDialog.isShowing()) {
            try {
                mActiveExportDialog.dismiss();
            } catch (Throwable ignored) {
            }
        }
        if (mActivePreviewDialog != null && mActivePreviewDialog.isShowing()) {
            try {
                mActivePreviewDialog.dismiss();
            } catch (Throwable ignored) {
            }
        }
    }
}
