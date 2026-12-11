package com.android.systemui.core.storage;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;

/**
 * Shared low-level file and stream I/O helpers (API 19 compatible, no java.nio.file).
 */
public final class CarDeckIo {

    private CarDeckIo() {
    }

    /** Closes {@code c} swallowing any exception. */
    public static void closeQuietly(Closeable c) {
        if (c != null) {
            try {
                c.close();
            } catch (Throwable ignored) {
            }
        }
    }

    /** Reads up to {@code maxBytes} from {@code in}; throws {@link IOException} if exceeded. */
    public static byte[] readAllBytes(InputStream in, int maxBytes) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(8192);
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) >= 0) {
            if (maxBytes > 0 && baos.size() + n > maxBytes) {
                throw new IOException("Payload exceeds limit " + maxBytes);
            }
            baos.write(buf, 0, n);
        }
        return baos.toByteArray();
    }

    /** Reads a file into a byte array enforcing {@code maxBytes} (0 = unbounded). */
    public static byte[] readFileBytes(File file, int maxBytes) throws IOException {
        FileInputStream fis = null;
        try {
            fis = new FileInputStream(file);
            return readAllBytes(fis, maxBytes);
        } finally {
            closeQuietly(fis);
        }
    }

    /** Reads a file into a byte array, returning {@code null} on any error. */
    public static byte[] readFileBytesQuietly(File file) {
        if (file == null || !file.isFile()) {
            return null;
        }
        FileInputStream fis = null;
        try {
            fis = new FileInputStream(file);
            ByteArrayOutputStream out = new ByteArrayOutputStream((int) Math.min(Math.max(file.length(), 1024L), 65536L));
            byte[] buf = new byte[8192];
            int n;
            while ((n = fis.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        } catch (Throwable ignored) {
            return null;
        } finally {
            closeQuietly(fis);
        }
    }

    /** Reads the first trimmed UTF-8 line of {@code path}, or returns {@code fallback}. */
    public static String readFirstLine(String path, String fallback) {
        BufferedReader br = null;
        try {
            br = new BufferedReader(new InputStreamReader(new FileInputStream(path), "UTF-8"));
            String line = br.readLine();
            return (line == null || line.isEmpty()) ? fallback : line.trim();
        } catch (Throwable ignored) {
            return fallback;
        } finally {
            closeQuietly(br);
        }
    }

    /** Writes {@code data} to {@code dest} and calls {@code fsync} when {@code sync} is true. */
    public static void writeBytes(File dest, byte[] data, boolean sync) throws IOException {
        FileOutputStream fos = null;
        try {
            fos = new FileOutputStream(dest);
            fos.write(data);
            fos.flush();
            if (sync) {
                fos.getFD().sync();
            }
        } finally {
            closeQuietly(fos);
        }
    }

    /** Writes {@code data} atomically via a unique temp file + fsync + rename, with fallback. */
    public static void writeAtomic(File target, byte[] data) throws IOException {
        File parent = target.getParentFile();
        if (parent != null && !parent.exists()) {
            parent.mkdirs();
        }
        String suffix = ".tmp." + safePid() + "." + Thread.currentThread().getId()
                + "." + System.nanoTime();
        File tmp = new File(parent, target.getName() + suffix);
        FileOutputStream fos = null;
        try {
            fos = new FileOutputStream(tmp);
            fos.write(data);
            fos.flush();
            try {
                fos.getFD().sync();
            } catch (IOException ignored) {
                // Best-effort fsync (some virtual/test filesystems may reject sync).
            }
            fos.close();
            fos = null;
            if (!tmp.renameTo(target)) {
                // Non-POSIX filesystems (e.g. FAT/Windows) reject rename over an existing target.
                if (target.exists() && target.delete() && tmp.renameTo(target)) {
                    return;
                }
                writeBytes(target, data, true);
                tmp.delete();
            }
        } catch (IOException e) {
            tmp.delete();
            throw e;
        } finally {
            closeQuietly(fos);
        }
    }

    private static int safePid() {
        try {
            return android.os.Process.myPid();
        } catch (Throwable ignored) {
            return 0;
        }
    }

    /** Recursively deletes a file or directory. */
    public static void deleteRecursive(File f) {
        if (f == null || !f.exists()) {
            return;
        }
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) {
                for (File c : children) {
                    deleteRecursive(c);
                }
            }
        }
        f.delete();
    }
}
