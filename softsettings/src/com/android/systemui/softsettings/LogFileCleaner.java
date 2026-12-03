package com.android.systemui.softsettings;

import android.content.Context;
import android.os.Environment;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;

/**
 * Clears on-device log files after a diagnostic report has been saved.
 *
 * <p>Rationale: the exported report already carries every log tail (section 9b), so keeping the
 * source files around only grows /data and slows the next export. Crash evidence is never
 * touched - {@code last-crash.txt} stays so a later report can still show the last crash.
 *
 * <p>Safety: only runs after a successful save. Boot and diag writers keep a descriptor open,
 * but they reopen it when the file shrinks, so truncating here cannot swallow later lines.
 */
final class LogFileCleaner {

    private static final String TAG = "CarDeck.LogClean";
    /** Kept across exports: the last crash record is evidence, not a running log. */
    static final String KEEP_FILE_NAME = "last-crash.txt";
    static final String[] EXTERNAL_LOG_FILES = {"boot.log", "diag.log"};

    private LogFileCleaner() {
    }

    static final class Result {
        final int filesCleared;
        final long bytesCleared;
        final String error;

        Result(int filesCleared, long bytesCleared, String error) {
            this.filesCleared = filesCleared;
            this.bytesCleared = bytesCleared;
            this.error = error;
        }
    }

    static Result clearAfterExport(Context context) {
        long bytes = 0L;
        int count = 0;
        String error = null;
        try {
            File cardeckDir = new File(Environment.getExternalStorageDirectory(), "CarDeck");
            for (String name : EXTERNAL_LOG_FILES) {
                File log = new File(cardeckDir, name);
                long before = log.isFile() ? log.length() : 0L;
                if (truncate(log)) {
                    bytes += before;
                    if (before > 0L) count++;
                }
            }

            File logsDir = new File(context.getFilesDir(), "logs");
            File[] children = logsDir.listFiles();
            if (children != null) {
                for (File child : children) {
                    if (child == null || !child.isFile()) continue;
                    if (KEEP_FILE_NAME.equals(child.getName())) continue;
                    long size = child.length();
                    if (child.delete()) {
                        bytes += size;
                        if (size > 0L) count++;
                    }
                }
            }
        } catch (Throwable t) {
            error = t.getClass().getSimpleName();
            Log.w(TAG, "log cleanup failed: " + t);
        }
        Log.i(TAG, "cleared files=" + count + " bytes=" + bytes + (error == null ? "" : " err=" + error));
        return new Result(count, bytes, error);
    }

    private static boolean truncate(File file) {
        if (file == null || !file.isFile()) return false;
        try {
            // Opening without append truncates in place; no writer holds this file open.
            FileOutputStream fos = new FileOutputStream(file, false);
            fos.close();
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "truncate failed " + file.getName() + ": " + t);
            return false;
        }
    }
}
