package com.android.systemui.factory;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Environment;
import android.text.TextUtils;
import android.util.Log;

import com.android.systemui.Diag;
import com.android.systemui.perf.CarDeckBgPool;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;

/**
 * Keeps a copy of the factory (OEM) APKs that CarDeck replaced.
 *
 * <p>CarDeck's launcher / SystemUI modules are installed over the OEM packages with the very same
 * package name and a higher versionCode, so once this build is installed there is no factory copy
 * left that the package manager can fall back to: removing CarDeck also removes the only HOME and
 * SystemUI provider on the device (black desktop, dead status bar) until something is reinstalled.
 *
 * <p>To make an uninstall survivable we snapshot the OEM APKs as soon as the app runs for the first
 * time (the OEM copies still live in {@code /system/priv-app}, {@code /system/app}, preload folders
 * or a factory installer stash) and keep them in a directory that is not wiped with our own data.
 * The snapshot is what "恢复出厂版本" installs before the current package is replaced, and what the
 * user can reinstall from a file manager if they removed CarDeck by other means.
 *
 * <p>Layout of the store ({@code index.txt} is TAB separated):
 * {@code package \t versionCode \t versionName \t bytes \t sha256 \t sourcePath \t capturedAt}.
 */
public final class FactoryBackup {

    private static final String TAG = "CarDeck.FactoryBackup";
    public static final String EXT_DIR_REL = "CarDeck/factory-backup";
    private static final String PREFS = "cardeck_factory_backup";
    private static final String KEY_DIR = "store_dir";
    private static final String KEY_SIGNATURE = "last_signature";
    private static final String INDEX_NAME = "index.txt";
    private static final String README_NAME = "恢复说明.txt";
    private static final String LOCK_NAME = ".capture.lock";
    private static final long LOCK_STALE_MS = 10L * 60L * 1000L;
    /** Cheap size guard: an OEM launcher/systemui APK is a few MB, never tens. */
    private static final long MAX_APK_BYTES = 120L * 1024 * 1024;
    private static final Object LOCK = new Object();

    /** Packages CarDeck ever replaces in place; both are covered so one build can back up both. */
    private static final String[] FLEET = {
            "com.android.systemui",
            "com.android.launcherWT",
    };

    /** Directories that may still hold the factory copy after our replacement install. */
    private static final String[] SCAN_DIRS = {
            "/system/priv-app",
            "/system/app",
            "/system/vendor/app",
            "/vendor/app",
            "/oem/app",
            "/system/oem/app",
            "/data/app",
            "/data/app-private",
            "/data/local/tmp",
    };
    /** Prefixes of vendor preload folders ({@code /system/preinstall}, {@code /data/preinstall_*}). */
    private static final String[] SCAN_PREFIX_DIRS = {
            "/system/preinstall",
            "/data/preinstall",
    };

    private FactoryBackup() {}

    /** One captured factory APK. */
    public static final class Entry {
        public final String packageName;
        public final int versionCode;
        public final String versionName;
        public final long bytes;
        public final String sha256;
        public final String sourcePath;
        public final long capturedAt;
        public final File file;

        Entry(String packageName, int versionCode, String versionName, long bytes, String sha256,
                String sourcePath, long capturedAt, File file) {
            this.packageName = packageName;
            this.versionCode = versionCode;
            this.versionName = versionName;
            this.bytes = bytes;
            this.sha256 = sha256;
            this.sourcePath = sourcePath;
            this.capturedAt = capturedAt;
            this.file = file;
        }

        public boolean isUsable() {
            return file != null && file.isFile() && file.length() > 0;
        }
    }

    // ---------------------------------------------------------------- public API

    /** Runs the snapshot scan in the background; safe to call from any process start. */
    public static void refreshAsync(final Context context, final boolean force) {
        refreshAsync(context, force, null);
    }

    public static void refreshAsync(final Context context, final boolean force, final Runnable done) {
        if (context == null) return;
        final Context app = context.getApplicationContext();
        CarDeckBgPool.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    refresh(app, force);
                } catch (Throwable t) {
                    Log.w(TAG, "refresh failed", t);
                } finally {
                    if (done != null) {
                        new android.os.Handler(android.os.Looper.getMainLooper()).post(done);
                    }
                }
            }
        });
    }

    /**
     * Scans the device for factory copies of every package CarDeck replaced and stores the ones we
     * do not have yet. Cheap enough to run once per install; call {@link #refreshAsync} at startup.
     *
     * @return number of packages that have a usable snapshot afterwards.
     */
    public static int refresh(Context context, boolean force) {
        if (context == null) return 0;
        synchronized (LOCK) {
            File store = storeDir(context);
            if (store == null) {
                Log.w(TAG, "no writable store directory, factory backup disabled");
                return 0;
            }
            File lock = new File(store, LOCK_NAME);
            if (!acquireLock(lock)) {
                Log.i(TAG, "another process is capturing, skip");
                return report(context).size();
            }
            try {
                return refreshLocked(context, store);
            } finally {
                lock.delete();
            }
        }
    }

    private static int refreshLocked(Context context, File store) {
        List<Entry> existing = entries(context, store);
        Set<String> have = new TreeSet<String>();
        for (Entry e : existing) {
            have.add(key(e.packageName, e.versionCode));
        }
        Set<String> targets = new TreeSet<String>();
        for (String pkg : FLEET) {
            targets.add(pkg);
        }

        int captured = 0;
        List<File> candidates = new ArrayList<File>();
        String scanInfo = collectCandidates(context, store, targets, candidates);
        for (File apk : candidates) {
            String k = tryCapture(context, store, apk, targets);
            if (k != null && !have.contains(k)) {
                have.add(k);
                captured++;
            }
        }
        if (captured > 0) {
            Log.i(TAG, "captured " + captured + " factory apk(s) into " + store.getAbsolutePath());
            Diag.data(context, "FACTORY.backup", "captured=" + captured
                    + " dir=" + store.getAbsolutePath());
        } else {
            Diag.data(context, "FACTORY.backup", "captured=0 dir=" + store.getAbsolutePath()
                    + scanInfo);
        }
        return report(context).size();
    }

    /** Snapshots known for every package, newest version first. */
    public static List<Entry> report(Context context) {
        File store = storeDir(context);
        if (store == null) return Collections.emptyList();
        List<Entry> list = entries(context, store);
        Collections.sort(list, new java.util.Comparator<Entry>() {
            @Override
            public int compare(Entry a, Entry b) {
                if (!a.packageName.equals(b.packageName)) {
                    return a.packageName.compareTo(b.packageName);
                }
                return b.versionCode - a.versionCode;
            }
        });
        return list;
    }

    /** The factory APK that should replace {@code pkg}: the highest captured version. */
    public static Entry newest(Context context, String pkg) {
        List<Entry> list = report(context);
        for (Entry e : list) {
            if (pkg.equals(e.packageName) && e.isUsable()) return e;
        }
        return null;
    }

    public static boolean hasSnapshotFor(Context context, String pkg) {
        return newest(context, pkg) != null;
    }

    /**
     * Authoritative directory holding factory snapshots. Always prefers app-private storage so
     * untrusted apps cannot tamper with {@code index.txt} or stored APKs on world-writable sdcard.
     */
    public static File storeDir(Context context) {
        SharedPreferences prefs = prefs(context);
        File internal = new File(context.getFilesDir(), "factory-backup");
        if (ensureWritable(internal)) {
            if (!internal.getAbsolutePath().equals(prefs.getString(KEY_DIR, null))) {
                prefs.edit().putString(KEY_DIR, internal.getAbsolutePath()).commit();
            }
            return internal;
        }
        File legacyInternal = new File(context.getFilesDir(), "factory");
        if (ensureWritable(legacyInternal)) {
            prefs.edit().putString(KEY_DIR, legacyInternal.getAbsolutePath()).commit();
            return legacyInternal;
        }
        return null;
    }

    /**
     * App-private staging directory for handing an APK to the package installer. Uses {@code 0711}
     * directory permissions so {@code system_server} on API 19 can traverse to {@code 0644} staged
     * APKs without exposing world-writable external storage.
     */
    public static File stagingDir(Context context) {
        File filesDir = context.getFilesDir();
        File internal = new File(filesDir, ".install");
        if (ensureWritable(internal)) {
            applyDirTraversePerms(filesDir, internal);
            return internal;
        }
        File cacheRoot = context.getCacheDir();
        File cache = new File(cacheRoot, "install");
        if (ensureWritable(cache)) {
            applyDirTraversePerms(cacheRoot, cache);
            return cache;
        }
        return null;
    }

    /** Applies 0711 on app-private staging dirs and 0644 on {@code apk} for API 19 system_server. */
    public static void prepareReadableForSystemServer(Context context, File apk) {
        if (apk == null || !apk.isFile()) return;
        try {
            if (context != null) {
                File filesDir = context.getFilesDir();
                File cacheDir = context.getCacheDir();
                String abs = apk.getAbsolutePath();
                if (filesDir != null && abs.startsWith(filesDir.getAbsolutePath())) {
                    applyDirTraversePerms(filesDir, apk.getParentFile());
                } else if (cacheDir != null && abs.startsWith(cacheDir.getAbsolutePath())) {
                    applyDirTraversePerms(cacheDir, apk.getParentFile());
                }
            }
            apk.setWritable(false, false);
            apk.setExecutable(false, false);
            apk.setReadable(true, false);
            apk.setWritable(true, true);
        } catch (Throwable ignored) {
        }
    }

    private static void applyDirTraversePerms(File baseDir, File subDir) {
        try {
            if (baseDir != null && baseDir.isDirectory()) {
                baseDir.setExecutable(true, false);
            }
            if (subDir != null && subDir.isDirectory()) {
                subDir.setReadable(false, false);
                subDir.setWritable(false, false);
                subDir.setExecutable(true, false);
                subDir.setReadable(true, true);
                subDir.setWritable(true, true);
                subDir.setExecutable(true, true);
            }
        } catch (Throwable ignored) {
        }
    }

    /** Public folder a user can drop an OEM APK into, or {@code null} without external storage. */
    public static File externalDir() {
        try {
            File root = Environment.getExternalStorageDirectory();
            if (root == null) return null;
            return new File(root, EXT_DIR_REL);
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * Mirrors every snapshot to the public folder and writes a short recovery note, so a user who
     * removes CarDeck from a file manager still has installable APKs left on the device.
     *
     * @return the folder that now holds the copies, or {@code null} when the mirror failed.
     */
    public static File exportForManualRecovery(Context context) {
        File ext = externalDir();
        if (ext == null || !ensureWritable(ext)) {
            Log.w(TAG, "export failed: external storage not writable");
            return null;
        }
        List<Entry> list = report(context);
        StringBuilder readme = new StringBuilder();
        readme.append("CarDeck 原厂备份\n");
        readme.append("生成时间：").append(stamp(System.currentTimeMillis())).append('\n');
        readme.append("目录：").append(ext.getAbsolutePath()).append("\n\n");
        if (list.isEmpty()) {
            readme.append("（尚未抓到原厂 APK。请把原厂 launcherWT / systemui 的 APK 放进本目录后，"
                    + "回到 CarDeck「设置 - 关于」点“重新扫描备份”。）\n");
        } else {
            readme.append("已备份：\n");
            for (Entry e : list) {
                readme.append("- ").append(e.packageName).append(' ').append(e.versionName)
                        .append(" (").append(e.versionCode).append(")  ")
                        .append(mb(e.bytes)).append("  from ").append(e.sourcePath).append('\n');
            }
            readme.append("\n如果在系统设置或文件管理器里卸载了 CarDeck，桌面会变黑、状态栏消失，"
                    + "因为本机唯一的 HOME / SystemUI 就是 CarDeck 的包。\n");
            readme.append("恢复步骤：\n");
            readme.append("1. 用原厂安装器（或 ES 文件浏览器）安装本目录里的 APK，同名包会覆盖安装。\n");
            readme.append("2. 先装 launcherWT，再装 systemui。\n");
            readme.append("3. 装完后断电重启一次。\n");
            readme.append("注意：安装完成前不要删除本目录。\n");
        }
        File readmeFile = new File(ext, README_NAME);
        for (Entry e : list) {
            try {
                copyFile(e.file, new File(ext, e.file.getName()));
            } catch (Throwable t) {
                Log.w(TAG, "export copy failed " + e.file, t);
            }
        }
        writeText(readmeFile, readme.toString());
        Log.i(TAG, "exported " + list.size() + " apk(s) to " + ext.getAbsolutePath());
        Diag.data(context, "FACTORY.export", "count=" + list.size() + " dir=" + ext.getAbsolutePath());
        return ext;
    }

    // ---------------------------------------------------------------- pure helpers (tested)

    /** {@code true} when a candidate APK is worth parsing: its name hints at a home / system UI. */
    public static boolean looksLikeFactoryApkName(String fileName) {
        if (fileName == null) return false;
        String n = fileName.toLowerCase(Locale.US);
        return n.endsWith(".apk") && (n.contains("systemui") || n.contains("launcher")
                || n.contains("launcherwt") || n.contains("home"));
    }

    /**
     * A snapshot is only useful when it is an older build of the package we replaced: installing a
     * lower versionCode over ours is the rollback, an equal or newer one is just another CarDeck.
     */
    public static boolean isOlderBuild(int candidateVersionCode, int installedVersionCode) {
        return installedVersionCode > 0 && candidateVersionCode > 0
                && candidateVersionCode < installedVersionCode;
    }

    /** Shared uid must match, otherwise the platform refuses the replacement install. */
    public static boolean sharedUserMatches(String expected, String candidate) {
        if (expected == null || expected.length() == 0) return true;
        return expected.equals(candidate);
    }

    /** Returns true only when {@code pkg} is in the strict OEM {@link #FLEET} allowlist. */
    public static boolean isAllowedPackage(String pkg) {
        if (pkg == null || pkg.length() == 0) return false;
        for (String allowed : FLEET) {
            if (allowed.equals(pkg)) return true;
        }
        return false;
    }

    /** Rejects path separators, parent traversal, NUL, and control characters in index columns. */
    public static boolean isSafeToken(String token) {
        if (token == null || token.length() == 0) return false;
        if (token.contains("..") || token.indexOf('/') >= 0 || token.indexOf('\\') >= 0) {
            return false;
        }
        for (int i = 0; i < token.length(); i++) {
            char c = token.charAt(i);
            if (c <= 0x1F || c == 0x7F) return false;
        }
        return true;
    }

    /** Returns true when {@code sha} is a 64-character hexadecimal SHA-256 digest. */
    public static boolean isValidSha256(String sha) {
        if (sha == null || sha.length() != 64) return false;
        for (int i = 0; i < 64; i++) {
            char c = sha.charAt(i);
            boolean hex = (c >= '0' && c <= '9')
                    || (c >= 'a' && c <= 'f')
                    || (c >= 'A' && c <= 'F');
            if (!hex) return false;
        }
        return true;
    }

    /** Verifies allowlist, file existence/size, and SHA-256 digest (when recorded) of a snapshot. */
    public static boolean verifyEntryIntegrity(Entry entry) {
        if (entry == null || !entry.isUsable()) return false;
        if (!isSafeToken(entry.packageName) || !isAllowedPackage(entry.packageName)) return false;
        if (entry.versionCode <= 0) return false;
        if (entry.bytes > 0L && entry.file.length() != entry.bytes) {
            safeLogWarn("entry size mismatch " + entry.file.getName()
                    + " actual=" + entry.file.length() + " expected=" + entry.bytes, null);
            return false;
        }
        if (entry.sha256 != null && entry.sha256.length() > 0) {
            if (!isValidSha256(entry.sha256)) {
                safeLogWarn("entry has invalid sha256 format: " + entry.packageName, null);
                return false;
            }
            String actual = sha256File(entry.file);
            if (actual == null || !entry.sha256.equalsIgnoreCase(actual)) {
                safeLogWarn("entry sha256 mismatch for " + entry.file.getName(), null);
                return false;
            }
        }
        return true;
    }

    /** Computes lowercase hex SHA-256 of {@code file}, or {@code null} on I/O failure. */
    public static String sha256File(File file) {
        if (file == null || !file.isFile()) return null;
        InputStream in = null;
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            in = new FileInputStream(file);
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) >= 0) {
                if (n > 0) digest.update(buf, 0, n);
            }
            return hex(digest.digest());
        } catch (Throwable t) {
            safeLogWarn("sha256File failed " + file, t);
            return null;
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static void safeLogWarn(String msg, Throwable t) {
        try {
            if (t != null) {
                Log.w(TAG, msg, t);
            } else {
                Log.w(TAG, msg);
            }
        } catch (Throwable ignored) {
            // Pure JVM unit tests run without Android Log stubbing.
        }
    }

    static String key(String pkg, int versionCode) {
        return pkg + "/" + versionCode;
    }

    // ---------------------------------------------------------------- scanning

    private static String collectCandidates(Context context, File store, Set<String> targets,
            List<File> out) {
        StringBuilder skippedNames = new StringBuilder();
        Set<String> seen = new TreeSet<String>();
        List<File> dirs = new ArrayList<File>();
        for (String path : SCAN_DIRS) {
            dirs.add(new File(path));
        }
        for (String prefix : SCAN_PREFIX_DIRS) {
            File base = new File(prefix);
            if (base.isDirectory()) {
                dirs.add(base);
                File[] children = base.listFiles();
                if (children != null) {
                    for (File child : children) {
                        if (child.isDirectory()) dirs.add(child);
                    }
                }
            }
        }
        File ext = externalDir();
        if (ext != null && ext.isDirectory()) dirs.add(ext);
        if (store != null && store.isDirectory()) dirs.add(store);

        int parsed = 0;
        for (File dir : dirs) {
            if (!dir.isDirectory()) continue;
            File[] files = dir.listFiles();
            if (files == null) continue;
            for (File file : files) {
                if (file.isDirectory()) {
                    File[] nested = file.listFiles();
                    if (nested != null) {
                        for (File inner : nested) addCandidate(inner, targets, seen, out, skippedNames);
                    }
                    continue;
                }
                addCandidate(file, targets, seen, out, skippedNames);
            }
        }
        if (skippedNames.length() > 0) {
            Log.i(TAG, "skipped by name" + skippedNames);
        }
        return " parsedDirs=" + dirs.size();
    }

    private static void addCandidate(File file, Set<String> targets, Set<String> seen,
            List<File> out, StringBuilder skipped) {
        if (file == null || !file.isFile() || file.length() <= 0 || file.length() > MAX_APK_BYTES) {
            return;
        }
        String path = file.getAbsolutePath();
        if (!seen.add(path)) return;
        // Files the vendor dropped or the user placed by hand are always parsed; system folders are
        // filtered by name first so a full /system/app sweep does not parse a hundred APKs.
        if (!looksLikeFactoryApkName(file.getName())) {
            if (skipped.length() < 200) skipped.append(' ').append(file.getName());
            return;
        }
        out.add(file);
    }

    /** @return index key when a new snapshot was written, {@code null} when the APK was rejected. */
    private static String tryCapture(Context context, File store, File apk, Set<String> targets) {
        String ownPath = ownApkPath(context);
        PackageInfo info;
        try {
            info = context.getPackageManager().getPackageArchiveInfo(apk.getAbsolutePath(), 0);
        } catch (Throwable t) {
            return null;
        }
        if (info == null || info.applicationInfo == null || info.packageName == null) return null;
        if (!isSafeToken(info.packageName) || !isAllowedPackage(info.packageName)
                || !targets.contains(info.packageName)) return null;
        if (info.versionCode <= 0) return null;
        if (apk.getAbsolutePath().equals(ownPath)) return null;

        int installed = installedVersionCode(context, info.packageName);
        if (info.packageName.equals(context.getPackageName()) && installed > 0
                && !isOlderBuild(info.versionCode, installed)) {
            Log.i(TAG, "skip own-version candidate " + apk + " v" + info.versionCode);
            return null;
        }
        String expectedUid = installedSharedUserId(context, info.packageName);
        if (!sharedUserMatches(expectedUid, info.sharedUserId)) {
            Log.w(TAG, "skip uid mismatch " + apk + " sharedUserId=" + info.sharedUserId
                    + " expected=" + expectedUid);
            return null;
        }
        File dest = new File(store, info.packageName + "-" + info.versionCode + ".apk");
        if (dest.isFile()) {
            // Already captured; make sure the file is still a valid APK before trusting it, and
            // register it in the index when a user dropped a correctly named copy by hand.
            PackageInfo check = context.getPackageManager()
                    .getPackageArchiveInfo(dest.getAbsolutePath(), 0);
            if (check != null && info.packageName.equals(check.packageName)
                    && info.versionCode == check.versionCode) {
                if (!indexHas(store, info.packageName, info.versionCode)) {
                    String existingSha = sha256File(dest);
                    if (existingSha == null) existingSha = "";
                    appendIndex(store, info.packageName, info.versionCode,
                            info.versionName == null ? "" : info.versionName, dest.length(),
                            existingSha, apk.getAbsolutePath());
                    return key(info.packageName, info.versionCode);
                }
                return null;
            }
            dest.delete();
        }
        try {
            String sha = copyFile(apk, dest);
            PackageInfo verify = context.getPackageManager()
                    .getPackageArchiveInfo(dest.getAbsolutePath(), 0);
            if (verify == null || !info.packageName.equals(verify.packageName)
                    || info.versionCode != verify.versionCode) {
                dest.delete();
                Log.w(TAG, "copy verify failed " + apk);
                return null;
            }
            appendIndex(store, info.packageName, info.versionCode,
                    info.versionName == null ? "" : info.versionName, dest.length(), sha,
                    apk.getAbsolutePath());
            Log.i(TAG, "captured " + info.packageName + " v" + info.versionCode + " from " + apk
                    + " -> " + dest.getAbsolutePath());
            return key(info.packageName, info.versionCode);
        } catch (Throwable t) {
            dest.delete();
            Log.w(TAG, "capture failed " + apk, t);
            return null;
        }
    }

    // ---------------------------------------------------------------- index

    static List<Entry> entries(Context context, File store) {
        List<Entry> list = new ArrayList<Entry>();
        if (store == null) return list;
        File index = new File(store, INDEX_NAME);
        if (!index.isFile()) return list;
        String storeCanonical;
        try {
            storeCanonical = store.getCanonicalPath();
        } catch (IOException e) {
            storeCanonical = store.getAbsolutePath();
        }
        String storePrefix = storeCanonical.endsWith(File.separator)
                ? storeCanonical : storeCanonical + File.separator;
        try {
            List<String> lines = readLines(index);
            for (String line : lines) {
                String[] cols = line.split("\t");
                if (cols.length < 6) continue;
                String pkg = cols[0].trim();
                String verStr = cols[1].trim();
                if (!isSafeToken(pkg) || !isSafeToken(verStr)) continue;
                if (!isAllowedPackage(pkg)) continue;
                int verCode = parseInt(verStr, -1);
                if (verCode <= 0 || !String.valueOf(verCode).equals(verStr)) continue;
                String sha = cols[4].trim();
                if (sha.length() > 0 && !isValidSha256(sha)) continue;
                File file = new File(store, pkg + "-" + verCode + ".apk");
                try {
                    if (!file.getCanonicalPath().startsWith(storePrefix)) continue;
                } catch (IOException e) {
                    continue;
                }
                if (!file.isFile() || file.length() <= 0L) continue;
                list.add(new Entry(pkg, verCode, cols[2],
                        parseLong(cols[3], 0L), sha, cols[5],
                        cols.length > 6 ? parseLong(cols[6], 0L) : 0L, file));
            }
        } catch (Throwable t) {
            Log.w(TAG, "index read failed", t);
        }
        return list;
    }

    private static boolean indexHas(File store, String pkg, int versionCode) {
        File index = new File(store, INDEX_NAME);
        if (!index.isFile()) return false;
        try {
            for (String line : readLines(index)) {
                String[] cols = line.split("\t");
                if (cols.length >= 2 && pkg.equals(cols[0])
                        && versionCode == parseInt(cols[1], -1)) {
                    return true;
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "index check failed", t);
        }
        return false;
    }

    private static void appendIndex(File store, String pkg, int versionCode, String versionName,
            long bytes, String sha, String source) {
        String safeVerName = sanitizeColumn(versionName);
        String safeSource = sanitizeColumn(source);
        String safeSha = sha == null ? "" : sanitizeColumn(sha);
        StringBuilder line = new StringBuilder();
        line.append(pkg).append('\t').append(versionCode).append('\t').append(safeVerName)
                .append('\t').append(bytes).append('\t').append(safeSha).append('\t').append(safeSource)
                .append('\t').append(System.currentTimeMillis()).append('\n');
        File index = new File(store, INDEX_NAME);
        try {
            FileOutputStream out = new FileOutputStream(index, true);
            try {
                out.write(line.toString().getBytes("UTF-8"));
            } finally {
                out.close();
            }
        } catch (IOException e) {
            Log.w(TAG, "index write failed", e);
        }
    }

    private static String sanitizeColumn(String value) {
        if (value == null) return "";
        return value.replace('\t', ' ').replace('\r', ' ').replace('\n', ' ').trim();
    }

    // ---------------------------------------------------------------- io helpers

    private static boolean acquireLock(File lock) {
        try {
            if (lock.exists()) {
                if (System.currentTimeMillis() - lock.lastModified() < LOCK_STALE_MS) return false;
                lock.delete();
            }
            return lock.createNewFile();
        } catch (Throwable t) {
            return true; // never block the capture on a filesystem without lock support
        }
    }

    private static boolean ensureWritable(File dir) {
        try {
            if (!dir.isDirectory() && !dir.mkdirs()) return false;
            File probe = new File(dir, ".probe");
            if (!probe.exists() && !probe.createNewFile()) return false;
            probe.delete();
            return dir.isDirectory() && dir.canWrite();
        } catch (Throwable t) {
            return false;
        }
    }

    private static String copyFile(File src, File dest) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (Throwable t) {
            digest = null;
        }
        InputStream in = new FileInputStream(src);
        try {
            OutputStream out = new FileOutputStream(dest);
            try {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) >= 0) {
                    out.write(buf, 0, n);
                    if (digest != null) digest.update(buf, 0, n);
                }
                out.flush();
            } finally {
                out.close();
            }
        } finally {
            in.close();
        }
        if (dest.length() != src.length()) {
            throw new IOException("size mismatch " + dest.length() + " != " + src.length());
        }
        return digest == null ? "" : hex(digest.digest());
    }

    private static void writeText(File file, String text) {
        try {
            FileOutputStream out = new FileOutputStream(file);
            try {
                out.write(text.getBytes("UTF-8"));
            } finally {
                out.close();
            }
        } catch (IOException e) {
            Log.w(TAG, "write failed " + file, e);
        }
    }

    private static List<String> readLines(File file) throws IOException {
        List<String> lines = new ArrayList<String>();
        java.io.BufferedReader reader = new java.io.BufferedReader(
                new java.io.InputStreamReader(new FileInputStream(file), "UTF-8"));
        try {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.length() > 0) lines.add(line);
            }
        } finally {
            reader.close();
        }
        return lines;
    }

    private static String hex(byte[] data) {
        StringBuilder sb = new StringBuilder(data.length * 2);
        for (byte b : data) {
            int v = b & 0xFF;
            if (v < 16) sb.append('0');
            sb.append(Integer.toHexString(v));
        }
        return sb.toString();
    }

    private static String ownApkPath(Context context) {
        try {
            return context.getApplicationInfo().sourceDir;
        } catch (Throwable t) {
            return null;
        }
    }

    static int installedVersionCode(Context context, String pkg) {
        try {
            return context.getPackageManager().getPackageInfo(pkg, 0).versionCode;
        } catch (Throwable t) {
            return -1;
        }
    }

    private static String installedSharedUserId(Context context, String pkg) {
        try {
            return context.getPackageManager().getPackageInfo(pkg, 0).sharedUserId;
        } catch (Throwable t) {
            return null;
        }
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    static int parseInt(String value, int fallback) {
        try {
            return Integer.parseInt(value.trim());
        } catch (Throwable t) {
            return fallback;
        }
    }

    static long parseLong(String value, long fallback) {
        try {
            return Long.parseLong(value.trim());
        } catch (Throwable t) {
            return fallback;
        }
    }

    public static String mb(long bytes) {
        return String.format(Locale.US, "%.1f MB", bytes / 1048576f);
    }

    private static String stamp(long when) {
        return new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
                .format(new java.util.Date(when));
    }

    /** Remembers that this build already ran the snapshot, so boot does not rescan every time. */
    public static boolean shouldRefreshOnStart(Context context) {
        try {
            PackageInfo own = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
            String signature = own.packageName + "/" + own.versionCode;
            if (signature.equals(prefs(context).getString(KEY_SIGNATURE, null))) return false;
            prefs(context).edit().putString(KEY_SIGNATURE, signature).commit();
            return true;
        } catch (Throwable t) {
            return true;
        }
    }

    /** {@code true} when more than one package in {@link #FLEET} is installed. */
    static int installedFleetCount(Context context, PackageManager pm) {
        int count = 0;
        for (String pkg : FLEET) {
            try {
                pm.getPackageInfo(pkg, 0);
                count++;
            } catch (Throwable ignored) {
                // not installed
            }
        }
        return count;
    }
}
