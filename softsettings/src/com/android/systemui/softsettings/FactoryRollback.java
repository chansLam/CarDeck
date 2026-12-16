package com.android.systemui.softsettings;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import com.android.systemui.Diag;
import com.android.systemui.factory.FactoryBackup;
import com.android.systemui.perf.CarDeckBgPool;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * Rollback / uninstall flow for a build that replaced the OEM packages in place.
 *
 * <p>Rule of this class: never delete anything before a factory APK for the same package is on disk
 * and verified. "恢复出厂版本" installs the snapshot first (same package name, lower versionCode with
 * {@code INSTALL_ALLOW_DOWNGRADE}), which replaces CarDeck and is therefore the safe uninstall: the
 * desktop / status bar are back before the old package disappears. Only when that snapshot exists
 * does {@link #uninstallSelfAsync} allow a raw uninstall, and then the APKs are first mirrored to
 * {@code 内部存储/CarDeck/factory-backup} so the user can reinstall from a file manager.
 */
public final class FactoryRollback {

    private static final String TAG = "CarDeck.FactoryRollback";

    public interface Callback {
        /**
         * @param summary           what happened, ready to show to the user
         * @param replacedThisBuild {@code true} when the install replaced CarDeck itself and this
         *                          process is about to die, so the UI must not expect any follow-up
         */
        void onDone(String summary, boolean replacedThisBuild);
    }

    private FactoryRollback() {}

    public static String statusText(Context context) {
        List<FactoryBackup.Entry> list = FactoryBackup.report(context);
        if (list.isEmpty()) {
            return "未抓到原厂包：点此查看放置目录，未备份前不要卸载";
        }
        StringBuilder sb = new StringBuilder("已备份：");
        for (int i = 0; i < list.size(); i++) {
            FactoryBackup.Entry e = list.get(i);
            if (i > 0) sb.append("、");
            sb.append(shortName(e.packageName)).append(' ').append(e.versionName)
                    .append("（").append(FactoryBackup.mb(e.bytes)).append("）");
        }
        return sb.toString();
    }

    /** {@code true} when the currently running package has a snapshot to fall back to. */
    public static boolean canRestoreSelf(Context context) {
        return FactoryBackup.hasSnapshotFor(context, context.getPackageName());
    }

    /** {@code true} when there is something to restore at all (own package or sibling). */
    public static boolean canRestoreAny(Context context) {
        return !FactoryBackup.report(context).isEmpty();
    }

    /**
     * Installs every snapshot, sibling packages first and the running package last: installing our
     * own package replaces it, which kills this process, so nothing may depend on running afterwards.
     */
    public static void restoreAsync(final Context context, final Callback callback) {
        final Context app = context.getApplicationContext();
        CarDeckBgPool.execute(new Runnable() {
            @Override
            public void run() {
                final boolean[] replaced = {false};
                final StringBuilder summary = new StringBuilder();
                List<FactoryBackup.Entry> list = FactoryBackup.report(app);
                List<FactoryBackup.Entry> siblings = new ArrayList<FactoryBackup.Entry>();
                FactoryBackup.Entry own = null;
                for (FactoryBackup.Entry e : list) {
                    if (e.packageName.equals(app.getPackageName())) {
                        if (own == null) own = e;
                    } else {
                        siblings.add(e);
                    }
                }
                File staging = FactoryBackup.stagingDir(app);
                clearStaging(staging);
                for (FactoryBackup.Entry e : siblings) {
                    if (!FactoryBackup.isAllowedPackage(e.packageName)
                            || !FactoryBackup.verifyEntryIntegrity(e)) {
                        Log.w(TAG, "restore sibling rejected by integrity check: " + e.packageName);
                        append(summary, e, false);
                        continue;
                    }
                    File apk = stageTo(app, staging, e);
                    boolean verified = apk != null && UpdateInstaller.verifyApkForInstall(
                            app, apk, e.packageName, true, e.sha256);
                    boolean ok = false;
                    if (verified) {
                        ok = UpdateInstaller.install(app, apk, true);
                        if (!ok) {
                            openSystemInstaller(app, apk);
                        }
                    } else {
                        Log.w(TAG, "restore sibling rejected by APK/signature verification: "
                                + e.packageName);
                    }
                    if (apk != null) apk.delete();
                    append(summary, e, ok);
                    Log.i(TAG, "restore sibling " + e.packageName + " ok=" + ok);
                }
                if (own != null) {
                    if (!FactoryBackup.isAllowedPackage(own.packageName)
                            || !FactoryBackup.verifyEntryIntegrity(own)) {
                        Log.w(TAG, "restore self rejected by integrity check: " + own.packageName);
                        append(summary, own, false);
                    } else {
                        // Staged in app-private .install (0711/0644) so API 19 system_server can
                        // read it; left on disk when installing self because this process dies.
                        File apk = stageTo(app, staging, own);
                        boolean verified = apk != null && UpdateInstaller.verifyApkForInstall(
                                app, apk, own.packageName, true, own.sha256);
                        boolean ok = false;
                        if (verified) {
                            ok = UpdateInstaller.install(app, apk, true);
                            if (!ok) {
                                openSystemInstaller(app, apk);
                            }
                        } else {
                            Log.w(TAG, "restore self rejected by APK/signature verification: "
                                    + own.packageName);
                            if (apk != null) apk.delete();
                        }
                        append(summary, own, ok);
                        Log.i(TAG, "restore self " + own.packageName + " ok=" + ok);
                        if (ok) replaced[0] = true;
                    }
                }
                Diag.data(app, "FACTORY.restore", summary.toString());
                post(callback, summary.toString(), replaced[0]);
            }
        });
    }

    /**
     * Deletes this package only when a verified factory APK has been mirrored to public storage.
     *
     * @param callback always invoked: a failure / timeout explanation, or (with
     *                 {@code replacedThisBuild = true}) a success note just before this process is
     *                 torn down. Never leaves the caller's progress dialog up forever.
     */
    public static void uninstallSelfAsync(final Context context, final Callback callback) {
        final Context app = context.getApplicationContext();
        CarDeckBgPool.execute(new Runnable() {
            @Override
            public void run() {
                List<FactoryBackup.Entry> list = FactoryBackup.report(app);
                if (list.isEmpty()) {
                    post(callback, "没有原厂备份，已拒绝卸载：卸载后桌面与状态栏会消失。请先放入原厂 APK 并重新扫描。",
                            false);
                    return;
                }
                File dir = FactoryBackup.exportForManualRecovery(app);
                if (dir == null) {
                    post(callback, "备份导出到内部存储失败，已拒绝卸载。请插入 U 盘或检查存储权限。", false);
                    return;
                }
                for (FactoryBackup.Entry e : list) {
                    File copy = new File(dir, e.file.getName());
                    if (!copy.isFile() || copy.length() != e.bytes) {
                        post(callback, "备份校验失败（" + copy.getName()
                                + "），已拒绝卸载。", false);
                        return;
                    }
                }
                int result = deleteOwnPackage(app);
                Log.i(TAG, "uninstall self result=" + result);
                Diag.data(app, "FACTORY.uninstall", "result=" + result + " backup="
                        + dir.getAbsolutePath());
                // Always report back: the progress dialog is not cancelable, so every path must
                // end in a callback or the settings UI hangs forever.
                if (result == DELETE_SUCCEEDED) {
                    post(callback, "已卸载 " + app.getPackageName()
                            + "，系统即将切回原厂桌面与状态栏。", true);
                } else if (result == DELETE_TIMEOUT) {
                    post(callback, "卸载超过 " + (DELETE_TIMEOUT_MS / 1000)
                            + " 秒未返回结果，已停止等待。可稍后重试，或使用 adb uninstall "
                            + app.getPackageName(), false);
                } else {
                    post(callback, "卸载失败（代码 " + result + "），可尝试 adb uninstall "
                            + app.getPackageName(), false);
                }
            }
        });
    }

    /** {@code PackageManager.DELETE_SUCCEEDED} (hidden). */
    static final int DELETE_SUCCEEDED = 1;
    /** Local sentinel: the reflective call itself failed. */
    static final int DELETE_INVOKE_FAILED = -1000;
    /** Local sentinel: no {@code packageDeleted} callback within {@link #DELETE_TIMEOUT_MS}. */
    static final int DELETE_TIMEOUT = -1001;
    static final long DELETE_TIMEOUT_MS = 45000L;

    /**
     * Calls the hidden {@code deletePackage} and blocks (on the caller's background thread) until
     * {@code IPackageDeleteObserver.packageDeleted} reports, or the timeout elapses.
     *
     * @return the platform return code, {@link #DELETE_INVOKE_FAILED} or {@link #DELETE_TIMEOUT}
     */
    private static int deleteOwnPackage(Context context) {
        String pkg = context.getPackageName();
        final java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
        final int[] resultHolder = {DELETE_TIMEOUT};
        try {
            final String descriptor = "android.content.pm.IPackageDeleteObserver";
            Class<?> type = Class.forName(descriptor);
            android.content.pm.PackageManager pm = context.getPackageManager();
            java.lang.reflect.Method delete = pm.getClass().getMethod(
                    "deletePackage", String.class, type, int.class);
            delete.setAccessible(true);
            final android.os.Binder callback = new android.os.Binder() {
                @Override
                protected boolean onTransact(int code, android.os.Parcel data,
                        android.os.Parcel reply, int flags) throws android.os.RemoteException {
                    if (code == INTERFACE_TRANSACTION && reply != null) {
                        reply.writeString(descriptor);
                        return true;
                    }
                    if (code != FIRST_CALL_TRANSACTION) {
                        return super.onTransact(code, data, reply, flags);
                    }
                    data.enforceInterface(descriptor);
                    String reported = data.readString();
                    int result = data.readInt();
                    if (reply != null) reply.writeNoException();
                    Log.i(TAG, "uninstall callback pkg=" + reported + " result=" + result);
                    synchronized (resultHolder) {
                        resultHolder[0] = result;
                    }
                    done.countDown();
                    return true;
                }
            };
            Object observer = java.lang.reflect.Proxy.newProxyInstance(
                    FactoryRollback.class.getClassLoader(), new Class<?>[] {type},
                    new java.lang.reflect.InvocationHandler() {
                        @Override
                        public Object invoke(Object proxy, java.lang.reflect.Method method,
                                Object[] args) {
                            if ("asBinder".equals(method.getName())) return callback;
                            if ("hashCode".equals(method.getName())) {
                                return System.identityHashCode(proxy);
                            }
                            if ("equals".equals(method.getName())) {
                                return args != null && args.length == 1 && proxy == args[0];
                            }
                            if ("toString".equals(method.getName())) return "DeleteObserver";
                            return null;
                        }
                    });
            delete.invoke(pm, pkg, observer, 0);
        } catch (Throwable failure) {
            Log.w(TAG, "deletePackage failed pkg=" + pkg, failure);
            return DELETE_INVOKE_FAILED;
        }
        try {
            if (!done.await(DELETE_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                Log.w(TAG, "deletePackage timed out pkg=" + pkg);
                return DELETE_TIMEOUT;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return DELETE_TIMEOUT;
        }
        synchronized (resultHolder) {
            return resultHolder[0];
        }
    }

    private static void clearStaging(File staging) {
        if (staging == null) return;
        File[] files = staging.listFiles();
        if (files == null) return;
        for (File file : files) {
            if (file.isFile()) file.delete();
        }
    }

    /**
     * Last resort: hand the staged APK to the platform package installer. On the 4.4.2 car that is
     * the same dialog the factory update path shows, and it keeps the promise "never leave the user
     * without a launcher" even when the in-process install is refused.
     */
    private static void openSystemInstaller(Context context, File apk) {
        if (apk == null || !apk.isFile()) return;
        try {
            android.content.Intent intent = new android.content.Intent(android.content.Intent.ACTION_VIEW);
            intent.setDataAndType(android.net.Uri.fromFile(apk),
                    "application/vnd.android.package-archive");
            intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK
                    | android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION);
            context.startActivity(intent);
            Log.i(TAG, "install refused, opened the system installer for " + apk.getName());
        } catch (Throwable t) {
            Log.w(TAG, "cannot open the system installer for " + apk, t);
        }
    }

    /** Copies the snapshot to app-private staging, verifies SHA-256, and sets 0644 perms. */
    private static File stageTo(Context context, File staging, FactoryBackup.Entry entry) {
        if (staging == null || entry == null || !entry.isUsable()) return null;
        if (!FactoryBackup.isSafeToken(entry.packageName)
                || !FactoryBackup.isAllowedPackage(entry.packageName)
                || entry.versionCode <= 0) {
            Log.w(TAG, "stage rejected invalid entry: " + entry.packageName);
            return null;
        }
        File dest = new File(staging, entry.packageName + "-" + entry.versionCode + ".apk");
        try {
            java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
            java.io.InputStream in = new java.io.FileInputStream(entry.file);
            try {
                java.io.OutputStream out = new java.io.FileOutputStream(dest);
                try {
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = in.read(buf)) >= 0) {
                        if (n > 0) {
                            out.write(buf, 0, n);
                            digest.update(buf, 0, n);
                        }
                    }
                    out.flush();
                } finally {
                    out.close();
                }
            } finally {
                in.close();
            }
            if (entry.bytes > 0L && dest.length() != entry.bytes) {
                dest.delete();
                Log.w(TAG, "stage size mismatch " + dest);
                return null;
            }
            if (entry.sha256 != null && entry.sha256.length() > 0) {
                byte[] d = digest.digest();
                StringBuilder hex = new StringBuilder(d.length * 2);
                for (int i = 0; i < d.length; i++) {
                    int v = d[i] & 0xFF;
                    if (v < 16) hex.append('0');
                    hex.append(Integer.toHexString(v));
                }
                if (!entry.sha256.equalsIgnoreCase(hex.toString())) {
                    dest.delete();
                    Log.w(TAG, "stage sha256 mismatch " + dest);
                    return null;
                }
            }
            FactoryBackup.prepareReadableForSystemServer(context, dest);
            return dest;
        } catch (Throwable t) {
            dest.delete();
            Log.w(TAG, "stage failed " + entry.file, t);
            return null;
        }
    }

    private static void append(StringBuilder sb, FactoryBackup.Entry entry, boolean ok) {
        if (sb.length() > 0) sb.append("; ");
        sb.append(entry.packageName).append(' ').append(entry.versionName).append(" -> ")
                .append(ok ? "installed" : "failed");
    }

    private static String shortName(String pkg) {
        if ("com.android.systemui".equals(pkg)) return "SystemUI";
        if ("com.android.launcherWT".equals(pkg)) return "桌面";
        return pkg;
    }

    private static void post(final Callback callback, final String summary,
            final boolean replaced) {
        if (callback == null) return;
        new Handler(Looper.getMainLooper()).post(new Runnable() {
            @Override
            public void run() {
                callback.onDone(summary, replaced);
            }
        });
    }
}
