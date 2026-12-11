package com.android.systemui.softsettings;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.net.Uri;
import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;
import android.util.Log;

import java.io.Closeable;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.security.MessageDigest;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Installs a higher {@code versionCode} of this package over the copy in {@code /system/app}.
 * Android 4.4.2 allows that replacement into {@code /data/app} when the package name matches
 * and the new version is greater. {@code pm install -r} is the same call the shell uses.
 */
public final class UpdateInstaller {
    private static final String TAG = "CarDeck.Update";
    /** {@code PackageManager.INSTALL_REPLACE_EXISTING}. */
    private static final int INSTALL_REPLACE_EXISTING = 0x00000002;
    /** {@code PackageManager.INSTALL_ALLOW_DOWNGRADE}. */
    private static final int INSTALL_ALLOW_DOWNGRADE = 0x00000080;
    /** {@code PackageManager.INSTALL_SUCCEEDED}. */
    private static final int INSTALL_SUCCEEDED = 1;
    private static final long INSTALL_OBSERVER_TIMEOUT_SEC = 60L;
    private static final String INSTALL_OBSERVER_DESCRIPTOR =
            "android.content.pm.IPackageInstallObserver";

    private UpdateInstaller() {}

    /**
     * Verifies an APK before installation: optional SHA-256 digest, package name match, and
     * signing certificate match against the installed reference package.
     */
    @SuppressWarnings("deprecation")
    public static boolean verifyApkForInstall(Context ctx, File apk, String expectedPkg,
            boolean requireSameSignature, String expectedSha256) {
        if (ctx == null || apk == null || !apk.isFile() || apk.length() <= 0L) {
            Log.w(TAG, "verifyApkForInstall: invalid apk file");
            return false;
        }
        if (expectedSha256 != null && expectedSha256.trim().length() > 0) {
            String wanted = expectedSha256.trim().toLowerCase(Locale.US);
            String actual = computeSha256Hex(apk);
            if (actual == null || !constantTimeEquals(wanted, actual)) {
                Log.w(TAG, "verifyApkForInstall: sha256 mismatch for " + apk.getName());
                return false;
            }
        }
        PackageManager pm = ctx.getPackageManager();
        if (pm == null) {
            return false;
        }
        PackageInfo archive;
        try {
            archive = pm.getPackageArchiveInfo(apk.getAbsolutePath(),
                    PackageManager.GET_SIGNATURES);
        } catch (Throwable t) {
            Log.w(TAG, "verifyApkForInstall: failed to parse archive " + apk.getName(), t);
            return false;
        }
        if (archive == null || archive.packageName == null || archive.packageName.length() == 0) {
            Log.w(TAG, "verifyApkForInstall: unreadable APK manifest " + apk.getName());
            return false;
        }
        if (expectedPkg != null && expectedPkg.length() > 0
                && !expectedPkg.equals(archive.packageName)) {
            Log.w(TAG, "verifyApkForInstall: package mismatch got=" + archive.packageName
                    + " expected=" + expectedPkg);
            return false;
        }
        if (requireSameSignature) {
            PackageInfo ref = getInstalledWithSignatures(pm, expectedPkg, ctx.getPackageName());
            if (ref != null && ref.signatures != null && ref.signatures.length > 0) {
                if (archive.signatures == null || archive.signatures.length == 0) {
                    Log.w(TAG, "verifyApkForInstall: archive has no signatures " + apk.getName());
                    return false;
                }
                if (!signaturesMatch(ref.signatures, archive.signatures)) {
                    Log.w(TAG, "verifyApkForInstall: signature mismatch for "
                            + archive.packageName);
                    return false;
                }
            }
        }
        return true;
    }

    @SuppressWarnings("deprecation")
    private static PackageInfo getInstalledWithSignatures(PackageManager pm,
            String preferredPkg, String fallbackPkg) {
        if (preferredPkg != null && preferredPkg.length() > 0) {
            try {
                PackageInfo info = pm.getPackageInfo(preferredPkg, PackageManager.GET_SIGNATURES);
                if (info != null && info.signatures != null && info.signatures.length > 0) {
                    return info;
                }
            } catch (Throwable ignored) {
            }
        }
        if (fallbackPkg != null && fallbackPkg.length() > 0
                && !fallbackPkg.equals(preferredPkg)) {
            try {
                return pm.getPackageInfo(fallbackPkg, PackageManager.GET_SIGNATURES);
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    static boolean signaturesMatch(Signature[] expected, Signature[] actual) {
        if (expected == null || actual == null
                || expected.length == 0 || expected.length != actual.length) {
            return false;
        }
        Set<String> expectedSet = new HashSet<String>(expected.length);
        for (int i = 0; i < expected.length; i++) {
            if (expected[i] == null) return false;
            expectedSet.add(expected[i].toCharsString());
        }
        Set<String> actualSet = new HashSet<String>(actual.length);
        for (int i = 0; i < actual.length; i++) {
            if (actual[i] == null) return false;
            actualSet.add(actual[i].toCharsString());
        }
        return expectedSet.equals(actualSet);
    }

    public static String computeSha256Hex(File file) {
        if (file == null || !file.isFile()) return null;
        InputStream in = null;
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            in = new FileInputStream(file);
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) >= 0) {
                if (n > 0) md.update(buf, 0, n);
            }
            byte[] digest = md.digest();
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (int i = 0; i < digest.length; i++) {
                int v = digest[i] & 0xFF;
                if (v < 16) sb.append('0');
                sb.append(Integer.toHexString(v));
            }
            return sb.toString();
        } catch (Throwable t) {
            Log.w(TAG, "computeSha256Hex failed: " + t);
            return null;
        } finally {
            closeQuietly(in);
        }
    }

    private static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null || a.length() != b.length()) return false;
        int diff = 0;
        for (int i = 0; i < a.length(); i++) {
            diff |= a.charAt(i) ^ b.charAt(i);
        }
        return diff == 0;
    }

    public static boolean install(Context context, File apk) {
        return install(context, apk, false);
    }

    /**
     * @param allowDowngrade permits a lower {@code versionCode}, which is how a factory snapshot is
     *        installed over the CarDeck build that replaced it ({@code pm install -r -d}).
     */
    public static boolean install(Context context, File apk, boolean allowDowngrade) {
        if (context == null || apk == null || !apk.isFile()) {
            return false;
        }
        if (android.os.Build.VERSION.SDK_INT >= 21) {
            // Session install keeps the APK out of any path system_server has to open itself.
            if (InstallSession.install(context, apk, allowDowngrade)) {
                return true;
            }
        }
        // Android 4.4 (.2 on the car) has no sessions: the classic hidden installPackage call is
        // the workhorse there and system_server is allowed to read our staged file.
        Boolean pmApiResult = installViaPackageManager(context, apk, allowDowngrade);
        if (pmApiResult != null) {
            return pmApiResult.booleanValue();
        }
        Boolean installed = installViaPm(apk, allowDowngrade);
        return installed != null && installed.booleanValue();
    }

    /**
     * Invokes hidden {@code PackageManager#installPackage} with a raw Binder observer shim for
     * {@code IPackageInstallObserver#packageInstalled(String, int)}.
     *
     * @return {@code TRUE} when {@code returnCode == 1}, {@code FALSE} on install failure or
     *         timeout, or {@code null} when hidden {@code installPackage} is unavailable.
     */
    private static Boolean installViaPackageManager(Context context, File apk, boolean downgrade) {
        try {
            Class<?> observerType = Class.forName(INSTALL_OBSERVER_DESCRIPTOR);
            Method method = context.getPackageManager().getClass().getMethod(
                    "installPackage", Uri.class, observerType, int.class, String.class);
            final CountDownLatch latch = new CountDownLatch(1);
            final AtomicInteger returnCode = new AtomicInteger(Integer.MIN_VALUE);
            final InstallObserverBinder binder = new InstallObserverBinder(latch, returnCode);
            Object observer = wrapInstallObserver(observerType, binder);
            int flags = INSTALL_REPLACE_EXISTING | (downgrade ? INSTALL_ALLOW_DOWNGRADE : 0);
            Log.i(TAG, "installPackage " + apk.getAbsolutePath() + " flags=0x"
                    + Integer.toHexString(flags));
            method.invoke(context.getPackageManager(), Uri.fromFile(apk), observer,
                    flags, context.getPackageName());
            boolean completed = latch.await(INSTALL_OBSERVER_TIMEOUT_SEC, TimeUnit.SECONDS);
            if (!completed) {
                Log.w(TAG, "installPackage timed out waiting for observer: " + apk.getName());
                return Boolean.FALSE;
            }
            int code = returnCode.get();
            Log.i(TAG, "installPackage observer result code=" + code + " apk=" + apk.getName());
            return Boolean.valueOf(code == INSTALL_SUCCEEDED);
        } catch (Throwable t) {
            Log.w(TAG, "installPackage failed: " + t);
            return null;
        }
    }

    private static Object wrapInstallObserver(Class<?> observerType, final Binder binder)
            throws Exception {
        try {
            Class<?> stub = Class.forName(INSTALL_OBSERVER_DESCRIPTOR + "$Stub");
            return stub.getMethod("asInterface", IBinder.class).invoke(null, binder);
        } catch (Throwable ignored) {
            return Proxy.newProxyInstance(
                    UpdateInstaller.class.getClassLoader(),
                    new Class<?>[] {observerType},
                    new InvocationHandler() {
                        @Override
                        public Object invoke(Object proxy, Method method, Object[] args) {
                            if ("asBinder".equals(method.getName())) {
                                return binder;
                            }
                            return null;
                        }
                    });
        }
    }

    /** Raw Binder shim for {@code android.content.pm.IPackageInstallObserver}. */
    private static final class InstallObserverBinder extends Binder {
        private final CountDownLatch mLatch;
        private final AtomicInteger mReturnCode;

        InstallObserverBinder(CountDownLatch latch, AtomicInteger returnCode) {
            mLatch = latch;
            mReturnCode = returnCode;
        }

        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags)
                throws RemoteException {
            if (code == INTERFACE_TRANSACTION && reply != null) {
                reply.writeString(INSTALL_OBSERVER_DESCRIPTOR);
                return true;
            }
            if (code == IBinder.FIRST_CALL_TRANSACTION) {
                data.enforceInterface(INSTALL_OBSERVER_DESCRIPTOR);
                String pkg = data.readString();
                int rc = data.readInt();
                if (reply != null) {
                    reply.writeNoException();
                }
                Log.i(TAG, "packageInstalled pkg=" + pkg + " returnCode=" + rc);
                mReturnCode.set(rc);
                mLatch.countDown();
                return true;
            }
            return super.onTransact(code, data, reply, flags);
        }
    }

    /**
     * @return install result, or null when {@code pm} could not be started so the caller can
     *         fall back. A non-zero exit is a failed install, not a reason to try again.
     */
    private static Boolean installViaPm(File apk, boolean downgrade) {
        Process process = null;
        InputStream in = null;
        try {
            java.util.List<String> command = new java.util.ArrayList<String>();
            command.add("pm");
            command.add("install");
            command.add("-r");
            if (downgrade) {
                command.add("-d");
            }
            command.add(apk.getAbsolutePath());
            process = new ProcessBuilder(command)
                    .redirectErrorStream(true)
                    .start();
            in = process.getInputStream();
            String output = drain(in);
            int code = process.waitFor();
            Log.i(TAG, "pm install -r" + (downgrade ? " -d" : "") + " exit=" + code + " "
                    + apk.getAbsolutePath()
                    + (output.length() == 0 ? "" : " " + output));
            return Boolean.valueOf(code == 0);
        } catch (Throwable t) {
            Log.w(TAG, "pm install failed: " + t);
            return null;
        } finally {
            closeQuietly(in);
            if (process != null) {
                closeQuietly(process.getOutputStream());
                closeQuietly(process.getErrorStream());
                try {
                    process.destroy();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static String drain(InputStream in) throws java.io.IOException {
        byte[] buf = new byte[512];
        StringBuilder out = new StringBuilder();
        int n;
        while ((n = in.read(buf)) >= 0) {
            if (out.length() < 400) {
                int keep = Math.min(n, 400 - out.length());
                out.append(new String(buf, 0, keep));
            }
        }
        return out.toString().trim();
    }

    private static void closeQuietly(Closeable c) {
        if (c != null) {
            try {
                c.close();
            } catch (Throwable ignored) {
            }
        }
    }
}