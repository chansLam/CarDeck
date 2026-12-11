package com.android.systemui.softsettings;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.pm.PackageInfo;
import android.widget.Toast;

import com.android.systemui.ui.CarDeckSettings;

import java.io.File;

/** Offers a download when automatic update prompts are enabled. Manual checks stay in settings. */
public final class UpdatePrompt {
    private static final long CHECK_INTERVAL_MS = 24L * 60L * 60L * 1000L;
    private static boolean sOfferedThisProcess;

    private UpdatePrompt() {}

    /** At most one check per day, and only while the desktop is in front. */
    public static void maybeOffer(final Activity activity) {
        if (activity == null || activity.isFinishing()) return;
        if (sOfferedThisProcess) return;
        if (!CarDeckSettings.isUpdatePromptEnabled(activity)) return;
        long now = System.currentTimeMillis();
        long last = CarDeckSettings.getUpdateCheckedAt(activity);
        if (last > 0L && now - last < CHECK_INTERVAL_MS && now >= last) return;
        sOfferedThisProcess = true;
        CarDeckSettings.putUpdateCheckedAt(activity, now);

        PackageInfo info = packageInfo(activity);
        String versionName = info != null && info.versionName != null
                ? info.versionName : com.android.systemui.BuildConfig.VERSION_NAME;
        int versionCode = info != null ? info.versionCode : com.android.systemui.BuildConfig.VERSION_CODE;
        OnlineGallery.checkPreferredUpdate(activity, versionName, versionCode,
                new OnlineGallery.UpdateCallback() {
                    @Override
                    public void onResult(final OnlineGallery.UpdateInfo update, String statusMessage) {
                        if (update == null || activity.isFinishing()) return;
                        if (!CarDeckSettings.isUpdatePromptEnabled(activity)) return;
                        showOffer(activity, update);
                    }
                });
    }

    private static void showOffer(final Activity activity, final OnlineGallery.UpdateInfo update) {
        String message = "发现新版本 " + update.version
                + "，下载校验通过后将自动安装，不会修改 /system/app。";
        new AlertDialog.Builder(activity)
                .setTitle("CarDeck 更新")
                .setMessage(message)
                .setNegativeButton("以后再说", null)
                .setPositiveButton("下载并安装", new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface dialog, int which) {
                        OnlineGallery.downloadUpdateApk(activity, update, new OnlineGallery.DownloadCallback() {
                            @Override
                            public void onResult(final File file, String statusMessage) {
                                if (activity.isFinishing()) return;
                                if (file == null) {
                                    Toast.makeText(activity,
                                            statusMessage == null ? "下载失败" : statusMessage,
                                            Toast.LENGTH_LONG).show();
                                    return;
                                }
                                final android.content.Context appCtx = activity.getApplicationContext();
                                com.android.systemui.perf.CarDeckBgPool.execute(new Runnable() {
                                    @Override
                                    public void run() {
                                        boolean verified = UpdateInstaller.verifyApkForInstall(
                                                appCtx, file, appCtx.getPackageName(), true,
                                                update.sha256);
                                        if (!verified) {
                                            file.delete();
                                            activity.runOnUiThread(new Runnable() {
                                                @Override
                                                public void run() {
                                                    if (!activity.isFinishing()) {
                                                        Toast.makeText(activity,
                                                                "安装包安全校验失败，已取消安装",
                                                                Toast.LENGTH_LONG).show();
                                                    }
                                                }
                                            });
                                            return;
                                        }
                                        final boolean ok = UpdateInstaller.install(appCtx, file);
                                        activity.runOnUiThread(new Runnable() {
                                            @Override
                                            public void run() {
                                                if (!activity.isFinishing()) {
                                                    Toast.makeText(activity,
                                                            ok ? "正在安装更新，完成后桌面将自动重启"
                                                                    : "自动安装失败",
                                                            Toast.LENGTH_LONG).show();
                                                }
                                            }
                                        });
                                    }
                                });
                            }
                        });
                    }
                })
                .show();
    }

    private static PackageInfo packageInfo(Activity activity) {
        try {
            return activity.getPackageManager().getPackageInfo(activity.getPackageName(), 0);
        } catch (Throwable ignored) {
            return null;
        }
    }
}
