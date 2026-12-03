package com.android.systemui;

import android.content.Context;
import android.os.Process;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Lightweight process-level {@link Thread.UncaughtExceptionHandler} for CarDeck processes
 * ({@code systemui} and {@code launcher}).
 *
 * <p>Persists the thread name, process identity, timestamp, and full stack trace to
 * {@code getExternalFilesDir(null)/<fileName>} (retaining at most the latest 3 records in FIFO
 * order) and logs via {@link Log#e}. All I/O is wrapped in {@code try/catch (Throwable)} so
 * installation or reporting can never abort startup or mask the original crash.
 */
public final class ProcessCrashLog {

    private static final String TAG = "CarDeck.Crash";
    public static final String FILE_SYSTEMUI = "systemui-crash.log";
    public static final String FILE_LAUNCHER = "launcher-crash.log";

    static final int MAX_ENTRIES = 3;
    private static final String ENTRY_SEPARATOR = "\n=== CarDeck CRASH ENTRY ===\n";
    private static final int MAX_FILE_READ_BYTES = 192 * 1024;

    private static final Object LOCK = new Object();
    private static String sInstalledFile;

    private ProcessCrashLog() {
    }

    /**
     * Installs (or updates) a process-wide {@link Thread.UncaughtExceptionHandler} writing to
     * {@code getExternalFilesDir(null)/<fileName>}. Safe to call repeatedly and from
     * {@code attachBaseContext} / {@code Service.onCreate}.
     */
    public static void install(final Context context, final String fileName) {
        try {
            if (context == null || fileName == null || fileName.isEmpty()) {
                return;
            }
            final Context appCtx = context.getApplicationContext() != null
                    ? context.getApplicationContext() : context;
            synchronized (LOCK) {
                if (fileName.equals(sInstalledFile)) {
                    return;
                }
                final Thread.UncaughtExceptionHandler previous =
                        Thread.getDefaultUncaughtExceptionHandler();
                sInstalledFile = fileName;
                Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
                    @Override
                    public void uncaughtException(Thread thread, Throwable error) {
                        recordCrash(appCtx, fileName, thread, error);
                        if (previous != null) {
                            try {
                                previous.uncaughtException(thread, error);
                            } catch (Throwable ignored) {
                            }
                        }
                    }
                });
            }
        } catch (Throwable ignored) {
            // Never allow crash-handler installation to break process startup.
        }
    }

    /** Resolves {@code getExternalFilesDir(null)/<fileName>}, or null if external dir unavailable. */
    public static File resolveFile(Context context, String fileName) {
        if (context == null || fileName == null || fileName.isEmpty()) {
            return null;
        }
        try {
            File ext = context.getExternalFilesDir(null);
            if (ext != null) {
                return new File(ext, fileName);
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /** Formats and writes one crash entry, keeping at most {@link #MAX_ENTRIES} records (FIFO). */
    public static void recordCrash(Context context, String fileName, Thread thread, Throwable error) {
        String entry = formatEntry(thread, error);
        try {
            Log.e(TAG, "[" + fileName + "] " + entry);
        } catch (Throwable ignored) {
        }
        try {
            File target = resolveFile(context, fileName);
            if (target == null) {
                // Fallback to internal filesDir only if external files dir is unmounted.
                File internal = context != null ? context.getFilesDir() : null;
                if (internal != null) {
                    target = new File(internal, fileName);
                }
            }
            if (target != null) {
                appendFifo(target, entry, MAX_ENTRIES);
            }
        } catch (Throwable ignored) {
        }
    }

    static String formatEntry(Thread thread, Throwable error) {
        StringBuilder sb = new StringBuilder(1024);
        String ts;
        try {
            ts = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(new Date());
        } catch (Throwable ignored) {
            ts = String.valueOf(System.currentTimeMillis());
        }
        String threadName = thread != null ? thread.getName() : "unknown";
        long threadId = thread != null ? thread.getId() : -1L;
        sb.append("time=").append(ts)
                .append(" pid=").append(Process.myPid())
                .append(" thread=").append(threadName)
                .append(" (tid=").append(threadId).append(")\n");
        if (error != null) {
            try {
                StringWriter sw = new StringWriter();
                PrintWriter pw = new PrintWriter(sw);
                error.printStackTrace(pw);
                pw.flush();
                sb.append(sw.toString());
            } catch (Throwable ignored) {
                sb.append(error.toString()).append('\n');
            }
        } else {
            sb.append("(null throwable)\n");
        }
        return sb.toString();
    }

    /** Appends {@code entry} to {@code file}, retaining at most {@code maxEntries} most recent entries. */
    static void appendFifo(File file, String entry, int maxEntries) {
        if (file == null || entry == null || maxEntries <= 0) {
            return;
        }
        synchronized (LOCK) {
            try {
                File parent = file.getParentFile();
                if (parent != null && !parent.exists()) {
                    parent.mkdirs();
                }
                List<String> entries = new ArrayList<String>();
                if (file.isFile() && file.length() > 0L) {
                    String existing = readUtf8Bounded(file, MAX_FILE_READ_BYTES);
                    if (existing != null && !existing.isEmpty()) {
                        String[] parts = existing.split("\\n=== CarDeck CRASH ENTRY ===\\n");
                        for (String part : parts) {
                            String trimmed = part.trim();
                            if (!trimmed.isEmpty()) {
                                entries.add(trimmed);
                            }
                        }
                    }
                }
                entries.add(entry.trim());
                while (entries.size() > maxEntries) {
                    entries.remove(0);
                }
                StringBuilder out = new StringBuilder();
                for (int i = 0; i < entries.size(); i++) {
                    if (i > 0) {
                        out.append(ENTRY_SEPARATOR);
                    }
                    out.append(entries.get(i)).append('\n');
                }
                FileOutputStream fos = null;
                try {
                    fos = new FileOutputStream(file, false);
                    fos.write(out.toString().getBytes("UTF-8"));
                    fos.flush();
                } finally {
                    if (fos != null) {
                        try {
                            fos.close();
                        } catch (Throwable ignored) {
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private static String readUtf8Bounded(File file, int maxBytes) {
        FileInputStream fis = null;
        try {
            fis = new FileInputStream(file);
            long len = file.length();
            if (len > maxBytes) {
                long skip = len - maxBytes;
                while (skip > 0L) {
                    long s = fis.skip(skip);
                    if (s <= 0L) break;
                    skip -= s;
                }
            }
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            int total = 0;
            while ((n = fis.read(buf)) > 0 && total < maxBytes) {
                int take = Math.min(n, maxBytes - total);
                baos.write(buf, 0, take);
                total += take;
            }
            return new String(baos.toByteArray(), "UTF-8");
        } catch (Throwable ignored) {
            return null;
        } finally {
            if (fis != null) {
                try {
                    fis.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /** Test hook to reset installation guard. */
    static void resetForTest() {
        synchronized (LOCK) {
            sInstalledFile = null;
        }
    }
}
