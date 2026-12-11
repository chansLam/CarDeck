package com.android.systemui.softsettings;

import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Binder;
import android.os.Build;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;
import android.os.StatFs;
import android.util.Log;

import java.io.File;
import java.lang.reflect.Method;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * One-tap cache cleaner for the whole unit.
 *
 * <p>Two layers, both bounded:
 * <ul>
 *   <li>Our own cache dirs ({@code cacheDir}, external cache, {@code codeCacheDir}) are deleted
 *       directly and their byte count is known exactly.</li>
 *   <li>Every other app's cache is cleared through the platform
 *       {@code PackageManager.freeStorageAndNotify(MAX_VALUE, observer)}, which needs
 *       {@code android.permission.CLEAR_APP_CACHE} - granted here by the platform signature.
 *       The hidden observer interface is bound over a raw {@link Binder} so no hidden classes
 *       are referenced at compile time.</li>
 * </ul>
 *
 * <p>The reported "freed" figure is the growth of free space on /data measured across the
 * whole operation, so it stays truthful even when another process writes concurrently.
 */
final class CacheCleaner {

    private static final String TAG = "CarDeck.CacheClean";
    private static final long SYSTEM_CLEAR_TIMEOUT_MS = 8000L;
    private static final int MAX_SCAN_VISITS = 4000;

    private CacheCleaner() {
    }

    static final class Result {
        final long ownClearedBytes;
        final long beforeFreeBytes;
        final long afterFreeBytes;
        final boolean systemClearCompleted;
        final String error;

        Result(long ownClearedBytes, long beforeFreeBytes, long afterFreeBytes,
                boolean systemClearCompleted, String error) {
            this.ownClearedBytes = ownClearedBytes;
            this.beforeFreeBytes = beforeFreeBytes;
            this.afterFreeBytes = afterFreeBytes;
            this.systemClearCompleted = systemClearCompleted;
            this.error = error;
        }

        /** Bytes the unit actually regained; never below what we deleted ourselves. */
        long freedBytes() {
            long delta = afterFreeBytes - beforeFreeBytes;
            return Math.max(Math.max(0L, delta), ownClearedBytes);
        }
    }

    static Result clean(Context context) {
        Context app = context.getApplicationContext();
        long before = dataFreeBytes();
        long own = clearOwnCaches(app);
        boolean systemDone = false;
        String error = null;
        try {
            systemDone = requestSystemCacheClear(app);
        } catch (Throwable t) {
            error = t.getClass().getSimpleName();
            Log.w(TAG, "freeStorageAndNotify failed: " + t);
        }
        long after = dataFreeBytes();
        Log.i(TAG, "clean own=" + own + " before=" + before + " after=" + after
                + " systemDone=" + systemDone);
        return new Result(own, before, after, systemDone, error);
    }

    /** Deletes our own cache dirs; returns the exact bytes removed. */
    static long clearOwnCaches(Context context) {
        long cleared = 0L;
        cleared += deleteContents(context.getCacheDir());
        try {
            cleared += deleteContents(context.getExternalCacheDir());
        } catch (Throwable ignored) {
        }
        if (Build.VERSION.SDK_INT >= 21) {
            try {
                cleared += deleteContents(getCodeCacheDirApi21(context));
            } catch (Throwable ignored) {
            }
        }
        return cleared;
    }

    /** Current size of our own caches, for the summary line. */
    static long ownCacheBytes(Context context) {
        long bytes = 0L;
        bytes += dirBytes(context.getCacheDir());
        try {
            bytes += dirBytes(context.getExternalCacheDir());
        } catch (Throwable ignored) {
        }
        if (Build.VERSION.SDK_INT >= 21) {
            try {
                bytes += dirBytes(getCodeCacheDirApi21(context));
            } catch (Throwable ignored) {
            }
        }
        return bytes;
    }

    @android.annotation.TargetApi(21)
    private static File getCodeCacheDirApi21(Context context) {
        return context.getCodeCacheDir();
    }

    static long dirBytes(File dir) {
        if (dir == null || !dir.exists()) return 0L;
        if (dir.isFile()) return dir.length();
        long total = 0L;
        int[] visits = new int[]{0};
        total += dirBytesInto(dir, visits);
        return total;
    }

    private static long dirBytesInto(File dir, int[] visits) {
        if (dir == null || visits[0] >= MAX_SCAN_VISITS) return 0L;
        File[] children;
        try {
            children = dir.listFiles();
        } catch (Throwable t) {
            return 0L;
        }
        if (children == null) return 0L;
        long total = 0L;
        for (File child : children) {
            visits[0]++;
            if (visits[0] >= MAX_SCAN_VISITS) break;
            if (child == null) continue;
            if (child.isDirectory()) {
                total += dirBytesInto(child, visits);
            } else {
                total += child.length();
            }
        }
        return total;
    }

    /** Recursively deletes the contents (not the directory itself); returns bytes removed. */
    static long deleteContents(File dir) {
        if (dir == null || !dir.isDirectory()) return 0L;
        File[] children;
        try {
            children = dir.listFiles();
        } catch (Throwable t) {
            return 0L;
        }
        if (children == null) return 0L;
        long removed = 0L;
        for (File child : children) {
            if (child == null) continue;
            long size = child.isDirectory() ? dirBytes(child) : child.length();
            boolean ok = child.isDirectory() ? deleteTree(child) : child.delete();
            if (ok) removed += size;
        }
        return removed;
    }

    private static boolean deleteTree(File dir) {
        File[] children;
        try {
            children = dir.listFiles();
        } catch (Throwable t) {
            return false;
        }
        if (children != null) {
            for (File child : children) {
                if (child == null) continue;
                if (child.isDirectory()) {
                    deleteTree(child);
                } else {
                    child.delete();
                }
            }
        }
        return dir.delete();
    }

    static long dataFreeBytes() {
        return statFsBytes("/data", true);
    }

    static long dataTotalBytes() {
        return statFsBytes("/data", false);
    }

    private static long statFsBytes(String path, boolean available) {
        try {
            StatFs stat = new StatFs(path);
            long blockSize = stat.getBlockSizeLong();
            long blocks = available ? stat.getAvailableBlocksLong() : stat.getBlockCountLong();
            return blockSize * blocks;
        } catch (Throwable t) {
            try {
                StatFs stat = new StatFs(path);
                long blockSize = stat.getBlockSize();
                long blocks = available ? stat.getAvailableBlocks() : stat.getBlockCount();
                return blockSize * blocks;
            } catch (Throwable ignored) {
                return 0L;
            }
        }
    }

    /**
     * Asks the system to clear every app's cache. Needs CLEAR_APP_CACHE; the hidden
     * IPackageDataObserver is reached through a raw Binder so no hidden type is linked.
     */
    private static boolean requestSystemCacheClear(Context context) throws Exception {
        final CountDownLatch latch = new CountDownLatch(1);
        Class<?> observerInterface = Class.forName("android.content.pm.IPackageDataObserver");
        Class<?> observerStub = Class.forName("android.content.pm.IPackageDataObserver$Stub");
        Object observer = observerStub
                .getMethod("asInterface", IBinder.class)
                .invoke(null, new CacheObserverBinder(latch));
        Method freeStorageAndNotify = PackageManager.class.getMethod(
                "freeStorageAndNotify", long.class, observerInterface);
        PackageManager pm = context.getPackageManager();
        freeStorageAndNotify.invoke(pm, Long.MAX_VALUE, observer);
        return latch.await(SYSTEM_CLEAR_TIMEOUT_MS, TimeUnit.MILLISECONDS);
    }

    /** Binder shim implementing IPackageDataObserver#onRemoveCompleted(String, boolean). */
    private static final class CacheObserverBinder extends Binder {
        private final CountDownLatch mLatch;

        CacheObserverBinder(CountDownLatch latch) {
            mLatch = latch;
        }

        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags)
                throws RemoteException {
            if (code == IBinder.FIRST_CALL_TRANSACTION) {
                data.enforceInterface("android.content.pm.IPackageDataObserver");
                data.readString();
                data.readInt();
                if (reply != null) {
                    reply.writeNoException();
                }
                mLatch.countDown();
                return true;
            }
            return super.onTransact(code, data, reply, flags);
        }
    }
}
