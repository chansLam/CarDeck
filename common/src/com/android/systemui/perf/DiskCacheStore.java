package com.android.systemui.perf;

import android.content.Context;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Locale;

/**
 * Bounded LRU disk cache under {@code context.getCacheDir()} (hardware budget 2.1: Storage IO).
 *
 * <ul>
 *   <li>Root: {@code /data/data/<pkg>/cache/<subDir>} (via {@link Context#getCacheDir()}).</li>
 *   <li>Single-file hard cap: {@link #MAX_FILE_BYTES} (2 MB). Oversized payloads are rejected.</li>
 *   <li>Directory total cap: {@link #MAX_TOTAL_BYTES} (40 MB default) with LRU eviction by
 *       {@link File#lastModified()} on write.</li>
 *   <li>Async writes run on a serialized queue over {@link CarDeckBgPool} (never blocks UI thread).</li>
 * </ul>
 */
public final class DiskCacheStore {

    private static final String TAG = "CarDeck.DiskCache";
    public static final long MAX_FILE_BYTES = 2L * 1024L * 1024L;
    public static final long MAX_TOTAL_BYTES = 40L * 1024L * 1024L;
    private static final char[] HEX_CHARS = "0123456789abcdef".toCharArray();

    private final File mRootDir;
    private final long mMaxFileBytes;
    private final long mMaxTotalBytes;
    private final Object mLock = new Object();
    private long mTrackedBytes = -1L;

    public DiskCacheStore(Context context, String subDir) {
        this(resolveCacheDir(context, subDir), MAX_FILE_BYTES, MAX_TOTAL_BYTES);
    }

    public DiskCacheStore(Context context, String subDir, long maxFileBytes, long maxTotalBytes) {
        this(resolveCacheDir(context, subDir), maxFileBytes, maxTotalBytes);
    }

    public DiskCacheStore(File rootDir, long maxFileBytes, long maxTotalBytes) {
        mRootDir = rootDir;
        mMaxFileBytes = Math.max(1024L, maxFileBytes);
        mMaxTotalBytes = Math.max(mMaxFileBytes, maxTotalBytes);
    }

    public File getRootDir() {
        return mRootDir;
    }

    public long getMaxFileBytes() {
        return mMaxFileBytes;
    }

    public long getMaxTotalBytes() {
        return mMaxTotalBytes;
    }

    /** Resolves the cache file for a logical key (hashed safely to ASCII filename). */
    public File fileForKey(String key) {
        return new File(mRootDir, safeFileName(key));
    }

    /** Reads cached bytes and touches {@code lastModified} for LRU ordering; returns null on miss. */
    public byte[] get(String key) {
        if (key == null || key.isEmpty()) {
            return null;
        }
        synchronized (mLock) {
            File f = fileForKey(key);
            if (!f.isFile() || f.length() <= 0L || f.length() > mMaxFileBytes) {
                return null;
            }
            byte[] data = readAllBytes(f);
            if (data != null) {
                // Touch mtime for LRU; ignore failure on read-only filesystems.
                f.setLastModified(System.currentTimeMillis());
            }
            return data;
        }
    }

    /** Caller owns the stream. Opening the file before checking its size pins one version. */
    FileInputStream openEntry(String key) throws IOException {
        if (key == null || key.isEmpty()) return null;
        File file = fileForKey(key);
        if (!file.isFile()) return null;
        FileInputStream input = new FileInputStream(file);
        try {
            long size = input.getChannel().size();
            if (size > 0 && size <= mMaxFileBytes) {
                file.setLastModified(System.currentTimeMillis());
                return input;
            }
        } catch (IOException | RuntimeException e) {
            input.close();
            throw e;
        }
        input.close();
        return null;
    }

    interface Encoder {
        boolean encode(java.io.OutputStream output) throws IOException;
    }

    /** Stream large entries into a sibling temp file. Only publish a complete, bounded entry. */
    boolean putStream(String key, Encoder encoder) throws IOException {
        if (key == null || key.isEmpty() || encoder == null) return false;
        if (!mRootDir.isDirectory() && !mRootDir.mkdirs() && !mRootDir.isDirectory()) return false;
        File tmp = File.createTempFile("cache-", ".tmp", mRootDir);
        try {
            try (java.io.BufferedOutputStream output = new java.io.BufferedOutputStream(
                    new FileOutputStream(tmp), 32768)) {
                if (!encoder.encode(output)) return false;
            }
            long size = tmp.length();
            if (size <= 0 || size > mMaxFileBytes) return false;
            synchronized (mLock) {
                File target = fileForKey(key);
                long previous = target.length();
                if (!tmp.renameTo(target)) return false;
                mTrackedBytes = mTrackedBytes < 0L ? scanTotalBytesLocked()
                        : Math.max(0L, mTrackedBytes - previous) + size;
                if (mTrackedBytes > mMaxTotalBytes) evictIfNeededLocked();
                return true;
            }
        } finally {
            tmp.delete();
        }
    }

    /** Returns true if a valid cached entry exists for {@code key}. */
    public boolean contains(String key) {
        if (key == null || key.isEmpty()) {
            return false;
        }
        synchronized (mLock) {
            File f = fileForKey(key);
            return f.isFile() && f.length() > 0L && f.length() <= mMaxFileBytes;
        }
    }

    /**
     * Synchronously writes {@code data} atomically (temp file + rename) and enforces LRU eviction.
     * Returns {@code false} if {@code data} exceeds {@link #mMaxFileBytes} or fails to persist.
     */
    public boolean put(String key, byte[] data) {
        if (key == null || key.isEmpty() || data == null || data.length == 0) {
            return false;
        }
        if (data.length > mMaxFileBytes) {
            Log.w(TAG, "reject cache entry > maxFileBytes (" + data.length + " > "
                    + mMaxFileBytes + ") key=" + key);
            return false;
        }
        synchronized (mLock) {
            if (!mRootDir.exists() && !mRootDir.mkdirs()) {
                return false;
            }
            File target = fileForKey(key);
            long prevLen = target.isFile() ? target.length() : 0L;
            try {
                com.android.systemui.core.storage.CarDeckIo.writeAtomic(target, data);
                target.setLastModified(System.currentTimeMillis());
                if (mTrackedBytes < 0L) {
                    mTrackedBytes = scanTotalBytesLocked();
                } else {
                    mTrackedBytes = Math.max(0L, mTrackedBytes - prevLen) + data.length;
                }
                if (mTrackedBytes > mMaxTotalBytes) {
                    evictIfNeededLocked();
                }
                return true;
            } catch (Throwable t) {
                Log.w(TAG, "cache put failed key=" + key + ": " + t);
                return false;
            }
        }
    }

    /** Schedules {@link #put(String, byte[])} on {@link CarDeckBgPool}. */
    public void putAsync(final String key, final byte[] data) {
        if (key == null || data == null || data.length == 0 || data.length > mMaxFileBytes) {
            return;
        }
        CarDeckBgPool.execute(new Runnable() {
            @Override
            public void run() {
                put(key, data);
            }
        });
    }

    /** Current total size of cached files in bytes. */
    public long totalBytes() {
        synchronized (mLock) {
            File[] files = mRootDir.listFiles();
            if (files == null) {
                return 0L;
            }
            long total = 0L;
            for (File f : files) {
                if (f.isFile() && !f.getName().endsWith(".tmp")) {
                    total += f.length();
                }
            }
            return total;
        }
    }

    /** Removes oldest entries (by {@code lastModified}) until total size <= {@link #mMaxTotalBytes}. */
    public int evictIfNeeded() {
        synchronized (mLock) {
            return evictIfNeededLocked();
        }
    }

    /** Removes every entry in this cache namespace. Cache invalidation is best effort. */
    public void clear() {
        synchronized (mLock) {
            File[] files = mRootDir.listFiles();
            if (files != null) {
                for (File file : files) {
                    if (file != null && file.isFile()) {
                        try {
                            file.delete();
                        } catch (Throwable ignored) {
                        }
                    }
                }
            }
            mTrackedBytes = 0L;
        }
    }

    private long scanTotalBytesLocked() {
        File[] files = mRootDir.listFiles();
        if (files == null || files.length == 0) {
            return 0L;
        }
        long total = 0L;
        for (File f : files) {
            if (f.isFile() && !f.getName().endsWith(".tmp")) {
                total += f.length();
            }
        }
        return total;
    }

    private int evictIfNeededLocked() {
        File[] files = mRootDir.listFiles();
        if (files == null || files.length == 0) {
            mTrackedBytes = 0L;
            return 0;
        }
        long total = 0L;
        for (File f : files) {
            if (f.isFile() && !f.getName().endsWith(".tmp")) {
                total += f.length();
            }
        }
        if (total <= mMaxTotalBytes) {
            mTrackedBytes = total;
            return 0;
        }
        Arrays.sort(files, new Comparator<File>() {
            @Override
            public int compare(File a, File b) {
                long la = a.lastModified();
                long lb = b.lastModified();
                if (la != lb) {
                    return la < lb ? -1 : 1;
                }
                return a.getName().compareTo(b.getName());
            }
        });
        int evicted = 0;
        for (File f : files) {
            if (total <= mMaxTotalBytes) {
                break;
            }
            if (!f.isFile() || f.getName().endsWith(".tmp")) {
                continue;
            }
            long len = f.length();
            if (f.delete()) {
                total -= len;
                evicted++;
            }
        }
        mTrackedBytes = Math.max(0L, total);
        if (evicted > 0) {
            Log.i(TAG, "MEM.diskcache.evict=" + evicted + " remainBytes=" + mTrackedBytes);
        }
        return evicted;
    }

    private static File resolveCacheDir(Context context, String subDir) {
        File base = context != null ? context.getCacheDir() : null;
        if (base == null) {
            base = new File(System.getProperty("java.io.tmpdir", "/tmp"), "cardeck_cache");
        }
        return (subDir == null || subDir.trim().isEmpty()) ? base : new File(base, subDir.trim());
    }

    private static byte[] readAllBytes(File f) {
        return com.android.systemui.core.storage.CarDeckIo.readFileBytesQuietly(f);
    }

    public static String safeFileName(String key) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(key.getBytes("UTF-8"));
            return com.android.systemui.core.util.CarDeckUtils.toHexLower(digest, 16) + ".cache";
        } catch (Throwable t) {
            return Integer.toHexString(key.hashCode()) + ".cache";
        }
    }
}
